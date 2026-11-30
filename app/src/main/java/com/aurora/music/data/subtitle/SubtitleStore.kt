package com.aurora.music.data.subtitle

import android.content.Context
import com.google.gson.Gson
import java.io.File
import java.security.MessageDigest

/**
 * 字幕缓存：按 (书, 章节) 存 JSON，二次收听零延迟。
 *
 * 存的是「处理结果」而不是「生成到第几秒」：
 *  - [Cached.segments]：VAD 切出来的每个语音片段（含识别文本；没出字的片段 text 为空）。
 *    字幕条由这些片段重新切句得到，同一段音频不会因为拖动进度条被重复识别。
 *  - [Cached.spans]：已经解码 + 识别过的音频区间。跳着听时会形成多段区间，
 *    中间跳过去的空洞不会被算成已生成，回头再听时会重新生成。
 *
 * 位置：filesDir/subtitles/<bookHash>/<chapterHash>.json
 */
class SubtitleStore(private val context: Context) {

    data class Cached(
        val modelId: String,
        val segments: List<SubtitleSegment>,
        val spans: List<SubtitleCoverage.Span>,
        /** 读到章节音频末尾时的时间点；0 表示还没读到末尾。 */
        val eofSec: Double = 0.0,
    )

    /**
     * 一行字幕的译文。[cueKey] 与字幕条一一对应（startMs-endMs），
     * 所以译文和字幕存在同一个章节 JSON 里，清字幕时一起清掉。
     *
     * [modelKey] 只记录生成它的模型，方便诊断；**不参与缓存命中**——
     * 换翻译模型不会重译，只有换目标语言或原文变化才会覆盖。
     */
    data class TranslationEntry(
        val cueKey: String,
        val sourceText: String,
        val text: String,
        val lang: String,
        val modelKey: String,
    )

    private data class Payload(
        val version: Int = 1,
        val modelId: String = "",
        val generatedUntil: Double = 0.0,
        val eof: Double = 0.0,
        val spans: List<SpanDto>? = null,
        val cues: List<CueDto> = emptyList(),
        val translations: List<TranslationDto>? = null,
    )

    private data class CueDto(val s: Double, val e: Double, val t: String = "")

    private data class SpanDto(val s: Double, val e: Double)

    private data class TranslationDto(
        val key: String,
        val src: String = "",
        val text: String = "",
        val lang: String = "",
        val model: String = "",
    )

    private val gson = Gson()

    /** ASR 的周期性落盘和翻译批次落盘会同时写同一个章节 JSON，必须串行化。 */
    private val lock = Any()

    /** 最近一次 load/save 的完整 payload：写回时保留另一方的字段，避免互相覆盖。 */
    private var stateKey: String? = null
    private var state: Payload? = null

    private fun keyOf(bookId: String, chapterKey: String): String = "$bookId\u0000$chapterKey"

    private fun dirOf(bookId: String): File =
        File(File(context.filesDir, "subtitles"), md5(bookId))

    private fun fileOf(bookId: String, chapterKey: String): File =
        File(dirOf(bookId), md5(chapterKey) + ".json")

    fun load(bookId: String, chapterKey: String): Cached? = synchronized(lock) {
        val f = fileOf(bookId, chapterKey)
        if (!f.isFile) return null
        try {
            val p = gson.fromJson(f.readText(), Payload::class.java) ?: return null
            stateKey = keyOf(bookId, chapterKey)
            state = p
            val segments = p.cues.map { SubtitleSegment(it.s, it.e, it.t) }
            // v1 没有 spans；v2 的 spans 来自一个有 bug 的测试版本（会记录「已处理」但实际没识别），
            // 所以只信任 v3 及以后写出的区间，旧文件一律从片段反推。
            val trusted = if (p.version >= SPANS_VERSION) {
                (p.spans ?: emptyList())
                    .map { SubtitleCoverage.Span(it.s, it.e) }
                    .filter { it.end > it.start }
                    .sortedBy { it.start }
            } else {
                emptyList()
            }
            val spans = trusted.ifEmpty { legacySpans(segments) }
            Cached(p.modelId, segments, spans, p.eof)
        } catch (_: Throwable) {
            null
        }
    }

    fun save(
        bookId: String,
        chapterKey: String,
        modelId: String,
        segments: List<SubtitleSegment>,
        spans: List<SubtitleCoverage.Span>,
        eofSec: Double,
    ) = synchronized(lock) {
        try {
            val key = keyOf(bookId, chapterKey)
            val base = if (stateKey == key) state else readPayload(bookId, chapterKey)
            val payload = Payload(
                version = VERSION,
                modelId = modelId,
                generatedUntil = spans.maxOfOrNull { it.end } ?: 0.0,
                eof = eofSec,
                spans = spans.map { SpanDto(it.start, it.end) },
                cues = segments.map { CueDto(it.start, it.end, it.text) },
                // 字幕和译文写同一个文件：这次 save 不能把翻译批次刚写进去的译文抹掉。
                translations = base?.translations,
            )
            writePayload(bookId, chapterKey, payload)
            stateKey = key
            state = payload
        } catch (_: Throwable) {
            // 缓存失败不影响播放
        }
    }

    /** 本章已经存下来的逐行译文（按 cueKey）。 */
    fun translations(bookId: String, chapterKey: String): Map<String, TranslationEntry> =
        synchronized(lock) {
            val p = payloadFor(bookId, chapterKey) ?: return emptyMap()
            p.translations.orEmpty().associate { it.key to it.toEntry() }
        }

    /** 一批译文完成后落盘；只覆盖同 cueKey 的旧条目，其余字幕 / 区间字段原样保留。 */
    fun putTranslations(bookId: String, chapterKey: String, entries: List<TranslationEntry>) =
        synchronized(lock) {
            if (entries.isEmpty()) return
            val key = keyOf(bookId, chapterKey)
            val base = payloadFor(bookId, chapterKey)
                ?: Payload(modelId = "", cues = emptyList())
            val merged = LinkedHashMap<String, TranslationDto>()
            base.translations.orEmpty().forEach { merged[it.key] = it }
            entries.forEach {
                merged[it.cueKey] = TranslationDto(
                    key = it.cueKey,
                    src = it.sourceText,
                    text = it.text,
                    lang = it.lang,
                    model = it.modelKey,
                )
            }
            val payload = base.copy(translations = merged.values.toList())
            writePayload(bookId, chapterKey, payload)
            stateKey = key
            state = payload
        }

    /** 只清文字译文，保留字幕。返回改动过的章节数。 */
    fun clearAllTranslations(): Int = synchronized(lock) {
        val root = File(context.filesDir, "subtitles")
        if (!root.isDirectory) return 0
        var changed = 0
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }.forEach { f ->
            runCatching {
                val p = gson.fromJson(f.readText(), Payload::class.java) ?: return@forEach
                if (p.translations.isNullOrEmpty()) return@forEach
                f.writeText(gson.toJson(p.copy(translations = null)))
                changed++
            }
        }
        stateKey = null
        state = null
        changed
    }

    fun delete(bookId: String, chapterKey: String) = synchronized(lock) {
        runCatching { fileOf(bookId, chapterKey).delete() }
        if (stateKey == keyOf(bookId, chapterKey)) {
            stateKey = null
            state = null
        }
        Unit
    }

    fun clearAll() = synchronized(lock) {
        runCatching { File(context.filesDir, "subtitles").deleteRecursively() }
        stateKey = null
        state = null
        Unit
    }

    fun bytes(): Long {
        val root = File(context.filesDir, "subtitles")
        if (!root.isDirectory) return 0
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun chapterCount(): Int {
        val root = File(context.filesDir, "subtitles")
        if (!root.isDirectory) return 0
        return root.walkTopDown().count { it.isFile && it.name.endsWith(".json") }
    }

    private fun readPayload(bookId: String, chapterKey: String): Payload? = runCatching {
        val f = fileOf(bookId, chapterKey)
        if (!f.isFile) return null
        gson.fromJson(f.readText(), Payload::class.java)
    }.getOrNull()

    private fun writePayload(bookId: String, chapterKey: String, payload: Payload) {
        val f = fileOf(bookId, chapterKey)
        f.parentFile?.mkdirs()
        f.writeText(gson.toJson(payload))
    }

    /** 内存里有这一章就用内存，否则读盘；不会用空 payload 覆盖已有文件。 */
    private fun payloadFor(bookId: String, chapterKey: String): Payload? {
        val key = keyOf(bookId, chapterKey)
        if (stateKey == key) return state
        val p = readPayload(bookId, chapterKey)
        if (p != null) {
            stateKey = key
            state = p
        }
        return p
    }

    private fun TranslationDto.toEntry(): TranslationEntry =
        TranslationEntry(key, src, text, lang, model)

    /** v1 缓存里的 cue 本身就是 VAD 段切出来的句子，按小间隙合并即可还原大致覆盖区间。 */
    private fun legacySpans(segments: List<SubtitleSegment>): List<SubtitleCoverage.Span> =
        SubtitleCoverage.mergePoints(
            segments.map { SubtitleCoverage.Span(it.start, it.end) },
            LEGACY_MERGE_GAP_SEC,
        )

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val VERSION = 4

        /** 从这一版开始 [Payload.spans] 才是可信的「已处理区间」。 */
        const val SPANS_VERSION = 3

        /** 旧缓存里相邻句子之间通常只有换气停顿，用 6 s 合并成一段覆盖区间。 */
        const val LEGACY_MERGE_GAP_SEC = 6.0
    }
}
