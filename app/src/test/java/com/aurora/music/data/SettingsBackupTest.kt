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
    fun siriMemoryRestoresSummaryAndTimeIncludingEmptyAndLegacyDefaults() {
        val gson = Gson()
        val prefs = mutablePreferencesOf()
        fun backup() = gson.fromJson(gson.toJson(prefs.toBackup()), PrefsBackup::class.java)
        val legacy = backup()
        val empty = prefs.readSiriMemory()
        prefs.writeSiriMemory("喜欢吉列尔斯", 1234)
        val snapshot = backup()
        prefs.writeSiriMemory("后来编辑", 5678)
        prefs.restoreBackup(snapshot, replace = true)
        assertEquals("喜欢吉列尔斯", prefs.readSiriMemory().text)
        assertEquals(1234L, prefs.readSiriMemory().updatedAt)
        prefs.writeSiriMemory("", 9999)
        assertEquals(empty, prefs.readSiriMemory())
        for (defaults in listOf(legacy, backup())) {
            prefs.writeSiriMemory("新记忆", 10000)
            prefs.restoreBackup(defaults, replace = true)
            assertEquals(empty, prefs.readSiriMemory())
        }
    }

    @Test
    fun introModesRoundTripExplicitValuesAndOlderBackupDefaults() {
        val appleMusic = booleanPreferencesKey("apple_music_intro")
        val alwaysOn = booleanPreferencesKey("intro_always_on")
        val source = mutablePreferencesOf()
        val destination = mutablePreferencesOf(appleMusic to true, alwaysOn to true)
        val gson = Gson()
        val olderBackup = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)

        for (enabled in listOf(true, false)) {
            source[appleMusic] = enabled
            source[alwaysOn] = !enabled
            val backup = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)
            destination[appleMusic] = !enabled
            destination[alwaysOn] = enabled
            destination.restoreBackup(backup, replace = true)
            assertEquals(enabled, destination[appleMusic])
            assertEquals(!enabled, destination[alwaysOn])
        }

        destination[appleMusic] = true
        destination[alwaysOn] = true
        destination.restoreBackup(olderBackup, replace = true)
        assertNull(destination[appleMusic])
        assertNull(destination[alwaysOn])
    }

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
    fun songIntroPromptRestorePreservesCustomTextAndClearsItForDefaults() {
        val key = stringPreferencesKey("intro_llm_composition_prompt")
        val source = mutablePreferencesOf()
        val destination = mutablePreferencesOf(key to "后来改写的提示词")
        val gson = Gson()
        val defaults = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)

        val custom = "讲解创作缘由，使用简短句子。"
        source[key] = custom
        val customized = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)
        destination.restoreBackup(customized, replace = true)
        assertEquals(custom, destination[key])

        destination.restoreBackup(defaults, replace = true)
        assertNull(destination[key])
    }

    @Test
    fun introRepeatIntervalRoundTripsExplicitChoicesAndDefault() {
        val key = intPreferencesKey("intro_repeat_interval_minutes")
        val gson = Gson()
        val source = mutablePreferencesOf()
        val destination = mutablePreferencesOf(key to 120)
        val defaults = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)

        for (minutes in INTRO_REPEAT_INTERVAL_OPTIONS) {
            source[key] = minutes
            val snapshot = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)
            destination[key] = if (minutes == 0) 120 else 0
            destination.restoreBackup(snapshot, replace = true)
            assertEquals(minutes, resolveIntroRepeatIntervalMinutes(destination[key]))
        }
        destination.restoreBackup(defaults, replace = true)
        assertEquals(30, resolveIntroRepeatIntervalMinutes(destination[key]))

        destination[key] = 300
        destination.restoreBackup(defaults, replace = false)
        assertEquals(300, resolveIntroRepeatIntervalMinutes(destination[key]))
    }

    @Test
    fun remoteArtworkAndCacheRetentionRoundTripThroughBackup() {
        val artwork = booleanPreferencesKey("download_remote_artwork")
        val policies = stringPreferencesKey("cache_policies")
        val gson = Gson()
        val source = mutablePreferencesOf()
        val destination = mutablePreferencesOf()
        val defaults = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)

        for ((enabled, days) in listOf(true to -1, false to 0)) {
            val policy = """{"image_art":{"maxMb":512,"maxAgeDays":$days}}"""
            source[artwork] = enabled
            source[policies] = policy
            val snapshot = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)
            destination[artwork] = !enabled
            destination[policies] = "{}"
            destination.restoreBackup(snapshot, replace = true)
            assertEquals(enabled, destination[artwork])
            assertEquals(policy, destination[policies])
        }

        destination[artwork] = true
        destination.restoreBackup(defaults, replace = true)
        assertNull(destination[artwork])
        assertNull(destination[policies])
    }

    @Test
    fun siriTaskRestoresExplicitValuesAndResetsToImplicitDefaults() {
        val tasks = stringPreferencesKey("ai_tasks")
        val json = """{"siri":{"debugInfo":false,"maxLibrarySteps":23,"siriToolHintMode":"AI","siriPauseMusicWhileListening":false,"siriDuckMusicWhileSpeaking":false,"siriVoice":"zh-CN-XiaoxiaoNeural","siriRate":1.25}}"""
        val gson = Gson()
        val target = mutablePreferencesOf(tasks to """{"siri":{"debugInfo":true,"maxLibrarySteps":5}}""")
        for (mode in listOf(null) + SiriListeningMode.entries) {
            val snapshot = if (mode == null) json else json.replace(
                "\"siri\":{", "\"siri\":{\"siriListeningMode\":\"$mode\",",
            )
            val source = mutablePreferencesOf(tasks to snapshot)
            val explicit = gson.fromJson(gson.toJson(source.toBackup()), PrefsBackup::class.java)
            target.restoreBackup(explicit, replace = true)
            assertEquals(snapshot, target[tasks])
        }

        val defaults = gson.fromJson(gson.toJson(mutablePreferencesOf().toBackup()), PrefsBackup::class.java)
        target.restoreBackup(defaults, replace = true)
        assertNull(target[tasks])
        assertEquals(SiriToolHintMode.AI, AiTaskPrefs().siriToolHintMode)
        assertEquals(SiriListeningMode.HOLD, AiTaskPrefs().siriListeningMode)
        assertEquals(SiriListeningMode.HOLD, gson.fromJson("\"ON\"", SiriListeningMode::class.java))
        assertEquals(true, AiTaskPrefs().siriPauseMusicWhileListening)
        assertEquals(true, AiTaskPrefs().siriDuckMusicWhileSpeaking)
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
