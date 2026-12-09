package com.aurora.music.data.siri

import com.aurora.music.data.SiriToolHintMode
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import java.io.StringReader

internal data class SiriCommand(val json: JsonObject, val preamble: String)

private val commandStart = Regex("""\{\s*"(?:action|args|done|announce|show_hint)"\s*:""")
private val openingFence = Regex("""\s*```(?:json)?\s*$""", RegexOption.IGNORE_CASE)

internal fun parseSiriCommand(response: String): SiriCommand? {
    val candidates = commandStart.findAll(response).mapNotNull { start ->
        val json = runCatching {
            JsonParser.parseReader(JsonReader(StringReader(response.substring(start.range.first)))).asJsonObject
        }.getOrNull() ?: return@mapNotNull null
        val action = json.get("action")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        val tool = action?.isString == true && json.get("args")?.isJsonObject == true
        val done = json.keySet().all { it == "done" || it == "announce" } && json.get("done")?.toString() == "true"
        if (!tool && !done) return@mapNotNull null
        val preamble = response.substring(0, start.range.first).replace(openingFence, "").trim()
        SiriCommand(json, preamble)
    }.take(2).toList()
    return candidates.singleOrNull()
}

internal fun SiriToolHintMode.shouldAnnounce(command: JsonObject?): Boolean = when (this) {
    SiriToolHintMode.OFF -> false
    SiriToolHintMode.AI -> command?.get("announce")?.toString() == "true"
    SiriToolHintMode.ON -> true
}

internal fun siriPrompt(template: String, mode: SiriToolHintMode): String = template
    .replace("{{VOICE_TOOL}}", if (mode == SiriToolHintMode.OFF)
        "- speak(text): Read a short plain-text reply in the user's language aloud and display it.\n" else "")
    .replace("{{VOICE_GUIDANCE}}", when (mode) {
        SiriToolHintMode.OFF -> "Use speak for a brief spoken reply or question, and display for longer details."
        SiriToolHintMode.AI -> "Set the top-level JSON field announce to true to read your preamble aloud, " +
            "or omit it for silence. A short question before a listen action should use announce: true."
        SiriToolHintMode.ON -> "A brief sentence before the JSON action or done object is displayed and read aloud."
    } + " Preamble text is optional. For routine lookups, omit it when it adds nothing. " +
        "The built-in lookup status is only shown on screen. Set the top-level JSON field show_hint to false to hide it.")
