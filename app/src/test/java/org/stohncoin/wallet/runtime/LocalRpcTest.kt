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
    fun `refuses an oversized cookie before reading it`() {
        val dir = dataDir(ByteArray(4097) { 'a'.code.toByte() })
        refusedBy("Core RPC cookie is too large") {
            LocalRpc(dir, 18777).stringResult("getblockchaininfo")
        }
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
