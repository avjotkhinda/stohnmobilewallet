package org.stohncoin.wallet.security

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinHasherTest {
    private val iterations = PinHasher.MIN_ITERATIONS

    @Test
    fun saltedRecordRoundTrips() {
        val record = PinHasher.hash("1234".toCharArray(), iterations = iterations)
        assertTrue("record must carry the KDF parameters", record.startsWith("pbkdf2-sha256\$"))
        assertTrue(PinHasher.verify("1234".toCharArray(), record))
        assertFalse(PinHasher.verify("4321".toCharArray(), record))
    }

    @Test
    fun identicalPinsProduceDifferentRecords() {
        val first = PinHasher.hash("1234".toCharArray(), iterations = iterations)
        val second = PinHasher.hash("1234".toCharArray(), iterations = iterations)
        assertNotEquals("a shared salt would let one rainbow table cover every device", first, second)
        assertTrue(PinHasher.verify("1234".toCharArray(), first))
        assertTrue(PinHasher.verify("1234".toCharArray(), second))
    }

    @Test
    fun legacyUnsaltedDigestStillVerifiesAndIsFlaggedForUpgrade() {
        val legacy = PinHasher.legacySha256Hex("2468".toCharArray())
        assertTrue(PinHasher.isLegacy(legacy))
        assertTrue(PinHasher.verify("2468".toCharArray(), legacy))
        assertFalse(PinHasher.verify("8642".toCharArray(), legacy))
        assertFalse(
            "a PBKDF2 record must not be treated as legacy",
            PinHasher.isLegacy(PinHasher.hash("2468".toCharArray(), iterations = iterations))
        )
    }

    @Test
    fun theLegacyDigestIsTheOneEarlierReleasesStored() {
        // Stored by the release that hashed the PIN's UTF-8 bytes before upgrading to PBKDF2. If
        // this changes, a PIN set by that release stops unlocking and its owner is locked out.
        val stored = "a1fb4e703a9ef1fa4936801721ff285a97ac85330856674412e054892afe6972"
        assertEquals(stored, PinHasher.legacySha256Hex("2468".toCharArray()))
        assertTrue("a legacy record from the field must still verify", PinHasher.verify("2468".toCharArray(), stored))
    }

    /**
     * The legacy digest hashed `String(pin).getBytes(UTF_8)`. A PIN is digits today, so the malformed
     * path is unreachable from the lock screen, but the digest is what an older release recorded: this
     * compares the helper against the String path instead of against itself.
     */
    @Test
    fun theLegacyDigestOfAMalformedPinMatchesTheStringDigest() {
        val loneSurrogate = charArrayOf('\uD800')
        val asTheOldReleaseHashed = MessageDigest.getInstance("SHA-256")
            .digest(String(loneSurrogate).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        assertEquals(asTheOldReleaseHashed, PinHasher.legacySha256Hex(loneSurrogate))
        assertEquals(PinHasher.legacySha256Hex(charArrayOf('?')), PinHasher.legacySha256Hex(loneSurrogate))
        assertTrue("a record written for that PIN must still verify", PinHasher.verify(loneSurrogate, asTheOldReleaseHashed))
    }

    @Test
    fun malformedRecordsAreRejected() {
        val records = listOf(
            null,
            "",
            "   ",
            "garbage",
            "pbkdf2-sha256\$" + iterations + "\$not-base64\$not-base64",
            // iteration count below the floor must not be honoured
            "pbkdf2-sha256\$1000\$AAAAAAAAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            // wrong salt length
            "pbkdf2-sha256\$" + iterations + "\$AAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        )
        records.forEach { record ->
            assertFalse("must reject: $record", PinHasher.verify("1234".toCharArray(), record))
        }
    }

    @Test
    fun emptyPinIsNeverAccepted() {
        assertFalse(PinHasher.verify(CharArray(0), PinHasher.hash("1234".toCharArray(), iterations = iterations)))
    }
}
