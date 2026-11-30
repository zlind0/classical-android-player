package com.aurora.music.data.llm

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.roundToLong

/**
 * 「读取字幕文字」模式的 JSON 协议：一次请求翻一批字幕，一行进、一行出。
 *
 * 请求：
 * ```json
 * {"target_language":"简体中文","lines":[{"id":"61","text":"..."}]}
 * ```
 * 响应：
 * ```json
 * {"lines":[{"id":"61","text":"..."}]}
 * ```
 *
 * 请求里的 id 只是本批次内的行号：起始整秒（从 0 起）最短，模型回原样即可。
 * 缓存 / 落盘用的稳定 key 另见 [keyOf]，两者不混用。
 */
object TranslationJson {

    data class Line(val id: String, val text: String)

    private data class Request(val target_language: String, val lines: List<Line>)

    private val gson = Gson()

    /** 字幕条和译文共用的稳定 key：起点毫秒-终点毫秒。 */
    fun keyOf(startSec: Double, endSec: Double): String =
        "${(startSec * 1000).roundToLong()}-${(endSec * 1000).roundToLong()}"

    fun prompt(language: String): String = """
        你是字幕翻译。把下面 JSON 中 lines 数组里的每一条 text 翻译成$language。
        只输出 JSON，格式必须完全如下：
        {"lines":[{"id":"原样返回的 id","text":"译文"}]}
        要求：
        - id 必须原样返回，不能新增、遗漏或改顺序；
        - lines 的条数与输入完全一致；
        - 不要输出原文、解释、编号或 Markdown 代码块。
    """.trimIndent()

    fun encode(language: String, lines: List<Line>): String =
        gson.toJson(Request(language, lines))

    /**
     * 解析模型回包：容忍代码围栏、前后废话、字段顺序变化。
     * 解析不出任何一行时抛异常，由调用方降级成单行请求。
     */
    fun parse(raw: String): Map<String, String> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        require(start >= 0 && end > start) { "模型没有返回 JSON" }
        val obj = JsonParser.parseString(cleaned.substring(start, end + 1)).asJsonObject
        val arr = obj.getAsJsonArray("lines")
            ?: obj.getAsJsonArray("translations")
            ?: obj.getAsJsonArray("result")
            ?: error("回包里没有 lines 数组")
        val out = LinkedHashMap<String, String>()
        arr.forEach { el ->
            val o = el.asJsonObject
            val id = (o.stringOrNull("id") ?: o.stringOrNull("key"))?.trim() ?: return@forEach
            val text = o.stringOrNull("text")
                ?: o.stringOrNull("translation")
                ?: o.stringOrNull("translated")
                ?: return@forEach
            if (text.isNotBlank()) out[id] = text.trim()
        }
        require(out.isNotEmpty()) { "回包里没有可用译文" }
        return out
    }

    private fun JsonObject.stringOrNull(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }
}
