package com.aurora.music.data.siri

import com.aurora.music.data.remote.ChatMessage
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SiriConversationTest {
    private val system = ChatMessage("system", "instructions")

    @Test
    fun memoryIsOptionalAndBoundedEvenWithSupplementaryCharacters() {
        val action = """"action":"listen","args":{}"""
        assertNull(parseSiriCommand("{$action}")!!.memory)
        assertNull(parseSiriCommand("""{$action,"memory":42}""")!!.memory)
        assertNull(parseSiriCommand("""{$action,"memory":"  "}""")!!.memory)
        assertEquals("待选择", parseSiriCommand("""{"memory":" 待选择 ",$action}""")!!.memory)
        val long = "曲".repeat(239) + "🎵"
        assertEquals(long, parseSiriCommand("""{$action,"memory":"${long}超长"}""")!!.memory)
    }

    @Test
    fun trimsInsideBatchesAndKeepsMatchingResultsAndOriginalRequest() {
        val history = SiriConversation()
        history.begin("选择录音")
        for (start in listOf(1, 9, 17)) {
            val numbers = start..start + 7
            val calls = numbers.joinToString(",") { """{"action":"search","args":{"query":"$it"}}""" }
            val command = parseSiriCommand("""{"calls":[$calls],"memory":"旧摘要"}""")!!
            history.record(command, numbers.map { mapOf("action" to "search", "result" to it) })
        }
        history.begin("继续")
        val messages = history.messages(system, SiriMemory("新摘要", 1000))
        assertEquals(system, messages.first())
        assertTrue(messages[1].content.contains("新摘要"))
        assertEquals("选择录音", messages[2].content)
        assertTrue(messages.none { "旧摘要" in it.content })
        val calls = messages.filter { it.role == "assistant" }.flatMap {
            parseSiriCommand(it.content)!!.calls.map { call -> call.args["query"].asInt }
        }
        val results = messages.filter { it.content.startsWith("Tool observation") }.flatMap {
            JsonParser.parseString(it.content.substringAfter('\n')).asJsonObject.getAsJsonArray("results")
                .map { item -> item.asJsonObject["result"].asInt }
        }
        assertEquals((5..24).toList(), calls)
        assertEquals(calls, results)
        assertEquals("继续", messages.last().content)
    }

    @Test
    fun skippedCallsAndFormatRetriesDoNotConsumeBudgetAndReopeningDropsHistory() {
        val history = SiriConversation()
        val single = parseSiriCommand("""{"action":"get_now_playing","args":{}}""")!!
        repeat(20) {
            history.begin("请求 $it")
            history.record(single, listOf(mapOf("result" to it)))
        }
        history.begin("播放")
        history.retry("wrong format")
        val failed = parseSiriCommand("""{"calls":[{"action":"search","args":{}},{"action":"play_tracks","args":{}}]}""")!!
        history.record(failed, listOf(mapOf("result" to mapOf("error" to "missing")), mapOf("skipped" to true)))
        val messages = history.messages(system, SiriMemory())
        assertEquals("请求 1", messages[1].content)
        assertEquals(20, messages.count { it.role == "assistant" })
        assertTrue(messages.none { "wrong format" in it.content })
        val reopened = SiriConversation().apply { begin("换个版本") }
        val next = reopened.messages(system, SiriMemory("上次听的是月光", 1000))
        assertEquals(3, next.size)
        assertTrue(next[1].content.contains("上次听的是月光"))
        assertEquals("换个版本", next.last().content)
    }
}
