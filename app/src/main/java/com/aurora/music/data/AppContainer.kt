package com.aurora.music.data

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.room.Room
import com.aurora.music.data.db.FilesDb
import com.aurora.music.data.db.MediastoreDb
import com.aurora.music.model.Song
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// v0.6 gain-reduction meters (plan §36) + v0.8 driving boost meter, polled from the DSP each tick
data class DspMeters(
    val compGrDb: Float = 0f,
    val limGrDb: Float = 0f,
    val driveBoostDb: Float = 0f,
    val driveLookaheadActive: Boolean = false,
)

/**
 * 站内音乐 player 的真实播放状态（PlaybackService 推送）。
 * 双播时系统会话 player 会被换成 UnifiedPlayer 承载朗读，它的时间线/序号都是书的占位，
 * 音乐选项卡与阅读页音乐气泡必须看这一份，否则会把书的占位序号当成歌单序号。
 */
data class MusicPlaybackState(
    val mediaId: String = "",
    /** 音乐 player 时间线的 mediaId 全表（顺序即播放顺序；双播时 UI 队列以此为准）。 */
    val queueIds: List<String> = emptyList(),
    val title: String = "",
    val artist: String = "",
    val artUri: String = "",
    val index: Int = 0,
    val positionMs: Long = 0,
    val playing: Boolean = false,
    val shuffle: Boolean = false,
    /** androidx.media3.common.Player.REPEAT_MODE_* */
    val repeatMode: Int = 0,
)

// bitPerfect true only when samples reach output untouched float passthrough no dsp/mixing
data class SignalPath(
    val active: Boolean = false,
    val codec: String = "",
    val sampleRateHz: Int = 0,
    val bitDepth: Int = 0,
    val channels: Int = 0,
    val output: String = "",
    val bitPerfect: Boolean = false,
    val note: String = "",
)

// Classical fork (local-only): the on-device library is the only backend.
// There are no server sessions, no unified merge, no best-source rewriting.
class AppContainer(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsStore = SettingsStore(appContext)
    val playHistory = PlayHistoryStore(appContext)

    val queueStore = QueueStore(appContext)

    /** 页面现场：Tab/返回栈/滚动位置/展开项/播放页展开状态（冷启动恢复用）。 */
    val uiState = UiStateStore(appContext)

    val replayGainStore = ReplayGainStore(appContext)

    // 两套独立 SQLite 库，一源一库，物理隔离、永不串台。
    // 有显式迁移时保留快照，其他版本仍可通过深扫/重同步重建。
    private val filesDb: FilesDb = Room.databaseBuilder(appContext, FilesDb::class.java, "library_files.db")
        .addMigrations(FilesDb.MIGRATION_5_6)
        .fallbackToDestructiveMigration().build()
    private val mediastoreDb: MediastoreDb = Room.databaseBuilder(appContext, MediastoreDb::class.java, "library_mediastore.db")
        .addMigrations(MediastoreDb.MIGRATION_4_5)
        .fallbackToDestructiveMigration().build()

    fun exportLocalMusicDatabase(destination: android.net.Uri) {
        val fromFiles = librarySource.value == LibrarySource.FILE
        val database = if (fromFiles) filesDb else mediastoreDb
        musicRoots.ensureRootsLoaded()
        exportMusicLibrary(
            appContext, database.openHelper.readableDatabase, fromFiles, destination,
            musicRoots.roots.value, musicRoots.mergeNoiseMax.value,
        )
    }

    // MEDIASTORE 栈：DB 快照 → 内存；MediaStore 查询只在首次同步/手动重同步时发生
    val localLibrary = LocalLibrary(
        appContext,
        mediastoreDb.mediastoreDao(),
        gainProvider = { path -> replayGainStore.gainsFor(path) },
        mergeNoiseMaxProvider = { musicRoots.mergeNoiseMax.value },
    )
    val localStore = LocalStore(appContext)

    val tagEditor = TagEditor(appContext)

    // v0.3 local storage roots (plan §3-13): user-picked directories + scanner.
    // FILE 栈专属：roots 定义 + library_files.db 的内存映射，全程不碰 MediaStore。
    val volumeManager = StorageVolumeManager(appContext)
    val musicRoots = MusicRootsStore(appContext, filesDb.filesDao())
    // 后台扫描：断点暂存 + App 作用域编排 + 前台保活，切界面/切后台都不停
    val scanCheckpoints = ScanCheckpoints(appContext)
    val rootScanner = RootScanner(musicRoots, appContext, scanCheckpoints)
    val scanManager = LibraryScanManager(appContext, musicRoots, rootScanner, scanCheckpoints, scope)

    // 电子书栈：独立 Room 库 + 仓库 + 扫描器 + 阅读偏好
    private val ebookDb: com.aurora.music.data.ebook.EbookDb = Room.databaseBuilder(
        appContext, com.aurora.music.data.ebook.EbookDb::class.java, "ebook_library.db",
    ).addMigrations(
        com.aurora.music.data.ebook.EBOOK_DB_MIGRATION_3_4,
        com.aurora.music.data.ebook.EBOOK_DB_MIGRATION_4_5,
        com.aurora.music.data.ebook.EBOOK_DB_MIGRATION_5_6,
    )
        .fallbackToDestructiveMigration().build()
    val ebookStore = com.aurora.music.data.ebook.EbookStore(appContext, ebookDb.ebookDao())
    val ebookArchives = com.aurora.music.data.ebook.archive.EbookArchiveManager(appContext, ebookDb.ebookDao())
    val ebookScanner = com.aurora.music.data.ebook.EbookScanner(ebookStore, ebookDb.ebookDao(), ebookArchives)
    val ebookPrefs = com.aurora.music.data.ebook.EbookPrefs(appContext)

    /** 网页端投屏时静音本地音乐（声音从浏览器出）；PlaybackService 的 volBase 读这一份。 */
    val castMute = MutableStateFlow(false)

    /** 设备投屏：本机身份 + 局域网发现 + 接收端控制器（同一进程既是发射器也是接收器）。 */
    val castIdentity = com.aurora.music.data.cast.CastIdentity(appContext)
    val castReceiver = com.aurora.music.data.cast.CastReceiverController(appContext, castIdentity.id)

    /**
     * 网络代次：Wi‑Fi⇄蜂窝等默认网络变化时 +1。
     * 资料库同步与公网中继都监听它，换网后立刻重连/重新探测，而不是等 15 秒轮询。
     */
    val networkGeneration = MutableStateFlow(0L)

    val castDiscovery = com.aurora.music.data.cast.CastDiscovery(
        appContext,
        castIdentity,
        stateProvider = {
            if (castReceiver.state.value is com.aurora.music.data.cast.CastReceiveState.Idle) "idle" else "receiving"
        },
    )

    // 远程资料库：发现常驻（不再只在投屏选择页开），启动即开始同步别的设备元信息。
    // 远程音乐/有声书的边播边缓存也在这里初始化（播放器数据源共用同一个 SimpleCache）。
    // 远程音乐/有声书的边播边缓存。SimpleCache 建索引要读盘，放后台初始化。
    val remoteMediaCache = com.aurora.music.data.cast.RemoteMediaCache.also {
        scope.launch(Dispatchers.IO) { it.init(appContext) }
    }
    // 用户显式“下载”的远程条目：独立于边播边缓存，永不被播放窗口清理。
    val remoteDownloads = com.aurora.music.data.cast.RemoteDownloadManager(appContext)
    val audioShare = AudioShareManager(appContext, remoteDownloads)
    // 公网中继（PodRelay）：本机回环 HTTP 代理 + 加密分片解密；
    // 对外表现为同一台 NAS 的另一个端点，同步/播放/下载逻辑不区分传输方式。
    val relayService = com.aurora.music.data.relay.RelayService(
        appContext,
        networkChanges = networkGeneration,
    ).also { it.start() }

    val remoteLibrary = com.aurora.music.data.cast.RemoteLibraryManager(
        appContext,
        castDiscovery,
        ebookRecentLimit = { ebookPrefs.recentLimit.value },
        downloads = remoteDownloads,
        relay = relayService,
        networkChanges = networkGeneration,
        ebookStore = ebookStore,
    )

    /** 电子书分享：本地原文件 / 压缩书合成 EPUB / 云端书下载后分享。 */
    val ebookShare = com.aurora.music.data.ebook.EbookShareManager(
        appContext,
        ebookStore,
        ebookArchives,
        remoteLibrary,
        remoteDownloads,
    )

    /** 随机阅读：服务端保持 3 本随机书，客户端按章取正文（只读，不入本地书库）。 */
    val randomFeed = com.aurora.music.data.cast.RandomFeedManager(
        appContext,
        remoteLibrary,
        ebookStore,
        ebookArchives,
    )

    /** 全应用缓存管理（LRU + TTL + 手动清理）。 */
    val cacheManager = CacheManager(appContext, remoteLibrary, randomFeed)

    /**
     * Coil 磁盘缓存上限（字节）。
     * 启动时后台读一次缓存策略并缓存在这里，`newImageLoader()` 直接读，
     * 不再在主线程 `runBlocking` 等 DataStore 首次读盘。
     */
    @Volatile var imageDiskCacheEnabled = true
        private set
    @Volatile var imageCacheMaxBytes: Long = 256L * 1024L * 1024L

    /** 短视频：libVLC 内核 + 播放现场（旋转/切页都不丢状态）。 */
    val videoEngine = com.aurora.music.data.video.VideoEngine(appContext)
    val videoFeed = com.aurora.music.data.video.VideoFeedController(appContext, remoteLibrary)

    val ebookCast = com.aurora.music.data.ebook.EbookCastController(
        appContext,
        ebookPrefs,
        castIdentity,
        onWebAudioMuted = { castMute.value = it },
        onCastOffer = {
            castHub.onLocalPlaybackStarted()
            castReceiver.onOffer(it)
        },
        onCastStop = { castReceiver.onSenderStop() },
    )

    init {
        // 阅读进度调试日志开关（默认关）：设置页改完立即生效。
        scope.launch {
            ebookPrefs.debugLog.collect {
                com.aurora.music.data.ebook.EbookDebugLog.setEnabled(it)
            }
        }
        // 标题合并的“最大噪音标题长度”是全局设置：FILE 栈自己重算，MEDIASTORE 栈跟着重算。
        scope.launch {
            musicRoots.mergeNoiseMax.collect {
                runCatching { localLibrary.rebuildMerges() }
            }
        }
        // AirPlay 诊断日志开关（默认关）：实时计数器始终工作，日志/文件落盘由开关控制。
        com.aurora.music.data.cast.receiver.airplay.AirPlayDiagnostics.init(appContext)
        scope.launch {
            settingsStore.airPlayDebugLog.collect {
                com.aurora.music.data.cast.receiver.airplay.AirPlayDiagnostics.setLogEnabled(it)
            }
        }
        // 网页服务在 App 启动后才异步起来；端口就绪后注册 mDNS
        scope.launch {
            while (true) {
                ebookCast.serverPort()?.let { castDiscovery.advertise(it) }
                kotlinx.coroutines.delay(3_000)
            }
        }
        // 资料库同步需要持续发现：常驻浏览，投屏选择页开关不再影响它。
        castDiscovery.acquirePersistentBrowse()
        ebookCast.libraryProvider = com.aurora.music.data.cast.LocalLibraryHttpProvider(
            appContext,
            castIdentity,
            musicProvider = {
                if (_librarySource.value == LibrarySource.FILE) musicRoots.allSongs()
                else localLibrary.sharedSongsWithTrackArtwork()
            },
            musicPathOrderProvider = { _librarySource.value == LibrarySource.FILE },
            mergeEnabledProvider = { song ->
                if (_librarySource.value == LibrarySource.FILE) {
                    mergeEnabledFor(musicRoots.roots.value, listOf(song))
                } else true
            },
            ebookProvider = { ebookStore.allBooks.value },
            ebookRootsProvider = { ebookStore.roots.value },
            // 有声书栈字段在 init 之后才初始化，HTTP 线程极端情况下先到，这里兜底空列表。
            audiobookProvider = { runCatching { audiobookStore.books.value }.getOrDefault(emptyList()) },
            // 翻译同步对象同样晚于 provider 创建，真正取值发生在 HTTP 请求线程。
            translationProvider = { runCatching { translationLanSync }.getOrNull() },
            introProvider = { runCatching { introCacheSync }.getOrNull() },
        )
    }

    // 有声书栈：独立 Room 库 + 仓库 + 扫描器（书=根下直接子目录，章=书内音频文件）
    private val audiobookDb: com.aurora.music.data.audiobook.AudiobookDb = Room.databaseBuilder(
        appContext, com.aurora.music.data.audiobook.AudiobookDb::class.java, "audiobook_library.db",
    ).addMigrations(com.aurora.music.data.audiobook.AudiobookDb.MIGRATION_1_2)
        .fallbackToDestructiveMigration().build()
    val audiobookStore = com.aurora.music.data.audiobook.AudiobookStore(appContext, audiobookDb.audiobookDao())
    val audiobookScanner = com.aurora.music.data.audiobook.AudiobookScanner(audiobookStore, audiobookDb.audiobookDao())

    // 有声书离线字幕：ASR 权重下载器 + 字幕缓存（运行时随包，权重按需下）
    val asrModels = com.aurora.music.data.subtitle.AsrModelStore(appContext)
    val subtitleStore = com.aurora.music.data.subtitle.SubtitleStore(appContext)

    // 大模型目录（应用存储 / 安卓目录）与迁移。ASR、LLM 权重共用同一棵树。
    val modelStorage = com.aurora.music.data.ModelStorageManager(appContext)

    // 有声书多模态翻译：权重下载器留在主进程；LiteRT-LM 引擎在 :llm 服务进程里。
    val llmModels = com.aurora.music.data.llm.LlmModelStore(appContext)
    val llmClient = com.aurora.music.data.llm.service.LlmClient(appContext)

    // 生成模型 + 语音识别模型的统一管理门面（模型管理界面共用）。
    val localModels = com.aurora.music.data.llm.model.LocalModelManager(llmModels, asrModels)

    // AI 智能：OpenAI 兼容在线端点（设置页测试 / 拉模型列表 / 任务调用共用）。
    val onlineLlm = com.aurora.music.data.remote.LlmClient()

    // 曲库来源开关（默认 MEDIastore）。两个栈各自独立，切换 = 换 backend + 按源加载。
    private val _librarySource = MutableStateFlow(LibrarySource.MEDIastore)
    val librarySource: StateFlow<LibrarySource> = _librarySource.asStateFlow()

    fun setLibrarySource(v: LibrarySource) {
        scope.launch {
            settingsStore.setLibrarySource(v)
            // DataStore collect 回来后统一走 switchToSource，避免双写竞态
        }
    }

    @Volatile private var loadedSource: LibrarySource? = null
    private val sourceMutex = Mutex()

    private suspend fun switchToSource(v: LibrarySource) {
        sourceMutex.withLock {
            val changed = _librarySource.value != v
            if (changed) _librarySource.value = v
            backend = if (v == LibrarySource.FILE) fileBackend else mediaBackend
            // 同一个源已经加载过就不再重复全量重建
            // （启动预加载和 DataStore 首次 collect 会同时走到这里）
            if (!changed && loadedSource == v) return@withLock
            withContext(Dispatchers.IO) { loadActiveSource() }
            loadedSource = v
            // 首次加载由各 VM 的 init 自己读；只有真正切源才广播重查
            if (changed) _libraryReload.value++
        }
    }

    /**
     * 按源加载：只读各自 DB 进内存（秒开），再后台做存在性检查。
     * 深扫永不在这里发生（FILE 深扫只在加库/手动重扫；MEDIastore 全量只在 DB 为空时）。
     */
    private suspend fun loadActiveSource() {
        if (_librarySource.value == LibrarySource.FILE) {
            runCatching { musicRoots.loadFromDb() }
            scope.launch(Dispatchers.IO) {
                // 首屏稳定后再校验：目录树快照一致时只 stat 目录，不逐首 exists
                delay(5_000)
                val changed = runCatching { musicRoots.pruneMissingBySnapshot() }.getOrDefault(0)
                if (changed > 0) _libraryReload.value++
            }
        } else {
            runCatching { localLibrary.loadFromDb() }
            scope.launch(Dispatchers.IO) {
                // 同上：先让首屏渲染完，再做目录树校验
                delay(5_000)
                val changed = runCatching { localLibrary.pruneMissing() }.getOrDefault(0)
                if (changed > 0) _libraryReload.value++
            }
        }
    }

    val backupManager = BackupManager(
        appContext, ebookPrefs, settingsStore, localStore, playHistory,
        relayService.config, videoFeed, modelStorage, musicRoots, scanManager, ebookStore, audiobookStore,
    )

    val musicBrainz = com.aurora.music.data.remote.MusicBrainzClient()

    @Volatile private var acoustIdKeyValue: String = ""
    val acoustId = com.aurora.music.data.remote.AcoustIdClient(apiKeyProvider = { acoustIdKeyValue })

    val autoEq = AutoEqRepository(appContext)
    val autoEqController = AutoEqController(appContext, settingsStore, scope)

    private val localSession = Session(server = "On this device", username = "Local Library", salt = "", token = "local", type = ServerType.LOCAL)

    @Volatile private var activeSession: Session = localSession
    private val mediaBackend get(): MediaBackend = LocalBackend(localLibrary, localStore, activeSession)
    private val fileBackend get(): MediaBackend = FileBackend(musicRoots, localStore, activeSession)

    @Volatile
    var backend: MediaBackend = mediaBackend
        private set

    // 分析引擎看到的永远是当前 source 的可用歌单（消失文件不参与分析）
    private val activePool = object : SongPool {
        override val songs: List<Song>
            get() = if (_librarySource.value == LibrarySource.FILE) musicRoots.allSongs().filter { it.available } else localLibrary.songs.filter { it.available }
        override suspend fun ensureLoaded() {
            if (_librarySource.value == LibrarySource.FILE) musicRoots.ensureLoaded() else localLibrary.ensureLoaded()
        }
        override suspend fun refresh() {
            if (_librarySource.value == LibrarySource.FILE) musicRoots.refresh() else localLibrary.refresh()
        }
    }

    val replayGainScanner = ReplayGainScanner(activePool, replayGainStore)

    // server downloads are gone; DownloadManager keeps serving the on-device download index
    val downloadManager = DownloadManager(appContext)

    val sonicStore = SonicStore(appContext)
    val sonicEngine = SonicEngine(activePool, downloadManager, sonicStore)

    val artistInfoClient = com.aurora.music.data.remote.ArtistInfoClient()
    val artistInfoStore = ArtistInfoStore(appContext)

    internal val appleMusicIntroHistory = AppleMusicIntroHistory(appContext)
    val songIntroLog = SongIntroLogStore(appContext)
    val songIntroCache = SongIntroCacheDb(appContext)
    val translationLog = com.aurora.music.data.llm.TranslationLogStore(appContext)

    // 曲库元数据翻译：SQLite 原文→译文缓存 + 最近请求记录 + 懒翻译控制器。
    val songTranslationDb = com.aurora.music.data.llm.SongTranslationDb(appContext)
    val songTranslationLog = com.aurora.music.data.llm.SongTranslationLogStore(appContext)
    val songTranslation = com.aurora.music.data.llm.SongTranslationController(
        appContext,
        settingsStore,
        llmModels,
        llmClient,
        onlineLlm,
        songTranslationDb,
        songTranslationLog,
    )

    init {
        // 网页投屏只查翻译缓存，不因网页出现新曲目而触发 LLM 请求。
        ebookCast.attachSongTranslation(songTranslation)
    }

    // 局域网翻译缓存同步：发现同网段其他 nostalgiaPod 后，条目数不一致就整库拉取并合并。
    // 放在 songTranslation 之后，才能拿到当前目标语言和写库后的内存刷新入口。
    val translationLanSync = com.aurora.music.data.llm.TranslationLanSync(
        discovery = castDiscovery,
        db = songTranslationDb,
        controller = songTranslation,
        log = songTranslationLog,
        identity = castIdentity,
        settings = settingsStore,
        networkChanges = networkGeneration,
    )
    val songIntro = SongIntroController(
        context = appContext,
        store = settingsStore,
        log = songIntroLog,
        cache = songIntroCache,
        llmModels = llmModels,
        localLlm = llmClient,
        onlineLlm = onlineLlm,
    )

    // 局域网歌曲介绍缓存同步：发现同网段其他 nostalgiaPod 后，条目数不一致就整库拉取并合并。
    val introCacheSync = IntroCacheSync(
        discovery = castDiscovery,
        db = songIntroCache,
        identity = castIdentity,
        settings = settingsStore,
        networkChanges = networkGeneration,
    )

    /** 查某首歌在当前曲库合并表里的整组大作品信息（未合并返回 null）。 */
    suspend fun resolveMajorGroup(song: Song): MajorGroup? {
        if (song.id.isBlank()) return null
        if (song.id.startsWith("remote:")) {
            return remoteLibrary.majorGroupForSong(song.id)
        }
        return withContext(Dispatchers.IO) {
            val useFile = song.id.startsWith("file:")
            if (useFile) {
                val canonical = musicRoots.songsByIds(listOf(song.id))[song.id] ?: song
                val albumId = canonical.albumId.ifBlank {
                    if (canonical.album.isNotBlank()) fileAlbumKey(canonical.album) else ""
                }
                if (albumId.isBlank()) return@withContext null
                val tracks = musicRoots.browseAlbumSongs(albumId)
                if (tracks.isEmpty() || !mergeEnabledFor(musicRoots.roots.value, tracks)) null
                else findMajorGroupWithFallback(musicRoots.fileMerges.value[albumId], tracks, canonical)
            } else {
                val canonical = localLibrary.songsByIds(listOf(song.id))[song.id] ?: song
                val albumId = canonical.albumId.ifBlank {
                    if (canonical.album.isNotBlank()) fileAlbumKey(canonical.album) else ""
                }
                if (albumId.isBlank()) return@withContext null
                val tracks = localLibrary.browseAlbumSongs(albumId)
                if (tracks.isEmpty()) null
                else findMajorGroupWithFallback(localLibrary.albumMerges.value[albumId], tracks, canonical)
            }
        }
    }

    // 有声书会话态：VM 写当前书/增益，PlaybackService 读（音量乘子/混音焦点）
    val abookSession = com.aurora.music.data.audiobook.AudiobookSession()

    val isLocal: Boolean get() = true

    @Volatile private var hapticsEnabled = false
    private val vibrator: Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION") appContext.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }.getOrNull()

    fun haptic() {
        if (!hapticsEnabled) return
        val v = vibrator?.takeIf { it.hasVibrator() } ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            else @Suppress("DEPRECATION") v.vibrate(12)
        }
    }

    val audioSessionId: Int = runCatching {
        (appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).generateAudioSessionId()
    }.getOrDefault(0)

    val audioEffects = AudioEffectsController(audioSessionId, settingsStore, scope)

    // TTS：两个独立播放器（同 DSP 链，互不抢占）+ 统一 worker（合成/缓存/代际共用）。
    // 合成产物只留内存，播完即丢；介绍播报也走 DSP 链，不再直驱 AudioTrack。
    val ebookTtsPlayer = com.aurora.music.playback.EbookTtsPlayer(appContext, settingsStore, audioSessionId, duckable = true)
    val introTtsPlayer = com.aurora.music.playback.EbookTtsPlayer(appContext, settingsStore, audioSessionId)
    internal val siriHistory = com.aurora.music.data.siri.SiriHistory(appContext).also { history ->
        scope.launch {
            settingsStore.aiTaskPrefs(AiTaskId.SIRI).map { it.debugInfo }.distinctUntilChanged()
                .collect { history.setEnabled(it) }
        }
    }

    val ttsWorker = com.aurora.music.tts.TtsWorker(appContext, settingsStore, ebookTtsPlayer, introTtsPlayer)
    // 全局睡眠定时后台：电子书选项页与音乐页月亮气泡共用，进程活着就一直记着
    val sleepTimer: SleepTimerWorker = SleepTimerWorker().also {
        it.onFired = { pauseSideMediaForSleep() }
    }
    val ebookTts = com.aurora.music.data.ebook.EbookTtsController(appContext).also {
        it.prefs = ebookPrefs
        it.settings = settingsStore
        it.player = ebookTtsPlayer
        it.tts = ttsWorker
        it.store = ebookStore
        // 随机阅读不走本地进度库：TTS 每推进一个单位就在这里落一次 feed 恢复点。
        // 放在 App 作用域而不是阅读页，Activity 被销毁/重建也不会停止记录。
        it.onProgress = { p ->
            val resume = ebookPrefs.feedResume.value
            if (resume.path.isNotBlank() && resume.path == p.path) {
                ebookPrefs.saveFeedResume(
                    resume.copy(chapter = p.chapter, block = p.block, char = p.char, at = p.at),
                )
            }
        }
        it.sleep = sleepTimer
        sleepTimer.primaryActive = { runCatching { it.playing.value }.getOrDefault(false) }
        songIntro.tts = ttsWorker
        songIntro.majorGroupResolver = { song -> resolveMajorGroup(song) }
        songIntro.titleTranslator = { text -> songTranslation.peek(text) }
    }


    // 标准投屏接收（AirPlay）：状态、mDNS、RTSP、DSP 播放链都收在 Hub 里。
    // 应用一启动就监听，不依赖任何页面；镜像视频走 MediaCodec + Surface。
    private val castAudioChain = com.aurora.music.playback.DspAudioChain(
        appContext, settingsStore, audioSessionId, scope,
    )
    private val airPlayDeviceId: String = runCatching {
        val hex = castIdentity.id.replace("-", "").lowercase().padEnd(12, '0').take(12)
        hex.chunked(2).joinToString(":")
    }.getOrDefault("02:00:00:00:00:01")
    private val airPlayReceiver = com.aurora.music.data.cast.receiver.airplay.AirPlayReceiver(
        appContext,
        scope,
        castIdentity.name.ifBlank { "nostalgiaPod" },
        airPlayDeviceId,
        audioSessionId,
        onLookahead = { castAudioChain.setDrivingLiveLookahead(it) },
    ) { castAudioChain.createSink() }
    // 旧协议投屏也走同一套 DSP 链（原来是无效果的独立 ExoPlayer）。
    init {
        remoteDownloads.onArchiveDownloaded = { path, devId, sha256 ->
            ebookArchives.mountDownloadedShard(path, devId, sha256)
        }
        castReceiver.playerFactory = { castAudioChain.createPlayer() }
        // AirPlay 固定缓冲 / 重传 / PLC 参数：DataStore 是唯一真相源，实时同步到接收端。
        scope.launch {
            settingsStore.airPlayConfig.collect { config ->
                com.aurora.music.data.cast.receiver.airplay.AirPlayTuning.config = config
                airPlayReceiver.applyTuning()
            }
        }
    }
    val castHub = com.aurora.music.data.cast.receiver.CastReceiverHub(
        scope,
        airPlayReceiver,
        onTakeover = { onCastTakeover() },
    )

    /**
     * 投屏接收的「正在播放」统一入口：悬浮窗、耳机/媒体键都经这里读状态、发控制，
     * 不再让每个入口各自判断 Pod/AirPlay。
     */
    val receiveNowPlaying = com.aurora.music.data.cast.ReceiveNowPlayingController(castReceiver, castHub)

    init {
        songIntro.castHistory = AppleMusicIntroHistory(appContext, "cast_intro_history.json")
        songIntro.currentCast = receiveNowPlaying::snapshot
        songIntro.setCastDuck = { received, ducked ->
            when (received.source) {
                com.aurora.music.data.cast.ReceiveSource.POD -> castReceiver.setIntroDuck(ducked)
                com.aurora.music.data.cast.ReceiveSource.AIRPLAY -> castHub.setIntroDuck(ducked)
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            combine(
                castReceiver.state,
                castHub.state,
                songIntro.state.map { it.mode }.distinctUntilChanged(),
            ) { _, _, mode -> receiveNowPlaying.snapshot() to mode }
                .distinctUntilChanged { old, new ->
                    old.second == new.second &&
                        (old.first == null) == (new.first == null) &&
                        old.first?.isPlaying == new.first?.isPlaying &&
                        with(songIntro) { old.first?.introTrack() == new.first?.introTrack() }
                }
                .collect { (received, _) -> songIntro.onCastPlaybackChanged(received) }
        }
    }

    /**
     * 标准投屏开始：只结束旧的 Pod 接收，避免两路投屏互相顶。
     * 本机音乐由 NeoUnifiedPlayer 的投屏通道接管（暂停但保留断点）；
     * 电子书听书不受影响，继续朗读。
     */
    fun onCastTakeover() {
        runCatching { castReceiver.stop(sendStop = true) }
    }

    /**
     * 睡眠定时到点：暂停听书之外的媒体（站内音乐 + 站外系统媒体）。
     * 听书由 EbookTtsController 读完当前再停，不在这里动。幂等多调无害。
     */
    fun pauseSideMediaForSleep() {
        scope.launch(Dispatchers.IO) {
            // 站外先发一轮：若此时站外会话正活跃可直接命中
            runCatching { dispatchExternalPause() }
            // 站内音乐：经统一服务只停音乐一路（淡出 6 秒）
            runCatching { com.aurora.music.playback.PlaybackService.pauseMusicForSleep(appContext) }
            // 到点时我们自己的会话可能仍活跃（音乐淡出中），首发暂停键容易被自己吃掉；
            // 等站内停稳、焦点让出后再补两发，此时在播的只剩站外，必中目标会话。
            // 只发 PAUSE（已暂停则无操作，绝不发 TOGGLE，避免误把别家唤醒）。
            kotlinx.coroutines.delay(7_000)
            runCatching { dispatchExternalPause() }
            kotlinx.coroutines.delay(5_000)
            runCatching { dispatchExternalPause() }
        }
    }

    /**
     * 给当前系统媒体会话发暂停键（down + up 各一）。
     * KeyEvent 必须带正常 uptime 时间戳：零时间戳事件会被系统路由丢掉。
     */
    private fun dispatchExternalPause() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val now = android.os.SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(
            android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0),
        )
        am.dispatchMediaKeyEvent(
            android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0),
        )
    }

    @Volatile
    private var lrclibEnabled: Boolean = true

    val lyricsRepository = LyricsRepository(backendProvider = { backend }, lrclibEnabledProvider = { lrclibEnabled })

    @Volatile
    private var networkUp: Boolean = true

    // 0 = system default
    val preferredAudioDeviceId = MutableStateFlow(0)

    val signalPath = MutableStateFlow(SignalPath())

    val dspMeters = MutableStateFlow(DspMeters())

    @Volatile
    private var musicDsp: com.aurora.music.playback.AuroraDspProcessor? = null
    private var castMetersJob: Job? = null

    fun registerMusicDsp(dsp: com.aurora.music.playback.AuroraDspProcessor?) {
        musicDsp = dsp
    }

    fun refreshDspMeters() {
        val now = System.currentTimeMillis()
        val castReceiving = receiveNowPlaying.snapshot() != null
        val castLast = castAudioChain.lastProcessedMs
        val castActive = castLast > 0L && (now - castLast) <= 600L
        val local = musicDsp
        val localLast = local?.lastProcessedMs ?: 0L
        val localActive = localLast > 0L && (now - localLast) <= 600L

        dspMeters.value = when {
            castActive && (!localActive || castLast >= localLast) -> castAudioChain.readMeters(now)
            castReceiving -> DspMeters()
            local != null -> local.readMeters(now)
            else -> DspMeters()
        }
    }

    init {
        scope.launch {
            combine(castReceiver.state, castHub.state) { _, _ ->
                receiveNowPlaying.snapshot() != null
            }.distinctUntilChanged().collect { receiving ->
                castMetersJob?.cancel()
                castMetersJob = null
                if (receiving) {
                    castMetersJob = scope.launch {
                        while (isActive) {
                            refreshDspMeters()
                            delay(100L)
                        }
                    }
                } else {
                    refreshDspMeters()
                }
            }
        }
    }

    /** 站内音乐 player 的时间线位置/播放态（见 [MusicPlaybackState]）。 */
    val musicState = MutableStateFlow(MusicPlaybackState())

    /** 统一控制层状态（音乐 + 听书两个通道），悬浮窗/UI 读这一份。 */
    val unifiedState = MutableStateFlow(com.aurora.music.playback.UnifiedState())

    private val _sessionReady = MutableStateFlow<Boolean?>(true)
    val sessionReady: StateFlow<Boolean?> = _sessionReady.asStateFlow()

    // reloads home/library without playback-stopping semantics
    private val _libraryReload = MutableStateFlow(0)
    val libraryReload: StateFlow<Int> = _libraryReload.asStateFlow()

    /** 库内容变化通知（播放报错标 unavailable 等）：各列表重查，播放不受影响。 */
    fun notifyLibraryChanged() {
        _libraryReload.value++
    }

    fun currentAccountKey(): String = "local"

    private val _offline = MutableStateFlow(false)
    // local-files mode never needs the network so it's never offline
    val offline: StateFlow<Boolean> = _offline.asStateFlow()

    private val _noNetwork = MutableStateFlow(false)
    val noNetwork: StateFlow<Boolean> = _noNetwork.asStateFlow()

    val repository = MusicRepository(
        appContext,
        backendProvider = { backend },
        downloadManager = downloadManager,
        offlineProvider = { false },
        currentServerIdProvider = { "" },
    )

    // 后台方形悬浮窗（app 作用域，切后台才挂 WindowManager）
    val floatingWindow by lazy {
        com.aurora.music.ui.overlay.FloatingWindowManager(appContext, settingsStore, repository)
    }

    private fun recomputeOffline() {
        _offline.value = false
        _noNetwork.value = !networkUp
    }

    init {
        // 标准投屏接收常驻监听（AirPlay）；失败只记录状态，不影响其它功能。
        runCatching { castHub.start() }
        scope.launch {
            // 本机音乐或听书开始即抢占标准投屏，避免两边同时出声。
            var musicWasPlaying = false
            musicState.collect { st ->
                if (st.playing && !musicWasPlaying) castHub.onLocalPlaybackStarted()
                musicWasPlaying = st.playing
            }
        }
        // 听书与投屏接收是并列通道：开始/结束朗读不再结束 AirPlay 会话，
        // 两边互不打断；只有统一的暂停/播放才会同时作用于两者。
        scope.launch {
            // 任一路投屏接收活跃时拉起前台服务，全部结束后自动停止。
            // 自有协议（Pod）也走这里：后台接收时音频线程同样不能被冻结；
            // 该服务同时负责拉起 PlaybackService，让媒体通知/锁屏/耳机键
            // 看到并控制接收端曲目。
            var serviceRunning = false
            kotlinx.coroutines.flow.combine(castHub.state, castReceiver.state) { hub, pod ->
                hub !is com.aurora.music.data.cast.receiver.CastReceiverState.Idle ||
                    pod !is com.aurora.music.data.cast.CastReceiveState.Idle
            }.collect { active ->
                if (active && !serviceRunning) {
                    com.aurora.music.playback.CastReceiveService.start(appContext)
                    serviceRunning = true
                } else if (!active && serviceRunning) {
                    com.aurora.music.playback.CastReceiveService.stop(appContext)
                    serviceRunning = false
                }
            }
        }
        scope.launch {
            // 先把当前源的曲库读进内存（放在这里而不是第一个 init：此时所有字段已初始化）。
            // 重复调用由 switchToSource 内部的锁去重。
            val src = runCatching { settingsStore.librarySource.first() }.getOrDefault(LibrarySource.MEDIastore)
            switchToSource(src)
        }
        scope.launch {
            // 开关是唯一真相源：collect 首个值即当前开关，按源加载对应栈；切换同样走这里
            // （启动预加载可能已经加载过同一个源，switchToSource 会直接跳过）
            settingsStore.librarySource.collect { switchToSource(it) }
        }
        scope.launch {
            // FILE 模式下 roots 启用开关变化只刷新列表，不碰 MediaStore 栈
            musicRoots.roots.collect {
                if (_librarySource.value == LibrarySource.FILE) _libraryReload.value++
            }
        }
        // scan() is idempotent only processes tracks not already in the vector store
        // 启动 30 秒后再自动分析：别和首屏、曲库加载抢 CPU
        scope.launch {
            kotlinx.coroutines.delay(30_000)
            if (runCatching { settingsStore.sonicAutoAnalyze.first() }.getOrDefault(false)) sonicEngine.scan()
        }
        scope.launch {
            // local-only bootstrap: stamp the on-device session once (no auth gate needed)
            val existing = runCatching { settingsStore.session.first() }.getOrNull()
            if (existing == null) settingsStore.saveSession(localSession)
            activeSession = runCatching { settingsStore.session.first() }.getOrNull() ?: localSession
            backend = if (_librarySource.value == LibrarySource.FILE) fileBackend else mediaBackend
        }
        scope.launch {
            settingsStore.lrclibEnabled.collect { lrclibEnabled = it }
        }
        scope.launch {
            settingsStore.haptics.collect { hapticsEnabled = it }
        }
        scope.launch {
            settingsStore.acoustIdKey.collect { acoustIdKeyValue = it }
        }
        scope.launch {
            // 听书通知栏/耳机控制：开始朗读即拉起统一播放服务（单服务单会话，纯集成，不碰 TTS 合成与播放逻辑）。
            ebookTts.playing.collect { playing ->
                if (playing) {
                    runCatching { com.aurora.music.playback.PlaybackService.startForBook(appContext) }
                }
            }
        }
        scope.launch {
            // 电子书旧 TTS 设置一次性迁入统一设置（失败不影响启动）。
            runCatching { settingsStore.migrateEbookTts(ebookPrefs.snapshotTts(), ebookPrefs.isTtsCustomized()) }
        }
        scope.launch {
            // 字幕识别线程默认值 2 → 4（只搬一次，用户改过的不动）。
            runCatching { settingsStore.migrateSubtitleThreads() }
        }
        scope.launch {
            // 歌曲名翻译最大输出 token 默认值 1024 → 10000 → 100000（只搬一次）。
            runCatching { settingsStore.migrateSongTranslationMaxTokens() }
            runCatching { settingsStore.migrateSongTranslationMaxTokensV3() }
            // 歌曲介绍最大输出 token 默认值 4000 → 100000（只搬一次）。
            runCatching { settingsStore.migrateSongIntroMaxTokens() }
        }
        scope.launch {
            // 有声书跳过关键字变化只重过滤，不碰 DB
            settingsStore.audiobookPrefs.collect { runCatching { audiobookStore.setSkipKeywords(it.skipKeywords) } }
        }
        scope.launch(Dispatchers.IO) {
            // 断点续扫：上次没扫完（每 200 个已暂存）的接着扫，已暂存的不重扫。
            // 只读 roots 存档，不加载 FILE 曲库本体（那是切到 FILE 源时才做的事）。
            TrackArtworkCache.migrateEmbeddedArtwork(appContext)
            runCatching { musicRoots.ensureRootsLoaded() }
            runCatching { scanManager.resumePending() }
        }
        // 远程缓存维护放在第二个 init：musicState 等字段在上面的文本顺序里
        // 还没初始化，提前 launch 会让协程抢在字段赋值前 collect 到 null。
        scope.launch {
            musicState.collect { st ->
                if (st.queueIds.isNotEmpty()) {
                    remoteLibrary.onPlaybackQueue(st.queueIds, st.index, st.positionMs / 1000f)
                    remoteLibrary.onPlaybackPosition(st.queueIds, st.index, st.positionMs / 1000f)
                }
            }
        }
        scope.launch {
            ebookPrefs.recentLimit.collect { remoteLibrary.trimEbookCache() }
        }
        scope.launch(Dispatchers.IO) {
            settingsStore.downloadRemoteArtwork.collect { remoteLibrary.configureArtworkDownloads(it) }
        }
        scope.launch {
            // Coil 磁盘缓存上限：后台读一次缓存策略，newImageLoader 直接读字段，
            // 不再在主线程 runBlocking 等 DataStore。
            settingsStore.cachePolicies.collect { policies ->
                val policy = policies[CacheCategory.IMAGE_AND_ART] ?: CacheCategory.IMAGE_AND_ART.defaultPolicy()
                imageDiskCacheEnabled = !policy.neverRetain
                val mb = policy.maxMb
                imageCacheMaxBytes = if (mb <= 0) 512L * 1024L * 1024L
                else (mb.toLong() * 1024L * 1024L / 2L).coerceAtLeast(32L * 1024L * 1024L)
            }
        }
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(3_000)
            settingsStore.cachePolicies.collect { policies ->
                runCatching { cacheManager.enforceAll(policies) }
            }
        }
        registerConnectivity()
    }

    private fun registerConnectivity() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        // require VALIDATED so wifi-without-real-internet counts as offline for info features
        fun hasInternet(caps: NetworkCapabilities?) = caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        runCatching {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            networkUp = hasInternet(caps)
        }
        recomputeOffline()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                bumpNetworkGeneration()
            }

            override fun onLost(network: Network) {
                networkUp = false
                recomputeOffline()
                bumpNetworkGeneration()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val wasUp = networkUp
                networkUp = hasInternet(caps)
                recomputeOffline()
                // 只有「可用/不可用」翻转才值得打断同步；能力细节每几秒变一次。
                if (wasUp != networkUp) bumpNetworkGeneration()
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 24) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                // API 23 没有「默认网络」回调，用 INTERNET 能力请求等价替代。
                cm.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    callback,
                )
            }
        }
    }

    /** 默认网络变化：资料库立即重新探测端点，中继立即重连，发现立即重新广播。 */
    private fun bumpNetworkGeneration() {
        networkGeneration.value = networkGeneration.value + 1
        runCatching { castDiscovery.onNetworkAvailable() }
    }
}
