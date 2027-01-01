package org.stohncoin.wallet.runtime

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.util.zip.GZIPOutputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Hostile-archive tests for [RuntimeInstaller].
 *
 * Each test builds an archive that tries one class of attack and asserts that extraction
 * refuses it (or, for an encoded name, stays inside the extraction root). Nothing here
 * may leave a partial tree behind.
 */
class RuntimeInstallerHostileArchiveTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private sealed class Member(val name: String) {
        class Dir(name: String) : Member(name)
        class Regular(name: String, val bytes: ByteArray) : Member(name)
        class Link(name: String, val target: String) : Member(name)
        class HardLink(name: String, val target: String) : Member(name)
    }

    private fun xzArchive(entries: List<Member>): File {
        val file = temporaryFolder.newFile("hostile-${System.nanoTime()}.tar.xz")
        XZOutputStream(FileOutputStream(file), LZMA2Options()).use { xz ->
            TarArchiveOutputStream(xz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                entries.forEach { member ->
                    val entry = when (member) {
                        is Member.Dir -> TarArchiveEntry(member.name)
                        is Member.Regular -> TarArchiveEntry(member.name).also { it.size = member.bytes.size.toLong() }
                        is Member.Link -> TarArchiveEntry(member.name, TarConstants.LF_SYMLINK).also { it.linkName = member.target }
                        is Member.HardLink -> TarArchiveEntry(member.name, TarConstants.LF_LINK).also { it.linkName = member.target }
                    }
                    tar.putArchiveEntry(entry)
                    if (member is Member.Regular) tar.write(member.bytes)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
        return file
    }

    private fun gzArchive(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(gzip).use { tar ->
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

    private fun elf(): ByteArray = byteArrayOf(0x7f, 0x45, 0x4c, 0x46)

    // --- traversal ---

    @Test
    fun `a parent traversal entry is refused`() {
        val archive = xzArchive(listOf(Member.Regular("../escape.txt", byteArrayOf(1))))
        val out = temporaryFolder.newFolder("traversal")
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeInstaller.extractTarXz(archive, out)
        }
        assertFalse(File(out, "escape.txt").exists())
    }

    @Test
    fun `a nested traversal entry is refused`() {
        val archive = xzArchive(listOf(Member.Regular("a/../../escape.txt", byteArrayOf(1))))
        val out = temporaryFolder.newFolder("traversal-nested")
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeInstaller.extractTarXz(archive, out)
        }
    }

    @Test
    fun `a backslash encoded traversal entry is refused`() {
        val archive = xzArchive(listOf(Member.Regular("..\\..\\etc\\passwd", byteArrayOf(1))))
        val out = temporaryFolder.newFolder("traversal-backslash")
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeInstaller.extractTarXz(archive, out)
        }
    }

    // --- absolute paths ---

    @Test
    fun `an absolute entry path is refused`() {
        val archive = xzArchive(listOf(Member.Regular("/etc/passwd", byteArrayOf(1))))
        val out = temporaryFolder.newFolder("absolute")
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeInstaller.extractTarXz(archive, out)
        }
    }

    // --- encoded paths ---

    @Test
    fun `an encoded traversal name stays inside the extraction root`() {
        val root = temporaryFolder.newFolder("encoded-root")
        val base = root.canonicalFile
        val name = "%2e%2e%2fetc%2fpasswd"
        val path = RuntimeInstaller.safeArchivePath(name)
        val destination = RuntimeInstaller.safeDestination(root, path)
        assertTrue(
            "encoded traversal must not escape: ${destination.path}",
            destination.path == base.path || destination.path.startsWith(base.path + File.separator)
        )
    }

    @Test
    fun `a backslash is normalised before the containment check`() {
        val root = temporaryFolder.newFolder("backslash-root")
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeInstaller.safeArchivePath("..\\..\\outside")
        }
    }

    // --- symlink chains ---

    @Test
    fun `a symlink chain that climbs out is refused`() {
        val root = temporaryFolder.newFolder("symlink-chain")
        val outside = temporaryFolder.newFolder("outside-chain")
        // chain: link -> .., then a child through it
        Files.createSymbolicLink(File(root, "up").toPath(), File("..").toPath())
        val failure = runCatching { RuntimeInstaller.safeDestination(root, "up/${outside.name}/x") }.exceptionOrNull()
        // safeDestination follows the existing symlink and must refuse the escape
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun `an archive symlink that escapes the rootfs is refused`() {
        val archive = xzArchive(
            listOf(
                Member.Dir("./"),
                Member.Link("./escape", "../../../../../../etc/passwd")
            )
        )
        val out = temporaryFolder.newFolder("symlink-escape")
        val failure = runCatching { RuntimeInstaller.extractTarXz(archive, out) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun `a hardlink target outside the rootfs is refused`() {
        val archive = xzArchive(
            listOf(
                Member.Dir("./"),
                Member.Regular("./usr/bin/dash", elf()),
                Member.HardLink("./escape", "../../../../../../etc/passwd")
            )
        )
        val out = temporaryFolder.newFolder("hardlink-escape")
        val failure = runCatching { RuntimeInstaller.extractTarXz(archive, out) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    // --- duplicate entries ---

    @Test
    fun `a duplicate archive entry is refused`() {
        val archive = xzArchive(
            listOf(
                Member.Dir("./"),
                Member.Regular("./bin/sh", elf()),
                Member.Regular("./bin/sh", elf())
            )
        )
        val out = temporaryFolder.newFolder("duplicate")
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeInstaller.extractTarXz(archive, out)
        }
    }

    @Test
    fun `a duplicate core entry is refused`() {
        val archiveBytes = gzArchive("stohncoind" to elf(), "stohncoind" to elf())
        val archive = temporaryFolder.newFile("core-dup.tar.gz").apply { writeBytes(archiveBytes) }
        val root = temporaryFolder.newFolder("core-root")
        val bin = File(root, "bin")
        val failure = runCatching { RuntimeInstaller.extractCore(archive, bin) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    // --- truncation ---

    @Test
    fun `a truncated archive is refused`() {
        val full = xzArchive(listOf(Member.Dir("./"), Member.Regular("./bin/sh", elf())))
        val truncated = temporaryFolder.newFile("truncated.tar.xz")
        val bytes = full.readBytes()
        truncated.writeBytes(bytes.copyOf(bytes.size - 64))
        val out = temporaryFolder.newFolder("truncated-out")
        val failure = runCatching { RuntimeInstaller.extractTarXz(truncated, out) }.exceptionOrNull()
        assertTrue("truncation must fail: $failure", failure != null)
    }

    // --- interrupted extraction ---

    @Test
    fun `a failed extraction leaves no temporary directory behind`() {
        val bad = xzArchive(
            listOf(
                Member.Dir("./"),
                Member.Regular("../escape.txt", byteArrayOf(1))
            )
        )
        val out = temporaryFolder.newFolder("interrupted-out")
        val temp = File(out.parentFile, out.name + ".extracting")
        val failure = runCatching { RuntimeInstaller.extractTarXz(bad, out) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException || failure is Exception)
        assertFalse("temp dir must be removed: $temp", temp.exists())
    }

    // --- replacement between verification and execution ---

    @Test
    fun `downloadVerified refuses to replace an existing directory target`() {
        val dir = temporaryFolder.newFolder("blocked-target")
        File(dir, "child").writeText("x")
        val body = "verified archive bytes".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val part = File(dir.parentFile, dir.name + ".part")
        val failure = runCatching {
            RuntimeInstaller.downloadVerified(
                "https://releases.example.invalid/core.tar.gz",
                dir,
                digest
            ) { url ->
                object : java.net.HttpURLConnection(java.net.URL(url)) {
                    override fun disconnect() = Unit
                    override fun usingProxy(): Boolean = false
                    override fun connect() = Unit
                    override fun getResponseCode(): Int = 200
                    override fun getHeaderField(name: String?): String? = null
                    override fun getContentLengthLong(): Long = body.size.toLong()
                    override fun getInputStream() = java.io.ByteArrayInputStream(body)
                }
            }
        }.exceptionOrNull()
        assertTrue("replacement failure expected: $failure", failure != null)
        assertFalse(part.exists())
    }

    @Test
    fun `a symlinked destination that escapes is refused`() {
        val root = temporaryFolder.newFolder("symlink-dest")
        val outside = temporaryFolder.newFolder("outside-dest")
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        val failure = runCatching { RuntimeInstaller.safeDestination(root, "escape/child") }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }
}
