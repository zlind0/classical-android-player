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

/** 一次曲库元数据翻译请求的记录。 */
data class SongTranslationLogEntry(
    val timeMs: Long = 0L,
    /** 后端展示名：本地模型名或「在线配置 · 模型」。 */
    val backend: String = "",
    val model: String = "",
    val targetLanguage: String = "",
    /** 这次请求包含几条原文。 */
    val batchSize: Int = 0,
    /** 成功解析出的译文条数。 */
    val parsedCount: Int = 0,
    val requestJson: String = "",
    val responseJson: String = "",
    val error: String = "",
    val durationMs: Long = 0L,
)

/**
 * 最近 100 次曲库翻译请求：filesDir 单 JSON 文件，不进数据库。
 *
 * 只记录真正提交给模型的请求（成功或失败）；缓存命中不记录。
 */
class SongTranslationLogStore(context: Context) {
    private val file = File(context.filesDir, "song_translation_log.json")
    private val gson = Gson()
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _entries = MutableStateFlow<List<SongTranslationLogEntry>>(emptyList())
    val entries: StateFlow<List<SongTranslationLogEntry>> = _entries.asStateFlow()

    init {
        scope.launch { _entries.value = read() }
    }

    fun record(entry: SongTranslationLogEntry) {
        scope.launch { add(entry) }
    }

    suspend fun add(entry: SongTranslationLogEntry) {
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

    private fun read(): List<SongTranslationLogEntry> = runCatching {
        if (!file.exists()) return emptyList()
        val t = object : TypeToken<List<SongTranslationLogEntry>>() {}.type
        gson.fromJson<List<SongTranslationLogEntry>>(file.readText(), t).orEmpty()
    }.getOrDefault(emptyList())

    private companion object {
        const val MAX = 100
    }
}
