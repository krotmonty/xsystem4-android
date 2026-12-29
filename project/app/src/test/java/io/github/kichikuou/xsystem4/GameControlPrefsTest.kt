package io.github.kichikuou.xsystem4

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameControlPrefsTest {

    private class FakeKeyValueStore : KeyValueStore {
        private val strings = mutableMapOf<String, String>()
        private val bools = mutableMapOf<String, Boolean>()
        private val ints = mutableMapOf<String, Int>()

        override fun getString(key: String, defaultValue: String?): String? = strings[key] ?: defaultValue
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = bools[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { bools[key] = value }
        override fun getInt(key: String, defaultValue: Int): Int = ints[key] ?: defaultValue
        override fun putInt(key: String, value: Int) { ints[key] = value }
    }

    @Test
    fun presetPersistsPerGameIndependently() {
        val prefs = GameControlPrefs(FakeKeyValueStore())
        assertEquals(ControlPreset.DUNGEON, prefs.getPreset("Rance6"))
        assertEquals(ControlPreset.DUNGEON, prefs.getPreset("SengokuRance"))

        prefs.setPreset("Rance6", ControlPreset.VN)
        prefs.setPreset("SengokuRance", ControlPreset.HIDDEN)

        assertEquals(ControlPreset.VN, prefs.getPreset("Rance6"))
        assertEquals(ControlPreset.HIDDEN, prefs.getPreset("SengokuRance"))
    }

    @Test
    fun portraitTopAlignOpacityHapticsAndSharpFontPersistWithSafeDefaults() {
        val prefs = GameControlPrefs(FakeKeyValueStore())
        assertFalse(prefs.isPortraitTopAlign("Rance6"))
        assertEquals(40, prefs.getOpacityPercent("Rance6"))
        assertTrue(prefs.isHapticsEnabled("Rance6"))
        assertFalse(prefs.isSharpFontEnabled("Rance6"))

        prefs.setPortraitTopAlign("Rance6", true)
        prefs.setOpacityPercent("Rance6", 95) // clamps to 80
        prefs.setHapticsEnabled("Rance6", false)
        prefs.setSharpFontEnabled("Rance6", true)

        assertTrue(prefs.isPortraitTopAlign("Rance6"))
        assertEquals(80, prefs.getOpacityPercent("Rance6"))
        assertFalse(prefs.isHapticsEnabled("Rance6"))
        assertTrue(prefs.isSharpFontEnabled("Rance6"))
    }
}
