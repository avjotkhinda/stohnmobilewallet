package org.stohncoin.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareInlineTextTest {

    @Test
    fun `small text is passed through unchanged`() {
        val text = "node started, 3 peers connected"
        assertEquals(text, shareInlineText(text, "node-diagnostics.txt"))
    }

    @Test
    fun `text at the limit is passed through unchanged`() {
        val text = "a".repeat(MAX_INLINE_SHARE_CHARS)
        assertEquals(text, shareInlineText(text, "node-diagnostics.txt"))
    }

    @Test
    fun `text over the limit becomes the attached-file note`() {
        val text = "a".repeat(MAX_INLINE_SHARE_CHARS + 1)
        assertEquals("node-diagnostics.txt is attached.", shareInlineText(text, "node-diagnostics.txt"))
    }
}
