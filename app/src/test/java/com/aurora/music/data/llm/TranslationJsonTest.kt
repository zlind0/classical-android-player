package com.aurora.music.data.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationJsonTest {

    @Test
    fun encodesIdToTextKeyValuePairs() {
        val json = TranslationJson.encode(
            listOf(
                TranslationJson.Line("61", "Hello."),
                TranslationJson.Line("68", "World."),
            ),
        )
        assertEquals("{\"61\":\"Hello.\",\"68\":\"World.\"}", json)
    }

    @Test
    fun systemPromptCarriesTargetLanguage() {
        val prompt = TranslationJson.systemPrompt("简体中文")
        assertTrue(prompt.contains("简体中文"))
        assertTrue(prompt.contains("\"译文\""))
    }

    @Test
    fun parsesKeyValueResponse() {
        val map = TranslationJson.parse("""{"61":"你好。","68":"世界。"}""")
        assertEquals("你好。", map["61"])
        assertEquals("世界。", map["68"])
    }

    @Test
    fun stillParsesLegacyLinesArray() {
        val map = TranslationJson.parse(
            """{"lines":[{"id":"61","text":"你好。"},{"id":"68","text":"世界。"}]}""",
        )
        assertEquals("你好。", map["61"])
        assertEquals("世界。", map["68"])
    }

    @Test
    fun parsesFencedResponseWithProse() {
        val map = TranslationJson.parse(
            """
            好的，以下是译文：
            ```json
            {"1":"第一句"}
            ```
            """.trimIndent(),
        )
        assertEquals("第一句", map["1"])
    }

    @Test
    fun acceptsAlternateFieldNames() {
        val map = TranslationJson.parse(
            """{"translations":[{"key":"9","translation":"最后一句"}]}""",
        )
        assertEquals("最后一句", map["9"])
    }

    @Test
    fun rejectsNonJson() {
        assertThrows(IllegalArgumentException::class.java) {
            TranslationJson.parse("抱歉，我无法翻译这段内容。")
        }
    }

    @Test
    fun keyUsesRoundedMilliseconds() {
        assertEquals("12345-15678", TranslationJson.keyOf(12.3451, 15.6781))
    }
}
