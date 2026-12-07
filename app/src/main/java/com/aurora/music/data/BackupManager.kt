package com.aurora.music.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.aurora.music.data.ebook.EbookPrefs
import com.aurora.music.util.AppLocale
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PrefsBackup(
    val strings: Map<String, String> = emptyMap(),
    val ints: Map<String, Int> = emptyMap(),
    val longs: Map<String, Long> = emptyMap(),
    val booleans: Map<String, Boolean> = emptyMap(),
    val floats: Map<String, Float> = emptyMap(),
    val stringSets: Map<String, List<String>> = emptyMap(),
)

data class AuroraBackup(
    val version: Int = 1,
    val createdAt: Long = 0L,
    val prefs: PrefsBackup = PrefsBackup(),
    val localStore: String = "",
    val playHistory: List<PlayEvent> = emptyList(),
    val ebookPrefs: PrefsBackup? = null,
    val languageTag: String? = null,
)

class BackupManager(
    private val context: Context,
    private val ebookPrefs: EbookPrefs,
    private val settingsStore: SettingsStore,
    private val localStore: LocalStore,
    private val playHistory: PlayHistoryStore,
) {
    private val gson = Gson()
    private val lock = Mutex()

    suspend fun export(nowMs: Long): String = lock.withLock {
        val backup = AuroraBackup(
            version = 2,
            createdAt = nowMs,
            prefs = settingsStore.exportPrefs(),
            localStore = localStore.exportJson(),
            playHistory = playHistory.snapshot(),
            ebookPrefs = ebookPrefs.exportPrefs(),
            languageTag = AppLocale.persistedTag(context),
        )
        gson.toJson(backup)
    }

    suspend fun import(json: String): Boolean = lock.withLock {
        val document = gson.fromJson(json, JsonObject::class.java) ?: return@withLock false
        if (!document.has("version") || document.get("prefs")?.isJsonObject != true ||
            document.get("localStore")?.isJsonPrimitive != true ||
            document.get("playHistory")?.isJsonArray != true
        ) return@withLock false
        val backup = gson.fromJson(document, AuroraBackup::class.java)
        if (backup.version !in 1..2) return@withLock false
        val replace = backup.version == 2
        if (replace && (backup.ebookPrefs == null || backup.languageTag !in AppLocale.options)) {
            return@withLock false
        }
        backup.prefs.validate()
        backup.ebookPrefs?.validate()
        settingsStore.importPrefs(backup.prefs, replace)
        backup.ebookPrefs?.let { ebookPrefs.importPrefs(it, replace) }
        if (backup.localStore.isNotBlank()) localStore.importJson(backup.localStore)
        playHistory.restore(backup.playHistory)
        backup.languageTag?.let { AppLocale.setTag(context, it) }
        true
    }
}

private fun PrefsBackup.validate() {
    val names = mutableSetOf<String>()
    for (values in listOf(strings, ints, longs, booleans, floats, stringSets)) {
        for ((key, value) in values) {
            require(key.isNotBlank() && names.add(key))
            require(value != null)
        }
    }
    require(floats.values.all { it.isFinite() })
    require(stringSets.values.all { it.all { element -> (element as String?) != null } })
}

internal fun Preferences.toBackup(): PrefsBackup {
    val strings = mutableMapOf<String, String>()
    val ints = mutableMapOf<String, Int>()
    val longs = mutableMapOf<String, Long>()
    val booleans = mutableMapOf<String, Boolean>()
    val floats = mutableMapOf<String, Float>()
    val sets = mutableMapOf<String, List<String>>()
    for ((k, v) in asMap()) when (v) {
        is String -> strings[k.name] = v
        is Int -> ints[k.name] = v
        is Long -> longs[k.name] = v
        is Boolean -> booleans[k.name] = v
        is Float -> floats[k.name] = v
        is Set<*> -> sets[k.name] = v.filterIsInstance<String>()
    }
    return PrefsBackup(strings, ints, longs, booleans, floats, sets)
}

internal fun MutablePreferences.restoreBackup(b: PrefsBackup, replace: Boolean) {
    if (replace) clear()
    b.strings.forEach { (k, v) -> this[stringPreferencesKey(k)] = v }
    b.ints.forEach { (k, v) -> this[intPreferencesKey(k)] = v }
    b.longs.forEach { (k, v) -> this[longPreferencesKey(k)] = v }
    b.booleans.forEach { (k, v) -> this[booleanPreferencesKey(k)] = v }
    b.floats.forEach { (k, v) -> this[floatPreferencesKey(k)] = v }
    b.stringSets.forEach { (k, v) -> this[stringSetPreferencesKey(k)] = v.toSet() }
}
