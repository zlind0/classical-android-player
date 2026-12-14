package com.aurora.music.data.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import com.aurora.music.model.Song
import com.aurora.music.util.accentFor
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** 用户显式下载的远程资料库条目类型。 */
object RemoteDownloadKind {
    const val TRACK = "track"
    /** 曲名合成后的一个聚合行（大标题下的一组曲目）。 */
    const val TRACK_GROUP = "trackGroup"
    const val ALBUM = "album"
    const val ARTIST = "artist"
    const val EBOOK = "ebook"
    const val EBOOK_FOLDER = "ebookFolder"
    const val EBOOK_ROOT = "ebookRoot"
    const val EBOOK_ARCHIVE = "ebookArchive"
    const val AUDIOBOOK = "audiobook"
}

data class ArchiveDownloadState(
    val downloading: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
    val completed: Boolean = false,
)

enum class RemoteDownloadStatus { IDLE, DOWNLOADING, DOWNLOADED }

data class RemoteDownloadUi(
    val status: RemoteDownloadStatus = RemoteDownloadStatus.IDLE,
    val progress: Float = 0f,
)

/**
 * 单曲在下载记录里的快照。播放时优先使用 [localPath]，这样远端设备离线也能播。
 * 快照保存的是“用户下载那一刻”的元信息，远端后来删除/改名也不影响本地展示。
 */
data class RemoteTrackSnapshot(
    val songId: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumId: String = "",
    val artistId: String = "",
    val durationSec: Int = 0,
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    val mergeTitles: Boolean = true,
    val musicPathOrder: Boolean = false,
    val remoteUrl: String = "",
    val localPath: String = "",
    val artworkUrl: String = "",
    val suffix: String = "",
    val albumGroupId: String = "",
    val albumGroupTitle: String = "",
    val clipStartMs: Long = 0L,
    val clipEndMs: Long = 0L,
)

/** 一条完整下载记录（歌曲/专辑/歌手/电子书/电子书目录/有声书）。 */
data class RemoteDownloadRecord(
    val kind: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val key: String = "",
    val title: String = "",
    val subtitle: String = "",
    val cover: String = "",
    val createdAt: Long = 0L,
    val tracks: List<RemoteTrackSnapshot> = emptyList(),
    val ebook: RemoteEbookWire? = null,
    val ebookRoot: RemoteEbookRootWire? = null,
    val ebooks: List<RemoteEbookWire> = emptyList(),
    val audiobook: RemoteAudiobookWire? = null,
    val ebookLocalPath: String = "",
    val ebookFiles: Map<String, String> = emptyMap(),
    val ebookCovers: Map<String, String> = emptyMap(),
    val chapterFiles: Map<String, String> = emptyMap(),
    val files: List<String> = emptyList(),
)

/**
 * 远程资料库“离线下载”管理器。
 *
 * 与 [RemoteMediaCache] 的边播边缓存不同：这里的文件是用户明确点“下载”后保存的，
 * 不会被播放窗口清理；同时保存条目快照，远端设备离线或远端条目消失后仍能在原设备
 * 页面下展示，直到用户左滑删除。
 */
class RemoteDownloadManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _records = MutableStateFlow<List<RemoteDownloadRecord>>(emptyList())
    val records: StateFlow<List<RemoteDownloadRecord>> = _records.asStateFlow()

    private val _ui = MutableStateFlow<Map<String, RemoteDownloadUi>>(emptyMap())
    val ui: StateFlow<Map<String, RemoteDownloadUi>> = _ui.asStateFlow()

    private val _archiveDownloads = MutableStateFlow<Map<String, ArchiveDownloadState>>(emptyMap())
    val archiveDownloads: StateFlow<Map<String, ArchiveDownloadState>> = _archiveDownloads.asStateFlow()

    var onArchiveDownloaded: (suspend (filePath: String, deviceId: String, expectedSha256: String) -> Unit)? = null

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val archiveJobs = ConcurrentHashMap<String, Job>()
    private val activeProgress = ConcurrentHashMap<String, Float>()
    private val activeChildren = ConcurrentHashMap<String, List<String>>()

    /** 每个远端 URL 一把锁：同一物理文件被多个记录同时下载时只下载一次，也避免并发写同一个 blob。 */
    private val urlLocks = ConcurrentHashMap<String, Mutex>()

    /** 远端 URL -> 已下载的本地文件（跨记录共享：单曲/专辑/艺人/有声书章节）。 */
    private val localByUrl = ConcurrentHashMap<String, String>()

    private val rootDir: File
        get() = File(appContext.filesDir, "remote_downloads").apply { if (!isDirectory) runCatching { mkdirs() } }

    /**
     * 物理文件共享层。同一个远端文件（例如 m4a/m4b 里的多个章节）无论被单曲、专辑、
     * 艺人还是有声书章节引用，都只落盘一份；记录里的 localPath / chapterFiles 指向这里。
     */
    private val blobRoot: File
        get() = File(rootDir, "blobs").apply { if (!isDirectory) runCatching { mkdirs() } }

    private val indexFile: File
        get() = File(rootDir, "index.json")

    init {
        scope.launch {
            load()
            rebuildLocalIndex()
            rebuildUi()
        }
    }

    // ---- 查询 ----

    fun stateKey(kind: String, deviceId: String, key: String): String = "$kind|$deviceId|$key"

    fun uiStateFor(kind: String, deviceId: String, key: String): RemoteDownloadUi =
        _ui.value[stateKey(kind, deviceId, key)] ?: RemoteDownloadUi()

    fun recordsFor(deviceId: String): List<RemoteDownloadRecord> =
        _records.value.filter { it.deviceId == deviceId }

    fun hasDownloads(deviceId: String): Boolean = _records.value.any { it.deviceId == deviceId }

    fun deviceIdsWithDownloads(): Set<String> = _records.value.map { it.deviceId }.toSet()

    fun deviceNameOf(deviceId: String): String? =
        _records.value.firstOrNull { it.deviceId == deviceId }?.deviceName?.takeIf { it.isNotBlank() }

    fun totalBytes(): Long = runCatching {
        rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    fun clearAll() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        activeProgress.clear()
        activeChildren.clear()
        localByUrl.clear()
        urlLocks.clear()
        _records.value = emptyList()
        persist()
        rebuildUi()
        runCatching {
            rootDir.listFiles()?.forEach { f ->
                if (f.name != "index.json") {
                    if (f.isDirectory) f.deleteRecursively() else f.delete()
                }
            }
        }
    }

    fun localSongPath(deviceId: String, songId: String): String? {
        _records.value.asSequence()
            .filter { it.deviceId == deviceId }
            .flatMap { it.tracks.asSequence() }
            .firstOrNull { it.songId == songId && it.localPath.isNotBlank() }
            ?.localPath
            ?.takeIf { File(it).isFile }
            ?.let { return it }
        return null
    }

    fun localEbookPath(deviceId: String, path: String): String? {
        for (r in _records.value) {
            if (r.deviceId != deviceId) continue
            if (r.kind == RemoteDownloadKind.EBOOK && r.key == path && r.ebookLocalPath.isNotBlank()) {
                if (File(r.ebookLocalPath).isFile) return r.ebookLocalPath
            }
            r.ebookFiles[path]?.takeIf { File(it).isFile }?.let { return it }
        }
        return null
    }

    /** 这本书是否已经随单本/目录/根目录下载过，避免重复占盘。 */
    fun isEbookDownloaded(deviceId: String, path: String): Boolean = _records.value.any { rec ->
        rec.deviceId == deviceId && when (rec.kind) {
            RemoteDownloadKind.EBOOK -> rec.key == path && rec.ebookLocalPath.isNotBlank()
            RemoteDownloadKind.EBOOK_FOLDER,
            RemoteDownloadKind.EBOOK_ROOT,
            -> rec.ebookFiles.containsKey(path)
            else -> false
        }
    }

    fun localChapterPath(deviceId: String, path: String): String? {
        for (r in _records.value) {
            if (r.deviceId != deviceId) continue
            r.chapterFiles[path]?.takeIf { File(it).isFile }?.let { return it }
        }
        return null
    }

    fun ebookCover(deviceId: String, path: String): String? {
        for (r in _records.value) {
            if (r.deviceId != deviceId) continue
            if (r.kind == RemoteDownloadKind.EBOOK && r.key == path && r.cover.isNotBlank()) return r.cover
            r.ebookCovers[path]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    fun audiobookCover(deviceId: String, bookId: String): String? =
        _records.value.firstOrNull {
            it.deviceId == deviceId && it.kind == RemoteDownloadKind.AUDIOBOOK && it.key == bookId
        }?.cover?.takeIf { it.isNotBlank() }

    fun artistCovers(deviceId: String): Map<String, String> =
        _records.value.filter {
            it.deviceId == deviceId && it.kind == RemoteDownloadKind.ARTIST && it.cover.isNotBlank()
        }.associate { it.key to it.cover }

    // ---- 下载入口 ----

    fun downloadSong(deviceId: String, deviceName: String, song: Song) {
        if (!RemoteUrls.isRemoteStream(song.streamUrl)) return
        val groupKey = song.albumId.ifBlank { "${song.artist}|${song.album}" }
        val groupId = "remote-album:$deviceId:$groupKey"
        val snapshot = snapshotOf(song, groupId, song.album, true)
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.TRACK,
            deviceId = deviceId,
            deviceName = deviceName,
            key = song.id,
            title = song.title,
            subtitle = listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" — "),
            cover = snapshot.artworkUrl,
            createdAt = System.currentTimeMillis(),
            tracks = listOf(snapshot),
        )
        val dir = recordDir(record)
        val units = buildList {
            if (shouldCopyMusicArtwork(song.artworkUrl)) {
                add(DownloadUnit(song.artworkUrl, File(dir, "cover.img"), 0L) { rec, path ->
                    rec.copy(cover = fileUri(path), tracks = rec.tracks.map { it.copy(artworkUrl = fileUri(path)) })
                })
            }
            add(
                DownloadUnit(
                    song.streamUrl,
                    blobFor(deviceId, song.streamUrl, audioExt(song)),
                    0L,
                ) { rec, path ->
                    rec.copy(tracks = rec.tracks.map { it.copy(localPath = path) })
                },
            )
        }
        enqueue(record, units, listOf(stateKey(RemoteDownloadKind.TRACK, deviceId, song.id)))
    }

    /** 下载曲名合成后的一个聚合行：把这一组曲目作为独立条目保存，远端删除/离线也能整组听。 */
    fun downloadTrackGroup(
        deviceId: String,
        deviceName: String,
        groupKey: String,
        title: String,
        album: RemoteAlbumGroup,
        songs: List<Song>,
    ) {
        val targets = songs.filter { RemoteUrls.isRemoteStream(it.streamUrl) }
        if (targets.isEmpty()) return
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.TRACK_GROUP,
            deviceId = deviceId,
            deviceName = deviceName,
            key = groupKey,
            title = title,
            subtitle = "${targets.size} 首",
            cover = album.artworkUrl,
            createdAt = System.currentTimeMillis(),
            tracks = targets.map { snapshotOf(it, album.id, album.title, album.mergeTitles) },
        )
        val dir = recordDir(record)
        val units = buildList {
            if (shouldCopyMusicArtwork(album.artworkUrl)) {
                add(DownloadUnit(album.artworkUrl, File(dir, "cover.img"), 0L) { rec, path ->
                    rec.copy(
                        cover = fileUri(path),
                        tracks = rec.tracks.map { it.copy(artworkUrl = fileUri(path)) },
                    )
                })
            }
            addAll(buildDeduplicatedTrackUnits(deviceId, targets))
        }
        enqueue(record, units, targets.map { stateKey(RemoteDownloadKind.TRACK, deviceId, it.id) })
    }

    fun downloadAlbum(deviceId: String, deviceName: String, album: RemoteAlbumGroup) {
        val songs = album.songs.filter { RemoteUrls.isRemoteStream(it.streamUrl) }
        if (songs.isEmpty()) return
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.ALBUM,
            deviceId = deviceId,
            deviceName = deviceName,
            key = album.id,
            title = album.title,
            subtitle = album.artist,
            cover = album.artworkUrl,
            createdAt = System.currentTimeMillis(),
            tracks = songs.map { snapshotOf(it, album.id, album.title, album.mergeTitles) },
        )
        val dir = recordDir(record)
        val units = buildList {
            if (shouldCopyMusicArtwork(album.artworkUrl)) {
                add(DownloadUnit(album.artworkUrl, File(dir, "cover.img"), 0L) { rec, path ->
                    rec.copy(
                        cover = fileUri(path),
                        tracks = rec.tracks.map { it.copy(artworkUrl = fileUri(path)) },
                    )
                })
            }
            addAll(buildDeduplicatedTrackUnits(deviceId, songs))
        }
        enqueue(record, units, songs.map { stateKey(RemoteDownloadKind.TRACK, deviceId, it.id) })
    }

    fun downloadArtist(deviceId: String, deviceName: String, artist: RemoteArtistGroup) {
        val songs = artist.songs.filter { RemoteUrls.isRemoteStream(it.streamUrl) }
        if (songs.isEmpty()) return
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.ARTIST,
            deviceId = deviceId,
            deviceName = deviceName,
            key = artist.name,
            title = artist.name,
            subtitle = "${songs.size} 首",
            cover = artist.imageUrl,
            createdAt = System.currentTimeMillis(),
            tracks = songs.map { snapshotOf(it, albumGroupIdOf(deviceId, it), it.album, true) },
        )
        val dir = recordDir(record)
        val units = buildList {
            if (shouldCopyMusicArtwork(artist.imageUrl)) {
                add(DownloadUnit(artist.imageUrl, File(dir, "cover.img"), 0L) { rec, path ->
                    rec.copy(
                        cover = fileUri(path),
                        tracks = rec.tracks.map { it.copy(artworkUrl = fileUri(path)) },
                    )
                })
            }
            addAll(buildDeduplicatedTrackUnits(deviceId, songs))
        }
        enqueue(record, units, songs.map { stateKey(RemoteDownloadKind.TRACK, deviceId, it.id) })
    }

    /** 同文件多章共用同一个 streamUrl：只下载一次物理文件（落到共享 blob），完成后回填所有关联章节的 localPath。 */
    private fun buildDeduplicatedTrackUnits(
        deviceId: String,
        songs: List<Song>,
    ): List<DownloadUnit> = songs.distinctBy { it.streamUrl }.map { song ->
        val url = song.streamUrl
        DownloadUnit(url, blobFor(deviceId, url, audioExt(song)), 0L) { rec, path ->
            rec.copy(
                tracks = rec.tracks.map { t ->
                    if (t.remoteUrl == url) {
                        t.copy(localPath = path, artworkUrl = rec.cover.ifBlank { t.artworkUrl })
                    } else t
                },
            )
        }
    }

    fun downloadEbook(
        deviceId: String,
        deviceName: String,
        baseUrl: String,
        ebook: RemoteEbookWire,
        coverUrl: String,
        root: RemoteEbookRootWire? = null,
    ) {
        if (isEbookDownloaded(deviceId, ebook.path)) return
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.EBOOK,
            deviceId = deviceId,
            deviceName = deviceName,
            key = ebook.path,
            title = ebook.title,
            subtitle = ebook.author,
            cover = coverUrl,
            createdAt = System.currentTimeMillis(),
            ebook = ebook,
            ebookRoot = root,
        )
        val dir = recordDir(record)
        val units = buildList {
            if (isDownloadableArtwork(coverUrl)) {
                add(DownloadUnit(coverUrl, File(dir, "cover.img"), 0L) { rec, path ->
                    rec.copy(cover = fileUri(path), ebookCovers = rec.ebookCovers + (ebook.path to fileUri(path)))
                })
            }
            add(
                DownloadUnit(
                    "$baseUrl/media/ebook?path=${enc(ebook.path)}",
                    File(dir, "ebook.${ebookExt(ebook.path)}"),
                    ebook.size,
                ) { rec, path -> rec.copy(ebookLocalPath = path) },
            )
        }
        enqueue(record, units, listOf(stateKey(RemoteDownloadKind.EBOOK, deviceId, ebook.path)))
    }

    fun downloadEbookFolder(
        deviceId: String,
        deviceName: String,
        baseUrl: String,
        root: RemoteEbookRootWire,
        dirPath: String,
        title: String,
        books: List<RemoteEbookWire>,
    ) {
        val pending = books.filterNot { isEbookDownloaded(deviceId, it.path) }
        if (pending.isEmpty()) return
        val key = "${root.key}|$dirPath"
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.EBOOK_FOLDER,
            deviceId = deviceId,
            deviceName = deviceName,
            key = key,
            title = title.ifBlank { root.displayName.ifBlank { "电子书" } },
            subtitle = "${pending.size} 本",
            createdAt = System.currentTimeMillis(),
            ebookRoot = root,
            ebooks = pending,
        )
        val dir = recordDir(record)
        val units = buildList {
            pending.forEachIndexed { i, book ->
                add(
                    DownloadUnit(
                        "$baseUrl/media/ebook?path=${enc(book.path)}",
                        File(dir, "book_$i.${ebookExt(book.path)}"),
                        book.size,
                    ) { rec, path -> rec.copy(ebookFiles = rec.ebookFiles + (book.path to path)) },
                )
                if (book.hasCover) {
                    add(
                        DownloadUnit(
                            "$baseUrl/media/cover?kind=ebook&key=${enc(book.path)}",
                            File(dir, "cover_$i.img"),
                            0L,
                        ) { rec, path ->
                            rec.copy(ebookCovers = rec.ebookCovers + (book.path to fileUri(path)))
                        },
                    )
                }
            }
        }
        enqueue(record, units, pending.map { stateKey(RemoteDownloadKind.EBOOK, deviceId, it.path) })
    }

    fun downloadEbookRoot(
        deviceId: String,
        deviceName: String,
        baseUrl: String,
        root: RemoteEbookRootWire,
        books: List<RemoteEbookWire>,
    ) {
        val pending = books.filterNot { isEbookDownloaded(deviceId, it.path) }
        if (pending.isEmpty()) return
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.EBOOK_ROOT,
            deviceId = deviceId,
            deviceName = deviceName,
            key = root.key,
            title = root.displayName.ifBlank { "电子书" },
            subtitle = "${pending.size} 本",
            createdAt = System.currentTimeMillis(),
            ebookRoot = root,
            ebooks = pending,
        )
        val dir = recordDir(record)
        val units = buildList {
            pending.forEachIndexed { i, book ->
                add(
                    DownloadUnit(
                        "$baseUrl/media/ebook?path=${enc(book.path)}",
                        File(dir, "book_$i.${ebookExt(book.path)}"),
                        book.size,
                    ) { rec, path -> rec.copy(ebookFiles = rec.ebookFiles + (book.path to path)) },
                )
                if (book.hasCover) {
                    add(
                        DownloadUnit(
                            "$baseUrl/media/cover?kind=ebook&key=${enc(book.path)}",
                            File(dir, "cover_$i.img"),
                            0L,
                        ) { rec, path ->
                            rec.copy(ebookCovers = rec.ebookCovers + (book.path to fileUri(path)))
                        },
                    )
                }
            }
        }
        enqueue(record, units, pending.map { stateKey(RemoteDownloadKind.EBOOK, deviceId, it.path) })
    }

    fun downloadAudiobook(deviceId: String, deviceName: String, baseUrl: String, book: RemoteAudiobookWire) {
        if (book.chapters.isEmpty()) return
        val record = RemoteDownloadRecord(
            kind = RemoteDownloadKind.AUDIOBOOK,
            deviceId = deviceId,
            deviceName = deviceName,
            key = book.id,
            title = book.title,
            subtitle = "${book.chapters.size} 章",
            createdAt = System.currentTimeMillis(),
            audiobook = book,
        )
        val dir = recordDir(record)
        val units = buildList {
            if (book.hasCover) {
                add(
                    DownloadUnit(
                        "$baseUrl/media/cover?kind=audiobook&key=${enc(book.id)}",
                        File(dir, "cover.img"),
                        0L,
                    ) { rec, path -> rec.copy(cover = fileUri(path)) },
                )
            }
            book.chapters.distinctBy { it.path }.forEach { ch ->
                val url = RemoteUrls.audiobook(deviceId, ch.path)
                add(
                    DownloadUnit(url, blobFor(deviceId, url, audioExt(ch.path)), ch.size) { rec, path ->
                        rec.copy(chapterFiles = rec.chapterFiles + (ch.path to path))
                    },
                )
            }
        }
        enqueue(record, units, listOf(stateKey(RemoteDownloadKind.AUDIOBOOK, deviceId, book.id)))
    }

    // ---- 删除 ----

    fun delete(kind: String, deviceId: String, key: String) {
        val activeKey = stateKey(kind, deviceId, key)
        activeJobs.remove(activeKey)?.cancel()
        activeProgress.remove(activeKey)
        activeChildren.remove(activeKey)

        val before = _records.value
        val updated = when (kind) {
            RemoteDownloadKind.TRACK -> deleteTrack(deviceId, key)
            RemoteDownloadKind.EBOOK -> deleteEbook(deviceId, key)
            RemoteDownloadKind.EBOOK_FOLDER -> deleteEbookFolder(deviceId, key)
            else -> before.filterNot {
                it.kind == kind && it.deviceId == deviceId && it.key == key
            }
        }
        _records.value = updated
        persist()
        rebuildUi()
        rebuildLocalIndex()
        // 物理文件是跨记录共享的：删记录只做引用计数回收，仍被别的记录引用的文件必须留着。
        scope.launch(Dispatchers.IO) { collectGarbage(before, updated) }
    }

    private fun deleteTrack(deviceId: String, songId: String): List<RemoteDownloadRecord> {
        val out = mutableListOf<RemoteDownloadRecord>()
        _records.value.forEach { rec ->
            if (rec.deviceId != deviceId || rec.tracks.none { it.songId == songId }) {
                out += rec
                return@forEach
            }
            if (rec.kind == RemoteDownloadKind.TRACK && rec.key == songId) {
                return@forEach
            }
            val kept = rec.tracks.filterNot { it.songId == songId }
            if (kept.isEmpty()) {
                return@forEach
            }
            out += rec.copy(tracks = kept)
        }
        return out
    }

    private fun deleteEbook(deviceId: String, path: String): List<RemoteDownloadRecord> =
        deleteEbookFrom(_records.value, deviceId, path)

    private fun deleteEbookFrom(
        records: List<RemoteDownloadRecord>,
        deviceId: String,
        path: String,
    ): List<RemoteDownloadRecord> {
        val out = mutableListOf<RemoteDownloadRecord>()
        records.forEach { rec ->
            if (rec.deviceId != deviceId) {
                out += rec
                return@forEach
            }
            if (rec.kind == RemoteDownloadKind.EBOOK && rec.key == path) {
                return@forEach
            }
            val contained = rec.ebooks.any { it.path == path } || rec.ebookFiles.containsKey(path)
            if (!contained) {
                out += rec
                return@forEach
            }
            val keptBooks = rec.ebooks.filterNot { it.path == path }
            if (keptBooks.isEmpty()) {
                return@forEach
            }
            out += rec.copy(
                ebooks = keptBooks,
                ebookFiles = rec.ebookFiles - path,
                ebookCovers = rec.ebookCovers - path,
            )
        }
        return out
    }

    /**
     * 目录的“已下载”状态是从目录内已下载的书推导出来的，可能没有对应的文件夹记录；
     * 删除时把该目录下所有已下载的书（含子目录和根目录记录里的书）一起清掉。
     */
    private fun deleteEbookFolder(deviceId: String, key: String): List<RemoteDownloadRecord> {
        val rootKey = key.substringBefore('|')
        val dirPath = key.substringAfter('|', "")
        if (dirPath.isBlank()) return _records.value
        val folderPrefix = "${dirPath.trimEnd('/')}/"

        val folderRecords = _records.value.filter {
            it.deviceId == deviceId && it.kind == RemoteDownloadKind.EBOOK_FOLDER &&
                (it.key == key || it.key.startsWith("$rootKey|$folderPrefix"))
        }
        var records = _records.value.filterNot { it in folderRecords }

        val bookPaths = records.asSequence()
            .filter { it.deviceId == deviceId }
            .flatMap { rec ->
                sequenceOf(rec.ebook?.path.orEmpty()) +
                    rec.ebooks.asSequence().map { it.path } +
                    rec.ebookFiles.keys.asSequence()
            }
            .filter { it.isNotBlank() && (it == dirPath || it.startsWith(folderPrefix)) }
            .toSet()
        bookPaths.forEach { path -> records = deleteEbookFrom(records, deviceId, path) }
        return records
    }

    /**
     * 引用计数回收：删除记录后，只删已不再被任何记录引用的本地文件。
     *
     * 同一个 m4a/m4b 可能同时被单曲、专辑、艺人以及多个章节记录引用，物理文件统一放在
     * [blobRoot]；老版本按记录分目录保存的文件也照样参与计数，不需要迁移，只有最后一个
     * 引用消失时才真正删盘。
     */
    private fun collectGarbage(before: List<RemoteDownloadRecord>, after: List<RemoteDownloadRecord>) {
        val keep = referencedFiles(after)
        val candidates = referencedFiles(before)
        candidates.filter { it.isNotBlank() && it !in keep }.forEach { path ->
            runCatching { File(path).delete() }
        }
        pruneEmptyDirs()
    }

    private fun referencedFiles(records: List<RemoteDownloadRecord>): Set<String> {
        val out = HashSet<String>()
        records.forEach { rec ->
            fun add(raw: String) {
                ownedFile(raw)?.let { out += it }
            }
            // 只认记录里的语义字段（tracks/chapterFiles/ebooks/封面），不认 files：
            // 删单章时 files 会留下旧路径，用它做引用计数会把已删除的文件永远留住。
            rec.tracks.forEach {
                add(it.localPath)
                add(it.artworkUrl)
            }
            rec.chapterFiles.values.forEach(::add)
            add(rec.ebookLocalPath)
            rec.ebookFiles.values.forEach(::add)
            add(rec.cover)
            rec.ebookCovers.values.forEach(::add)
        }
        return out
    }

    /**
     * 只回收 [rootDir] 里的文件。封面缓存（remote_library/art）等外部目录虽然也可能以
     * file:// 出现在记录里，但它们不归下载管理器所有，不能跟着记录一起删。
     */
    private fun ownedFile(uriOrPath: String): String? {
        if (uriOrPath.isBlank()) return null
        val path = if (uriOrPath.startsWith("file:")) {
            runCatching { Uri.parse(uriOrPath).path }.getOrNull()
        } else {
            uriOrPath
        }
        if (path.isNullOrBlank()) return null
        val root = rootDir.absolutePath + File.separator
        return path.takeIf { File(it).absolutePath.startsWith(root) }
    }

    /** 清掉回收后变空的目录，但保留根目录。 */
    private fun pruneEmptyDirs() {
        runCatching {
            rootDir.walkBottomUp().forEach { f ->
                if (f != rootDir && f.isDirectory) {
                    val empty = runCatching { f.list()?.isEmpty() == true }.getOrDefault(false)
                    if (empty) runCatching { f.delete() }
                }
            }
        }
    }

    // ---- 下载执行 ----

    private data class DownloadUnit(
        val url: String,
        val dest: File,
        val expectedBytes: Long,
        val apply: (RemoteDownloadRecord, String) -> RemoteDownloadRecord,
    )

    private fun enqueue(record: RemoteDownloadRecord, units: List<DownloadUnit>, childKeys: List<String>) {
        if (units.isEmpty()) return
        val k = stateKey(record.kind, record.deviceId, record.key)
        if (_records.value.any { stateKey(it.kind, it.deviceId, it.key) == k }) return
        if (activeJobs.containsKey(k)) return
        activeProgress[k] = 0f
        activeChildren[k] = childKeys
        publishProgress(k, childKeys, 0f)

        val job = scope.launch {
            var rec = record
            try {
                withContext(Dispatchers.IO) {
                    var baseDone = 0f
                    units.forEach { unit ->
                        val progressed: (Long, Long) -> Unit = { read, total ->
                            val frac = if (total > 0L) (read.toFloat() / total).coerceIn(0f, 1f) else 0f
                            publishProgress(k, childKeys, ((baseDone + frac) / units.size).coerceIn(0f, 1f))
                        }
                        // 同一个远端文件可能被多个记录同时请求（例如快速连续下载同一 m4b 的两章）：
                        // 按 URL 串行化，先到的下载到共享 blob，后面的直接复用，既省流量也不会写坏同一文件。
                        val mutex = urlLocks.getOrPut(unit.url) { Mutex() }
                        val local = mutex.withLock {
                            val ready = unit.dest.takeIf { it.isFile && it.length() > 0L }
                                ?: existingLocalPath(record.deviceId, unit.url)?.let(::File)
                            if (ready != null) {
                                ready
                            } else if (fetch(unit.url, unit.dest, unit.expectedBytes, progressed)) {
                                unit.dest
                            } else {
                                null
                            }
                        } ?: error("download failed: ${unit.url}")
                        rec = unit.apply(rec, local.absolutePath)
                        if (local.absolutePath !in rec.files) rec = rec.copy(files = rec.files + local.absolutePath)
                        baseDone += 1f
                        publishProgress(k, childKeys, (baseDone / units.size).coerceIn(0f, 1f))
                    }
                }
                _records.value = (_records.value.filterNot {
                    it.kind == rec.kind && it.deviceId == rec.deviceId && it.key == rec.key
                } + rec).sortedBy { it.createdAt }
                indexRecord(rec, force = true)
                persist()
            } catch (t: Throwable) {
                if (t !is kotlinx.coroutines.CancellationException) {
                    Log.w("AuroraRemoteDownload", "download failed: ${record.key}", t)
                }
            } finally {
                activeJobs.remove(k)
                activeProgress.remove(k)
                activeChildren.remove(k)
                rebuildUi()
            }
        }
        activeJobs[k] = job
    }

    /**
     * 把一个下载单元取到 [dest]。
     * [url] 可能是稳定虚拟 URL（pod-remote://）、中继/局域网 http URL 或本地 file://
     * （封面比对时本地封面缓存已经在盘上）。
     */
    internal fun fetchForShare(url: String, dest: File): Boolean =
        RemoteUrls.isRemoteStream(url) && fetch(url, dest, 0L) { _, _ -> }

    private fun fetch(
        url: String,
        dest: File,
        expectedBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ): Boolean = runCatching {
        dest.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        val tmp = File(dest.parentFile, dest.name + ".part")
        val realUrl = RemoteMediaCache.resolveUrl(url)
        val ok = if (realUrl.startsWith("file:")) {
            // 封面可能已经在本地封面缓存里（file://）：复制一份进下载目录，
            // 免得 7 天未连接过期清掉封面缓存后下载条目跟着掉图。
            copyLocal(File(Uri.parse(realUrl).path.orEmpty()), tmp, onProgress)
        } else {
            fetchHttp(realUrl, tmp, expectedBytes, onProgress)
        }
        if (ok && tmp.isFile && tmp.length() > 0L) {
            if (!tmp.renameTo(dest)) {
                runCatching { tmp.copyTo(dest, overwrite = true) }
                runCatching { tmp.delete() }
            }
            true
        } else {
            runCatching { tmp.delete() }
            false
        }
    }.getOrDefault(false)

    private fun copyLocal(src: File, tmp: File, onProgress: (Long, Long) -> Unit): Boolean {
        if (!src.isFile || src.length() <= 0L) return false
        src.copyTo(tmp, overwrite = true)
        onProgress(src.length(), src.length())
        return true
    }

    private fun fetchHttp(
        url: String,
        tmp: File,
        expectedBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ): Boolean = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("X-Aurora-Device", "1")
            .get()
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@use false
            val body = r.body ?: return@use false
            val total = body.contentLength().takeIf { it > 0L } ?: expectedBytes
            val input = body.byteStream()
            tmp.outputStream().use { out ->
                val buf = ByteArray(128 * 1024)
                var readTotal = 0L
                var lastUpdate = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    out.write(buf, 0, n)
                    readTotal += n
                    val now = System.currentTimeMillis()
                    if (now - lastUpdate > 120L) {
                        lastUpdate = now
                        onProgress(readTotal, total)
                    }
                }
                out.flush()
            }
            true
        }
    }.getOrDefault(false)

    private fun shouldCopyMusicArtwork(url: String): Boolean =
        RemoteArtCache.enabled && isDownloadableArtwork(url) &&
            com.aurora.music.data.TrackArtworkCache.embeddedMd5(appContext, url) == null

    private fun isDownloadableArtwork(url: String): Boolean =
        url.startsWith("http://") || url.startsWith("https://") || url.startsWith("file:")

    private fun publishProgress(parentKey: String, childKeys: List<String>, progress: Float) {
        activeProgress[parentKey] = progress
        val p = progress.coerceIn(0f, 1f)
        _ui.update { current ->
            val next = current.toMutableMap()
            next[parentKey] = RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADING, p)
            childKeys.forEach { next[it] = RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADING, p) }
            next
        }
    }

    // ---- 持久化 ----

    private fun load() {
        runCatching {
            if (!indexFile.isFile) return@runCatching
            val type = object : TypeToken<List<RemoteDownloadRecord>>() {}.type
            val list = gson.fromJson<List<RemoteDownloadRecord>>(indexFile.readText(), type).orEmpty()
            _records.value = list.filter { it.deviceId.isNotBlank() }
        }
    }

    private fun persist() {
        runCatching {
            val tmp = File(rootDir, "index.json.part")
            tmp.writeText(gson.toJson(_records.value))
            if (!tmp.renameTo(indexFile)) {
                runCatching { tmp.copyTo(indexFile, overwrite = true) }
                runCatching { tmp.delete() }
            }
        }
    }

    private fun rebuildUi() {
        val next = HashMap<String, RemoteDownloadUi>()
        _records.value.forEach { rec ->
            next[stateKey(rec.kind, rec.deviceId, rec.key)] = RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADED, 1f)
            childKeysOf(rec).forEach { next[it] = RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADED, 1f) }
        }
        // 目录本身可能没有下载记录（用户下的是目录里的书，或下的是整个根目录），
        // 这里按已下载的书反推路径上的每一级目录，让目录行也显示已下载勾。
        _records.value.forEach { rec ->
            if (rec.deviceId.isBlank()) return@forEach
            val root = rec.ebookRoot ?: return@forEach
            val paths = buildList {
                rec.ebook?.let { add(it.path) }
                rec.ebooks.forEach { add(it.path) }
                addAll(rec.ebookFiles.keys)
            }
            val rootPath = root.rootPath.trimEnd('/')
            paths.forEach { path ->
                var parent = path.substringBeforeLast('/', "")
                while (parent.isNotBlank()) {
                    if (rootPath.isNotBlank() && parent.length <= rootPath.length) break
                    next[stateKey(RemoteDownloadKind.EBOOK_FOLDER, rec.deviceId, "${root.key}|$parent")] =
                        RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADED, 1f)
                    parent = parent.substringBeforeLast('/', "")
                }
            }
        }
        activeChildren.forEach { (parent, children) ->
            val p = activeProgress[parent] ?: 0f
            next[parent] = RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADING, p)
            children.forEach { next[it] = RemoteDownloadUi(RemoteDownloadStatus.DOWNLOADING, p) }
        }
        _ui.value = next
    }

    // ---- 快照 -> 可展示模型 ----

    /** 某个设备上所有已下载曲目，按记录顺序去重。 */
    fun downloadedSongs(deviceId: String): List<Song> {
        val seen = HashSet<String>()
        val out = ArrayList<Song>()
        _records.value.asSequence()
            .filter { it.deviceId == deviceId && it.kind in MUSIC_KINDS }
            .flatMap { it.tracks.asSequence() }
            .forEach { t ->
                if (t.songId.isNotBlank() && seen.add(t.songId)) out += t.toSong()
            }
        return out
    }

    /** 某设备所有已下载曲目按专辑聚合；只用于补上远端已不存在的专辑。 */
    fun downloadedAlbums(deviceId: String): List<RemoteAlbumGroup> {
        val groups = LinkedHashMap<String, MutableList<RemoteTrackSnapshot>>()
        _records.value.asSequence()
            .filter { it.deviceId == deviceId && it.kind in MUSIC_KINDS }
            .flatMap { it.tracks.asSequence() }
            .forEach { t ->
                val gid = t.albumGroupId.ifBlank { albumGroupIdOf(deviceId, t) }
                groups.getOrPut(gid) { mutableListOf() }.add(t)
            }
        val covers = _records.value.filter { it.deviceId == deviceId && it.cover.isNotBlank() }
            .associate { it.key to it.cover }
        return groups.map { (gid, list) ->
            val seen = HashSet<String>()
            val tracks = list.filter { seen.add(it.songId) }
            val first = tracks.firstOrNull()
            val cover = covers[gid] ?: covers[first?.albumGroupTitle.orEmpty()]
                ?: tracks.firstOrNull { it.artworkUrl.isNotBlank() }?.artworkUrl.orEmpty()
            RemoteAlbumGroup(
                id = gid,
                title = first?.albumGroupTitle?.ifBlank { first.album } ?: "未知专辑",
                artist = first?.artist.orEmpty(),
                artworkUrl = cover,
                songs = tracks.map { it.toSong() },
                mergeTitles = tracks.all { it.mergeTitles },
            )
        }.sortedBy { it.title.lowercase() }
    }

    fun downloadedEbooks(deviceId: String): List<RemoteEbookWire> {
        val map = LinkedHashMap<String, RemoteEbookWire>()
        _records.value.filter { it.deviceId == deviceId }.forEach { rec ->
            rec.ebook?.let { map.putIfAbsent(it.path, it) }
            rec.ebooks.forEach { map.putIfAbsent(it.path, it) }
        }
        return map.values.toList()
    }

    fun downloadedEbookRoots(deviceId: String): List<RemoteEbookRootWire> {
        val map = LinkedHashMap<String, RemoteEbookRootWire>()
        _records.value.filter { it.deviceId == deviceId }.forEach { rec ->
            rec.ebookRoot?.let { map.putIfAbsent(it.key, it) }
        }
        downloadedEbooks(deviceId).forEach { b ->
            val key = b.rootKey.ifBlank { "downloaded" }
            map.putIfAbsent(
                key,
                RemoteEbookRootWire(
                    key = key,
                    rootPath = "",
                    displayName = "已下载",
                    shelf = false,
                    bookCount = 0,
                ),
            )
        }
        return map.values.toList()
    }

    fun downloadedAudiobooks(deviceId: String): List<RemoteAudiobookWire> {
        val map = LinkedHashMap<String, RemoteAudiobookWire>()
        _records.value.filter {
            it.deviceId == deviceId && it.kind == RemoteDownloadKind.AUDIOBOOK
        }.forEach { rec -> rec.audiobook?.let { map.putIfAbsent(it.id, it) } }
        return map.values.toList()
    }

    private fun fileUri(path: String): String = Uri.fromFile(File(path)).toString()

    private fun snapshotOf(
        song: Song,
        albumGroupId: String,
        albumGroupTitle: String,
        mergeTitles: Boolean,
    ): RemoteTrackSnapshot = RemoteTrackSnapshot(
        songId = song.id,
        title = song.title,
        artist = song.artist,
        album = song.album,
        albumId = song.albumId,
        artistId = song.artistId,
        durationSec = song.durationSec,
        trackNumber = song.trackNumber,
        discNumber = song.discNumber,
        mergeTitles = mergeTitles,
        remoteUrl = song.streamUrl,
        artworkUrl = song.artworkUrl,
        suffix = song.suffix.ifBlank { song.path.substringAfterLast('.', "") },
        albumGroupId = albumGroupId,
        albumGroupTitle = albumGroupTitle,
        clipStartMs = song.clipStartMs,
        clipEndMs = song.clipEndMs,
    )

    private fun RemoteTrackSnapshot.toSong(): Song {
        val local = localPath.takeIf { it.isNotBlank() && File(it).isFile }
        val localUri = local?.let { Uri.fromFile(File(it)).toString() }.orEmpty()
        return Song(
            id = songId,
            title = title,
            artist = artist,
            album = album,
            artworkUrl = artworkUrl,
            durationSec = durationSec,
            streamUrl = localUri.ifBlank { remoteUrl },
            albumId = albumId,
            artistId = artistId,
            suffix = suffix,
            path = local.orEmpty(),
            accent = accentFor(songId.ifBlank { title }),
            discNumber = discNumber,
            trackNumber = trackNumber,
            available = localUri.isNotBlank(),
            clipStartMs = clipStartMs,
            clipEndMs = clipEndMs,
        )
    }

    private fun albumGroupIdOf(deviceId: String, song: Song): String =
        "remote-album:$deviceId:${song.albumId.ifBlank { "${song.artist}|${song.album}" }}"

    private fun albumGroupIdOf(deviceId: String, t: RemoteTrackSnapshot): String =
        "remote-album:$deviceId:${t.albumId.ifBlank { "${t.artist}|${t.album}" }}"

    private fun recordDir(record: RemoteDownloadRecord): File {
        val dir = File(rootDir, "${sha1(record.deviceId)}/${record.kind}/${sha1(record.key)}")
        if (!dir.isDirectory) runCatching { dir.mkdirs() }
        return dir
    }

    /** 一个远端 URL 对应的共享物理文件；同一文件的多个章节/多个记录都用这一个路径。 */
    private fun blobFor(deviceId: String, url: String, ext: String): File =
        File(File(blobRoot, sha1(deviceId)), "${sha1(url)}.$ext")

    private fun urlKey(deviceId: String, url: String): String = "$deviceId\u0000$url"

    /** 重建“远端 URL -> 本地文件”索引。索引可能因外部删文件而过期，使用时再校验文件是否还在。 */
    private fun rebuildLocalIndex() {
        localByUrl.clear()
        _records.value.forEach { indexRecord(it) }
    }

    private fun indexRecord(rec: RemoteDownloadRecord, force: Boolean = false) {
        fun put(key: String, path: String) {
            if (key.isBlank() || path.isBlank()) return
            if (force) localByUrl[key] = path else localByUrl.putIfAbsent(key, path)
        }
        rec.tracks.forEach { t ->
            if (t.remoteUrl.isNotBlank()) put(urlKey(rec.deviceId, t.remoteUrl), t.localPath)
        }
        rec.chapterFiles.forEach { (path, local) ->
            put(urlKey(rec.deviceId, RemoteUrls.audiobook(rec.deviceId, path)), local)
        }
    }

    /** 这个远端文件是否已经被别的记录下载到本地；返回可直接复用的路径。 */
    private fun existingLocalPath(deviceId: String, url: String): String? =
        localByUrl[urlKey(deviceId, url)]?.takeIf { path ->
            runCatching { File(path).isFile && File(path).length() > 0L }.getOrDefault(false)
        }

    private fun audioExt(song: Song): String = extensionOf(song.path, song.streamUrl, "mp3")
    private fun audioExt(path: String): String = extensionOf(path, path, "mp3")
    private fun ebookExt(path: String): String = extensionOf(path, path, "epub")

    private fun extensionOf(path: String, url: String, fallback: String): String {
        val known = setOf(
            "mp3", "m4a", "m4b", "mp4", "alac", "aac", "flac", "ogg", "oga", "opus",
            "wav", "aif", "aiff", "wma", "epub", "mobi", "azw", "azw3",
        )
        val fromPath = path.substringAfterLast('.', "").lowercase()
        if (fromPath in known) return fromPath
        val fromUrl = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        if (fromUrl in known) return fromUrl
        return fallback
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun sha1(s: String): String = runCatching {
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(s.hashCode().toString())

    fun cancelEbookArchiveDownload(archiveId: String) {
        archiveJobs.remove(archiveId)?.cancel()
        _archiveDownloads.update { it - archiveId }
    }

    fun downloadAllEbookArchives(
        deviceId: String,
        baseUrl: String,
        archives: List<RemoteEbookArchiveWire>,
    ) {
        archives.forEach { shard ->
            downloadEbookArchiveShard(deviceId, baseUrl, shard)
        }
    }

    fun downloadEbookArchiveShard(
        deviceId: String,
        baseUrl: String,
        archive: RemoteEbookArchiveWire,
    ) {
        if (deviceId.isBlank() || baseUrl.isBlank() || archive.id.isBlank()) return
        if (archiveJobs[archive.id]?.isActive == true) return
        val job = scope.launch {
            try {
                downloadArchiveShardInternal(deviceId, baseUrl, archive)
            } catch (_: CancellationException) {
                // Keep .part file on cancel for HTTP Range resume.
            } catch (t: Throwable) {
                Log.w("RemoteDownload", "archive download failed ${archive.id}", t)
                _archiveDownloads.update {
                    it + (
                        archive.id to ArchiveDownloadState(
                            downloading = false,
                            downloadedBytes = 0L,
                            totalBytes = archive.sizeBytes,
                            error = t.message ?: "下载失败",
                            completed = false,
                        )
                    )
                }
            } finally {
                archiveJobs.remove(archive.id)
            }
        }
        archiveJobs[archive.id] = job
    }

    private suspend fun downloadArchiveShardInternal(
        deviceId: String,
        baseUrl: String,
        archive: RemoteEbookArchiveWire,
    ) {
        val dir = File(
            appContext.filesDir,
            "ebook_archives/${sha1(deviceId).take(20)}/${safeArchiveName(archive.groupId.ifBlank { "default" })}",
        )
        if (!dir.isDirectory) dir.mkdirs()
        val fileName = safeArchiveName(archive.fileName.ifBlank { "shard_${archive.shardIndex}.podbooks.db" })
        val dest = File(dir, fileName)
        val partFile = File(dir, "$fileName.part")

        var existingPart = if (partFile.isFile) partFile.length() else 0L
        if (archive.sizeBytes > 0L && existingPart > archive.sizeBytes) {
            runCatching { partFile.delete() }
            existingPart = 0L
        }
        val useRange = existingPart > 0L && (archive.sizeBytes <= 0L || existingPart < archive.sizeBytes)
        val url = "${baseUrl.trimEnd('/')}/media/ebook-archive?id=${enc(archive.id)}"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("X-Aurora-Device", "1")
            .get()
        if (useRange) {
            reqBuilder.header("Range", "bytes=$existingPart-")
        }

        _archiveDownloads.update {
            it + (
                archive.id to ArchiveDownloadState(
                    downloading = true,
                    downloadedBytes = existingPart,
                    totalBytes = archive.sizeBytes,
                    error = null,
                    completed = false,
                )
            )
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                if (resp.code == 416) {
                    runCatching { partFile.delete() }
                }
                error("HTTP ${resp.code}")
            }
            val body = resp.body ?: error("空响应体")
            val append = resp.code == 206 && useRange
            val startOffset = if (append) existingPart else 0L
            val contentLen = body.contentLength()
            val total = when {
                archive.sizeBytes > 0L -> archive.sizeBytes
                contentLen > 0L -> startOffset + contentLen
                else -> 0L
            }

            body.byteStream().use { input ->
                FileOutputStream(partFile, append).use { out ->
                    val buf = ByteArray(128 * 1024)
                    var downloaded = startOffset
                    var lastPublish = 0L
                    while (currentCoroutineContext().isActive) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastPublish >= 150L) {
                            lastPublish = now
                            _archiveDownloads.update {
                                it + (
                                    archive.id to ArchiveDownloadState(
                                        downloading = true,
                                        downloadedBytes = downloaded,
                                        totalBytes = total,
                                    )
                                )
                            }
                        }
                    }
                    out.flush()
                    if (!currentCoroutineContext().isActive) {
                        throw CancellationException("Archive download cancelled")
                    }
                }
            }
        }

        if (!hasSqliteMagic(partFile)) {
            runCatching { partFile.delete() }
            error("文件头校验失败（非 SQLite 分片）")
        }
        if (archive.sha256.isNotBlank()) {
            val actualSha = computeSha256(partFile)
            if (!actualSha.equals(archive.sha256, ignoreCase = true)) {
                runCatching { partFile.delete() }
                error("SHA-256 校验不匹配")
            }
        }
        if (dest.exists()) runCatching { dest.delete() }
        if (!partFile.renameTo(dest)) {
            partFile.copyTo(dest, overwrite = true)
            runCatching { partFile.delete() }
        }
        onArchiveDownloaded?.invoke(dest.absolutePath, deviceId, archive.sha256)
        _archiveDownloads.update {
            it + (
                archive.id to ArchiveDownloadState(
                    downloading = false,
                    downloadedBytes = dest.length(),
                    totalBytes = dest.length(),
                    error = null,
                    completed = true,
                )
            )
        }
    }

    private fun hasSqliteMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 16L) return false
        val header = ByteArray(16)
        FileInputStream(file).use { ins ->
            if (ins.read(header) < 16) return false
        }
        return header.decodeToString() == "SQLite format 3\u0000"
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(128 * 1024)
        FileInputStream(file).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                if (n > 0) md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun safeArchiveName(raw: String): String =
        raw.replace(Regex("[/\\\\:*?\"<>|\\s]+"), "_").trim('_').ifBlank { "shard" }

    private fun childKeysOf(rec: RemoteDownloadRecord): List<String> = when (rec.kind) {
        RemoteDownloadKind.TRACK,
        RemoteDownloadKind.TRACK_GROUP,
        RemoteDownloadKind.ALBUM,
        RemoteDownloadKind.ARTIST,
        -> rec.tracks.map { stateKey(RemoteDownloadKind.TRACK, rec.deviceId, it.songId) }

        RemoteDownloadKind.EBOOK -> listOf(stateKey(RemoteDownloadKind.EBOOK, rec.deviceId, rec.key))
        RemoteDownloadKind.EBOOK_FOLDER,
        RemoteDownloadKind.EBOOK_ROOT,
        -> rec.ebooks.map { stateKey(RemoteDownloadKind.EBOOK, rec.deviceId, it.path) }

        else -> emptyList()
    }

    private companion object {
        val MUSIC_KINDS = setOf(
            RemoteDownloadKind.TRACK,
            RemoteDownloadKind.TRACK_GROUP,
            RemoteDownloadKind.ALBUM,
            RemoteDownloadKind.ARTIST,
        )
    }
}
