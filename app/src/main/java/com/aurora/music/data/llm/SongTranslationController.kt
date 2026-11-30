package com.aurora.music.data.llm

import android.content.Context
import android.os.SystemClock
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AiTaskPrefs
import com.aurora.music.data.MAX_OUTPUT_TOKENS_LIMIT
import com.aurora.music.data.SettingsStore
import com.aurora.music.data.llm.service.LlmClient
import com.aurora.music.data.remote.LlmClient as OnlineLlmClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 曲库元数据翻译控制器。
 *
 * 界面只负责把「当前组合出来的文本」交给 [enqueue]；控制器去重、防抖、按后端
 * 批量切分，命中 SQLite 的直接返回，未命中的送给本地 / 在线模型。
 *
 * 本地模型引擎内部是串行的（LlmRuntime.generate 有 Mutex），所以本地批次顺序执行；
 * 在线模型最多 3 批并行。降级时按目标后端的批大小重新切分，不会把 200 条硬塞给本地。
 */
class SongTranslationController(
    context: Context,
    private val settings: SettingsStore,
    private val llmModels: com.aurora.music.data.llm.LlmModelStore,
    private val llmClient: LlmClient,
    private val onlineClient: OnlineLlmClient,
    private val db: SongTranslationDb,
    private val log: SongTranslationLogStore,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _busy = MutableStateFlow(false)
    /** 有排队或进行中的批次时为 true，顶栏显示转圈。 */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _translations = MutableStateFlow<Map<String, String>>(emptyMap())
    /** 当前目标语言的内存缓存；Compose 直接查表。 */
    val translations: StateFlow<Map<String, String>> = _translations.asStateFlow()

    private val _cacheReady = MutableStateFlow(false)
    /** 初次 / 换语言后的缓存加载是否完成；完成前不要入队，避免把已缓存的条目重翻。 */
    val cacheReady: StateFlow<Boolean> = _cacheReady.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _taskPrefs = MutableStateFlow(AiTaskPrefs())
    private val _multimodal = MutableStateFlow(SettingsStore.MultimodalPrefs())
    private val _targetLanguage = MutableStateFlow("简体中文")
    /** 当前目标语言；切换语言时界面会重新入队。 */
    val targetLanguage: StateFlow<String> = _targetLanguage.asStateFlow()

    private val pending = LinkedHashSet<String>()
    private val inFlight = HashSet<String>()
    private var drainJob: Job? = null
    /** 本地引擎一次只能跑一个请求；在线降级到本地时也要排队。 */
    private val localMutex = Mutex()

    init {
        scope.launch {
            settings.aiTaskPrefs(AiTaskId.SONG_NAME_TRANSLATION).collect { prefs ->
                _taskPrefs.value = prefs
                if (prefs.targetLanguage != _targetLanguage.value) {
                    // 先清空旧语言的命中表，再切语言；否则界面会在 reload 完成前
                    // 把旧译文当成新语言命中而跳过入队。
                    // 旧语言还在跑的批次也要取消，否则新语言入队会被 inFlight 挡住。
                    cancelWork()
                    _cacheReady.value = false
                    _translations.value = emptyMap()
                    _targetLanguage.value = prefs.targetLanguage
                    reloadCache()
                }
                updateLocalResidency()
            }
        }
        scope.launch {
            settings.multimodalPrefs.collect {
                _multimodal.value = it
                updateLocalResidency()
            }
        }
        scope.launch {
            llmModels.states.collect { updateLocalResidency() }
        }
        scope.launch {
            settings.songTranslationEnabled.collect { on ->
                _enabled.value = on
                if (!on) cancelWork()
                updateLocalResidency()
            }
        }
        scope.launch { reloadCache() }
    }

    fun toggle() {
        scope.launch { settings.setSongTranslationEnabled(!_enabled.value) }
    }

    fun clearNotice() {
        _notice.value = null
    }

    /** 命中当前目标语言的译文；未命中返回 null。 */
    fun peek(source: String): String? = _translations.value[source]

    /**
     * 界面出现文本时调用。只入队真正需要翻译的文本；已缓存 / 已在队列 / 正在请求的
     * 直接跳过。120ms 防抖把同一屏的元素聚成一批。
     */
    fun enqueue(texts: Collection<String>) {
        if (!_enabled.value || !_cacheReady.value) return
        val now = _translations.value
        var added = false
        synchronized(lock) {
            texts.forEach { raw ->
                val text = raw.trim()
                if (text.isEmpty() || text.length > 300) return@forEach
                if (text.none { it.isLetter() }) return@forEach
                if (now.containsKey(text) || _translations.value.containsKey(text)) return@forEach
                if (text in pending || text in inFlight) return@forEach
                pending.add(text)
                added = true
            }
        }
        if (added) {
            _busy.value = true
            scheduleDrain()
        }
    }

    private fun scheduleDrain() {
        synchronized(lock) {
            if (drainJob?.isActive == true) return
            drainJob = scope.launch {
                delay(DEBOUNCE_MS)
                try {
                    drain()
                } finally {
                    val more = synchronized(lock) {
                        drainJob = null
                        pending.isNotEmpty()
                    }
                    if (more) scheduleDrain() else _busy.value = false
                }
            }
        }
    }

    private suspend fun drain() {
        while (true) {
            val sources = synchronized(lock) {
                if (pending.isEmpty()) return
                val list = pending.toList()
                pending.clear()
                inFlight.addAll(list)
                list
            }
            val prefs = _taskPrefs.value
            val lang = _targetLanguage.value
            val (primary, fallback) = resolveRoutes(prefs)
            if (primary == null) {
                synchronized(lock) { sources.forEach { inFlight.remove(it) } }
                _notice.value = "没有可用的翻译模型。请到 设置 → AI智能 → 歌曲名翻译 选择本地或在线模型。"
                _busy.value = false
                // 没有后端时不要留着一个亮着的翻译模式，配好模型后再点一次。
                scope.launch { settings.setSongTranslationEnabled(false) }
                return
            }
            try {
                processChunks(sources, primary, fallback, lang)
            } finally {
                synchronized(lock) { sources.forEach { inFlight.remove(it) } }
            }
            if (synchronized(lock) { pending.isEmpty() }) {
                _busy.value = false
                return
            }
        }
    }

    private enum class BackendKind { LOCAL, ONLINE }

    /** 只有「回包不是可解析 JSON」才值得对半拆批；网络/鉴权错误拆了也没用。 */
    private class ParseFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

    private data class Route(
        val kind: BackendKind,
        val batchSize: Int,
        val label: String,
        val model: String,
        val build: (Int) -> TranslationBackend,
    )

    private suspend fun resolveRoutes(prefs: AiTaskPrefs): Pair<Route?, Route?> {
        val mm = settings.multimodalPrefs.first()
        val spec = if (prefs.localEnabled) llmModels.pickUsable(mm.modelId) else null
        val configs = settings.onlineLlmConfigs.first()
        val online = if (prefs.onlineEnabled) prefs.resolveOnline(configs) else null

        val local = spec?.let {
            Route(
                kind = BackendKind.LOCAL,
                batchSize = prefs.localBatchSize.coerceIn(5, 20),
                label = "本地 · ${it.shortTitle}",
                model = it.shortTitle,
            ) { count ->
                LocalTextBackend(
                    llmClient,
                    it,
                    LlmGenerationPrefs(
                        maxOutputTokens = maxTokensFor(count, mm.contextTokens, prefs),
                        contextTokens = mm.contextTokens,
                        temperature = prefs.temperature,
                        useGpu = mm.useGpu,
                    ),
                )
            }
        }
        val remote = online?.let { cfg ->
            Route(
                kind = BackendKind.ONLINE,
                batchSize = prefs.onlineBatchSize.coerceIn(50, 200),
                label = "在线 · ${cfg.name}",
                model = cfg.model,
            ) { count ->
                OnlineTextBackend(
                    appContext,
                    onlineClient,
                    cfg,
                    // 在线模型上下文未知；按输出上限的两倍计算，让设置里的 100k 能真正发出去。
                    maxTokensFor(count, MAX_OUTPUT_TOKENS_LIMIT * 2, prefs),
                    prefs.temperature,
                )
            }
        }
        return when {
            prefs.preferOnline && remote != null -> remote to local
            local != null -> local to remote
            remote != null -> remote to null
            else -> null to null
        }
    }

    private fun maxTokensFor(count: Int, contextTokens: Int, prefs: AiTaskPrefs): Int {
        val wanted = (64 + count * 48).coerceAtMost(MAX_OUTPUT_TOKENS_LIMIT)
        val floor = prefs.maxTokens.coerceAtLeast(256)
        val cap = (contextTokens / 2).coerceAtLeast(256)
        return maxOf(floor, wanted).coerceAtMost(cap)
    }

    private suspend fun processChunks(
        sources: List<String>,
        route: Route,
        fallback: Route?,
        lang: String,
    ) {
        val chunks = sources.chunked(route.batchSize)
        if (route.kind == BackendKind.ONLINE && chunks.size > 1) {
            coroutineScope {
                val sem = Semaphore(3)
                chunks.map { chunk ->
                    async {
                        sem.withPermit { processBatch(chunk, route, fallback, lang, allowSplit = true) }
                    }
                }.awaitAll()
            }
        } else {
            chunks.forEach { processBatch(it, route, fallback, lang, allowSplit = true) }
        }
    }

    private suspend fun processBatch(
        sources: List<String>,
        route: Route,
        fallback: Route?,
        lang: String,
        allowSplit: Boolean,
    ) {
        if (sources.isEmpty()) return
        val got = try {
            translateGuarded(route, sources, lang)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (t is ParseFailure && allowSplit && sources.size > 1) {
                val mid = sources.size / 2
                processBatch(sources.subList(0, mid), route, fallback, lang, allowSplit = false)
                processBatch(sources.subList(mid, sources.size), route, fallback, lang, allowSplit = false)
            } else if (fallback != null) {
                processChunks(sources, fallback, null, lang)
            }
            return
        }
        save(got, lang)
        if (got.isEmpty()) {
            if (fallback != null) processChunks(sources, fallback, null, lang)
            return
        }
        val missing = sources.filter { it !in got }
        if (missing.isEmpty()) return

        // 回包漏了少数 key：先在同一后端补一次，再考虑降级。
        val retry = try {
            translateGuarded(route, missing, lang)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyMap()
        }
        if (retry.isNotEmpty()) save(retry, lang)
        val stillMissing = missing.filter { it !in retry }
        if (stillMissing.isNotEmpty() && fallback != null) {
            processChunks(stillMissing, fallback, null, lang)
        }
    }

    private suspend fun translateGuarded(
        route: Route,
        sources: List<String>,
        lang: String,
    ): Map<String, String> =
        if (route.kind == BackendKind.LOCAL) {
            localMutex.withLock { translateOnce(route, sources, lang) }
        } else {
            translateOnce(route, sources, lang)
        }

    private suspend fun translateOnce(
        route: Route,
        sources: List<String>,
        lang: String,
    ): Map<String, String> {
        val (requestJson, keyToSource) = SongTranslationJson.encode(sources)
        val backend = route.build(sources.size)
        val t0 = SystemClock.elapsedRealtime()
        var raw = ""
        return try {
            raw = backend.translateJson(
                system = SongTranslationJson.systemPrompt(lang),
                user = requestJson,
                onReady = {},
                onToken = {},
            )
            val parsed = try {
                SongTranslationJson.parse(raw)
            } catch (t: Throwable) {
                throw ParseFailure(t.message ?: "回包不是可解析的 JSON", t)
            }
            val out = LinkedHashMap<String, String>()
            val parsedLower = parsed.entries.associate { it.key.lowercase() to it.value }
            keyToSource.forEach { (key, source) ->
                val translated = (parsed[key] ?: parsedLower[key.lowercase()])?.trim().orEmpty()
                if (translated.isNotEmpty()) out[source] = translated
            }
            log.record(
                SongTranslationLogEntry(
                    timeMs = System.currentTimeMillis(),
                    backend = route.label,
                    model = route.model,
                    targetLanguage = lang,
                    batchSize = sources.size,
                    parsedCount = out.size,
                    requestJson = requestJson,
                    responseJson = raw,
                    durationMs = SystemClock.elapsedRealtime() - t0,
                ),
            )
            out
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            log.record(
                SongTranslationLogEntry(
                    timeMs = System.currentTimeMillis(),
                    backend = route.label,
                    model = route.model,
                    targetLanguage = lang,
                    batchSize = sources.size,
                    requestJson = requestJson,
                    responseJson = raw,
                    error = t.message ?: "翻译失败",
                    durationMs = SystemClock.elapsedRealtime() - t0,
                ),
            )
            throw t
        }
    }

    private suspend fun save(results: Map<String, String>, lang: String) {
        if (results.isEmpty()) return
        withContext(Dispatchers.IO) { db.upsert(results, lang) }
        if (_targetLanguage.value == lang) {
            _translations.update { it + results }
        }
    }

    private suspend fun reloadCache() {
        val lang = _targetLanguage.value
        val loaded = runCatching {
            withContext(Dispatchers.IO) {
                db.all(lang).associate { it.source to it.translated }
            }
        }.getOrDefault(emptyMap())
        if (_targetLanguage.value == lang) {
            // 语言切换时 map 已经清空；reload 期间新完成的批次可能已写进 map，
            // 这里合并而不是覆盖，避免把刚到的译文又当成未命中。
            _translations.update { loaded + it }
            _cacheReady.value = true
        }
    }

    /** 只有真正可能用到本地模型时才让 :llm 保持心跳，在线-only 不拉起服务。 */
    private fun updateLocalResidency() {
        val prefs = _taskPrefs.value
        val localReady = prefs.localEnabled && llmModels.pickUsable(_multimodal.value.modelId) != null
        llmClient.setSongTranslationActive(_enabled.value && localReady)
    }

    private fun cancelWork() {
        synchronized(lock) {
            pending.clear()
            inFlight.clear()
            drainJob?.cancel()
            drainJob = null
        }
        _busy.value = false
    }

    suspend fun allEntries(): List<SongTranslationDb.Entry> =
        withContext(Dispatchers.IO) { db.all(_targetLanguage.value) }

    fun cachedCount(): Int = _translations.value.size

    fun cachedBytes(): Long = db.bytes()

    suspend fun updateTranslation(source: String, translated: String) {
        val lang = _targetLanguage.value
        withContext(Dispatchers.IO) { db.update(source, translated, lang) }
        _translations.update { it + (source to translated) }
    }

    suspend fun deleteTranslation(source: String) {
        withContext(Dispatchers.IO) { db.delete(source) }
        _translations.update { it - source }
    }

    suspend fun clearAll() {
        cancelWork()
        withContext(Dispatchers.IO) { db.clearAll() }
        _translations.value = emptyMap()
    }

    private companion object {
        const val DEBOUNCE_MS = 120L
    }
}
