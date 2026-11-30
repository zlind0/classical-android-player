package com.aurora.music.data.llm

import com.aurora.music.data.subtitle.SubtitleCue

/**
 * 「读取字幕文字」模式的批量规划结果。
 *
 * [cues] 非空 = 这一轮可以发请求；否则 [waitReason] 说明为什么等。
 */
data class LinePlan(
    val cues: List<SubtitleCue> = emptyList(),
    /**
     * 从当前播放位置往后，已经就绪（译好或已放弃）的连续行数。
     * 它同时是调度依据和调试指标：低于目标就继续往后推。
     */
    val ahead: Int = 0,
    /** 第一行待翻译字幕的起点（章节内秒）。 */
    val firstStart: Double = 0.0,
    /** 非空 = 这一轮不发请求，以及原因。 */
    val waitReason: String = "",
) {
    val ready: Boolean get() = cues.isNotEmpty()
}

/**
 * 「读取字幕文字」模式的批量规划（纯函数，方便单测）。
 *
 * 触发条件：**后续已就绪行数 < [targetAhead]** 就把后面待翻的行收一批推过去。
 * 一批至少 [minLines] 行（= 设定批次的一半），ASR 还没产出够就先等它；
 * 只有两种例外可以直接发不足半批的请求：字符上限已经截断，或本章 ASR 已经到
 * 结尾（[atEnd]，不会再有新行）。
 *
 * 已经译好或已经失败（放弃）的行计入「后续」并跳过，避免同一批失败行被无限重发。
 */
object LineBatchPlanner {

    fun plan(
        cues: List<SubtitleCue>,
        fromIndex: Int,
        maxLines: Int,
        maxChars: Int,
        targetAhead: Int,
        atEnd: Boolean = false,
        isTranslated: (SubtitleCue) -> Boolean,
        isFailed: (SubtitleCue) -> Boolean,
    ): LinePlan {
        if (cues.isEmpty() || maxLines <= 0 || maxChars <= 0) {
            return LinePlan(waitReason = "没有字幕")
        }

        val start = fromIndex.coerceAtLeast(0)

        // 1. 数「后续」：从播放位置开始连续就绪的行数。
        var ahead = 0
        var i = start
        while (i < cues.size) {
            val cue = cues[i]
            if (cue.text.isBlank()) {
                i++
                continue
            }
            if (!isTranslated(cue) && !isFailed(cue)) break
            ahead++
            i++
        }
        if (ahead >= targetAhead) {
            val firstStart = cues.getOrNull(i)?.start ?: 0.0
            return LinePlan(
                ahead = ahead,
                firstStart = firstStart,
                waitReason = "后续已够 $ahead/$targetAhead",
            )
        }

        // 2. 从第一行待翻的字幕开始收一批，最多 maxLines 行。
        val out = ArrayList<SubtitleCue>(maxLines)
        var chars = 0
        var capped = false
        while (i < cues.size && out.size < maxLines) {
            val cue = cues[i]
            i++
            if (cue.text.isBlank() || isTranslated(cue) || isFailed(cue)) continue
            if (out.isNotEmpty() && chars + cue.text.length > maxChars) {
                capped = true
                break
            }
            out += cue
            chars += cue.text.length
            // 单行就超过字符上限时也要能发出去。
            if (chars >= maxChars) {
                capped = true
                break
            }
        }
        if (out.isEmpty()) return LinePlan(ahead = ahead, waitReason = "没有待翻译行")

        // 3. 一批至少半批：ASR 还没产出够就先等它（结尾 / 字符截断除外）。
        val minLines = if (atEnd) 1 else (maxLines + 1) / 2
        if (out.size < minLines && !capped) {
            return LinePlan(
                ahead = ahead,
                firstStart = out.first().start,
                waitReason = "等待 ASR 攒够 ${out.size}/$minLines",
            )
        }
        return LinePlan(cues = out, ahead = ahead, firstStart = out.first().start)
    }
}
