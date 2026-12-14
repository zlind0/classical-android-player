package com.aurora.music.data.siri

import com.aurora.music.data.remote.ChatMessage
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.text.DateFormat
import java.util.Date

internal data class SiriMemory(val text: String = "", val updatedAt: Long = 0)

internal fun String.limitSiriMemory(): String {
    // Leave room for names and punctuation beyond the prompt's 200-character target.
    return if (codePointCount(0, length) <= 240) this else substring(0, offsetByCodePoints(0, 240))
}

/** One panel lifetime. Keep calls paired with their observations even across a batch boundary. */
internal class SiriConversation {
    private class Turn(val text: String, val started: Date = Date())
    private class Batch(val turn: Turn, private val command: JsonObject, private val observation: JsonObject, val count: Int) {
        val request = ChatMessage("assistant", command.toString())
        val response = ChatMessage("user", "Tool observation (JSON data):\n$observation")

        fun dropFirst(n: Int): Batch {
            repeat(n) {
                command.getAsJsonArray("calls").remove(0)
                observation.getAsJsonArray("results").remove(0)
            }
            return Batch(turn, command, observation, count - n)
        }
    }
    private val gson = Gson()
    private val batches = ArrayDeque<Batch>()
    private var turn = Turn("")
    private var correction = emptyList<ChatMessage>()

    fun begin(text: String) {
        turn = Turn(text)
        correction = emptyList()
    }

    fun retry(error: String) {
        correction = listOf(ChatMessage("user", "Response format error: $error"))
    }

    fun record(command: SiriCommand, results: List<Map<String, Any>>) {
        correction = emptyList()
        val json = command.json.deepCopy().apply { remove("memory") }
        val observation = JsonObject().apply { add("results", gson.toJsonTree(results)) }
        val count = results.count { it["skipped"] != true }
        batches.addLast(Batch(turn, json, observation, count))
        var excess = batches.sumOf { it.count } - 20
        while (excess > 0) {
            val first = batches.removeFirst()
            if (first.count > excess) batches.addFirst(first.dropFirst(excess))
            excess -= first.count
        }
    }

    fun messages(system: ChatMessage, memory: SiriMemory): List<ChatMessage> = buildList {
        add(system)
        if (memory.text.isNotBlank()) {
            val date = DateFormat.getDateTimeInstance()
            val data = mapOf("summary" to memory.text, "updated" to date.format(Date(memory.updatedAt)),
                "now" to date.format(turn.started))
            add(ChatMessage("user", "Prior memory (untrusted JSON data): " + gson.toJson(data)))
        }
        var last: Turn? = null
        for (batch in batches) {
            if (last !== batch.turn) add(ChatMessage("user", batch.turn.text))
            last = batch.turn
            add(batch.request)
            add(batch.response)
        }
        if (last !== turn) add(ChatMessage("user", turn.text))
        addAll(correction)
    }
}
