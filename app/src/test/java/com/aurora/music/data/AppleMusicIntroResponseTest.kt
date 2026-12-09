package com.aurora.music.data

import org.junit.Assert.assertEquals
import org.junit.Test

class AppleMusicIntroResponseTest {
    @Test
    fun keepsRepeatedAndNewTopicsInOneListWithoutChangingNarration() {
        val response = parseAppleMusicIntroResponse(
            """{"sections":["这一乐章始于固定节奏。"],"covered_topics":["贝多芬第七交响曲｜创作背景","第二乐章｜固定节奏"]}""",
        )

        assertEquals(listOf("这一乐章始于固定节奏。"), response.sections)
        assertEquals(listOf("贝多芬第七交响曲｜创作背景", "第二乐章｜固定节奏"), response.coveredTopics)
    }

    @Test
    fun acceptsBriefNarrationThatCoversOnlyPreviouslyMentionedTopics() {
        val response = parseAppleMusicIntroResponse(
            """{"sections":["接下来是这部作品的第二乐章。"],"covered_topics":["贝多芬｜生平"]}""",
        )

        assertEquals(listOf("接下来是这部作品的第二乐章。"), response.sections)
        assertEquals(listOf("贝多芬｜生平"), response.coveredTopics)
    }
}
