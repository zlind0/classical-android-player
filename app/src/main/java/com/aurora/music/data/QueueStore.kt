package com.aurora.music.data

import android.content.Context
import com.aurora.music.model.Song
import com.aurora.music.util.accentFor
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// no compose color gson cant round-trip it strings nullable per gson rule
data class SavedTrack(
    val id: String? = "",
    val title: String? = "",
    val artist: String? = "",
    val album: String? = "",
    val artworkUrl: String? = "",
    val streamUrl: String? = "",
    val albumId: String? = "",
    val artistId: String? = "",
    val suffix: String? = "",
    val path: String? = "",
    val durationSec: Int = 0,
    val bitrateKbps: Int = 0,
    val sampleRateHz: Int = 0,
    val bitDepth: Int = 0,
    val replayGainTrack: Float = 0f,
    val replayGainAlbum: Float = 0f,
    val liked: Boolean = false,
    val explicit: Boolean = false,
    val genre: String? = "",
    // 有声书 m4b 内嵌章节：文件内播放区间（毫秒）。end = 0 表示播到文件末尾。
    val clipStartMs: Long = 0L,
    val clipEndMs: Long = 0L,
) {
    fun toSong(): Song = Song(
        id = id ?: "", title = title ?: "", artist = artist ?: "", album = album ?: "",
        artworkUrl = artworkUrl ?: "", durationSec = durationSec, liked = liked, explicit = explicit,
        accent = accentFor(id ?: ""), streamUrl = streamUrl ?: "", albumId = albumId ?: "", artistId = artistId ?: "",
        suffix = suffix ?: "", bitrateKbps = bitrateKbps, sampleRateHz = sampleRateHz, bitDepth = bitDepth,
        replayGainTrack = replayGainTrack, replayGainAlbum = replayGainAlbum, path = path ?: "", genre = genre ?: "",
        clipStartMs = clipStartMs, clipEndMs = clipEndMs,
    )
}

fun Song.toSavedTrack(): SavedTrack = SavedTrack(
    id = id, title = title, artist = artist, album = album, artworkUrl = artworkUrl, streamUrl = streamUrl,
    albumId = albumId, artistId = artistId, suffix = suffix, path = path, durationSec = durationSec,
    bitrateKbps = bitrateKbps, sampleRateHz = sampleRateHz, bitDepth = bitDepth,
    replayGainTrack = replayGainTrack, replayGainAlbum = replayGainAlbum, liked = liked, explicit = explicit,
    genre = genre, clipStartMs = clipStartMs, clipEndMs = clipEndMs,
)

data class SavedQueue(
    val tracks: List<SavedTrack>? = emptyList(),
    val currentIndex: Int = 0,
    val positionSec: Int = 0,
    val shuffle: Boolean = false,
    val repeat: Int = 0,           // 0 off 1 all 2 one
    /** 退出/被杀前是否在播放：冷启动恢复时据此自动续播。 */
    val wasPlaying: Boolean = false,
    val speed: Float = 1f,
    val pitch: Float = 0f,
    val matchPitch: Boolean = true,
)

// per-account so queue survives swipe-away and server switch writes coalesced by periodic flush
class QueueStore(context: Context) {
    private val file = File(context.filesDir, "queue_state.json")
    private val gson = Gson()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 串行化落盘：避免旧快照的写线程晚于新快照落地。 */
    private val ioLock = Any()

    private val map: MutableMap<String, SavedQueue> = HashMap()
    @Volatile private var dirty = false
    private val loaded = AtomicBoolean(false)

    init {
        // 启动时后台解析队列存档；第一次访问前没读完就在调用线程补读。
        scope.launch { ensureLoaded() }
        scope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(3000)
                if (dirty) flushNow()
            }
        }
    }

    private fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(lock) {
            if (loaded.get()) return
            map.putAll(load())
            loaded.set(true)
        }
    }

    private fun load(): MutableMap<String, SavedQueue> = runCatching {
        if (!file.exists()) HashMap()
        else gson.fromJson<MutableMap<String, SavedQueue>>(file.readText(), object : TypeToken<MutableMap<String, SavedQueue>>() {}.type) ?: HashMap()
    }.getOrDefault(HashMap())

    fun get(accountKey: String): SavedQueue? { ensureLoaded(); return synchronized(lock) { map[accountKey] } }

    fun save(accountKey: String, queue: SavedQueue) {
        if (accountKey.isBlank()) return
        ensureLoaded()
        synchronized(lock) { map[accountKey] = queue; dirty = true }
    }

    fun clear(accountKey: String) {
        if (accountKey.isBlank()) return
        ensureLoaded()
        synchronized(lock) { if (map.remove(accountKey) != null) dirty = true }
    }

    fun requestFlush() { scope.launch { flushNow() } }

    private fun flushNow() {
        synchronized(ioLock) {
            val snapshot = synchronized(lock) { dirty = false; HashMap(map) }
            runCatching { file.writeText(gson.toJson(snapshot)) }
        }
    }
}
