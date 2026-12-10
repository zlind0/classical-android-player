package com.aurora.music.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 局域网歌曲介绍同步：编解码往返、脏数据过滤、拉取策略。 */
class IntroSyncWireTest {

    @Test
    fun statsRoundTrip() {
        val json = IntroSyncWire.statsJson(deviceId = "dev-a", count = 12, detailed = 7, brief = 5)
        val stats = IntroSyncWire.parseStats(json)
        assertEquals(IntroSyncWire.VERSION, stats?.version)
        assertEquals("dev-a", stats?.deviceId)
        assertEquals(12, stats?.count)
        assertEquals(7, stats?.detailed)
        assertEquals(5, stats?.brief)
    }

    @Test
    fun statsRejectsUnknownVersionOrNegativeCount() {
        assertNull(IntroSyncWire.parseStats("""{"v":99,"count":1}"""))
        assertNull(IntroSyncWire.parseStats("""{"v":1,"count":-1}"""))
        assertNull(IntroSyncWire.parseStats(""))
    }

    @Test
    fun entriesRoundTripKeepsKindAndUnicode() {
        val json = IntroSyncWire.entriesJson(
            deviceId = "dev-b",
            entries = listOf(
                IntroSyncEntry("夜曲", "detailed", "肖邦的夜曲……", "gemma"),
                IntroSyncEntry("a\tb", "brief", "x\ny", ""),
            ),
        )
        val payload = IntroSyncWire.parsePayload(json)
        assertEquals(2, payload?.count)
        val rows = payload?.entries.orEmpty()
        assertEquals("detailed", rows[0].kind)
        assertEquals("肖邦的夜曲……", rows[0].content)
        assertEquals("gemma", rows[0].model)
    }

    @Test
    fun structuredIntroSyncIncludesReadableTextForOlderPeers() {
        val sections = listOf(IntroSection("work_series", "french suites", "法国组曲介绍。"))
        val composition = SongIntroCacheDb.Entry(
            "French Suite No. 4", IntroKind.DETAILED, encodeIntroSections(sections), "model",
            requestId = "request-1", requestTitle = "French Suite No. 4",
        )
        val movement = SongIntroCacheDb.Entry(
            "French Suite No. 4: Allemande", IntroKind.BRIEF, "第一乐章介绍。", "model",
            requestId = "request-1", requestTitle = "French Suite No. 4",
            movementTitle = "Allemande", movementIndex = 0, identity = "recording-and-movement",
        )
        val wire = listOf(composition, movement).map(IntroSyncWire::fromEntry)
        assertEquals("法国组曲介绍。", wire.first().content)

        val payload = IntroSyncWire.parsePayload(IntroSyncWire.entriesJson("dev", wire))!!
        val restored = IntroSyncWire.toEntries(payload)
        assertEquals(sections, decodeIntroSections(restored.first().content))
        assertEquals(listOf(composition, movement), restored)
    }

    @Test
    fun toEntriesSkipsBlankAndUnknownKind() {
        val json = IntroSyncWire.entriesJson(
            deviceId = "dev",
            entries = listOf(
                IntroSyncEntry("ok", "detailed", "正文", ""),
                IntroSyncEntry("", "brief", "空标题", ""),
                IntroSyncEntry("空正文", "brief", "", ""),
                IntroSyncEntry("未知类型", "other", "正文", ""),
            ),
        )
        val payload = IntroSyncWire.parsePayload(json)!!
        val rows = IntroSyncWire.toEntries(payload)
        assertEquals(listOf("ok"), rows.map { it.title })
        assertEquals(IntroKind.DETAILED, rows.single().kind)
    }

    @Test
    fun pullPolicyMatchesTranslationSync() {
        assertFalse(IntroSyncPolicy.shouldPull(0, 0, null))
        assertTrue(IntroSyncPolicy.shouldPull(0, 8, null))
        assertFalse(IntroSyncPolicy.shouldPull(100, 120, 120))
        assertTrue(IntroSyncPolicy.shouldPull(100, 135, 120))
    }
}
