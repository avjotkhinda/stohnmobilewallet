package org.stohncoin.wallet.wallet

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.stohncoin.wallet.security.Utf8Chars

/**
 * scrypt (RFC 7914), used as the backup-container key derivation function from container v2.
 *
 * The point of scrypt over PBKDF2 is memory hardness: an attacker with a GPU can run PBKDF2
 * iterations cheaply, but each scrypt guess must also fill 128 * N * r bytes, which is why the
 * backup container uses N = 2^16, r = 8 (64 MiB per guess) from container v3, and N = 2^15 for the
 * v2 containers that stay readable.
 *
 * [derive] takes the passphrase as a caller-owned `CharArray` and encodes it to UTF-8 bytes without
 * a `String` detour. That is depth, not protection: Compose hands the backup screen a `String` that
 * cannot be wiped, and that `String` remains the master copy of the passphrase for as long as the
 * field holds it. The encoder only keeps this path from adding another unwipeable copy.
 *
 * JCE has no scrypt provider on Android, so the algorithm is implemented here and pinned by the
 * RFC 7914 test vectors in `ScryptTest`. Nothing else in the app depends on this class.
 */
object Scrypt {
    private const val BLOCK_BYTES = 64
    private const val HMAC = "HmacSHA256"

    /**
     * Hard ceiling on the ROMix array (128 * N * r bytes), checked before a byte is allocated.
     * The production profile uses 64 MiB, so the budget leaves room for a legitimate future bump
     * while making a hostile parameter set fail instead of exhausting the heap.
     */
    private const val MAX_MEMORY_BYTES = 128L * 1024 * 1024

    /**
     * Derives [length] bytes from [password] and [salt]. [n] must be a power of two above 2.
     * Rejects parameters outside sane ranges so a hostile file cannot ask for gigabytes of memory.
     */
    fun derive(password: CharArray, salt: ByteArray, n: Int, r: Int, p: Int, length: Int): ByteArray {
        require(password.isNotEmpty()) { "scrypt password must not be empty" }
        require(n > 2 && Integer.bitCount(n) == 1) { "scrypt N must be a power of two above 2" }
        require(r in 1..32) { "scrypt r is out of range" }
        require(p in 1..16) { "scrypt p is out of range" }
        require(length in 1..1024) { "scrypt output length is out of range" }
        require(128L * n * r <= MAX_MEMORY_BYTES) { "scrypt parameters exceed the memory budget" }
        val passwordBytes = Utf8Chars.toBytes(password)
        try {
            val blockLength = 128 * r
            val blocks = pbkdf2(passwordBytes, salt, p * blockLength)
            try {
                for (i in 0 until p) {
                    val offset = i * blockLength
                    val mixed = romix(blocks.copyOfRange(offset, offset + blockLength), n, r)
                    System.arraycopy(mixed, 0, blocks, offset, blockLength)
                    mixed.fill(0)
                }
                return pbkdf2(passwordBytes, blocks, length)
            } finally {
                // Wiped on the failure path too: a refused or aborted derivation must not leave a
                // full key schedule in the heap for the collector to find later.
                blocks.fill(0)
            }
        } finally {
            passwordBytes.fill(0)
        }
    }

    private fun romix(block: ByteArray, n: Int, r: Int): ByteArray {
        val blockLength = 128 * r
        val scratch = ByteArray(n * blockLength)
        // The caller hands over a private copy of the input block, so it becomes the first
        // working buffer without another copy.
        val x = block
        val y = ByteArray(blockLength)
        val chain = ByteArray(BLOCK_BYTES)
        val state = IntArray(16)
        val original = IntArray(16)
        var current = x
        var next = y
        try {
            for (i in 0 until n) {
                System.arraycopy(current, 0, scratch, i * blockLength, blockLength)
                blockMix(current, next, chain, state, original, r)
                val swap = current
                current = next
                next = swap
            }
            for (i in 0 until n) {
                val j = (readLongLe(current, (2 * r - 1) * BLOCK_BYTES) and (n - 1).toLong()).toInt()
                val offset = j * blockLength
                for (k in 0 until blockLength) current[k] = (current[k].toInt() xor scratch[offset + k].toInt()).toByte()
                blockMix(current, next, chain, state, original, r)
                val swap = current
                current = next
                next = swap
            }
            return current
        } finally {
            scratch.fill(0)
            chain.fill(0)
            state.fill(0)
            original.fill(0)
            // Wipe the working buffer that is not returned; the caller wipes the result.
            if (current === x) y.fill(0) else x.fill(0)
        }
    }

    /**
     * BlockMix into a reusable output buffer. The two 1 KiB scratch buffers and the Salsa state
     * arrays are allocated once per derivation, not once per iteration, so the 64 MiB array is the
     * only large allocation and the hot loop does not churn the heap.
     */
    private fun blockMix(
        input: ByteArray,
        output: ByteArray,
        chain: ByteArray,
        state: IntArray,
        original: IntArray,
        r: Int
    ) {
        System.arraycopy(input, (2 * r - 1) * BLOCK_BYTES, chain, 0, BLOCK_BYTES)
        for (i in 0 until 2 * r) {
            val inputOffset = i * BLOCK_BYTES
            for (k in 0 until BLOCK_BYTES) {
                chain[k] = (chain[k].toInt() xor input[inputOffset + k].toInt()).toByte()
            }
            salsa208(chain, state, original)
            val target = if (i % 2 == 0) (i / 2) * BLOCK_BYTES else (r + i / 2) * BLOCK_BYTES
            System.arraycopy(chain, 0, output, target, BLOCK_BYTES)
        }
    }

    /** Salsa20/8 core over one 64-byte block, in place. */
    private fun salsa208(block: ByteArray, x: IntArray, original: IntArray) {
        for (i in 0 until 16) {
            val value = readIntLe(block, i * 4)
            x[i] = value
            original[i] = value
        }
        repeat(4) {
            x[4] = x[4] xor rotl(x[0] + x[12], 7)
            x[8] = x[8] xor rotl(x[4] + x[0], 9)
            x[12] = x[12] xor rotl(x[8] + x[4], 13)
            x[0] = x[0] xor rotl(x[12] + x[8], 18)
            x[9] = x[9] xor rotl(x[5] + x[1], 7)
            x[13] = x[13] xor rotl(x[9] + x[5], 9)
            x[1] = x[1] xor rotl(x[13] + x[9], 13)
            x[5] = x[5] xor rotl(x[1] + x[13], 18)
            x[14] = x[14] xor rotl(x[10] + x[6], 7)
            x[2] = x[2] xor rotl(x[14] + x[10], 9)
            x[6] = x[6] xor rotl(x[2] + x[14], 13)
            x[10] = x[10] xor rotl(x[6] + x[2], 18)
            x[3] = x[3] xor rotl(x[15] + x[11], 7)
            x[7] = x[7] xor rotl(x[3] + x[15], 9)
            x[11] = x[11] xor rotl(x[7] + x[3], 13)
            x[15] = x[15] xor rotl(x[11] + x[7], 18)
            x[1] = x[1] xor rotl(x[0] + x[3], 7)
            x[2] = x[2] xor rotl(x[1] + x[0], 9)
            x[3] = x[3] xor rotl(x[2] + x[1], 13)
            x[0] = x[0] xor rotl(x[3] + x[2], 18)
            x[6] = x[6] xor rotl(x[5] + x[4], 7)
            x[7] = x[7] xor rotl(x[6] + x[5], 9)
            x[4] = x[4] xor rotl(x[7] + x[6], 13)
            x[5] = x[5] xor rotl(x[4] + x[7], 18)
            x[11] = x[11] xor rotl(x[10] + x[9], 7)
            x[8] = x[8] xor rotl(x[11] + x[10], 9)
            x[9] = x[9] xor rotl(x[8] + x[11], 13)
            x[10] = x[10] xor rotl(x[9] + x[8], 18)
            x[12] = x[12] xor rotl(x[15] + x[14], 7)
            x[13] = x[13] xor rotl(x[12] + x[15], 9)
            x[14] = x[14] xor rotl(x[13] + x[12], 13)
            x[15] = x[15] xor rotl(x[14] + x[13], 18)
        }
        for (i in 0 until 16) writeIntLe(block, i * 4, x[i] + original[i])
    }

    /**
     * PBKDF2-HMAC-SHA256 at the single iteration scrypt is defined with (RFC 7914 fixes c = 1).
     * One HMAC per counter block is the whole derivation, so the XOR-and-rehash loop a general
     * PBKDF2 needs for a higher cost factor does not exist here.
     */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
        require(password.isNotEmpty()) { "scrypt password must not be empty" }
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(password, HMAC))
        val output = ByteArray(length)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.update(salt)
            mac.update(byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte()))
            val block = mac.doFinal()
            val take = minOf(block.size, length - offset)
            System.arraycopy(block, 0, output, offset, take)
            offset += take
            counter++
        }
        return output
    }

    private fun rotl(value: Int, bits: Int): Int = (value shl bits) or (value ushr (32 - bits))

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeIntLe(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
        bytes[offset + 2] = (value ushr 16).toByte()
        bytes[offset + 3] = (value ushr 24).toByte()
    }

    private fun readLongLe(bytes: ByteArray, offset: Int): Long =
        (readIntLe(bytes, offset).toLong() and 0xFFFFFFFFL) or
            (readIntLe(bytes, offset + 4).toLong() shl 32)
}
