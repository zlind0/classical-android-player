package com.aurora.music.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import com.aurora.music.data.cast.ReceiveNowPlaying
import com.aurora.music.data.cast.ReceiveSource
import com.aurora.music.data.llm.LlmGenerationPrefs
import com.aurora.music.data.llm.LlmModelStore
import com.aurora.music.data.llm.service.LlmClient as LocalLlmClient
import com.aurora.music.data.remote.ChatMessage
import com.aurora.music.data.remote.LlmClient
import com.aurora.music.model.Song
import com.aurora.music.tts.MsVoices
import com.aurora.music.tts.TtsOwner
import com.aurora.music.tts.TtsStream
import com.aurora.music.tts.TtsWorker
import com.aurora.music.tts.isSpeakable
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

enum class SongIntroMode { OFF, ONCE, ALWAYS_ON }

/** 冷启动（介绍尚未预准备/缓存）时，新曲与介绍的先后顺序。 */
enum class IntroColdStartMode(val dbValue: String) {
    /** 等介绍生成并播完，再开始播放新曲。 */
    WAIT("wait"),

    /** 先播报翻译后的作品/乐章名，介绍未就绪时提示等待，就绪后播介绍再播放。 */
    TITLE_THEN_WAIT("title_then_wait"),

    /** 新曲立即播放，介绍生成后暂停音乐插播，播完继续。 */
    PLAY_THEN_INTRO("play_then_intro"),
    ;

    companion object {
        fun fromDbValue(value: String?): IntroColdStartMode =
            entries.firstOrNull { it.dbValue == value } ?: PLAY_THEN_INTRO
    }
}

enum class IntroKind(val dbValue: String) {
    DETAILED("detailed"),
    BRIEF("brief"),
}

data class SongIntroPrefs(
    val llmEndpoint: String = "",
    val llmApiKey: String = "",
    val llmModel: String = "",
    val outputSpecPrompt: String = DEFAULT_SONG_INTRO_OUTPUT_SPEC,
    val compositionPrompt: String = DEFAULT_SONG_INTRO_COMPOSITION_PROMPT,
    val movementPrompt: String = DEFAULT_SONG_INTRO_MOVEMENT_PROMPT,
    val promptCustomized: Boolean = false,
    val ttsRate: Float = 1.0f,
    val ttsVoice: String = "", // "" = 自动（内置默认晓晓，系统优先中文）
    val ttsEngine: String = "", // TTS 引擎："internal" = 内置微软离线，"" = 系统默认引擎，否则为引擎包名
    val ttsPitch: Float = 1.0f,
    val briefMinorIntro: Boolean = true,
    val cacheEnabled: Boolean = true,
    val autoIntroOnManualSkip: Boolean = true,
    val prefetchLeadSec: Int = 60,
    val repeatIntervalMinutes: Int = DEFAULT_INTRO_REPEAT_INTERVAL_MINUTES,
    val coldStartMode: IntroColdStartMode = IntroColdStartMode.PLAY_THEN_INTRO,
)

data class SongIntroState(
    val mode: SongIntroMode = SongIntroMode.OFF,
    val busy: Boolean = false,           // 当前曲子介绍任务进行中（请求中或朗读中）
    val speaking: Boolean = false,       // 已有声音在播
    val requesting: Boolean = false,     // 当前曲子的介绍正在请求中
    val nextRequesting: Boolean = false, // 下一首曲子的介绍正在请求中
    val nextCached: Boolean = false,     // 下一首曲子的介绍已缓存/预准备完毕
) {
    val active: Boolean get() = busy
    val isAlwaysOn: Boolean get() = mode == SongIntroMode.ALWAYS_ON
}

data class VoiceInfo(
    val name: String,
    val label: String,
)

/** 播放器接线：控制器只经此接口暂停/恢复音乐，不直接碰 MediaController。 */
interface IntroMusicControl {
    fun isPlaying(): Boolean
    fun pause()
    fun resume()

    /**
     * 接收集成播放器时压低音频而不是暂停。返回 true 表示本次介绍期间由实现接管 duck，
     * 结束时由 [unduckAfterIntro] 恢复；返回 false 走普通 pause/resume。
     */
    fun duckForIntro(): Boolean = false

    fun unduckAfterIntro() {}
}

class SongIntroController(
    context: Context,
    private val store: SettingsStore,
    private val log: SongIntroLogStore? = null,
    private val cache: SongIntroCacheDb? = null,
    private val llmModels: LlmModelStore,
    private val localLlm: LocalLlmClient,
    private val onlineLlm: LlmClient,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val llm = onlineLlm

    private val _state = MutableStateFlow(SongIntroState())
    val state: StateFlow<SongIntroState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val _voices = MutableStateFlow<List<VoiceInfo>>(emptyList())
    val voices: StateFlow<List<VoiceInfo>> = _voices.asStateFlow()

    /** 内置语音释放进度：委托 worker，两处 UI 共用同一份。 */
    val installing: StateFlow<Triple<Int, Int, String>?> get() = tts.installing

    /** 统一合成与播放入口（AppContainer 注入）。 */
    lateinit var tts: TtsWorker

    var music: IntroMusicControl? = null

    internal lateinit var castHistory: AppleMusicIntroHistory
    internal var currentCast: (() -> ReceiveNowPlaying?)? = null
    internal var setCastDuck: ((ReceiveNowPlaying, Boolean) -> Unit)? = null

    /** 查询曲目所属大作品分组（未合并返回 null）。 */
    var majorGroupResolver: (suspend (Song) -> MajorGroup?)? = null

    /** 查询已缓存的曲名译文；冷启动先报曲名时使用，未命中回退原文。 */
    var titleTranslator: ((String) -> String?)? = null

    private var job: Job? = null
    private var castWasPlaying = false
    private var castWasActive = false
    private var attemptedCastTrack: CastIntroTrack? = null
    private var activeCastTrack: CastIntroTrack? = null
    private var externalNarration: Job? = null
    private var activeRunToken: Any? = null
    private var activeSongId: String = ""
    private var activeToken: Any? = null
    private var activePrep: PreparedIntro? = null
    private var activeRequestStarting: Boolean = false

    private val topicLastPlayedMs = mutableMapOf<IntroTopic, Long>()
    private var compositionVersion: Long = 0L
    private var sessionCompositionKey: MajorKey? = null
    private val sessionCompositionIntros = HashMap<String, List<IntroSection>>()
    private val sessionMovementIntros = HashMap<String, String>()
    private var groupUpdateJob: Job? = null
    private var prepared: PreparedIntro? = null
    private var trackedNextSong: Song? = null
    private var trackedNextCachedFromStore: Boolean = false
    private var nextCacheCheckJob: Job? = null
    private var nextCacheCheckSeq: Long = 0L

    init {
        // 常开模式持久化：重启后仍按上次的状态工作，否则设置里的自动介绍开关会静默失效。
        scope.launch {
            store.introAlwaysOn.collect { on ->
                val cur = _state.value.mode
                when {
                    on && cur != SongIntroMode.ALWAYS_ON -> {
                        publishState(mode = SongIntroMode.ALWAYS_ON)
                        refreshNextSongCache()
                    }
                    !on && cur == SongIntroMode.ALWAYS_ON -> {
                        publishState(mode = SongIntroMode.OFF)
                        if (activeCastTrack != null) cancelCurrentPlaybackOnly()
                    }
                    else -> Unit
                }
            }
        }
        scope.launch {
            store.songIntroPrefs
                .map { it.cacheEnabled to it.briefMinorIntro }
                .distinctUntilChanged()
                .collect {
                    if (_state.value.mode == SongIntroMode.ALWAYS_ON) {
                        refreshNextSongCache()
                    }
                }
        }
        if (cache != null) {
            scope.launch {
                cache.stats.collect {
                    if (_state.value.mode == SongIntroMode.ALWAYS_ON) {
                        refreshNextSongCache()
                    }
                }
            }
        }
    }

    private fun publishState(
        mode: SongIntroMode = _state.value.mode,
        busy: Boolean = _state.value.busy,
        speaking: Boolean = _state.value.speaking,
    ) {
        val currentReq = activeRequestStarting ||
            (activePrep?.let { it.requesting && !it.producerDone.isCompleted } == true)
        val nextSong = if (mode == SongIntroMode.ALWAYS_ON && currentCast?.invoke() == null) trackedNextSong else null
        val nextPrep = if (nextSong != null) {
            prepared?.takeIf {
                it.song.id == nextSong.id &&
                    it.compositionVersion == compositionVersion &&
                    it.error == null &&
                    it.configMissingMessage == null
            }
        } else {
            null
        }
        val nextReq = nextPrep != null && nextPrep.requesting && !nextPrep.producerDone.isCompleted
        val nextReady = if (nextSong != null) {
            isPrefetchReadyFor(nextSong.id) || trackedNextCachedFromStore
        } else {
            false
        }
        _state.value = SongIntroState(
            mode = mode,
            busy = busy,
            speaking = speaking,
            requesting = currentReq,
            nextRequesting = nextReq,
            nextCached = nextReady,
        )
    }

    private fun onPreparedStateChanged(prep: PreparedIntro) {
        if (prep === activePrep || prep === prepared) {
            publishState()
        }
    }

    private fun onPreparedFinished(prep: PreparedIntro) {
        if (prep !== activePrep && prep !== prepared) return
        publishState()
        if (prep.error == null &&
            prep.configMissingMessage == null &&
            _state.value.mode == SongIntroMode.ALWAYS_ON
        ) {
            refreshNextSongCache()
        }
    }

    private fun refreshNextSongCache() {
        nextCacheCheckJob?.cancel()
        val target = trackedNextSong
        if (_state.value.mode != SongIntroMode.ALWAYS_ON || target == null) {
            trackedNextCachedFromStore = false
            publishState()
            return
        }
        val seq = ++nextCacheCheckSeq
        nextCacheCheckJob = scope.launch {
            val cached = hasCachedIntroFor(target)
            if (seq != nextCacheCheckSeq || trackedNextSong?.id != target.id) return@launch
            trackedNextCachedFromStore = cached
            publishState()
        }
    }

    // ---- 预准备容器：支持后台 JSON 生成 + TTS 预热，切歌时无缝交接给朗读消费者 ----

    private data class IntroSentence(val text: String, val topic: IntroTopic?)

    private inner class PreparedIntro(
        val song: Song,
        val compositionVersion: Long,
        private val warmTts: Boolean,
        initialRequesting: Boolean = false,
    ) {
        private val lock = Any()
        private val emittedSentences = ArrayList<IntroSentence>()
        private var finished = false
        private var consumerChannel: Channel<IntroSentence>? = null
        private val warmChannel = Channel<String>(Channel.UNLIMITED)

        var repeatIntervalMinutes = DEFAULT_INTRO_REPEAT_INTERVAL_MINUTES

        @Volatile var requesting: Boolean = initialRequesting

        val fullText = StringBuilder()
        var modelLabel: String = ""
        // 先用歌曲标题占位：若在生成请求前就被取消，日志也能记下是哪首，便于排查
        var userInput: String = song.title.trim()
        var ttsPrefs: UnifiedTtsPrefs? = null
        var configMissingMessage: String? = null
        var error: Throwable? = null

        val producerDone = CompletableDeferred<Unit>()
        var producerJob: Job? = null
        var warmJob: Job? = null

        fun markRequesting() {
            val notify = synchronized(lock) {
                if (finished || requesting) {
                    false
                } else {
                    requesting = true
                    true
                }
            }
            if (notify) {
                scope.launch { onPreparedStateChanged(this@PreparedIntro) }
            }
        }

        fun emitSentence(sentence: String, topic: IntroTopic? = null) {
            if (sentence.isEmpty()) return
            synchronized(lock) {
                val item = IntroSentence(sentence, topic)
                emittedSentences.add(item)
                fullText.append(sentence)
                val consumer = consumerChannel
                if (consumer != null) {
                    consumer.trySend(item)
                } else if (warmTts && (topic == null || shouldPlayIntroSection(
                        topicLastPlayedMs[topic], SystemClock.elapsedRealtime(), repeatIntervalMinutes,
                    ))
                ) {
                    warmChannel.trySend(sentence)
                }
            }
        }

        fun finish(err: Throwable?) {
            error = err
            synchronized(lock) {
                requesting = false
                finished = true
                consumerChannel?.close()
                warmChannel.close()
            }
            producerDone.complete(Unit)
            scope.launch { onPreparedFinished(this@PreparedIntro) }
        }

        fun attachConsumer(): Channel<IntroSentence> {
            warmJob?.cancel()
            warmJob = null
            warmChannel.close()
            return synchronized(lock) {
                val ch = Channel<IntroSentence>(Channel.UNLIMITED)
                for (s in emittedSentences) ch.trySend(s)
                if (finished) ch.close()
                consumerChannel = ch
                ch
            }
        }

        fun startWarmWorker(prefsProvider: () -> UnifiedTtsPrefs) {
            if (!warmTts) return
            warmJob = scope.launch(Dispatchers.IO) {
                for (s in warmChannel) {
                    ensureActive()
                    tts.warmIntroCache(s, prefsProvider())
                }
            }
        }

        fun cancel() {
            warmJob?.cancel()
            warmJob = null
            producerJob?.cancel()
            producerJob = null
            synchronized(lock) {
                requesting = false
                finished = true
                consumerChannel?.close()
                warmChannel.close()
            }
            producerDone.complete(Unit)
            scope.launch { onPreparedStateChanged(this@PreparedIntro) }
        }
    }

    // ---- public API ----

    fun toggle(song: Song) {
        when (_state.value.mode) {
            SongIntroMode.OFF -> {
                val received = currentCast?.invoke()
                if (received != null) {
                    val track = received.introTrack() ?: return
                    startManual(track.song, SongIntroMode.ONCE, track)
                } else if (song.id.isNotBlank()) {
                    startManual(song, SongIntroMode.ONCE)
                }
            }
            SongIntroMode.ONCE -> {
                // 不打断正在进行的一次性介绍，仅升级为常开，播完后保持常开
                publishState(mode = SongIntroMode.ALWAYS_ON)
                refreshNextSongCache()
                scope.launch { store.setIntroAlwaysOn(true) }
            }
            SongIntroMode.ALWAYS_ON -> {
                turnOffAlwaysOn()
            }
        }
    }

    fun start(song: Song) {
        if (song.id.isBlank()) return
        val targetMode = if (_state.value.mode == SongIntroMode.ALWAYS_ON) {
            SongIntroMode.ALWAYS_ON
        } else {
            SongIntroMode.ONCE
        }
        startManual(song, targetMode)
    }

    /** 同步当前播放队列中的下一首曲目，用于常开模式下驱动缓存/请求圆环指示。 */
    fun setNextSong(song: Song?, currentSongId: String = "") {
        val normalized = song?.takeIf { it.id.isNotBlank() }
        if (prepared != null &&
            prepared!!.song.id != normalized?.id &&
            (currentSongId.isBlank() || prepared!!.song.id != currentSongId)
        ) {
            prepared?.cancel()
            prepared = null
        }
        trackedNextSong = normalized
        trackedNextCachedFromStore = false
        publishState()
        refreshNextSongCache()
    }

    fun hasPrefetchFor(songId: String): Boolean {
        val p = prepared ?: return false
        return p.song.id == songId &&
            p.compositionVersion == compositionVersion &&
            p.error == null &&
            p.configMissingMessage == null
    }

    fun isPrefetchReadyFor(songId: String): Boolean {
        val p = prepared ?: return false
        return p.song.id == songId &&
            p.compositionVersion == compositionVersion &&
            p.producerDone.isCompleted &&
            p.error == null &&
            p.configMissingMessage == null &&
            p.fullText.isNotBlank()
    }

    /**
     * 介绍文本是否已有缓存（会话 RAM 或已开启的持久缓存）。
     * 冷启动先报曲名只在没有缓存、确实要等 LLM 生成时使用。
     */
    suspend fun hasCachedIntroFor(song: Song): Boolean {
        if (song.id.isBlank()) return false
        val prefs = runCatching { store.songIntroPrefs.first() }.getOrNull() ?: return false
        val rawGroup = if (prefs.briefMinorIntro) {
            runCatching { majorGroupResolver?.invoke(song) }.getOrNull()
        } else {
            null
        }
        val group = if (rawGroup != null && rawGroup.currentIndex < MAX_INTRO_MOVEMENTS) {
            rawGroup.copy(items = rawGroup.items.take(MAX_INTRO_MOVEMENTS))
        } else {
            null
        }
        if (group == null) {
            return readCompositionCache(song.title, song.introIdentity(), prefs.cacheEnabled).isNotEmpty()
        }
        val workIdentity = group.introIdentity()
        val comp = lookupCompositionCache(group, workIdentity, prefs.cacheEnabled)
        val move = lookupMovementCache(group, group.currentIndex, workIdentity, prefs.cacheEnabled)
        return comp.isNotEmpty() && !move.isNullOrBlank()
    }

    fun clearPrefetch() {
        prepared?.cancel()
        prepared = null
        publishState()
    }

    /** 常开模式下提前准备下一首曲目的介绍文本与 TTS 内存缓存。 */
    fun prefetchNext(song: Song) {
        if (currentCast?.invoke() != null) return
        if (_state.value.mode != SongIntroMode.ALWAYS_ON || _state.value.busy || song.id.isBlank()) return
        if (hasPrefetchFor(song.id)) return
        clearPrefetch()
        val prep = PreparedIntro(song, compositionVersion, warmTts = true)
        prepared = prep
        prep.producerJob = scope.launch {
            groupUpdateJob?.join()
            if (_state.value.mode != SongIntroMode.ALWAYS_ON || prepared !== prep) return@launch
            produceIntro(prep)
        }
    }

    /**
     * 常开模式切歌时调用：先播报下一首的介绍（优先消费预准备结果），播完或失败后回调 [onFinished]。
     * [onFinished] 参数为 true 表示本任务未被人抢占，调用方应恢复音乐播放。
     * [announceTitle] 为 true 时先播报（已翻译的）作品/乐章名，介绍还没生成好时补一句等待提示。
     */
    fun playTransitionIntro(
        song: Song,
        announceTitle: Boolean = false,
        onFinished: (shouldResumeMusic: Boolean) -> Unit,
    ) {
        if (song.id.isBlank() || currentCast?.invoke() != null) {
            onFinished(true)
            return
        }
        externalNarration?.cancel()
        val prev = job
        job = null
        activeSongId = ""
        activeToken = null
        runCatching { tts.stop(TtsOwner.INTRO) }

        val adopted = prepared?.takeIf {
            it.song.id == song.id &&
                it.compositionVersion == compositionVersion &&
                it.error == null &&
                it.configMissingMessage == null
        }
        if (adopted != null) {
            prepared = null
            activePrep = adopted
        } else {
            clearPrefetch()
            activePrep = null
        }

        val token = Any()
        val runToken = Any()
        activeToken = token
        activeRunToken = runToken
        activeSongId = song.id
        activeRequestStarting = false
        publishState(busy = true, speaking = false)

        job = scope.launch {
            var shouldResume = false
            try {
                prev?.cancelAndJoin()
                groupUpdateJob?.join()
                val prep = adopted ?: PreparedIntro(song, compositionVersion, warmTts = false).also { p ->
                    activePrep = p
                    publishState()
                    p.producerJob = scope.launch { produceIntro(p) }
                }
                // 预准备已就绪或文本已有缓存时直接开始介绍；只有真正要等 LLM 生成才报曲名。
                val adoptedReady = adopted != null &&
                    adopted.producerDone.isCompleted &&
                    adopted.error == null &&
                    adopted.configMissingMessage == null &&
                    adopted.fullText.isNotBlank()
                val coldStart = announceTitle && !adoptedReady && !hasCachedIntroFor(song)
                val prelude = if (coldStart) buildTitlePrelude(song) else emptyList()
                consumeIntro(
                    prep,
                    lowerMusic = false,
                    prelude = prelude,
                    waitHint = if (coldStart) "请稍等一下。" else null,
                )
                shouldResume = (activeToken === token)
            } catch (ce: CancellationException) {
                shouldResume = (activeToken === token)
                throw ce
            } finally {
                if (activeToken === token) activeToken = null
                if (activeRunToken === runToken) {
                    activeRunToken = null
                    activePrep = null
                    activeRequestStarting = false
                    activeSongId = ""
                    publishState(busy = false, speaking = false)
                    if (_state.value.mode == SongIntroMode.ALWAYS_ON) refreshNextSongCache()
                }
                onFinished(shouldResume)
            }
        }
    }

    /** 冷启动先报曲名：作品名 + 乐章名，优先用已缓存的译文，未命中回退原文。 */
    private suspend fun buildTitlePrelude(song: Song): List<String> {
        val group = runCatching { majorGroupResolver?.invoke(song) }.getOrNull()
        val raw = if (group != null) {
            listOf(group.majorTitle, group.currentMinor.minorTitle)
        } else {
            listOf(song.title)
        }.map { it.trim() }.filter { it.isNotEmpty() }
        return raw.map { text ->
            titleTranslator?.invoke(text)?.trim()?.takeIf { it.isNotEmpty() } ?: text
        }.distinct()
    }

    /**
     * 下一首的介绍尚未生成完毕时调用：先让歌曲正常播放，等介绍生成完成后再暂停歌曲并播报，播完恢复播放。
     */
    fun playWhenReadyIntro(song: Song, musicControl: IntroMusicControl) {
        if (song.id.isBlank() || currentCast?.invoke() != null) return
        externalNarration?.cancel()
        val prev = job
        job = null
        activeSongId = ""
        activeToken = null
        runCatching { tts.stop(TtsOwner.INTRO) }

        val adopted = prepared?.takeIf {
            it.song.id == song.id &&
                it.compositionVersion == compositionVersion &&
                it.error == null &&
                it.configMissingMessage == null
        }
        if (adopted != null) {
            prepared = null
            activePrep = adopted
        } else {
            clearPrefetch()
            activePrep = null
        }

        val runToken = Any()
        activeRunToken = runToken
        activeSongId = song.id
        activeRequestStarting = false
        publishState(busy = true, speaking = false)

        job = scope.launch {
            var prep: PreparedIntro? = null
            try {
                prev?.cancelAndJoin()
                groupUpdateJob?.join()
                val p = adopted ?: PreparedIntro(song, compositionVersion, warmTts = true).also { created ->
                    activePrep = created
                    publishState()
                    created.producerJob = scope.launch { produceIntro(created) }
                }
                prep = p
                p.producerDone.await()
                val missing = p.configMissingMessage
                if (missing != null) {
                    _events.emit(missing)
                    return@launch
                }
                val err = p.error
                if (err != null) {
                    val msg = err.message?.takeIf { it.isNotBlank() }
                    runCatching {
                        log?.add(
                            SongIntroLogEntry(
                                timeMs = System.currentTimeMillis(),
                                model = p.modelLabel,
                                input = p.userInput,
                                result = "",
                                error = msg ?: "请检查网络与接口设置",
                            ),
                        )
                    }
                    _events.emit(if (msg != null) "介绍失败：$msg" else "介绍失败，请检查网络与接口设置")
                    return@launch
                }
                if (p.fullText.isBlank()) {
                    _events.emit("没能生成介绍，请稍后重试")
                    return@launch
                }
                consumeIntro(p, lowerMusic = true, musicOverride = musicControl)
            } catch (ce: CancellationException) {
                prep?.cancel()
                val p = prep
                if (p != null && (p.userInput.isNotBlank() || p.fullText.isNotEmpty())) {
                    withContext(NonCancellable) {
                        runCatching {
                            log?.add(
                                SongIntroLogEntry(
                                    timeMs = System.currentTimeMillis(),
                                    model = p.modelLabel,
                                    input = p.userInput,
                                    result = p.fullText.toString(),
                                    interrupted = true,
                                ),
                            )
                        }
                    }
                }
                throw ce
            } finally {
                if (activeRunToken === runToken) {
                    activeRunToken = null
                    activePrep = null
                    activeRequestStarting = false
                    activeSongId = ""
                    publishState(busy = false, speaking = false)
                    if (_state.value.mode == SongIntroMode.ALWAYS_ON) refreshNextSongCache()
                }
            }
        }
    }

    /** 只取消当前正在播报的介绍，保留常开模式（用户手动点播放或关闭自动介绍下的手动切歌）。 */
    fun cancelCurrentPlaybackOnly() {
        activeCastTrack = null
        activeRunToken = null
        activeSongId = ""
        activeToken = null
        activePrep = null
        activeRequestStarting = false
        job?.cancel()
        job = null
        runCatching { tts.stop(TtsOwner.INTRO) }
        val keptMode = if (_state.value.mode == SongIntroMode.ALWAYS_ON) {
            SongIntroMode.ALWAYS_ON
        } else {
            SongIntroMode.OFF
        }
        publishState(mode = keptMode, busy = false, speaking = false)
        if (keptMode == SongIntroMode.ALWAYS_ON) refreshNextSongCache()
    }

    /** 手动切歌但不自动介绍时调用：停掉当前播报、废除旧预准备、按新曲修正当前大作品上下文。 */
    fun onManualSkip(newSong: Song?) {
        if (activeCastTrack != null) return
        // 换队列（从专辑/列表点歌）产生的 transition 可能晚于新曲介绍的启动，
        // 这次事件属于同一首，不能取消刚起播的介绍。
        if (newSong != null && newSong.id.isNotBlank() && newSong.id == activeSongId) return
        cancelCurrentPlaybackOnly()
        clearPrefetch()
        groupUpdateJob?.cancel()
        if (newSong == null || newSong.id.isBlank()) {
            clearActiveCompositionState()
            return
        }
        if (sessionCompositionKey == null) return
        groupUpdateJob = scope.launch {
            val group = majorGroupResolver?.invoke(newSong)
            if (group == null || group.majorKey != sessionCompositionKey) {
                clearSessionRamCache()
                if (_state.value.mode == SongIntroMode.ALWAYS_ON) refreshNextSongCache()
            }
        }
    }

    /** 中断本次播报并回到 OFF（含清空预准备）。 */
    fun cancel() {
        turnOffAlwaysOn()
    }

    internal data class CastIntroTrack(
        val source: ReceiveSource,
        val sender: String,
        val song: Song,
    )

    internal fun ReceiveNowPlaying.introTrack(): CastIntroTrack? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty() || cleanTitle.equals(source.label, ignoreCase = true)) return null
        return CastIntroTrack(source, senderName, Song(id, cleanTitle, artist, album, "", 0))
    }

    /** Called by the receiver state collector, including when a session disappears. */
    internal fun onCastPlaybackChanged(received: ReceiveNowPlaying?) {
        val track = received?.introTrack()
        if (attemptedCastTrack != track) attemptedCastTrack = null
        val playing = received?.isPlaying == true
        if (received != null && !castWasActive) {
            externalNarration?.cancel()
            if (_state.value.busy && activeCastTrack == null) cancelCurrentPlaybackOnly()
        }
        castWasActive = received != null
        if (activeCastTrack != null && (activeCastTrack != track || (castWasPlaying && !playing))) {
            job?.cancel()
            activeCastTrack = null
        }
        castWasPlaying = playing
        if (track != null && playing && _state.value.mode == SongIntroMode.ALWAYS_ON &&
            attemptedCastTrack != track
        ) {
            startManual(track.song, SongIntroMode.ALWAYS_ON, track)
        }
    }

    private fun clearSessionRamCache() {
        sessionCompositionKey = null
        sessionCompositionIntros.clear()
        sessionMovementIntros.clear()
    }

    private fun clearActiveCompositionState() {
        if (sessionCompositionKey != null) {
            clearSessionRamCache()
            compositionVersion++
            refreshNextSongCache()
        }
    }

    /** 清空介绍缓存时调用：已播报记录一并重置，让作品详细解说可以重新播报。 */
    fun onIntroCacheCleared() {
        clearPrefetch()
        topicLastPlayedMs.clear()
        clearSessionRamCache()
        compositionVersion++
        refreshNextSongCache()
        scope.launch { runCatching { store.clearIntroAnnouncedCompositions() } }
    }

    private fun turnOffAlwaysOn() {
        scope.launch { store.setIntroAlwaysOn(false) }
        activeCastTrack = null
        // 保留 activeToken：若此时正好有过渡介绍把新曲按在 0:00，取消后其 finally 仍会恢复音乐播放
        activeRunToken = null
        activeSongId = ""
        activePrep = null
        activeRequestStarting = false
        clearPrefetch()
        publishState(mode = SongIntroMode.OFF, busy = false, speaking = false)
        job?.cancel()
        job = null
        runCatching { tts.stop(TtsOwner.INTRO) }
    }

    private fun startManual(song: Song, initialMode: SongIntroMode, castTrack: CastIntroTrack? = null) {
        activeCastTrack = castTrack
        if (castTrack != null) attemptedCastTrack = castTrack
        externalNarration?.cancel()
        val prev = job
        job = null
        activeSongId = ""
        activeToken = null
        activePrep = null
        clearPrefetch()
        runCatching { tts.stop(TtsOwner.INTRO) }
        val runToken = Any()
        activeRunToken = runToken
        activeSongId = song.id
        activeRequestStarting = castTrack != null || initialMode == SongIntroMode.ONCE
        publishState(mode = initialMode, busy = true, speaking = false)
        job = scope.launch {
            try {
                prev?.cancelAndJoin()
                if (castTrack != null) {
                    playCastIntro(castTrack)
                    return@launch
                }
                groupUpdateJob?.join()
                val prep = PreparedIntro(
                    song,
                    compositionVersion,
                    warmTts = false,
                    initialRequesting = (initialMode == SongIntroMode.ONCE),
                ).also { p ->
                    activePrep = p
                    activeRequestStarting = false
                    publishState()
                    p.producerJob = scope.launch { produceIntro(p) }
                }
                consumeIntro(prep, lowerMusic = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _events.emit("介绍失败：${error.message ?: "请稍后重试"}")
            } finally {
                if (activeRunToken === runToken) {
                    activeCastTrack = null
                    activeRunToken = null
                    activePrep = null
                    activeRequestStarting = false
                    activeSongId = ""
                    val finalMode = when (_state.value.mode) {
                        SongIntroMode.ALWAYS_ON -> SongIntroMode.ALWAYS_ON
                        SongIntroMode.ONCE, SongIntroMode.OFF -> SongIntroMode.OFF
                    }
                    publishState(mode = finalMode, busy = false, speaking = false)
                    if (finalMode == SongIntroMode.ALWAYS_ON) refreshNextSongCache()
                }
            }
        }
    }

    private suspend fun playCastIntro(track: CastIntroTrack) {
        val received = currentCast?.invoke()?.takeIf { it.introTrack() == track }
            ?: throw CancellationException("Cast track changed")
        var ducked = false
        playUnpredictable(
            track = AppleMusicTrack(track.song.title, track.song.artist, track.song.album, ""),
            history = castHistory,
            beforePlayback = {
                val current = currentCast?.invoke()
                if (current?.introTrack() != track || (received.isPlaying && !current.isPlaying)) {
                    throw CancellationException("Cast track changed or paused")
                }
                activeRequestStarting = false
                publishState(speaking = true)
                if (!ducked && current.isPlaying) {
                    setCastDuck?.invoke(received, true)
                    ducked = true
                }
            },
            afterPlayback = { if (ducked) setCastDuck?.invoke(received, false) },
            external = false,
        )
    }

    internal suspend fun playUnpredictable(
        track: AppleMusicTrack,
        history: AppleMusicIntroHistory,
        beforePlayback: () -> Unit,
        afterPlayback: () -> Unit,
        external: Boolean = true,
    ) {
        val narration = checkNotNull(currentCoroutineContext()[Job])
        if (external) {
            if (_state.value.busy || currentCast?.invoke()?.isPlaying == true) return
            externalNarration = narration
        }
        try {
            val generator = resolveIntroGenerator() ?: error("请先配置歌曲介绍模型")
            val snapshot = history.snapshot()
            val input = Gson().toJson(mapOf("track" to track, "previous_topics" to snapshot.topics))
            val response = generator.generate(APPLE_MUSIC_INTRO_PROMPT, input, ::parseAppleMusicIntroResponse)
            val completed = mutableListOf<String>()
            var finished = false
            try {
                val (prefs, _) = tts.resolvePrefs()
                for (section in response.sections) {
                    withIntroStream { stream ->
                        val audio = stream.append(section, prefs, beforePlayback)
                        stream.awaitPlayback()
                        currentCoroutineContext().ensureActive()
                        check(stream.isAlive() && audio.totalMs > 0) { "语音合成失败" }
                        completed += section
                    }
                }
                finished = true
            } finally {
                afterPlayback()
                if (completed.isNotEmpty()) {
                    val entry = AppleMusicIntroEntry(
                        timeMs = System.currentTimeMillis(),
                        track = track,
                        text = completed.joinToString("\n\n"),
                        topics = if (finished) response.coveredTopics else emptyList(),
                        interrupted = !finished,
                    )
                    withContext(NonCancellable) { history.record(snapshot, entry) }
                }
            }
        } finally {
            if (externalNarration === narration) externalNarration = null
        }
    }

    private suspend fun withIntroStream(play: suspend (TtsStream) -> Unit) {
        val stream = tts.openStream(TtsOwner.INTRO)
        try {
            play(stream)
        } catch (error: Throwable) {
            if (stream.isAlive()) tts.stop(TtsOwner.INTRO)
            throw error
        } finally {
            stream.close()
        }
    }

    internal class IntroGenerator(
        val label: String,
        private val primary: suspend (List<ChatMessage>) -> String,
        private val fallback: (suspend (List<ChatMessage>) -> String)?,
    ) {
        suspend fun <T> generate(systemPrompt: String, userJson: String, parse: (String) -> T): T =
            withContext(Dispatchers.IO) {
                val messages = listOf(ChatMessage("system", systemPrompt), ChatMessage("user", userJson))
                try {
                    parse(primary(messages))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Throwable) {
                    val next = fallback ?: throw error
                    parse(next(messages))
                }
            }
    }

    internal suspend fun resolveIntroGenerator(): IntroGenerator? {
        val task = store.aiTaskPrefs(AiTaskId.SONG_INTRO).first()
        val configs = store.onlineLlmConfigs.first()
        val mm = store.multimodalPrefs.first()
        val contexts = store.localLlmContextTokens.first()
        val online = task.resolveOnline(configs)
        val spec = llmModels.pickUsable(mm.modelId)
        val localEnabled = task.localEnabled && spec != null
        val onlineEnabled = task.onlineEnabled && online != null
        if (!localEnabled && !onlineEnabled) return null
        val localPrefs = spec?.let {
            LlmGenerationPrefs(
                maxOutputTokens = task.maxTokens,
                contextTokens = contexts[it.id] ?: mm.contextTokens,
                temperature = task.temperature,
                useGpu = mm.useGpu,
            )
        }
        val baseModel = when {
            task.preferOnline && onlineEnabled -> "${online!!.name} · ${online.model}"
            localEnabled -> spec!!.shortTitle
            else -> "${online!!.name} · ${online.model}"
        }
        suspend fun runOnline(messages: List<ChatMessage>): String {
            val cfg = online ?: throw IllegalStateException("在线模型未配置")
            val ctx = kotlinx.coroutines.currentCoroutineContext()
            val out = StringBuilder()
            onlineLlm.chatStream(
                endpoint = cfg.endpoint,
                apiKey = cfg.apiKey,
                model = cfg.model,
                messages = messages,
                maxTokens = task.maxTokens,
                temperature = task.temperature,
            ) { delta ->
                ctx.ensureActive()
                out.append(delta)
                true
            }
            return out.toString()
        }

        suspend fun runLocal(messages: List<ChatMessage>): String {
            val model = spec ?: throw IllegalStateException("本地模型未下载")
            val ctx = kotlinx.coroutines.currentCoroutineContext()
            return localLlm.generate(
                spec = model,
                prefs = localPrefs ?: throw IllegalStateException("本地推理参数缺失"),
                messages = messages,
                onToken = { ctx.ensureActive() },
            )
        }

        return when {
            task.preferOnline && onlineEnabled ->
                IntroGenerator(baseModel, ::runOnline, if (localEnabled) ::runLocal else null)
            localEnabled ->
                IntroGenerator(baseModel, ::runLocal, if (onlineEnabled) ::runOnline else null)
            else -> IntroGenerator(baseModel, ::runOnline, null)
        }
    }

    private suspend fun produceIntro(prep: PreparedIntro) {
        val prefs = store.songIntroPrefs.first()
        prep.repeatIntervalMinutes = prefs.repeatIntervalMinutes
        val generator = resolveIntroGenerator()
        if (generator == null) {
            prep.configMissingMessage = "请先到 设置 → AI智能 → 模型配置 → 歌曲介绍 配置本地或在线模型"
            prep.finish(null)
            return
        }
        val baseModel = generator.label
        val (resolvedTtsPrefs, _) = tts.resolvePrefs()
        prep.ttsPrefs = resolvedTtsPrefs
        prep.startWarmWorker { prep.ttsPrefs ?: resolvedTtsPrefs }

        suspend fun callLlmJson(
            systemPrompt: String,
            userJson: String,
            needComposition: Boolean,
            currentMovementId: String? = null,
        ): ParsedIntroResponse = generator.generate(systemPrompt, userJson) { raw ->
            val parsed = parseIntroJsonResponse(raw)
            if (needComposition) parsed.requireCompositionSections()
            require(currentMovementId == null || currentMovementId in parsed.movements) {
                "模型未返回当前乐章的介绍"
            }
            parsed
        }

        try {
            val rawGroup = if (prefs.briefMinorIntro) {
                runCatching { majorGroupResolver?.invoke(prep.song) }.getOrNull()
            } else {
                null
            }
            val group = if (rawGroup != null && rawGroup.currentIndex < MAX_INTRO_MOVEMENTS) {
                rawGroup.copy(items = rawGroup.items.take(MAX_INTRO_MOVEMENTS))
            } else {
                null
            }

            if (group == null) {
                val cacheKey = prep.song.title.trim()
                val identity = prep.song.introIdentity()
                val cached = readCompositionCache(cacheKey, identity, prefs.cacheEnabled)
                if (cached.isNotEmpty()) {
                    prep.modelLabel = "缓存"
                    prep.userInput = cacheKey
                    emitComposition(prep, cached, prep.song.id)
                    prep.finish(null)
                    return
                }

                prep.markRequesting()
                val id3 = withContext(Dispatchers.IO) { readTrackId3(prep.song) }
                val comp = CompositionId3(
                    title = id3.title,
                    artist = id3.artist,
                    album = id3.album,
                    composer = id3.composer,
                    albumArtist = id3.albumArtist,
                )
                val encoded = encodeIntroJsonRequest(
                    composition = comp,
                    needComposition = true,
                    missingMovements = emptyList(),
                )
                val sysPrompt = buildIntroJsonSystemPrompt(
                    outputSpecPrompt = prefs.outputSpecPrompt,
                    compositionPrompt = prefs.compositionPrompt,
                    movementPrompt = prefs.movementPrompt,
                    hasMovements = false,
                    needComposition = true,
                )
                prep.userInput = encoded.userJson
                prep.modelLabel = baseModel

                val parsed = callLlmJson(sysPrompt, encoded.userJson, needComposition = true)
                val sections = parsed.sections
                if (prefs.cacheEnabled && cacheKey.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        val entry = SongIntroCacheDb.Entry(
                            cacheKey, IntroKind.DETAILED, encodeIntroSections(sections), baseModel,
                            identity = identity,
                        )
                        runCatching { cache?.putRequest(cacheKey, listOf(entry)) }
                    }
                }
                emitComposition(prep, sections, prep.song.id)
                prep.finish(null)
                return
            }

            // 套曲（composition + movements）：一次 JSON 请求全部生成，各自入 DETAILED / BRIEF 缓存
            val majorKey = group.majorKey

            val workIdentity = group.introIdentity()
            var compositionSections = lookupCompositionCache(group, workIdentity, prefs.cacheEnabled)
            val moveTexts = HashMap<Int, String>(group.items.size)
            for (idx in group.items.indices) {
                val m = lookupMovementCache(group, idx, workIdentity, prefs.cacheEnabled)
                if (!m.isNullOrBlank()) moveTexts[idx] = m
            }

            val needComp = compositionSections.isEmpty()
            val needCurrentMove = moveTexts[group.currentIndex].isNullOrBlank()
            val missingIndices = if (needComp || needCurrentMove) {
                group.items.indices.filter { moveTexts[it].isNullOrBlank() }
            } else {
                emptyList()
            }

            if (needComp || missingIndices.isNotEmpty()) {
                prep.markRequesting()
                val trackTags = withContext(Dispatchers.IO) {
                    group.items.map { readTrackId3(it.song) }
                }
                val compId3 = resolveCompositionId3(group.majorTitle, trackTags)
                val encoded = encodeIntroJsonRequest(
                    composition = compId3,
                    needComposition = needComp,
                    missingMovements = missingIndices.map { idx -> idx to group.items[idx].minorTitle },
                )
                val sysPrompt = buildIntroJsonSystemPrompt(
                    outputSpecPrompt = prefs.outputSpecPrompt,
                    compositionPrompt = prefs.compositionPrompt,
                    movementPrompt = prefs.movementPrompt,
                    hasMovements = missingIndices.isNotEmpty(),
                    needComposition = needComp,
                )
                prep.userInput = encoded.userJson
                prep.modelLabel = baseModel + if (needComp) " · 作品+乐章" else " · 乐章"

                val parsed = callLlmJson(
                    sysPrompt,
                    encoded.userJson,
                    needComposition = needComp,
                    currentMovementId = encoded.idToMovementIndex.entries
                        .firstOrNull { it.value == group.currentIndex }?.key,
                )

                if (sessionCompositionKey != majorKey) {
                    clearSessionRamCache()
                    sessionCompositionKey = majorKey
                }
                val cacheEntries = mutableListOf<SongIntroCacheDb.Entry>()
                if (needComp) {
                    compositionSections = parsed.sections
                    sessionCompositionIntros[workIdentity] = compositionSections
                    if (prefs.cacheEnabled) {
                        cacheEntries += SongIntroCacheDb.Entry(
                            group.majorTitle, IntroKind.DETAILED, encodeIntroSections(compositionSections), baseModel,
                            identity = workIdentity,
                        )
                    }
                }
                for ((id, text) in parsed.movements) {
                    val idx = encoded.idToMovementIndex[id] ?: continue
                    val entry = group.items.getOrNull(idx) ?: continue
                    moveTexts[idx] = text
                    sessionMovementIntros[group.movementIdentity(idx, workIdentity)] = text
                    if (prefs.cacheEnabled) {
                        cacheEntries += SongIntroCacheDb.Entry(
                            entry.song.title, IntroKind.BRIEF, text, baseModel,
                            movementTitle = entry.minorTitle,
                            movementIndex = idx,
                            identity = group.movementIdentity(idx, workIdentity),
                        )
                    }
                }
                if (cacheEntries.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        runCatching { cache?.putRequest(group.majorTitle, cacheEntries) }
                    }
                }
            } else {
                prep.userInput = group.currentMinor.song.title
                prep.modelLabel = "缓存 · 作品+乐章"
            }

            val movement = moveTexts[group.currentIndex]
                ?: throw IllegalStateException("模型未返回当前乐章的介绍")
            emitComposition(prep, compositionSections, majorKey.encodeForStore())
            for (sentence in splitSentencesForTts(movement)) prep.emitSentence(sentence)
            prep.finish(null)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            prep.finish(t)
        }
    }

    private fun emitComposition(prep: PreparedIntro, sections: List<IntroSection>, workScope: String) {
        val composer = sections.introComposer()
        for (section in sections.distinctBy { it.topic(composer, workScope) }) {
            val topic = section.topic(composer, workScope)
            for (sentence in splitSentencesForTts(section.text)) prep.emitSentence(sentence, topic)
        }
    }

    private fun normalizedIdentity(vararg fields: String): String {
        val json = Gson().toJson(fields.map { it.trim().lowercase(Locale.ROOT) })
        return MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun Song.introIdentity(): String =
        if (artist.isBlank() || album.isBlank()) normalizedIdentity("track", title, artist, album, id)
        else normalizedIdentity("track", title, artist, album)

    private fun MajorGroup.introIdentity(): String =
        normalizedIdentity("work", majorTitle, *items.map { it.song.introIdentity() }.toTypedArray())

    private fun MajorGroup.movementIdentity(index: Int, workIdentity: String): String =
        normalizedIdentity("movement", workIdentity, index.toString(), items[index].minorTitle)

    private suspend fun lookupCompositionCache(
        group: MajorGroup,
        workIdentity: String,
        cacheEnabled: Boolean,
    ): List<IntroSection> {
        val title = group.majorTitle.trim()
        if (sessionCompositionKey == group.majorKey) {
            sessionCompositionIntros[workIdentity]?.let { return it }
        }
        return readCompositionCache(title, workIdentity, cacheEnabled)
    }

    private suspend fun readCompositionCache(title: String, identity: String, cacheEnabled: Boolean): List<IntroSection> {
        if (!cacheEnabled || title.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            runCatching { decodeIntroSections(cache?.get(title, IntroKind.DETAILED, identity)) }
                .getOrDefault(emptyList())
        }
    }

    private suspend fun lookupMovementCache(
        group: MajorGroup,
        index: Int,
        workIdentity: String,
        cacheEnabled: Boolean,
    ): String? {
        val title = group.items[index].song.title.trim()
        val identity = group.movementIdentity(index, workIdentity)
        if (title.isEmpty()) return null
        if (sessionCompositionKey == group.majorKey) {
            sessionMovementIntros[identity]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (!cacheEnabled) return null
        return withContext(Dispatchers.IO) {
            runCatching { cache?.get(title, IntroKind.BRIEF, identity) }.getOrNull()
        }
    }

    private fun readTrackId3(song: Song): TrackId3 {
        val sortKey = song.path.takeIf { it.isNotBlank() }?.let { File(it).name }?.ifBlank { song.path }
            ?: song.title.ifBlank { song.id }
        var artist = song.artist.trim()
        var album = song.album.trim()
        var composer = song.composer.trim()
        var albumArtist = ""

        if (song.path.isNotBlank()) {
            val f = File(song.path)
            if (f.isFile) {
                runCatching {
                    val tag = AudioFileIO.read(f).tag
                    if (tag != null) {
                        val aa = tag.getFirst(FieldKey.ALBUM_ARTIST).trim()
                        if (aa.isNotEmpty()) albumArtist = aa
                        if (composer.isEmpty()) composer = tag.getFirst(FieldKey.COMPOSER).trim()
                        if (artist.isEmpty()) artist = tag.getFirst(FieldKey.ARTIST).trim()
                        if (album.isEmpty()) album = tag.getFirst(FieldKey.ALBUM).trim()
                    }
                }
            }
        } else if (song.streamUrl.startsWith("content://")) {
            val mmr = MediaMetadataRetriever()
            try {
                runCatching {
                    mmr.setDataSource(appContext, Uri.parse(song.streamUrl))
                    val aa = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim().orEmpty()
                    if (aa.isNotEmpty()) albumArtist = aa
                    if (composer.isEmpty()) {
                        composer = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER)?.trim().orEmpty()
                    }
                    if (artist.isEmpty()) {
                        artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim().orEmpty()
                    }
                    if (album.isEmpty()) {
                        album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim().orEmpty()
                    }
                }
            } finally {
                runCatching { mmr.release() }
            }
        }

        return TrackId3(
            sortKey = sortKey,
            title = song.title.trim(),
            artist = artist,
            album = album,
            composer = composer,
            albumArtist = albumArtist,
        )
    }

    private suspend fun consumeIntro(
        prep: PreparedIntro,
        lowerMusic: Boolean,
        musicOverride: IntroMusicControl? = null,
        prelude: List<String> = emptyList(),
        waitHint: String? = null,
    ) {
        val ctrl = musicOverride ?: music
        val wasPlaying = if (lowerMusic) ctrl?.isPlaying() == true else false
        var pausedByIntro = false
        var duckedByIntro = false
        suspend fun ensureLowered() {
            if (!lowerMusic || pausedByIntro || duckedByIntro || !wasPlaying) return
            if (ctrl?.duckForIntro() == true) {
                duckedByIntro = true
            } else {
                ctrl?.pause()
                pausedByIntro = true
            }
        }

        val sentences = prep.attachConsumer()
        var spoken = 0
        var skippedSection = false
        val playedTopics = mutableSetOf<IntroTopic>()
        val failedTopics = mutableSetOf<IntroTopic>()
        val topicDecisions = mutableMapOf<IntroTopic, Boolean>()
        val introVersion = compositionVersion
        val spokenText = StringBuilder()

        try {
            val repeatIntervalMinutes = store.songIntroPrefs.first().repeatIntervalMinutes
            withIntroStream { stream ->
                if (prelude.isNotEmpty() || waitHint != null) {
                    val ttsPrefs = prep.ttsPrefs ?: tts.resolvePrefs().first
                    for (s in prelude) {
                        if (!isSpeakable(s)) continue
                        ensureLowered()
                        publishState(busy = true, speaking = true)
                        stream.append(s, ttsPrefs)
                    }
                    if (waitHint != null && !prep.producerDone.isCompleted && isSpeakable(waitHint)) {
                        ensureLowered()
                        publishState(busy = true, speaking = true)
                        stream.append(waitHint, ttsPrefs)
                    }
                }
                for ((s, topic) in sentences) {
                    val shouldPlay = topic == null || topicDecisions.getOrPut(topic) {
                        shouldPlayIntroSection(
                            topicLastPlayedMs[topic], SystemClock.elapsedRealtime(), repeatIntervalMinutes,
                        )
                    }
                    if (!shouldPlay) {
                        skippedSection = true
                        continue
                    }
                    if (!isSpeakable(s)) {
                        spokenText.append(s)
                        continue
                    }
                    ensureLowered()
                    publishState(busy = true, speaking = true)
                    val ttsPrefs = prep.ttsPrefs ?: tts.resolvePrefs().first
                    spokenText.append(s)
                    val res = stream.append(s, ttsPrefs)
                    if (res.totalMs > 0) {
                        spoken++
                        if (topic != null) playedTopics.add(topic)
                    } else if (topic != null) {
                        failedTopics.add(topic)
                    }
                }
                prep.producerDone.await()
                prep.configMissingMessage?.let { msg ->
                    _events.emit(msg)
                    return@withIntroStream
                }
                stream.awaitPlayback()
                if (!stream.isAlive()) throw CancellationException()
                prep.error?.let { throw it }

                val finalText = spokenText.toString()
                if (introVersion == compositionVersion) {
                    val finishedAtMs = SystemClock.elapsedRealtime()
                    val oldestUsefulMs = finishedAtMs - INTRO_REPEAT_INTERVAL_OPTIONS.last() * 60_000L
                    topicLastPlayedMs.values.removeAll { it <= oldestUsefulMs }
                    for (topic in playedTopics - failedTopics) topicLastPlayedMs[topic] = finishedAtMs
                }
                if (spoken == 0 && (!skippedSection || finalText.isNotBlank())) {
                    _events.emit("没能生成介绍，请稍后重试")
                }
                runCatching {
                    log?.add(
                        SongIntroLogEntry(
                            timeMs = System.currentTimeMillis(),
                            model = prep.modelLabel,
                            input = prep.userInput,
                            result = finalText,
                        ),
                    )
                }
            }
        } catch (ce: CancellationException) {
            prep.cancel()
            // 中断也留一条记录：必须切到 NonCancellable，否则挂起写入会立刻再抛 CancellationException
            val recordedText = spokenText.toString()
            if (prep.userInput.isNotBlank() || recordedText.isNotEmpty()) {
                withContext(NonCancellable) {
                    runCatching {
                        log?.add(
                            SongIntroLogEntry(
                                timeMs = System.currentTimeMillis(),
                                model = prep.modelLabel,
                                input = prep.userInput,
                                result = recordedText,
                                interrupted = true,
                            ),
                        )
                    }
                }
            }
            throw ce
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() }
            runCatching {
                log?.add(
                    SongIntroLogEntry(
                        timeMs = System.currentTimeMillis(),
                        model = prep.modelLabel,
                        input = prep.userInput,
                        result = spokenText.toString(),
                        error = msg ?: "请检查网络与接口设置",
                    ),
                )
            }
            _events.emit(if (msg != null) "介绍失败：$msg" else "介绍失败，请检查网络与接口设置")
        } finally {
            if (duckedByIntro) {
                ctrl?.unduckAfterIntro()
            } else if (pausedByIntro && wasPlaying && ctrl?.isPlaying() == false) {
                ctrl.resume()
            }
        }
    }

    suspend fun fetchModels(): Result<List<String>> {
        val cfg = store.onlineLlmConfigs.first().first()
        if (cfg.endpoint.isBlank()) return Result.failure(IllegalStateException("请先填写接口地址"))
        return llm.models(cfg.endpoint, cfg.apiKey)
    }

    suspend fun testConnection(): Result<String> {
        val cfg = store.onlineLlmConfigs.first().first()
        if (cfg.endpoint.isBlank() || cfg.model.isBlank()) {
            return Result.failure(IllegalStateException("请先填写接口地址与模型"))
        }
        return llm.ping(cfg.endpoint, cfg.apiKey, cfg.model)
    }

    suspend fun refreshVoices() {
        val tp = store.unifiedTts.first()
        if (tp.isInternal) {
            _voices.value = MsVoices.ALL.map { v -> VoiceInfo(name = v.code, label = v.label()) }
            return
        }
        _voices.value = tts.systemVoices(tp.systemEnginePkg)
            .map { v ->
                val loc = v.locale
                val zh = loc.language == "zh" || loc.language == "cmn" || loc.language == "yue"
                VoiceInfo(
                    name = v.name,
                    label = "${v.name} · ${loc.getDisplayName(Locale.SIMPLIFIED_CHINESE)}${if (v.isNetworkConnectionRequired) " · 需联网" else ""}",
                ) to zh
            }
            .sortedWith(compareByDescending<Pair<VoiceInfo, Boolean>> { it.second }.thenBy { it.first.label })
            .map { it.first }
    }

    data class TtsEngineInfo(val packageName: String, val label: String)

    /** 系统全部 TTS 引擎（与电子书同款，默认排第一；worker 单例复用实例）。 */
    suspend fun listEngines(): List<TtsEngineInfo> =
        withContext(Dispatchers.IO) {
            tts.listSystemEngines()
                .map { TtsEngineInfo(it.packageName, it.label) }
        }

    suspend fun engineLabel(packageName: String): String {
        if (packageName.isBlank()) return "系统默认"
        return listEngines().firstOrNull { it.packageName == packageName }?.label ?: packageName
    }

    /** 切换引擎：存偏好、刷新该引擎的音色列表（实例由 worker 按需重建）。 */
    suspend fun selectEngine(packageName: String): Boolean {
        if (packageName == TTS_ENGINE_INTERNAL) {
            store.setIntroTtsEngine(packageName)
            refreshVoices()
            return true
        }
        if (packageName.isNotBlank()) {
            val ok = listEngines().any { it.packageName == packageName }
            if (!ok) {
                _events.emit("该语音引擎不可用")
                return false
            }
        }
        store.setIntroTtsEngine(packageName)
        refreshVoices()
        return true
    }

    fun testTts(sample: String) {
        if (_state.value.busy) {
            scope.launch { _events.emit("介绍播报中，请先停止再试听") }
            return
        }
        scope.launch {
            runCatching {
                val (tp, _) = tts.resolvePrefs()
                val s = tts.openStream(TtsOwner.INTRO)
                s.append(sample, tp)
                s.awaitDone()
            }.onFailure { _events.emit("试听失败：${it.message}") }
        }
    }
}

