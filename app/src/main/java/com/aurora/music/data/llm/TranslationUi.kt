package com.aurora.music.data.llm

/** 翻译层状态；两种模式共用。 */
enum class TranslationStatus { WAITING, LOADING, GENERATING, READY, ERROR }

/** 调试信息里显示的一段音频的状态（仅「直接听音频」模式）。 */
enum class TranslationSliceState { PENDING, PREPARING, GENERATING, DONE, FAILED, SKIPPED }

data class TranslationSliceInfo(
    val start: Double,
    val end: Double,
    val state: TranslationSliceState,
)

/**
 * 遮罩上的一行。[translated] = false 时 [text] 是字幕原文（译文还没出来），
 * 界面用它把「原文」和「译文」区分开。
 */
data class TranslationLineView(
    val text: String = "",
    val translated: Boolean = false,
)

/**
 * 翻译遮罩的完整状态。
 *
 * - [lineMode] = false：「直接听音频」模式，译文在 [blockText] 里流式增长。
 * - [lineMode] = true：「读取字幕文字」模式，按字幕行显示 [previous] / [current] / [next]。
 */
data class TranslationUiState(
    val status: TranslationStatus = TranslationStatus.WAITING,
    val message: String = "",
    val modelTitle: String = "",
    val lineMode: Boolean = false,
    val blockText: String = "",
    val previous: TranslationLineView = TranslationLineView(),
    val current: TranslationLineView = TranslationLineView(),
    val next: TranslationLineView = TranslationLineView(),
    /** 调试信息：当前播放位置所在的一段（仅音频模式）。 */
    val currentSlice: TranslationSliceInfo? = null,
    /** 调试信息：已经规划好、接下来要翻译的一段（仅音频模式）。 */
    val nextSlice: TranslationSliceInfo? = null,
    /** 调试信息（行模式）：当前位置之后还有多少行没翻译。 */
    val pendingLines: Int = 0,
    /** 调试信息（行模式）：最近一次请求包含几行。 */
    val batchLines: Int = 0,
    /** 调试信息（行模式）：本批已经生成的 token 数（按流式回调数统计）。 */
    val batchTokens: Int = 0,
    /** 调试信息（行模式）：本批实时吞吐（token/秒）。 */
    val tokensPerSec: Double = 0.0,
    /** 调试信息（行模式）：本章已经翻好、可以直接显示译文的行数。 */
    val translatedLines: Int = 0,
    /** 调试信息（行模式）：ASR 已经产出原文的字幕行数（分母）。 */
    val totalLines: Int = 0,
    /** 调试信息（行模式）：当前播放位置之后已经就绪（已译/已放弃）的连续行数；低于下一批行数就继续翻。 */
    val aheadLines: Int = 0,
    /** 调试信息（行模式）：当前是否正在翻一批（当前行已有译文时就是在提前翻译）。 */
    val preTranslating: Boolean = false,
    /** 调试信息（行模式）：第一行待翻译字幕的起点（章节内秒）。 */
    val firstLineSec: Double = 0.0,
    /** 调试信息（行模式）：当前播放位置（章节内秒）。 */
    val positionSec: Double = 0.0,
    /** 调试信息（行模式）：要维持的「后续」行数（= 每次请求行数）。 */
    val lineLimit: Int = 0,
    /** 调试信息（行模式）：ASR 已经识别到第几秒。 */
    val asrFrontierSec: Double = 0.0,
    /** 调试信息（行模式）：当前不发请求的原因（空 = 正在发/已发）。 */
    val waitReason: String = "",
)
