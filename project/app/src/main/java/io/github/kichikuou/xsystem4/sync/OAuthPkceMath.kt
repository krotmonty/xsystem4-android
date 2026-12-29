package io.github.kichikuou.xsystem4.sync

import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

data class OAuthClientConfig(
    val clientId: String,
    val clientSecret: String?,
    val authUri: String,
    val tokenUri: String
)

data class LoopbackCallbackResult(
    val code: String?,
    val state: String?,
    val error: String?
)

object OAuthPkceMath {
    const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive"
    const val DEFAULT_AUTH_URI = "https://accounts.google.com/o/oauth2/v2/auth"
    const val DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"

    private const val BASE64URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val SECURE_RANDOM = SecureRandom()

    /** Pure Kotlin RFC 4648 URL-safe base64 without padding (minSdk 21 safe). */
    fun base64UrlNoPad(bytes: ByteArray): String {
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i + 2 < bytes.size) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            sb.append(BASE64URL_ALPHABET[(n ushr 18) and 0x3F])
                .append(BASE64URL_ALPHABET[(n ushr 12) and 0x3F])
                .append(BASE64URL_ALPHABET[(n ushr 6) and 0x3F])
                .append(BASE64URL_ALPHABET[n and 0x3F])
            i += 3
        }
        val remaining = bytes.size - i
        if (remaining == 1) {
            val n = (bytes[i].toInt() and 0xFF) shl 16
            sb.append(BASE64URL_ALPHABET[(n ushr 18) and 0x3F])
                .append(BASE64URL_ALPHABET[(n ushr 12) and 0x3F])
        } else if (remaining == 2) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8)
            sb.append(BASE64URL_ALPHABET[(n ushr 18) and 0x3F])
                .append(BASE64URL_ALPHABET[(n ushr 12) and 0x3F])
                .append(BASE64URL_ALPHABET[(n ushr 6) and 0x3F])
        }
        return sb.toString()
    }

    fun generateCodeVerifier(): String {
        val bytes = ByteArray(48)
        SECURE_RANDOM.nextBytes(bytes)
        return base64UrlNoPad(bytes)
    }

    fun generateState(): String {
        val bytes = ByteArray(32)
        SECURE_RANDOM.nextBytes(bytes)
        return base64UrlNoPad(bytes)
    }

    fun computeCodeChallengeS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.UTF_8))
        return base64UrlNoPad(digest)
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return a == null && b == null
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    private val ALLOWED_OAUTH_HOSTS = setOf(
        "accounts.google.com",
        "oauth2.googleapis.com",
        "www.googleapis.com"
    )

    fun isAllowedGoogleEndpoint(uriString: String): Boolean {
        return try {
            val uri = URI(uriString.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.lowercase(Locale.ROOT)
            scheme == "https" && host != null && host in ALLOWED_OAUTH_HOSTS
        } catch (_: Throwable) {
            false
        }
    }

    fun escapeHtml(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun parseClientConfigJson(rawJson: String): OAuthClientConfig? {
        return try {
            val root = JSONObject(rawJson)
            val client = when {
                !root.isNull("installed") && root.optJSONObject("installed") != null ->
                    root.getJSONObject("installed")
                !root.isNull("web") && root.optJSONObject("web") != null ->
                    root.getJSONObject("web")
                else -> root
            }
            val clientId = if (client.isNull("client_id")) "" else client.optString("client_id", "")
            if (clientId.isBlank()) return null
            val clientSecret = if (client.isNull("client_secret")) {
                null
            } else {
                client.optString("client_secret", "").trim().ifEmpty { null }
            }
            val authUri = if (client.isNull("auth_uri")) {
                DEFAULT_AUTH_URI
            } else {
                client.optString("auth_uri", "").trim().ifEmpty { DEFAULT_AUTH_URI }
            }
            val tokenUri = if (client.isNull("token_uri")) {
                DEFAULT_TOKEN_URI
            } else {
                client.optString("token_uri", "").trim().ifEmpty { DEFAULT_TOKEN_URI }
            }
            if (!isAllowedGoogleEndpoint(authUri) || !isAllowedGoogleEndpoint(tokenUri)) {
                return null
            }
            OAuthClientConfig(clientId.trim(), clientSecret, authUri, tokenUri)
        } catch (_: JSONException) {
            null
        }
    }

    fun buildAuthorizeUrl(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
        scope: String = DRIVE_SCOPE,
        authUri: String = DEFAULT_AUTH_URI
    ): String {
        val params = listOf(
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "response_type" to "code",
            "scope" to scope,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
            "state" to state,
            "access_type" to "offline",
            "prompt" to "consent",
            "include_granted_scopes" to "true"
        )
        val query = params.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
        val separator = if ('?' in authUri) "&" else "?"
        return "$authUri$separator$query"
    }

    fun parseLoopbackCallbackRequest(requestLine: String): LoopbackCallbackResult? {
        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 2 || !parts[0].equals("GET", ignoreCase = true)) return null
        val questionMark = parts[1].indexOf('?')
        if (questionMark < 0) return null
        val query = parts[1].substring(questionMark + 1)
        if (query.isEmpty()) return null
        var code: String? = null
        var state: String? = null
        var error: String? = null
        try {
            for (param in query.split('&')) {
                if (param.isEmpty()) continue
                val eq = param.indexOf('=')
                val key = if (eq < 0) decode(param) else decode(param.substring(0, eq))
                val value = if (eq < 0) "" else decode(param.substring(eq + 1))
                when (key) {
                    "code" -> code = value
                    "state" -> state = value
                    "error" -> error = value
                }
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (code == null && state == null && error == null) return null
        return LoopbackCallbackResult(code, state, error)
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")
}
