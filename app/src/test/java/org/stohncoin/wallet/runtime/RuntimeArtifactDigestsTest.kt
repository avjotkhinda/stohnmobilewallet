package org.stohncoin.wallet.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The digest cache the installer and the launcher share.
 *
 * Hashing a PRoot library reads tens of megabytes, and the launch path used to read the same four
 * libraries again on every start. The cache may only remove that second read, never the check: the
 * pin is compared on every call, and a file that changed is read again.
 */
class RuntimeArtifactDigestsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun setUp() = RuntimeArtifactDigests.clear()

    private fun library(name: String, bytes: ByteArray = ByteArray(4_096) { 3 }): File =
        temporaryFolder.newFile(name).apply { writeBytes(bytes) }

    @Test
    fun `the digest matches a direct hash of the same bytes`() {
        val file = library("libproot.so", ByteArray(2_048) { it.toByte() })

        assertEquals(artifactSha256(file), RuntimeArtifactDigests.sha256(file))
    }

    @Test
    fun `a second check of the same file reuses the digest`() {
        // This is the change: one read for the installer and the launcher together, not two. The
        // file is made unreadable after the first hash, so any re-read would throw; returning the
        // cached digest proves the second call reused it instead.
        val file = library("libtalloc.so")
        val first = RuntimeArtifactDigests.sha256(file)

        file.setReadable(false)
        try {
            val second = RuntimeArtifactDigests.sha256(file)
            assertEquals("the cached digest must be reused", first, second)
        } finally {
            file.setReadable(true)
        }
    }

    @Test
    fun `a rewritten file is hashed again`() {
        // A replaced library must never inherit the digest of the file it replaced.
        val file = library("libandroid-shmem.so", "first version".toByteArray())
        val before = RuntimeArtifactDigests.sha256(file)

        file.writeText("a different, longer version of the same library")

        val after = RuntimeArtifactDigests.sha256(file)
        assertNotEquals("a changed file must not keep the old digest", before, after)
    }

    @Test
    fun `clearing forgets every digest`() {
        // After clear() the cache is empty, so the next call must read the file again instead of
        // reusing a stale digest. The file is made unreadable first; a reused digest would return
        // without reading and succeed, while a re-read throws.
        val file = library("libproot-loader.so", "loader".toByteArray())
        RuntimeArtifactDigests.sha256(file)

        RuntimeArtifactDigests.clear()
        file.setReadable(false)
        try {
            RuntimeArtifactDigests.sha256(file)
            fail("clearing must force a re-read, which cannot succeed on an unreadable file")
        } catch (t: Throwable) {
            assertTrue("a re-read must be attempted", t is java.io.IOException || t is SecurityException)
        } finally {
            file.setReadable(true)
        }
    }
}