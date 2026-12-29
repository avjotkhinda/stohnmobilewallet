package org.stohncoin.wallet.runtime

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The loopback RPC client had no size limits: it read the whole cookie and the whole response with
 * no upper bound. Robolectric is here only for `android.util.Base64` on the auth header; the server
 * is a real local `HttpServer`, so these are the reads the app would make.
 */
@RunWith(RobolectricTestRunner::class)
class LocalRpcTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun dataDir(cookie: ByteArray = "user:pass".toByteArray()): File =
        temporaryFolder.newFolder().also { File(it, ".cookie").writeBytes(cookie) }

    private fun refusedBy(message: String, block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        org.junit.Assert.assertTrue(
            "expected a refusal containing '$message' but got $failure",
            failure != null && failure.message.orEmpty().contains(message)
        )
    }

    @Test
    fun `the authorization header is built and the cookie copies are wiped`() {
        val cookie = "user:pass".toByteArray()

        val header = LocalRpc.authorizationHeader(cookie)

        org.junit.Assert.assertEquals(
            "Basic " + android.util.Base64.encodeToString("user:pass".toByteArray(), android.util.Base64.NO_WRAP),
            header
        )
        org.junit.Assert.assertTrue("the raw cookie bytes must be wiped", cookie.all { it == 0.toByte() })
    }

    @Test
    fun `refuses an oversized cookie before reading it`() {
        val dir = dataDir(ByteArray(4097) { 'a'.code.toByte() })
        refusedBy("Core RPC cookie is too large") {
            LocalRpc(dir, 18777).stringResult("getblockchaininfo")
        }
    }

    @Test
    fun `rejects a malformed JSON response instead of returning it`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = "this is not json".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val failure = runCatching {
                LocalRpc(dataDir(), server.address.port).stringResult("getblockchaininfo")
            }.exceptionOrNull()
            org.junit.Assert.assertTrue(
                "expected a JSON parse failure but got $failure",
                failure is org.json.JSONException
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `refuses a redirect instead of following it`() {
        val followed = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", "/target")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            followed.set(true)
            val body = "{\"result\":\"ok\"}".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            refusedBy("Core RPC redirect is not allowed") {
                LocalRpc(dataDir(), server.address.port).stringResult("getblockchaininfo")
            }
            org.junit.Assert.assertFalse("a redirect target must not be contacted", followed.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `times out instead of waiting forever on a slow response`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            // Headers go out at once so the connect timeout is not the one that fires; the read
            // timeout is, because the body never arrives within the five-second window.
            exchange.sendResponseHeaders(200, 0)
            Thread.sleep(6000)
            exchange.responseBody.use { }
        }
        server.start()
        try {
            val failure = runCatching {
                LocalRpc(dataDir(), server.address.port).stringResult("getblockchaininfo")
            }.exceptionOrNull()
            org.junit.Assert.assertTrue(
                "expected a read timeout but got $failure",
                failure is java.net.SocketTimeoutException
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `passphrase body encodes quotes, backslashes and unicode without a String copy`() {
        val passphrase = "p\"a\\s\u00e9\ud83d\ude00\n".toCharArray()
        val body = LocalRpc(dataDir(), 18777).passphraseBody(
            "walletpassphrase",
            listOf(passphrase),
            trailing = listOf(600)
        )
        val json = org.json.JSONObject(String(body, Charsets.UTF_8))

        org.junit.Assert.assertEquals("walletpassphrase", json.getString("method"))
        val params = json.getJSONArray("params")
        org.junit.Assert.assertEquals("p\"a\\s\u00e9\ud83d\ude00\n", params.getString(0))
        org.junit.Assert.assertEquals(600, params.getInt(1))
    }

    @Test
    fun `passphrase body encodes two passphrases in order`() {
        val body = LocalRpc(dataDir(), 18777).passphraseBody(
            "walletpassphrasechange",
            listOf("old".toCharArray(), "new\"one".toCharArray())
        )
        val params = org.json.JSONObject(String(body, Charsets.UTF_8)).getJSONArray("params")

        org.junit.Assert.assertEquals(2, params.length())
        org.junit.Assert.assertEquals("old", params.getString(0))
        org.junit.Assert.assertEquals("new\"one", params.getString(1))
    }

    @Test
    fun `refuses a response past the size cap instead of buffering it`() {
        val chunk = ByteArray(8192) { ' '.code.toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                // 8 MiB plus one full chunk: one byte past the cap is enough to refuse it.
                repeat(8 * 1024 * 1024 / chunk.size + 1) { out.write(chunk) }
            }
        }
        server.start()
        try {
            refusedBy("Core RPC response is too large") {
                LocalRpc(dataDir(), server.address.port).stringResult("getblockchaininfo")
            }
        } finally {
            server.stop(0)
        }
    }
}
