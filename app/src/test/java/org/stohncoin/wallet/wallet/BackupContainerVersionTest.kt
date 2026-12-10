package org.stohncoin.wallet.wallet

import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Container v3 (scrypt N=2^16, 64 MiB per guess) and its migration path from the versions before it.
 *
 * A v3 container is only worth anything if a v2 backup still opens on the day the user needs it, so
 * the v2 files here are written from the old layout rather than by [BackupCrypto] itself. That way
 * the test would fail if the reader ever changed what the previous release accepted.
 */
class BackupContainerVersionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val password = "correct horse battery staple"

    /** magic(14) version kdf logN r p saltLen salt(16) nonce(8) chunkSize(4) length(8). */
    private val logNOffset = 14 + 1 + 1

    private fun snapshot(size: Int): File =
        temporaryFolder.newFile("wallet-${System.nanoTime()}.snapshot").apply {
            writeBytes(ByteArray(size) { (it * 31 % 251).toByte() })
        }

    private fun export(plaintext: File): File {
        val output = File(temporaryFolder.root, "wallet-${System.nanoTime()}.backup")
        BackupCrypto.encrypt(plaintext, output, password.toCharArray())
        return output
    }

    private fun destination(name: String = "restored"): File =
        File(temporaryFolder.root, "$name-${System.nanoTime()}.snapshot")

    private fun v2Container(plaintext: File): File =
        File(temporaryFolder.root, "v2-${System.nanoTime()}.backup").also {
            writeContainerV2(plaintext.readBytes(), it)
        }

    private fun leftovers(dir: File): List<String> =
        dir.listFiles().orEmpty()
            .map { it.name }
            .filter { it.endsWith(".part") || it.endsWith(".migrate") }

    @Test
    fun `a new export is a v3 container with the higher scrypt cost`() {
        val encrypted = export(snapshot(4096))

        assertEquals(3, BackupCrypto.containerVersion(encrypted))
        assertFalse("a fresh export is already current", BackupCrypto.needsMigration(encrypted))
        // 64 MiB per guess is the point of v3, so the header must name logN 16 and nothing less.
        assertEquals(16, encrypted.readBytes()[logNOffset].toInt())
    }

    @Test
    fun `a v2 container still restores and is reported as needing migration`() {
        val plaintext = snapshot((1 shl 20) + 123)
        val v2 = v2Container(plaintext)

        assertEquals(2, BackupCrypto.containerVersion(v2))
        assertTrue(BackupCrypto.needsMigration(v2))

        val target = destination()
        BackupCrypto.decrypt(v2, target, password.toCharArray())

        assertArrayEquals(plaintext.readBytes(), target.readBytes())
    }

    @Test
    fun `a v2 container keeps opening after the wrong passphrase was tried`() {
        // A failed attempt must not consume or damage the file the user still depends on.
        val plaintext = snapshot(1024)
        val v2 = v2Container(plaintext)
        val first = runCatching { BackupCrypto.decrypt(v2, destination(), "wrong".toCharArray()) }
        assertTrue(first.isFailure)

        val target = destination()
        BackupCrypto.decrypt(v2, target, password.toCharArray())

        assertArrayEquals(plaintext.readBytes(), target.readBytes())
    }

    @Test
    fun `migrating a v2 container writes a v3 file with the same payload`() {
        val plaintext = snapshot((1 shl 20) + 7)
        val v2 = v2Container(plaintext)
        val migrated = File(temporaryFolder.root, "migrated-${System.nanoTime()}.backup")

        BackupCrypto.migrateToLatest(v2, migrated, password.toCharArray())

        assertEquals(3, BackupCrypto.containerVersion(migrated))
        assertEquals(16, migrated.readBytes()[logNOffset].toInt())
        val restored = destination()
        BackupCrypto.decrypt(migrated, restored, password.toCharArray())
        assertArrayEquals(plaintext.readBytes(), restored.readBytes())
        // The old file is left alone: the user may still have it on other media.
        assertEquals(2, BackupCrypto.containerVersion(v2))
        assertEquals(emptyList<String>(), leftovers(temporaryFolder.root))
    }

    @Test
    fun `a v1 container migrates straight to v3`() {
        val plaintext = snapshot(2048)
        val v1 = File(temporaryFolder.root, "v1-${System.nanoTime()}.backup")
        writeContainerV1(plaintext.readBytes(), v1)
        val migrated = File(temporaryFolder.root, "migrated-v1-${System.nanoTime()}.backup")

        assertEquals(1, BackupCrypto.containerVersion(v1))
        BackupCrypto.migrateToLatest(v1, migrated, password.toCharArray())

        assertEquals(3, BackupCrypto.containerVersion(migrated))
        val restored = destination()
        BackupCrypto.decrypt(migrated, restored, password.toCharArray())
        assertArrayEquals(plaintext.readBytes(), restored.readBytes())
    }

    @Test
    fun `migrating refuses a container that is already current`() {
        val current = export(snapshot(64))
        val out = File(temporaryFolder.root, "already-${System.nanoTime()}.backup")

        val failure = runCatching {
            BackupCrypto.migrateToLatest(current, out, password.toCharArray())
        }.exceptionOrNull()

        assertTrue(failure != null && failure.message.orEmpty().contains("already the newest container format"))
        assertFalse("a refused migration wrote a file", out.exists())
    }

    @Test
    fun `a migration with the wrong passphrase leaves the destination as it was`() {
        val v2 = v2Container(snapshot(512))
        val out = File(temporaryFolder.root, "keep-${System.nanoTime()}.backup")
        val original = "the backup the user already has".toByteArray()
        out.writeBytes(original)

        val failure = runCatching {
            BackupCrypto.migrateToLatest(v2, out, "not the password".toCharArray())
        }.exceptionOrNull()

        assertTrue("a wrong passphrase must fail", failure != null)
        assertArrayEquals("a failed migration must not replace the destination", original, out.readBytes())
        assertEquals(emptyList<String>(), leftovers(temporaryFolder.root))
    }

    @Test
    fun `migrating refuses an empty passphrase, a missing input and its own input`() {
        val v2 = v2Container(snapshot(64))
        val out = File(temporaryFolder.root, "out-${System.nanoTime()}.backup")

        fun refused(block: () -> Unit): String? = runCatching(block).exceptionOrNull()?.message

        assertTrue(refused { BackupCrypto.migrateToLatest(v2, out, CharArray(0)) }!!.contains("must not be empty"))
        assertTrue(
            refused {
                BackupCrypto.migrateToLatest(
                    File(temporaryFolder.root, "absent.backup"),
                    out,
                    password.toCharArray()
                )
            }!!.contains("does not exist")
        )
        assertTrue(
            refused {
                val inPlace = v2Container(snapshot(64))
                BackupCrypto.migrateToLatest(inPlace, inPlace, password.toCharArray())
            }!!.contains("must differ")
        )
        assertFalse(out.exists())
    }

    @Test
    fun `a file that is not a Stohn backup has no container version`() {
        val other = temporaryFolder.newFile("other-${System.nanoTime()}.bin").apply { writeBytes(ByteArray(64)) }

        val failure = runCatching { BackupCrypto.containerVersion(other) }.exceptionOrNull()

        assertTrue(failure != null && failure.message.orEmpty().contains("Invalid Stohn backup"))
    }

    /** Writes the v2 layout independently of [BackupCrypto], so compatibility is proven, not assumed. */
    private fun writeContainerV2(
        plaintext: ByteArray,
        target: File,
        logN: Int = 15,
        chunkBytes: Int = 1 shl 20
    ) {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val noncePrefix = ByteArray(8).also(SecureRandom()::nextBytes)
        val header = ByteBuffer.allocate(56)
            .put("STOHN-BACKUP-2".toByteArray(Charsets.US_ASCII))
            .put(2.toByte())
            .put(1.toByte())
            .put(logN.toByte())
            .put(8.toByte())
            .put(1.toByte())
            .put(16.toByte())
            .put(salt)
            .put(noncePrefix)
            .putInt(chunkBytes)
            .putLong(plaintext.size.toLong())
            .array()
        val key = Scrypt.derive(password.toCharArray(), salt, 1 shl logN, 8, 1, 32)
        try {
            DataOutputStream(FileOutputStream(target)).use { out ->
                out.write(header)
                var index = 0
                var offset = 0
                while (offset < plaintext.size) {
                    val take = minOf(chunkBytes, plaintext.size - offset)
                    out.write(seal(key, noncePrefix, index, header, plaintext, offset, take, isLast = false))
                    offset += take
                    index++
                }
                out.write(seal(key, noncePrefix, index, header, plaintext, plaintext.size, 0, isLast = true))
            }
        } finally {
            key.fill(0)
        }
    }

    private fun seal(
        key: ByteArray,
        noncePrefix: ByteArray,
        index: Int,
        header: ByteArray,
        data: ByteArray,
        offset: Int,
        length: Int,
        isLast: Boolean
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val nonce = ByteBuffer.allocate(12).put(noncePrefix).putInt(index).array()
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(
            ByteBuffer.allocate(header.size + 9)
                .put(header)
                .putInt(index)
                .put(if (isLast) 1 else 0)
                .putInt(length)
                .array()
        )
        return cipher.doFinal(data, offset, length)
    }

    /** Writes the pre-v2 (v1) format, the same single-stream layout the first release produced. */
    private fun writeContainerV1(plaintext: ByteArray, target: File) {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val spec = PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        val cipher = try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            }
        } finally {
            key.fill(0)
        }
        DataOutputStream(FileOutputStream(target)).use { out ->
            out.write("STOHN-BACKUP-1".toByteArray(Charsets.US_ASCII))
            out.writeInt(600_000)
            out.writeByte(salt.size)
            out.write(salt)
            out.writeByte(iv.size)
            out.write(iv)
            CipherOutputStream(out, cipher).use { it.write(plaintext) }
        }
    }
}
