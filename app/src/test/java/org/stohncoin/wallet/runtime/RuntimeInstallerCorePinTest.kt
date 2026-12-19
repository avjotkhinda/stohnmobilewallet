package org.stohncoin.wallet.runtime

import java.io.File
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
}
