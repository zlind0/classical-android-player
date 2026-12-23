package com.aurora.music.data.subtitle

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/** 一条字幕：章节内相对秒。 */
data class SubtitleCue(val start: Double, val end: Double, val text: String)

/**
 * sherpa-onnx 的薄封装：Silero-VAD 切句 + 离线模型识别。
 *
 * 每次 [reset] 都重造 VAD 实例，这样 SpeechSegment.start 一定是「本次解码起点」
 * 的采样偏移，映射到章节时间只需要加 [epochBaseSec]。
 */
class SubtitleEngine(
    spec: AsrModelSpec,
    modelDir: File,
    vadModel: File,
    private val threads: Int,
) : AutoCloseable {

    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null
    private var epochBaseSec = 0.0
    private var leftover = FloatArray(0)

    private val spec = spec
    private val modelDir = modelDir
    private val vadModel = vadModel

    // 累计速度统计：每 10 段打一条 summary，用来判断当前模型跟不跟得上播放。
    private var totalAudioSec = 0.0
    private var totalDecodeMs = 0.0
    private var segments = 0

    /** 引擎创建 + 首次 VAD 构造；返回是否成功。 */
    fun prepare(): Boolean {
        if (recognizer != null) return true
        return try {
            val cfg = OfflineRecognizerConfig().apply {
                featConfig = com.k2fsa.sherpa.onnx.FeatureConfig().apply { sampleRate = 16000; featureDim = 80 }
                modelConfig = OfflineModelConfig().apply {
                    tokens = File(modelDir, spec.tokens).absolutePath
                    numThreads = threads
                    provider = "cpu"
                    when (spec.family) {
                        AsrFamily.SENSE_VOICE -> senseVoice = OfflineSenseVoiceModelConfig().apply {
                            model = File(modelDir, spec.files.first { it.name.endsWith(".onnx") }.name).absolutePath
                            language = "auto"
                            useInverseTextNormalization = true
                        }
                        AsrFamily.WHISPER -> whisper = OfflineWhisperModelConfig().apply {
                            encoder = File(modelDir, spec.encoder).absolutePath
                            decoder = File(modelDir, spec.decoder).absolutePath
                            language = spec.whisperLanguage
                            task = "transcribe"
                        }
                    }
                }
                decodingMethod = "greedy_search"
            }
            recognizer = OfflineRecognizer(null, cfg)
            reset(0.0)
            android.util.Log.i(TAG, "prepare ok model=${spec.id} threads=$threads")
            true
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "prepare failed", t)
            close()
            false
        }
    }

    /** Siri already located speech. Avoid a second VAD pass that can discard short commands. */
    internal fun decodeSpeech(samples: FloatArray): String {
        val rec = checkNotNull(recognizer)
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    /** 丢弃 VAD 状态，从 [baseSec] 重新开始计数。 */
    fun reset(baseSec: Double) {
        epochBaseSec = baseSec
        leftover = FloatArray(0)
        runCatching { vad?.release() }
        vad = null
        if (recognizer == null) return
        val vc = VadModelConfig().apply {
            sileroVadModelConfig = SileroVadModelConfig().apply {
                model = vadModel.absolutePath
                threshold = 0.5f
                minSilenceDuration = 0.35f
                minSpeechDuration = 0.25f
                maxSpeechDuration = 12f
                windowSize = 512
            }
            sampleRate = 16000
            numThreads = 1
            provider = "cpu"
        }
        vad = Vad(null, vc)
    }

    /**
     * 喂 16 kHz 单声道采样，返回本次切出来的 VAD 片段（绝对章节秒）。
     *
     * 没有识别出文字的片段（text 为空）也照样返回：调用方会把它一起存盘，
     * 表示这段已经识别过、没有可显示的内容。
     */
    fun feed(pcm: FloatArray, flush: Boolean = false): List<SubtitleSegment> {
        val detector = vad ?: return emptyList()
        val rec = recognizer ?: return emptyList()

        // VAD 的窗口固定 512 采样（32 ms）：不足一块的先攒着，保证每次喂满一块，
        // 不依赖 C API 对任意长度的容忍度。
        val data = if (leftover.isEmpty()) pcm else leftover + pcm
        var i = 0
        while (i + WINDOW <= data.size) {
            detector.acceptWaveform(data.copyOfRange(i, i + WINDOW))
            i += WINDOW
        }
        leftover = if (i < data.size) data.copyOfRange(i, data.size) else FloatArray(0)
        if (flush) {
            if (leftover.isNotEmpty()) {
                val padded = FloatArray(WINDOW)
                leftover.copyInto(padded, 0, 0, leftover.size.coerceAtMost(WINDOW))
                detector.acceptWaveform(padded)
                leftover = FloatArray(0)
            }
            detector.flush()
        }
        val out = ArrayList<SubtitleSegment>(4)
        while (!detector.empty()) {
            val seg = detector.front()
            detector.pop()
            val segSec = seg.samples.size / 16000.0
            val t0 = System.nanoTime()
            val text = try {
                val stream = rec.createStream()
                stream.acceptWaveform(seg.samples, 16000)
                rec.decode(stream)
                rec.getResult(stream).text.trim()
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "decode failed", t)
                ""
            }
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            // 逐段的速度：RTF = 解码耗时 / 音频时长（越小越快）。
            totalAudioSec += segSec
            totalDecodeMs += ms
            segments++
            android.util.Log.i(
                TAG,
                "asr audio=${fmt(segSec)}s took=${ms.toInt()}ms rtf=${fmt(ms / 1000.0 / segSec)} chars=${text.length}",
            )
            if (segments % 10 == 0) {
                android.util.Log.i(
                    TAG,
                    "asr summary segments=$segments audio=${fmt(totalAudioSec)}s " +
                        "decode=${fmt(totalDecodeMs / 1000.0)}s " +
                        "rtf=${fmt(totalDecodeMs / 1000.0 / totalAudioSec)} " +
                        "(${fmt(totalAudioSec / (totalDecodeMs / 1000.0))}x realtime)",
                )
            }
            val start = epochBaseSec + seg.start / 16000.0
            out += SubtitleSegment(start, start + segSec, text)
        }
        return out
    }

    private fun fmt(v: Double) = String.format("%.2f", v)

    override fun close() {
        runCatching { vad?.release() }
        runCatching { recognizer?.release() }
        vad = null
        recognizer = null
    }

    private companion object {
        const val TAG = "SubtitleEngine"

        /** Silero VAD 的窗口：512 采样 = 32 ms @16 kHz。 */
        const val WINDOW = 512
    }
}
