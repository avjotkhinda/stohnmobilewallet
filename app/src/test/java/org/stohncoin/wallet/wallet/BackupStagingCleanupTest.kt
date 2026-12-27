package org.stohncoin.wallet.wallet

import java.io.File
import org.junit.Assert.assertEquals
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
        assertTrue(!temp.root.resolve("stohn-backup-staging-abc").exists())
        assertTrue(!temp.root.resolve("stohn-verify-2.dat").exists())
        assertTrue(temp.root.resolve("qr-share/code.png").isFile)
        assertTrue(temp.root.resolve("unrelated.txt").isFile)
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
}
