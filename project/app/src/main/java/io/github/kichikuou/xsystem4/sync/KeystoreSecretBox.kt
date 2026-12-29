package io.github.kichikuou.xsystem4.sync

import android.annotation.TargetApi
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

sealed class DecryptResult {
    data class Ok(val plaintext: String) : DecryptResult()
    object PermanentCorruption : DecryptResult()
    object TransientError : DecryptResult()
}

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(encoded: String): String?
    fun decryptResult(encoded: String): DecryptResult =
        decrypt(encoded)?.let { DecryptResult.Ok(it) } ?: DecryptResult.PermanentCorruption
}

class AndroidKeystoreCipher internal constructor(
    private val alias: String,
    private val keyLoader: (String) -> SecretKey,
    private val keyResetter: (String) -> SecretKey = { a -> resetAndCreateAndroidKey(a) },
    private val base64Encoder: (ByteArray) -> String = { bytes -> Base64.encodeToString(bytes, Base64.NO_WRAP) },
    private val base64Decoder: (String) -> ByteArray = { encoded -> Base64.decode(encoded, Base64.NO_WRAP) }
) : SecretCipher {

    constructor(alias: String = KEY_ALIAS) : this(alias, { a -> loadOrCreateAndroidKey(a) })

    internal fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        keyLoader(alias)
    }

    internal fun resetKey(): SecretKey = synchronized(keyLock) {
        keyResetter(alias)
    }

    override fun encrypt(plaintext: String): String {
        return try {
            encryptWithKey(plaintext, getOrCreateKey())
        } catch (t: Throwable) {
            if (!isKeyInvalidationError(t)) throw t
            logWarn("Keystore key invalidated during encrypt; regenerating alias '$alias' once", t)
            encryptWithKey(plaintext, resetKey())
        }
    }

    private fun encryptWithKey(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return PREFIX + base64Encoder(combined)
    }

    override fun decryptResult(encoded: String): DecryptResult {
        if (!encoded.startsWith(PREFIX)) return DecryptResult.PermanentCorruption
        return try {
            val combined = base64Decoder(encoded.removePrefix(PREFIX))
            if (combined.size <= GCM_IV_LEN) return DecryptResult.PermanentCorruption
            val iv = combined.copyOfRange(0, GCM_IV_LEN)
            val ct = combined.copyOfRange(GCM_IV_LEN, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            DecryptResult.Ok(String(cipher.doFinal(ct), StandardCharsets.UTF_8))
        } catch (t: Throwable) {
            logWarn("Failed to decrypt key entry", t)
            when {
                t is IllegalArgumentException ||
                    t is AEADBadTagException ||
                    t is BadPaddingException ||
                    t is IllegalBlockSizeException ||
                    isKeyInvalidationError(t) -> DecryptResult.PermanentCorruption
                else -> DecryptResult.TransientError
            }
        }
    }

    override fun decrypt(encoded: String): String? =
        (decryptResult(encoded) as? DecryptResult.Ok)?.plaintext

    private fun logWarn(msg: String, t: Throwable? = null) {
        try {
            if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private val keyLock = Any()

        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

        internal fun isKeyInvalidationError(t: Throwable): Boolean {
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 6) {
                if (cur is UnrecoverableKeyException ||
                    cur is InvalidKeyException ||
                    cur.javaClass.name == "android.security.keystore.KeyPermanentlyInvalidatedException"
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        private fun loadOrCreateAndroidKey(alias: String): SecretKey {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                throw IllegalStateException("Android Keystore AES-GCM requires Android 6.0 (API 23)+")
            }
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = try {
                ks.getKey(alias, null) as? SecretKey
            } catch (t: Throwable) {
                if (!isKeyInvalidationError(t)) throw t
                try {
                    if (ks.containsAlias(alias)) ks.deleteEntry(alias)
                } catch (_: Throwable) {
                }
                null
            }
            if (existing != null) return existing
            return generateFreshAndroidKey(alias)
        }

        private fun resetAndCreateAndroidKey(alias: String): SecretKey {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                throw IllegalStateException("Android Keystore AES-GCM requires Android 6.0 (API 23)+")
            }
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            try {
                if (ks.containsAlias(alias)) ks.deleteEntry(alias)
            } catch (_: Throwable) {
            }
            return generateFreshAndroidKey(alias)
        }

        @TargetApi(Build.VERSION_CODES.M)
        private fun generateFreshAndroidKey(alias: String): SecretKey {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }

        private const val TAG = "AndroidKeystoreCipher"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "xsystem4_plus_drive_sync_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        const val PREFIX = "v1:"
    }
}

class EncryptedKeyStore(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher
) {
    fun isKeyResetRequired(): Boolean = prefs.getBoolean(KEY_RESET_REQUIRED, false)

    fun get(key: String): String {
        if (key == KEY_RESET_REQUIRED) return ""
        val raw = prefs.getString(key, null) ?: return ""
        if (raw.isEmpty()) return ""
        if (raw.startsWith(AndroidKeystoreCipher.PREFIX)) {
            return when (val result = cipher.decryptResult(raw)) {
                is DecryptResult.Ok -> result.plaintext
                DecryptResult.PermanentCorruption -> {
                    logWarn("Keystore decrypt failed for $key; clearing corrupt entry and flagging reset")
                    prefs.edit().remove(key).putBoolean(KEY_RESET_REQUIRED, true).apply()
                    ""
                }
                DecryptResult.TransientError -> {
                    logWarn("Keystore transient decrypt failure for $key; preserving ciphertext")
                    ""
                }
            }
        }
        // Fail closed on unencrypted legacy value: attempt migration or wipe.
        val encrypted = try {
            cipher.encrypt(raw)
        } catch (t: Throwable) {
            logWarn("Keystore encrypt migration failed for $key; removing plaintext", t)
            prefs.edit().remove(key).putBoolean(KEY_RESET_REQUIRED, true).apply()
            return ""
        }
        prefs.edit().putString(key, encrypted).remove(KEY_RESET_REQUIRED).apply()
        return raw
    }

    fun put(key: String, value: String): Boolean {
        if (key == KEY_RESET_REQUIRED) return false
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(key).apply()
            return true
        }
        val encrypted = try {
            cipher.encrypt(trimmed)
        } catch (t: Throwable) {
            logWarn("Keystore encrypt failed for $key; refusing plaintext fallback", t)
            prefs.edit().putBoolean(KEY_RESET_REQUIRED, true).apply()
            return false
        }
        prefs.edit().putString(key, encrypted).remove(KEY_RESET_REQUIRED).apply()
        return true
    }

    fun remove(key: String) {
        if (key == KEY_RESET_REQUIRED) return
        prefs.edit().remove(key).apply()
    }

    private fun logWarn(msg: String, t: Throwable? = null) {
        try {
            if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "EncryptedKeyStore"
        private const val KEY_RESET_REQUIRED = "_keystore_reset_required"
    }
}

data class GameSyncStatus(
    val badge: SyncBadge,
    val lastSyncMs: Long,
    val summary: String
)

class SyncPreferencesStore(context: Context) {
    private val appContext = context.applicationContext
    private val secrets = EncryptedKeyStore(
        appContext.getSharedPreferences(PREFS_SECRETS, Context.MODE_PRIVATE),
        AndroidKeystoreCipher()
    )
    private val meta: SharedPreferences =
        appContext.getSharedPreferences(PREFS_META, Context.MODE_PRIVATE)

    fun saveClientConfig(config: OAuthClientConfig): Boolean {
        val okId = secrets.put(KEY_CLIENT_ID, config.clientId)
        val okSecret = if (config.clientSecret.isNullOrBlank()) {
            secrets.remove(KEY_CLIENT_SECRET)
            true
        } else {
            secrets.put(KEY_CLIENT_SECRET, config.clientSecret)
        }
        if (!okId || !okSecret) return false
        meta.edit()
            .putString(KEY_AUTH_URI, config.authUri)
            .putString(KEY_TOKEN_URI, config.tokenUri)
            .apply()
        return true
    }

    fun loadClientConfig(): OAuthClientConfig? {
        val clientId = secrets.get(KEY_CLIENT_ID).trim()
        if (clientId.isEmpty()) return null
        val clientSecret = secrets.get(KEY_CLIENT_SECRET).trim().ifEmpty { null }
        val authUri = meta.getString(KEY_AUTH_URI, null)?.takeIf { it.isNotBlank() }
            ?: OAuthPkceMath.DEFAULT_AUTH_URI
        val tokenUri = meta.getString(KEY_TOKEN_URI, null)?.takeIf { it.isNotBlank() }
            ?: OAuthPkceMath.DEFAULT_TOKEN_URI
        return OAuthClientConfig(clientId, clientSecret, authUri, tokenUri)
    }

    fun hasClientConfig(): Boolean = loadClientConfig() != null

    fun saveTokens(accessToken: String, refreshToken: String?, expiresAtMs: Long): Boolean {
        if (!refreshToken.isNullOrBlank()) {
            if (!secrets.put(KEY_REFRESH_TOKEN, refreshToken)) {
                return false
            }
        }
        if (!secrets.put(KEY_ACCESS_TOKEN, accessToken)) {
            secrets.remove(KEY_ACCESS_TOKEN)
            return false
        }
        meta.edit().putLong(KEY_ACCESS_EXPIRY_MS, expiresAtMs).apply()
        return true
    }

    fun loadAccessToken(): Pair<String, Long>? {
        val token = secrets.get(KEY_ACCESS_TOKEN).trim()
        if (token.isEmpty()) return null
        val expiry = meta.getLong(KEY_ACCESS_EXPIRY_MS, 0L)
        return token to expiry
    }

    fun loadRefreshToken(): String? = secrets.get(KEY_REFRESH_TOKEN).trim().ifEmpty { null }

    fun isSignedIn(): Boolean = hasClientConfig() && loadRefreshToken() != null

    fun clearTokens() {
        secrets.remove(KEY_ACCESS_TOKEN)
        secrets.remove(KEY_REFRESH_TOKEN)
        val editor = meta.edit().remove(KEY_ACCESS_EXPIRY_MS)
        for (key in meta.all.keys) {
            if (key.startsWith(STATUS_BADGE_PREFIX) ||
                key.startsWith(STATUS_TS_PREFIX) ||
                key.startsWith(STATUS_MSG_PREFIX)
            ) {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    fun getDevFolderId(): String =
        meta.getString(KEY_DEV_FOLDER_ID, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: SaveSyncRules.DEFAULT_DEV_FOLDER_ID

    fun getExtraExcludes(): Set<String> {
        val raw = meta.getString(KEY_EXTRA_EXCLUDES, null) ?: return emptySet()
        return raw.split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun setExtraExcludes(patterns: Set<String>) {
        val normalized = patterns.map { it.trim() }.filter { it.isNotEmpty() }.sorted()
        meta.edit().putString(KEY_EXTRA_EXCLUDES, normalized.joinToString(",")).apply()
    }

    fun getDeviceName(): String {
        val stored = meta.getString(KEY_DEVICE_NAME, null)?.trim()
        if (!stored.isNullOrEmpty()) return stored
        return SaveSyncRules.sanitizeDeviceTag(Build.MODEL, "android")
    }

    fun getGameStatus(gameKey: String): GameSyncStatus {
        if (!isSignedIn()) {
            return GameSyncStatus(SyncBadge.NOT_CONNECTED, 0L, "Not connected")
        }
        val rawBadge = meta.getString(STATUS_BADGE_PREFIX + gameKey, null)
        val badge = rawBadge?.let {
            try {
                SyncBadge.valueOf(it)
            } catch (_: IllegalArgumentException) {
                SyncBadge.PENDING
            }
        } ?: SyncBadge.PENDING
        val ts = meta.getLong(STATUS_TS_PREFIX + gameKey, 0L)
        val summary = meta.getString(STATUS_MSG_PREFIX + gameKey, null) ?: ""
        return GameSyncStatus(badge, ts, summary)
    }

    fun setGameStatus(
        gameKey: String,
        badge: SyncBadge,
        summary: String,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        meta.edit()
            .putString(STATUS_BADGE_PREFIX + gameKey, badge.name)
            .putLong(STATUS_TS_PREFIX + gameKey, timestampMs)
            .putString(STATUS_MSG_PREFIX + gameKey, summary)
            .apply()
    }

    companion object {
        const val PREFS_SECRETS = "xsystem4_drive_secrets"
        const val PREFS_META = "xsystem4_drive_meta"

        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_CLIENT_SECRET = "client_secret"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_AUTH_URI = "auth_uri"
        private const val KEY_TOKEN_URI = "token_uri"
        private const val KEY_ACCESS_EXPIRY_MS = "access_token_expiry_ms"
        private const val KEY_DEV_FOLDER_ID = "dev_folder_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_EXTRA_EXCLUDES = "extra_excludes"
        private const val STATUS_BADGE_PREFIX = "status_badge_"
        private const val STATUS_TS_PREFIX = "status_ts_"
        private const val STATUS_MSG_PREFIX = "status_msg_"
    }
}
