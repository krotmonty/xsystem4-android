package io.github.kichikuou.xsystem4.sync

import android.content.Context
import android.util.Log
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong

class DriveAuthRequiredException(message: String) : IOException(message)

class DriveAuthManager(private val prefs: SyncPreferencesStore) {

    fun importClientConfigJson(rawJson: String): Boolean {
        val parsed = OAuthPkceMath.parseClientConfigJson(rawJson) ?: return false
        return prefs.saveClientConfig(parsed)
    }

    fun isConfigured(): Boolean = prefs.hasClientConfig()

    fun isSignedIn(): Boolean = prefs.isSignedIn()

    fun signOut(context: Context? = null) {
        synchronized(tokenLock) {
            authGeneration.incrementAndGet()
            prefs.clearTokens()
        }
        if (context != null) {
            try {
                WorkManager.getInstance(context.applicationContext)
                    .cancelAllWorkByTag(SaveSyncCoordinator.SYNC_WORK_TAG)
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun signInInteractive(
        openBrowser: (String) -> Unit,
        timeoutMs: Long = 180_000L
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val config = prefs.loadClientConfig()
            ?: return@withContext Result.failure(
                DriveAuthRequiredException("Import Google OAuth client JSON first")
            )

        val verifier = OAuthPkceMath.generateCodeVerifier()
        val challenge = OAuthPkceMath.computeCodeChallengeS256(verifier)
        val expectedState = OAuthPkceMath.generateState()

        var server: ServerSocket? = null
        try {
            val listeningServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            server = listeningServer
            coroutineContext[Job]?.invokeOnCompletion {
                try {
                    listeningServer.close()
                } catch (_: IOException) {
                }
            }
            val port = listeningServer.localPort
            val redirectUri = "http://127.0.0.1:$port/callback"
            val authUrl = OAuthPkceMath.buildAuthorizeUrl(
                clientId = config.clientId,
                redirectUri = redirectUri,
                codeChallenge = challenge,
                state = expectedState,
                authUri = config.authUri
            )

            withContext(Dispatchers.Main) {
                openBrowser(authUrl)
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            var callback: LoopbackCallbackResult? = null
            while (callback == null) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("Google sign-in cancelled")
                }
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    return@withContext Result.failure(IOException("Google sign-in timed out"))
                }
                server.soTimeout = remaining.coerceAtMost(ACCEPT_POLL_MS).toInt().coerceAtLeast(1)
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                socket.use { client ->
                    client.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine() ?: ""
                    val path = requestLine.split(" ").getOrNull(1) ?: ""
                    val pathOnly = path.substringBefore('?')
                    if (pathOnly != "/callback") {
                        writeHttpResponse(client, 404, "Not Found", "Not Found")
                        return@use
                    }
                    val parsed = OAuthPkceMath.parseLoopbackCallbackRequest(requestLine)
                    if (parsed == null) {
                        writeHttpResponse(client, 400, "Bad Request", "Invalid OAuth callback.")
                        return@use
                    }
                    if (!OAuthPkceMath.constantTimeEquals(parsed.state, expectedState)) {
                        writeHttpResponse(client, 400, "Bad Request", "State verification failed.")
                        return@withContext Result.failure(
                            DriveAuthRequiredException("OAuth state mismatch; please try again")
                        )
                    }
                    if (!parsed.error.isNullOrBlank() || parsed.code.isNullOrBlank()) {
                        writeHttpResponse(
                            client,
                            400,
                            "Bad Request",
                            "Sign-in canceled or denied (${parsed.error ?: "no code"})."
                        )
                        return@withContext Result.failure(
                            DriveAuthRequiredException("Google sign-in denied: ${parsed.error ?: "no_code"}")
                        )
                    }
                    writeHttpResponse(
                        client,
                        200,
                        "OK",
                        "xsystem4+ Google Drive Sync connected. You can close this tab and return to the app."
                    )
                    callback = parsed
                }
            }

            val isActiveCheck: () -> Boolean = { coroutineContext.isActive }
            if (!isActiveCheck()) throw CancellationException("Google sign-in cancelled")
            exchangeAuthorizationCode(config, callback!!.code!!, verifier, redirectUri, isActiveCheck)
            Result.success(Unit)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "Interactive Google Drive sign-in failed: ${t.javaClass.simpleName}")
            Result.failure(t)
        } finally {
            try {
                server?.close()
            } catch (_: IOException) {
            }
        }
    }

    fun getValidAccessToken(forceRefresh: Boolean = false): String = synchronized(refreshLock) {
        val state = synchronized(tokenLock) {
            val gen = authGeneration.get()
            val cfg = prefs.loadClientConfig()
                ?: throw DriveAuthRequiredException("Google Drive OAuth client is not configured")
            val cached = if (!forceRefresh) prefs.loadAccessToken() else null
            if (cached != null && cached.second - System.currentTimeMillis() > EXPIRY_SAFETY_MS) {
                Quad(cfg, gen, cached.first, "")
            } else {
                val rt = prefs.loadRefreshToken()
                    ?: throw DriveAuthRequiredException("Google Drive sign-in required")
                Quad(cfg, gen, null, rt)
            }
        }
        state.cachedAccessToken ?: refreshAccessToken(state.config, state.refreshToken, state.generation)
    }

    private data class Quad(
        val config: OAuthClientConfig,
        val generation: Long,
        val cachedAccessToken: String?,
        val refreshToken: String
    )

    private fun exchangeAuthorizationCode(
        config: OAuthClientConfig,
        code: String,
        codeVerifier: String,
        redirectUri: String,
        isActiveCheck: () -> Boolean = { true }
    ) {
        if (!isActiveCheck()) throw CancellationException("Google sign-in cancelled")
        val startGen = synchronized(tokenLock) { authGeneration.get() }
        val form = mutableListOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "code_verifier" to codeVerifier,
            "redirect_uri" to redirectUri,
            "client_id" to config.clientId
        )
        if (!config.clientSecret.isNullOrBlank()) {
            form.add("client_secret" to config.clientSecret)
        }
        val (httpCode, body) = postForm(config.tokenUri, form)
        if (!isActiveCheck()) throw CancellationException("Google sign-in cancelled")
        if (httpCode !in 200..299) {
            val errType = parseOAuthError(body)
            throw DriveAuthRequiredException("Token exchange failed (HTTP $httpCode: $errType)")
        }
        val json = JSONObject(body)
        val accessToken = json.optString("access_token", "").trim()
        val refreshToken = json.optString("refresh_token", "").trim().ifEmpty { null }
        val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
        if (accessToken.isEmpty()) {
            throw DriveAuthRequiredException("Token exchange returned empty access token")
        }
        val saved = synchronized(tokenLock) {
            if (!isActiveCheck()) throw CancellationException("Google sign-in cancelled")
            if (authGeneration.get() != startGen) {
                throw DriveAuthRequiredException("Drive signed out during sign-in")
            }
            val effectiveRefresh = refreshToken ?: prefs.loadRefreshToken()
                ?: throw DriveAuthRequiredException("Google did not return a refresh token; revoke & retry")
            val ok = prefs.saveTokens(
                accessToken = accessToken,
                refreshToken = effectiveRefresh,
                expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L
            )
            if (ok) {
                authGeneration.incrementAndGet()
            }
            ok
        }
        if (!saved) {
            throw IOException("Failed to encrypt Drive tokens in Android Keystore")
        }
    }

    private fun refreshAccessToken(
        config: OAuthClientConfig,
        refreshToken: String,
        startGen: Long
    ): String {
        val form = mutableListOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to config.clientId
        )
        if (!config.clientSecret.isNullOrBlank()) {
            form.add("client_secret" to config.clientSecret)
        }
        val (httpCode, body) = postForm(config.tokenUri, form)
        if (httpCode !in 200..299) {
            val errType = parseOAuthError(body)
            if (httpCode == 400 || httpCode == 401) {
                if (errType == "invalid_grant" || errType == "unauthorized_client") {
                    synchronized(tokenLock) {
                        if (authGeneration.get() == startGen && prefs.loadRefreshToken() == refreshToken) {
                            prefs.clearTokens()
                        }
                    }
                }
                throw DriveAuthRequiredException("Drive authorization expired ($errType)")
            }
            throw IOException("Token refresh failed (HTTP $httpCode)")
        }
        val json = JSONObject(body)
        val accessToken = json.optString("access_token", "").trim()
        val rotatedRefresh = json.optString("refresh_token", "").trim().ifEmpty { null }
        val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
        if (accessToken.isEmpty()) {
            throw DriveAuthRequiredException("Token refresh returned empty access token")
        }
        val saved = synchronized(tokenLock) {
            if (authGeneration.get() != startGen) {
                throw DriveAuthRequiredException("Drive signed out during token refresh")
            }
            prefs.saveTokens(
                accessToken = accessToken,
                refreshToken = rotatedRefresh,
                expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L
            )
        }
        if (!saved) {
            throw IOException("Failed to store refreshed Drive token in Keystore")
        }
        return accessToken
    }

    private fun postForm(url: String, params: List<Pair<String, String>>): Pair<Int, String> {
        val encoded = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }.toByteArray(Charsets.UTF_8)

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            useCaches = false
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Content-Length", encoded.size.toString())
        }
        return try {
            conn.outputStream.use { it.write(encoded) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun parseOAuthError(rawBody: String): String {
        return try {
            JSONObject(rawBody).optString("error", "oauth_error").ifBlank { "oauth_error" }
        } catch (_: Throwable) {
            "oauth_error"
        }
    }

    private fun writeHttpResponse(
        socket: java.net.Socket,
        status: Int,
        reason: String,
        message: String
    ) {
        val safeMessage = OAuthPkceMath.escapeHtml(message)
        val html = "<!doctype html><html><body style=\"font-family:sans-serif;padding:24px\">" +
            "<h3>$safeMessage</h3></body></html>"
        val bodyBytes = html.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        internal val tokenLock = Any()
        internal val refreshLock = Any()
        internal val authGeneration = AtomicLong(0L)

        private const val TAG = "DriveAuthManager"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val ACCEPT_POLL_MS = 500L
        private const val EXPIRY_SAFETY_MS = 60_000L
    }
}
