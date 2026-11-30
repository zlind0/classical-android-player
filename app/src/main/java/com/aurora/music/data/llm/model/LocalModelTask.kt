package com.aurora.music.data.llm.model

/** 本地模型能力大类；生成模型和语音识别模型共用同一套模型管理界面。 */
enum class LocalModelTask {
    GENERATION,
    SPEECH_TO_TEXT,
}

/** 模型输入 / 输出模态。ASR 和生成模型共用，避免两套枚举。 */
enum class AiModality {
    TEXT,
    AUDIO,
    IMAGE,
}
