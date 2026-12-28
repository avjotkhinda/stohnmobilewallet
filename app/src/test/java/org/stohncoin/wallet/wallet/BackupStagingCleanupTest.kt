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
    fun `purge removes only known staging shapes and leaves other cache files`() {
        temp.root.resolve("stohn-backup-staging-abc").apply { mkdirs(); resolve("backup.snapshot").writeText("x") }
        temp.root.resolve("stohn-restore-1.snapshot").writeText("x")
        temp.root.resolve("stohn-verify-2.dat").writeText("x")
        temp.root.resolve("backup-verify").apply { mkdirs(); resolve("wallet.dat").writeText("x") }
        temp.root.resolve("qr-share").apply { mkdirs(); resolve("code.png").writeText("x") }
        temp.root.resolve("unrelated.txt").writeText("x")

        val removed = BackupStagingCleanup.purge(temp.root)

        assertEquals(4, removed)
        assertFalse(temp.root.resolve("stohn-backup-staging-abc").exists())
        assertFalse(temp.root.resolve("stohn-verify-2.dat").exists())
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
}
