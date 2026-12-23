package com.aurora.music.data.siri

import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AppContainer
import com.aurora.music.data.subtitle.SubtitleEngine
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A cancelled native decode may finish late. Never release or reuse its engine concurrently. */
internal class SiriRecognizer(private val container: AppContainer) {
    private val lock = Mutex()
    private var engine: SubtitleEngine? = null
    suspend fun prepare(vad: File) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (engine != null) return@withLock
            val preferred = container.settingsStore.subtitlePrefs.first().modelId
            val model = container.asrModels.pickUsable(preferred)
                ?: error("请先在「AI智能 → 本地模型」安装语音识别模型。")
            val threads = container.settingsStore.aiTaskPrefs(AiTaskId.AUDIOBOOK_SUBTITLE).first().threads
            val next = SubtitleEngine(model, container.asrModels.modelDir(model), vad, threads)
            check(next.prepare()) { "当前语音识别模型无法启动。" }
            engine = next
        }
    }

    suspend fun decode(pcm: ShortArray) = withContext(Dispatchers.Default) {
        lock.withLock {
            val recognizer = checkNotNull(engine)
            val samples = FloatArray(pcm.size) { pcm[it] / 32768f }
            val ctx = currentCoroutineContext()
            samples.indices.step(16000 * 25).joinToString(" ") { start ->
                ctx.ensureActive()
                recognizer.decodeSpeech(samples.copyOfRange(start, minOf(start + 16000 * 25, samples.size)))
            }.trim()
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        lock.withLock {
            engine?.close()
            engine = null
        }
    }
}
