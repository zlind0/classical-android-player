package com.aurora.music.data.llm.asr

import com.aurora.music.data.llm.model.AiModality

/**
 * 语音识别能力描述。
 *
 * Whisper / SenseVoice 现在由 sherpa-onnx 在字幕链路里直接使用；这里先定义
 * 后续功能（例如其它需要「音频 → 文字」的入口）可以依赖的统一接口，
 * 不在本次改动里替换 SubtitleSession。
 */
data class AsrCapabilities(
    /** 空集合 = 自动检测 / 多语言。 */
    val languages: Set<String> = emptySet(),
    val inputModalities: Set<AiModality> = setOf(AiModality.AUDIO),
    val outputModalities: Set<AiModality> = setOf(AiModality.TEXT),
    val supportsTimestamps: Boolean = true,
    val supportsTranslateToEnglish: Boolean = false,
)

data class AsrOptions(
    /** null = 自动 / 模型默认。 */
    val language: String? = null,
    val timestamps: Boolean = true,
)

data class AsrSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val language: String? = null,
)

/** 16 kHz 单声道 PCM 流；后续调用方可以复用现有章节解码或自己的音频源。 */
interface PcmSource : AutoCloseable {
    val sampleRate: Int
    suspend fun read(out: FloatArray): Int
}

interface AsrProvider {
    val id: String
    val title: String
    val capabilities: AsrCapabilities

    fun prepare()

    suspend fun transcribe(
        source: PcmSource,
        options: AsrOptions = AsrOptions(),
        onSegment: (AsrSegment) -> Unit,
    ): List<AsrSegment>
}

/** 后续功能通过它拿到某个已安装 ASR 模型的 Provider；本次先留接口。 */
fun interface AsrProviderFactory {
    fun create(modelId: String): AsrProvider?
}
