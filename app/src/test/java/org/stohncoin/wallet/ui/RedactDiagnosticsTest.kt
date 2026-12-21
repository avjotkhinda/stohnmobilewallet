package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactDiagnosticsTest {

    @Test
    fun `hex runs of 32 or more characters are redacted`() {
        val hex = "0123456789abcdef0123456789abcdef"
        val text = "txid=$hex done"
        val redacted = redactDiagnostics(text)
        assertTrue(redacted.contains("[redacted-hex]"))
        assertFalse(redacted.contains(hex))
    }

    @Test
    fun `short hex runs are left alone`() {
        val text = "value=deadbeef"
        assertEquals(text, redactDiagnostics(text))
    }

    @Test
    fun `stohn addresses are redacted`() {
        val address = "Stoh" + "A".repeat(20) + "Wxyz"
        val text = "sent to $address"
        val redacted = redactDiagnostics(text)
        assertTrue(redacted.contains("Stoh…[redacted]"))
        assertFalse(redacted.contains(address))
    }

    @Test
    fun `aliases produce the same result`() {
        val text = "Stoh" + "A".repeat(20) + "Wxyz and 0123456789abcdef0123456789abcdef"
        assertEquals(redactDiagnostics(text), redact(text))
        assertEquals(redactDiagnostics(text), redactLogs(text))
        assertEquals(redactDiagnostics(text), redactForSharing(text))
    }

    @Test
    fun `plain text without secrets is unchanged`() {
        val text = "node started, 3 peers connected"
        assertEquals(text, redactDiagnostics(text))
    }
}
