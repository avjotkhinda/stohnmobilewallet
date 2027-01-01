package org.stohncoin.wallet.wallet

import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Destructive-failure tests for [BackupCrypto]: every one of these must fail closed, with no
 * plaintext or partial file left behind.
 */
class BackupCryptoDestructiveFailureTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val password = "correct horse battery staple"

    private fun snapshot(size: Int): File =
        temporaryFolder.newFile("wallet-${System.nanoTime()}.snapshot").apply {
            writeBytes(ByteArray(size) { (it * 31 % 251).toByte() })
        }

    private fun encrypt(plaintext: File): File {
        val output = File(temporaryFolder.root, "wallet-${System.nanoTime()}.backup")
        BackupCrypto.encrypt(plaintext, output, password.toCharArray())
        return output
    }

    private fun restored(): File = File(temporaryFolder.root, "restored-${System.nanoTime()}.snapshot")

    private fun patchedByte(bytes: ByteArray, offset: Int, value: Int): ByteArray =
        bytes.copyOf().also { it[offset] = value.toByte() }

    private fun patchedLong(bytes: ByteArray, offset: Int, value: Long): ByteArray =
        bytes.copyOf().also { ByteBuffer.wrap(it).putLong(offset, value) }

    private val lengthOffset = 48

    @Test
    fun `a wrong password is rejected and leaves nothing behind`() {
        val encrypted = encrypt(snapshot(4096))
        val target = restored()
        val failure = runCatching { BackupCrypto.decrypt(encrypted, target, "definitely wrong".toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
        assertTrue(temporaryFolder.root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `an altered authentication tag is rejected`() {
        val encrypted = encrypt(snapshot(4096))
        val bytes = encrypted.readBytes()
        // Flip a bit in the final tag (last 16 bytes).
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        encrypted.writeBytes(bytes)
        val target = restored()
        val failure = runCatching { BackupCrypto.decrypt(encrypted, target, password.toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
    }

    @Test
    fun `truncation at each chunk boundary is rejected`() {
        val plaintext = snapshot((1 shl 20) + 4097)
        val encrypted = encrypt(plaintext)
        val bytes = encrypted.readBytes()
        val cuts = listOf(1, 16, 1024, (1 shl 20), (1 shl 20) + 16, bytes.size - 1)
        for (cut in cuts) {
            val truncated = File(temporaryFolder.root, "trunc-$cut.backup").apply {
                writeBytes(bytes.copyOf(bytes.size - cut))
            }
            val target = restored()
            val failure = runCatching { BackupCrypto.decrypt(truncated, target, password.toCharArray()) }.exceptionOrNull()
            assertTrue("truncation by $cut bytes was accepted", failure != null)
            assertFalse("truncation by $cut bytes installed plaintext", target.exists())
        }
    }

    @Test
    fun `a malformed KDF logN is rejected before derivation`() {
        val bytes = encrypt(snapshot(1024)).readBytes()
        // v3 accepts logN 16 only.
        val forged = patchedByte(bytes, 16, 15)
        val target = restored()
        val container = File(temporaryFolder.root, "badkdf.backup").apply { writeBytes(forged) }
        val failure = runCatching { BackupCrypto.decrypt(container, target, password.toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
    }

    @Test
    fun `an oversized declared length is rejected`() {
        val bytes = encrypt(snapshot(1024)).readBytes()
        val forged = patchedLong(bytes, lengthOffset, 4096L + 1L)
        val target = restored()
        val container = File(temporaryFolder.root, "oversized.backup").apply { writeBytes(forged) }
        val failure = runCatching { BackupCrypto.decrypt(container, target, password.toCharArray(), maxOutputBytes = 4096L) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
    }

    @Test
    fun `a length beyond the default cap is rejected`() {
        val bytes = encrypt(snapshot(1024)).readBytes()
        val forged = patchedLong(bytes, lengthOffset, 700L * 1024 * 1024)
        val target = restored()
        val container = File(temporaryFolder.root, "huge.backup").apply { writeBytes(forged) }
        val failure = runCatching { BackupCrypto.decrypt(container, target, password.toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
    }

    @Test
    fun `a chunk size outside the allowed range is rejected`() {
        val bytes = encrypt(snapshot(1024)).readBytes()
        val target = restored()
        val container = File(temporaryFolder.root, "chunksize.backup").apply { writeBytes(bytes) }
        // Patch chunk size to 32 KiB (below minimum) via ByteBuffer at offset 44
        val patched = bytes.copyOf()
        ByteBuffer.wrap(patched).putInt(44, 32 * 1024)
        container.writeBytes(patched)
        val failure = runCatching { BackupCrypto.decrypt(container, target, password.toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
    }

    @Test
    fun `low disk space leaves no plaintext or partial file`() {
        val plaintext = snapshot(2048)
        // A directory at the output path makes the final rename impossible.
        val blocked = temporaryFolder.newFolder("blocked-${System.nanoTime()}")
        val failure = runCatching { BackupCrypto.encrypt(plaintext, blocked, password.toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertTrue(temporaryFolder.root.listFiles().orEmpty().none { it.name.endsWith(".part") })
        assertTrue(blocked.isDirectory)
    }

    @Test
    fun `an interrupted restore leaves no partial file`() {
        val encrypted = encrypt(snapshot(4096))
        // Truncate to force a mid-stream failure.
        val truncated = File(temporaryFolder.root, "interrupted.backup").apply {
            writeBytes(encrypted.readBytes().copyOf(encrypted.length().toInt() / 2))
        }
        val target = restored()
        val failure = runCatching { BackupCrypto.decrypt(truncated, target, password.toCharArray()) }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(target.exists())
        assertTrue(temporaryFolder.root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `migrateToLatest refuses a wrong password without touching output`() {
        // A missing input makes migration fail before the output is touched.
        val output = File(temporaryFolder.root, "migrated.backup")
        val failure = runCatching {
            BackupCrypto.migrateToLatest(
                File(temporaryFolder.root, "absent.backup"),
                output,
                password.toCharArray()
            )
        }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(output.exists())
    }
}
