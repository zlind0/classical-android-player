package com.aurora.music.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.aurora.music.data.llm.LlmGenerationPrefs
import com.aurora.music.data.llm.LlmModelStore
import com.aurora.music.data.llm.service.LlmClient as LocalLlmClient
import com.aurora.music.data.remote.ChatMessage
import com.aurora.music.data.remote.LlmClient
import com.aurora.music.model.Song
import com.aurora.music.tts.MsVoices
import com.aurora.music.tts.TtsOwner
import com.aurora.music.tts.TtsWorker
import com.aurora.music.tts.isSpeakable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

enum class SongIntroMode { OFF, ONCE, ALWAYS_ON }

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
    val cacheEnabled: Boolean = false,
    val autoIntroOnManualSkip: Boolean = false,
    val prefetchLeadSec: Int = 60,
)

data class SongIntroState(
    val mode: SongIntroMode = SongIntroMode.OFF,
    val busy: Boolean = false,     // LLM 请求中或 TTS 朗读中
    val speaking: Boolean = false, // 已有声音在播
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

    /** 查询曲目所属大作品分组（未合并返回 null）。 */
    var majorGroupResolver: (suspend (Song) -> MajorGroup?)? = null

    private var job: Job? = null
    private var activeSongId: String = ""
    private var activeToken: Any? = null

    private var activeCompositionKey: MajorKey? = null
    private var compositionVersion: Long = 0L
    private var sessionCompositionKey: MajorKey? = null
    private val sessionCompositionIntros = HashMap<String, String>()
    private val sessionMovementIntros = HashMap<String, String>()
    private var groupUpdateJob: Job? = null
    private var prepared: PreparedIntro? = null

    init {
        // 常开模式持久化：重启后仍按上次的状态工作，否则设置里的自动介绍开关会静默失效。
        scope.launch {
            store.introAlwaysOn.collect { on ->
                val cur = _state.value.mode
                when {
                    on && cur != SongIntroMode.ALWAYS_ON ->
                        _state.value = _state.value.copy(mode = SongIntroMode.ALWAYS_ON)
                    !on && cur == SongIntroMode.ALWAYS_ON ->
                        _state.value = _state.value.copy(mode = SongIntroMode.OFF)
                    else -> Unit
                }
            }
        }
    }

    // ---- 预准备容器：支持后台 JSON 生成 + TTS 预热，切歌时无缝交接给朗读消费者 ----

    private inner class PreparedIntro(
        val song: Song,
        val compositionVersion: Long,
        private val warmTts: Boolean,
    ) {
        private val lock = Any()
        private val emittedSentences = ArrayList<String>()
        private var finished = false
        private var consumerChannel: Channel<String>? = null
        private val warmChannel = Channel<String>(Channel.UNLIMITED)

        val fullText = StringBuilder()
        var commitCompositionKey: MajorKey? = null
        var modelLabel: String = ""
        // 先用歌曲标题占位：若在生成请求前就被取消，日志也能记下是哪首，便于排查
        var userInput: String = song.title.trim()
        var ttsPrefs: UnifiedTtsPrefs? = null
        var configMissingMessage: String? = null
        var error: Throwable? = null

        val producerDone = CompletableDeferred<Unit>()
        var producerJob: Job? = null
        var warmJob: Job? = null

        fun emitSentence(sentence: String) {
            if (sentence.isEmpty()) return
            synchronized(lock) {
                emittedSentences.add(sentence)
                fullText.append(sentence)
                val consumer = consumerChannel
                if (consumer != null) {
                    consumer.trySend(sentence)
                } else if (warmTts) {
                    warmChannel.trySend(sentence)
                }
            }
        }

        fun finish(err: Throwable?) {
            error = err
            synchronized(lock) {
                finished = true
                consumerChannel?.close()
                warmChannel.close()
            }
            producerDone.complete(Unit)
        }

        fun attachConsumer(): Channel<String> {
            warmJob?.cancel()
            warmJob = null
            warmChannel.close()
            return synchronized(lock) {
                val ch = Channel<String>(Channel.UNLIMITED)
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
                finished = true
                consumerChannel?.close()
                warmChannel.close()
            }
            producerDone.complete(Unit)
        }
    }

    // ---- public API ----

    fun toggle(song: Song) {
        when (_state.value.mode) {
            SongIntroMode.OFF -> {
                if (song.id.isBlank()) return
                startManual(song, SongIntroMode.ONCE)
            }
            SongIntroMode.ONCE -> {
                // 不打断正在进行的一次性介绍，仅升级为常开，播完后保持 ON
                _state.value = _state.value.copy(mode = SongIntroMode.ALWAYS_ON)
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

    fun clearPrefetch() {
        prepared?.cancel()
        prepared = null
    }

    /** 常开模式下提前准备下一首曲目的介绍文本与 TTS 内存缓存。 */
    fun prefetchNext(song: Song) {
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
     */
    fun playTransitionIntro(song: Song, onFinished: (shouldResumeMusic: Boolean) -> Unit) {
        if (song.id.isBlank()) {
            onFinished(true)
            return
        }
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
        } else {
            clearPrefetch()
        }

        val token = Any()
        activeToken = token
        activeSongId = song.id
        _state.value = _state.value.copy(busy = true, speaking = false)

        job = scope.launch {
            var shouldResume = false
            try {
                prev?.cancelAndJoin()
                groupUpdateJob?.join()
                val prep = adopted ?: PreparedIntro(song, compositionVersion, warmTts = false).also { p ->
                    p.producerJob = scope.launch { produceIntro(p) }
                }
                consumeIntro(prep, lowerMusic = false)
                shouldResume = (activeToken === token)
            } catch (ce: CancellationException) {
                shouldResume = (activeToken === token)
                throw ce
            } finally {
                if (activeToken === token) activeToken = null
                activeSongId = ""
                val modeAfter = _state.value.mode
                _state.value = SongIntroState(mode = modeAfter, busy = false, speaking = false)
                onFinished(shouldResume)
            }
        }
    }

    /**
     * 下一首的介绍尚未生成完毕时调用：先让歌曲正常播放，等介绍生成完成后再暂停歌曲并播报，播完恢复播放。
     */
    fun playWhenReadyIntro(song: Song, musicControl: IntroMusicControl) {
        if (song.id.isBlank()) return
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
        } else {
            clearPrefetch()
        }

        activeSongId = song.id
        _state.value = _state.value.copy(busy = true, speaking = false)

        job = scope.launch {
            var prep: PreparedIntro? = null
            try {
                prev?.cancelAndJoin()
                groupUpdateJob?.join()
                val p = adopted ?: PreparedIntro(song, compositionVersion, warmTts = true).also { created ->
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
                activeSongId = ""
                val modeAfter = _state.value.mode
                _state.value = SongIntroState(mode = modeAfter, busy = false, speaking = false)
            }
        }
    }

    /** 只取消当前正在播报的介绍，保留常开模式（用户手动点播放或关闭自动介绍下的手动切歌）。 */
    fun cancelCurrentPlaybackOnly() {
        activeSongId = ""
        activeToken = null
        job?.cancel()
        job = null
        runCatching { tts.stop(TtsOwner.INTRO) }
        val keptMode = if (_state.value.mode == SongIntroMode.ALWAYS_ON) {
            SongIntroMode.ALWAYS_ON
        } else {
            SongIntroMode.OFF
        }
        _state.value = SongIntroState(mode = keptMode, busy = false, speaking = false)
    }

    /** 手动切歌但不自动介绍时调用：停掉当前播报、废除旧预准备、按新曲修正当前大作品上下文。 */
    fun onManualSkip(newSong: Song?) {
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
        if (activeCompositionKey == null && sessionCompositionKey == null) return
        groupUpdateJob = scope.launch {
            val group = majorGroupResolver?.invoke(newSong)
            val next = updateActiveCompositionOnManualSkip(group, activeCompositionKey)
            if (next != activeCompositionKey) {
                activeCompositionKey = next
                if (next == null) clearSessionRamCache()
                compositionVersion++
            } else if (group == null || group.majorKey != sessionCompositionKey) {
                clearSessionRamCache()
            }
        }
    }

    /** 中断本次播报并回到 OFF（含清空预准备）。 */
    fun cancel() {
        turnOffAlwaysOn()
    }

    /** 投屏接收端切歌时中断正在进行的介绍播报。 */
    fun onSongChanged(songId: String) {
        if (!_state.value.busy) return
        if (songId.isNotBlank() && songId == activeSongId) return
        cancelCurrentPlaybackOnly()
    }

    private fun clearSessionRamCache() {
        sessionCompositionKey = null
        sessionCompositionIntros.clear()
        sessionMovementIntros.clear()
    }

    private fun clearActiveCompositionState() {
        if (activeCompositionKey != null || sessionCompositionKey != null) {
            activeCompositionKey = null
            clearSessionRamCache()
            compositionVersion++
        }
    }

    private fun turnOffAlwaysOn() {
        scope.launch { store.setIntroAlwaysOn(false) }
        // 保留 activeToken：若此时正好有过渡介绍把新曲按在 0:00，取消后其 finally 仍会恢复音乐播放
        activeSongId = ""
        clearPrefetch()
        val curBusy = _state.value.busy
        val hadJob = job != null
        _state.value = SongIntroState(mode = SongIntroMode.OFF, busy = curBusy, speaking = _state.value.speaking)
        job?.cancel()
        job = null
        runCatching { tts.stop(TtsOwner.INTRO) }
        if (!curBusy || !hadJob) {
            _state.value = SongIntroState(mode = SongIntroMode.OFF)
        }
    }

    private fun startManual(song: Song, initialMode: SongIntroMode) {
        val prev = job
        job = null
        activeSongId = ""
        activeToken = null
        clearPrefetch()
        runCatching { tts.stop(TtsOwner.INTRO) }
        activeSongId = song.id
        _state.value = SongIntroState(mode = initialMode, busy = true, speaking = false)
        job = scope.launch {
            try {
                prev?.cancelAndJoin()
                groupUpdateJob?.join()
                val prep = PreparedIntro(song, compositionVersion, warmTts = false).also { p ->
                    p.producerJob = scope.launch { produceIntro(p) }
                }
                consumeIntro(prep, lowerMusic = true)
            } finally {
                activeSongId = ""
                val finalMode = when (_state.value.mode) {
                    SongIntroMode.ALWAYS_ON -> SongIntroMode.ALWAYS_ON
                    SongIntroMode.ONCE, SongIntroMode.OFF -> SongIntroMode.OFF
                }
                _state.value = SongIntroState(mode = finalMode, busy = false, speaking = false)
            }
        }
    }

    private suspend fun produceIntro(prep: PreparedIntro) {
        val prefs = store.songIntroPrefs.first()
        val task = store.aiTaskPrefs(AiTaskId.SONG_INTRO).first()
        val configs = store.onlineLlmConfigs.first()
        val mm = store.multimodalPrefs.first()
        val contexts = store.localLlmContextTokens.first()
        val online = task.resolveOnline(configs)
        val spec = llmModels.pickUsable(mm.modelId)
        val localEnabled = task.localEnabled && spec != null
        val onlineEnabled = task.onlineEnabled && online != null
        if (!localEnabled && !onlineEnabled) {
            prep.configMissingMessage = "请先到 设置 → AI智能 → 模型配置 → 歌曲介绍 配置本地或在线模型"
            prep.finish(null)
            return
        }
        val localPrefs = spec?.let {
            LlmGenerationPrefs(
                maxOutputTokens = task.maxTokens,
                contextTokens = contexts[it.id] ?: mm.contextTokens,
                temperature = task.temperature,
                useGpu = mm.useGpu,
            )
        }
        val (resolvedTtsPrefs, _) = tts.resolvePrefs()
        prep.ttsPrefs = resolvedTtsPrefs

        val baseModel = when {
            task.preferOnline && onlineEnabled -> "${online!!.name} · ${online.model}"
            localEnabled -> spec!!.shortTitle
            else -> "${online!!.name} · ${online.model}"
        }
        prep.startWarmWorker { prep.ttsPrefs ?: resolvedTtsPrefs }

        suspend fun callLlmJson(systemPrompt: String, userJson: String): String {
            val messages = listOf(
                ChatMessage("system", systemPrompt),
                ChatMessage("user", userJson),
            )

            suspend fun runOnline(): String {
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

            suspend fun runLocal(): String {
                val model = spec ?: throw IllegalStateException("本地模型未下载")
                val ctx = kotlinx.coroutines.currentCoroutineContext()
                return localLlm.generate(
                    spec = model,
                    prefs = localPrefs ?: throw IllegalStateException("本地推理参数缺失"),
                    messages = messages,
                    onToken = { ctx.ensureActive() },
                )
            }

            suspend fun withFallback(
                primary: suspend () -> String,
                fallback: suspend () -> String,
            ): String = try {
                primary()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                fallback()
            }

            return withContext(Dispatchers.IO) {
                if (task.preferOnline && onlineEnabled) {
                    if (!localEnabled) runOnline() else withFallback(::runOnline, ::runLocal)
                } else if (localEnabled) {
                    if (!onlineEnabled) runLocal() else withFallback(::runLocal, ::runOnline)
                } else {
                    runOnline()
                }
            }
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
                // 单曲（无 movement）：统一走只含 composition 的 JSON，读写 DETAILED 缓存
                val cacheKey = prep.song.title.trim()
                val cached = if (prefs.cacheEnabled && cacheKey.isNotEmpty()) {
                    withContext(Dispatchers.IO) { runCatching { cache?.get(cacheKey, IntroKind.DETAILED) }.getOrNull() }
                } else {
                    null
                }
                if (!cached.isNullOrBlank()) {
                    prep.modelLabel = "缓存"
                    prep.userInput = cacheKey
                    prep.commitCompositionKey = null
                    for (s in splitSentencesForTts(cached)) prep.emitSentence(s)
                    prep.finish(null)
                    return
                }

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

                val raw = callLlmJson(sysPrompt, encoded.userJson)
                val parsed = parseIntroJsonResponse(raw)
                val text = parsed.composition?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("模型未返回作品介绍")
                if (prefs.cacheEnabled && cacheKey.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        runCatching { cache?.put(cacheKey, IntroKind.DETAILED, text, baseModel) }
                    }
                }
                prep.commitCompositionKey = null
                for (s in splitSentencesForTts(text)) prep.emitSentence(s)
                prep.finish(null)
                return
            }

            // 套曲（composition + movements）：一次 JSON 请求全部生成，各自入 DETAILED / BRIEF 缓存
            val majorKey = group.majorKey
            val includeComposition = (activeCompositionKey != majorKey)

            var compText = lookupCompositionCache(group.majorTitle, majorKey, prefs.cacheEnabled)
            val moveTexts = HashMap<Int, String>(group.items.size)
            for ((idx, entry) in group.items.withIndex()) {
                val m = lookupMovementCache(entry.song.title, majorKey, prefs.cacheEnabled)
                if (!m.isNullOrBlank()) moveTexts[idx] = m
            }

            val needComp = includeComposition && compText.isNullOrBlank()
            val needCurrentMove = moveTexts[group.currentIndex].isNullOrBlank()
            val missingIndices = if (needComp || needCurrentMove) {
                group.items.indices.filter { moveTexts[it].isNullOrBlank() }
            } else {
                emptyList()
            }

            if (needComp || missingIndices.isNotEmpty()) {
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
                prep.modelLabel = baseModel + if (includeComposition) " · 作品+乐章" else " · 乐章"

                val raw = callLlmJson(sysPrompt, encoded.userJson)
                val parsed = parseIntroJsonResponse(raw)

                if (sessionCompositionKey != majorKey) {
                    clearSessionRamCache()
                    sessionCompositionKey = majorKey
                }
                if (!parsed.composition.isNullOrBlank()) {
                    compText = parsed.composition
                    sessionCompositionIntros[group.majorTitle.trim()] = parsed.composition
                    if (prefs.cacheEnabled) {
                        withContext(Dispatchers.IO) {
                            runCatching { cache?.put(group.majorTitle, IntroKind.DETAILED, parsed.composition, baseModel) }
                        }
                    }
                }
                for ((id, text) in parsed.movements) {
                    val idx = encoded.idToMovementIndex[id] ?: continue
                    val entry = group.items.getOrNull(idx) ?: continue
                    moveTexts[idx] = text
                    sessionMovementIntros[entry.song.title.trim()] = text
                    if (prefs.cacheEnabled) {
                        withContext(Dispatchers.IO) {
                            runCatching { cache?.put(entry.song.title, IntroKind.BRIEF, text, baseModel) }
                        }
                    }
                }
            } else {
                prep.userInput = if (includeComposition) {
                    "${group.majorTitle}\n${group.currentMinor.minorTitle}"
                } else {
                    group.currentMinor.song.title
                }
                prep.modelLabel = if (includeComposition) "缓存 · 作品+乐章" else "缓存 · 乐章"
            }

            val finalText = composePlaybackText(
                compositionText = compText,
                movementText = moveTexts[group.currentIndex],
                includeComposition = includeComposition,
            )
            if (finalText.isBlank()) {
                throw IllegalStateException("模型未返回当前乐章的介绍")
            }
            prep.commitCompositionKey = majorKey
            for (s in splitSentencesForTts(finalText)) prep.emitSentence(s)
            prep.finish(null)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            prep.finish(t)
        }
    }

    private suspend fun lookupCompositionCache(
        majorTitle: String,
        majorKey: MajorKey,
        cacheEnabled: Boolean,
    ): String? {
        val k = majorTitle.trim()
        if (k.isEmpty()) return null
        if (sessionCompositionKey == majorKey) {
            sessionCompositionIntros[k]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (!cacheEnabled) return null
        return withContext(Dispatchers.IO) {
            runCatching { cache?.get(k, IntroKind.DETAILED) }.getOrNull()
        }
    }

    private suspend fun lookupMovementCache(
        songTitle: String,
        majorKey: MajorKey,
        cacheEnabled: Boolean,
    ): String? {
        val k = songTitle.trim()
        if (k.isEmpty()) return null
        if (sessionCompositionKey == majorKey) {
            sessionMovementIntros[k]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (!cacheEnabled) return null
        return withContext(Dispatchers.IO) {
            runCatching { cache?.get(k, IntroKind.BRIEF) }.getOrNull()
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
        val spokenText = StringBuilder()

        try {
            val stream = tts.openStream(TtsOwner.INTRO)
            try {
                for (s in sentences) {
                    if (!isSpeakable(s)) {
                        spokenText.append(s)
                        continue
                    }
                    ensureLowered()
                    _state.value = _state.value.copy(busy = true, speaking = true)
                    val ttsPrefs = prep.ttsPrefs ?: tts.resolvePrefs().first
                    spokenText.append(s)
                    val res = stream.append(s, ttsPrefs)
                    if (res.totalMs > 0) spoken++
                }
                prep.producerDone.await()
                prep.configMissingMessage?.let { msg ->
                    _events.emit(msg)
                    return
                }
                stream.awaitDone()
                if (!stream.isAlive()) throw CancellationException()
                prep.error?.let { throw it }

                val finalText = prep.fullText.toString().ifBlank { spokenText.toString() }
                if (spoken == 0 && prep.error == null) {
                    _events.emit("没能生成介绍，请稍后重试")
                } else if (finalText.isNotBlank()) {
                    val nextKey = prep.commitCompositionKey
                    if (nextKey == null) {
                        clearActiveCompositionState()
                    } else if (activeCompositionKey != nextKey) {
                        activeCompositionKey = nextKey
                        compositionVersion++
                    }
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
            } finally {
                // 释放 TTS 串行闸门：intro 与听书共用一条队列，永不同时发声。
                stream.close()
            }
        } catch (ce: CancellationException) {
            prep.cancel()
            // 中断也留一条记录：必须切到 NonCancellable，否则挂起写入会立刻再抛 CancellationException
            val recordedText = prep.fullText.toString().ifBlank { spokenText.toString() }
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

