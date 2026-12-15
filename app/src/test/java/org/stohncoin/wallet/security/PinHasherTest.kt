package org.stohncoin.wallet.security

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
    fun unsaltedSha256RecordsAreRejected() {
        // No public release stored the old digest, so the reader is gone: such a record must not
        // open the lock.
        val oldDigest = "a1fb4e703a9ef1fa4936801721ff285a97ac85330856674412e054892afe6972"
        assertFalse(PinHasher.verify("2468".toCharArray(), oldDigest))
    }

    @Test
    fun malformedRecordsAreRejected() {
        val records = listOf(
            null,
            "",
            "   ",
            "garbage",
            // An unsalted SHA-256 digest of the PIN is no longer an accepted record.
            "a1fb4e703a9ef1fa4936801721ff285a97ac85330856674412e054892afe6972",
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
