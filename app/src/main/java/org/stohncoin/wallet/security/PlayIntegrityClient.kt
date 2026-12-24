package org.stohncoin.wallet.security

import android.content.Context
import android.util.Log
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import org.stohncoin.wallet.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64

object PlayIntegrityClient {
    private const val TAG = "PlayIntegrityClient"

    fun attest(context: Context) {
        val nonce = newNonce()
        val manager = IntegrityManagerFactory.create(context)
        val request = IntegrityTokenRequest.builder().setNonce(nonce).build()
        manager.requestIntegrityToken(request)
            .addOnSuccessListener { response ->
                Log.d(TAG, "received integrity token")
                val endpoint = BuildConfig.PLAY_INTEGRITY_VERIFICATION_URL
                if (endpoint.isNotBlank()) {
                    Thread {
                        postToken(endpoint, response.token(), nonce)
                    }.start()
                }
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "integrity token request failed: ${error.message}")
            }
    }

    internal fun newNonce(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    internal fun isHttpsEndpoint(endpoint: String): Boolean =
        try {
            URL(endpoint).protocol.equals("https", ignoreCase = true)
        } catch (t: Throwable) {
            false
        }

    private fun postToken(endpoint: String, token: String, nonce: String) {
        if (!isHttpsEndpoint(endpoint)) {
            Log.w(TAG, "verification endpoint refused: non-HTTPS or invalid URL")
            return
        }
        val url = URL(endpoint)
        var connection: HttpURLConnection? = null
        try {
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject()
                .put("integrityToken", token)
                .put("nonce", nonce)
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            Log.d(TAG, "verification endpoint responded ${connection.responseCode}")
        } catch (t: Throwable) {
            Log.w(TAG, "verification endpoint request failed: ${t.message}")
        } finally {
            connection?.disconnect()
        }
    }
}
