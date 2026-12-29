package io.github.kichikuou.xsystem4

import android.content.Context
import android.content.SharedPreferences

interface KeyValueStore {
    fun getString(key: String, defaultValue: String?): String?
    fun putString(key: String, value: String)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)
}

class SharedPrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getInt(key: String, defaultValue: Int): Int =
        prefs.getInt(key, defaultValue)

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }
}

class GameControlPrefs(private val store: KeyValueStore) {
    fun getPreset(gameId: String): ControlPreset =
        ControlPreset.fromStorage(store.getString(key(gameId, "preset"), null))

    fun setPreset(gameId: String, preset: ControlPreset) {
        store.putString(key(gameId, "preset"), preset.name)
    }

    fun isPortraitTopAlign(gameId: String): Boolean =
        store.getBoolean(key(gameId, "portrait_top"), false)

    fun setPortraitTopAlign(gameId: String, enabled: Boolean) {
        store.putBoolean(key(gameId, "portrait_top"), enabled)
    }

    fun getOpacityPercent(gameId: String): Int =
        SideControlsLayoutMath.clampOpacity(
            store.getInt(key(gameId, "opacity"), SideControlsLayoutMath.DEFAULT_OPACITY_PERCENT)
        )

    fun setOpacityPercent(gameId: String, percent: Int) {
        store.putInt(key(gameId, "opacity"), SideControlsLayoutMath.clampOpacity(percent))
    }

    fun isHapticsEnabled(gameId: String): Boolean =
        store.getBoolean(key(gameId, "haptics"), true)

    fun setHapticsEnabled(gameId: String, enabled: Boolean) {
        store.putBoolean(key(gameId, "haptics"), enabled)
    }

    fun isSharpFontEnabled(gameId: String): Boolean =
        store.getBoolean(key(gameId, "sharp_font"), false)

    fun setSharpFontEnabled(gameId: String, enabled: Boolean) {
        store.putBoolean(key(gameId, "sharp_font"), enabled)
    }

    private fun key(gameId: String, field: String): String {
        val safe = gameId.trim().ifEmpty { "default" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "ctrl_${safe}_$field"
    }

    companion object {
        private const val PREFS_NAME = "xsystem4_plus_controls"

        fun create(context: Context): GameControlPrefs =
            GameControlPrefs(SharedPrefsStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)))
    }
}
