package com.aurora.music.data

import android.content.Context
import android.net.ConnectivityManager

/** 「最大输出 token」在所有设置入口允许的上限。 */
const val MAX_OUTPUT_TOKENS_LIMIT = 100_000

/** 在线模型调用前的网络可用性检查；不可用时不发请求，直接走本地降级。 */
object AiNetwork {
    fun isAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        // 只判断有没有可用网络；局域网里的 Ollama / LM Studio 不一定带 INTERNET 能力。
        return cm.activeNetwork != null
    }
}

/**
 * 「AI 智能」设置的数据模型。
 *
 * 模型管理和任务配置分开：
 *  - [OnlineLlmConfig]：OpenAI 兼容的在线端点。第一条永远是「默认配置」，
 *    其余配置从默认配置衍生，只覆盖自己的名字 / endpoint / key / model。
 *  - [AiTaskPrefs]：每个子任务（字幕、翻译、歌曲介绍…）独立的本地 / 在线开关、
 *    优先级、max token、temperature 以及任务专属参数。
 */
object AiTaskId {
    const val AUDIOBOOK_SUBTITLE = "audiobook_subtitle"
    const val AUDIOBOOK_TRANSLATION = "audiobook_translation"
    const val EBOOK_TRANSLATION = "ebook_translation"
    const val SONG_INTRO = "song_intro"
    const val SONG_NAME_TRANSLATION = "song_name_translation"

    const val SIRI = "siri"

    val all = listOf(
        SIRI,
        AUDIOBOOK_SUBTITLE,
        AUDIOBOOK_TRANSLATION,
        EBOOK_TRANSLATION,
        SONG_INTRO,
        SONG_NAME_TRANSLATION,
    )
}

object AiTaskCatalog {
    data class Entry(
        val id: String,
        val title: String,
        val subtitle: String,
        /** 功能还没接上，只留配置口子。 */
        val placeholder: Boolean = false,
    )

    val entries = listOf(
        Entry(AiTaskId.SIRI, "Siri", "语音曲库助手"),
        Entry(
            AiTaskId.AUDIOBOOK_SUBTITLE,
            "有声书字幕",
            "本地语音识别模型；提前识别量与线程数",
        ),
        Entry(
            AiTaskId.AUDIOBOOK_TRANSLATION,
            "有声书翻译",
            "直接听音频翻译，或读取本地字幕文字后翻译",
        ),
        Entry(
            AiTaskId.EBOOK_TRANSLATION,
            "电子书翻译",
            "预留：电子书正文翻译",
            placeholder = true,
        ),
        Entry(
            AiTaskId.SONG_INTRO,
            "歌曲介绍",
            "解说词生成；提示词、语音与记录",
        ),
        Entry(
            AiTaskId.SONG_NAME_TRANSLATION,
            "歌曲名翻译",
            "曲名 / 艺术家 / 专辑名本地化；缓存与请求记录",
        ),
    )

    fun entry(id: String): Entry = entries.firstOrNull { it.id == id } ?: entries.first()
    fun title(id: String): String = entry(id).title
}

/** 在线大模型的一条配置。 */
data class OnlineLlmConfig(
    val id: String,
    val name: String,
    val endpoint: String = "",
    val apiKey: String = "",
    val model: String = "",
    /** 衍生自哪条配置；默认配置为空串。 */
    val parentId: String = "",
) {
    val isDefault: Boolean get() = id == DEFAULT_ID
    val configured: Boolean get() = endpoint.isNotBlank() && model.isNotBlank()

    companion object {
        const val DEFAULT_ID = "default"
        const val DEFAULT_NAME = "默认配置"

        fun default(endpoint: String = "", apiKey: String = "", model: String = "") = OnlineLlmConfig(
            id = DEFAULT_ID,
            name = DEFAULT_NAME,
            endpoint = endpoint,
            apiKey = apiKey,
            model = model,
        )
    }
}

object AiTranslationMode {
    /** 多模态大模型直接听音频做 ASR + 翻译。 */
    const val DIRECT_AUDIO = "direct_audio"

    /** 本地 ASR 先出文字，再把文字交给大模型翻译。 */
    const val ASR_TEXT = "asr_text"

    fun label(mode: String) = if (mode == ASR_TEXT) "读取本地字幕文字后翻译" else "多模态模型直接听音频"
}

enum class SiriListeningMode {
    @com.google.gson.annotations.SerializedName(value = "HOLD", alternate = ["ON"])
    HOLD,
    OFF,
}
enum class SiriToolHintMode { OFF, AI, ON }

/**
 * 一个 AI 子任务的配置。
 *
 * [preferOnline] 只在 [onlineEnabled] 为 true 时有意义：在线优先，网络不可用或
 * 连接超时自动降级到本地模型（[localEnabled] 为 true 时）。
 */
data class AiTaskPrefs(
    val localEnabled: Boolean = true,
    val onlineEnabled: Boolean = false,
    val preferOnline: Boolean = false,
    val onlineConfigId: String = OnlineLlmConfig.DEFAULT_ID,
    val maxTokens: Int = 20_000,
    val temperature: Float = 0.3f,
    /** 有声书翻译：直接听音频 or 先本地 ASR 再翻译文字。 */
    val translationMode: String = AiTranslationMode.DIRECT_AUDIO,
    val targetLanguage: String = "简体中文",
    /** 有声书翻译：每段目标音频时长（秒）。 */
    val targetAudioSec: Int = 30,
    /** 有声书翻译（读取字幕文字）：每次请求最多几行字幕。 */
    val linesPerRequest: Int = 12,
    /** 有声书翻译（读取字幕文字）：每次请求的字符上限。 */
    val lineCharLimit: Int = 1000,
    /** 有声书翻译：提前翻译时间（秒）。 */
    val preTranslateSec: Int = 40,
    /** 有声书翻译：点开翻译后暂停到第一句翻译完成。 */
    val pauseUntilFirst: Boolean = true,
    /** 有声书翻译：在播放页翻译层底部显示模型 / 切片状态，并输出诊断日志。 */
    val debugInfo: Boolean = false,
    val maxLibrarySteps: Int = 15,
    val siriToolHintMode: SiriToolHintMode = SiriToolHintMode.AI,
    val siriListeningMode: SiriListeningMode = SiriListeningMode.HOLD,
    val siriPauseMusicWhileListening: Boolean = true,
    val siriDuckMusicWhileSpeaking: Boolean = true,
    val siriRate: Float = 1.10f,
    val siriVoice: String = "zh-CN-XiaoxiaoNeural",
    /**
     * 有声书翻译（读取字幕文字）：当前句自动放大字体的上限，100–300（%）。
     * 100 表示保持固定字号；大于 100 时当前句在 60% 高的中间区域里尽量放大。
     */
    val autoFontScale: Int = 200,
    /** 有声书字幕：提前识别量（秒）。 */
    val lookAheadSec: Int = 60,
    /** 有声书字幕：识别线程数。 */
    val threads: Int = 4,
    /** 歌曲名翻译：本地模型每批元素数（5–20）。 */
    val localBatchSize: Int = 10,
    /** 歌曲名翻译：在线模型每批元素数（50–200）。 */
    val onlineBatchSize: Int = 100,
) {
    fun resolveOnline(configs: List<OnlineLlmConfig>): OnlineLlmConfig? =
        configs.firstOrNull { it.id == onlineConfigId }?.takeIf { it.configured }
            ?: configs.firstOrNull { it.isDefault }?.takeIf { it.configured }

    val effectiveMode: String
        get() = if (translationMode == AiTranslationMode.ASR_TEXT) {
            AiTranslationMode.ASR_TEXT
        } else {
            AiTranslationMode.DIRECT_AUDIO
        }
}
