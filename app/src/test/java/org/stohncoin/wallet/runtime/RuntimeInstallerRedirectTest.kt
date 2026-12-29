package org.stohncoin.wallet.runtime

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Runtime archive downloads use the same redirect rule as the manifest transport: the platform
 * follow is disabled, every hop is checked before it is contacted, and the chain is capped.
 */
class RuntimeInstallerRedirectTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val start = "https://releases.example.invalid/stohn/core.tar.gz"
    private val body = "verified archive bytes".toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(body)
        .joinToString("") { "%02x".format(it) }

    private class FakeConnection(
        url: URL,
        private val status: Int,
        private val location: String? = null,
        private val body: ByteArray = ByteArray(0)
    ) : HttpURLConnection(url) {
        var disconnected = false

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun connect() = Unit

        override fun getResponseCode(): Int = status

        override fun getHeaderField(name: String?): String? =
            if (name.equals("Location", ignoreCase = true)) location else null

        override fun getContentLengthLong(): Long = body.size.toLong()

        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    private class ScriptedConnections(
        private val respond: (String) -> FakeConnection
    ) {
        val requests = mutableListOf<String>()
        val connections = mutableListOf<FakeConnection>()

        fun open(url: String): HttpURLConnection {
            requests += url
            return respond(url).also { connections += it }
        }
    }

    private fun target(): File = File(temp.newFolder(), "core.tar.gz")

    private fun call(
        url: String = start,
        expected: String = digest,
        script: ScriptedConnections
    ) = runCatching {
        RuntimeInstaller.downloadVerified(url, target(), expected) { script.open(it) }
    }

    @Test
    fun `a plain HTTP source is refused before any connection`() {
        val script = ScriptedConnections { throw AssertionError("must not connect") }

        val failure = call(url = "http://releases.example.invalid/core.tar.gz", script = script).exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("plain HTTPS"))
        assertTrue(script.requests.isEmpty())
    }

    @Test
    fun `a source with credentials or a fragment is refused`() {
        val script = ScriptedConnections { throw AssertionError("must not connect") }

        val withUser = call(url = "https://user@releases.example.invalid/core.tar.gz", script = script)
        val withFragment = call(url = "https://releases.example.invalid/core.tar.gz#x", script = script)

        assertTrue(withUser.exceptionOrNull()?.message.orEmpty().contains("plain HTTPS"))
        assertTrue(withFragment.exceptionOrNull()?.message.orEmpty().contains("plain HTTPS"))
        assertTrue(script.requests.isEmpty())
    }

    @Test
    fun `an HTTPS redirect chain is followed manually and downloads the expected archive`() {
        val middle = "https://cdn.example.invalid/runtime/core.tar.gz"
        val last = "https://objects.example.invalid/runtime/core.tar.gz"
        val script = ScriptedConnections { url ->
            when (url) {
                start -> FakeConnection(URL(url), 302, middle)
                middle -> FakeConnection(URL(url), 301, last)
                last -> FakeConnection(URL(url), 200, body = body)
                else -> error("unexpected URL $url")
            }
        }
        val file = target()

        val result = runCatching {
            RuntimeInstaller.downloadVerified(start, file, digest) { script.open(it) }
        }

        assertTrue(result.isSuccess)
        assertEquals(listOf(start, middle, last), script.requests)
        assertArrayEquals(body, file.readBytes())
        assertTrue("the platform follow must be disabled on every hop", script.connections.all { !it.instanceFollowRedirects })
        assertTrue("every connection must be disconnected", script.connections.all { it.disconnected })
    }

    @Test
    fun `a redirect to plain HTTP is refused and nothing is written`() {
        val file = target()
        val script = ScriptedConnections {
            FakeConnection(URL(it), 302, "http://objects.example.invalid/core.tar.gz")
        }

        val failure = runCatching {
            RuntimeInstaller.downloadVerified(start, file, digest) { script.open(it) }
        }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("left HTTPS"))
        assertEquals("the downgrade destination must never be contacted", listOf(start), script.requests)
        assertFalse(file.exists())
        assertFalse(File(file.parentFile, file.name + ".part").exists())
    }

    @Test
    fun `a redirect to a malformed destination is refused`() {
        val script = ScriptedConnections { FakeConnection(URL(it), 302, "http://[::1") }

        val failure = call(script = script).exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("not a URL"))
        assertEquals(listOf(start), script.requests)
    }

    @Test
    fun `a redirect with credentials or a fragment is refused`() {
        val withUser = ScriptedConnections {
            FakeConnection(URL(it), 302, "https://user@objects.example.invalid/core.tar.gz")
        }
        val withFragment = ScriptedConnections {
            FakeConnection(URL(it), 302, "https://objects.example.invalid/core.tar.gz#x")
        }

        val userFailure = call(script = withUser).exceptionOrNull()
        val fragmentFailure = call(script = withFragment).exceptionOrNull()

        assertTrue(userFailure?.message.orEmpty().contains("left HTTPS"))
        assertTrue(fragmentFailure?.message.orEmpty().contains("left HTTPS"))
        assertEquals(listOf(start), withUser.requests)
        assertEquals(listOf(start), withFragment.requests)
    }

    @Test
    fun `a redirect loop is refused after the hop limit`() {
        val file = target()
        val script = ScriptedConnections { FakeConnection(URL(it), 302, start) }

        val failure = runCatching {
            RuntimeInstaller.downloadVerified(start, file, digest) { script.open(it) }
        }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("too long"))
        assertEquals(RuntimeManifestTransport.MAX_REDIRECTS + 1, script.requests.size)
        assertFalse("a loop must not install an archive", file.exists())
    }

    @Test
    fun `a redirect without a destination is refused`() {
        val script = ScriptedConnections { FakeConnection(URL(it), 302) }

        val failure = call(script = script).exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("no destination"))
        assertEquals(listOf(start), script.requests)
    }

    @Test
    fun `a redirected archive with the wrong hash is not installed`() {
        val file = target()
        val script = ScriptedConnections {
            if (it == start) {
                FakeConnection(URL(it), 302, "https://objects.example.invalid/core.tar.gz")
            } else {
                FakeConnection(URL(it), 200, body = "tampered".toByteArray())
            }
        }

        val failure = runCatching {
            RuntimeInstaller.downloadVerified(start, file, digest) { script.open(it) }
        }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("Integrity check failed"))
        assertFalse(file.exists())
        assertFalse(File(file.parentFile, file.name + ".part").exists())
    }

    @Test
    fun `a DNS failure names the host and keeps the original cause`() {
        val cause = UnknownHostException("Unable to resolve host \"github.com\": No address associated with hostname")
        val script = ScriptedConnections { throw cause }
        val file = target()

        val failure = runCatching {
            RuntimeInstaller.downloadVerified(start, file, digest) { script.open(it) }
        }.exceptionOrNull()

        assertTrue("a transport failure must be an IOException: $failure", failure is IOException)
        assertSame(cause, failure?.cause)
        assertTrue(
            "the message must name the host: ${failure?.message}",
            failure?.message.orEmpty().contains("releases.example.invalid could not be resolved")
        )
        assertTrue(
            "the message must give the next step: ${failure?.message}",
            failure?.message.orEmpty().contains("Check your internet connection")
        )
        assertFalse(file.exists())
        assertFalse(File(file.parentFile, file.name + ".part").exists())
    }

    @Test
    fun `a connect timeout names the host and keeps the original cause`() {
        val cause = SocketTimeoutException("connect timed out")
        val script = ScriptedConnections { throw cause }

        val failure = call(script = script).exceptionOrNull()

        assertSame(cause, failure?.cause)
        assertTrue(
            "the message must name the host and the timeout: ${failure?.message}",
            failure?.message.orEmpty().contains("releases.example.invalid timed out")
        )
        assertTrue(
            "the message must give the next step: ${failure?.message}",
            failure?.message.orEmpty().contains("tap Start node again")
        )
    }

    @Test
    fun `a reset connection explains that the runtime download failed`() {
        val cause = IOException("Connection reset")
        val script = ScriptedConnections { throw cause }

        val failure = call(script = script).exceptionOrNull()

        assertSame(cause, failure?.cause)
        assertTrue(
            "the message must explain the failed connection: ${failure?.message}",
            failure?.message.orEmpty().contains("the connection to releases.example.invalid failed")
        )
        assertTrue(
            "the message must give the next step: ${failure?.message}",
            failure?.message.orEmpty().contains("Check your internet connection")
        )
    }
}
