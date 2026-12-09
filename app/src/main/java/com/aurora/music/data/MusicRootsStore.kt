package com.aurora.music.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aurora.music.data.db.FileAlbum
import com.aurora.music.data.db.FileMerge
import com.aurora.music.data.db.FileTrack
import com.aurora.music.data.db.FilesDao
import com.aurora.music.model.Album
import com.aurora.music.model.Artist
import com.aurora.music.model.Song
import com.aurora.music.util.accentFor
import com.aurora.titlemerge.MERGE_NOISE_MAX_DEFAULT
import com.aurora.titlemerge.MERGE_NOISE_MAX_MAX
import com.aurora.titlemerge.MERGE_NOISE_MAX_MIN
import com.aurora.titlemerge.MergedRow
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private val Context.musicRootsDataStore by preferencesDataStore(name = "music_roots")

/** 合并算法版本：改合并规则时 +1，启动后强制重算一次 merges。 */
private const val MERGE_ALGO_VERSION = 2

// Classical fork v0.3 (plan §7-13): owns the user's scan roots and the per-root
// file index. Roots live in DataStore; track rows live in library_files.db
// (Room, one table set per root) — FILE 栈与 MediaStore 栈物理隔离。
//
// 同名专辑/艺人跨文件夹合并展示（归一 key，与 MediaStore 栈一致；代价：
// 撞名的不同专辑会被并到一起）。内存 songs/albums/artists 只在 DB 变化时
// 重建一次，UI 每次直接读缓存，不再全量 groupBy。
class MusicRootsStore(
    private val context: Context,
    private val filesDao: FilesDao,
) : SongPool {

    @Volatile private var loaded = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rootsLock = Any()
    private val rootsLoaded = AtomicBoolean(false)
    private val loadMutex = Mutex()
    private val mergeMutex = Mutex()
    @Volatile private var mergeJob: Job? = null

    override val songs: List<Song> get() = allSongs()

    override suspend fun ensureLoaded() {
        if (loaded) return
        loadFromDb()
    }

    override suspend fun refresh() {
        loadMutex.withLock {
            loadLocked()
            loaded = true
        }
    }

    private val gson = Gson()

    private object Keys {
        val ROOTS = stringPreferencesKey("roots")
        val NEXT_ID = longPreferencesKey("next_id")
    }

    // 合并算法版本：算法改动后即使 merges 表非空也要重算一次，避免老结果一直挂着。
    private val mergeAlgoVersionFile = File(context.filesDir, "files_merge_algo_version")
    private val mergeNoiseMaxFile = File(context.filesDir, "merge_noise_max.txt")

    private val rootsType = object : TypeToken<List<MusicRoot>>() {}.type

    private val _roots = MutableStateFlow<List<MusicRoot>>(emptyList())
    val roots: StateFlow<List<MusicRoot>> = _roots.asStateFlow()

    private val _counts = MutableStateFlow<Map<Long, Int>>(emptyMap())
    val trackCounts: StateFlow<Map<Long, Int>> = _counts.asStateFlow()

    // rootId → 该库全量行（含 unavailable，启动只从 DB 读一次）
    private val _trackRows = MutableStateFlow<Map<Long, List<ScannedTrack>>>(emptyMap())

    // 归一专辑 key → 预计算合并行，全局重算，UI 只查表
    private val _fileMerges = MutableStateFlow<Map<String, List<MergedRow>>>(emptyMap())
    val fileMerges: StateFlow<Map<String, List<MergedRow>>> = _fileMerges.asStateFlow()

    // 全局合并参数：大标题不超过这个词数才参与垃圾词判定，更长直接放行。
    private val _mergeNoiseMax = MutableStateFlow(MERGE_NOISE_MAX_DEFAULT)
    val mergeNoiseMax: StateFlow<Int> = _mergeNoiseMax.asStateFlow()

    // 内存缓存：DB 变化时重建，UI/Backend 直接读，O(1)
    @Volatile private var cachedSongs: List<Song> = emptyList()
    @Volatile private var cachedAlbums: List<Album> = emptyList()
    @Volatile private var cachedArtists: List<Artist> = emptyList()

    val progress = MutableStateFlow(ScanProgress())

    init {
        // roots 存档很小，但也没必要在 Application.onCreate 主线程上读盘。
        scope.launch { ensureRootsLoaded() }
    }

    /** 确保 roots 存档已进内存；首次访问时在调用线程补读一次。 */
    fun ensureRootsLoaded() {
        if (rootsLoaded.get()) return
        synchronized(rootsLock) {
            if (rootsLoaded.get()) return
            _roots.value = readRoots()
            _mergeNoiseMax.value = readMergeNoiseMax()
            rootsLoaded.set(true)
        }
    }

    /** 启动时调一次：DB 快照进内存。IO 线程调用。 */
    suspend fun loadFromDb() {
        loadMutex.withLock {
            if (loaded) return@withLock
            loadLocked()
            loaded = true
        }
    }

    private suspend fun loadLocked(rebuildMerges: Boolean = false) = withContext(Dispatchers.IO) {
        ensureRootsLoaded()
        val rootIds = _roots.value.mapTo(hashSetOf()) { it.id }
        val rows = filesDao.allTrackRows().filter { it.rootId in rootIds }
        _trackRows.value = rows.groupBy({ it.rootId }, { it.toScanned() })
        rebuildCache()
        // merges 为空（升级重建表/新库）或残留旧版“每首未知专辑独立 key”时，
        // 纯内存全量重算一次，让未知专辑的合并表与新归一键对齐。
        // 合并表只有专辑详情/播放页用到，放后台补算，不阻塞首屏。
        mergeJob?.cancel()
        mergeJob = scope.launch {
            mergeMutex.withLock {
                val stored = filesDao.allMerges()
                val algoStale = readMergeAlgoVersion() != MERGE_ALGO_VERSION
                if (rebuildMerges || (stored.isEmpty() && rows.isNotEmpty()) ||
                    stored.any { isLegacyUnknownAlbumKey(it.albumId) } ||
                    algoStale
                ) {
                    recomputeMergesLocked()
                    persistMergeAlgoVersion(MERGE_ALGO_VERSION)
                } else {
                    _fileMerges.value = stored.associate { it.albumId to parseMergeJson(it.rowsJson) }
                }
            }
        }
        refreshCounts()
    }

    val rootsFlow: Flow<List<MusicRoot>> = context.musicRootsDataStore.data.map { parseRoots(it[Keys.ROOTS]) }

    private fun parseRoots(json: String?): List<MusicRoot> = runCatching {
        if (json.isNullOrBlank()) emptyList()
        else (gson.fromJson<List<MusicRoot>>(json, rootsType) ?: emptyList()).let { list ->
            // 老存档没有 mergeTitles 键（Gson 缺键读成 false），一次性迁成默认开
            if (json.contains("\"mergeTitles\"")) list
            else list.map { it.copy(mergeTitles = true) }
        }
    }.getOrDefault(emptyList())

    private fun readRoots(): List<MusicRoot> = runCatching {
        val file = File(context.filesDir, "music_roots.json")
        if (!file.exists()) emptyList() else parseRoots(file.readText())
    }.getOrDefault(emptyList())

    private fun readMergeNoiseMax(): Int = runCatching {
        if (!mergeNoiseMaxFile.exists()) MERGE_NOISE_MAX_DEFAULT
        else mergeNoiseMaxFile.readText().trim().toInt()
    }.getOrDefault(MERGE_NOISE_MAX_DEFAULT).coerceIn(MERGE_NOISE_MAX_MIN, MERGE_NOISE_MAX_MAX)

    private fun persistMergeNoiseMax(v: Int) {
        runCatching { mergeNoiseMaxFile.writeText(v.toString()) }
    }

    private fun readMergeAlgoVersion(): Int = runCatching {
        if (!mergeAlgoVersionFile.exists()) 0 else mergeAlgoVersionFile.readText().trim().toInt()
    }.getOrDefault(0)

    private fun persistMergeAlgoVersion(v: Int) {
        runCatching { mergeAlgoVersionFile.writeText(v.toString()) }
    }

    private suspend fun persistRoots(next: List<MusicRoot>) {
        _roots.value = next
        runCatching { File(context.filesDir, "music_roots.json").writeText(gson.toJson(next)) }
        // mirror into DataStore so future Room migration has a second copy
        runCatching { context.musicRootsDataStore.edit { it[Keys.ROOTS] = gson.toJson(next) } }
    }

    /** 内存快照（启动 loadFromDb 后有效），调用方不再碰磁盘。 */
    fun readIndex(rootId: Long): List<ScannedTrack> = _trackRows.value[rootId].orEmpty()

    /**
     * 深扫落盘：tracks/albums 原子替换 + 内存快照更新 + 全局 merges 重算。
     * 只在加库/手动重扫时调用，启动时永不调用（启动只读 + 存在性检查）。
     */
    suspend fun writeScanResult(
        rootId: Long,
        tracks: List<ScannedTrack>,
        albums: List<FileAlbum> = albumsOf(rootId, tracks, albumCovers(tracks)),
    ) {
        filesDao.replaceRootScan(rootId, tracks.map { it.toRow(rootId) }, albums)
        _trackRows.value = _trackRows.value + (rootId to tracks)
        rebuildCache()
        recomputeMerges()
        refreshCounts()
        saveTreeSnapshot(rootId, tracks)
    }

    /** 后台存在性检查：消失的标 unavailable（沉底灰色，不删行）。分片调用。 */
    suspend fun markUnavailable(paths: List<String>) {
        if (paths.isEmpty()) return
        filesDao.markUnavailable(paths)
        val gone = paths.toSet()
        _trackRows.value = _trackRows.value.mapValues { (_, rows) ->
            rows.map { if (it.path in gone) it.copy(available = false) else it }
        }
        rebuildCache()
        refreshCounts()
    }

    suspend fun markAvailable(paths: List<String>) {
        if (paths.isEmpty()) return
        filesDao.markAvailable(paths)
        val back = paths.toSet()
        _trackRows.value = _trackRows.value.mapValues { (_, rows) ->
            rows.map { if (it.path in back) it.copy(available = true) else it }
        }
        rebuildCache()
        refreshCounts()
    }

    /** 单文件标签改写后：刷新该行元信息（size/mtime/标签），不触发重扫。 */
    suspend fun updateTrackMeta(track: ScannedTrack) {
        val rootId = _trackRows.value.entries.firstOrNull { (_, rows) -> rows.any { it.key == track.key } }?.key
            ?: return
        filesDao.upsertTracks(listOf(track.toRow(rootId)))
        _trackRows.value = _trackRows.value.mapValues { (_, rows) ->
            rows.map { if (it.key == track.key) track else it }
        }
        rebuildCache()
        recomputeMerges()
    }

    /** 深度重扫前清库：清空 library_files.db 与目录树快照。 */
    suspend fun clearAllForDeepRescan() = withContext(Dispatchers.IO) {
        mergeJob?.cancel()
        filesDao.clearAll()
        _roots.value.forEach { r ->
            runCatching { File(context.filesDir, "scan_tree_${r.id}.json").delete() }
        }
        _trackRows.value = emptyMap()
        _fileMerges.value = emptyMap()
        cachedSongs = emptyList()
        cachedAlbums = emptyList()
        cachedArtists = emptyList()
        refreshCounts()
    }

    fun refreshCounts() {
        _counts.value = _roots.value.associate { it.id to readIndex(it.id).count { t -> t.available } }
    }

    /** 展示用全量（可用在前原序，不可用沉底灰色）。O(1) 读缓存。 */
    fun allSongs(): List<Song> = cachedSongs

    fun fileAlbums(): List<Album> = cachedAlbums

    fun fileArtists(): List<Artist> = cachedArtists

    suspend fun browseAlbums(ids: Set<String>? = null): List<Album> {
        val roots = enabledRootIds()
        val summaries = if (ids == null) filesDao.albumSummaries(roots)
        else ids.toList().chunked(500).flatMap { filesDao.albumSummariesByIds(roots, it) }
        return summaries.map {
            Album(it.id, albumDisplayName(it.title), artistDisplayName(it.artist), it.artworkUrl.orEmpty(),
                year = 0, songCount = it.songCount, durationSec = it.durationSec)
        }.sortedBy { it.title.lowercase() }
    }

    suspend fun browseArtists(id: String? = null): List<Artist> {
        val roots = enabledRootIds()
        val summaries = if (id == null) filesDao.artistSummaries(roots)
        else filesDao.artistSummariesByIds(roots, listOf(id))
        return summaries.map {
            val image = it.artMd5?.let { key -> TrackArtworkCache.contentUri(context, key) } ?: it.artworkUrl.orEmpty()
            Artist(it.id, artistDisplayName(it.name), image, monthlyListeners = 0)
        }.sortedBy { it.name.lowercase() }
    }

    suspend fun browseSongsPage(offset: Int, limit: Int): List<Song> {
        val roots = enabledRootIds()
        return browseSongs(filesDao.page(roots, offset, limit), roots)
    }

    suspend fun songsByIds(ids: Collection<String>): Map<String, Song> {
        val roots = enabledRootIds()
        val enabled = roots.toSet()
        val rows = ids.asSequence().filter { it.startsWith("file:") }.distinct()
            .map { it.removePrefix("file:") }.toList().chunked(500)
            .flatMap { filesDao.tracksByKeys(it) }
            .filter { it.rootId in enabled }
        return browseSongs(rows, roots).associateBy { it.id }
    }

    suspend fun browseAlbumSongs(id: String): List<Song> {
        val roots = enabledRootIds()
        return browseSongs(filesDao.tracksByAlbum(id, roots), roots)
            .sortedWith(albumTrackComparator(pathFirst = true))
    }

    suspend fun artistAlbumCounts(id: String) = filesDao.artistAlbumCounts(id, enabledRootIds())

    suspend fun browseAlbumMerges(id: String, tracks: List<Song>): List<MergedRow>? {
        if (!mergeEnabledFor(_roots.value, tracks)) return null
        val previous = filesDao.mergeJsonForAlbum(id)
        return albumMergeRows(previous, tracks, _mergeNoiseMax.value) { updated ->
            if (previous == null) filesDao.insertAlbumMerge(FileMerge(id, updated))
            else filesDao.updateAlbumMerge(id, previous, updated)
        }
    }

    suspend fun browseArtistSongs(id: String): List<Song> {
        val roots = enabledRootIds()
        return browseSongs(filesDao.tracksByArtist(id, roots), roots)
    }

    private suspend fun enabledRootIds(): List<Long> = withContext(Dispatchers.IO) {
        ensureRootsLoaded()
        _roots.value.filter { it.enabled }.map { it.id }
    }

    private suspend fun browseSongs(rows: List<FileTrack>, roots: List<Long>): List<Song> {
        val albumIds = rows.asSequence().filter { it.artMd5.isBlank() }.map { it.albumKey }.distinct().toList()
        val covers = mutableMapOf<String, String>()
        for (ids in albumIds.chunked(500)) {
            for (album in filesDao.albumArtwork(ids, roots)) {
                covers.putIfAbsent(album.albumId, album.artworkUrl)
            }
        }
        return rows.map { row ->
            val artwork = if (row.artMd5.isNotBlank()) TrackArtworkCache.contentUri(context, row.artMd5)
            else covers[row.albumKey] ?: row.artworkUrl
            row.toScanned().toSong().copy(artworkUrl = artwork)
        }
    }

    /** 全量行（含 unavailable），供后台存在性检查。 */
    fun allRows(): List<ScannedTrack> = _trackRows.value.values.flatten()

    /**
     * 启动时的存在性检查：目录树快照一致就跳过；
     * 不一致时只检查变化目录里的曲目，不再全库逐首 exists()。
     * 返回新标记为 unavailable 的曲目数。
     */
    suspend fun pruneMissingBySnapshot(): Int = withContext(Dispatchers.IO) {
        var changedTotal = 0
        for (root in _roots.value) {
            val rows = readIndex(root.id)
            if (rows.isEmpty()) continue
            // 整个 root 基目录消失（外接拔掉）→ 整 root 标 unavailable，不删行，
            // 也不逐首 exists（快照保留，等 root 回来后再按 mtime 重新校验）
            val rootGone = runCatching { !File(root.rootPath).exists() }.getOrDefault(false)
            if (rootGone) {
                val all = rows.filter { it.available }.map { it.path }
                if (all.isNotEmpty()) {
                    all.chunked(500).forEach { runCatching { markUnavailable(it) } }
                    changedTotal += all.size
                }
                continue
            }
            val snapFile = File(context.filesDir, "scan_tree_${root.id}.json")
            val snap = FileTreeSnapshot(snapFile).load()
            val changed: Set<String>? = if (snap.isEmpty()) null else FileTreeSnapshot.changedDirs(snap)
            if (changed != null && changed.isEmpty()) continue
            val gone = rows.filter { r ->
                r.available && r.path.isNotBlank() &&
                    (changed == null || FileTreeSnapshot.dirOf(r.path) in changed) &&
                    (!File(r.path).exists() || (r.cuePath.isNotBlank() && !File(r.cuePath).exists()))
            }.map { it.path }.distinct()
            if (gone.isNotEmpty()) {
                gone.chunked(500).forEach { runCatching { markUnavailable(it) } }
                changedTotal += gone.size
            }
            saveTreeSnapshot(root.id, rows)
        }
        changedTotal
    }

    private fun saveTreeSnapshot(rootId: Long, rows: List<ScannedTrack>) {
        FileTreeSnapshot(File(context.filesDir, "scan_tree_$rootId.json"))
            .save(FileTreeSnapshot.build(rows.map { it.path }))
    }

    fun songsOf(rootId: Long): List<Song> {
        val rows = readIndex(rootId)
        if (rows.isEmpty()) return emptyList()
        val albumKeys = HashMap<String, String>()
        fun albumKeyOf(title: String) = albumKeys.getOrPut(title) { fileAlbumKey(title) }
        val covers = albumCovers(rows, ::albumKeyOf)
        val (av, un) = rows.partition { it.available }
        return (av + un).map { r -> r.toSong().copy(artworkUrl = resolveArtwork(r, covers, ::albumKeyOf)) }
    }

    /** 专辑曲目标准序（路径序），与 merge 预计算同一份顺序，序号对齐。O(1) 缓存过滤。 */
    fun albumTracksSorted(albumId: String): List<Song> =
        cachedSongs.filter { it.albumId == albumId }.sortedWith(albumTrackComparator(pathFirst = true))

    /** 从 _trackRows 重建 songs/albums/artists 缓存。调用方在 DB/内存变化后调。 */
    private fun rebuildCache() {
        val enabled = _roots.value.filter { it.enabled }.map { it.id }.toSet()
        val rows = _trackRows.value.filterKeys { it in enabled }.values.flatten()
        // 同一张专辑/同一个艺人名会出现在成百上千行里，key 只算一次。
        val albumKeys = HashMap<String, String>()
        fun albumKeyOf(title: String) = albumKeys.getOrPut(title) { fileAlbumKey(title) }
        val covers = albumCovers(rows, ::albumKeyOf)
        val (av, un) = rows.partition { it.available }
        cachedSongs = (av + un).map { r -> r.toSong().copy(artworkUrl = resolveArtwork(r, covers, ::albumKeyOf)) }
        val availSongs = cachedSongs.filter { it.available }
        cachedAlbums = availSongs.groupBy { it.albumId }
            .map { (aid, ts) ->
                // 展示标题只认 ID3：取出现最多的原始专辑名，无标签统一显示 Unknown album，不用目录名
                val title = ts.groupingBy { albumDisplayName(it.album) }.eachCount().maxByOrNull { it.value }?.key
                    ?: UNKNOWN_ALBUM_LABEL
                Album(
                    id = aid,
                    title = title,
                    artist = ts.map { it.artist }.distinct().let { if (it.size == 1) it.first() else "Various artists" },
                    artworkUrl = covers[aid].orEmpty(),
                    year = 0,
                    songCount = ts.size,
                    durationSec = ts.sumOf { it.durationSec },
                )
            }
            .sortedBy { it.title.lowercase() }
        cachedArtists = availSongs.groupBy { it.artistId }
            .map { (aid, ts) ->
                Artist(
                    id = aid,
                    name = artistDisplayName(ts.first().artist),
                    imageUrl = ts.firstOrNull { it.artworkUrl.isNotBlank() }?.artworkUrl.orEmpty(),
                    monthlyListeners = 0,
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * 专辑封面：从该专辑有内嵌图的歌里随机抽一首（种子固定，结果稳定）；
     * 都没有内嵌图则用专辑目录下随机一张 jpg；再没有就是空（UI 默认图兜底）。
     * 目录只用于找图，不参与分类。
     */
    private fun albumCovers(rows: List<ScannedTrack>): Map<String, String> {
        val keys = HashMap<String, String>()
        return albumCovers(rows) { t -> keys.getOrPut(t) { fileAlbumKey(t) } }
    }

    private fun albumCovers(rows: List<ScannedTrack>, albumKeyOf: (String) -> String): Map<String, String> =
        rows.groupBy { albumKeyOf(it.album) }.mapValues { (aid, rs) ->
            val ordered = rs.sortedWith(
                compareBy<ScannedTrack, String>(String.CASE_INSENSITIVE_ORDER) { it.path }
                    .thenBy { it.clipStartMs },
            )
            val withArt = ordered.filter { it.artMd5.isNotBlank() }
            if (withArt.isNotEmpty()) {
                val pick = withArt[kotlin.math.abs(aid.hashCode()) % withArt.size]
                TrackArtworkCache.contentUri(context, pick.artMd5)
            } else {
                // 专辑可能跨文件夹：取曲目最多的那个目录为“专辑目录”
                val dir = ordered.groupingBy { it.path.substringBeforeLast('/') }
                    .eachCount().maxByOrNull { it.value }?.key.orEmpty()
                randomDirJpg(dir, aid)
            }
        }

    /**
     * 单曲 artwork 解析：自带内嵌图（扫描时已进缓存）就用自己的；
     * 没有则 fallback 到专辑封面；专辑也没有则保留行内目录封面/空（UI 默认图兜底）。
     * 展示层直读缓存 URI，不预检存在。
     */
    private fun resolveArtwork(
        row: ScannedTrack,
        covers: Map<String, String>,
        albumKeyOf: (String) -> String,
    ): String {
        if (row.artMd5.isNotBlank()) return TrackArtworkCache.contentUri(context, row.artMd5)
        val albumArt = covers[albumKeyOf(row.album)]
        if (!albumArt.isNullOrBlank()) return albumArt
        return row.artworkUrl
    }

    /** 目录下随机一张 jpg（种子固定，结果稳定）。 */
    private fun randomDirJpg(dirPath: String, seedKey: String): String {
        if (dirPath.isBlank()) return ""
        val jpgs = runCatching {
            File(dirPath).listFiles { f ->
                val name = f.name.lowercase()
                runCatching { f.isFile && f.canRead() }.getOrDefault(false) &&
                    (name.endsWith(".jpg") || name.endsWith(".jpeg"))
            }?.toList().orEmpty()
        }.getOrDefault(emptyList())
        if (jpgs.isEmpty()) return ""
        val pick = jpgs.sortedBy { it.name.lowercase() }[kotlin.math.abs(seedKey.hashCode()) % jpgs.size]
        return runCatching { android.net.Uri.fromFile(pick).toString() }.getOrDefault("")
    }

    /**
     * 全局 merges 重算（纯内存，无 IO）：enabled 库全量行按归一专辑 key 分组，
     * 路径序与展示 albumTracksSorted 完全一致，序号对齐。成员变化时调用
     * （深扫/删库/清理/开关/改标签）；仅 available 翻转时不需调用（顺序不变）。
     */
    private suspend fun recomputeMerges() = mergeMutex.withLock { recomputeMergesLocked() }

    private suspend fun recomputeMergesLocked() {
        val enabled = _roots.value.filter { it.enabled }.map { it.id }.toSet()
        val rows = _trackRows.value.filterKeys { it in enabled }.values.flatten()
        val merges = fileTracksSorted(rows)
            .groupBy { fileAlbumKey(it.album) }
            .map { (aid, rs) -> FileMerge(aid, buildMergeJson(rs.map { it.toSong() }, _mergeNoiseMax.value)) }
        filesDao.replaceMerges(merges)
        _fileMerges.value = merges.associate { it.albumId to parseMergeJson(it.rowsJson) }
    }

    internal fun exportRoots(): List<MusicRoot> {
        ensureRootsLoaded()
        return roots.value
    }

    internal suspend fun importRoots(backup: List<MusicRoot>, noiseMax: Int) {
        ensureRootsLoaded()
        loadMutex.withLock {
            val previous = roots.value.associateBy { it.id }
            // Index rows belong to the original folder identity on this device.
            val next = backup.map { root ->
                val existing = previous[root.id]?.takeIf { it.rootPath == root.rootPath }
                root.copy(lastScanTime = existing?.lastScanTime ?: 0L)
            }
            for (root in next) {
                val existing = previous[root.id]
                if (existing == null || existing.rootPath != root.rootPath) filesDao.deleteRoot(root.id)
            }
            persistRoots(next)
            _mergeNoiseMax.value = noiseMax.coerceIn(MERGE_NOISE_MAX_MIN, MERGE_NOISE_MAX_MAX)
            persistMergeNoiseMax(_mergeNoiseMax.value)
            loadLocked(rebuildMerges = true)
            loaded = true
        }
    }

    suspend fun addRoot(path: String, displayName: String, type: StorageType): MusicRoot? {
        val norm = File(path).canonicalPath
        if (_roots.value.any { File(it.rootPath).canonicalPath == norm }) return null
        val root = MusicRoot(
            id = System.currentTimeMillis(),
            rootPath = norm,
            displayName = displayName,
            storageType = type,
        )
        persistRoots(_roots.value + root)
        return root
    }

    suspend fun removeRoot(id: Long) {
        persistRoots(_roots.value.filterNot { it.id == id })
        filesDao.deleteRoot(id)
        _trackRows.value = _trackRows.value - id
        _counts.value = _counts.value - id
        rebuildCache()
        recomputeMerges()
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) {
        persistRoots(_roots.value.map { if (it.id == id) it.copy(enabled = enabled) else it })
        rebuildCache()
        recomputeMerges()
    }

    suspend fun setMergeTitles(id: Long, merge: Boolean) {
        persistRoots(_roots.value.map { if (it.id == id) it.copy(mergeTitles = merge) else it })
    }

    /** 调整“最大噪音标题长度”：大标题不超过它才走垃圾词判定，更长直接合并。 */
    suspend fun setMergeNoiseMax(v: Int) {
        val next = v.coerceIn(MERGE_NOISE_MAX_MIN, MERGE_NOISE_MAX_MAX)
        if (next == _mergeNoiseMax.value) return
        _mergeNoiseMax.value = next
        persistMergeNoiseMax(next)
        recomputeMerges()
    }

    suspend fun stampScan(id: Long) {
        persistRoots(_roots.value.map { if (it.id == id) it.copy(lastScanTime = System.currentTimeMillis()) else it })
    }

    /** 用户点的“清理”：把已标 unavailable 的行硬删掉（启动检查本身只标记不删）。 */
    suspend fun cleanMissing(id: Long): Int {
        val removed = filesDao.deleteUnavailableOfRoot(id)
        _trackRows.value = _trackRows.value.mapValues { (rid, rows) ->
            if (rid == id) rows.filter { it.available } else rows
        }
        rebuildCache()
        recomputeMerges()
        refreshCounts()
        return removed
    }
}

/** 文件栈专辑标准序：路径序（同文件多章按起点先后）。深扫 merge 预计算与展示必须用同一份顺序。 */
fun fileTracksSorted(tracks: List<ScannedTrack>): List<ScannedTrack> =
    tracks.sortedWith(
        compareBy<ScannedTrack> { it.path.lowercase() }
            .thenBy { it.clipStartMs }
            .thenBy { if (it.trackNumber == 0) Int.MAX_VALUE else it.trackNumber },
    )

/**
 * 文件栈归一专辑 key：严格按 ID3 专辑名归一（跨文件夹同名即同专辑，
 * 与 MediaStore 栈一致；代价：撞名的不同专辑会被并到一起）。
 * 无标签或未知占位统一归到 [UNKNOWN_ALBUM_ID]，不按目录/文件拆分。
 */
fun fileAlbumKey(title: String): String =
    if (isUnknownAlbumTag(title)) UNKNOWN_ALBUM_ID else "album::" + title.trim().lowercase()

/** 艺人 key：严格按 ID3 艺人名；无标签或未知占位统一归到 [UNKNOWN_ARTIST_ID]。 */
fun fileArtistKey(artist: String): String =
    if (isUnknownArtistTag(artist)) UNKNOWN_ARTIST_ID else artist.trim()

private fun albumsOf(
    rootId: Long,
    tracks: List<ScannedTrack>,
    covers: Map<String, String>,
): List<FileAlbum> =
    fileTracksSorted(tracks).groupBy { fileAlbumKey(it.album) }.map { (aid, rows) ->
        val first = rows.first()
        FileAlbum(
            rootId = rootId,
            albumId = aid,
            title = albumDisplayName(first.album),
            artist = rows.map { artistDisplayName(it.artist) }.distinct().let {
                if (it.size == 1) it.first() else "Various artists"
            },
            artworkUrl = covers[aid].orEmpty(),
            songCount = rows.size,
            durationSec = rows.sumOf { it.durationSec },
        )
    }

private fun ScannedTrack.toRow(rootId: Long) = FileTrack(
    key = key, path = path, rootId = rootId, size = size, lastModified = lastModified,
    title = title, artist = artist, album = album, durationSec = durationSec,
    artworkUrl = artworkUrl, codec = codec, available = available,
    hasEmbedded = hasEmbedded, artMd5 = artMd5,
    clipStartMs = clipStartMs, clipEndMs = clipEndMs,
    trackNumber = trackNumber, discNumber = discNumber,
    composer = composer, genre = genre,
    cuePath = cuePath, cueMtime = cueMtime,
    albumKey = fileAlbumKey(album), artistKey = fileArtistKey(artist),
)

private fun FileTrack.toScanned() = ScannedTrack(
    path = path, size = size, lastModified = lastModified,
    title = title, artist = artist, album = album, durationSec = durationSec,
    artworkUrl = artworkUrl, available = available, codec = codec,
    hasEmbedded = hasEmbedded, artMd5 = artMd5,
    clipStartMs = clipStartMs, clipEndMs = clipEndMs,
    trackNumber = trackNumber, discNumber = discNumber,
    composer = composer, genre = genre,
    cuePath = cuePath, cueMtime = cueMtime,
)

fun ScannedTrack.toSong(): Song {
    val fileName = path.substringAfterLast('/')
    val id = fileSongId(path, clipStartMs, clipEndMs)
    return Song(
        id = id,
        title = title.ifBlank { fileName.substringBeforeLast('.') },
        artist = artistDisplayName(artist),
        album = albumDisplayName(album),
        artworkUrl = artworkUrl,
        artworkMd5 = artMd5,
        durationSec = durationSec,
        // 查询时不做 File.exists() 预检（大库下是全表 stat 风暴）；
        // 文件真没了由播放报错时标 unavailable + 跳过
        streamUrl = android.net.Uri.fromFile(File(path)).toString(),
        albumId = fileAlbumKey(album),
        artistId = fileArtistKey(artist),
        suffix = fileName.substringAfterLast('.', ""),
        path = path,
        accent = accentFor(id),
        codecMime = codec,
        available = available,
        trackNumber = trackNumber,
        discNumber = discNumber,
        composer = composer,
        genre = genre,
        clipStartMs = clipStartMs,
        clipEndMs = clipEndMs,
    )
}
