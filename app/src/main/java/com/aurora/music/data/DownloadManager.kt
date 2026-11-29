package com.aurora.music.data

import android.content.Context
import android.net.Uri
import com.aurora.music.model.Song
import com.aurora.music.util.accentFor
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

data class DownloadedSong(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: String,
    val artistId: String,
    val durationSec: Int,
    val audioPath: String,
    val coverPath: String,
    // nullable because gson injects null not the kotlin default for fields missing from older records
    val suffix: String? = "",
    val bitrateKbps: Int = 0,
    val sampleRateHz: Int = 0,
    val bitDepth: Int = 0,
    val serverId: String? = "",
) {
    fun toSong(): Song = Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        artworkUrl = if (coverPath.isNotBlank()) Uri.fromFile(File(coverPath)).toString() else "",
        durationSec = durationSec,
        accent = accentFor(id),
        streamUrl = Uri.fromFile(File(audioPath)).toString(),
        albumId = albumId,
        artistId = artistId,
        suffix = suffix ?: "",
        bitrateKbps = bitrateKbps,
        sampleRateHz = sampleRateHz,
        bitDepth = bitDepth,
    )
}

sealed interface DownloadState {
    data object Queued : DownloadState
    data class Downloading(val progress: Float) : DownloadState
    data object Done : DownloadState
    data object Failed : DownloadState
}

data class DownloadedCollection(
    val id: String,
    val kind: String,
    val title: String,
    val subtitle: String,
    val coverPath: String,
    val trackIds: List<String>,
    val serverId: String? = "",
)

class DownloadManager(
    context: Context,
    private val streamUrlProvider: (String, Int, Boolean) -> String? = { _, _, _ -> null },
    private val downloadBitrateProvider: () -> Int = { 0 },
    private val currentServerIdProvider: () -> String = { "" },
    private val resolveSentinel: (String) -> String? = { null },
) {

    private val dir = File(context.filesDir, "downloads").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")
    private val collectionsFile = File(dir, "collections.json")
    private val gson = Gson()
    private val http = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = java.util.concurrent.atomic.AtomicBoolean(false)

    // 启动时后台解析下载索引/合集，不占 Application.onCreate 主线程。
    private val _downloads = MutableStateFlow<Map<String, DownloadedSong>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadedSong>> = _downloads.asStateFlow()

    private val _collections = MutableStateFlow<List<DownloadedCollection>>(emptyList())
    val collections: StateFlow<List<DownloadedCollection>> = _collections.asStateFlow()

    init {
        scope.launch { ensureLoaded() }
    }

    /** 后台还没读完就被访问时，在调用线程同步补读一次。 */
    private fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(this) {
            if (loaded.get()) return
            _downloads.value = loadIndex()
            _collections.value = loadCollections()
            loaded.set(true)
        }
    }

    fun downloadCollection(id: String, kind: String, title: String, subtitle: String, coverUrl: String, songs: List<Song>) {
        ensureLoaded()
        scope.launch {
            val coverFile = File(dir, "col_$id.jpg")
            runCatching { if (coverUrl.isNotBlank()) downloadTo(coverUrl, coverFile) {} }
            val collection = DownloadedCollection(id, kind, title, subtitle, if (coverFile.exists()) coverFile.absolutePath else "", songs.map { it.id }, currentServerIdProvider())
            _collections.update { (it.filterNot { c -> c.id == id }) + collection }
            saveCollections()
        }
        downloadAll(songs)
    }

    fun removeCollection(id: String) {
        ensureLoaded()
        val col = _collections.value.firstOrNull { it.id == id } ?: return
        col.trackIds.forEach { removeDownload(it) }
        runCatching { if (col.coverPath.isNotBlank()) File(col.coverPath).delete() }
        _collections.update { it.filterNot { c -> c.id == id } }
        saveCollections()
    }

    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states.asStateFlow()

    fun isDownloaded(id: String): Boolean { ensureLoaded(); return _downloads.value.containsKey(id) }
    fun get(id: String): DownloadedSong? { ensureLoaded(); return _downloads.value[id] }

    // local-only: single library, ids are never namespaced
    fun getByOriginalId(originalId: String): DownloadedSong? { ensureLoaded(); return _downloads.value[originalId] }

    fun downloadSong(song: Song) {
        ensureLoaded()
        if (isDownloaded(song.id) || _states.value[song.id] is DownloadState.Downloading) return
        setState(song.id, DownloadState.Queued)
        scope.launch { doDownload(song) }
    }

    fun downloadAll(songs: List<Song>) = songs.forEach { downloadSong(it) }

    fun removeDownload(id: String) {
        ensureLoaded()
        val d = _downloads.value[id] ?: return
        runCatching { File(d.audioPath).delete() }
        runCatching { if (d.coverPath.isNotBlank()) File(d.coverPath).delete() }
        _downloads.update { it - id }
        _states.update { it - id }
        saveIndex()
    }

    fun clearAll() {
        _downloads.value.keys.toList().forEach { removeDownload(it) }
    }

    fun totalBytes(): Long { ensureLoaded(); return _downloads.value.values.sumOf {
        runCatching { File(it.audioPath).length() + (if (it.coverPath.isNotBlank()) File(it.coverPath).length() else 0L) }.getOrDefault(0L)
    } }

    private suspend fun doDownload(song: Song) {
        try {
            setState(song.id, DownloadState.Downloading(0f))
            val audioFile = File(dir, "${song.id}.audio")
            val bitrate = downloadBitrateProvider()
            val audioUrl = streamUrlProvider(song.id, bitrate, bitrate == 0) ?: song.streamUrl
            downloadTo(audioUrl, audioFile) { p -> setState(song.id, DownloadState.Downloading(p)) }
            val coverFile = File(dir, "${song.id}.jpg")
            runCatching { if (song.artworkUrl.isNotBlank()) downloadTo(song.artworkUrl, coverFile) {} }
            val entry = DownloadedSong(
                id = song.id, title = song.title, artist = song.artist, album = song.album,
                albumId = song.albumId, artistId = song.artistId, durationSec = song.durationSec,
                audioPath = audioFile.absolutePath,
                coverPath = if (coverFile.exists()) coverFile.absolutePath else "",
                suffix = if (bitrate == 0) song.suffix else "mp3",
                bitrateKbps = if (bitrate == 0) song.bitrateKbps else bitrate,
                sampleRateHz = song.sampleRateHz,
                bitDepth = song.bitDepth,
                serverId = currentServerIdProvider(),
            )
            _downloads.update { it + (song.id to entry) }
            saveIndex()
            setState(song.id, DownloadState.Done)
        } catch (e: Exception) {
            runCatching { File(dir, "${song.id}.audio").delete() }
            setState(song.id, DownloadState.Failed)
        }
    }

    private fun downloadTo(url: String, file: File, onProgress: (Float) -> Unit) {
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val total = body.contentLength()
            body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var readTotal = 0L
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) onProgress((readTotal.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
    }

    private fun setState(id: String, state: DownloadState) = _states.update { it + (id to state) }

    private fun loadIndex(): Map<String, DownloadedSong> = runCatching {
        if (!indexFile.exists()) return@runCatching emptyMap<String, DownloadedSong>()
        val type = object : TypeToken<List<DownloadedSong>>() {}.type
        val list: List<DownloadedSong> = gson.fromJson(indexFile.readText(), type) ?: emptyList()
        list.filter { File(it.audioPath).exists() }.associateBy { it.id }
    }.getOrDefault(emptyMap())

    private fun saveIndex() = runCatching {
        indexFile.writeText(gson.toJson(_downloads.value.values.toList()))
    }

    private fun loadCollections(): List<DownloadedCollection> = runCatching {
        if (!collectionsFile.exists()) return@runCatching emptyList<DownloadedCollection>()
        val type = object : TypeToken<List<DownloadedCollection>>() {}.type
        gson.fromJson<List<DownloadedCollection>>(collectionsFile.readText(), type) ?: emptyList()
    }.getOrDefault(emptyList())

    private fun saveCollections() = runCatching {
        collectionsFile.writeText(gson.toJson(_collections.value))
    }
}
