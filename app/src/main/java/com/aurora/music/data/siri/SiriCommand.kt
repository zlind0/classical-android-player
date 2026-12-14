package com.aurora.music.data.siri

import com.aurora.music.data.SiriToolHintMode
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal data class SiriToolCall(val action: String, val args: JsonObject, val showHint: Boolean) {
    val endsTurn: Boolean get() = action == "play_tracks" || action == "listen"
}

internal data class SiriCommand(val json: JsonObject, val preamble: String, val calls: List<SiriToolCall>) {
    val memory: String? get() = json.get("memory")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString?.trim()?.takeIf { it.isNotEmpty() }?.limitSiriMemory()
}

private const val MAX_BATCH_SIZE = 8
private val commandStart = Regex("""\{\s*"(?:action|args|calls|done|announce|show_hint|memory)"\s*:""")
private val openingFence = Regex("""\s*```(?:json)?\s*$""", RegexOption.IGNORE_CASE)

internal fun parseSiriCommand(response: String): SiriCommand? {
    val start = commandStart.find(response)?.range?.first ?: return null
    val payload = response.substring(start).trimEnd().removeSuffix("```").trimEnd()
    val json = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return null
    val defaultShowHint = json.get("show_hint")?.toString() != "false"
    val calls = when {
        json.keySet().all { it in setOf("done", "announce", "memory") } && json.get("done")?.toString() == "true" ->
            emptyList()
        json.has("calls") -> {
            if (json.keySet().any { it !in setOf("calls", "announce", "show_hint", "memory") }) return null
            val batch = json.get("calls").takeIf { it.isJsonArray }?.asJsonArray ?: return null
            if (batch.size() !in 1..MAX_BATCH_SIZE) return null
            batch.map { item ->
                val call = item.takeIf { it.isJsonObject }?.asJsonObject ?: return null
                parseSiriToolCall(call, defaultShowHint) ?: return null
            }
        }
        else -> listOf(parseSiriToolCall(json, defaultShowHint) ?: return null)
    }
    if (calls.dropLast(1).any { it.endsTurn }) return null
    val preamble = response.substring(0, start).replace(openingFence, "").trim()
    return SiriCommand(json, preamble, calls)
}

private fun parseSiriToolCall(json: JsonObject, defaultShowHint: Boolean): SiriToolCall? {
    val action = json.get("action")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString?.takeIf(String::isNotBlank) ?: return null
    val args = json.get("args")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    if (json.has("done") || json.has("calls")) return null
    val showHint = json.get("show_hint")?.let { it.toString() != "false" } ?: defaultShowHint
    return SiriToolCall(action, args, showHint)
}

internal fun SiriToolHintMode.shouldAnnounce(command: JsonObject?): Boolean = when (this) {
    SiriToolHintMode.OFF -> false
    SiriToolHintMode.AI -> command?.get("announce")?.toString() == "true"
    SiriToolHintMode.ON -> true
}

internal fun siriPrompt(template: String, mode: SiriToolHintMode): String = template
    .replace("{{VOICE_GUIDANCE}}", when (mode) {
        SiriToolHintMode.OFF -> "Tool progress remarks in a preamble are silent."
        SiriToolHintMode.AI -> "Set the top-level JSON field announce to true to read a tool progress preamble aloud."
        SiriToolHintMode.ON -> "A tool progress preamble is displayed and read aloud."
    } + " Preambles are optional and only for tool progress. Omit them for routine lookups and display_or_speak. " +
        "The built-in lookup status is only shown on screen. Set the top-level JSON field show_hint to false to hide it.")

internal data class SiriReply(val text: String, val speak: Boolean)

internal fun parseSiriReply(args: JsonObject): SiriReply {
    val voice = args.get("speak")
    require(voice == null || voice.isJsonPrimitive && voice.asJsonPrimitive.isBoolean) {
        "Set speak to true or false."
    }
    val speak = voice?.asBoolean ?: true
    val text = args.get("text")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString?.trim().orEmpty()
    val limit = if (speak) 320 else 8000
    require(text.isNotBlank() && text.length <= limit) {
        "Provide text up to $limit characters. Set speak=false for longer details."
    }
    return SiriReply(text, speak)
}
