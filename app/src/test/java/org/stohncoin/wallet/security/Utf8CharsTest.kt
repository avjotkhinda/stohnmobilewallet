package org.stohncoin.wallet.security

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * `Utf8Chars` exists so a KDF never builds a `String` of a secret. It must still produce exactly
 * the bytes `String.getBytes(UTF_8)` produced before it was extracted: a record or a backup
 * container written by an earlier release stops opening otherwise.
 *
 * A PIN is always digits, so the PIN tests never reach the malformed-input rule. These cases do.
 */
class Utf8CharsTest {
    @Test
    fun `matches the String encoder for text and for malformed surrogates`() {
        val cases = mapOf(
            "ordinary text" to "correct horse".toCharArray(),
            "umlaut" to "p\u00e4ssw\u00f6rd".toCharArray(),
            "valid pair above the basic plane" to "\uD83D\uDD11".toCharArray(),
            "lone high surrogate" to charArrayOf('\uD800'),
            "lone low surrogate" to charArrayOf('\uDC00'),
            "reversed pair" to charArrayOf('\uDC00', '\uD800'),
            "surrogate between letters" to "ab\uD800cd".toCharArray()
        )

        cases.forEach { (name, chars) ->
            assertArrayEquals(
                "$name: the KDF bytes must equal String.getBytes(UTF_8)",
                String(chars).toByteArray(Charsets.UTF_8),
                Utf8Chars.toBytes(chars)
            )
        }
    }

    @Test
    fun `a malformed surrogate becomes the question mark the JVM substitutes`() {
        assertArrayEquals("?".toByteArray(Charsets.UTF_8), Utf8Chars.toBytes(charArrayOf('\uD800')))
        assertArrayEquals("?".toByteArray(Charsets.UTF_8), Utf8Chars.toBytes(charArrayOf('\uDC00')))
    }

    @Test
    fun `a valid pair is encoded whole instead of replaced`() {
        // U+1F511 is one code point in four UTF-8 bytes; two replacement marks would be two bytes.
        assertArrayEquals(
            byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x94.toByte(), 0x91.toByte()),
            Utf8Chars.toBytes("\uD83D\uDD11".toCharArray())
        )
    }

    @Test
    fun `empty input encodes to no bytes`() {
        assertArrayEquals(ByteArray(0), Utf8Chars.toBytes(CharArray(0)))
    }
}
