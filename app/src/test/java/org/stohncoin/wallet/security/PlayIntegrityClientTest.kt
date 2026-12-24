package org.stohncoin.wallet.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayIntegrityClientTest {
    @Test
    fun newNonce_isNonEmptyAndUrlSafe() {
        val nonce = PlayIntegrityClient.newNonce()
        assertTrue(nonce.isNotEmpty())
        assertTrue(nonce.length in 16..64)
        assertFalse(nonce.contains("+"))
        assertFalse(nonce.contains("/"))
        assertFalse(nonce.contains("="))
    }

    @Test
    fun isHttpsEndpoint_acceptsHttpsAndRejectsOthers() {
        assertTrue(PlayIntegrityClient.isHttpsEndpoint("https://example.com/verify"))
        assertFalse(PlayIntegrityClient.isHttpsEndpoint("http://example.com/verify"))
        assertFalse(PlayIntegrityClient.isHttpsEndpoint("ftp://example.com/verify"))
        assertFalse(PlayIntegrityClient.isHttpsEndpoint("not a url"))
    }
}
