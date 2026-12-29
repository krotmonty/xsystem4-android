package io.github.kichikuou.xsystem4.sync

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveSyncComponentsTest {

    private class InMemorySharedPreferences : SharedPreferences {
        val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map
        override fun getString(key: String, defValue: String?): String? =
            (map[key] as? String) ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                pending[key] = value
                removals.remove(key)
            }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply {
                removals.add(key)
                pending.remove(key)
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                for (k in removals) map.remove(k)
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    @Test
    fun escapeQueryValueEscapesBackslashesAndSingleQuotes() {
        assertEquals("Rance\\'s\\\\Save", DriveQueryHelper.escapeQueryValue("Rance's\\Save"))
        assertEquals("SaveA.asd", DriveQueryHelper.escapeQueryValue("SaveA.asd"))
    }

    @Test
    fun buildMultipartBodyFormatsMetadataAndBinaryPayload() {
        val boundary = "test_boundary_123"
        val metadata = """{"name":"SaveA.asd","parents":["folder1"]}"""
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x7F)
        val body = DriveQueryHelper.buildMultipartBody(boundary, metadata, "application/octet-stream", payload)
        val text = String(body, Charsets.ISO_8859_1)

        assertTrue(text.startsWith("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n"))
        assertTrue(text.contains("--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"))
        assertTrue(text.endsWith("\r\n--$boundary--\r\n"))
    }

    @Test
    fun encryptedKeyStoreEncryptsDecryptsAndFailsClosed() {
        val prefs = InMemorySharedPreferences()
        var mode = "ok"
        val fakeCipher = object : SecretCipher {
            override fun encrypt(plaintext: String): String {
                if (mode == "fail_encrypt") throw IllegalStateException("Keystore unavailable")
                return AndroidKeystoreCipher.PREFIX + "ENC($plaintext)"
            }
            override fun decrypt(encoded: String): String? =
                (decryptResult(encoded) as? DecryptResult.Ok)?.plaintext
            override fun decryptResult(encoded: String): DecryptResult = when (mode) {
                "corrupt" -> DecryptResult.PermanentCorruption
                "transient" -> DecryptResult.TransientError
                else -> {
                    val inner = encoded.removePrefix(AndroidKeystoreCipher.PREFIX)
                    if (inner.startsWith("ENC(") && inner.endsWith(")")) {
                        DecryptResult.Ok(inner.substring(4, inner.length - 1))
                    } else {
                        DecryptResult.PermanentCorruption
                    }
                }
            }
        }

        val store = EncryptedKeyStore(prefs, fakeCipher)
        assertTrue(store.put("refresh_token", "tok-123"))
        assertTrue(prefs.getString("refresh_token", "")!!.startsWith("v1:"))
        assertEquals("tok-123", store.get("refresh_token"))
        assertFalse(store.isKeyResetRequired())

        // Transient error preserves ciphertext
        mode = "transient"
        assertEquals("", store.get("refresh_token"))
        assertTrue(prefs.contains("refresh_token"))

        // Permanent corruption wipes entry and flags reset
        mode = "corrupt"
        assertEquals("", store.get("refresh_token"))
        assertNull(prefs.getString("refresh_token", null))
        assertTrue(store.isKeyResetRequired())

        // Refuses plaintext fallback when encrypt fails
        mode = "fail_encrypt"
        assertFalse(store.put("refresh_token", "secret-new"))
        assertNull(prefs.getString("refresh_token", null))
    }
}
