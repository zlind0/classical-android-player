package com.aurora.music.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsBackupTest {
    @Test
    fun snapshotRoundTripsAllPreferenceTypesAndRestoresDefaults() {
        val source = mutablePreferencesOf(
            booleanPreferencesKey("sonic_auto_analyze") to true,
            floatPreferencesKey("ui_large_font_scale") to 1.5f,
            intPreferencesKey("abook_seek_sec") to 20,
            longPreferencesKey("eexport_root") to Long.MAX_VALUE,
            stringPreferencesKey("llm_target_language") to "简体中文",
            stringSetPreferencesKey("abook_skip_keywords") to setOf("intro", "credits"),
        )
        val gson = Gson()
        val snapshot = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)
        val laterSetting = booleanPreferencesKey("skip_silence")
        val destination = mutablePreferencesOf(laterSetting to true)

        destination.restoreBackup(snapshot, replace = true)

        assertEquals(source.asMap(), destination.asMap())
        assertNull(destination[laterSetting])
    }

    @Test
    fun legacyBackupKeepsSettingsAbsentFromItsSnapshot() {
        val crossfade = intPreferencesKey("crossfade_sec")
        val sonic = booleanPreferencesKey("sonic_auto_analyze")
        val preferences = mutablePreferencesOf(crossfade to 9, sonic to true)

        preferences.restoreBackup(PrefsBackup(ints = mapOf(crossfade.name to 3)), replace = false)

        assertEquals(3, preferences[crossfade])
        assertEquals(true, preferences[sonic])
    }
}
