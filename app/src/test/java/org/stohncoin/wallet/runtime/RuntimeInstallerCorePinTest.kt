package org.stohncoin.wallet.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Core binary is valid only when it matches its recorded digest and the archive pin in the
 * signed manifest. A changed manifest pin must force a reinstall even when the old binary still
 * matches its own stored digest.
 */
class RuntimeInstallerCorePinTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val oldPin = "a".repeat(64)
    private val newPin = "b".repeat(64)
    private val coreDigest = "c".repeat(64)

    private fun rootWithPin(pin: String): File {
        val root = temporaryFolder.newFolder()
        File(root, ".installed-v5").writeText(
            "core=3.2\n" +
                "core-archive-sha256=$pin\n" +
                "stohncoind-sha256=$coreDigest\n"
        )
        return root
    }

    @Test
    fun aNewCoreArchivePinForcesReinstall() {
        val root = rootWithPin(oldPin)

        assertFalse(
            "a new signed archive pin must not reuse the old Core binary",
            RuntimeInstaller.isCoreCurrent(root, coreDigest, coreDigest, newPin)
        )
    }

    @Test
    fun theSameCoreArchivePinAndDigestKeepsTheInstalledCore() {
        val root = rootWithPin(oldPin)

        assertTrue(RuntimeInstaller.isCoreCurrent(root, coreDigest, coreDigest, oldPin))
    }

    @Test
    fun aChangedBinaryDigestForcesReinstall() {
        val root = rootWithPin(oldPin)

        assertFalse(RuntimeInstaller.isCoreCurrent(root, "d".repeat(64), coreDigest, oldPin))
    }

    @Test
    fun aMissingInstallMarkerForcesReinstall() {
        val root = temporaryFolder.newFolder()

        assertFalse(RuntimeInstaller.isCoreCurrent(root, coreDigest, coreDigest, oldPin))
    }

    @Test
    fun aNewArchivePinDownloadsAndExtractsTheNewCore() {
        val root = temporaryFolder.newFolder("runtime")
        val bin = File(root, "bin")
        val oldCore = fakeElf(0x11)
        val oldWallet = fakeElf(0x33)
        val newCore = fakeElf(0x22)
        val newWallet = fakeElf(0x44)
        val oldPins = pins(
            version = 2,
            coreUrl = "https://example.invalid/core-old.tar.gz",
            corePin = oldPin
        )
        val newPins = pins(
            version = 3,
            coreUrl = "https://example.invalid/core-new.tar.gz",
            corePin = newPin
        )

        var oldDownloads = 0
        RuntimeInstaller.installCore(root, bin, oldPins) { url, target, expected ->
            assertEquals(oldPins.coreUrl, url)
            assertEquals(oldPin, expected)
            oldDownloads++
            target.writeBytes(
                coreArchive(
                    "stohncoind" to oldCore,
                    "stohncoin-wallet" to oldWallet
                )
            )
        }
        assertEquals("first install must download Core", 1, oldDownloads)
        assertArrayEquals(oldCore, File(bin, "stohncoind").readBytes())

        var newDownloads = 0
        RuntimeInstaller.installCore(root, bin, newPins) { url, target, expected ->
            assertEquals(newPins.coreUrl, url)
            assertEquals(newPin, expected)
            newDownloads++
            target.writeBytes(
                coreArchive(
                    "stohncoind" to newCore,
                    "stohncoin-wallet" to newWallet
                )
            )
        }
        assertEquals("a changed signed pin must download Core again", 1, newDownloads)
        assertArrayEquals(
            "a changed signed pin must extract the new Core binary",
            newCore,
            File(bin, "stohncoind").readBytes()
        )
        assertArrayEquals(newWallet, File(bin, "stohncoin-wallet").readBytes())
        assertTrue(
            "the install marker must record the new signed archive pin",
            File(root, ".installed-v5").readText().contains("core-archive-sha256=$newPin")
        )

        var repeatDownloads = 0
        RuntimeInstaller.installCore(root, bin, newPins) { _, _, _ ->
            repeatDownloads++
        }
        assertEquals("the same signed pin must not download Core again", 0, repeatDownloads)
    }

    private fun pins(version: Int, coreUrl: String, corePin: String): RuntimePins =
        RuntimePins(
            version = version,
            coreVersion = "3.2",
            coreUrl = coreUrl,
            coreSha256 = corePin,
            debianVersion = "bookworm",
            debianUrl = "https://example.invalid/rootfs.tar.xz",
            debianSha256 = "e".repeat(64),
            nativeCoreSha256 = "",
            nativeWalletToolSha256 = ""
        )

    private fun fakeElf(marker: Int): ByteArray =
        ByteArray(24) { marker.toByte() }.also { bytes ->
            bytes[0] = 0x7f
            bytes[1] = 'E'.code.toByte()
            bytes[2] = 'L'.code.toByte()
            bytes[3] = 'F'.code.toByte()
            bytes[4] = 2
            bytes[5] = 1
            bytes[18] = 183.toByte()
            bytes[19] = 0
        }

    private fun coreArchive(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                files.forEach { (name, bytes) ->
                    val entry = TarArchiveEntry(name).also { it.size = bytes.size.toLong() }
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
        return output.toByteArray()
    }
}
