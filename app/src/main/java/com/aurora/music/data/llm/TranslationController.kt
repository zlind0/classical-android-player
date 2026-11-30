package com.aurora.music.data.llm

import kotlinx.coroutines.flow.StateFlow

/**
 * 播放页翻译层的统一入口。
 *
 * 两种模式完全独立：
 *  - [TranslationSession]：多模态直接听音频，按音频块翻译，缓存写独立的
 *    `translation_cache.db`。
 *  - [LineTranslationSession]：读取字幕文字，一行字幕一条译文，译文和字幕存在
 *    同一个章节 JSON 里。
 */
interface TranslationController {
    val state: StateFlow<TranslationUiState>

    fun start()

    fun update(positionSec: Float)

    fun close()
}
