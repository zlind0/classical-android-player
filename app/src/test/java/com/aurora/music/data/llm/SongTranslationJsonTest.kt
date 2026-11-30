package com.aurora.music.data.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SongTranslationJsonTest {

    @Test
    fun encodeUsesFourCharAlphanumericKeys() {
        val (json, keyToSource) = SongTranslationJson.encode(
            listOf("Ein Heldenleben, op.40", "Berliner Philharmoniker"),
        )
        assertEquals(2, keyToSource.size)
        keyToSource.keys.forEach { key ->
            assertEquals(4, key.length)
            assertTrue(key.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' })
        }
        assertTrue(json.contains("Ein Heldenleben"))
    }

    @Test
    fun parsesKeyValueResponse() {
        val map = SongTranslationJson.parse("""{"aB3z":"英雄生涯，作品40","K9mQ":"柏林爱乐乐团"}""")
        assertEquals("英雄生涯，作品40", map["aB3z"])
        assertEquals("柏林爱乐乐团", map["K9mQ"])
    }

    @Test
    fun parsesFencedAndNestedResponse() {
        val map = SongTranslationJson.parse(
            """
            ```json
            {"translations":{"aB3z":"英雄生涯","K9mQ":"柏林爱乐乐团"}}
            ```
            """.trimIndent(),
        )
        assertEquals("英雄生涯", map["aB3z"])
        assertEquals("柏林爱乐乐团", map["K9mQ"])
    }

    @Test
    fun parsesBareArrayResponse() {
        val map = SongTranslationJson.parse(
            """[{"key":"aB3z","translation":"英雄生涯"},{"key":"K9mQ","text":"柏林爱乐乐团"}]""",
        )
        assertEquals("英雄生涯", map["aB3z"])
        assertEquals("柏林爱乐乐团", map["K9mQ"])
    }

    @Test
    fun toleratesTrailingComma() {
        val map = SongTranslationJson.parse("""{"aB3z":"英雄生涯","K9mQ":"柏林爱乐乐团",}""")
        assertEquals("英雄生涯", map["aB3z"])
        assertEquals("柏林爱乐乐团", map["K9mQ"])
    }
}
