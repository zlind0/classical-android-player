package com.aurora.music.data.cast

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.aurora.music.data.AlbumRow
import com.aurora.music.data.TrackArtworkCache
import com.aurora.music.data.albumMergeRows
import com.aurora.music.data.albumTrackComparator
import com.aurora.music.data.audiobook.AudiobookBook
import com.aurora.music.data.audiobook.AudiobookChapter
import com.aurora.music.data.lookupMergedTitle as libLookupMergedTitle
import com.aurora.music.data.mapMergeRows
import com.aurora.music.data.relay.CachedBookMeta
import com.aurora.music.data.relay.RelayFileId
import com.aurora.music.model.Song
import com.aurora.music.util.accentFor
import com.aurora.titlemerge.MERGE_NOISE_MAX_DEFAULT
import com.aurora.titlemerge.MergedRow
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 局域网资料库同步器。
 *
 * 发现沿用 [CastDiscovery]（启动后常驻浏览，不再只在投屏选择页开）；
 * 对每台设备定时拉 `/library/all`，把音乐/电子书/有声书元信息转成可直接播放的
 * [Song] / 列表条目。元信息按设备落到 filesDir/remote_library/<id>.db（SQLite），
 * 离线时仍显示上次快照。
 *
 * 缓存策略：
 * - 音乐：当前 + 下一首预取，保留上一首，继续往后播时删除更早的缓存；
 * - 电子书：最近阅读（按用户设置条数）保留整本，超出部分删缓存；
 * - 有声书：当前书前/中/后三章 + “在听”里的书各自三章，其余删缓存。
 */
class RemoteLibraryManager(
    context: Context,
    private val discovery: CastDiscovery,
    private val ebookRecentLimit: () -> Int,
    private val downloads: RemoteDownloadManager,
    /** 公网中继；未启用时为 null。它对外表现为同一台设备的另一个端点。 */
    private val relay: com.aurora.music.data.relay.RelayService? = null,
    /** 网络代次；换网时打断 15 秒等待，立刻重新探测端点。 */
    private val networkChanges: kotlinx.coroutines.flow.StateFlow<Long>? = null,
    /** 打开远端电子书后解析书名，用于回填中继缓存书目。 */
    private val ebookStore: com.aurora.music.data.ebook.EbookStore? = null,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()

    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 端点探测：整次调用封顶，避免半开连接把一整轮同步拖住。 */
    private val probeClient = client.newBuilder()
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    /** 中继端点还要经过本机代理再走一次链路往返，多给一秒。 */
    private val relayProbeClient = client.newBuilder()
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    private val _libraries = MutableStateFlow<List<RemoteDeviceLibrary>>(emptyList())
    val libraries: StateFlow<List<RemoteDeviceLibrary>> = _libraries.asStateFlow()

    /**
     * 完整缓存视图：设备离线时也保留上次同步到的整份目录（未下载条目标记为不可用）。
     * 冷启动恢复远端页面时用它先把内容画成灰色，等设备上线立刻变为可用。
     */
    private val _cachedLibraries = MutableStateFlow<List<RemoteDeviceLibrary>>(emptyList())
    val cachedLibraries: StateFlow<List<RemoteDeviceLibrary>> = _cachedLibraries.asStateFlow()

    private val _ebookRecents = MutableStateFlow<List<RemoteEbookEntry>>(emptyList())
    val ebookRecents: StateFlow<List<RemoteEbookEntry>> = _ebookRecents.asStateFlow()

    /** 每个远程随机书库的当前结果；key = deviceId|rootKey。 */
    private val _ebookRandoms = MutableStateFlow<Map<String, RemoteEbookRandomState>>(emptyMap())
    val ebookRandoms: StateFlow<Map<String, RemoteEbookRandomState>> = _ebookRandoms.asStateFlow()

    /** 每个远程随机书库的历史结果，最近的在前。 */
    private val _ebookRandomHistory = MutableStateFlow<Map<String, List<RemoteEbookRandomHistory>>>(emptyMap())
    val ebookRandomHistory: StateFlow<Map<String, List<RemoteEbookRandomHistory>>> =
        _ebookRandomHistory.asStateFlow()

    /** 随机书库专属最近阅读；与电子书 Tab 的全局“最近阅读”完全隔离。 */
    private val _ebookRandomRecents =
        MutableStateFlow<Map<String, List<RemoteEbookRandomRecent>>>(emptyMap())
    val ebookRandomRecents: StateFlow<Map<String, List<RemoteEbookRandomRecent>>> =
        _ebookRandomRecents.asStateFlow()

    private val _abookPlays = MutableStateFlow<Map<String, RemoteAbookPlay>>(emptyMap())
    val abookPlays: StateFlow<Map<String, RemoteAbookPlay>> = _abookPlays.asStateFlow()

    /**
     * 用户点击打开远程文件时的缓冲进度：key = `ebook|deviceId|path`。
     * 目前只有电子书需要整本取回后才能打开；音乐/有声书的缓冲由播放器状态驱动。
     */
    private val _openProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val openProgress: StateFlow<Map<String, Float>> = _openProgress.asStateFlow()

    fun ebookOpenKey(deviceId: String, path: String): String = "ebook|$deviceId|$path"

    private fun setOpenProgress(key: String, progress: Float) {
        _openProgress.value = _openProgress.value + (key to progress.coerceIn(0f, 1f))
    }

    private fun clearOpenProgress(key: String) {
        _openProgress.value = _openProgress.value - key
    }

    /** 每一台设备的最近一次快照（含 offline），UI 直接读。 */
    private val payloads = ConcurrentHashMap<String, RemoteLibrarySnapshot>()

    /** 冷启动时先不做昂贵的 toLibrary 重建，等本机曲库加载完再打开。 */
    @Volatile private var rebuildAllowed = false

    /**
     * 端点连续失败次数。
     * 切换传输方式时旧端点会先失败一次，如果立刻判离线，资料库会整段消失再出现；
     * 连续 [OFFLINE_STRIKES] 轮都连不上才真的标记离线。
     */
    private val offlineStrikes = ConcurrentHashMap<String, Int>()

    /**
     * 每台设备最近一次把 lastSeenAt 落盘的时间。
     * 内存里的 lastSeenAt 每轮同步都会刷新，不能拿它判断“距上次落盘多久”，
     * 否则长驻进程里磁盘上的时间会一直停在上次启动时，7 天 TTL 会误删还在用的缓存。
     */
    private val lastSeenPersistedAt = ConcurrentHashMap<String, Long>()

    /**
     * 每台设备最近一次局域网端点。
     * 走中继时 payload.host 会被写成 127.0.0.1，单独记一份，
     * 切回 Wi‑Fi 时不用等 mDNS/UDP 重新发现就能直接连。
     */
    private val lanEndpoints = ConcurrentHashMap<String, Pair<String, Int>>()

    /**
     * 每台设备同时只跑一个封面预取任务。
     * 端点变化（局域网⇄中继）时旧任务里的 URL 已失效，直接换新的。
     */
    private val artPrefetchJobs = ConcurrentHashMap<String, Job>()

    /** 本进程内是否已经为某台设备预取过封面（避免每 15 秒重扫一遍）。 */
    private val artPrefetched = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * 走公网中继的设备 id 集合（可观察）。
     * UI 必须订阅它才能在中继/局域网切换后重新画图标；
     * 直接读 payload map 只是普通函数调用，Compose 不会因为它变化而重组。
     */
    private val _relayDevices = MutableStateFlow<Set<String>>(emptySet())
    val relayDevices: StateFlow<Set<String>> = _relayDevices.asStateFlow()

    /**
     * 中继可达但 NAS 离线时，中继上**完整缓存**的 file_id（小写 hex）。
     * 有值时资料库只展示这些条目（外加本地下载）；NAS 上线后立即清除。
     * 只存在于内存，不落盘。
     */
    private val relayCacheIds = ConcurrentHashMap<String, Set<String>>()

    /** 每台设备上次可用集合的签名（Set.hashCode），避免每轮都重建整份资料库。 */
    private val relayCacheSignatures = ConcurrentHashMap<String, Int>()

    /**
     * 中继缓存书目（解密后的 meta）。NAS 离线时用它合成单一「已缓存的书」。
     * 只在 cacheOnly 时存在；值可能包含只有 file id 的降级条目。
     */
    private val relayCachedBooks = ConcurrentHashMap<String, List<RemoteEbookWire>>()

    /** 只有 file id、没有 meta 的缓存书；客户端读到后可回填书名。 */
    private val relayCachedIdOnly = ConcurrentHashMap<String, Set<String>>()

    /** 已尝试回填 meta 的 `deviceId|fileId`，避免重复上传。 */
    private val metaBackfilled: MutableSet<String> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** 上次缓存书目签名，用于决定是否重建。 */
    private val relayMetaSignatures = ConcurrentHashMap<String, Int>()

    /** 上次拉取缓存书目的时间，避免每轮同步都传输整份书单。 */
    private val relayMetaFetchedAt = ConcurrentHashMap<String, Long>()

    /** 所有远程歌曲（音乐 + 有声书章节）按播放用 id 索引，缓存维护用。 */
    private val songsById = ConcurrentHashMap<String, Song>()

    private data class MusicProjection(
        val songs: List<Song>,
        val albums: List<RemoteAlbumGroup>,
        val artists: List<RemoteArtistGroup>,
    )

    private data class CachedMusicProjection(
        val tracks: List<RemoteTrackWire>,
        val baseUrl: String,
        val pathOrder: Boolean,
        val cacheIds: Set<String>?,
        val music: MusicProjection,
    )

    private val musicProjections = ConcurrentHashMap<String, CachedMusicProjection>()

    /** 快速扫描书库已经按需解析过的书；避免同一次运行反复请求。 */
    private val ebookDetailRequested = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** 每台设备当前正在运行的批量解析任务；重新随机时取消上一批。 */
    private val ebookDetailJobs = ConcurrentHashMap<String, Job>()

    /** 老服务端没有找书接口，整台设备只探测一次。 */
    private val ebookDetailUnsupported = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * 快速扫描书库不再随 /library/all 下发；随机/搜索/按需解析拿到的小批书
     * 都先放这里，再合并进 [RemoteDeviceLibrary.ebooks]，现有 UI 无需感知分页。
     */
    private val ebookExtras = ConcurrentHashMap<String, ConcurrentHashMap<String, RemoteEbookWire>>()

    private val storeDir: File
        get() = File(appContext.filesDir, "remote_library").apply { if (!isDirectory) runCatching { mkdirs() } }

    private val ebookDir: File
        get() = File(appContext.filesDir, "remote_ebooks").apply { if (!isDirectory) runCatching { mkdirs() } }

    private val prefs by lazy {
        appContext.getSharedPreferences("aurora_remote_library", Context.MODE_PRIVATE)
    }

    /** 随机书库的抽取结果/历史/最近阅读单独落盘，和固定资料库缓存完全分开。 */
    private val randomStoreFile: File
        get() = File(appContext.filesDir, "remote_random_books.json")

    private data class RandomStoreFile(
        val states: List<RemoteEbookRandomState> = emptyList(),
        val history: List<RemoteEbookRandomHistory> = emptyList(),
        val recents: List<RemoteEbookRandomRecent> = emptyList(),
    )

    data class RemoteAbookPlay(
        val deviceId: String = "",
        val bookId: String = "",
        val index: Int = 0,
        val positionMs: Long = 0L,
        val lastPlayedAt: Long = 0L,
    ) {
        val key: String get() = "$deviceId|$bookId"
    }

    init {
        // 大库快照 JSON 可能很大，全部放 IO 线程，别拖慢 Application 启动。
        scope.launch {
            loadCachedPayloads()
            loadRecents()
            loadRandomStore()
            // 远程资料库是次要内容：先让本机曲库和首屏跑完，再做整份目录的 toLibrary 映射
            //（每台设备都要重建歌曲/专辑/艺人/封面，冷启动时非常吃 CPU）。
            delay(2_500)
            rebuildAllowed = true
            rebuildLibraries()
            delay(1_000)
            syncLoop()
        }
        // 用户下载/删除后，资料库里“只存在于本地”的条目要立刻出现在原设备页面下。
        // 启动阶段先不重建：延后的那次 rebuildLibraries 会读取最新的下载记录。
        scope.launch { downloads.records.collect { if (rebuildAllowed) rebuildLibraries() } }
    }

    // ---- 同步 ----

    private suspend fun syncLoop() {
        var first = true
        while (scope.isActive) {
            // 先记下代次：本轮进行中如果换了网，等待阶段会立刻返回，不再白白睡 15 秒。
            val generation = networkChanges?.value ?: 0L
            try {
                pruneExpired()
                val discovered = runCatching { discovery.devices.value }.getOrDefault(emptyList())
                    .filter { it.kind == CastDeviceKind.APP && it.port > 0 }
                // 同一台设备可能有多个端点：局域网（本次发现）→ 局域网（上次地址）→
                // 本机中继代理。全部并发探测，谁先成功用谁，避免串行等超时。
                val grouped = LinkedHashMap<String, MutableList<CastDevice>>()
                fun addCandidate(device: CastDevice) {
                    val list = grouped.getOrPut(device.id) { mutableListOf() }
                    if (list.none { it.host == device.host && it.port == device.port }) list.add(device)
                }
                discovered.forEach { addCandidate(it) }
                payloads.values.forEach { cached ->
                    // 走中继时 payload 里的 host 会被写成 127.0.0.1；局域网地址单独存着，
                    // 这样切回 Wi‑Fi 不用等 mDNS 重新发现。
                    lanEndpointOf(cached.deviceId)?.let { (host, port) ->
                        addCandidate(
                            CastDevice(
                                id = cached.deviceId,
                                name = cached.deviceName,
                                host = host,
                                port = port,
                                source = "cache",
                                lastSeen = cached.lastSeenAt,
                            ),
                        )
                    }
                    if (cached.host.isNotBlank() && cached.port > 0 && !isLoopbackHost(cached.host)) {
                        addCandidate(
                            CastDevice(
                                id = cached.deviceId,
                                name = cached.deviceName,
                                host = cached.host,
                                port = cached.port,
                                source = "cache",
                                lastSeen = cached.lastSeenAt,
                            ),
                        )
                    }
                }
                relay?.endpoint()?.let {
                    addCandidate(
                        CastDevice(
                            id = it.deviceId,
                            name = it.deviceName,
                            host = it.host,
                            port = it.port,
                            source = "relay",
                        ),
                    )
                }
                grouped.values.forEach { endpoints -> syncDevice(endpoints) }
            } catch (t: Throwable) {
                // 单轮同步异常不能把常驻循环打死，否则会永久看不到对端。
                android.util.Log.w("AuroraRemoteLibrary", "sync loop error", t)
            }
            awaitNextRound(first, generation)
            first = false
        }
    }

    /** 等到下一轮；网络代次变化会立即唤醒。 */
    private suspend fun awaitNextRound(first: Boolean, generation: Long) {
        val timeout = if (first) 1_500L else SYNC_INTERVAL_MS
        val flow = networkChanges
        if (flow == null) {
            delay(timeout)
            return
        }
        val changed = withTimeoutOrNull(timeout) { flow.first { it != generation } } != null
        // 换网刚发生时新链路可能还没就绪（TLS 握手/地址分配），给传输层一点时间再做探测。
        if (changed) delay(SETTLE_DELAY_MS)
    }

    private suspend fun syncDevice(endpoints: List<CastDevice>) {
        if (endpoints.isEmpty()) return
        val deviceId = endpoints.first().id
        // 先问轻量版本：时间戳没变就直接复用磁盘上的完整快照，不拉全量 meta。
        // 并发探测所有端点（含中继），第一个成功的成为本轮通信地址。
        val probed = coroutineScope {
            endpoints.map { candidate ->
                async { candidate to fetchVersion(candidate) }
            }.awaitAll()
        }
        val hit = probed.firstOrNull { it.second != null }
        if (hit == null) {
            markOffline(deviceId)
            return
        }
        val endpoint = hit.first
        val versionResult = hit.second ?: return
        if (endpoint.source != "relay") rememberLanEndpoint(endpoint.id, endpoint.host, endpoint.port)
        // 中继可达 ≠ NAS 在线：中继仍在，但源设备离线时只有“完整缓存+本地下载”可取。
        // 拉一份完整缓存清单，让下面的展示层裁剪掉其余条目。
        val isRelay = endpoint.source == "relay"
        val hostOnline = if (isRelay) relay?.hostOnlineNow() ?: true else true
        val cacheSupported = isRelay && !hostOnline && relay?.supportsCacheIndex() == true
        // 拉取失败时沿用上一轮清单，避免列表在“全量/仅缓存”之间闪动。
        val fetchedIds = if (cacheSupported) relay?.cachedFileIds() else null
        val cacheIds = if (cacheSupported) (fetchedIds ?: relayCacheIds[endpoint.id]) else null
        val previousSignature = relayCacheSignatures[endpoint.id]
        val signature = cacheIds?.hashCode()
        if (cacheIds != null) {
            relayCacheIds[endpoint.id] = cacheIds
            relayCacheSignatures[endpoint.id] = signature ?: 0
        } else {
            relayCacheIds.remove(endpoint.id)
            relayCacheSignatures.remove(endpoint.id)
        }
        val availabilityChanged = signature != previousSignature
        // 中继缓存书目（明文是客户端解密后的 meta；没有 meta 的旧缓存只带 file id）。
        // 完整缓存集合没变时不重复拉取，避免每 15 秒重复传输整份书单。
        val nowMs = System.currentTimeMillis()
        val shouldFetchMeta = cacheSupported && (
            relayCachedBooks[endpoint.id] == null ||
                availabilityChanged ||
                nowMs - (relayMetaFetchedAt[endpoint.id] ?: 0L) > META_REFRESH_MS
            )
        val previousMetaSignature = relayMetaSignatures[endpoint.id]
        var currentMetaSignature: Int? = null
        if (cacheSupported) {
            val metas = if (shouldFetchMeta && relay?.supportsCacheMeta() == true) {
                relay?.cachedBookMetas()
            } else {
                null
            }
            if (metas != null) {
                val build = buildCachedBookWires(endpoint.id, metas)
                relayCachedBooks[endpoint.id] = build.wires
                relayCachedIdOnly[endpoint.id] = build.idOnly
                currentMetaSignature = build.wires.hashCode()
                relayMetaSignatures[endpoint.id] = currentMetaSignature
                relayMetaFetchedAt[endpoint.id] = nowMs
            } else {
                // 拉取失败/本轮跳过：沿用上一轮；第一次就失败则回退到快照过滤。
                currentMetaSignature = previousMetaSignature
                if (cacheIds != null && relay?.supportsCacheMeta() != true) {
                    // 旧 relay 没有 meta 索引：用客户端已知路径 ∩ 完整缓存合成。
                    val known = knownEbookWiresById(endpoint.id)
                        .filterKeys { it in cacheIds }
                        .values
                        .toList()
                    relayCachedBooks[endpoint.id] = known
                    relayCachedIdOnly[endpoint.id] = known
                        .mapNotNull { wire ->
                            if (wire.path.isBlank()) null else ebookFileId(wire.path)
                        }
                        .toSet()
                    currentMetaSignature = known.hashCode()
                    relayMetaSignatures[endpoint.id] = currentMetaSignature
                }
            }
        } else {
            relayCachedBooks.remove(endpoint.id)
            relayCachedIdOnly.remove(endpoint.id)
            relayMetaSignatures.remove(endpoint.id)
            relayMetaFetchedAt.remove(endpoint.id)
        }
        val metaChanged = currentMetaSignature != previousMetaSignature
        val cached = payloads[endpoint.id]
        if (versionResult.first && cached != null &&
            cached.payload.libraryUpdatedAt > 0L &&
            cached.payload.libraryUpdatedAt == versionResult.second
        ) {
            // 版本一致：只刷新在线状态和最后连接时间，meta 不发。
            val now = System.currentTimeMillis()
            val sameEndpoint = cached.host == endpoint.host && cached.port == endpoint.port
            val wasOnline = cached.online && sameEndpoint
            val updated = cached.copy(
                deviceName = endpoint.name,
                host = endpoint.host,
                port = endpoint.port,
                online = true,
                relay = isRelay,
                lastSeenAt = now,
            )
            payloads[endpoint.id] = updated
            offlineStrikes.remove(endpoint.id)
            // lastSeen 每 15 秒写一次盘没必要；一小时落一次足够判断 7 天过期。
            // 注意要和“上次落盘时间”比，而不是内存里刚刷新过的 lastSeenAt。
            if (!sameEndpoint || now - (lastSeenPersistedAt[endpoint.id] ?: 0L) > LAST_SEEN_SAVE_INTERVAL_MS) {
                RemoteLibraryDb.updateMeta(storeDir, updated)
                lastSeenPersistedAt[endpoint.id] = now
            }
            if (!wasOnline || cached.relay != isRelay || availabilityChanged || metaChanged) rebuildLibraries()
            // 可用集合变了 = 需要重新补一次封面（已补过的会按文件是否存在跳过）。
            if (availabilityChanged) artPrefetched.remove(endpoint.id)
            // 端点变了 = 封面 URL 变了；本进程还没补过封面也补一次。
            if (!sameEndpoint || artPrefetched.add(endpoint.id)) schedulePrefetchArtwork(updated)
            return
        }

        val json = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("${endpoint.baseUrl}/library/all?t=${System.currentTimeMillis()}")
                    .header("X-Aurora-Device", "1")
                    .get()
                    .build()
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) r.body?.string() else null
                }
            }.getOrNull()
        }
        val wire = json?.let {
            runCatching { gson.fromJson(it, RemoteLibraryWire::class.java) }.getOrNull()
        }
        if (wire == null) {
            markOffline(endpoint.id)
            return
        }
        val now = System.currentTimeMillis()
        val fresh = RemoteLibrarySnapshot(
            deviceId = endpoint.id,
            deviceName = endpoint.name,
            host = endpoint.host,
            port = endpoint.port,
            fetchedAt = now,
            lastSeenAt = now,
            online = true,
            relay = isRelay,
            payload = wire.copy(deviceId = endpoint.id, deviceName = endpoint.name),
        )
        payloads[endpoint.id] = fresh
        offlineStrikes.remove(endpoint.id)
        persistPayload(fresh)
        rebuildLibraries()
        artPrefetched.add(endpoint.id)
        schedulePrefetchArtwork(fresh)
    }

    /**
     * 返回 (是否支持版本接口, 版本号)；网络失败返回 null。
     * 老版本设备没有 /library/version 时返回 (false, 0)，调用方走全量。
     */
    private suspend fun fetchVersion(device: CastDevice): Pair<Boolean, Long>? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${device.baseUrl}/library/version?t=${System.currentTimeMillis()}")
                .header("X-Aurora-Device", "1")
                .get()
                .build()
            // 探测必须短：中继代理内还会等一次链路往返，卡太久整轮同步都会被拖住。
            val probe = if (device.source == "relay") relayProbeClient else probeClient
            probe.newCall(req).execute().use { r ->
                if (r.code == 404) return@use false to 0L
                if (!r.isSuccessful) return@use null
                val body = r.body?.string() ?: return@use false to 0L
                val v = runCatching { gson.fromJson(body, RemoteLibraryVersion::class.java) }
                    .getOrNull()?.version ?: 0L
                if (v > 0L) true to v else false to 0L
            }
        }.getOrNull()
    }

    /**
     * 每台设备同时只跑一个封面预取任务。
     * 端点变化（局域网⇄中继）后旧的下载 URL 已经失效，取消旧任务并用新端点重来。
     */
    @Synchronized
    fun configureArtworkDownloads(enabled: Boolean) {
        RemoteArtCache.setEnabled(appContext, enabled)
        if (!enabled) {
            artPrefetchJobs.values.forEach { it.cancel() }
            artPrefetchJobs.clear()
        }
        artPrefetched.clear()
        musicProjections.clear()
        if (rebuildAllowed) rebuildLibraries()
        if (enabled) payloads.values.filter { it.online }.forEach { schedulePrefetchArtwork(it) }
    }

    @Synchronized
    private fun schedulePrefetchArtwork(snapshot: RemoteLibrarySnapshot) {
        if (!RemoteArtCache.enabled) return
        val endpointKey = "${snapshot.deviceId}|${snapshot.host}:${snapshot.port}"
        if (artPrefetchJobs[endpointKey]?.isActive == true) return
        artPrefetchJobs.keys
            .filter { it != endpointKey && it.startsWith("${snapshot.deviceId}|") }
            .forEach { key -> artPrefetchJobs.remove(key)?.cancel() }
        val job = scope.launch {
            val failed = prefetchArtwork(snapshot)
            musicProjections.remove(snapshot.deviceId)
            // 封面落盘后重建一次，artworkUrl 从远端 URL 换成 file://。
            rebuildLibraries()
            // 有图没拉下来就允许下一轮再试（已成功的会按文件是否存在跳过）。
            if (failed > 0) artPrefetched.remove(snapshot.deviceId)
        }
        artPrefetchJobs[endpointKey] = job
    }

    /**
     * 艺术家/专辑/图书/有声书封面一次性补到本地，之后 UI 直接用 file://。
     *
     * 缓存键是逻辑 key（deviceId + kind + key），与传输方式无关；URL 只用于本次下载。
     * UI 只在文件存在时把 artworkUrl 换成 file://，所以这张图必须尽早落盘，
     * 否则每次切换局域网/中继都会按新 URL 重新下载一遍。
     */
    private suspend fun prefetchArtwork(cached: RemoteLibrarySnapshot): Int {
        val base = "http://${cached.host}:${cached.port}"
        val cacheIds = relayCacheIds[cached.deviceId]
        val payload = if (cacheIds != null) filterWireForCache(cached.payload, cacheIds) else cached.payload
        val entries = LinkedHashSet<Pair<String, String>>()
        val seenArtwork = HashSet<String>()
        payload.music.forEach { track ->
            val group = artworkIdentity(track).ifBlank { artGroupKey(track) }
            if (track.hasArt && track.id.isNotBlank() && seenArtwork.add(group) && localArtwork(track) == null) {
                entries += songArtworkKey(track) to "$base/media/songart?id=${enc(track.mediaKey)}"
            }
        }
        payload.ebooks.filter { it.hasCover }.forEach {
            entries += "ebook|${it.path}" to "$base/media/cover?kind=ebook&key=${enc(it.path)}"
        }
        payload.audiobooks.filter { it.hasCover }.forEach {
            entries += "audiobook|${it.id}" to "$base/media/cover?kind=audiobook&key=${enc(it.id)}"
        }
        return RemoteArtCache.prefetch(appContext, cached.deviceId, entries)
    }

    private fun markOffline(deviceId: String) {
        // 链路已经不可达：中继缓存清单也随之失效，避免继续用旧清单展示不可播条目。
        relayCacheIds.remove(deviceId)
        relayCacheSignatures.remove(deviceId)
        relayCachedBooks.remove(deviceId)
        relayCachedIdOnly.remove(deviceId)
        relayMetaSignatures.remove(deviceId)
        relayMetaFetchedAt.remove(deviceId)
        val c = payloads[deviceId] ?: return
        val strikes = (offlineStrikes[deviceId] ?: 0) + 1
        offlineStrikes[deviceId] = strikes
        if (!c.online || strikes < OFFLINE_STRIKES) return
        payloads[deviceId] = c.copy(online = false)
        rebuildLibraries()
    }

    @Volatile var libraryCacheMaxAgeMs: Long = CACHE_TTL_MS

    /** 用户策略是否已经从设置里同步过来；同步前不要用内置默认值误删缓存。 */
    @Volatile private var libraryPolicyConfigured = false

    /** 按配置的过期周期删掉该设备的 meta 与封面缓存；计时以最后一次成功连接（lastSeenAt）为准。 */
    private fun pruneExpired() {
        if (!libraryPolicyConfigured) return
        val ttl = libraryCacheMaxAgeMs
        if (ttl <= 0L) return
        pruneWithPolicy(maxBytes = 0L, maxAgeMs = ttl)
    }

    fun pruneWithPolicy(maxBytes: Long, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()) {
        libraryCacheMaxAgeMs = maxAgeMs
        libraryPolicyConfigured = true
        var changed = false
        if (maxAgeMs > 0L) {
            val cutoff = nowMs - maxAgeMs
            val expired = payloads.values.filter {
                (it.lastSeenAt == 0L || it.lastSeenAt < cutoff) && !downloads.hasDownloads(it.deviceId)
            }
            if (expired.isNotEmpty()) {
                expired.forEach { evictDeviceCache(it.deviceId) }
                changed = true
            }
        }
        if (maxBytes > 0L) {
            val deviceSizes = payloads.values.map { snap ->
                val dbBytes = RemoteLibraryDb.file(storeDir, snap.deviceId).let { if (it.isFile) it.length() else 0L }
                val artBytes = RemoteArtCache.deviceBytes(appContext, snap.deviceId)
                Triple(snap, dbBytes + artBytes, snap.lastSeenAt)
            }
            var total = deviceSizes.sumOf { it.second }
            if (total > maxBytes) {
                for ((snap, size, _) in deviceSizes.sortedBy { it.third }) {
                    if (total <= maxBytes) break
                    if (downloads.hasDownloads(snap.deviceId)) continue
                    evictDeviceCache(snap.deviceId)
                    total -= size
                    changed = true
                }
            }
        }
        if (changed) {
            persistLanEndpoints()
            rebuildLibraries()
        }
    }

    fun clearLibraryCache() {
        val allIds = payloads.keys.toList()
        allIds.forEach { id ->
            if (!downloads.hasDownloads(id)) {
                evictDeviceCache(id)
            }
        }
        // 清理未关联到当前 payloads 的残留 .db / art / relay_cache
        runCatching {
            storeDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".db")) f.delete()
            }
        }
        RemoteArtCache.clearAll(appContext)
        musicProjections.clear()
        runCatching { File(appContext.filesDir, "relay_cache").deleteRecursively() }
        persistLanEndpoints()
        rebuildLibraries()
    }

    private fun evictDeviceCache(deviceId: String) {
        payloads.remove(deviceId)
        musicProjections.remove(deviceId)
        ebookExtras.remove(deviceId)
        offlineStrikes.remove(deviceId)
        lastSeenPersistedAt.remove(deviceId)
        lanEndpoints.remove(deviceId)
        relayCacheIds.remove(deviceId)
        relayCacheSignatures.remove(deviceId)
        relayCachedBooks.remove(deviceId)
        relayCachedIdOnly.remove(deviceId)
        relayMetaSignatures.remove(deviceId)
        relayMetaFetchedAt.remove(deviceId)
        RemoteLibraryDb.delete(storeDir, deviceId)
        RemoteArtCache.clearDevice(appContext, deviceId)
        RemoteMediaCache.removeEndpoint(deviceId)
    }

    @Synchronized
    private fun rebuildLibraries() {
        // 播放/预取用的虚拟 URL 需要知道每台设备当前该走哪个端点。
        applyEndpoints()
        // 中继/局域网图标：集合内容变化时才更新，StateFlow 会按相等性去重。
        _relayDevices.value = payloads.values
            .filter { it.relay }
            .map { it.deviceId }
            .toSet()
        val recsByDevice = downloads.records.value.groupBy { it.deviceId }
        val displayMerged = HashMap<String, RemoteDeviceLibrary>()
        val fullMerged = HashMap<String, RemoteDeviceLibrary>()
        payloads.values.forEach { cached ->
            val cacheIds = relayCacheIds[cached.deviceId]
            val cachedBookList = relayCachedBooks[cached.deviceId]
            val payload = when {
                // 中继给了缓存书目（含 id-only 降级条目）：NAS 离线时只看这一份。
                cachedBookList != null && cacheIds != null ->
                    filterWireForCache(cached.payload, cacheIds).copy(
                        ebooks = cachedBookList,
                        ebookRoots = emptyList(),
                    )
                cacheIds != null -> {
                    // 没有 meta 索引（旧 relay/拉取失败）：用客户端已知路径 ∩ 完整缓存合成。
                    val known = knownEbookWiresById(cached.deviceId)
                        .filterKeys { it in cacheIds }
                        .values
                        .toList()
                    filterWireForCache(cached.payload, cacheIds).copy(
                        ebooks = known,
                        ebookRoots = emptyList(),
                    )
                }
                else -> cached.payload
            }
            val baseUrl = "http://${cached.host}:${cached.port}"
            val cachedMusic = musicProjections[cached.deviceId]
            val music = if (cachedMusic != null && cachedMusic.tracks === cached.payload.music &&
                cachedMusic.baseUrl == baseUrl && cachedMusic.pathOrder == payload.musicPathOrder &&
                cachedMusic.cacheIds == cacheIds
            ) {
                cachedMusic.music
            } else {
                projectMusic(cached.deviceId, baseUrl, payload.music, payload.musicPathOrder).also {
                    musicProjections[cached.deviceId] =
                        CachedMusicProjection(cached.payload.music, baseUrl, payload.musicPathOrder, cacheIds, it)
                }
            }
            val base = RemoteDeviceLibrary(
                deviceId = cached.deviceId, deviceName = cached.deviceName, host = cached.host, port = cached.port,
                online = cached.online, fetchedAt = cached.fetchedAt,
                songs = music.songs, albums = music.albums, artists = music.artists,
                ebookRoots = payload.ebookRoots, ebooks = payload.ebooks, audiobooks = payload.audiobooks,
                videoRoots = payload.videoRoots, relay = cached.relay, cacheOnly = cacheIds != null,
            )
            // 快速扫描书库的“按需条目”全部来自 NAS 实时接口，NAS 离线时不能出现。
            val extras = if (cacheIds != null) emptyList() else ebookExtras[cached.deviceId]?.values.orEmpty()
            val baseWithExtras = if (extras.isEmpty()) {
                base
            } else {
                val byPath = LinkedHashMap<String, RemoteEbookWire>()
                base.ebooks.forEach { byPath[it.path] = it }
                extras.forEach { byPath[it.path] = it }
                base.copy(ebooks = byPath.values.toList())
            }
            val recs = recsByDevice[cached.deviceId].orEmpty()
            // 完整视图：始终保留上次同步的整份目录（NAS 离线时已经是裁剪后的“可取”集合）。
            val merged = mergeDownloaded(baseWithExtras, recs, includeBase = true)
            // NAS 离线时把电子书合并成单一「已缓存的书」，不再区分原书库。
            val full = if (cacheIds != null) mergedCachedEbookLibrary(merged) else merged
            fullMerged[cached.deviceId] = full
            // 常规展示：端点不可达时只留用户显式下载过的内容（冷启动远端页面除外）；
            // 中继可达但 NAS 离线时 base.online 仍为 true，展示的就是裁剪后的“可取”集合。
            displayMerged[cached.deviceId] = if (base.online) {
                full
            } else {
                mergeDownloaded(baseWithExtras, recs, includeBase = false)
            }
        }
        // 下载记录按设备补进资料库：远端没同步到/已删除/设备离线时，本地仍然展示这些条目。
        recsByDevice.forEach { (deviceId, recs) ->
            if (deviceId in fullMerged) return@forEach
            val base = RemoteDeviceLibrary(
                deviceId = deviceId,
                deviceName = downloads.deviceNameOf(deviceId) ?: "远程设备",
                host = "",
                port = 0,
                online = false,
                fetchedAt = 0L,
            )
            val merged = mergeDownloaded(base, recs, includeBase = false)
            displayMerged[deviceId] = merged
            fullMerged[deviceId] = merged
        }
        val out = displayMerged.values.sortedBy { it.deviceName.lowercase() }
        _cachedLibraries.value = fullMerged.values.sortedBy { it.deviceName.lowercase() }
        val old = _libraries.value
        if (old.size != out.size || old.zip(out).any { (before, after) ->
                before.deviceId != after.deviceId || before.songs !== after.songs
            }
        ) {
            val live = HashSet<String>()
            out.forEach { lib ->
                lib.songs.forEach { song ->
                    live.add(song.id)
                    songsById[song.id] = song
                }
            }
            songsById.keys.removeAll { it !in live && !it.startsWith("audiobook:remote:") }
            lastQueueSignature = ""
        }
        _libraries.value = out
        // 远程有声书在听列表：以设备快照为元信息，播放记录为进度
        rebuildAbookRecents()
    }

    /**
     * 把用户已下载的条目合并进设备资料库。
     * - [includeBase] 为 true 时保留远端元信息（离线时用于灰色展示），已下载的曲目换成 file://；
     * - [includeBase] 为 false 时只保留用户下载过的内容（常规离线展示）；
     * - 远端已消失的条目用下载快照补回；
     * - 电子书/有声书封面优先使用下载目录里的本地文件，设备离线也不会缺图。
     */
    private fun mergeDownloaded(
        base: RemoteDeviceLibrary,
        recs: List<RemoteDownloadRecord>,
        includeBase: Boolean,
    ): RemoteDeviceLibrary {
        val baseEbooks = if (includeBase) base.ebooks else emptyList()
        val baseRoots = if (includeBase) base.ebookRoots else emptyList()
        val baseAudiobooks = if (includeBase) base.audiobooks else emptyList()

        val downloadedAlbums = downloads.downloadedAlbums(base.deviceId)
        val downloadedArtistCovers = downloads.artistCovers(base.deviceId)
        val music = if (includeBase && downloadedAlbums.isEmpty() && downloadedArtistCovers.isEmpty()) {
            MusicProjection(base.songs, base.albums, base.artists)
        } else {
            val albumsById = LinkedHashMap<String, RemoteAlbumGroup>()
            if (includeBase) base.albums.forEach { albumsById[it.id] = it }
            downloadedAlbums.forEach { group ->
                val old = albumsById[group.id]
                albumsById[group.id] = if (old == null) group else old.copy(
                    songs = mergeSongs(old.songs, group.songs),
                    artworkUrl = old.artworkUrl.ifBlank { group.artworkUrl },
                )
            }
            val albums = albumsById.values.sortedBy { it.title.lowercase() }
            val songs = albums.flatMap { it.songs }
            val baseImages = if (includeBase) base.artists.associate { it.name to it.imageUrl } else emptyMap()
            MusicProjection(songs, albums, projectArtists(songs, downloadedArtistCovers, baseImages))
        }

        val ebooksByPath = LinkedHashMap<String, RemoteEbookWire>()
        baseEbooks.forEach { ebooksByPath[it.path] = it }
        downloads.downloadedEbooks(base.deviceId).forEach { ebooksByPath.putIfAbsent(it.path, it) }
        val ebooks = ebooksByPath.values.toList()

        val rootsByKey = LinkedHashMap<String, RemoteEbookRootWire>()
        baseRoots.forEach { rootsByKey[it.key] = it }
        downloads.downloadedEbookRoots(base.deviceId).forEach { rootsByKey.putIfAbsent(it.key, it) }
        // 远端根目录被删掉/改 key 时，给本地书一个能点进去的兜底根。
        ebooks.forEach { b ->
            val key = b.rootKey.ifBlank { "downloaded" }
            if (key !in rootsByKey) {
                rootsByKey[key] = RemoteEbookRootWire(
                    key = key,
                    rootPath = "",
                    displayName = "已下载",
                    shelf = false,
                    bookCount = ebooks.count { it.rootKey == b.rootKey },
                )
            }
        }

        val audiobooksById = LinkedHashMap<String, RemoteAudiobookWire>()
        baseAudiobooks.forEach { audiobooksById[it.id] = it }
        downloads.downloadedAudiobooks(base.deviceId).forEach { audiobooksById.putIfAbsent(it.id, it) }

        return base.copy(
            songs = music.songs,
            albums = music.albums,
            artists = music.artists,
            ebookRoots = rootsByKey.values.toList(),
            ebooks = ebooks,
            audiobooks = audiobooksById.values.toList(),
            hasDownloads = recs.isNotEmpty(),
        )
    }

    private fun mergeSongs(base: List<Song>, downloaded: List<Song>): List<Song> {
        val byId = downloaded.associateBy { it.id }
        val baseIds = base.map { it.id }.toSet()
        return base.map { s ->
            byId[s.id]?.let { d ->
                d.copy(
                    artist = d.artist.ifBlank { s.artist },
                    album = d.album.ifBlank { s.album },
                    albumId = d.albumId.ifBlank { s.albumId },
                    artworkUrl = d.artworkUrl.ifBlank { s.artworkUrl },
                    trackArtworkUrl = s.trackArtworkUrl,
                    artworkMd5 = s.artworkMd5,
                    artworkKey = s.artworkKey,
                    durationSec = d.durationSec.takeIf { it > 0 } ?: s.durationSec,
                    clipStartMs = if (d.clipStartMs == 0L && d.clipEndMs == 0L) s.clipStartMs else d.clipStartMs,
                    clipEndMs = if (d.clipStartMs == 0L && d.clipEndMs == 0L) s.clipEndMs else d.clipEndMs,
                )
            } ?: s
        } + downloaded.filter { it.id !in baseIds }
    }

    // ---- 曲名合成（与本地专辑同一套 lib-titlemerge 规则） ----

    data class AlbumDetail(val album: RemoteAlbumGroup, val rows: List<AlbumRow>)

    suspend fun albumDetail(lib: RemoteDeviceLibrary, album: RemoteAlbumGroup): AlbumDetail =
        withContext(Dispatchers.IO) {
            val key = album.id.removePrefix("remote-album:${lib.deviceId}:")
            val snapshot = payloads[lib.deviceId]
            // Cache-only and downloaded views may overlay or omit tracks from the stored snapshot.
            val scopedAlbum = if (!lib.cacheOnly && !lib.hasDownloads && snapshot?.fetchedAt == lib.fetchedAt) {
                val tracks = runCatching { RemoteLibraryDb.albumTracks(storeDir, lib.deviceId, key, lib.fetchedAt) }.getOrDefault(emptyList())
                projectAlbums(lib.deviceId, lib.baseUrl, tracks, snapshot.payload.musicPathOrder).singleOrNull()
                    ?.takeIf { it.id == album.id }
            } else null
            val selected = scopedAlbum ?: album
            AlbumDetail(selected, albumRowsFor(lib.deviceId, selected))
        }

    suspend fun albumRowsFor(deviceId: String, album: RemoteAlbumGroup): List<AlbumRow> {
        val key = album.id.removePrefix("remote-album:$deviceId:")
        return mapMergeRows(mergeRows(deviceId, key, album), album.songs)
    }

    suspend fun artistAlbums(lib: RemoteDeviceLibrary, artist: RemoteArtistGroup): List<RemoteAlbumGroup> =
        withContext(Dispatchers.IO) {
            val keys = if (!lib.cacheOnly && !lib.hasDownloads) {
                runCatching { RemoteLibraryDb.artistAlbumKeys(storeDir, lib.deviceId, artist.name, lib.fetchedAt) }.getOrDefault(emptyList())
            } else emptyList()
            val prefix = "remote-album:${lib.deviceId}:"
            if (keys.isNotEmpty()) {
                val ids = keys.mapTo(HashSet()) { prefix + it }
                lib.albums.filter { it.id in ids }
            } else {
                val trackIds = artist.songs.mapTo(HashSet()) { it.id }
                lib.albums.filter { album -> album.songs.any { it.id in trackIds } }
            }
        }

    private suspend fun mergeRows(deviceId: String, key: String, album: RemoteAlbumGroup): List<MergedRow>? {
        if (!album.mergeTitles) return null
        val previous = runCatching { RemoteLibraryDb.albumMerge(storeDir, deviceId, key) }.getOrNull()
        return albumMergeRows(previous, album.songs, MERGE_NOISE_MAX_DEFAULT) { updated ->
            runCatching { RemoteLibraryDb.saveAlbumMerge(storeDir, deviceId, key, previous, updated) }
        }
    }

    private fun albumForSong(songId: String): Pair<RemoteDeviceLibrary, RemoteAlbumGroup>? {
        if (!songId.startsWith("remote:")) return null
        val song = songsById[songId] ?: return null
        val device = songId.removePrefix("remote:").substringBeforeLast(':')
        val lib = _libraries.value.firstOrNull { it.deviceId == device } ?: return null
        val albumId = "remote-album:$device:" + remoteAlbumKey(song.albumId, song.artist, song.album)
        val album = lib.albums.firstOrNull { it.id == albumId && it.mergeTitles && it.songs.any { song -> song.id == songId } }
            ?: lib.albums.firstOrNull { it.mergeTitles && it.songs.any { song -> song.id == songId } }
            ?: return null
        return lib to album
    }

    suspend fun mergedTitleForSong(songId: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val (lib, album) = albumForSong(songId) ?: return@withContext null
        val key = album.id.removePrefix("remote-album:${lib.deviceId}:")
        libLookupMergedTitle(mergeRows(lib.deviceId, key, album), album.songs, songId)
    }

    suspend fun majorGroupForSong(songId: String): com.aurora.music.data.MajorGroup? = withContext(Dispatchers.IO) {
        val (lib, album) = albumForSong(songId) ?: return@withContext null
        val song = songsById[songId] ?: return@withContext null
        val key = album.id.removePrefix("remote-album:${lib.deviceId}:")
        com.aurora.music.data.findMajorGroup(mergeRows(lib.deviceId, key, album), album.songs, song)
    }

    // ---- 电子书 ----

    fun ebookEntries(): List<RemoteEbookEntry> =
        _libraries.value.flatMap { lib ->
            lib.ebooks.map { b ->
                val cached = _ebookRecents.value.firstOrNull { it.key == "${lib.deviceId}|${b.path}" }
                RemoteEbookEntry(
                    deviceId = lib.deviceId,
                    deviceName = lib.deviceName,
                    remotePath = b.path,
                    title = b.title,
                    author = b.author,
                    coverUrl = ebookCoverUrl(lib, b.path, b.hasCover),
                    size = b.size,
                    localPath = downloads.localEbookPath(lib.deviceId, b.path) ?: cached?.localPath.orEmpty(),
                    lastReadAt = cached?.lastReadAt ?: 0L,
                )
            }
        }

    fun ebookEntriesOf(deviceId: String): List<RemoteEbookEntry> =
        ebookEntries().filter { it.deviceId == deviceId }

    /** 在线设备的 baseUrl；离线或“仅云端缓存”（NAS 离线）返回 null。随机阅读/视频/搜索只能实时问 NAS。 */
    fun onlineBaseUrl(deviceId: String): String? =
        _libraries.value.firstOrNull { it.deviceId == deviceId && it.online && !it.cacheOnly }?.baseUrl

    /**
     * 随机阅读的候选池：与随机书库根目录展示的书一致（跳过默认书架）。
     * 冷启动恢复阅读器时 UI 还没有列表，靠它重新拼出完整池子。
     */
    fun ebookPoolPaths(deviceId: String, rootKey: String): List<String> {
        val libraries = _libraries.value.ifEmpty { cachedLibraries.value }
        val lib = libraries.firstOrNull { it.deviceId == deviceId } ?: return emptyList()
        val root = ebookRootsOf(lib).firstOrNull { it.key == rootKey } ?: return emptyList()
        if (root.shelf || root.key == "all") return emptyList()
        val base = root.rootPath.trimEnd('/')
        return lib.ebooks.asSequence()
            .filter { b ->
                when {
                    root.key == "all" -> true
                    b.rootKey == root.key -> true
                    b.rootKey.isBlank() && base.isNotBlank() ->
                        b.path == base || b.path.startsWith("$base/")
                    else -> false
                }
            }
            .map { it.path }
            .distinct()
            .toList()
    }

    fun ebookCoverUrl(lib: RemoteDeviceLibrary, path: String, hasCover: Boolean): String {
        downloads.ebookCover(lib.deviceId, path)?.let { return it }
        return if (!hasCover && !com.aurora.music.data.ebook.isEbookFile(path)) "" else RemoteArtCache.cachedOrRemote(
            appContext, lib.deviceId, "ebook|$path",
            "${lib.baseUrl}/media/cover?kind=ebook&key=${enc(path)}",
        )
    }

    fun audiobookCoverUrl(lib: RemoteDeviceLibrary, bookId: String, hasCover: Boolean): String {
        downloads.audiobookCover(lib.deviceId, bookId)?.let { return it }
        return if (!hasCover) "" else RemoteArtCache.cachedOrRemote(
            appContext, lib.deviceId, "audiobook|$bookId",
            "${lib.baseUrl}/media/cover?kind=audiobook&key=${enc(bookId)}",
        )
    }

    /** 老版本设备没有根目录元信息时兜底：按路径给出一个平铺根。 */
    fun ebookRootsOf(lib: RemoteDeviceLibrary): List<RemoteEbookRootWire> =
        lib.ebookRoots.ifEmpty {
            if (lib.ebooks.isEmpty()) emptyList()
            else listOf(
                RemoteEbookRootWire(
                    key = "all",
                    rootPath = "",
                    displayName = "电子书",
                    shelf = false,
                    bookCount = lib.ebooks.size,
                ),
            )
        }

    // ---- 快速扫描书库的按需解析 ----

    /**
     * 只对“真正被随机选到并展示”的书请求服务端解析元信息。
     * 服务端会缓存解析结果，客户端拿到一条就立刻刷新一条。
     */
    fun requestEbookDetails(deviceId: String, paths: List<String>) {
        if (paths.isEmpty() || deviceId in ebookDetailUnsupported) return
        // NAS 离线（只显示中继缓存）时扫描接口不可用；缓存条目本身已有元信息。
        if (relayCacheIds[deviceId] != null) return
        val snapshot = payloads[deviceId] ?: return
        if (!snapshot.online) return
        val pending = paths.distinct().filter { path -> "$deviceId|$path" !in ebookDetailRequested }
        if (pending.isEmpty()) return
        val baseUrl = "http://${snapshot.host}:${snapshot.port}"
        // 用户快速连点“重新随机”时，上一批可能还在解析；直接取消，避免请求堆积。
        ebookDetailJobs[deviceId]?.cancel()
        val job = scope.launch {
            val (details, unsupported) = fetchEbookDetails(baseUrl, pending)
            if (unsupported) {
                ebookDetailUnsupported += deviceId
                return@launch
            }
            if (details == null) return@launch
            ensureActive()
            var changed = false
            details.forEach { detail ->
                if (applyEbookDetail(deviceId, detail)) changed = true
                ebookDetailRequested += "$deviceId|${detail.path}"
            }
            if (changed) {
                rebuildLibraries()
            }
        }
        ebookDetailJobs[deviceId] = job
    }

    private suspend fun fetchEbookDetails(
        baseUrl: String,
        paths: List<String>,
    ): Pair<List<RemoteEbookDetail>?, Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val body = gson.toJson(mapOf("paths" to paths))
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url("$baseUrl/library/ebook/scan")
                .header("X-Aurora-Device", "1")
                .post(body)
                .build()
            client.newCall(req).execute().use { r ->
                if (r.code == 404 || r.code == 405) return@use null to true
                if (!r.isSuccessful) return@use null to false
                val text = r.body?.string() ?: return@use null to false
                val parsed = runCatching {
                    gson.fromJson(text, RemoteEbookScanResponse::class.java)
                }.getOrNull()
                parsed?.books to false
            }
        }.getOrDefault(null to false)
    }

    /** 只更新内存，由调用方在整批结束后统一重建/落盘，避免 20 次全量刷新。 */
    private fun applyEbookDetail(deviceId: String, detail: RemoteEbookDetail): Boolean {
        val cached = payloads[deviceId] ?: return false
        var changed = false
        val ebooks = cached.payload.ebooks.map { b ->
            if (b.path != detail.path) return@map b
            val title = detail.title.ifBlank { b.title }
            val author = detail.author.ifBlank { b.author }
            val hasCover = b.hasCover || detail.hasCover
            if (title == b.title && author == b.author && hasCover == b.hasCover && b.metaScanned) {
                b
            } else {
                changed = true
                b.copy(
                    title = title,
                    author = author,
                    hasCover = hasCover,
                    metaScanned = true,
                )
            }
        }
        if (changed) {
            payloads[deviceId] = cached.copy(payload = cached.payload.copy(ebooks = ebooks))
        }
        // ⚡ 快速扫描书库的书不在快照里：按需解析结果必须补进 extras，
        // 否则搜索结果/随机历史虽然拿到了 path，UI 仍然找不到对应条目。
        val existing = ebookExtras[deviceId]?.get(detail.path)
            ?: cached.payload.ebooks.firstOrNull { it.path == detail.path }
        val wire = RemoteEbookWire(
            path = detail.path,
            title = detail.title.ifBlank { existing?.title.orEmpty() },
            author = detail.author.ifBlank { existing?.author.orEmpty() },
            size = detail.size.takeIf { it > 0L } ?: existing?.size ?: 0L,
            hasCover = detail.hasCover || existing?.hasCover == true,
            metaScanned = true,
            rootKey = detail.rootKey.ifBlank { existing?.rootKey.orEmpty() },
        )
        if (existing != wire) {
            ebookExtras.getOrPut(deviceId) { ConcurrentHashMap() }[detail.path] = wire
            changed = true
        }
        return changed
    }

    // ---- 快速扫描书库的按需列表 ----

    /** 把服务端返回的书合并进当前设备的“按需电子书”集合。 */
    private fun upsertEbookWires(deviceId: String, books: List<RemoteEbookWire>): Boolean {
        if (books.isEmpty()) return false
        val map = ebookExtras.getOrPut(deviceId) { ConcurrentHashMap() }
        var changed = false
        books.forEach { book ->
            if (book.path.isBlank()) return@forEach
            if (map[book.path] != book) {
                map[book.path] = book
                changed = true
            }
        }
        return changed
    }

    /** 从服务端随机取一批书（不进 /library/all 的大书库用）。 */
    suspend fun fetchRandomEbooks(
        deviceId: String,
        rootKey: String,
        count: Int,
    ): List<RemoteEbookWire>? = withContext(Dispatchers.IO) {
        val base = onlineBaseUrl(deviceId) ?: return@withContext null
        val url = "$base/library/ebook/random?rootKey=${enc(rootKey)}&count=$count"
        val text = runCatching {
            val req = Request.Builder().url(url).header("X-Aurora-Device", "1").get().build()
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            }
        }.getOrNull() ?: return@withContext null
        val books = runCatching {
            gson.fromJson(text, RemoteEbookListResponse::class.java)
        }.getOrNull()?.books.orEmpty()
        if (upsertEbookWires(deviceId, books)) rebuildLibraries()
        books
    }

    /** 服务端搜索：10 万本的快速扫描书库不再下载整表到手机。 */
    suspend fun searchEbooks(
        deviceId: String,
        rootKey: String,
        query: String,
        limit: Int = 100,
    ): List<RemoteEbookWire>? = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val base = onlineBaseUrl(deviceId) ?: return@withContext null
        val url = "$base/library/ebook/search?rootKey=${enc(rootKey)}" +
            "&q=${enc(q)}&limit=$limit"
        val text = runCatching {
            val req = Request.Builder().url(url).header("X-Aurora-Device", "1").get().build()
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            }
        }.getOrNull() ?: return@withContext null
        val books = runCatching {
            gson.fromJson(text, RemoteEbookListResponse::class.java)
        }.getOrNull()?.books.orEmpty()
        if (upsertEbookWires(deviceId, books)) rebuildLibraries()
        books
    }

    /**
     * 快速扫描书库的随机结果：第一次进入时向服务端要一批并落盘；
     * 已有结果只补元信息，保持用户上次看到的那批书不变。
     */
    suspend fun ensureRemoteEbookRandom(
        deviceId: String,
        rootKey: String,
        count: Int,
    ): RemoteEbookRandomState? {
        val key = "$deviceId|$rootKey"
        val existing = _ebookRandoms.value[key]
        if (existing != null && existing.paths.isNotEmpty()) {
            requestEbookDetails(deviceId, existing.paths)
            return existing
        }
        return rerollRemoteEbookRandom(deviceId, rootKey, count, pushHistory = false)
    }

    suspend fun rerollRemoteEbookRandom(
        deviceId: String,
        rootKey: String,
        count: Int,
        pushHistory: Boolean = true,
    ): RemoteEbookRandomState? {
        val key = "$deviceId|$rootKey"
        val existing = _ebookRandoms.value[key]
        val target = count.coerceIn(MIN_RANDOM_COUNT, MAX_RANDOM_COUNT)
        if (pushHistory && existing != null && existing.paths.isNotEmpty()) {
            pushRandomHistory(existing)
        }
        val books = fetchRandomEbooks(deviceId, rootKey, target) ?: return existing
        if (books.isEmpty()) return existing
        val state = RemoteEbookRandomState(
            deviceId = deviceId,
            rootKey = rootKey,
            paths = books.map { it.path },
            count = target,
            updatedAt = System.currentTimeMillis(),
        )
        _ebookRandoms.value = _ebookRandoms.value + (key to state)
        persistRandoms()
        rebuildLibraries()
        return state
    }

    // ---- 随机选书 ----

    fun ebookRandomState(deviceId: String, rootKey: String): RemoteEbookRandomState? =
        _ebookRandoms.value["$deviceId|$rootKey"]

    fun ebookRandomHistoryOf(deviceId: String, rootKey: String): List<RemoteEbookRandomHistory> =
        _ebookRandomHistory.value["$deviceId|$rootKey"].orEmpty()

    fun ebookRandomRecentsOf(
        deviceId: String,
        rootKey: String,
        limit: Int,
    ): List<RemoteEbookRandomRecent> =
        _ebookRandomRecents.value["$deviceId|$rootKey"].orEmpty()
            .sortedByDescending { it.lastReadAt }
            .take(limit.coerceAtLeast(1))

    fun removeRandomEbookRecent(deviceId: String, rootKey: String, path: String) {
        val key = "$deviceId|$rootKey"
        val remaining = _ebookRandomRecents.value[key].orEmpty().filterNot { it.path == path }
        _ebookRandomRecents.value = _ebookRandomRecents.value + (key to remaining)
        persistRandoms()
    }

    /** 随机书库内阅读只记在自己的最近阅读里，不污染电子书 Tab 的全局最近阅读。 */
    fun noteRandomEbookOpened(deviceId: String, rootKey: String, path: String) {
        val key = "$deviceId|$rootKey"
        val now = System.currentTimeMillis()
        val entry = RemoteEbookRandomRecent(
            deviceId = deviceId,
            rootKey = rootKey,
            path = path,
            lastReadAt = now,
        )
        val updated = (listOf(entry) + _ebookRandomRecents.value[key].orEmpty().filterNot { it.path == path })
            .take(MAX_RANDOM_RECENTS)
        _ebookRandomRecents.value = _ebookRandomRecents.value + (key to updated)
        persistRandoms()
    }

    /**
     * 首次进入随机书库时生成默认 20 本；之后只要用户没点“重新随机”，
     * 即使重新进入页面或 App 重启也沿用上次保存的列表。
     * 远端删掉的书会被悄悄剔除，并用同库其它书补齐，保持数量稳定。
     */
    fun ensureEbookRandom(
        deviceId: String,
        rootKey: String,
        pool: List<String>,
        defaultCount: Int = DEFAULT_RANDOM_COUNT,
    ): RemoteEbookRandomState {
        val key = "$deviceId|$rootKey"
        val existing = _ebookRandoms.value[key]
        if (existing == null) {
            val count = defaultCount.coerceIn(MIN_RANDOM_COUNT, MAX_RANDOM_COUNT)
            val picked = pool.shuffled().take(count.coerceAtMost(pool.size))
            val state = RemoteEbookRandomState(
                deviceId = deviceId,
                rootKey = rootKey,
                paths = picked,
                count = count,
                updatedAt = System.currentTimeMillis(),
            )
            _ebookRandoms.value = _ebookRandoms.value + (key to state)
            persistRandoms()
            return state
        }
        val poolSet = pool.toHashSet()
        val kept = existing.paths.filter { it in poolSet }
        val target = existing.count.coerceAtMost(pool.size)
        val extra = if (kept.size < target) {
            pool.filterNot { it in kept }.shuffled().take(target - kept.size)
        } else {
            emptyList()
        }
        val paths = kept + extra
        if (paths != existing.paths) {
            val updated = existing.copy(paths = paths)
            _ebookRandoms.value = _ebookRandoms.value + (key to updated)
            persistRandoms()
            return updated
        }
        return existing
    }

    fun rerollEbookRandom(
        deviceId: String,
        rootKey: String,
        pool: List<String>,
        count: Int? = null,
    ): RemoteEbookRandomState {
        val key = "$deviceId|$rootKey"
        val existing = _ebookRandoms.value[key]
        val target = (count ?: existing?.count ?: DEFAULT_RANDOM_COUNT)
            .coerceIn(MIN_RANDOM_COUNT, MAX_RANDOM_COUNT)
        if (existing != null && existing.paths.isNotEmpty()) {
            pushRandomHistory(existing)
        }
        val picked = pool.shuffled().take(target.coerceAtMost(pool.size))
        val state = RemoteEbookRandomState(
            deviceId = deviceId,
            rootKey = rootKey,
            paths = picked,
            count = target,
            updatedAt = System.currentTimeMillis(),
        )
        _ebookRandoms.value = _ebookRandoms.value + (key to state)
        persistRandoms()
        return state
    }

    /** 调整随机数量：保留已经看到的书，数量不够时从池子里补足。 */
    fun setEbookRandomCount(
        deviceId: String,
        rootKey: String,
        count: Int,
        pool: List<String>,
    ): RemoteEbookRandomState {
        val key = "$deviceId|$rootKey"
        val existing = _ebookRandoms.value[key]
        val target = count.coerceIn(MIN_RANDOM_COUNT, MAX_RANDOM_COUNT)
        val poolSet = pool.toHashSet()
        val kept = existing?.paths.orEmpty().filter { it in poolSet }.take(target)
        val extra = if (kept.size < target) {
            pool.filterNot { it in kept }.shuffled().take((target - kept.size).coerceAtMost(pool.size))
        } else {
            emptyList()
        }
        val state = RemoteEbookRandomState(
            deviceId = deviceId,
            rootKey = rootKey,
            paths = kept + extra,
            count = target,
            updatedAt = System.currentTimeMillis(),
        )
        _ebookRandoms.value = _ebookRandoms.value + (key to state)
        persistRandoms()
        return state
    }

    private fun pushRandomHistory(state: RemoteEbookRandomState) {
        val key = state.key
        val entry = RemoteEbookRandomHistory(
            deviceId = state.deviceId,
            rootKey = state.rootKey,
            paths = state.paths,
            count = state.count,
            createdAt = state.updatedAt,
        )
        val list = (listOf(entry) + _ebookRandomHistory.value[key].orEmpty())
            .take(MAX_RANDOM_HISTORY)
        _ebookRandomHistory.value = _ebookRandomHistory.value + (key to list)
    }

    fun ebookCacheFile(entry: RemoteEbookEntry): File =
        File(File(ebookDir, safeId(entry.deviceId)), sha1(entry.remotePath) + "." + remoteEbookExt(entry))

    suspend fun openEbook(entry: RemoteEbookEntry, recordRecent: Boolean = true): File? = withContext(Dispatchers.IO) {
        // 用户显式下载过：直接打开本地副本，设备离线也能读。
        val downloaded = downloads.localEbookPath(entry.deviceId, entry.remotePath)
        if (downloaded != null) {
            val f = File(downloaded)
            val now = System.currentTimeMillis()
            if (recordRecent) {
                val updated = (listOf(
                    entry.copy(
                        localPath = f.absolutePath,
                        deviceName = entry.deviceName,
                        lastReadAt = now,
                    ),
                ) + _ebookRecents.value.filterNot { it.key == entry.key })
                    .sortedByDescending { it.lastReadAt }
                setEbookRecents(updated)
            }
            return@withContext f.also { file ->
                maybeBackfillCachedMeta(entry, file)
            }
        }
        val lib = _libraries.value.firstOrNull { it.deviceId == entry.deviceId }
            ?: return@withContext null
        val dest = ebookCacheFile(entry)
        val dir = requireNotNull(dest.parentFile).apply { mkdirs() }
        val name = dest.name
        val openKey = ebookOpenKey(entry.deviceId, entry.remotePath)
        if (dest.isFile && dest.length() > 0) setOpenProgress(openKey, 1f)
        if (!(dest.isFile && dest.length() > 0)) {
            setOpenProgress(openKey, 0f)
            val tmp = File(dir, "$name.part")
            val ok = runCatching {
                val req = Request.Builder()
                    .url("${lib.baseUrl}/media/ebook?path=${enc(entry.remotePath)}")
                    .get()
                    .build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@use false
                    val body = r.body ?: return@use false
                    val total = body.contentLength()
                    var read = 0L
                    val buffer = ByteArray(64 * 1024)
                    tmp.outputStream().use { out ->
                        body.byteStream().use { input ->
                            while (true) {
                                val count = input.read(buffer)
                                if (count <= 0) break
                                out.write(buffer, 0, count)
                                read += count
                                if (total > 0L) {
                                    setOpenProgress(openKey, (read.toFloat() / total * 0.98f).coerceAtMost(0.98f))
                                }
                            }
                        }
                    }
                    true
                }
            }.getOrDefault(false)
            if (!ok || !(tmp.isFile && tmp.length() > 0)) {
                clearOpenProgress(openKey)
                runCatching { tmp.delete() }
                return@withContext null
            }
            if (!tmp.renameTo(dest)) {
                runCatching { tmp.copyTo(dest, overwrite = true) }
                runCatching { tmp.delete() }
            }
            setOpenProgress(openKey, 1f)
        }
        val now = System.currentTimeMillis()
        if (recordRecent) {
            val updated = (listOf(
                entry.copy(
                    localPath = dest.absolutePath,
                    deviceName = lib.deviceName,
                    lastReadAt = now,
                ),
            ) + _ebookRecents.value.filterNot { it.key == entry.key })
                .sortedByDescending { it.lastReadAt }
            setEbookRecents(updated)
        }
        maybeBackfillCachedMeta(entry, dest)
        dest
    }

    /**
     * 降级状态下打开一本只有 file id 的缓存书后，把 EPUB 内解析出的书名/作者
     * 加密回填给中继，并立刻更新本地列表。
     */
    private suspend fun maybeBackfillCachedMeta(entry: RemoteEbookEntry, file: File) {
        val store = ebookStore ?: return
        val service = relay ?: return
        if (entry.remotePath.isBlank() || !service.supportsCacheMeta()) return
        val deviceId = entry.deviceId
        if (payloads[deviceId]?.relay != true) return
        val byId = entry.remotePath.startsWith("#")
        val fileId = if (byId) {
            entry.remotePath.substring(1)
        } else {
            RelayFileId.hex(RelayFileId.of("ebook", entry.remotePath))
        }
        val idOnly = relayCachedIdOnly[deviceId] ?: return
        if (!idOnly.contains(fileId)) return
        if (!metaBackfilled.add("$deviceId|$fileId")) return
        val parsed = runCatching {
            store.openBook(file.absolutePath, registerIfMissing = false)
        }.getOrNull()
        if (parsed == null || parsed.title.isBlank()) return
        if (byId) {
            service.uploadEbookMetaById(
                deviceId = deviceId,
                fileIdHex = fileId,
                title = parsed.title,
                author = parsed.author,
                size = file.length(),
                hasCover = false,
            )
        } else {
            service.uploadEbookMeta(
                deviceId = deviceId,
                path = entry.remotePath,
                title = parsed.title,
                author = parsed.author,
                size = entry.size,
                hasCover = entry.coverUrl.isNotBlank(),
            )
        }
        relayCachedBooks[deviceId] = relayCachedBooks[deviceId].orEmpty().map { wire ->
            if (wire.path == entry.remotePath) {
                wire.copy(title = parsed.title, author = parsed.author)
            } else {
                wire
            }
        }
        // 最近阅读里同一本书的标题也更新，避免回填后列表仍显示 file id。
        val recents = _ebookRecents.value.map {
            if (it.deviceId == deviceId && it.remotePath == entry.remotePath) {
                it.copy(title = parsed.title, author = parsed.author)
            } else {
                it
            }
        }
        if (recents != _ebookRecents.value) {
            _ebookRecents.value = recents
            persistRecents()
        }
        relayCachedIdOnly[deviceId] = idOnly - fileId
        relayMetaSignatures[deviceId] = relayCachedBooks[deviceId].orEmpty().hashCode()
        rebuildLibraries()
    }

    /** 随机书库“保存到默认书架”：只把文件流到临时文件，交给 EbookStore 收进本地书架。 */
    suspend fun fetchEbookFile(entry: RemoteEbookEntry): File? = withContext(Dispatchers.IO) {
        val lib = _libraries.value.firstOrNull { it.deviceId == entry.deviceId }
            ?: return@withContext null
        val ext = remoteEbookExt(entry)
        val tmp = File(
            appContext.cacheDir,
            "shelf_import_${System.currentTimeMillis()}_${sha1(entry.remotePath).take(8)}.$ext",
        )
        val ok = runCatching {
            val req = Request.Builder()
                .url("${lib.baseUrl}/media/ebook?path=${enc(entry.remotePath)}")
                .get()
                .build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use false
                val body = r.body ?: return@use false
                tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                true
            }
        }.getOrDefault(false)
        if (!ok || !(tmp.isFile && tmp.length() > 0)) {
            runCatching { tmp.delete() }
            return@withContext null
        }
        tmp
    }

    /** 用户调整“最近阅读数量”后立刻按新上限清缓存。 */
    fun trimEbookCache() {
        if (_ebookRecents.value.isNotEmpty()) setEbookRecents(_ebookRecents.value)
    }

    /** 按 TTL 和容量上限（LRU）清理远程临时打开的电子书文件。 */
    fun pruneRemoteEbooks(maxBytes: Long, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (maxBytes <= 0L && maxAgeMs <= 0L) return
        val files = ebookDir.walkTopDown().filter { it.isFile }.toList()
        val entries = files.map { com.aurora.music.data.CachePruner.Entry(it, it.length(), it.lastModified()) }
        com.aurora.music.data.CachePruner.pruneEntries(entries, maxBytes, maxAgeMs, nowMs)
        val remaining = _ebookRecents.value.filter { it.localPath.isBlank() || File(it.localPath).isFile }
        if (remaining.size != _ebookRecents.value.size) {
            _ebookRecents.value = remaining
            persistRecents()
        }
    }

    fun clearRemoteEbooks() {
        runCatching { ebookDir.deleteRecursively() }
        runCatching { randomStoreFile.delete() }
        _ebookRecents.value = emptyList()
        persistRecents()
    }

    /** 阅读页打开远程书后把进度时间往前推（最近阅读排序）。 */
    fun touchEbook(entryKey: String) {
        val now = System.currentTimeMillis()
        val updated = _ebookRecents.value.map {
            if (it.key == entryKey) it.copy(lastReadAt = now) else it
        }.sortedByDescending { it.lastReadAt }
        setEbookRecents(updated)
    }

    private fun setEbookRecents(list: List<RemoteEbookEntry>) {
        val limit = runCatching { ebookRecentLimit() }.getOrDefault(20).coerceIn(1, 50)
        val kept = list.sortedByDescending { it.lastReadAt }.take(limit)
        val dropped = list.filterNot { e -> kept.any { it.key == e.key } }
        dropped.forEach { e -> if (e.localPath.isNotBlank()) runCatching { File(e.localPath).delete() } }
        // 目录里不属于保留条目的残余文件也清掉
        val keepPaths = kept.map { it.localPath }.filter { it.isNotBlank() }.toSet()
        runCatching {
            ebookDir.walkTopDown().filter { it.isFile && it.absolutePath !in keepPaths }.forEach {
                if (it.name.endsWith(".part")) runCatching { it.delete() }
            }
        }
        _ebookRecents.value = kept
        persistRecents()
    }

    // ---- 有声书 ----

    fun remoteAudiobooks(): List<RemoteAudiobookEntry> =
        _libraries.value.flatMap { lib ->
            lib.audiobooks.map { b ->
                val play = _abookPlays.value["${lib.deviceId}|${b.id}"]
                RemoteAudiobookEntry(
                    deviceId = lib.deviceId,
                    deviceName = lib.deviceName,
                    bookId = b.id,
                    title = b.title,
                    coverUrl = audiobookCoverUrl(lib, b.id, b.hasCover),
                    chapters = b.chapters,
                    currentIndex = play?.index ?: 0,
                    positionMs = play?.positionMs ?: 0L,
                    lastPlayedAt = play?.lastPlayedAt ?: 0L,
                )
            }
        }

    fun abookRecents(limit: Int = 5): List<RemoteAudiobookEntry> =
        remoteAudiobooks().filter { it.lastPlayedAt > 0 }
            .sortedByDescending { it.lastPlayedAt }
            .take(limit)

    /** 播放页用：按 PlayerViewModel 的 abookId 反查远程书（本地书返回 null）。 */
    fun remoteAudiobookForPlayId(playId: String?): RemoteAudiobookEntry? {
        if (playId.isNullOrBlank() || !playId.startsWith("remote:")) return null
        return remoteAudiobooks().firstOrNull { abookPlayId(it) == playId }
    }

    /** 把远程有声书组装成播放队列；章节 id 带 audiobook: 前缀，复用现有听书管道。 */
    fun songsForAudiobook(entry: RemoteAudiobookEntry): List<Song> {
        val lib = _libraries.value.firstOrNull { it.deviceId == entry.deviceId } ?: return emptyList()
        return entry.chapters.mapIndexed { i, c ->
            val id = remoteAudiobookSongId(entry.deviceId, entry.bookId, i)
            val localChapter = downloads.localChapterPath(entry.deviceId, c.path)
            val song = Song(
                id = id,
                title = c.title.ifBlank { c.path.substringAfterLast('/').substringBeforeLast('.') },
                artist = entry.displayTitle,
                album = entry.displayTitle,
                artworkUrl = entry.coverUrl,
                durationSec = c.durationSec,
                streamUrl = localChapter?.let { Uri.fromFile(File(it)).toString() }
                    ?: RemoteUrls.audiobook(entry.deviceId, c.path),
                suffix = c.path.substringAfterLast('.', ""),
                path = localChapter.orEmpty(),
                accent = accentFor(c.path),
                trackNumber = c.trackNumber,
                clipStartMs = c.startMs,
                clipEndMs = c.endMs,
                // 离线时只有已下载/已缓存的章节可点；其余 UI 会按 available=false 显示灰色。
                available = localChapter != null ||
                    (lib.online && !lib.cacheOnly) ||
                    chapterCached(entry.deviceId, c.path) ||
                    relayCached(entry.deviceId, "audiobook", c.path),
            )
            songsById[id] = song
            song
        }
    }

    /**
     * 播放页/横屏气泡用的书模型：章节 [AudiobookChapter.path] 优先换成已下载到本机的文件。
     *
     * 字幕、翻译和 PCM 切片都直接拿 `chapter.path` 交给 MediaExtractor 打开，不会走
     * 播放器的 URI 解析；如果这里仍用远端设备的绝对路径，即使整本已经通过局域网互传
     * 下载到本机，字幕也会以「无法读取章节音频」失败。未下载的章节保留远端路径，
     * UI 会按 `File(path).isFile` 判断并提示先下载。
     */
    fun audiobookForPlayer(entry: RemoteAudiobookEntry): AudiobookBook {
        val chapters = entry.chapters.map { c ->
            AudiobookChapter(
                path = downloads.localChapterPath(entry.deviceId, c.path) ?: c.path,
                title = c.title,
                trackNumber = c.trackNumber,
                durationSec = c.durationSec,
                size = c.size,
                startMs = c.startMs,
                endMs = c.endMs,
            )
        }
        val current = chapters.getOrNull(entry.currentIndex)
        return AudiobookBook(
            id = abookPlayId(entry),
            title = entry.displayTitle,
            rootId = -1L,
            chapters = chapters,
            coverPath = entry.coverUrl,
            currentPath = current?.path.orEmpty(),
            currentStartMs = current?.startMs ?: 0L,
            positionMs = entry.positionMs,
            lastPlayedAt = entry.lastPlayedAt,
        )
    }

    fun noteAudiobookPlaying(entry: RemoteAudiobookEntry, index: Int, positionMs: Long) {
        val key = "${entry.deviceId}|${entry.bookId}"
        val updated = _abookPlays.value.toMutableMap()
        updated[key] = RemoteAbookPlay(
            deviceId = entry.deviceId,
            bookId = entry.bookId,
            index = index.coerceAtLeast(0),
            positionMs = positionMs.coerceAtLeast(0L),
            lastPlayedAt = System.currentTimeMillis(),
        )
        _abookPlays.value = updated.entries.sortedByDescending { it.value.lastPlayedAt }
            .take(5).associate { it.key to it.value }
        persistRecents()
        rebuildAbookRecents()
    }

    fun chapterCached(deviceId: String, path: String): Boolean {
        if (downloads.localChapterPath(deviceId, path) != null) return true
        return RemoteMediaCache.isCached(RemoteUrls.audiobook(deviceId, path))
    }

    /**
     * 该文件是否在中继的**完整缓存**里。只在 NAS 离线（只显示云端缓存）时有值；
     * 其他时候返回 false，因为此时所有资源本来就能取到。
     */
    fun relayCached(deviceId: String, kind: String, key: String): Boolean {
        val ids = relayCacheIds[deviceId] ?: return false
        return ids.contains(RelayFileId.hex(RelayFileId.of(kind, key)))
    }

    /** 兼容真实路径与 `#<fileId>` 伪路径的缓存判断（最近阅读过滤用）。 */
    fun relayCachedEbookPath(deviceId: String, path: String): Boolean {
        val ids = relayCacheIds[deviceId] ?: return false
        if (path.startsWith("#")) return ids.contains(path.substring(1))
        return ids.contains(ebookFileId(path))
    }

    private fun ebookFileId(path: String): String =
        RelayFileId.hex(RelayFileId.of("ebook", path))

    /** 选择本地解析器后缀：优先用中继 stat 的 mime，其次看路径扩展名。 */
    private fun remoteEbookExt(entry: RemoteEbookEntry): String {
        val mime = entry.mime.lowercase()
        when {
            mime.contains("epub") -> return "epub"
            mime.contains("mobi") -> return "mobi"
            mime.contains("amazon") || mime.contains("azw") -> return "azw3"
            mime.contains("pdf") -> return "pdf"
            mime.startsWith("text/") -> return "txt"
        }
        return entry.remotePath.substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("epub", "mobi", "azw", "azw3", "pdf", "txt") } ?: "epub"
    }

    /**
     * 用中继返回的缓存书目合成展示条目。
     * - 有 meta（书名/路径）：直接显示；
     * - 没有 meta：若客户端通过快照/历史/下载知道路径，就正常显示并可打开；
     * - 完全不知道路径：只显示 file id（[RemoteEbookWire.idOnly]），不可打开。
     */
    private fun buildCachedBookWires(
        deviceId: String,
        metas: List<CachedBookMeta>,
    ): CachedBookBuild {
        val known = knownEbookWiresById(deviceId)
        val cacheIds = relayCacheIds[deviceId].orEmpty()
        val seen = HashSet<String>()
        val idOnly = HashSet<String>()
        val out = ArrayList<RemoteEbookWire>(metas.size)
        for (meta in metas) {
            if (!seen.add(meta.fileId)) continue
            val knownWire = known[meta.fileId]
            out += when {
                meta.hasMeta -> {
                    val title = meta.title.ifBlank { knownWire?.title.orEmpty() }
                    val author = meta.author.ifBlank { knownWire?.author.orEmpty() }
                    if (meta.path.isNotBlank()) {
                        RemoteEbookWire(
                            path = meta.path,
                            title = title,
                            author = author,
                            size = meta.size,
                            hasCover = meta.hasCover,
                            metaScanned = true,
                            mime = meta.mime,
                        )
                    } else {
                        RemoteEbookWire(
                            path = "#${meta.fileId}",
                            title = title.ifBlank { meta.fileId },
                            author = author.ifBlank { "缓存文件（缺少元数据）" },
                            size = meta.size,
                            hasCover = meta.hasCover,
                            metaScanned = true,
                            mime = meta.mime,
                            idOnly = true,
                        )
                    }
                }
                knownWire != null -> {
                    idOnly += meta.fileId
                    knownWire.copy(metaScanned = true, mime = meta.mime)
                }
                else -> {
                    idOnly += meta.fileId
                    RemoteEbookWire(
                        path = "#${meta.fileId}",
                        title = meta.fileId,
                        author = "缓存文件（缺少元数据）",
                        metaScanned = true,
                        mime = meta.mime,
                        idOnly = true,
                    )
                }
            }
        }
        // 快照/历史里已知、且确实完整缓存，但 relay 没在 meta 索引里返回的书
        // （mime 不被识别或旧 host）：仍然显示，并允许打开后回填 meta。
        known.forEach { (id, wire) ->
            if (id in cacheIds && seen.add(id)) {
                idOnly += id
                out += wire.copy(metaScanned = true)
            }
        }
        return CachedBookBuild(
            wires = out.sortedWith(
                compareBy<RemoteEbookWire> { it.idOnly }.thenBy { it.title.lowercase() },
            ),
            idOnly = idOnly,
        )
    }

    private data class CachedBookBuild(
        val wires: List<RemoteEbookWire>,
        val idOnly: Set<String>,
    )

    /** 所有已知的电子书路径 → file id（用于把 id-only 缓存条目还原成可打开的书）。 */
    private fun knownEbookWiresById(deviceId: String): Map<String, RemoteEbookWire> {
        val out = LinkedHashMap<String, RemoteEbookWire>()
        fun add(wire: RemoteEbookWire) {
            if (wire.path.isBlank() || wire.path.startsWith("#")) return
            out.putIfAbsent(ebookFileId(wire.path), wire)
        }
        payloads[deviceId]?.payload?.ebooks?.forEach(::add)
        ebookExtras[deviceId]?.values?.forEach(::add)
        downloads.downloadedEbooks(deviceId).forEach(::add)
        _ebookRecents.value.filter { it.deviceId == deviceId }.forEach { entry ->
            add(
                RemoteEbookWire(
                    path = entry.remotePath,
                    title = entry.title,
                    author = entry.author,
                    size = entry.size,
                    hasCover = entry.coverUrl.isNotBlank(),
                    metaScanned = true,
                ),
            )
        }
        _ebookRandoms.value.values.filter { it.deviceId == deviceId }.forEach { state ->
            state.paths.forEach { add(RemoteEbookWire(path = it, metaScanned = true)) }
        }
        _ebookRandomHistory.value.values.flatten()
            .filter { it.deviceId == deviceId }
            .forEach { batch ->
                batch.paths.forEach { add(RemoteEbookWire(path = it, metaScanned = true)) }
            }
        _ebookRandomRecents.value.values.flatten()
            .filter { it.deviceId == deviceId }
            .forEach { add(RemoteEbookWire(path = it.path, metaScanned = true)) }
        return out
    }

    /** 把一台设备的电子书收敛成一个「已缓存的书」根目录（NAS 离线时）。 */
    private fun mergedCachedEbookLibrary(lib: RemoteDeviceLibrary): RemoteDeviceLibrary {
        val books = lib.ebooks.map { it.copy(rootKey = CACHED_EBOOK_ROOT_KEY) }
        return lib.copy(
            ebooks = books,
            ebookRoots = if (books.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    RemoteEbookRootWire(
                        key = CACHED_EBOOK_ROOT_KEY,
                        rootPath = "",
                        displayName = "已缓存的书",
                        bookCount = books.size,
                    ),
                )
            },
        )
    }

    fun isAudiobookSong(id: String): Boolean = id.startsWith("audiobook:remote:")

    /** 供 PlayerViewModel 用的书 id（与章节 Song.id 的前缀保持一致）。 */
    fun abookPlayId(entry: RemoteAudiobookEntry): String =
        "remote:${entry.deviceId}:" + Base64.encodeToString(
            entry.bookId.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP,
        )

    // ---- 播放缓存维护（由 AppContainer 监听 musicState 调用） ----

    @Volatile private var lastQueueSignature: String = ""

    fun onPlaybackQueue(queueIds: List<String>, index: Int, positionSec: Float) {
        if (queueIds.isEmpty()) return
        val sig = "$index|${queueIds.size}|${queueIds.getOrNull(index).orEmpty()}"
        if (sig == lastQueueSignature) return
        lastQueueSignature = sig
        val audiobook = queueIds.any { isAudiobookSong(it) }
        if (audiobook) {
            handleAudiobookCache(queueIds, index.coerceIn(0, queueIds.lastIndex), (positionSec * 1000).toLong())
        } else {
            handleMusicCache(queueIds, index.coerceIn(0, queueIds.lastIndex))
        }
    }

    @Volatile private var lastRemoteAbookSaveAt: Long = 0L

    /** 播放中定时落一次远程听书进度（切章/退出后“在听”能接着上次位置）。 */
    fun onPlaybackPosition(queueIds: List<String>, index: Int, positionSec: Float) {
        val id = queueIds.getOrNull(index) ?: return
        val parsed = parseAudiobookSongId(id) ?: return
        val now = System.currentTimeMillis()
        if (now - lastRemoteAbookSaveAt < 5_000L) return
        val entry = remoteAudiobooks().firstOrNull {
            it.deviceId == parsed.first && it.bookId == parsed.second
        } ?: return
        lastRemoteAbookSaveAt = now
        noteAudiobookPlaying(entry, parsed.third, (positionSec * 1000).toLong())
    }

    private fun handleMusicCache(queueIds: List<String>, index: Int) {
        val window = listOf(index - 1, index, index + 1)
            .filter { it in queueIds.indices }
            .mapNotNull { songsById[queueIds[it]] }
            .filter { RemoteUrls.isRemoteStream(it.streamUrl) }
        val urls = window.map { it.streamUrl }.distinct()
        scope.launch {
            window.forEachIndexed { i, song ->
                // 章节曲目可能指向百 MB 大文件：跳过整文件后台预取，由播放器按需缓存区间；
                // 普通单曲保持当前与下一首抢先预取。
                if (i >= 1 && song.clipStartMs == 0L && song.clipEndMs == 0L) {
                    RemoteMediaCache.prefetch(song.streamUrl)
                }
            }
            RemoteMediaCache.retainMusic(urls)
        }
    }

    private fun handleAudiobookCache(queueIds: List<String>, index: Int, positionMs: Long) {
        // 记下当前书进度，供“在听”与三章缓存使用
        val currentId = queueIds.getOrNull(index) ?: return
        val currentSong = songsById[currentId] ?: return
        val parsed = parseAudiobookSongId(currentId) ?: return
        val entry = remoteAudiobooks().firstOrNull {
            it.deviceId == parsed.first && it.bookId == parsed.second
        }
        if (entry != null) noteAudiobookPlaying(entry, parsed.third, positionMs)

        val triple = listOf(index - 1, index, index + 1).filter { it in queueIds.indices }
            .mapNotNull { songsById[queueIds[it]] }
            .filter { RemoteUrls.isRemoteStream(it.streamUrl) }
        val retained = mutableSetOf<String>()
        triple.forEach { retained += it.streamUrl }
        // “在听”里每本书也保前/中/后三章
        abookRecents().forEach { e ->
            val songs = songsForAudiobook(e)
            val i = e.currentIndex.coerceIn(0, (songs.size - 1).coerceAtLeast(0))
            listOf(i - 1, i, i + 1).filter { it in songs.indices }.forEach { retained += songs[it].streamUrl }
        }
        scope.launch {
            triple.forEach { RemoteMediaCache.prefetch(it.streamUrl, audiobook = true) }
            // 最近书目的三章也后台预取（书小，串行即可）
            abookRecents().forEach { e ->
                val songs = songsForAudiobook(e)
                val i = e.currentIndex.coerceIn(0, (songs.size - 1).coerceAtLeast(0))
                listOf(i - 1, i, i + 1).filter { it in songs.indices }.forEach {
                    RemoteMediaCache.prefetch(songs[it].streamUrl, audiobook = true)
                }
            }
            RemoteMediaCache.retainAudiobooks(retained)
        }
    }

    // ---- 持久化 ----

    private fun lanEndpointOf(deviceId: String): Pair<String, Int>? = lanEndpoints[deviceId]

    /** 本机回环地址只可能是中继代理，不能当作局域网端点。 */
    private fun isLoopbackHost(host: String): Boolean =
        host == "127.0.0.1" || host == "localhost" || host == "::1" || host.startsWith("::ffff:127.")

    private fun rememberLanEndpoint(deviceId: String, host: String, port: Int) {
        if (deviceId.isBlank() || host.isBlank() || port <= 0) return
        if (isLoopbackHost(host) || host.startsWith("::")) return
        val previous = lanEndpoints.put(deviceId, host to port)
        if (previous != host to port) persistLanEndpoints()
    }

    private fun loadLanEndpoints() {
        runCatching {
            val type = object : TypeToken<Map<String, List<String>>>() {}.type
            val raw = gson.fromJson<Map<String, List<String>>>(
                prefs.getString("lan_endpoints", "{}"),
                type,
            ).orEmpty()
            raw.forEach { (deviceId, value) ->
                val host = value.getOrNull(0).orEmpty()
                val port = value.getOrNull(1)?.toIntOrNull() ?: 0
                if (deviceId.isNotBlank() && host.isNotBlank() && port > 0) {
                    lanEndpoints[deviceId] = host to port
                }
            }
        }
    }

    private fun persistLanEndpoints() {
        runCatching {
            val raw = lanEndpoints.mapValues { (_, value) -> listOf(value.first, value.second.toString()) }
            prefs.edit().putString("lan_endpoints", gson.toJson(raw)).apply()
        }
    }

    private fun loadCachedPayloads() {
        loadLanEndpoints()
        // 旧版本把整份资料库塞进一个大 JSON；启动时一次性迁到每设备一个 SQLite 文件，然后删掉 JSON。
        migrateLegacyJson()
        RemoteLibraryDb.readAll(storeDir).forEach { c ->
            if (c.deviceId.isNotBlank()) payloads[c.deviceId] = c
        }
        pruneExpired()
        // 播放/预取用的端点要立刻可用；昂贵的目录映射交给延后的 rebuildLibraries。
        applyEndpoints()
    }

    /** 播放/预取用的虚拟 URL 需要知道每台设备当前该走哪个端点。 */
    private fun applyEndpoints() {
        payloads.values.forEach { cached ->
            if (cached.host.isNotBlank() && cached.port > 0) {
                RemoteMediaCache.setEndpoint(cached.deviceId, "http://${cached.host}:${cached.port}")
            }
        }
    }

    private fun migrateLegacyJson() {
        storeDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            runCatching {
                val legacy = gson.fromJson(f.readText(), CachedPayload::class.java)
                if (legacy != null && legacy.deviceId.isNotBlank() &&
                    !RemoteLibraryDb.file(storeDir, legacy.deviceId).isFile
                ) {
                    RemoteLibraryDb.write(
                        storeDir,
                        RemoteLibrarySnapshot(
                            deviceId = legacy.deviceId,
                            deviceName = legacy.deviceName,
                            host = legacy.host,
                            port = legacy.port,
                            fetchedAt = legacy.fetchedAt,
                            lastSeenAt = legacy.lastSeenAt,
                            online = false,
                            payload = legacy.payload,
                        ),
                    )
                }
            }
            runCatching { f.delete() }
        }
    }

    private fun persistPayload(c: RemoteLibrarySnapshot) {
        if (runCatching { RemoteLibraryDb.write(storeDir, c) }.isSuccess) {
            lastSeenPersistedAt[c.deviceId] = c.lastSeenAt
        }
    }



    private fun loadRecents() {
        runCatching {
            val ebookType = object : TypeToken<List<RemoteEbookEntry>>() {}.type
            _ebookRecents.value = gson.fromJson<List<RemoteEbookEntry>>(
                prefs.getString("ebook_recents", "[]"), ebookType,
            ).orEmpty().sortedByDescending { it.lastReadAt }
        }
        runCatching {
            val playType = object : TypeToken<List<RemoteAbookPlay>>() {}.type
            val plays = gson.fromJson<List<RemoteAbookPlay>>(prefs.getString("abook_plays", "[]"), playType).orEmpty()
            _abookPlays.value = plays.associateBy { it.key }
        }
    }

    private fun loadRandomStore() {
        runCatching {
            val file = randomStoreFile
            if (!file.isFile) {
                // 兼容上一版存在 SharedPreferences 里的临时数据。
                migrateLegacyRandomStore()
                return
            }
            val store = gson.fromJson(file.readText(), RandomStoreFile::class.java) ?: return
            _ebookRandoms.value = store.states.orEmpty().associateBy { it.key }
            _ebookRandomHistory.value = store.history.orEmpty().groupBy { it.deviceId + "|" + it.rootKey }
            _ebookRandomRecents.value = store.recents.orEmpty().groupBy { it.deviceId + "|" + it.rootKey }
        }
    }

    private fun migrateLegacyRandomStore() {
        runCatching {
            val statesType = object : TypeToken<List<RemoteEbookRandomState>>() {}.type
            val states = gson.fromJson<List<RemoteEbookRandomState>>(
                prefs.getString("ebook_random_states", "[]"), statesType,
            ).orEmpty()
            val historyType = object : TypeToken<List<RemoteEbookRandomHistory>>() {}.type
            val history = gson.fromJson<List<RemoteEbookRandomHistory>>(
                prefs.getString("ebook_random_history", "[]"), historyType,
            ).orEmpty()
            if (states.isEmpty() && history.isEmpty()) return
            _ebookRandoms.value = states.associateBy { it.key }
            _ebookRandomHistory.value = history.groupBy { it.deviceId + "|" + it.rootKey }
            persistRandoms()
        }
    }

    private fun persistRecents() {
        runCatching {
            prefs.edit()
                .putString("ebook_recents", gson.toJson(_ebookRecents.value))
                .putString("abook_plays", gson.toJson(_abookPlays.value.values.toList()))
                .apply()
        }
    }

    private fun persistRandoms() {
        runCatching {
            val store = RandomStoreFile(
                states = _ebookRandoms.value.values.toList(),
                history = _ebookRandomHistory.value.values.flatten(),
                recents = _ebookRandomRecents.value.values.flatten(),
            )
            randomStoreFile.writeText(gson.toJson(store))
        }
    }

    private fun rebuildAbookRecents() {
        // 列表由 remoteAudiobooks() 动态拼装；这里只做状态通知（保留接口对称）
        val current = _abookPlays.value
        if (current.isEmpty()) return
        _libraries.value = _libraries.value.toList()
    }

    private fun parseAudiobookSongId(id: String): Triple<String, String, Int>? {
        // audiobook:remote:<deviceId>:<base64(bookId)>#<index>
        if (!id.startsWith("audiobook:remote:")) return null
        val rest = id.removePrefix("audiobook:remote:")
        val idx = rest.substringAfterLast('#', "").toIntOrNull() ?: return null
        val body = rest.substringBeforeLast('#')
        val sep = body.indexOf(':')
        if (sep <= 0) return null
        val deviceId = body.substring(0, sep)
        val bookB64 = body.substring(sep + 1)
        val bookId = runCatching {
            String(Base64.decode(bookB64, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return Triple(deviceId, bookId, idx)
    }

    // ---------------------------------------------------------------- 短视频

    /** 这台设备所有短视频根目录（快照里只有这一行信息）。 */
    fun videoRootsOf(deviceId: String): List<RemoteVideoRootWire> {
        val libraries = _libraries.value.ifEmpty { cachedLibraries.value }
        return libraries.firstOrNull { it.deviceId == deviceId }?.videoRoots.orEmpty()
    }

    /** 浏览视频根下的一个目录（`dir` 为空表示根目录）。 */
    suspend fun fetchVideoListing(
        deviceId: String,
        rootKey: String,
        dir: String,
    ): RemoteVideoListingWire? = withContext(Dispatchers.IO) {
        val base = onlineBaseUrl(deviceId) ?: return@withContext null
        val url = "$base/library/video/list?rootKey=${enc(rootKey)}&dir=${enc(dir)}"
        val text = runCatching {
            val req = Request.Builder().url(url).header("X-Aurora-Device", "1").get().build()
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            }
        }.getOrNull() ?: return@withContext null
        runCatching { gson.fromJson(text, RemoteVideoListingWire::class.java) }.getOrNull()
    }

    /** 某个目录（含子目录）的随机视频批次；返回 null 表示请求失败。 */
    suspend fun fetchRandomVideos(
        deviceId: String,
        rootKey: String,
        dir: String,
        count: Int,
    ): List<RemoteVideoWire>? = withContext(Dispatchers.IO) {
        val base = onlineBaseUrl(deviceId) ?: return@withContext null
        val url = "$base/library/video/random?rootKey=${enc(rootKey)}" +
            "&dir=${enc(dir)}&count=${count.coerceIn(1, 100)}"
        val text = runCatching {
            val req = Request.Builder().url(url).header("X-Aurora-Device", "1").get().build()
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            }
        }.getOrNull() ?: return@withContext null
        runCatching { gson.fromJson(text, RemoteVideoBatchWire::class.java) }
            .getOrNull()?.videos
    }

    /** 视频原始流地址；`transcode` 留给将来的服务端转码配置。 */
    fun videoStreamUrl(deviceId: String, path: String, transcode: String? = null): String? {
        val base = onlineBaseUrl(deviceId) ?: return null
        val suffix = if (transcode.isNullOrBlank()) "" else "&transcode=${enc(transcode)}"
        return "$base/media/video?path=${enc(path)}$suffix"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun safeId(s: String): String = sha1(s).take(20)

    private fun sha1(s: String): String = runCatching {
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(s.hashCode().toString())

    private fun remoteMusicSongId(deviceId: String, trackId: String): String =
        "remote:$deviceId:" + Base64.encodeToString(
            trackId.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP,
        )

    private fun remoteAudiobookSongId(deviceId: String, bookId: String, index: Int): String =
        "audiobook:remote:$deviceId:" + Base64.encodeToString(
            bookId.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP,
        ) + "#$index"

    private companion object {
        /** 资料库在线时的轮询间隔；换网会通过 networkChanges 立刻打断。 */
        const val SYNC_INTERVAL_MS = 15_000L

        /** 连续失败多少轮才把设备标记成离线（避免切换传输时闪一下离线）。 */
        const val OFFLINE_STRIKES = 2

        /** 换网后等链路就绪再探测，避免第一次探测必然失败。 */
        const val SETTLE_DELAY_MS = 700L

        /** 7 天没成功连上（版本探测也算）就清掉 meta 与封面缓存；每次成功连接都会刷新计时。 */
        const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000

        /** 在线心跳只每小时落一次 meta，避免每 15 秒重写整张曲目表。 */
        const val LAST_SEEN_SAVE_INTERVAL_MS = 60L * 60 * 1000

        /** 缓存书目最多每 5 分钟刷新一次（完整缓存集合变化时立即刷新）。 */
        const val META_REFRESH_MS = 5L * 60 * 1000

        const val DEFAULT_RANDOM_COUNT = 20
        const val MIN_RANDOM_COUNT = 5
        const val MAX_RANDOM_COUNT = 100
        const val MAX_RANDOM_HISTORY = 12
        const val MAX_RANDOM_RECENTS = 50
    }

    private data class CachedPayload(
        val deviceId: String = "",
        val deviceName: String = "",
        val host: String = "",
        val port: Int = 0,
        val fetchedAt: Long = 0L,
        val lastSeenAt: Long = 0L,
        val payload: RemoteLibraryWire = RemoteLibraryWire(),
        val online: Boolean = false,
        val relay: Boolean = false,
    )

    private fun projectMusic(sid: String, base: String, tracks: List<RemoteTrackWire>, pathOrder: Boolean): MusicProjection {
        val albums = projectAlbums(sid, base, tracks, pathOrder)
        val songs = albums.flatMap { it.songs }
        return MusicProjection(songs, albums, projectArtists(songs))
    }

    private fun projectArtists(
        songs: List<Song>,
        downloadedCovers: Map<String, String> = emptyMap(),
        baseImages: Map<String, String> = emptyMap(),
    ): List<RemoteArtistGroup> =
        songs.groupBy { remoteArtistName(it.artist) }.map { (name, tracks) ->
            RemoteArtistGroup(
                name = name,
                songs = tracks,
                imageUrl = downloadedCovers[name]?.takeIf { it.isNotBlank() }
                    ?: baseImages[name].orEmpty()
                        .ifBlank { tracks.firstOrNull { it.artworkUrl.isNotBlank() }?.artworkUrl.orEmpty() },
            )
        }.sortedBy { it.name.lowercase() }

    private fun localArtwork(track: RemoteTrackWire): String? = track.artMd5?.let {
        TrackArtworkCache.contentUriIfValid(appContext, it)
    }

    private fun artworkIdentity(track: RemoteTrackWire): String =
        track.artMd5.orEmpty().ifBlank { track.artKey.orEmpty() }

    private fun songArtworkKey(track: RemoteTrackWire): String = when {
        !track.artMd5.isNullOrBlank() -> "songart|${track.mediaKey}|${track.artMd5}"
        !track.artKey.isNullOrBlank() -> "songart|hash|${track.artKey}"
        else -> "songart|${track.mediaKey}"
    }

    private fun projectAlbums(
        sid: String, base: String, tracks: List<RemoteTrackWire>, pathOrder: Boolean,
    ): List<RemoteAlbumGroup> {
        val mergeById = HashMap<String, Boolean>()
        // 专辑封面用「该专辑第一首有封面的曲目」同一个文件：同一张专辑的所有曲目
        // 共享一个封面缓存键，切网后整张专辑都不用重新下载，预取也只需取一次。
        val artByGroup = HashMap<String, Pair<String, String?>>()
        val artByHash = HashMap<String, String>()
        tracks.forEach { track ->
            if (track.hasArt && track.id.isNotBlank()) {
                val groupKey = artGroupKey(track)
                val hash = artworkIdentity(track).takeIf { it.isNotBlank() }
                if (groupKey !in artByGroup || (hash != null && hash !in artByHash)) {
                    val url = "$base/media/songart?id=${URLEncoder.encode(track.mediaKey, "UTF-8")}"
                    val artwork = artByHash[hash] ?: localArtwork(track)
                        ?: RemoteArtCache.cachedOrRemote(appContext, sid, songArtworkKey(track), url)
                    artByGroup.putIfAbsent(groupKey, artwork to hash)
                    if (hash != null) artByHash.putIfAbsent(hash, artwork)
                }
            }
        }
        // path 只参与本地同款排序，构造完播放用 Song 后会清空，避免被当成真实文件路径。
        val rawSongs = tracks.filter { it.id.isNotBlank() }.map { t ->
            val id = "remote:$sid:" + Base64.encodeToString(
                t.id.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP,
            )
            mergeById[id] = t.mergeTitles
            val albumArtwork = artByGroup[artGroupKey(t)]
            Song(
                id = id,
                title = t.title.ifBlank { t.id },
                artist = t.artist,
                album = t.album,
                artworkUrl = albumArtwork?.first.orEmpty(),
                trackArtworkUrl = artByHash[artworkIdentity(t)].orEmpty(),
                artworkKey = artworkIdentity(t).ifBlank { albumArtwork?.second.orEmpty() },
                durationSec = t.durationSec,
                // 虚拟 URL：使用共享 mediaKey，同文件多章与局域网/中继切换共用一份缓存。
                streamUrl = RemoteUrls.music(sid, t.mediaKey),
                albumId = t.albumId,
                artistId = t.artistId,
                trackNumber = t.trackNumber,
                discNumber = t.discNumber,
                path = t.path,
                accent = accentFor(id),
                clipStartMs = t.startMs,
                clipEndMs = t.endMs,
            )
        }
        val comparator = albumTrackComparator(pathOrder)
        return rawSongs.groupBy { remoteAlbumKey(it.albumId, it.artist, it.album) }
            .map { (key, list) ->
                val ordered = list.sortedWith(comparator).map { it.copy(path = "") }
                RemoteAlbumGroup(
                    id = "remote-album:$sid:$key",
                    title = ordered.first().album.ifBlank { "未知专辑" },
                    artist = ordered.first().artist,
                    artworkUrl = ordered.firstOrNull { it.artworkUrl.isNotBlank() }?.artworkUrl.orEmpty(),
                    songs = ordered,
                    mergeTitles = ordered.all { mergeById[it.id] != false },
                )
            }
            .sortedBy { it.title.lowercase() }
    }
}

internal fun remoteAlbumKey(albumId: String, artist: String, album: String): String =
    albumId.ifBlank { "$artist|$album" }

internal fun artGroupKey(track: RemoteTrackWire): String =
    remoteAlbumKey(track.albumId, track.artist, track.album)

internal fun remoteArtistName(artist: String): String = artist.ifBlank { "未知艺人" }

/** NAS 离线时合并出来的虚拟电子书根目录。 */
private const val CACHED_EBOOK_ROOT_KEY = "cached"

/**
 * 按中继“完整缓存”清单裁剪资料库快照。
 *
 * NAS 离线时中继只能提供已完整缓存的文件；其余条目一旦展示就会在 stat/fragment
 * 阶段失败（503 / PENDING(host_online=0)）。这里直接把它们从 wire 里剔除，
 * 让 UI 永远只看到真正能取到的资源。
 */
internal fun filterWireForCache(wire: RemoteLibraryWire, ids: Set<String>): RemoteLibraryWire {
    fun has(kind: String, key: String): Boolean =
        key.isNotBlank() && ids.contains(RelayFileId.hex(RelayFileId.of(kind, key)))

    val music = wire.music.filter { has("music", it.mediaKey) }
    val ebooks = wire.ebooks.filter { has("ebook", it.path) }
    // 有声书：只要还有任一章节完整缓存就保留整本（章节索引不能变），
    // 未缓存章节由 songsForAudiobook 的 available 标灰。
    val audiobooks = wire.audiobooks.filter { book ->
        book.chapters.any { has("audiobook", it.path) }
    }
    val roots = wire.ebookRoots.mapNotNull { root ->
        // 快速扫描书库的目录/随机结果全靠 NAS 实时接口，离线时整类隐藏。
        if (root.fastScan) return@mapNotNull null
        val base = root.rootPath.trimEnd('/')
        val count = when {
            root.key == "all" -> ebooks.size
            root.shelf -> ebooks.count {
                it.rootKey == "shelf" || (it.rootKey.isBlank() && it.path.contains("/ebooks/shelf/"))
            }
            else -> ebooks.count { book ->
                book.rootKey == root.key ||
                    (book.rootKey.isBlank() && base.isNotBlank() &&
                        (book.path == base || book.path.startsWith("$base/")))
            }
        }
        if (count > 0) root.copy(bookCount = count) else null
    }
    return wire.copy(
        music = music,
        ebooks = ebooks,
        audiobooks = audiobooks,
        ebookRoots = roots,
        // 视频目录只有实时列表接口，快照里没有文件可判断，离线时不展示。
        videoRoots = emptyList(),
    )
}
