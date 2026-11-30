package com.aurora.music.data.llm

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 一次翻译请求的记录。
 *
 * [source] 在「读取字幕文字」模式下就是发给模型的字幕原文；在「直接听音频」模式下
 * 只是同一时间段的 ASR 参考文本，模型实际听到的是音频，界面上会标明。
 */
data class TranslationLogEntry(
    val timeMs: Long = 0L,
    /** 后端展示名，例如「Gemma 4 E2B」或「LM Studio · gemma-3-27b」。 */
    val model: String = "",
    /** 翻译方式：直接听音频 / 读取字幕文字。 */
    val mode: String = "",
    /** true = 模型直接听音频，[source] 只是同一区间的 ASR 参考文本。 */
    val audioMode: Boolean = false,
    /** 书名 · 章节名，便于区分记录来自哪一章。 */
    val context: String = "",
    val startSec: Double = 0.0,
    val endSec: Double = 0.0,
    /** 「读取字幕文字」模式：这次请求包含几行字幕。 */
    val lineCount: Int = 0,
    val source: String = "",
    val result: String = "",
    /** 行模式的原始请求 / 回包 JSON，记录页可直接查看。 */
    val requestJson: String = "",
    val responseJson: String = "",
    /** 失败原因；成功时为空。 */
    val error: String = "",
    val durationMs: Long = 0L,
)

/**
 * 最近 20 次有声书翻译请求：filesDir 单 JSON 文件，不进数据库。
 *
 * 只记录真正提交过推理的请求（成功或失败），被切章 / 拖动进度取消的半截请求不写入，
 * 否则频繁跳转会把最近 20 条全部冲掉。
 */
class TranslationLogStore(context: Context) {
    private val file = File(context.filesDir, "translation_log.json")
    private val gson = Gson()
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _entries = MutableStateFlow<List<TranslationLogEntry>>(emptyList())
    val entries: StateFlow<List<TranslationLogEntry>> = _entries.asStateFlow()

    init {
        scope.launch { _entries.value = read() }
    }

    /** 从任意协程记录一条；内部用独立 IO 协程落盘，调用方被取消也不影响记录。 */
    fun record(entry: TranslationLogEntry) {
        scope.launch { add(entry) }
    }

    suspend fun add(entry: TranslationLogEntry) {
        mutex.withLock {
            val next = withContext(Dispatchers.IO) {
                val cur = read().toMutableList()
                cur.add(0, entry)
                val capped = cur.take(MAX)
                runCatching {
                    file.parentFile?.mkdirs()
                    file.writeText(gson.toJson(capped))
                }
                capped
            }
            _entries.value = next
        }
    }

    suspend fun clear() {
        mutex.withLock {
            withContext(Dispatchers.IO) { runCatching { if (file.exists()) file.delete() } }
            _entries.value = emptyList()
        }
    }

    private fun read(): List<TranslationLogEntry> = runCatching {
        if (!file.exists()) return emptyList()
        val t = object : TypeToken<List<TranslationLogEntry>>() {}.type
        gson.fromJson<List<TranslationLogEntry>>(file.readText(), t).orEmpty()
    }.getOrDefault(emptyList())

    private companion object {
        const val MAX = 20
    }
}
