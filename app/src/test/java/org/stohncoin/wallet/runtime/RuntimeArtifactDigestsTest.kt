package org.stohncoin.wallet.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
 *
 * Reuse is proven without file permissions, so the test does not need a non-root user or a POSIX
 * mode. The cache is keyed on path, size and modification time, so the replacement bytes keep the
 * length and the time the same: only a real read can see them, and a reused digest cannot.
 */
class RuntimeArtifactDigestsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun setUp() = RuntimeArtifactDigests.clear()

    private fun library(name: String, bytes: ByteArray = ByteArray(4_096) { 3 }): File =
        temporaryFolder.newFile(name).apply { writeBytes(bytes) }

    /**
     * Replaces the bytes of [file] with [bytes] while keeping the length and the modification time
     * the cache is keyed on. After this, a direct hash sees the new bytes, but the cache key still
     * matches its entry, so a recomputation would return a different value while reuse returns the
     * old one.
     */
    private fun replaceKeepingIdentity(file: File, bytes: ByteArray) {
        val size = file.length()
        val modifiedAt = file.lastModified()
        require(bytes.size.toLong() == size) { "the replacement must have the same length" }
        file.writeBytes(bytes)
        check(file.setLastModified(modifiedAt)) { "the file system refused to restore the time" }
        // The proof is only valid if the cache key really stayed the same. If the swap moved the
        // size or the time, fail here instead of letting a cache miss look like reuse.
        check(file.length() == size) { "the size changed; the cache key would not match" }
        check(file.lastModified() == modifiedAt) { "the time was not restored; the cache key would not match" }
    }

    @Test
    fun `the digest matches a direct hash of the same bytes`() {
        val file = library("libproot.so", ByteArray(2_048) { it.toByte() })

        assertEquals(artifactSha256(file), RuntimeArtifactDigests.sha256(file))
    }

    @Test
    fun `a second check of the same file reuses the digest`() {
        // This is the change: one read for the installer and the launcher together, not two. The
        // bytes are swapped for different ones of the same length and the time is put back, so a
        // re-read would return a different digest and only reuse can return the first one.
        val file = library("libtalloc.so", ByteArray(4_096) { 1 })
        val first = RuntimeArtifactDigests.sha256(file)

        replaceKeepingIdentity(file, ByteArray(4_096) { 2 })
        assertNotEquals("the bytes really did change", first, artifactSha256(file))

        val second = RuntimeArtifactDigests.sha256(file)
        assertEquals("the cached digest must be reused", first, second)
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
        // reusing a stale digest. The bytes change while the cache key stays the same, so the
        // answer names which happened: the new digest if it read again, the old one if it did not.
        val file = library("libproot-loader.so", ByteArray(2_048) { 4 })
        val first = RuntimeArtifactDigests.sha256(file)

        replaceKeepingIdentity(file, ByteArray(2_048) { 5 })
        val changed = artifactSha256(file)
        assertNotEquals("the direct hash must see the new bytes", first, changed)

        RuntimeArtifactDigests.clear()
        val after = RuntimeArtifactDigests.sha256(file)
        assertEquals("clearing must force a re-read of the new bytes", changed, after)
        assertNotEquals("the stale digest must not survive the clear", first, after)
    }
}
