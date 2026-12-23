package com.aurora.music.data

import com.aurora.music.data.remote.ChatMessage
import com.aurora.music.model.Song
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale
import kotlin.random.Random

const val MAX_INTRO_MOVEMENTS: Int = 100
private const val RANDOM_ID_CHARS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
private val introJsonGson = Gson()

data class MajorKey(
    val albumKey: String,
    val major: String,
)

/** 作品键的单条持久化编码，避免为一个小状态引入 JSON。 */
fun MajorKey.encodeForStore(): String = "$albumKey\u001F$major"

fun decodeMajorKeyForStore(value: String?): MajorKey? {
    if (value.isNullOrEmpty()) return null
    val idx = value.indexOf('\u001F')
    if (idx < 0) return null
    return MajorKey(value.substring(0, idx), value.substring(idx + 1))
}

data class MinorEntry(
    val song: Song,
    val minorTitle: String,
)

data class MajorGroup(
    val albumKey: String,
    val majorTitle: String,
    val currentIndex: Int,
    val items: List<MinorEntry>,
) {
    val majorKey: MajorKey get() = MajorKey(albumKey, majorTitle)
    val currentMinor: MinorEntry get() = items[currentIndex]
}

// A failed lookup must not turn a movement into a standalone composition.
internal suspend fun resolveIntroGroup(
    song: Song,
    briefMinorIntro: Boolean,
    resolve: suspend (Song) -> MajorGroup?,
): MajorGroup? = if (briefMinorIntro) resolve(song) else null

// Limit the request, keeping the work identity and absolute movement indices intact.
internal fun MajorGroup.requestIndices(): IntRange {
    val start = currentIndex / MAX_INTRO_MOVEMENTS * MAX_INTRO_MOVEMENTS
    return start until minOf(start + MAX_INTRO_MOVEMENTS, items.size)
}

internal fun MajorGroup.encodeIntroRequest(
    trackTags: List<TrackId3>,
    needComposition: Boolean,
    missingIndices: List<Int>,
): EncodedIntroRequest = encodeIntroJsonRequest(
    composition = resolveCompositionId3(majorTitle, trackTags),
    needComposition = needComposition,
    missingMovements = missingIndices.map { it to items[it].minorTitle },
)

data class TrackId3(
    val sortKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val composer: String,
    val albumArtist: String,
)

data class CompositionId3(
    val title: String,
    val artist: String,
    val album: String,
    val composer: String,
    val albumArtist: String,
)

data class EncodedIntroRequest(
    val userJson: String,
    val idToMovementIndex: Map<String, Int>,
)

data class ParsedIntroResponse(
    val composition: String?,
    val movements: Map<String, String>,
    val sections: List<IntroSection> = emptyList(),
)

data class IntroSection(val type: String, val keyword: String?, val text: String)

fun ParsedIntroResponse.requireCompositionSections(): List<IntroSection> {
    val types = sections.map { it.type }.toSet()
    require(types.containsAll(listOf("era", "composer", "work_series"))) {
        "模型未返回完整的时代背景、作曲家和作品系列介绍"
    }
    return sections
}

data class IntroTopic(val type: String, val keyword: String, val scope: String = "")

const val DEFAULT_INTRO_REPEAT_INTERVAL_MINUTES = 30
val INTRO_REPEAT_INTERVAL_OPTIONS = listOf(0, 10, 30, 60, 120, 300, 1800)

fun resolveIntroRepeatIntervalMinutes(value: Int?): Int =
    value?.takeIf { it in INTRO_REPEAT_INTERVAL_OPTIONS } ?: DEFAULT_INTRO_REPEAT_INTERVAL_MINUTES

fun shouldPlayIntroSection(
    lastPlayedMs: Long?,
    nowMs: Long,
    intervalMinutes: Int,
): Boolean = lastPlayedMs == null || nowMs - lastPlayedMs >= intervalMinutes * 60_000L

fun IntroSection.topic(composer: String?, workScope: String): IntroTopic = when {
    keyword == null -> IntroTopic(type, "", workScope)
    type == "work_series" -> IntroTopic(type, keyword, composer ?: workScope)
    else -> IntroTopic(type, keyword)
}

fun List<IntroSection>.introComposer(): String? =
    firstOrNull { it.type == "composer" }?.keyword?.substringBefore(',')

fun encodeIntroSections(sections: List<IntroSection>): String {
    val items = JsonArray()
    for (section in sections) {
        items.add(JsonObject().apply {
            addProperty("type", section.type)
            addProperty("keyword", section.keyword)
            addProperty("text", section.text)
        })
    }
    return introJsonGson.toJson(items)
}

fun decodeIntroSections(value: String?): List<IntroSection> {
    if (value.isNullOrBlank() || !value.trimStart().startsWith("[")) return emptyList()
    return runCatching { parseIntroSections(JsonParser.parseString(value)) }.getOrDefault(emptyList())
}

private fun parseIntroSections(value: JsonElement?): List<IntroSection> {
    if (value?.isJsonArray != true) return emptyList()
    return value.asJsonArray.mapNotNull { element ->
        if (!element.isJsonObject) return@mapNotNull null
        val item = element.asJsonObject
        val type = item.stringOrNull("type")?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val text = item.stringOrNull("text")?.let(::sanitizeIntroText)
            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val keyword = item.stringOrNull("keyword")?.trim()?.takeIf { it.isNotEmpty() }
        IntroSection(type, normalizeIntroKeyword(type, keyword), text)
    }
}

private fun normalizeIntroKeyword(type: String, keyword: String?): String? {
    val normalized = keyword?.lowercase(Locale.ROOT)?.replace(Regex("\\s+"), " ") ?: return null
    if (type == "work_series") return normalized.replace(Regex("\\bno\\.\\s*(?=\\d)"), "no.")
    if (type != "era" && type != "composer") return normalized
    val name = normalized.substringBefore(',').trim()
    val number = normalized.substringAfter(',', "").trim().toIntOrNull()
        ?.takeIf { it >= 0 } ?: return null
    return name.takeIf { it.isNotEmpty() }?.let { "$it,${number / 10 * 10}" }
}

enum class SongIntroRingState { NONE, SPINNING, SOLID }

/** 根据三态模式与当前/下一首的请求与缓存状态决定外圈样式。 */
fun resolveIntroRingState(state: SongIntroState): SongIntroRingState = when (state.mode) {
    SongIntroMode.OFF -> SongIntroRingState.SOLID
    SongIntroMode.ONCE -> when {
        state.requesting -> SongIntroRingState.SPINNING
        state.busy -> SongIntroRingState.SOLID
        else -> SongIntroRingState.NONE
    }
    SongIntroMode.ALWAYS_ON -> when {
        state.requesting || state.nextRequesting -> SongIntroRingState.SPINNING
        state.busy || state.nextCached -> SongIntroRingState.SOLID
        else -> SongIntroRingState.NONE
    }
}

/** 点击问号按钮后的三态迁移：未开启 → 一次性 → 常开 → 未开启。 */
fun nextModeOnClick(current: SongIntroMode): SongIntroMode = when (current) {
    SongIntroMode.OFF -> SongIntroMode.ONCE
    SongIntroMode.ONCE -> SongIntroMode.ALWAYS_ON
    SongIntroMode.ALWAYS_ON -> SongIntroMode.OFF
}

/**
 * 少数服从多数选出大作品字段值；忽略空白值；票数相同时挑文件名字母序靠前的条目。
 */
fun resolveMajorityTag(
    entries: List<TrackId3>,
    selector: (TrackId3) -> String,
): String {
    if (entries.isEmpty()) return ""
    val counts = LinkedHashMap<String, Int>()
    for (entry in entries.sortedBy { it.sortKey }) {
        val value = selector(entry).trim()
        if (value.isNotEmpty()) {
            counts[value] = (counts[value] ?: 0) + 1
        }
    }
    var bestValue = ""
    var bestCount = 0
    for ((value, count) in counts) {
        if (count > bestCount) {
            bestCount = count
            bestValue = value
        }
    }
    return bestValue
}

fun resolveCompositionId3(title: String, tracks: List<TrackId3>): CompositionId3 =
    CompositionId3(
        title = title.trim(),
        artist = resolveMajorityTag(tracks) { it.artist },
        album = resolveMajorityTag(tracks) { it.album },
        composer = resolveMajorityTag(tracks) { it.composer },
        albumArtist = resolveMajorityTag(tracks) { it.albumArtist },
    )

/**
 * 统一构造 JSON 请求：
 * - 单曲：`composition` + `need_composition: true`（无 `movements`）
 * - 套曲：`composition` + `need_composition` + `movements`（最多 100 个，不切割），
 *   每个 movement 分配随机 4 位 `[0-9a-zA-Z]` 唯一 id 防呆。
 */
fun encodeIntroJsonRequest(
    composition: CompositionId3,
    needComposition: Boolean,
    missingMovements: List<Pair<Int, String>>,
    random: Random = Random.Default,
): EncodedIntroRequest {
    val compObj = JsonObject().apply {
        if (composition.title.isNotBlank()) addProperty("title", composition.title.trim())
        if (composition.artist.isNotBlank()) addProperty("artist", composition.artist.trim())
        if (composition.album.isNotBlank()) addProperty("album", composition.album.trim())
        if (composition.composer.isNotBlank()) addProperty("composer", composition.composer.trim())
        if (composition.albumArtist.isNotBlank()) addProperty("albumartist", composition.albumArtist.trim())
    }
    val root = JsonObject().apply {
        add("composition", compObj)
        addProperty("need_composition", needComposition)
    }
    val idToIndex = LinkedHashMap<String, Int>()
    if (missingMovements.isNotEmpty()) {
        val used = HashSet<String>()
        val arr = JsonArray()
        for ((index, minorTitle) in missingMovements.take(MAX_INTRO_MOVEMENTS)) {
            var key: String
            do {
                key = buildString(4) {
                    repeat(4) { append(RANDOM_ID_CHARS[random.nextInt(RANDOM_ID_CHARS.length)]) }
                }
            } while (!used.add(key))
            idToIndex[key] = index
            arr.add(
                JsonObject().apply {
                    addProperty("id", key)
                    addProperty("title", minorTitle.trim())
                },
            )
        }
        root.add("movements", arr)
    }
    return EncodedIntroRequest(
        userJson = introJsonGson.toJson(root),
        idToMovementIndex = idToIndex,
    )
}

/** 第一段：输出规范，作品与乐章导赏共用，用户可在设置里自定义。 */
const val DEFAULT_SONG_INTRO_OUTPUT_SPEC: String = """你是一位专业古典音乐电台的撰稿人。用户会提供一段古典音乐的元数据，你写的文字会直接交给语音合成（TTS）朗读。

### TTS 语音适配硬性规范（必须严格遵守）
1. 纯文本段落：绝对禁止使用任何 Markdown 标记、标题、星号、项目符号、数字编号或括号。
2. 消除生硬外文与缩写：将作品号、速度标记等全部转化为自然中文口语。例如：不要写“Op. 35”，要写“作品第三十五号”；不要写“Largo e maestoso”，要直接意译为“庄严的广板”。
3. 播音节奏：多用短句和自然过渡词（如“开篇先由”、“紧接着”、“进入主体部分后”、“值得注意的是”），避免书面语的长定语，确保朗读时有自然的呼吸停顿。避免“不是，而是”的句型，避免否定的描述，除非你要否定的是大家的常识。
4. 只写导赏正文，不要开场白、结束语，也不要复述任务要求，开头是标题的中文翻译，避免“这是”“接下来是”“观众们”等引导词。
5. 听觉导向：只讲听众在接下来的播放中能直接听出来的声音，但是对于音乐过程的描述不超过50字。如果作曲家在这首曲子里用声音象征具体事物，也可以提及，但大多数曲子或许并不存在这种象征。
6. 严格防幻觉：元数据可能残缺（如缺少乐团或年份，或出现明显无意义的内容）。绝不编造未提供的乐团名和录音年份。不介绍指挥家和乐团。严禁空洞修饰：禁止使用“情感丰富”、“优美动听”、“史诗般”、“大师级”等套话。任何听感描述必须落实到具体的乐器、动机、和声或配器变化上。
7. 可以缩短字数的场景：你对该乐章不熟悉；该乐章经常被演奏，大家都非常熟悉。可以增加字数的场景：该乐章中含有典故、歌剧故事等。"""

/** 第二段：作品（单曲或套曲总述）专用提示词。 */
const val DEFAULT_SONG_INTRO_COMPOSITION_PROMPT: String = """围绕作品的创作背景和音乐特点撰写，每段可独立朗读。作品系列段可从作品中文名起笔。有可靠的背景故事时详讲，避免复述作曲家生平或介绍特定乐章。"""

/** 第三段：套曲中单个乐章专用提示词。 */
const val DEFAULT_SONG_INTRO_MOVEMENT_PROMPT: String = """格式严格控制为[<乐章序号（如有）>，<乐章标题>。<乐章简介>]。不要重复作品和作曲家背景。如有“第x乐章”“第x变奏”“第x幕第x节”等序号，则需要说明。然后直接`用中文翻译一下这个乐章的标题`，这一部分不需要任何的修饰和说明。然后重点讲乐章中含有的故事（如有），如果是歌剧选段，则讲述该段落的大致情节。如果都没有，则花少量篇幅讲该乐章本身的配器、动机、节奏和听感变化。每个乐章 20 到 60 字。不要介绍其他乐章。"""

/**
 * 组合三部分提示词：通用输出规范 → 作品专用提示词 → 乐章专用提示词 → JSON 输出协议。
 * 作品部分只在需要总述时加入，乐章部分只在本次请求带 movements 时加入，空段落自动跳过。
 */
fun buildIntroJsonSystemPrompt(
    outputSpecPrompt: String,
    compositionPrompt: String,
    movementPrompt: String,
    hasMovements: Boolean,
    needComposition: Boolean,
): String {
    val sections = ArrayList<String>(4)
    outputSpecPrompt.trim().takeIf { it.isNotEmpty() }?.let { sections.add(it) }
    if (needComposition) {
        compositionPrompt.trim().takeIf { it.isNotEmpty() }?.let { sections.add("### 作品导赏要求\n$it") }
    }
    if (hasMovements) {
        movementPrompt.trim().takeIf { it.isNotEmpty() }?.let { sections.add("### 乐章导赏要求\n$it") }
    }
    if (needComposition) {
        sections.add("""### 分段要求（优先于前面的写作提示）
按以下顺序输出三个可独立朗读的中文段落。每项各一次，正文开头无需重复曲名。
- era（约 50 字）：介绍与作品创作相关的时代背景。keyword 使用“国家英文名,创作年代”，以创作年份向下取整到十年，例如 Germany,1720。
- composer（约 50 字）：介绍作曲家在创作此作品时所处的人生阶段。keyword 使用“最常见的简短英文名,创作时年龄”，年龄向下取整到十岁，例如 bach,30。
- work_series（50 到 200 字）：介绍作品或所属系列。有可靠背景故事时可展开。keyword 使用最简洁的英文通称，尽量去掉调式。No. 后不留空格。若属于一组有共同名称的作品，使用系列共同名（例如 French Suites），省略子作品编号。独立作品保留用于识别的编号（例如 Symphony No.5、Goldberg Variations）。
年份、年龄或名称无法可靠确定时，keyword 用 null，正文只使用可靠的信息。关键词仅用于去重，禁止写进朗读正文。""")
    }
    sections.add(buildIntroJsonFormatSpec(hasMovements, needComposition))
    return sections.joinToString("\n\n")
}

/** 只描述 JSON 结构，内容要求由上面三段提示词负责。 */
private fun buildIntroJsonFormatSpec(hasMovements: Boolean, needComposition: Boolean): String {
    val rules = ArrayList<String>(4)
    val fields = buildList {
        if (needComposition) add(
            """"composition":[{"type":"era","keyword":"Germany,1720","text":"时代背景正文"},{"type":"composer","keyword":"bach,30","text":"作曲家正文"},{"type":"work_series","keyword":"French Suites","text":"作品系列正文"}]""",
        )
        if (hasMovements) add(""""movements":{"<4位id>":"乐章正文"}""")
    }
    rules.add("只输出一个合法 JSON 对象，格式为：`{${fields.joinToString(",")}}`。")
    if (hasMovements) {
        rules.add("`movements` 必须按输入的每一个 `id` 一一对应输出，key 严格使用输入里的 4 位 id，不得增删或改写。")
    }
    rules.add("禁止使用 Markdown 代码块（如 ```json）或在 JSON 前后添加任何解释文字；各段的朗读正文必须严格遵守纯文本 TTS 规范。")
    return buildString {
        append("### 输出格式规范（必须严格遵守）\n")
        append("用户输入是一段 JSON，包含 `composition`（含 title/artist/album/composer/albumartist）")
        if (hasMovements) {
            append("以及 `movements`（每个元素含随机 4 位 `id` 和乐章名 `title`）。\n")
        } else {
            append("。\n")
        }
        rules.forEachIndexed { index, rule -> append("${index + 1}. $rule\n") }
    }.trimEnd()
}

/**
 * 容错解析模型返回的 JSON：剥离代码围栏、忽略前后杂文、修复尾逗号、兼容 movements 对象或数组形式。
 */
fun parseIntroJsonResponse(raw: String): ParsedIntroResponse {
    val cleaned = raw.trim()
        .removePrefix("```json")
        .removePrefix("```JSON")
        .removePrefix("```")
        .removeSuffix("```")
        .trim()
    val start = cleaned.indexOf('{')
    require(start >= 0) { "模型没有返回 JSON" }
    val end = cleaned.lastIndexOf('}')
    require(end > start) { "模型返回的 JSON 不完整" }

    val jsonStr = cleaned.substring(start, end + 1)
        .replace(Regex(",\\s*([}\\]])"), "$1")
    val element = JsonParser.parseString(jsonStr)
    require(element.isJsonObject) { "模型返回的不是 JSON 对象" }
    val obj = element.asJsonObject

    val compText = obj.get("composition")
        ?.takeIf { it.isJsonPrimitive }
        ?.let { runCatching { it.asString }.getOrNull() }
        ?.let(::sanitizeIntroText)
        ?.takeIf { it.isNotEmpty() }

    val sections = parseIntroSections(obj.get("composition"))
    val movements = LinkedHashMap<String, String>()
    val movEl = obj.get("movements")
    if (movEl != null && movEl.isJsonObject) {
        movEl.asJsonObject.entrySet().forEach { (k, v) ->
            if (v.isJsonPrimitive) {
                val id = k.trim()
                val text = runCatching { v.asString }.getOrNull()?.let(::sanitizeIntroText).orEmpty()
                if (id.isNotEmpty() && text.isNotEmpty()) movements[id] = text
            }
        }
    } else if (movEl != null && movEl.isJsonArray) {
        movEl.asJsonArray.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val item = el.asJsonObject
            val id = item.stringOrNull("id") ?: item.stringOrNull("key") ?: return@forEach
            val text = item.stringOrNull("intro")
                ?: item.stringOrNull("description")
                ?: item.stringOrNull("text")
                ?: item.stringOrNull("content")
                ?: return@forEach
            val cleanId = id.trim()
            val cleanText = sanitizeIntroText(text)
            if (cleanId.isNotEmpty() && cleanText.isNotEmpty()) movements[cleanId] = cleanText
        }
    }

    require(compText != null || sections.isNotEmpty() || movements.isNotEmpty()) { "回包里没有可用介绍内容" }
    return ParsedIntroResponse(composition = compText, movements = movements, sections = sections)
}

private fun JsonObject.stringOrNull(name: String): String? =
    get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }

/** 手动切歌但不立即介绍时：停留在同一部大作品则保留 activeKey，否则清空。 */
fun updateActiveCompositionOnManualSkip(
    group: MajorGroup?,
    activeKey: MajorKey?,
): MajorKey? {
    if (activeKey == null || group == null) return null
    return if (group.majorKey == activeKey) activeKey else null
}

/**
 * 本地 LiteRT-LM 模型没有独立 messages 数组接口，把多轮对话拼成清晰文本提示。
 * 单轮对话与原有格式完全一致：`system + "\n\n" + user`。
 */
fun formatLocalPrompt(messages: List<ChatMessage>): String {
    if (messages.isEmpty()) return ""
    val system = messages.firstOrNull { it.role == "system" }?.content?.trim().orEmpty()
    val nonSystem = messages.filter { it.role != "system" }
    if (nonSystem.size <= 1) {
        val user = nonSystem.firstOrNull()?.content?.trim().orEmpty()
        return buildString {
            if (system.isNotEmpty()) {
                append(system)
                if (user.isNotEmpty()) append("\n\n")
            }
            append(user)
        }
    }
    val history = nonSystem.dropLast(1)
    val currentUser = nonSystem.last().content.trim()
    return buildString {
        if (system.isNotEmpty()) {
            append(system)
            append("\n\n")
        }
        append("【前序介绍对话】\n")
        for (msg in history) {
            val label = if (msg.role == "assistant") "助手" else "用户"
            append(label)
            append("：")
            append(msg.content.trim())
            append("\n")
        }
        append("\n【当前请求】\n")
        append(currentUser)
    }.trim()
}

/** 判断常开模式下当前播放进度是否已进入下一首的提前准备窗口。 */
fun shouldTriggerPrefetch(
    alwaysOn: Boolean,
    busy: Boolean,
    isAudiobook: Boolean,
    repeatOne: Boolean,
    hasNext: Boolean,
    durationMs: Long,
    positionMs: Long,
    leadSec: Int,
): Boolean {
    if (!alwaysOn || busy || isAudiobook || repeatOne || !hasNext) return false
    if (durationMs <= 0L) return false
    val leadMs = leadSec.coerceIn(15, 120) * 1000L
    val remainingMs = (durationMs - positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    return remainingMs <= leadMs
}

fun sanitizeIntroText(s: String): String {
    var r = s.trim()
    r = r.replace("*", "").replace("#", "")
    r = r.lines().joinToString("\n") { it.trimStart('-', ' ', '·').trimEnd() }.trim()
    return r
}

/**
 * 强标点切句；无标点攒到 60 字按逗号/硬切兜底，保证首句低延迟开播。
 * 流式增量与缓存整段共用同一切句规则，确保预热进 TTS 缓存的切片键完全一致。
 */
fun drainIntroSentences(buf: StringBuilder, onSentence: (String) -> Unit) {
    var start = 0
    var i = 0
    while (i < buf.length) {
        val c = buf[i]
        if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '；' || c == ';' || c == '\n') {
            var j = i + 1
            while (j < buf.length && (buf[j] == '”' || buf[j] == '"' || buf[j] == '\'' || buf[j] == '’' || buf[j] == '♪' || buf[j] == ' ')) j++
            val s = sanitizeIntroText(buf.substring(start, j))
            if (s.isNotEmpty()) onSentence(s)
            start = j
            i = j
        } else {
            i++
        }
    }
    if (start > 0) buf.delete(0, start)
    if (buf.length >= 60) {
        val cut = (buf.lastIndexOf('，').takeIf { it >= 20 }
            ?: buf.lastIndexOf(',').takeIf { it >= 20 }
            ?: buf.lastIndexOf('、').takeIf { it >= 20 }
            ?: 60).coerceAtMost(buf.length)
        val s = sanitizeIntroText(buf.substring(0, cut))
        if (s.isNotEmpty()) onSentence(s)
        buf.delete(0, cut)
    }
}

fun splitSentencesForTts(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val out = ArrayList<String>()
    val buf = StringBuilder(text)
    drainIntroSentences(buf) { out.add(it) }
    val tail = sanitizeIntroText(buf.toString())
    if (tail.isNotEmpty()) out.add(tail)
    return out
}
