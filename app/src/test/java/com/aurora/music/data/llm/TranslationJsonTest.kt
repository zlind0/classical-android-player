package com.aurora.music.data.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TranslationJsonTest {

    @Test
    fun encodesTargetLanguageAndLines() {
        val json = TranslationJson.encode(
            "简体中文",
            listOf(
                TranslationJson.Line("100-200", "Hello."),
                TranslationJson.Line("200-300", "World."),
            ),
        )
        assertEquals(
            "{\"target_language\":\"简体中文\",\"lines\":[{\"id\":\"100-200\",\"text\":\"Hello.\"},{\"id\":\"200-300\",\"text\":\"World.\"}]}",
            json,
        )
    }

    @Test
    fun parsesPlainResponse() {
        val map = TranslationJson.parse(
            """{"lines":[{"id":"100-200","text":"你好。"},{"id":"200-300","text":"世界。"}]}""",
        )
        assertEquals("你好。", map["100-200"])
        assertEquals("世界。", map["200-300"])
    }

    @Test
    fun parsesFencedResponseWithProse() {
        val map = TranslationJson.parse(
            """
            好的，以下是译文：
            ```json
            {"lines":[{"id":"1-2","text":"第一句"}]}
            ```
            """.trimIndent(),
        )
        assertEquals("第一句", map["1-2"])
    }

    @Test
    fun acceptsAlternateFieldNames() {
        val map = TranslationJson.parse(
            """{"translations":[{"key":"9-10","translation":"最后一句"}]}""",
        )
        assertEquals("最后一句", map["9-10"])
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
