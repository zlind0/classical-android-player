package com.aurora.music.data.llm

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.random.Random

/**
 * 曲库元数据翻译的 JSON 协议。
 *
 * 请求：`{"aB3z":"Ein Heldenleben, op.40", ...}`。key 是每批随机生成的 4 位
 * `[0-9a-zA-Z]`，只用于把回包对回原文，避免模型按行号猜测或重排。
 */
object SongTranslationJson {
    private val gson = Gson()
    private const val KEY_CHARS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    fun systemPrompt(language: String): String =
        "你是音乐元数据本地化助手。输入是一个 JSON 对象：键是 4 位随机标识，值是曲名、作品名、" +
            "乐章名、作曲家、乐团或专辑名。把每个值翻译成$language。\n" +
            "规则：\n" +
            "1. 只输出一个 JSON 对象，键与输入完全一致，不要增删键，不要解释，不要 Markdown 代码块。\n" +
            "2. 保留作品编号、调性、Op./BWV/K./D. 等编号、年份和演奏者标识；使用古典音乐通行译名。但是如果其中尤其是开头结尾，出现了明显与音乐无关的无意义字符串或者无意义的数字，请删去。\n" +
            "3. 已经是${language}的内容原样返回。\n" +
            "4. 每个值是独立元素，不要合并，也不要把相邻条目拼在一起。"

    /** 生成一批请求：随机 key → 原文。 */
    fun encode(sources: List<String>): Pair<String, Map<String, String>> {
        val keyToSource = LinkedHashMap<String, String>()
        val used = HashSet<String>()
        sources.forEach { source ->
            var key: String
            do {
                key = buildString(4) {
                    repeat(4) { append(KEY_CHARS[Random.nextInt(KEY_CHARS.length)]) }
                }
            } while (!used.add(key))
            keyToSource[key] = source
        }
        val obj = JsonObject()
        keyToSource.forEach { (k, v) -> obj.addProperty(k, v) }
        return gson.toJson(obj) to keyToSource
    }

    /** 回包 key → 译文；容忍代码围栏、前后废话、数组和嵌套 translations。 */
    fun parse(raw: String): Map<String, String> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val objStart = cleaned.indexOf('{')
        val arrStart = cleaned.indexOf('[')
        val start = when {
            arrStart >= 0 && (objStart < 0 || arrStart < objStart) -> arrStart
            objStart >= 0 -> objStart
            else -> -1
        }
        require(start >= 0) { "模型没有返回 JSON" }
        val end = if (cleaned[start] == '{') cleaned.lastIndexOf('}') else cleaned.lastIndexOf(']')
        require(end > start) { "模型返回的 JSON 不完整" }

        val element = JsonParser.parseString(
            cleaned.substring(start, end + 1)
                // 本地模型偶尔留尾逗号；只修 JSON 结构里逗号紧跟右括号的情况。
                .replace(Regex(",\\s*([}\\]])"), "$1"),
        )
        val out = LinkedHashMap<String, String>()
        fun put(key: String?, value: String?) {
            val k = key?.trim().orEmpty()
            val v = value?.trim().orEmpty()
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
        fun readArray(array: JsonArray) {
            array.forEach { el ->
                if (!el.isJsonObject) return@forEach
                val o = el.asJsonObject
                val key = o.stringOrNull("key") ?: o.stringOrNull("id")
                val text = o.stringOrNull("translation")
                    ?: o.stringOrNull("translated")
                    ?: o.stringOrNull("text")
                put(key, text)
            }
        }
        fun readObject(obj: JsonObject) {
            obj.entrySet().forEach { (key, value) ->
                if (value.isJsonPrimitive) put(key, runCatching { value.asString }.getOrNull())
            }
        }

        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val nested = obj.get("translations")
                when {
                    nested != null && nested.isJsonObject -> readObject(nested.asJsonObject)
                    nested != null && nested.isJsonArray -> readArray(nested.asJsonArray)
                    else -> {
                        val array = obj.get("lines")?.takeIf { it.isJsonArray }?.asJsonArray
                            ?: obj.get("result")?.takeIf { it.isJsonArray }?.asJsonArray
                        if (array != null) readArray(array) else readObject(obj)
                    }
                }
            }
            element.isJsonArray -> readArray(element.asJsonArray)
        }
        require(out.isNotEmpty()) { "回包里没有可用译文" }
        return out
    }

    private fun JsonObject.stringOrNull(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }
}
