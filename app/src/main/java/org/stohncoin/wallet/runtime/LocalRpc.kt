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
internal class LocalRpc(private val dataDir: File, private val rpcPort: Int, private val walletName: String? = null) {
    private fun request(method: String, params: org.json.JSONArray): org.json.JSONObject {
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
            connection.readTimeout = 5000
            val auth = android.util.Base64.encodeToString(cookie.readBytes(), android.util.Base64.NO_WRAP)
            connection.setRequestProperty("Authorization", "Basic $auth")
            connection.setRequestProperty("Content-Type", "application/json")
            val body = org.json.JSONObject().apply {
                put("jsonrpc", "1.0")
                put("id", "stohn-wallet")
                put("method", guardedMethod)
                put("params", params)
            }.toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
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

    private companion object {
        const val MAX_COOKIE_BYTES = 4096L
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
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
