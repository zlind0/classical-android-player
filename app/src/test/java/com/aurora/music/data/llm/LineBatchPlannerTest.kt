package com.aurora.music.data.llm

import com.aurora.music.data.subtitle.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LineBatchPlannerTest {

    private fun cue(i: Int, text: String = "line$i") =
        SubtitleCue(i.toDouble(), i + 0.8, text)

    private fun plan(
        cues: List<SubtitleCue>,
        fromIndex: Int = 0,
        maxLines: Int = 4,
        maxChars: Int = 1000,
        targetAhead: Int = 4,
        atEnd: Boolean = false,
        translated: Set<String> = emptySet(),
        failed: Set<String> = emptySet(),
    ): LinePlan = LineBatchPlanner.plan(
        cues = cues,
        fromIndex = fromIndex,
        maxLines = maxLines,
        maxChars = maxChars,
        targetAhead = targetAhead,
        atEnd = atEnd,
        isTranslated = { it.text in translated },
        isFailed = { it.text in failed },
    )

    @Test
    fun waitsWhileBufferIsAtTarget() {
        val cues = (0 until 6).map { cue(it) }
        val plan = plan(cues, targetAhead = 4, translated = cues.map { it.text }.toSet())
        assertFalse(plan.ready)
        assertEquals(6, plan.ahead)
        assertEquals("后续已够 6/4", plan.waitReason)
    }

    @Test
    fun sendsABatchWhenBufferIsBelowTarget() {
        val cues = (0 until 6).map { cue(it) }
        val plan = plan(cues, maxLines = 4, targetAhead = 4)
        assertTrue(plan.ready)
        assertEquals(0, plan.ahead)
        assertEquals(listOf("line0", "line1", "line2", "line3"), plan.cues.map { it.text })
    }

    @Test
    fun sendsHalfBatchAsSoonAsItIsAvailable() {
        // ASR 只产出 2 行（= 半批）：不再等凑满 4 行，先翻。
        val cues = (0 until 2).map { cue(it) }
        val plan = plan(cues, maxLines = 4, targetAhead = 4)
        assertTrue(plan.ready)
        assertEquals(listOf("line0", "line1"), plan.cues.map { it.text })
    }

    @Test
    fun waitsWhenAsrHasProducedLessThanHalfBatch() {
        val cues = listOf(cue(0))
        val plan = plan(cues, maxLines = 4, targetAhead = 4)
        assertFalse(plan.ready)
        assertEquals("等待 ASR 攒够 1/2", plan.waitReason)
    }

    @Test
    fun halfBatchRoundsUpForOddBatchSize() {
        val two = (0 until 2).map { cue(it) }
        val plan = plan(two, maxLines = 5, targetAhead = 5)
        assertFalse(plan.ready)
        assertEquals("等待 ASR 攒够 2/3", plan.waitReason)

        val three = (0 until 3).map { cue(it) }
        assertTrue(plan(three, maxLines = 5, targetAhead = 5).ready)
    }

    @Test
    fun flushesSmallRemainderAtChapterEnd() {
        val cues = listOf(cue(0))
        val plan = plan(cues, maxLines = 4, targetAhead = 4, atEnd = true)
        assertTrue(plan.ready)
        assertEquals(listOf("line0"), plan.cues.map { it.text })
    }

    @Test
    fun startsRightAfterTheTranslatedBuffer() {
        val cues = (0 until 8).map { cue(it) }
        val plan = plan(
            cues,
            targetAhead = 6,
            translated = setOf("line0", "line1", "line2", "line3"),
        )
        assertTrue(plan.ready)
        assertEquals(4, plan.ahead)
        assertEquals(listOf("line4", "line5", "line6", "line7"), plan.cues.map { it.text })
    }

    @Test
    fun skipsTranslatedAndFailedLinesInsideTheBatch() {
        val cues = (0 until 6).map { cue(it) }
        val plan = plan(
            cues,
            maxLines = 4,
            targetAhead = 4,
            failed = setOf("line0"),
            translated = setOf("line2"),
        )
        assertTrue(plan.ready)
        // line0 失败、line2 已译，都跳过后收 line1 / line3 / line4 / line5。
        assertEquals(1, plan.ahead)
        assertEquals(listOf("line1", "line3", "line4", "line5"), plan.cues.map { it.text })
    }

    @Test
    fun failedLinesCountTowardsTheBufferSoItDoesNotSpin() {
        val cues = (0 until 4).map { cue(it) }
        val plan = plan(
            cues,
            maxLines = 2,
            targetAhead = 2,
            failed = setOf("line0", "line1"),
            translated = setOf("line2"),
        )
        assertFalse(plan.ready)
        assertEquals(3, plan.ahead)
        assertEquals("后续已够 3/2", plan.waitReason)
    }

    @Test
    fun startsFromCurrentIndex() {
        val cues = (0 until 6).map { cue(it) }
        val plan = plan(cues, fromIndex = 2, maxLines = 4, targetAhead = 4)
        assertTrue(plan.ready)
        assertEquals(listOf("line2", "line3", "line4", "line5"), plan.cues.map { it.text })
    }

    @Test
    fun returnsWaitWhenNothingIsPending() {
        val cues = (0 until 3).map { cue(it) }
        val plan = plan(
            cues,
            targetAhead = 10,
            translated = setOf("line0"),
            failed = setOf("line1", "line2"),
        )
        assertFalse(plan.ready)
        assertEquals(3, plan.ahead)
        assertEquals("没有待翻译行", plan.waitReason)
    }

    @Test
    fun charLimitSplitsBatchEarly() {
        val cues = listOf(
            cue(0, "aaaaaa"),
            cue(1, "bbbbbb"),
            cue(2, "cccccc"),
        )
        val plan = plan(cues, maxLines = 12, maxChars = 10, targetAhead = 12)
        assertTrue(plan.ready)
        assertEquals(listOf("aaaaaa"), plan.cues.map { it.text })
    }

    @Test
    fun singleOverlongLineStillSends() {
        val cues = listOf(cue(0, "x".repeat(50)))
        val plan = plan(cues, maxLines = 12, maxChars = 10, targetAhead = 12)
        assertTrue(plan.ready)
        assertEquals(1, plan.cues.size)
    }
}
