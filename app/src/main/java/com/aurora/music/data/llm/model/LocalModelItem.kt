package com.aurora.music.data.llm.model

/** 统一后的模型下载 / 安装状态。 */
sealed interface LocalModelState {
    data object NotInstalled : LocalModelState
    data class Downloading(val doneBytes: Long, val totalBytes: Long) : LocalModelState
    data object Installed : LocalModelState
    data class Failed(val message: String) : LocalModelState
}

/** 统一后的下载源。底层仍然由各自的 Store 解释 id。 */
data class LocalDownloadSource(
    val id: String,
    val label: String,
)

/**
 * 模型管理界面使用的一条模型记录。
 *
 * 不直接暴露 LlmModelSpec / AsrModelSpec，避免界面依赖两套模型类型；
 * 后续接入新的本地引擎或新的 ASR 模型时，只扩展 LocalModelManager 的映射。
 */
data class LocalModelItem(
    /** 界面 / 下载操作使用的稳定 key，例如 gen:gemma4-e2b、asr:whisper-base。 */
    val key: String,
    /** 原始模型 id，用于写回现有任务偏好。 */
    val rawId: String,
    val task: LocalModelTask,
    val title: String,
    /** 一行摘要：大小 · 语言 / 内存要求。 */
    val subtitle: String,
    val note: String,
    val sizeBytes: Long,
    /** 已安装时实际占用的字节数；未安装为 0。 */
    val installedBytes: Long,
    /** 能力徽章，例如「文字」「音频」「语音 → 文字」。 */
    val badges: List<String>,
    val state: LocalModelState,
    val sources: List<LocalDownloadSource>,
)
