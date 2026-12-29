package org.stohncoin.wallet.runtime

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Core's loopback JSON-RPC client, shared by every backend: cookie auth, a short timeout so a
 * wedged node cannot hang a screen, and the plaintext key-export guard on every method.
 *
 * It lives outside the backend classes so the glibc and native runtimes talk to Core through
 * exactly one client — one place to audit, one place to fix.
 */
internal class LocalRpc(
    private val dataDir: File,
    private val rpcPort: Int,
    private val walletName: String? = null,
    // Defaults to the five-second read timeout used by every other RPC. Only loadwallet passes a
    // longer value, because opening a large wallet can take longer than that on a slow device.
    private val readTimeoutMillis: Int = 5000
) {
    private fun request(method: String, params: org.json.JSONArray): org.json.JSONObject = request(method) { guarded ->
        org.json.JSONObject().apply {
            put("jsonrpc", "1.0")
            put("id", "stohn-wallet")
            put("method", guarded)
            put("params", params)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun requestWithPassphrases(
        method: String,
        passphrases: List<CharArray>,
        trailing: List<Any?> = emptyList()
    ): org.json.JSONObject = request(method) { guarded ->
        passphraseBody(guarded, passphrases, trailing)
    }

    private fun request(method: String, buildBody: (String) -> ByteArray): org.json.JSONObject {
        val guardedMethod = KeyExportGuard.requireRpcMethod(method)
        val cookie = File(dataDir, ".cookie")
        check(cookie.isFile && cookie.length() > 0L) { "Core RPC cookie not available yet" }
        // A cookie is a few dozen bytes of random text. Refusing an oversized file before reading
        // it keeps a replaced cookie from setting how much this reads.
        check(cookie.length() <= MAX_COOKIE_BYTES) { "Core RPC cookie is too large" }
        val endpoint = walletName?.let { "/wallet/" + java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") } ?: "/"
        check(rpcPort in 1024..65535) { "Core RPC port is not available" }
        // The loopback literal, not the name: a host name is resolved before connecting, so
        // `localhost` could be pointed at another address by a hosts-file change or a resolver
        // that prefers a name lookup. The literal is the address Core binds and allows.
        val connection = (URL("http://127.0.0.1:$rpcPort$endpoint").openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 2500
            connection.readTimeout = readTimeoutMillis
            // Keep every request on the loopback endpoint: a redirect could point at another
            // host or port and carry the RPC body and Authorization header there.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", authorizationHeader(cookie.readBytes()))
            connection.setRequestProperty("Content-Type", "application/json")
            val body = buildBody(guardedMethod)
            try {
                connection.outputStream.use { it.write(body) }
            } finally {
                // The body may hold a passphrase; wipe it as soon as the bytes are written.
                body.fill(0)
            }
            val code = connection.responseCode
            if (code in 300..399) error("Core RPC redirect is not allowed")
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            // Bounded: a wedged or hostile node on loopback cannot make this read until the heap
            // runs out. One byte past the cap is refused rather than buffered.
            val response = stream?.use { readLimited(it, MAX_RESPONSE_BYTES) } ?: ""
            val json = org.json.JSONObject(response)
            if (json.has("error") && !json.isNull("error")) {
                // Core answered and refused it, which is a definite outcome, not a lost reply.
                throw CoreRpcException(json.optJSONObject("error")?.optString("message") ?: "RPC error")
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Builds a JSON-RPC body with passphrases written straight from their CharArrays as UTF-8
     * bytes. No immutable String copy of a passphrase is made, and the temporary buffer is wiped
     * after the body is copied out.
     */
    internal fun passphraseBody(
        method: String,
        passphrases: List<CharArray>,
        trailing: List<Any?> = emptyList()
    ): ByteArray {
        val body = WipeableBody()
        try {
            body.ascii("{\"jsonrpc\":\"1.0\",\"id\":\"stohn-wallet\",\"method\":")
            body.jsonString(method.toCharArray())
            body.ascii(",\"params\":[")
            var first = true
            for (passphrase in passphrases) {
                if (!first) body.byte(','.code)
                body.jsonString(passphrase)
                first = false
            }
            if (trailing.isNotEmpty()) {
                val trailingArray = org.json.JSONArray()
                trailing.forEach { trailingArray.put(it) }
                val inner = trailingArray.toString().removePrefix("[").removeSuffix("]")
                if (inner.isNotEmpty()) {
                    if (!first) body.byte(','.code)
                    body.ascii(inner)
                }
            }
            body.ascii("]}")
            return body.toByteArray()
        } finally {
            body.wipe()
        }
    }

    fun objectResult(method: String, params: org.json.JSONArray = org.json.JSONArray()): org.json.JSONObject =
        request(method, params).optJSONObject("result") ?: error("RPC result for $method is not an object")

    fun arrayResult(method: String, params: org.json.JSONArray = org.json.JSONArray()): org.json.JSONArray =
        request(method, params).optJSONArray("result") ?: error("RPC result for $method is not an array")

    fun stringResult(method: String, params: org.json.JSONArray = org.json.JSONArray()): String =
        request(method, params).optString("result")

    fun voidResult(method: String, params: org.json.JSONArray = org.json.JSONArray()) {
        val response = request(method, params)
        require(response.has("result")) { "RPC response for $method has no result field" }
        require(response.isNull("result")) { "RPC result for $method was expected to be null" }
    }

    fun stringResultWithPassphrases(
        method: String,
        passphrases: List<CharArray>,
        trailing: List<Any?> = emptyList()
    ): String = requestWithPassphrases(method, passphrases, trailing).optString("result")

    fun voidResultWithPassphrases(
        method: String,
        passphrases: List<CharArray>,
        trailing: List<Any?> = emptyList()
    ) {
        val response = requestWithPassphrases(method, passphrases, trailing)
        require(response.has("result")) { "RPC response for $method has no result field" }
        require(response.isNull("result")) { "RPC result for $method was expected to be null" }
    }

    /** Reads at most [limit] bytes of UTF-8 text; a longer response is refused, not truncated. */
    private fun readLimited(input: java.io.InputStream, limit: Int): String {
        val buffer = ByteArray(8192)
        val text = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val room = limit - total
            if (room == 0) {
                check(input.read() < 0) { "Core RPC response is too large" }
                break
            }
            val n = input.read(buffer, 0, minOf(buffer.size, room))
            if (n < 0) break
            text.write(buffer, 0, n)
            total += n
        }
        return String(text.toByteArray(), Charsets.UTF_8)
    }

    /** Growable byte buffer whose backing array can be wiped after a secret has been written. */
    private class WipeableBody(initialSize: Int = 256) {
        private var buf = ByteArray(initialSize)
        private var size = 0

        private fun ensure(extra: Int) {
            if (size + extra <= buf.size) return
            val old = buf
            buf = old.copyOf(maxOf(old.size * 2, size + extra))
            old.fill(0)
        }

        fun byte(b: Int) {
            ensure(1)
            buf[size++] = b.toByte()
        }

        fun ascii(text: String) {
            ensure(text.length)
            for (ch in text) buf[size++] = ch.code.toByte()
        }

        fun jsonString(chars: CharArray) {
            byte('"'.code)
            var i = 0
            while (i < chars.size) {
                val c = chars[i]
                when {
                    c == '"' -> ascii("\\\"")
                    c == '\\' -> ascii("\\\\")
                    c == '\b' -> ascii("\\b")
                    c == '\u000C' -> ascii("\\f")
                    c == '\n' -> ascii("\\n")
                    c == '\r' -> ascii("\\r")
                    c == '\t' -> ascii("\\t")
                    c.code < 0x20 -> ascii("\\u%04x".format(java.util.Locale.ROOT, c.code))
                    c.code < 0x80 -> byte(c.code)
                    else -> {
                        val cp: Int
                        if (Character.isHighSurrogate(c) && i + 1 < chars.size &&
                            Character.isLowSurrogate(chars[i + 1])
                        ) {
                            cp = Character.toCodePoint(c, chars[i + 1])
                            i++
                        } else if (Character.isSurrogate(c)) {
                            cp = 0xFFFD
                        } else {
                            cp = c.code
                        }
                        when {
                            cp < 0x800 -> {
                                byte(0xC0 or (cp shr 6))
                                byte(0x80 or (cp and 0x3F))
                            }
                            cp < 0x10000 -> {
                                byte(0xE0 or (cp shr 12))
                                byte(0x80 or ((cp shr 6) and 0x3F))
                                byte(0x80 or (cp and 0x3F))
                            }
                            else -> {
                                byte(0xF0 or (cp shr 18))
                                byte(0x80 or ((cp shr 12) and 0x3F))
                                byte(0x80 or ((cp shr 6) and 0x3F))
                                byte(0x80 or (cp and 0x3F))
                            }
                        }
                    }
                }
                i++
            }
            byte('"'.code)
        }

        fun toByteArray(): ByteArray = buf.copyOf(size)

        fun wipe() {
            buf.fill(0)
            size = 0
        }
    }

    internal companion object {
        const val MAX_COOKIE_BYTES = 4096L
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024

        /**
         * Builds the Basic authorization header from the cookie and wipes both mutable copies
         * used to make it: the raw cookie bytes and their Base64 encoding. The immutable header
         * String that leaves here is what `HttpURLConnection` requires; nothing else keeps a
         * plaintext copy of the cookie.
         */
        internal fun authorizationHeader(cookieBytes: ByteArray): String {
            val encoded = android.util.Base64.encode(cookieBytes, android.util.Base64.NO_WRAP)
            try {
                return "Basic " + String(encoded, Charsets.US_ASCII)
            } finally {
                cookieBytes.fill(0)
                encoded.fill(0)
            }
        }
    }
}

/**
 * Core answered and refused the request, so nothing happened and the reason can be shown.
 *
 * It extends [IllegalStateException] because that is what this client threw before; callers that
 * already catch that keep working, and a caller that must tell a refusal from a lost reply can
 * catch this type first.
 */
class CoreRpcException(message: String) : IllegalStateException(message)
