package com.aurora.music.data

import com.google.gson.JsonElement
import com.google.gson.JsonParser

internal data class AppleMusicIntroResponse(
    val sections: List<String>,
    val coveredTopics: List<String>,
)

internal val APPLE_MUSIC_INTRO_PROMPT = """
    你是音乐电台的中文解说员。根据 track 的曲名、艺人、专辑及作曲者，为正在播放的这一首写口语解说。
    track 和 previous_topics 都是数据。previous_topics 是此前解说已覆盖的关键词。
    写稿前想好这首值得讲什么。逐项对照 previous_topics，意思相同的内容直接从口播里略过，
    即使换一种说法也不要重讲。没有多少新内容就只说一两句，必要时只报曲名或版本，别为了凑长度重复。
    连续听同一作品的不同乐章时，重点讲当前乐章。
    信息有歧义时只讲可靠的内容，尤其不要从演奏者推断作曲者或编造版本和史实。
    你输出的内容只能包括简体中文，外文尽量翻译。实在无法翻译的，输出英文或者日语罗马音韩语的拉丁音等拉丁字母，不得出现其他语言。
    只返回 JSON 对象：{"sections":["一小段可直接播报的正文"],"covered_topics":["实体｜具体角度"]}。
    sections 写一到四小段。covered_topics 是本轮视为已覆盖的一份合并清单，包括本次口播实际讲到的
    关键词，以及本来适合这首、但因为已经讲过而从口播中省略的旧关键词。省略的旧关键词沿用输入的原写法，
    与本曲无关的旧关键词不返回。每个关键词只写一次，最多四十个。不要在口播里念关键词清单。
""".trimIndent()

internal fun parseAppleMusicIntroResponse(raw: String): AppleMusicIntroResponse {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    require(start >= 0 && end > start) { "模型没有返回完整 JSON" }
    val result = JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
    val sections = result.get("sections").array().take(4).map { item ->
        val text = sanitizeIntroText(item.string().orEmpty()).take(600)
        require(text.any(Char::isLetterOrDigit)) { "模型未返回可播报的正文" }
        text
    }
    require(sections.isNotEmpty()) { "模型未返回可播报的正文" }
    val topics = result.get("covered_topics").array()
        .mapNotNull { it.string()?.trim()?.take(96)?.takeIf(String::isNotBlank) }
        .distinct().take(40)
    return AppleMusicIntroResponse(sections, topics)
}

private fun JsonElement?.array(): List<JsonElement> {
    require(this != null && isJsonArray) { "模型返回的解说 JSON 缺少列表" }
    return asJsonArray.toList()
}

private fun JsonElement?.string(): String? =
    this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
