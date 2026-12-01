package com.aurora.music.data.llm

import android.content.Context
import android.os.SystemClock
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AiTaskPrefs
import com.aurora.music.data.ComposedTitle
import com.aurora.music.data.MAX_OUTPUT_TOKENS_LIMIT
import com.aurora.music.data.SettingsStore
import com.aurora.music.data.composeTitle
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

    /**
     * 合并组标题：完整标题 → (major, minor)。界面拿到 merge 表时登记；
     * 两个部分的译文都到了就把合成结果按完整标题写进库，之后整标题不用再翻。
     * 只在内存，落库的是合成结果本身，重启后不需要重建。
     */
    private val composedTitles = HashMap<String, Pair<String, String>>()
    private var drainJob: Job? = null

    /** 整库批量翻译的进度：总量/已完成/是否在跑/是否在等模型。 */
    data class BulkTranslationState(
        val label: String,
        val total: Int,
        val done: Int,
        val running: Boolean,
        val waitingForModel: Boolean = false,
    )

    private val _bulk = MutableStateFlow<BulkTranslationState?>(null)
    /** 设置页「整库翻译」的进度；null = 没有跑过或已被取消。 */
    val bulk: StateFlow<BulkTranslationState?> = _bulk.asStateFlow()
    /** 当前批次要观察的 key（只统计这些文本的命中进度）。 */
    @Volatile private var bulkKeys: Set<String> = emptySet()
    /** 最近一次解析后端时是否没有可用模型；用于报错去重和进度状态。 */
    @Volatile private var backendMissing = false
    /** 上次因为“等模型”而重排队列的时间，3 秒节流。 */
    @Volatile private var lastPendingRetryMs = 0L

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
                    cancelBulk()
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
        // 在线模型配置变化（新增/编辑 Key、模型名）也要能把等模型时留下的队列接上。
        scope.launch {
            settings.onlineLlmConfigs.collect { retryPendingIfIdle() }
        }
        scope.launch {
            settings.songTranslationEnabled.collect { on ->
                _enabled.value = on
                if (!on) {
                    cancelWork()
                    cancelBulk()
                    // 关掉再打开时重新给一次“没有模型”的提示。
                    backendMissing = false
                } else {
                    // 打开翻译模式时先确认后端：没有模型也允许保持打开（缓存照常显示），
                    // 只弹一次报错，不再自动把开关关掉。
                    scope.launch {
                        if (resolveRoutes(_taskPrefs.value).first == null) notifyMissingBackend()
                    }
                }
                updateLocalResidency()
            }
        }
        // 缓存一变就刷新批量进度；不用轮询，批量任务只关心自己那批 key。
        scope.launch {
            _translations.collect { updateBulkProgress(it) }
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
                if (!isTranslatableText(text)) return@forEach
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

    /** 整库批量用：一次性登记所有合并组，只扫描一次合成表，避免逐条 N² 扫描。 */
    private fun registerComposedTitles(items: Collection<ComposedTitle>) {
        if (!_enabled.value || !_cacheReady.value || items.isEmpty()) return
        synchronized(lock) {
            val map = _translations.value
            items.forEach { item ->
                val full = item.full.trim()
                val major = item.major.trim()
                val minor = item.minor.trim()
                if (full.isEmpty() || major.isEmpty() || minor.isEmpty()) return@forEach
                if (full == major || full == minor) return@forEach
                if (!isTranslatableText(full) || !isTranslatableText(major) ||
                    !isTranslatableText(minor)
                ) {
                    return@forEach
                }
                if (map.containsKey(full)) return@forEach
                composedTitles[full] = major to minor
                // 完整标题由合成负责，别让批量队列把它也送去大模型。
                pending.remove(full)
            }
        }
        // 两个部分可能本来就在缓存里，立刻补一批合成。
        scope.launch { resolveComposed() }
    }

    /**
     * 合并组（major + minor）的完整标题：只登记关系并翻译两个部分，完整标题本身不发请求。
     * 两个部分的译文都到齐后由 [resolveComposed] 合成并按完整标题落库。
     */
    fun enqueueComposedTitle(fullTitle: String, major: String, minor: String) {
        if (!_enabled.value || !_cacheReady.value) return
        val full = fullTitle.trim()
        val mj = major.trim()
        val mn = minor.trim()
        if (full.isEmpty() || mj.isEmpty() || mn.isEmpty()) return
        if (full == mj || full == mn) return
        if (full.length > 300 || mj.length > 300 || mn.length > 300) return
        if (full.none { it.isLetter() } || mj.none { it.isLetter() } || mn.none { it.isLetter() }) return
        var added = false
        synchronized(lock) {
            if (_translations.value.containsKey(full)) return
            composedTitles[full] = mj to mn
            // 完整标题不单独翻：从排队里撤掉（已经在途的撤不掉，回来会覆盖合成值，可接受）。
            pending.remove(full)
            listOf(mj, mn).forEach { text ->
                if (_translations.value.containsKey(text)) return@forEach
                if (text in pending || text in inFlight) return@forEach
                pending.add(text)
                added = true
            }
        }
        if (added) {
            _busy.value = true
            scheduleDrain()
        }
        // 两个部分可能本来就在缓存里（同一批里先后到达），立刻尝试合成。
        scope.launch { resolveComposed() }
    }

    /**
     * 两个部分都命中当前语言时，把合成译文按完整标题写库。
     * 只插入不覆盖：大模型直接翻的、手工编辑过的条目永远保留。
     */
    private suspend fun resolveComposed() {
        val lang = _targetLanguage.value
        if (lang.isBlank() || !_cacheReady.value) return
        val ready = LinkedHashMap<String, String>()
        val obsolete = ArrayList<String>()
        synchronized(lock) {
            val map = _translations.value
            for ((full, parts) in composedTitles) {
                if (map.containsKey(full)) {
                    obsolete += full
                    continue
                }
                val major = map[parts.first] ?: continue
                val minor = map[parts.second] ?: continue
                ready[full] = composeTitle(major, minor)
            }
        }
        if (obsolete.isNotEmpty()) {
            synchronized(lock) { composedTitles.keys.removeAll(obsolete.toSet()) }
        }
        if (ready.isEmpty()) return
        // 写库失败就保留登记，下一批译文到达时再试。
        val written = runCatching {
            withContext(Dispatchers.IO) { db.insertOnly(ready, lang) }
        }.getOrNull() ?: return
        if (_targetLanguage.value == lang && written.isNotEmpty()) {
            _translations.update { it + written }
        }
        synchronized(lock) { composedTitles.keys.removeAll(ready.keys.toSet()) }
    }

    /**
     * 整库批量翻译：把计划里所有还没缓存的文本排进同一个队列，并按命中数推进度。
     * 会自动打开「在曲库显示译文」，这样结果立刻能显示出来。
     */
    fun startBulk(plan: BulkTextPlan) {
        scope.launch {
            if (!_enabled.value) {
                settings.setSongTranslationEnabled(true)
                _enabled.first { it }
            }
            if (!_cacheReady.value) _cacheReady.first { it }
            val lang = _targetLanguage.value
            if (lang.isBlank()) return@launch
            val cached = _translations.value
            val keys = LinkedHashSet<String>()
            plan.texts.forEach { raw ->
                val text = raw.trim()
                if (!isTranslatableText(text) || cached.containsKey(text)) return@forEach
                keys += text
            }
            bulkKeys = keys
            _bulk.value = BulkTranslationState(
                label = plan.label,
                total = keys.size,
                done = 0,
                running = keys.isNotEmpty(),
            )
            // 两个部分本来就缓存着时，登记后立刻合成完整标题。
            registerComposedTitles(plan.composed)
            if (keys.isNotEmpty()) enqueue(keys)
            updateBulkProgress(_translations.value)
        }
    }

    /** 停止整库批量翻译：撤掉还没开跑的条目，已在途的最小批次会照常完成并入库。 */
    fun cancelBulk() {
        val keys = bulkKeys
        bulkKeys = emptySet()
        _bulk.value = null
        if (keys.isEmpty()) return
        synchronized(lock) {
            pending.removeAll(keys)
            if (pending.isEmpty() && inFlight.isEmpty()) _busy.value = false
        }
    }

    /** 进度 = 这批 key 里已经出现在当前语言缓存中的数量；缓存一变就会被调用。 */
    private fun updateBulkProgress(map: Map<String, String>) {
        val state = _bulk.value ?: return
        val done = if (bulkKeys.isEmpty()) 0 else bulkKeys.count { map.containsKey(it) }
        _bulk.value = when {
            done >= state.total -> state.copy(done = done, running = false, waitingForModel = false)
            state.done == done -> state
            else -> state.copy(done = done)
        }
    }

    /** 队列空闲但还没翻完：停掉进度、标记是否在等模型；已经没有模型了就不再自动重试。 */
    private fun finishBulkIfIdle() {
        val state = _bulk.value ?: return
        if (state.done < state.total) {
            _bulk.value = state.copy(running = false, waitingForModel = backendMissing)
        }
    }

    /** 没有可用模型：只弹一次报错，绝不关闭翻译开关；缓存里的译文继续显示。 */
    private fun notifyMissingBackend() {
        if (!backendMissing) {
            backendMissing = true
            _notice.value = MISSING_BACKEND_NOTICE
        }
        _bulk.update { it?.copy(running = false, waitingForModel = it.done < it.total) }
    }

    private fun markBackendAvailable() {
        backendMissing = false
        _bulk.update { state ->
            if (state != null && state.waitingForModel && state.done < state.total) {
                state.copy(running = true, waitingForModel = false)
            } else {
                state
            }
        }
    }

    private fun isTranslatableText(text: String): Boolean =
        text.isNotEmpty() && text.length <= 300 && text.any { it.isLetter() }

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
                    // 没模型时 pending 特意保留：不能在这里立刻重排，否则会空转。
                    if (more && !backendMissing) {
                        scheduleDrain()
                    } else {
                        _busy.value = false
                        finishBulkIfIdle()
                    }
                }
            }
        }
    }

    private suspend fun drain() {
        while (true) {
            if (synchronized(lock) { pending.isEmpty() }) {
                _busy.value = false
                return
            }
            val prefs = _taskPrefs.value
            val (primary, fallback) = resolveRoutes(prefs)
            if (primary == null) {
                // 条目留在 pending 里：等用户在设置里配好模型后自动继续，不丢队列。
                _busy.value = false
                notifyMissingBackend()
                return
            }
            markBackendAvailable()
            val lang = _targetLanguage.value
            val sources = synchronized(lock) {
                if (pending.isEmpty()) return
                val list = pending.toList()
                pending.clear()
                inFlight.addAll(list)
                list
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
            // 新一批里可能正好补齐某个合并组的两个部分，顺手合成完整标题。
            resolveComposed()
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
            // 启动 / 换语言后，登记过的合并组如果两个部分本来就在缓存里，立刻补合成条目。
            resolveComposed()
        }
    }

    /** 只有真正可能用到本地模型时才让 :llm 保持心跳，在线-only 不拉起服务。 */
    private fun updateLocalResidency() {
        val prefs = _taskPrefs.value
        val localReady = prefs.localEnabled && llmModels.pickUsable(_multimodal.value.modelId) != null
        llmClient.setSongTranslationActive(_enabled.value && localReady)
        retryPendingIfIdle()
    }

    /**
     * 配好模型后把「没模型时保留下来」的队列接着跑。
     * 模型状态可能频繁变化（下载进度等），这里做个 3 秒节流，避免反复解析后端。
     */
    private fun retryPendingIfIdle() {
        if (!_enabled.value || pending.isEmpty()) return
        if (drainJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPendingRetryMs < PENDING_RETRY_MS) return
        lastPendingRetryMs = now
        _busy.value = true
        scheduleDrain()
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

    /** 局域网同步写进新条目后调用：重读当前语言缓存，界面立刻看到译文。 */
    fun onExternalTranslationsChanged() {
        scope.launch { reloadCache() }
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
        const val PENDING_RETRY_MS = 3_000L
        const val MISSING_BACKEND_NOTICE =
            "没有可用的翻译模型。已缓存的译文仍会显示；要翻译新内容，请到 设置 → AI智能 → 歌曲名翻译 配置本地或在线模型。"
    }
}
