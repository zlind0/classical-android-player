package com.aurora.music.data

import com.aurora.music.model.Song
import com.aurora.titlemerge.MERGE_NOISE_MAX_DEFAULT
import com.aurora.titlemerge.MergeInput
import com.aurora.titlemerge.MergedRow
import com.aurora.titlemerge.mergeTracks
import com.aurora.titlemerge.mergedTitleOf as libLookup
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.math.BigInteger
import java.security.MessageDigest

/**
 * 标题合并的 app 侧薄适配。真正的分组计算在 :lib-titlemerge，
 * 由 LocalLibrary 扫描时预计算好存在 albumMerges 里；
 * UI 只做查表 + 映射，不跑任何分词。
 */

// UI 行：带 Song（封面/高亮用），index 永远是扁平原序号
data class MergedItem(val song: Song, val index: Int, val minor: String)

sealed interface AlbumRow {
    data class Single(val song: Song, val index: Int) : AlbumRow
    data class Group(val major: String, val items: List<MergedItem>) : AlbumRow
}

/** 库预计算行 + 曲目表 → UI 行。纯映射，无字符串计算。 */
fun mapMergeRows(lib: List<MergedRow>?, songs: List<Song>): List<AlbumRow> {
    if (lib == null) return songs.mapIndexed { i, s -> AlbumRow.Single(s, i) }
    return lib.map { row ->
        when (row) {
            is MergedRow.Single -> AlbumRow.Single(songs[row.index], row.index)
            is MergedRow.Group -> AlbumRow.Group(
                row.major,
                row.items.map { MergedItem(songs[it.index], it.index, it.minor) },
            )
        }
    }
}

/** 预计算表里查某首歌的（大标题，小标题），没被合并返回 null。 */
fun lookupMergedTitle(
    lib: List<MergedRow>?,
    songs: List<Song>,
    songId: String,
): Pair<String, String>? {
    if (lib == null) return null
    return libLookup(lib, songs.map { it.id }, songId)
}

/** 从预计算合并表查出包含指定曲目的整组 [MajorGroup]，未合并返回 null。 */
fun findMajorGroup(
    lib: List<MergedRow>?,
    songs: List<Song>,
    song: Song,
): MajorGroup? {
    if (lib == null || songs.isEmpty() || song.id.isBlank()) return null
    for (row in lib) {
        if (row !is MergedRow.Group) continue
        val major = row.major.trim()
        if (major.isEmpty()) continue
        val items = row.items.mapNotNull { item ->
            songs.getOrNull(item.index)?.let { MinorEntry(it, item.minor.trim()) }
        }
        val idx = items.indexOfFirst { it.song.id == song.id }
        if (idx >= 0) {
            return MajorGroup(
                albumKey = song.albumId.ifBlank { song.album.trim() },
                majorTitle = major,
                currentIndex = idx,
                items = items,
            )
        }
    }
    return null
}

/** 点播队列可能从任意乐章开始。与 Siri 一样，按完整可播放专辑和当前合并参数分组。 */
internal fun resolveAlbumIntroGroup(
    song: Song,
    tracks: List<Song>,
    fromFiles: Boolean,
    noiseWords: Int,
    shouldMerge: (List<Song>) -> Boolean,
): MajorGroup? {
    val ordered = tracks.filter { it.available }.sortedWith(albumTrackComparator(fromFiles).thenBy { it.id })
    if (ordered.size < 2 || !shouldMerge(ordered)) return null
    val rows = mergeTracks(ordered.map { MergeInput(it.id, it.title) }, noiseWords)
    return findMajorGroup(rows, ordered, song)
}

/** 按曲库开关判定这批曲目允不允许合并：全部落在开了开关的库里才并。 */
fun mergeEnabledFor(roots: List<MusicRoot>, tracks: List<Song>): Boolean {
    if (roots.isEmpty()) return true
    val enabled = roots.filter { it.mergeTitles }
        .map { it.rootPath.trimEnd('/') }
        .filter { it.isNotBlank() }
    return tracks.all { t ->
        t.path.isNotBlank() && enabled.any { r -> t.path == r || t.path.startsWith("$r/") }
    }
}

// ---- 译文合成：合并组的完整标题 = major 译文 + 空格 + minor 译文 ----

/** 合并组里一首曲子的三段文字：完整标题和它的 (major, minor) 拆分。 */
data class ComposedTitle(val full: String, val major: String, val minor: String)

/**
 * 能从 UI 行里合成译文的成员：只取合并组，且 minor 非空、和完整标题不是同一个串。
 * 单曲行没有拆分信息，照旧单独翻完整标题。
 */
fun composedTitlesOf(rows: List<AlbumRow>): List<ComposedTitle> {
    val out = ArrayList<ComposedTitle>()
    for (row in rows) {
        if (row !is AlbumRow.Group) continue
        val major = row.major.trim()
        if (major.isEmpty()) continue
        for (item in row.items) {
            val minor = item.minor.trim()
            val full = item.song.title.trim()
            if (minor.isEmpty() || full.isEmpty() || full == major || full == minor) continue
            out += ComposedTitle(full = full, major = major, minor = minor)
        }
    }
    return out
}

/** 队列/阅读器行模型用：major + 每条 (完整标题, minor) → 可合成的成员。 */
fun composedTitlesOf(major: String, items: List<Pair<String, String>>): List<ComposedTitle> {
    val mj = major.trim()
    if (mj.isEmpty()) return emptyList()
    val out = ArrayList<ComposedTitle>(items.size)
    for ((fullTitle, minorTitle) in items) {
        val full = fullTitle.trim()
        val minor = minorTitle.trim()
        if (full.isEmpty() || minor.isEmpty() || full == mj || full == minor) continue
        out += ComposedTitle(full = full, major = mj, minor = minor)
    }
    return out
}

/** 两个部分的译文拼成完整标题译文；和 lib-titlemerge 一样用单个空格分隔。 */
fun composeTitle(majorTranslated: String, minorTranslated: String): String {
    val a = majorTranslated.trim()
    val b = minorTranslated.trim()
    return when {
        a.isEmpty() -> b
        b.isEmpty() -> a
        else -> "$a $b"
    }
}

// ---- 合并表落盘：MergedRow 是 sealed interface，Gson 直存多态反序列化不可靠，
// 用自有 DTO 中转，深扫时算好存 JSON，启动只读表不再分词。 ----

private data class StoredMergeItem(val index: Int, val minor: String)
private data class StoredMergeRow(
    val type: String, // "s" | "g" | "signature"
    val index: Int = -1,
    val major: String = "",
    val items: List<StoredMergeItem> = emptyList(),
    val signature: String? = null,
)

private val mergeGson = Gson()
private val storedRowsType = object : TypeToken<List<StoredMergeRow>>() {}.type

/** 深扫时：同一专辑标准序 → JSON（与 albumTracksSorted 同一份顺序，序号对齐）。 */
fun buildMergeJson(
    songsInAlbumOrder: List<Song>,
    maxNoiseWords: Int = MERGE_NOISE_MAX_DEFAULT,
): String {
    val rows = mergeTracks(songsInAlbumOrder.map { MergeInput(it.id, it.title) }, maxNoiseWords)
    return encodeMergeRows(rows, mergeSignature(songsInAlbumOrder, maxNoiseWords))
}

private fun encodeMergeRows(rows: List<MergedRow>, signature: String): String {
    val stored = rows.map { r ->
        when (r) {
            is MergedRow.Single -> StoredMergeRow("s", index = r.index)
            is MergedRow.Group -> StoredMergeRow(
                "g", major = r.major,
                items = r.items.map { StoredMergeItem(it.index, it.minor) },
            )
        }
    }
    return mergeGson.toJson(listOf(StoredMergeRow("signature", signature = signature)) + stored)
}

/** 专辑详情只采用与当前曲目顺序和参数一致的缓存。 */
suspend fun albumMergeRows(
    json: String?,
    songs: List<Song>,
    maxNoiseWords: Int,
    save: suspend (String) -> Unit,
): List<MergedRow> {
    val signature = mergeSignature(songs, maxNoiseWords)
    if (json != null) {
        val stored = readStoredMergeRows(json)
        if (stored.firstOrNull()?.signature == signature) {
            val rows = stored.toMergedRows()
            val indices = rows.flatMap { row ->
                when (row) {
                    is MergedRow.Single -> listOf(row.index)
                    is MergedRow.Group -> row.items.map { it.index }
                }
            }
            if (rows.none { it is MergedRow.Group && it.items.isEmpty() } && indices == songs.indices.toList()) {
                return rows
            }
        }
    }
    val rows = mergeTracks(songs.map { MergeInput(it.id, it.title) }, maxNoiseWords)
    // A detail page can include unavailable tracks excluded by other readers' merge order.
    if (songs.isNotEmpty() && songs.all { it.available }) save(encodeMergeRows(rows, signature))
    return rows
}

private fun mergeSignature(songs: List<Song>, maxNoiseWords: Int): String {
    val input = mergeGson.toJson(listOf(maxNoiseWords, songs.map { listOf(it.id, it.title) }))
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return BigInteger(1, digest).toString(16)
}

/** 启动时：JSON → MergedRow，坏行直接丢弃（回落为不合并）。 */
fun parseMergeJson(json: String): List<MergedRow> = readStoredMergeRows(json).toMergedRows()

private fun readStoredMergeRows(json: String): List<StoredMergeRow> = runCatching {
    mergeGson.fromJson<List<StoredMergeRow>>(json, storedRowsType).orEmpty()
}.getOrDefault(emptyList())

private fun List<StoredMergeRow>.toMergedRows(): List<MergedRow> = runCatching {
    mapNotNull { r ->
        when (r.type) {
            "s" -> if (r.index >= 0) MergedRow.Single(r.index) else null
            "g" -> MergedRow.Group(r.major, r.items.filter { it.index >= 0 }
                .map { com.aurora.titlemerge.MergedItem(it.index, it.minor) })
            else -> null
        }
    }
}.getOrDefault(emptyList())
