package org.stohncoin.wallet.wallet

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupStagingCleanupTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `purge removes every known backup and import staging shape and leaves other cache files`() {
        temp.root.resolve("stohn-backup-staging-abc").apply { mkdirs(); resolve("backup.snapshot").writeText("x") }
        temp.root.resolve("stohn-restore-1.snapshot").writeText("x")
        temp.root.resolve("stohn-restore-wallet-1.dat").writeText("x")
        temp.root.resolve("stohn-verify-2.snapshot").writeText("x")
        temp.root.resolve("stohn-verify-wallet-2.dat").writeText("x")
        temp.root.resolve("stohn-backup-verify-3.dat").writeText("x")
        temp.root.resolve("backup-verify").apply { mkdirs(); resolve("wallet.dat").writeText("x") }
        temp.root.resolve("wallet-import-1700000000000.dat").writeText("x")
        temp.root.resolve("stohn-backup-import-1700000000000.dat").writeText("x")
        temp.root.resolve("stohn-backup-upgraded-1700000000000.dat").writeText("x")
        temp.root.resolve("stohn-backup-1700000000000.dat").writeText("x")
        temp.root.resolve("stohn-backup-1700000000000.stohnbackup").writeText("x")
        val partUuid = "01234567-89ab-cdef-0123-456789abcdef"
        temp.root.resolve(".stohn-backup-1700000000000.dat.$partUuid.part").writeText("x")
        temp.root.resolve(".stohn-backup-upgraded-1700000000000.dat.$partUuid.migrate").writeText("x")
        temp.root.resolve(".stohn-restore-123.snapshot.$partUuid.part").writeText("x")
        temp.root.resolve(".other.keep.$partUuid.part").writeText("keep")
        temp.root.resolve(".stohn-backup-1700000000000.dat.part").writeText("keep")
        temp.root.resolve(".stohn-backup-1700000000000.dat.$partUuid.tmp").writeText("keep")
        temp.root.resolve("qr-share").apply { mkdirs(); resolve("code.png").writeText("x") }
        temp.root.resolve("unrelated.txt").writeText("x")

        val removed = BackupStagingCleanup.purge(temp.root)

        assertEquals(15, removed)
        assertFalse(temp.root.resolve("stohn-backup-staging-abc").exists())
        assertFalse(temp.root.resolve("stohn-restore-1.snapshot").exists())
        assertFalse(temp.root.resolve("stohn-restore-wallet-1.dat").exists())
        assertFalse(temp.root.resolve("stohn-verify-2.snapshot").exists())
        assertFalse(temp.root.resolve("stohn-verify-wallet-2.dat").exists())
        assertFalse(temp.root.resolve("stohn-backup-verify-3.dat").exists())
        assertFalse(temp.root.resolve("backup-verify").exists())
        assertFalse(temp.root.resolve("wallet-import-1700000000000.dat").exists())
        assertFalse(temp.root.resolve("stohn-backup-import-1700000000000.dat").exists())
        assertFalse(temp.root.resolve("stohn-backup-upgraded-1700000000000.dat").exists())
        assertFalse(temp.root.resolve("stohn-backup-1700000000000.dat").exists())
        assertFalse(temp.root.resolve("stohn-backup-1700000000000.stohnbackup").exists())
        assertFalse(temp.root.resolve(".stohn-backup-1700000000000.dat.$partUuid.part").exists())
        assertFalse(temp.root.resolve(".stohn-backup-upgraded-1700000000000.dat.$partUuid.migrate").exists())
        assertFalse(temp.root.resolve(".stohn-restore-123.snapshot.$partUuid.part").exists())
        assertTrue(temp.root.resolve(".other.keep.$partUuid.part").isFile)
        assertTrue(temp.root.resolve(".stohn-backup-1700000000000.dat.part").isFile)
        assertTrue(temp.root.resolve(".stohn-backup-1700000000000.dat.$partUuid.tmp").isFile)
        assertTrue(temp.root.resolve("qr-share/code.png").isFile)
        assertTrue(temp.root.resolve("unrelated.txt").isFile)
    }

    @Test
    fun `purge removes the exact verification file created by the shared name helper`() {
        val staged = BackupStagingCleanup.verificationStagingFile(temp.root)
        staged.writeText("encrypted backup copy")

        assertTrue(staged.name.startsWith(BackupStagingCleanup.VERIFICATION_PREFIX))
        assertTrue(staged.name.endsWith(".dat"))
        val removed = BackupStagingCleanup.purge(temp.root)

        assertEquals("the verification temp file must be collected", 1, removed)
        assertFalse("the verification temp file must be gone", staged.exists())
    }

    @Test
    fun `purge on an absent or empty cache frees nothing`() {
        assertEquals(0, BackupStagingCleanup.purge(temp.root))
    }

    @Test
    fun `purge refuses a cache path whose canonical parent does not match`() {
        // A non-directory or missing cache returns zero without touching anything.
        val missing = File(temp.root, "does-not-exist")
        assertEquals(0, BackupStagingCleanup.purge(missing))
    }

    @Test
    fun `purge refuses a staging symlink and leaves its target untouched`() {
        val outside = temp.newFolder("outside")
        val valuable = File(outside, "valuable.txt").apply { writeText("keep") }
        val link = File(temp.root, "stohn-verify-link").toPath()
        Files.createSymbolicLink(link, outside.toPath())
        val failures = mutableListOf<String>()

        val removed = BackupStagingCleanup.purge(temp.root) { failed, _ -> failures += failed.name }

        assertEquals("a symlink must not count as removed", 0, removed)
        assertTrue("the symlink must be reported", failures.contains("stohn-verify-link"))
        assertTrue("the symlink target must be untouched", valuable.isFile)
        assertEquals("keep", valuable.readText())
    }

    @Test
    fun `a failed deletion is reported and does not count as removed`() {
        val staging = File(temp.root, "stohn-restore-fail.snapshot").apply { writeText("x") }
        val failures = mutableListOf<String>()

        val removed = BackupStagingCleanup.purge(
            temp.root,
            delete = { false },
            onFailure = { failed, _ -> failures += failed.name }
        )

        assertEquals(0, removed)
        assertTrue("the failed entry must be named", failures.contains("stohn-restore-fail.snapshot"))
        assertTrue("the file must remain for a later attempt", staging.isFile)
    }

    @Test
    fun `purgeCoreSnapshots removes only direct snapshot files in the data directory`() {
        val dataDir = temp.newFolder("stohn-data")
        val snapshot = File(dataDir, "backup-0123456789abcdef0123456789abcdef.dat").apply { writeText("x") }
        val namedSnapshot = File(dataDir, "backup-wallet-1.dat").apply { writeText("x") }
        val config = File(dataDir, "stohn.conf").apply { writeText("keep") }
        val otherCacheName = File(dataDir, "wallet-import-1700000000000.dat").apply { writeText("keep") }
        val wrongExtension = File(dataDir, "backup-not-a-snapshot.txt").apply { writeText("keep") }
        val emptyName = File(dataDir, "backup-.dat").apply { writeText("keep") }
        val tooLong = File(dataDir, "backup-${"a".repeat(81)}.dat").apply { writeText("keep") }
        val nestedDir = File(dataDir, "wallets").apply { mkdirs() }
        val nestedSnapshot = File(nestedDir, "backup-nested.dat").apply { writeText("keep") }

        val removed = BackupStagingCleanup.purgeCoreSnapshots(dataDir)

        assertEquals(2, removed)
        assertFalse(snapshot.exists())
        assertFalse(namedSnapshot.exists())
        assertTrue(config.isFile)
        assertTrue(otherCacheName.isFile)
        assertTrue(wrongExtension.isFile)
        assertTrue(emptyName.isFile)
        assertTrue(tooLong.isFile)
        assertTrue(nestedSnapshot.isFile)
    }

    @Test
    fun `purgeCoreSnapshots refuses a symlink and leaves its target untouched`() {
        val dataDir = temp.newFolder("stohn-data")
        val outside = temp.newFolder("snapshot-target")
        val valuable = File(outside, "wallet.dat").apply { writeText("keep") }
        val link = File(dataDir, "backup-link.dat").toPath()
        Files.createSymbolicLink(link, valuable.toPath())
        val failures = mutableListOf<String>()

        val removed = BackupStagingCleanup.purgeCoreSnapshots(dataDir) { failed, _ -> failures += failed.name }

        assertEquals("a symlink must not count as removed", 0, removed)
        assertTrue("the symlink must be reported", failures.contains("backup-link.dat"))
        assertTrue("the symlink target must be untouched", valuable.isFile)
        assertEquals("keep", valuable.readText())
    }

    @Test
    fun `purgeCoreSnapshots on an absent data directory frees nothing`() {
        assertEquals(0, BackupStagingCleanup.purgeCoreSnapshots(File(temp.root, "missing")))
    }

    @Test
    fun `purgeMigrationWorkspaces removes only stale wallet workspaces and keeps other data`() {
        val dataDir = temp.newFolder("stohn-data")
        val inspect = File(dataDir, "migration-inspect-${java.util.UUID.randomUUID()}").apply {
            mkdirs()
            File(this, "wallet.dat").writeText("plaintext wallet copy")
        }
        val import = File(dataDir, "migration-import-${java.util.UUID.randomUUID()}").apply {
            mkdirs()
            File(this, "wallet.dump").writeText("dump")
            File(this, "testnet3").mkdirs()
            File(this, "testnet3/wallet.dat").writeText("plaintext wallet copy")
        }
        val config = File(dataDir, "stohn.conf").apply { writeText("keep") }
        val walletFile = File(dataDir, "wallet.dat").apply { writeText("keep") }
        val wrongPrefix = File(dataDir, "migration-other-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val wrongShape = File(dataDir, "migration-inspect-not-a-uuid").apply { mkdirs() }
        val snapshot = File(dataDir, "backup-0123456789abcdef0123456789abcdef.dat").apply { writeText("keep") }

        val removed = BackupStagingCleanup.purgeMigrationWorkspaces(dataDir)

        assertEquals(2, removed)
        assertFalse(inspect.exists())
        assertFalse(import.exists())
        assertTrue(config.isFile)
        assertTrue(walletFile.isFile)
        assertTrue(wrongPrefix.isDirectory)
        assertTrue(wrongShape.isDirectory)
        assertTrue(snapshot.isFile)
    }

    @Test
    fun `purgeMigrationWorkspaces refuses a symlink and leaves its target untouched`() {
        val dataDir = temp.newFolder("stohn-data")
        val outside = temp.newFolder("workspace-target")
        val valuable = File(outside, "wallet.dat").apply { writeText("keep") }
        val link = File(dataDir, "migration-import-${java.util.UUID.randomUUID()}").toPath()
        Files.createSymbolicLink(link, outside.toPath())
        val failures = mutableListOf<String>()

        val removed = BackupStagingCleanup.purgeMigrationWorkspaces(dataDir) { failed, _ ->
            failures += failed.name
        }

        assertEquals("a symlink must not count as removed", 0, removed)
        assertTrue("the symlink must be reported", failures.contains(link.fileName.toString()))
        assertTrue("the symlink target must be untouched", valuable.isFile)
        assertEquals("keep", valuable.readText())
    }

    @Test
    fun `purgeMigrationWorkspaces on an absent data directory frees nothing`() {
        assertEquals(0, BackupStagingCleanup.purgeMigrationWorkspaces(File(temp.root, "missing")))
    }

    @Test
    fun `purge refuses a hidden BackupCrypto temp symlink and leaves its target untouched`() {
        val outside = temp.newFolder("outside")
        val valuable = File(outside, "valuable.txt").apply { writeText("keep") }
        val name = ".stohn-backup-1700000000000.dat.01234567-89ab-cdef-0123-456789abcdef.part"
        Files.createSymbolicLink(File(temp.root, name).toPath(), outside.toPath())
        val failures = mutableListOf<String>()

        val removed = BackupStagingCleanup.purge(temp.root) { failed, _ -> failures += failed.name }

        assertEquals("a symlink must not count as removed", 0, removed)
        assertTrue("the symlink must be reported", failures.contains(name))
        assertTrue("the symlink target must be untouched", valuable.isFile)
        assertEquals("keep", valuable.readText())
    }

    @Test
    fun `purge removes a staging directory without following a symlink inside it`() {
        val outside = temp.newFolder("outside")
        val valuable = File(outside, "wallet.dat").apply { writeText("keep") }
        val staging = File(temp.root, "stohn-backup-staging-link").apply { mkdirs() }
        Files.createSymbolicLink(File(staging, "link").toPath(), outside.toPath())

        val removed = BackupStagingCleanup.purge(temp.root)

        assertEquals(1, removed)
        assertFalse(staging.exists())
        assertTrue("a symlink inside staging must not lead to its target", valuable.isFile)
        assertEquals("keep", valuable.readText())
    }
}
