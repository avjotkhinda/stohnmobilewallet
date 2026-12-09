package org.stohncoin.wallet.security

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * UTF-8 bytes from a caller-owned [CharArray], without the `String(chars)` detour.
 *
 * This is depth, not protection. Compose's text fields take and return a [String], so the typed
 * passkey or PIN already exists as an immutable copy that nothing can wipe. All this helper does is
 * keep a derivation path from adding one more such copy: the caller wipes the bytes it gets back.
 *
 * Shared by [PinHasher] and `Scrypt` so both paths agree on one detail that must not drift: the
 * encoder replaces malformed surrogates exactly as `String.getBytes(UTF_8)` does, so a record or a
 * backup container written by an earlier release still derives the same bytes.
 */
internal object Utf8Chars {
    fun toBytes(chars: CharArray): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .encode(CharBuffer.wrap(chars))
        return try {
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } finally {
            wipe(encoded)
        }
    }

    /**
     * Clears the encoder's own buffer after its bytes are copied. The copy above is the one the
     * caller wipes; this is the second copy the encoder makes for itself, which would otherwise
     * hold the encoded PIN or passphrase in the heap until the collector happens to reclaim it.
     */
    private fun wipe(buffer: ByteBuffer) {
        if (buffer.hasArray()) {
            buffer.array().fill(0)
        } else {
            for (index in 0 until buffer.capacity()) buffer.put(index, 0)
        }
        buffer.clear()
    }
}
