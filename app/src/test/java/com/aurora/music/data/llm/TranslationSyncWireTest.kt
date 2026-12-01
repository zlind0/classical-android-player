package com.aurora.music.data.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 局域网翻译同步的线上格式：编解码往返、脏数据过滤、版本门槛。 */
class TranslationSyncWireTest {

    @Test
    fun statsRoundTrip() {
        val json = TranslationSyncWire.statsJson(
            deviceId = "dev-a",
            lang = "简体中文",
            count = 42,
            total = 77,
        )
        val stats = TranslationSyncWire.parseStats(json)
        assertEquals(TranslationSyncWire.VERSION, stats?.version)
        assertEquals("dev-a", stats?.deviceId)
        assertEquals("简体中文", stats?.lang)
        assertEquals(42, stats?.count)
        assertEquals(77, stats?.total)
    }

    @Test
    fun statsRejectsUnknownVersionOrNegativeCount() {
        assertNull(TranslationSyncWire.parseStats("""{"v":99,"count":1}"""))
        assertNull(TranslationSyncWire.parseStats("""{"v":1,"count":-1}"""))
        assertNull(TranslationSyncWire.parseStats(""))
        assertNull(TranslationSyncWire.parseStats("not json"))
    }

    @Test
    fun entriesRoundTripKeepsUnicode() {
        val json = TranslationSyncWire.entriesJson(
            deviceId = "dev-b",
            lang = "日本語",
            entries = listOf(
                TranslationSyncEntry("夜曲", "ノクターン"),
                TranslationSyncEntry("a\tb\"c", "x\ny"),
            ),
        )
        val payload = TranslationSyncWire.parsePayload(json)
        assertEquals("dev-b", payload?.deviceId)
        assertEquals("日本語", payload?.lang)
        assertEquals(2, payload?.count)
        val rows = payload?.entries.orEmpty()
        assertEquals("夜曲", rows[0].source)
        assertEquals("ノクターン", rows[0].translated)
        assertEquals("a\tb\"c", rows[1].source)
        assertEquals("x\ny", rows[1].translated)
    }

    @Test
    fun toEntriesSkipsBlankRows() {
        val json = TranslationSyncWire.entriesJson(
            deviceId = "dev",
            lang = "简体中文",
            entries = listOf(
                TranslationSyncEntry("ok", "好"),
                TranslationSyncEntry("", "空原文"),
                TranslationSyncEntry("空译文", ""),
            ),
        )
        val payload = TranslationSyncWire.parsePayload(json)
        val rows = TranslationSyncWire.toEntries(payload!!, "简体中文")
        assertEquals(listOf("ok"), rows.map { it.source })
        assertEquals("简体中文", rows.single().targetLang)
    }

    @Test
    fun toEntriesRejectsLanguageMismatch() {
        // 对端刚切了语言：这一批不能按当前语言落库。
        val json = TranslationSyncWire.entriesJson(
            deviceId = "dev",
            lang = "English",
            entries = listOf(TranslationSyncEntry("夜曲", "Nocturne")),
        )
        val payload = TranslationSyncWire.parsePayload(json)!!
        assertTrue(TranslationSyncWire.toEntries(payload, "简体中文").isEmpty())
    }

    @Test
    fun payloadRejectsUnknownVersion() {
        assertNull(TranslationSyncWire.parsePayload("""{"v":2,"lang":"简体中文","entries":[]}"""))
        assertNull(TranslationSyncWire.parsePayload(null))
    }
}
