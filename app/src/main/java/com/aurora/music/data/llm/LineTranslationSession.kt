package com.aurora.music.data.llm

import android.os.SystemClock
import android.util.Log
import com.aurora.music.data.llm.service.LlmLoadStatus
import com.aurora.music.data.subtitle.SubtitleCue
import com.aurora.music.data.subtitle.SubtitleStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「读取字幕文字」模式的翻译调度器。
 *
 * 字幕是唯一输入源：本类不碰音频，只按字幕条（`SubtitleCue`）批量发 JSON 请求，
 * 一行字幕对应一行译文。译文和字幕存在同一个章节 JSON 里（[SubtitleStore]），
 * 与「直接听音频」模式的 `translation_cache.db` 完全隔离。
 *
 * 批量：唯一的触发条件是「当前播放位置之后就绪（已译/已放弃）的连续行数」低于
 * 「每次请求行数」——只要低于，就立刻把后面待翻的字幕收一批推过去，ASR 产出多少
 * 翻多少，不等时间窗、不等凑满一批。批次返回后逐行落盘，界面立刻能看到当前行。
 *
 * 当前行还没有译文时，界面显示该行原文（[TranslationLineView.translated] = false）。
 */
class LineTranslationSession(
    private val cuesProvider: () -> List<SubtitleCue>,
    private val backend: TranslationBackend,
    private val targetLanguage: String,
    /** 每次请求最多几行；同时也是要维持的「后续」行数。 */
    private val linesPerRequest: Int = 12,
    /** 每次请求的字符上限。 */
    private val charLimit: Int = 1000,
    private val subtitleStore: SubtitleStore,
    private val bookId: String,
    private val chapterKey: String,
    /** 本章 ASR 是否已经到结尾：到结尾后不足半批的行也要发出去。 */
    private val atEndProvider: () -> Boolean = { false },
    /** 仅调试信息：字幕管线已经识别到的章节秒。 */
    private val processedUntilProvider: () -> Double = { 0.0 },
    private val log: TranslationLogStore? = null,
    private val contextLabel: String = "",
) : TranslationController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val position = MutableStateFlow(0f)
    private val _state = MutableStateFlow(
        TranslationUiState(modelTitle = backend.modelTitle, lineMode = true),
    )
    override val state: StateFlow<TranslationUiState> = _state.asStateFlow()

    /** cueKey -> 译文（当前模型/语言下确认可用）。 */
    private val cache = ConcurrentHashMap<String, String>()

    /** cueKey -> 磁盘里的条目；cue 后到时也能按需提升进 [cache]。 */
    private val stored = ConcurrentHashMap<String, SubtitleStore.TranslationEntry>()

    private val failed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private var gotPosition = false
    private var loopJob: Job? = null
    private var workerJob: Job? = null

    @Volatile
    private var workerBatch: List<SubtitleCue>? = null

    /** 调试信息：最近一次规划结果（可用行数、首行起点、等待原因）。 */
    @Volatile
    private var lastPlan = LinePlan()

    /** 调试信息：最近一次请求包含几行。 */
    @Volatile
    private var lastBatchLines = 0

    /** 调试信息：本批已生成的 token 数和实时 tok/s（每次回调 ≈ 一个 token）。 */
    @Volatile
    private var liveTokens = 0

    @Volatile
    private var liveTokensPerSec = 0.0

    private val language: String get() = targetLanguage.ifBlank { "简体中文" }

    private val maxLines: Int get() = linesPerRequest.coerceIn(MIN_LINES, MAX_LINES)
    private val maxChars: Int get() = charLimit.coerceIn(MIN_CHARS, MAX_CHARS)

    override fun start() {
        if (loopJob != null) return
        // 点开翻译就开始加载模型，不等第一条字幕。
        backend.prepare()
        loopJob = scope.launch {
            loadStored()
            runLoop()
        }
    }

    override fun update(positionSec: Float) {
        gotPosition = true
        val prev = position.value
        position.value = positionSec
        // 拖动进度条 / 跳转后，正在跑的批次如果离新位置很远就丢掉，别让本地模型串行堵住。
        if (abs(positionSec - prev) > SEEK_JUMP_SEC) {
            failed.clear()
            val batch = workerBatch
            if (batch != null && batch.none { positionSec >= it.start - 1 && positionSec <= it.end + 1 }) {
                cancelWorker()
            }
        }
    }

    override fun close() {
        loopJob?.cancel()
        workerJob?.cancel()
        loopJob = null
        workerJob = null
        scope.cancel()
    }

    private suspend fun loadStored() {
        val all = withContext(Dispatchers.IO) {
            runCatching { subtitleStore.translations(bookId, chapterKey) }.getOrDefault(emptyMap())
        }
        stored.putAll(all)
        LlmDebug.i(
            TAG,
            "loaded ${all.size} stored lines key=${backend.generatorKey} lang=$language",
        )
    }

    private suspend fun runLoop() {
        while (scope.isActive) {
            if (!backend.isActive) {
                delay(500)
                continue
            }
            if (!gotPosition) {
                delay(200)
                continue
            }
            val cues = cuesProvider()
            val idx = cueIndexAt(cues, position.value)
            if (idx < 0) {
                val load = backend.loadStatus
                publish(
                    when {
                        load == LlmLoadStatus.ERROR -> TranslationStatus.ERROR
                        load == LlmLoadStatus.LOADING -> TranslationStatus.LOADING
                        else -> TranslationStatus.WAITING
                    },
                    when {
                        load == LlmLoadStatus.ERROR -> backend.loadMessage.ifBlank { "模型加载失败" }
                        load == LlmLoadStatus.LOADING -> "正在加载模型…"
                        cues.isEmpty() -> "正在准备字幕…"
                        else -> "等待下一句…"
                    },
                )
                delay(250)
                continue
            }
            publishView(cues, idx)
            if (workerJob?.isActive != true) {
                // 唯一触发条件：后续就绪行数低于一批，就把后面待翻的行推一批过去。
                val plan = LineBatchPlanner.plan(
                    cues = cues,
                    fromIndex = idx,
                    maxLines = maxLines,
                    maxChars = maxChars,
                    targetAhead = maxLines,
                    atEnd = atEndProvider(),
                    isTranslated = { translationOf(it) != null },
                    isFailed = { keyOf(it) in failed },
                )
                lastPlan = plan
                if (plan.ready) startWorker(plan.cues)
            }
            delay(250)
        }
    }

    private fun startWorker(batch: List<SubtitleCue>) {
        workerJob?.cancel()
        workerBatch = batch
        lastBatchLines = batch.size
        val ids = promptIds(batch)
        val entries = batch.indices.map { ids[it] to batch[it] }
        val lines = batch.mapIndexed { i, cue -> TranslationJson.Line(ids[i], cue.text) }
        val requestJson = TranslationJson.encode(language, lines)
        val t0 = SystemClock.elapsedRealtime()
        liveTokens = 0
        liveTokensPerSec = 0.0
        publish(TranslationStatus.GENERATING, "正在翻译字幕…")
        val job = scope.launch {
            try {
                val raw = backend.translateJson(
                    prompt = TranslationJson.prompt(language),
                    inputJson = requestJson,
                    onReady = {
                        if (workerBatch === batch) publish(TranslationStatus.GENERATING, "正在翻译字幕…")
                    },
                    // 每个回调 ≈ 一个 token（本地 SSE 一 token 一回调；在线是流式增量）。
                    onToken = {
                        val n = ++liveTokens
                        val elapsed = SystemClock.elapsedRealtime() - t0
                        liveTokensPerSec = n * 1000.0 / elapsed.coerceAtLeast(1)
                    },
                )
                val first = runCatching { TranslationJson.parse(raw) }.getOrNull()
                val base = if (first.isNullOrEmpty()) translateIndividually(entries) else first
                if (base.isEmpty()) error("模型没有返回可用的 JSON")
                val missing = entries.filter { base[it.first] == null }
                val filled = if (missing.isEmpty()) base else base + translateIndividually(missing)

                val accepted = ArrayList<SubtitleStore.TranslationEntry>(batch.size)
                for ((i, cue) in batch.withIndex()) {
                    val key = keyOf(cue)
                    val text = filled[ids[i]]?.trim().orEmpty()
                    if (text.isBlank()) {
                        failed += key
                        continue
                    }
                    cache[key] = text
                    accepted += SubtitleStore.TranslationEntry(
                        cueKey = key,
                        sourceText = cue.text,
                        text = text,
                        lang = language,
                        // 只做记录：换模型不会让已有译文失效，只有换语言/原文变化才重译。
                        modelKey = backend.generatorKey,
                    )
                }
                if (accepted.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            subtitleStore.putTranslations(bookId, chapterKey, accepted)
                        }.onFailure {
                            Log.w(TAG, "persist ${accepted.size} lines failed", it)
                        }
                    }
                    accepted.forEach { stored[it.cueKey] = it }
                }
                recordLog(batch, requestJson, raw, accepted, "", t0)
                // 先收尾再刷新界面：此时这批已经不在执行，「提前翻译」状态应该消失。
                if (workerBatch === batch) workerBatch = null
                publishView(cuesProvider(), cueIndexAt(cuesProvider(), position.value))
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "batch translate failed", t)
                batch.forEach { failed += keyOf(it) }
                recordLog(batch, requestJson, "", emptyList(), t.message ?: "翻译失败", t0)
                publish(TranslationStatus.ERROR, t.message ?: "翻译失败")
            } finally {
                if (workerBatch === batch) workerBatch = null
            }
        }
        workerJob = job
    }

    /** 整体 JSON 解析失败 / 缺行时的兜底：逐行请求。 */
    private suspend fun translateIndividually(
        entries: List<Pair<String, SubtitleCue>>,
    ): Map<String, String> {
        val out = HashMap<String, String>()
        for ((id, cue) in entries) {
            val raw = runCatching {
                backend.translateJson(
                    prompt = TranslationJson.prompt(language),
                    inputJson = TranslationJson.encode(
                        language,
                        listOf(TranslationJson.Line(id, cue.text)),
                    ),
                    onReady = {},
                    onToken = {},
                )
            }.getOrNull() ?: continue
            val parsed = runCatching { TranslationJson.parse(raw) }.getOrNull() ?: continue
            parsed[id]?.let { out[id] = it }
        }
        return out
    }

    /**
     * 请求里的行 id：字幕在章节内的起始整秒（从 0 起），比 `startms-endms` 省
     * 好几个 token。同一秒里有多行时顺延到下一个空位，保证本批次内唯一。
     */
    private fun promptIds(batch: List<SubtitleCue>): List<String> {
        val used = HashSet<Int>()
        return batch.map { cue ->
            var sec = cue.start.toInt().coerceAtLeast(0)
            while (!used.add(sec)) sec++
            sec.toString()
        }
    }

    private fun publishView(cues: List<SubtitleCue>, idx: Int) {
        if (idx < 0) {
            publish(
                TranslationStatus.WAITING,
                if (cues.isEmpty()) "正在准备字幕…" else "等待下一句…",
            )
            return
        }
        val current = viewAt(cues, idx)
        val failedNow = keyOf(cues[idx]) in failed && !current.translated
        val working = workerBatch != null
        val status = when {
            current.translated -> TranslationStatus.READY
            working -> TranslationStatus.GENERATING
            failedNow -> TranslationStatus.ERROR
            else -> TranslationStatus.WAITING
        }
        var pending = 0
        var k = idx
        while (k < cues.size && pending < 99) {
            val cue = cues[k]
            if (cue.text.isNotBlank() && keyOf(cue) !in failed && translationOf(cue) == null) {
                pending++
            }
            k++
        }
        // 「已译 / 产出」：ASR 已经产出原文的行里，有多少行已经有当前语言的译文。
        var translated = 0
        var total = 0
        for (cue in cues) {
            if (cue.text.isBlank()) continue
            total++
            if (translationOf(cue) != null) translated++
        }
        // 「后续」：从播放位置往后连续就绪的行数，和调度用的是同一个数（失败行也算
        // 就绪，否则永远跨不过那一行，界面会和调度对不上）。
        var ahead = 0
        var ai = idx
        while (ai < cues.size) {
            val cue = cues[ai]
            if (cue.text.isBlank()) {
                ai++
                continue
            }
            val key = keyOf(cue)
            if (translationOf(cue) == null && key !in failed) break
            ahead++
            ai++
        }
        _state.value = TranslationUiState(
            status = status,
            message = when {
                current.translated -> ""
                status == TranslationStatus.GENERATING -> "正在翻译字幕…"
                failedNow -> "这一段翻译失败"
                else -> "等待翻译…"
            },
            modelTitle = backend.modelTitle,
            lineMode = true,
            previous = viewAt(cues, idx - 1),
            current = current,
            next = viewAt(cues, idx + 1),
            pendingLines = pending,
            batchLines = lastBatchLines,
            batchTokens = liveTokens,
            tokensPerSec = liveTokensPerSec,
            translatedLines = translated,
            totalLines = total,
            aheadLines = ahead,
            preTranslating = working,
            firstLineSec = lastPlan.firstStart,
            positionSec = position.value.toDouble(),
            lineLimit = maxLines,
            asrFrontierSec = processedUntilProvider(),
            waitReason = when {
                working -> "请求中"
                current.translated -> ""
                else -> lastPlan.waitReason
            },
        )
    }

    private fun viewAt(cues: List<SubtitleCue>, i: Int): TranslationLineView {
        if (i < 0 || i >= cues.size) return TranslationLineView()
        val cue = cues[i]
        val text = translationOf(cue)
        return if (text != null) {
            TranslationLineView(text, translated = true)
        } else {
            // 还没翻到这一行：先把原文显示出来。
            TranslationLineView(cue.text, translated = false)
        }
    }

    /**
     * 当前目标语言下这一行可用的译文。
     *
     * 只有「目标语言」和「原文」参与命中判断：换翻译模型不重译，继续用已有译文；
     * 换目标语言才重译并覆盖。想强制重译就手动清空文字翻译。
     */
    private fun translationOf(cue: SubtitleCue): String? {
        val key = keyOf(cue)
        cache[key]?.let { return it }
        val e = stored[key] ?: return null
        if (e.text.isBlank()) return null
        if (e.lang != language) return null
        if (e.sourceText != cue.text) return null
        cache[key] = e.text
        return e.text
    }

    private fun publish(status: TranslationStatus, message: String) {
        _state.value = _state.value.copy(
            status = status,
            message = message,
            modelTitle = backend.modelTitle,
            lineMode = true,
            batchLines = lastBatchLines,
            preTranslating = workerBatch != null,
        )
    }

    private fun cancelWorker() {
        workerJob?.cancel()
        workerJob = null
        workerBatch = null
    }

    private fun recordLog(
        batch: List<SubtitleCue>,
        requestJson: String,
        responseJson: String,
        accepted: List<SubtitleStore.TranslationEntry>,
        error: String,
        startedAt: Long,
    ) {
        val sink = log ?: return
        sink.record(
            TranslationLogEntry(
                timeMs = System.currentTimeMillis(),
                model = backend.modelTitle,
                mode = backend.modeLabel,
                audioMode = false,
                context = contextLabel,
                startSec = batch.first().start,
                endSec = batch.last().end,
                lineCount = batch.size,
                source = batch.joinToString("\n") { it.text },
                result = accepted.joinToString("\n") { it.text },
                requestJson = requestJson,
                responseJson = responseJson,
                error = error,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
            ),
        )
    }

    /** 当前正在念的那一句：最后一条已开始的 cue。 */
    private fun cueIndexAt(cues: List<SubtitleCue>, positionSec: Float): Int {
        if (cues.isEmpty()) return -1
        var lo = 0
        var hi = cues.size - 1
        var ans = -1
        val t = positionSec.toDouble()
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].start <= t) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun keyOf(cue: SubtitleCue): String = TranslationJson.keyOf(cue.start, cue.end)

    private companion object {
        const val TAG = "LineTranslationSession"

        const val MIN_LINES = 4
        const val MAX_LINES = 24
        const val MIN_CHARS = 200
        const val MAX_CHARS = 4000
        const val SEEK_JUMP_SEC = 2.5f
    }
}
