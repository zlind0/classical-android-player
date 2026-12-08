package com.aurora.music.data

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.aurora.music.data.audiobook.AudiobookRootRow
import com.aurora.music.data.audiobook.AudiobookStore
import com.aurora.music.data.ebook.EbookPrefs
import com.aurora.music.data.ebook.EbookRootRow
import com.aurora.music.data.ebook.EbookStore
import com.aurora.music.data.relay.RelayConfig
import com.aurora.music.data.relay.RelaySettings
import com.aurora.music.data.video.VideoFillAspect
import com.aurora.music.data.video.VideoFeedController
import com.aurora.music.data.video.VideoFeedPrefs
import com.aurora.music.util.AppLocale
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.security.MessageDigest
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

private data class AuroraBackup(
    val version: Int = 1,
    val createdAt: Long = 0L,
    val prefs: PrefsBackup = PrefsBackup(),
    val localStore: String = "",
    val playHistory: List<PlayEvent> = emptyList(),
    val ebookPrefs: PrefsBackup? = null,
    val languageTag: String? = null,
    val relay: RelaySettings? = null,
    val video: VideoFeedPrefs? = null,
    val modelStorage: ModelStorageConfig? = null,
    val musicRoots: List<MusicRoot>? = null,
    val mergeNoiseMax: Int? = null,
    val ebookRoots: List<EbookRootRow>? = null,
    val audiobookRoots: List<AudiobookRootRow>? = null,
    val convolution: String? = null,
    val fonts: Map<String, String> = emptyMap(),
)

internal enum class BackupLibraryDirectories { ABSENT, EMPTY, CONFIGURED }

internal enum class BackupRestoreResult { RESTORED, INVALID, ACCESS_REQUIRED, DIRECTORIES_UNAVAILABLE }

class BackupManager(
    private val context: Context,
    private val ebookPrefs: EbookPrefs,
    private val settingsStore: SettingsStore,
    private val localStore: LocalStore,
    private val playHistory: PlayHistoryStore,
    private val relay: RelayConfig,
    private val video: VideoFeedController,
    private val modelStorage: ModelStorageManager,
    private val musicRoots: MusicRootsStore,
    private val scans: LibraryScanManager,
    private val ebooks: EbookStore,
    private val audiobooks: AudiobookStore,
) {
    private val gson = Gson()
    private val lock = Mutex()

    suspend fun export(nowMs: Long): String = lock.withLock {
        val prefs = settingsStore.exportPrefs()
        val reading = ebookPrefs.exportPrefs()
        val impulse = prefs.strings["dsp_conv_path"]?.let(::File)?.takeIf {
            it.isFile && it.canonicalFile.parentFile == context.filesDir.canonicalFile &&
                (it.name == "ir_active.wav" || it.name.startsWith("ir_restored_"))
        }
        val fontDir = File(context.filesDir, "fonts").canonicalFile
        val fonts = fontPaths(reading).map(::File).distinct().filter {
            isFontName(it.name) && it.canonicalFile.parentFile == fontDir && it.isFile
        }
        val backup = AuroraBackup(
            version = 3,
            createdAt = nowMs,
            prefs = prefs,
            localStore = localStore.exportJson(),
            playHistory = playHistory.snapshot(),
            ebookPrefs = reading,
            languageTag = AppLocale.persistedTag(context),
            relay = relay.current,
            video = video.exportPrefs(),
            modelStorage = modelStorage.config.value,
            musicRoots = musicRoots.exportRoots(),
            mergeNoiseMax = musicRoots.mergeNoiseMax.value,
            ebookRoots = ebooks.exportRoots(),
            audiobookRoots = audiobooks.exportRoots(),
            convolution = impulse?.let { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) },
            fonts = fonts.associate { it.path to Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) },
        )
        gson.toJson(backup)
    }

    internal fun libraryDirectories(json: String): BackupLibraryDirectories {
        val backup = requireNotNull(decodeBackup(json))
        val roots = listOfNotNull(backup.musicRoots, backup.ebookRoots, backup.audiobookRoots)
        return when {
            roots.isEmpty() -> BackupLibraryDirectories.ABSENT
            roots.any { it.isNotEmpty() } -> BackupLibraryDirectories.CONFIGURED
            else -> BackupLibraryDirectories.EMPTY
        }
    }

    internal suspend fun import(json: String, restoreDirectories: Boolean): BackupRestoreResult = lock.withLock {
        val backup = decodeBackup(json) ?: return@withLock BackupRestoreResult.INVALID
        val replace = backup.version >= 2
        if (replace && (backup.ebookPrefs == null || backup.languageTag !in AppLocale.options)) {
            return@withLock BackupRestoreResult.INVALID
        }
        if (backup.version == 3 && (backup.relay == null || backup.video == null ||
                backup.modelStorage == null || backup.musicRoots == null || backup.mergeNoiseMax == null ||
                backup.ebookRoots == null || backup.audiobookRoots == null)
        ) return@withLock BackupRestoreResult.INVALID
        if (backup.modelStorage != null && modelStorage.migration.value is ModelStorageManager.MigrationState.Running) {
            return@withLock BackupRestoreResult.INVALID
        }
        val musicDirectories = backup.musicRoots.takeIf { restoreDirectories }
        val ebookDirectories = backup.ebookRoots.takeIf { restoreDirectories }
        val audiobookDirectories = backup.audiobookRoots.takeIf { restoreDirectories }
        if ((musicDirectories != null && scans.scanningIds.value.isNotEmpty()) ||
            (ebookDirectories != null && ebooks.scanProgress.value.running) ||
            (audiobookDirectories != null && audiobooks.scanProgress.value.running)
        ) return@withLock BackupRestoreResult.INVALID
        backup.modelStorage?.let {
            require(it.mode in ModelStorageMode.entries && it.access in ModelStorageAccess.entries)
            require(it.isApp || it.path.startsWith("/"))
        }
        musicDirectories?.let { roots ->
            require(roots.map { it.id }.distinct().size == roots.size)
            require(roots.all { it.id > 0 && it.rootPath.startsWith("/") && it.storageType in StorageType.entries })
        }
        ebookDirectories?.let { roots ->
            require(roots.map { it.id }.distinct().size == roots.size)
            require(roots.all { validRoot(it.id, it.rootPath, it.storageType) })
        }
        audiobookDirectories?.let { roots ->
            require(roots.map { it.id }.distinct().size == roots.size)
            require(roots.all { validRoot(it.id, it.rootPath, it.storageType) })
        }
        val paths = musicDirectories.orEmpty().map { it.rootPath } +
            ebookDirectories.orEmpty().map { it.rootPath } +
            audiobookDirectories.orEmpty().map { it.rootPath }
        if (paths.isNotEmpty() && !canScanStorage(context)) {
            return@withLock BackupRestoreResult.ACCESS_REQUIRED
        }
        if (paths.distinct().any { path ->
                val directory = File(path)
                !directory.isDirectory || !directory.canRead()
            }
        ) return@withLock BackupRestoreResult.DIRECTORIES_UNAVAILABLE
        backup.relay?.let { require(it.proxyPort in 1..65535) }
        backup.video?.let { require(it.fillAspect in VideoFillAspect.entries) }
        backup.prefs.validate()
        backup.ebookPrefs?.validate()
        val local = localStore.parseBackup(backup.localStore)
        val events: List<PlayEvent?> = backup.playHistory
        require(events.all { it?.songId?.isNotBlank() == true })
        val impulse = backup.convolution?.let { Base64.decode(it, Base64.DEFAULT) }
        val reading = backup.ebookPrefs
        val fontPaths = reading?.let(::fontPaths).orEmpty()
        val fonts = backup.fonts.map { (path, encoded) ->
            val name = File(path).name
            require(path in fontPaths && isFontName(name))
            Triple(path, name, Base64.decode(encoded, Base64.DEFAULT))
        }
        require(fonts.map { it.second }.distinct().size == fonts.size)
        val restoredFonts = fonts.associate { (oldPath, name, bytes) ->
            val target = File(context.filesDir, "fonts/$name")
            target.writeBackupAsset(bytes)
            oldPath to target.absolutePath
        }
        val prefs = if (impulse != null) {
            // The playback engines reload convolution when the configured path changes.
            val digest = MessageDigest.getInstance("SHA-256").digest(impulse)
                .joinToString("") { "%02x".format(it) }
            val target = File(context.filesDir, "ir_restored_$digest.wav")
            target.writeBackupAsset(impulse)
            backup.prefs.withString("dsp_conv_path", target.absolutePath)
        } else backup.prefs
        settingsStore.importPrefs(prefs, replace)
        if (reading != null) {
            var restoredReading: PrefsBackup = reading
            reading.strings["font_path"]?.let { path ->
                restoredReading = restoredReading.withString("font_path", restoredFonts[path] ?: path)
            }
            if ("font_recent" in reading.strings) {
                val recent = recentFonts(reading).map { restoredFonts[it] ?: it }
                restoredReading = restoredReading.withString("font_recent", gson.toJson(recent))
            }
            ebookPrefs.importPrefs(restoredReading, replace)
        }
        localStore.restoreBackup(local)
        playHistory.restore(backup.playHistory)
        backup.relay?.let(relay::save)
        backup.video?.let(video::importPrefs)
        backup.modelStorage?.let(modelStorage::importConfig)
        backup.mergeNoiseMax?.let { noiseMax ->
            if (musicDirectories != null) musicRoots.importRoots(musicDirectories, noiseMax)
            else musicRoots.setMergeNoiseMax(noiseMax)
        }
        ebookDirectories?.let { ebooks.importRoots(it) }
        audiobookDirectories?.let { audiobooks.importRoots(it) }
        backup.languageTag?.let { AppLocale.setTag(context, it) }
        BackupRestoreResult.RESTORED
    }

    private fun decodeBackup(json: String): AuroraBackup? {
        val document = gson.fromJson(json, JsonObject::class.java) ?: return null
        if (!document.has("version") || document.get("prefs")?.isJsonObject != true ||
            document.get("localStore")?.isJsonPrimitive != true ||
            document.get("playHistory")?.isJsonArray != true
        ) return null
        return gson.fromJson(document, AuroraBackup::class.java).takeIf { it.version in 1..3 }
    }

    private fun recentFonts(prefs: PrefsBackup): List<String> = prefs.strings["font_recent"]?.let {
        gson.fromJson(it, Array<String>::class.java)?.toList()
    }.orEmpty()

    private fun fontPaths(prefs: PrefsBackup): List<String> =
        listOfNotNull(prefs.strings["font_path"]?.takeIf { it.isNotBlank() }) + recentFonts(prefs)

}

private fun PrefsBackup.withString(key: String, value: String) =
    copy(strings = strings + (key to value))

private fun validRoot(id: Long, path: String, type: String): Boolean =
    id > 0 && path.startsWith("/") && StorageType.entries.any { it.name == type }

private fun isFontName(name: String): Boolean =
    '\\' !in name && name.substringAfterLast('.', "").lowercase() in setOf("otf", "ttf")

private fun File.writeBackupAsset(bytes: ByteArray) {
    check(parentFile?.let { it.isDirectory || it.mkdirs() } == true)
    val atomic = AtomicFile(this)
    val output = atomic.startWrite()
    try {
        output.write(bytes)
        atomic.finishWrite(output)
    } catch (e: Exception) {
        atomic.failWrite(output)
        throw e
    }
}

private fun PrefsBackup.validate() {
    val names = mutableSetOf<String>()
    val maps: List<Map<String, Any?>> = listOf(strings, ints, longs, booleans, floats, stringSets)
    for (values in maps) {
        for ((key, value) in values) {
            require(key.isNotBlank() && names.add(key))
            require(value != null)
        }
    }
    require(floats.values.all { it.isFinite() })
    val sets: Collection<List<String?>> = stringSets.values
    require(sets.all { it.none { element -> element == null } })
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
