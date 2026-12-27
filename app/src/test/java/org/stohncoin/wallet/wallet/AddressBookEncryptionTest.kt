package org.stohncoin.wallet.wallet

import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AddressBookEncryptionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun key(): javax.crypto.SecretKey {
        val gen = KeyGenerator.getInstance("AES")
        gen.init(256)
        return gen.generateKey()
    }

    private fun dir(): File = temporaryFolder.newFolder("enc-${System.nanoTime()}")

    @Test
    fun `an encrypted book round trips through the file`() {
        val labels = listOf(
            AddressBookLabel("SaddrAlice", "Alice"),
            AddressBookLabel("SaddrBob", "Bob's savings")
        )
        val folder = dir()
        val k = key()
        AddressBook.save(folder, labels, k)
        // On-disk bytes must not be readable plaintext.
        val raw = File(folder, "labels.json").readBytes()
        assertTrue("encrypted file must not contain plaintext JSON", !raw.toString(Charsets.UTF_8).contains("\"labels\""))
        val loaded = AddressBook.load(folder, k)
        assertEquals(labels, loaded.labels)
    }

    @Test
    fun `a tampered encrypted file is refused`() {
        val folder = dir()
        val k = key()
        AddressBook.save(folder, listOf(AddressBookLabel("SaddrA", "Plain")), k)
        val file = File(folder, "labels.json")
        val bytes = file.readBytes()
        // Flip a byte in the ciphertext region.
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        assertTrue(AddressBook.load(folder, k).labels.isEmpty())
    }

    @Test
    fun `a wrong key yields an empty book rather than crashing`() {
        val folder = dir()
        val k1 = key()
        val k2 = key()
        AddressBook.save(folder, listOf(AddressBookLabel("SaddrA", "Plain")), k1)
        assertTrue(AddressBook.load(folder, k2).labels.isEmpty())
    }

    @Test
    fun `a legacy plaintext file is still readable and migrated`() {
        val folder = dir()
        // Write a legacy plaintext book by hand.
        File(folder, "labels.json").writeText("""{"labels":[{"raw":"SaddrA","label":"Plain"}]}""")
        val k = key()
        val loaded = AddressBook.load(folder, k)
        assertEquals(listOf(AddressBookLabel("SaddrA", "Plain")), loaded.labels)
        // Migration should have rewritten the file as ciphertext.
        val raw = File(folder, "labels.json").readBytes()
        assertTrue("migrated file must not be plaintext", !raw.toString(Charsets.UTF_8).contains("\"labels\""))
        // And it must still load.
        assertEquals(listOf(AddressBookLabel("SaddrA", "Plain")), AddressBook.load(folder, k).labels)
    }

    @Test
    fun `a saved encrypted book is marked so its bytes are never sniffed as plaintext`() {
        val folder = dir()
        val k = key()
        AddressBook.save(folder, listOf(AddressBookLabel("SaddrA", "Plain")), k)
        val raw = File(folder, "labels.json").readBytes()
        // The format's marker, written ahead of the IV and the ciphertext.
        assertEquals("SAB1", String(raw.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals(listOf(AddressBookLabel("SaddrA", "Plain")), AddressBook.load(folder, k).labels)
        // Another key reads nothing: the marker says what the bytes are, not who may read them.
        assertTrue(AddressBook.load(folder, key()).labels.isEmpty())
    }

    @Test
    fun `a save with no key is refused instead of writing plaintext`() {
        val folder = dir()

        val failure = runCatching { AddressBook.save(folder, listOf(AddressBookLabel("SaddrA", "Plain"))) }

        assertTrue("a missing keystore key must fail the save", failure.isFailure)
        assertTrue("no file may be created", !File(folder, "labels.json").exists())
    }

    @Test
    fun `a save with no key never replaces an encrypted book`() {
        val folder = dir()
        val k = key()
        AddressBook.save(folder, listOf(AddressBookLabel("SaddrA", "Kept")), k)
        val file = File(folder, "labels.json")
        val before = file.readBytes()

        // Even the explicit plaintext-staging path refuses to overwrite ciphertext.
        val failure = runCatching {
            AddressBook.save(folder, listOf(AddressBookLabel("SaddrB", "New")), key = null, plaintextOk = true)
        }

        assertTrue("the write must fail", failure.isFailure)
        assertTrue("the encrypted file must be byte-for-byte unchanged", before.contentEquals(file.readBytes()))
        assertEquals(listOf(AddressBookLabel("SaddrA", "Kept")), AddressBook.load(folder, k).labels)
    }

    @Test
    fun `a valid encrypted file with a damaged body reports corruption`() {
        val folder = dir()
        val k = key()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12)
        cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal("not a labels document".toByteArray(Charsets.UTF_8))
        File(folder, "labels.json").writeBytes("SAB1".toByteArray(Charsets.US_ASCII) + iv + ciphertext)

        assertEquals(AddressBookLoadState.Corrupted, AddressBook.loadState(folder, k))
        assertTrue(AddressBook.load(folder, k).labels.isEmpty())
    }

    @Test
    fun `an unreadable book file reports corruption instead of crashing`() {
        val folder = dir()
        val file = File(folder, "labels.json")
        file.writeText("""{"labels":[]}""")
        if (!file.setReadable(false, false)) return
        try {
            assertEquals(AddressBookLoadState.Corrupted, AddressBook.loadState(folder, key()))
        } finally {
            file.setReadable(true, false)
        }
    }

    @Test
    fun `a plaintext book still loads when the migration save fails`() {
        val folder = dir()
        File(folder, "labels.json").writeText("""{"labels":[{"raw":"SaddrA","label":"Plain"}]}""")
        // A directory where the atomic write's temporary file would go makes the migration fail.
        File(folder, "labels.json.tmp").mkdirs()

        assertEquals(
            listOf(AddressBookLabel("SaddrA", "Plain")),
            AddressBook.load(folder, key()).labels
        )
    }

    @Test
    fun `each network and wallet has its own address book and the old book is claimed once`() {
        val files = temporaryFolder.newFolder("scoped-files")
        val legacyDir = File(files, "addressbook").apply { mkdirs() }
        AddressBook.save(
            legacyDir,
            listOf(AddressBookLabel("SaddrOld", "Old name")),
            plaintextOk = true
        )

        val walletA = AddressBook.scopedDir(files, "MAINNET", "wallet-a", claimLegacy = true)
        assertEquals(listOf(AddressBookLabel("SaddrOld", "Old name")), AddressBook.load(walletA).labels)
        assertFalse("the old shared book is moved away after one wallet claims it", File(legacyDir, "labels.json").exists())

        val walletB = AddressBook.scopedDir(files, "MAINNET", "wallet-b", claimLegacy = true)
        assertTrue("a second wallet must not see the first wallet's labels", AddressBook.load(walletB).labels.isEmpty())
        assertNotEquals(walletA, walletB)
        assertNotEquals(
            "the same wallet name on another network uses another book",
            walletA,
            AddressBook.scopedDir(files, "TESTNET", "wallet-a")
        )
    }

    @Test
    fun `a failed legacy move leaves the old book unclaimed`() {
        val files = temporaryFolder.newFolder("move-fails-files")
        val legacyDir = File(files, "addressbook").apply { mkdirs() }
        AddressBook.save(
            legacyDir,
            listOf(AddressBookLabel("SaddrOld", "Old name")),
            plaintextOk = true
        )
        val legacyFile = File(legacyDir, "labels.json")
        val original = legacyFile.readBytes()

        val walletA = AddressBook.scopedDir(files, "MAINNET", "wallet-a", claimLegacy = true) { _, target ->
            // Simulate a move that creates a partial target before it fails.
            target.writeText("partial")
            throw java.io.IOException("move failed")
        }

        assertTrue("the old shared book must stay intact after a failed move", legacyFile.isFile)
        assertTrue("the old shared book must keep its bytes", original.contentEquals(legacyFile.readBytes()))
        assertFalse("a failed move must not leave a claimed copy", File(walletA, "labels.json").exists())
        assertTrue("the failed wallet must not see the old labels", AddressBook.load(walletA).labels.isEmpty())

        val walletB = AddressBook.scopedDir(files, "MAINNET", "wallet-b", claimLegacy = true)
        assertEquals(
            listOf(AddressBookLabel("SaddrOld", "Old name")),
            AddressBook.load(walletB).labels
        )
        assertFalse("the old shared book moves away after one wallet claims it", legacyFile.exists())
    }

    @Test
    fun `a wallet name cannot escape its address book directory`() {
        val files = temporaryFolder.newFolder("escape-files")
        val dir = AddressBook.scopedDir(files, "MAINNET", "../escape")

        val root = File(files, "addressbook").canonicalFile
        assertEquals(root, dir.canonicalFile.parentFile?.parentFile)
        assertTrue("the scoped directory must stay under the address book root", dir.canonicalPath.startsWith(root.canonicalPath))
    }

    @Test
    fun `an encrypted book whose first byte looks like plaintext is still read`() {
        val folder = dir()
        val k = key()
        // A file written before the marker existed: nothing separates it from a plaintext book except
        // the parse that follows. One encrypted book in 256 begins with '{', because its first bytes
        // are a random IV - and the reader used to believe that byte and return an empty book.
        val payload = """{"labels":[{"raw":"SaddrA","label":"Plain"}]}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12)
        iv[0] = '{'.code.toByte()
        cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
        File(folder, "labels.json").writeBytes(iv + ciphertext)

        assertEquals(listOf(AddressBookLabel("SaddrA", "Plain")), AddressBook.load(folder, k).labels)
        // Read with the wrong key, or none, it is empty rather than a described-book.
        assertTrue(AddressBook.load(folder, null).labels.isEmpty())
        assertTrue(AddressBook.load(folder, key()).labels.isEmpty())
    }
}
