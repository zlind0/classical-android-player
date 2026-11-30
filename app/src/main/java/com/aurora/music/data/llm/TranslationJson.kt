package com.aurora.music.data.llm

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.roundToLong

/**
 * 「读取字幕文字」模式的 JSON 协议：一次请求翻一批字幕，一行进、一行出。
 *
 * 系统提示词带目标语言；用户内容是最紧凑的 id → 原文 KV 对象：
 * ```
 * {"61":"原文一","68":"原文二"}
 * ```
 * 期望回包也是同样的 KV（也兼容旧的 lines 数组，模型偶尔会自己加壳）：
 * ```
 * {"61":"译文一","68":"译文二"}
 * ```
 *
 * 请求里的 id 只是本批次内的行号：起始整秒（从 0 起）最短，模型回原样即可。
 * 缓存 / 落盘用的稳定 key 另见 [keyOf]，两者不混用。
 */
object TranslationJson {

    data class Line(val id: String, val text: String)

    private val gson = Gson()

    /** 字幕条和译文共用的稳定 key：起点毫秒-终点毫秒。 */
    fun keyOf(startSec: Double, endSec: Double): String =
        "${(startSec * 1000).roundToLong()}-${(endSec * 1000).roundToLong()}"

    /**
     * 系统提示词：只放规则和目标语言，尽量短——它每次请求都会重新计 token。
     */
    fun systemPrompt(language: String): String =
        "输入是 {\"61\":\"原文\"} 形式的 JSON。把每个值翻译成$language，" +
            "只输出 {\"61\":\"译文\"}，键原样返回，不要解释或代码块。这是语音识别的连续文本，翻译时可以根据上下文对内容进行修饰，也可以修正一些语音识别中的错误。使用偏口语的自然语言输出。"

    /** 用户内容：`{"61":"原文",...}`，比带 target_language / lines 包装省很多 token。 */
    fun encode(lines: List<Line>): String {
        val obj = JsonObject()
        for (line in lines) obj.addProperty(line.id, line.text)
        return gson.toJson(obj)
    }

    /**
     * 解析模型回包：优先按 id → 译文的 KV 读，兼容 lines / translations / result
     * 数组；容忍代码围栏、前后废话、字段顺序变化。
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

        val array = obj.getAsJsonArray("lines")
            ?: obj.getAsJsonArray("translations")
            ?: obj.getAsJsonArray("result")
        val out = LinkedHashMap<String, String>()
        if (array != null) {
            array.forEach { el ->
                val o = el.asJsonObject
                val id = (o.stringOrNull("id") ?: o.stringOrNull("key"))?.trim() ?: return@forEach
                val text = o.stringOrNull("text")
                    ?: o.stringOrNull("translation")
                    ?: o.stringOrNull("translated")
                    ?: return@forEach
                if (text.isNotBlank()) out[id] = text.trim()
            }
        } else {
            for ((key, value) in obj.entrySet()) {
                val id = key.trim()
                if (id.isEmpty() || !value.isJsonPrimitive) continue
                val text = runCatching { value.asString }.getOrNull()?.trim().orEmpty()
                if (id.isNotEmpty() && text.isNotBlank()) out[id] = text
            }
        }
        require(out.isNotEmpty()) { "回包里没有可用译文" }
        return out
    }

    private fun JsonObject.stringOrNull(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }
}
