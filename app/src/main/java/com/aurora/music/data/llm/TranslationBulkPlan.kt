package com.aurora.music.data.llm

import com.aurora.music.data.AlbumRow
import com.aurora.music.data.ComposedTitle
import com.aurora.music.data.cast.RemoteAlbumGroup
import com.aurora.music.data.cast.RemoteDeviceLibrary
import com.aurora.music.data.composedTitlesOf
import com.aurora.music.model.Song

/**
 * 整库批量翻译的输入：需要翻的独立文本 + 可以由 major/minor 合成的完整标题。
 *
 * 这里只做「从曲库数据里收集文本」，不做过滤/去重之外的判断；
 * 已缓存、长度、是否含字母等最终判定交给 [SongTranslationController.startBulk]，
 * 保证批量与懒翻译共用同一套规则。
 */
data class BulkTextPlan(
    val label: String,
    val texts: List<String>,
    val composed: List<ComposedTitle>,
)

/**
 * 一个本地曲库栈（MEDIASTORE 或 FILE）。
 *
 * @param songs 该栈的全部曲目（`LocalLibrary.songs` / `MusicRootsStore.songs`）。
 * @param order 该栈的专辑曲目排序（与合并表预计算时用的完全相同）。
 * @param rowsOf 按 albumId + 已排好序的曲目返回合并行；没有合并表 / 该专辑不允许合并时返回 null。
 */
data class BulkTranslationStack(
    val songs: List<Song>,
    val order: Comparator<Song>,
    val rowsOf: (albumId: String, tracks: List<Song>) -> List<AlbumRow>?,
)

/** 本地曲库两栈合并成一份计划；重复文本（同名艺人/专辑/曲名）只保留一次。 */
fun localBulkPlan(label: String, stacks: List<BulkTranslationStack>): BulkTextPlan {
    val acc = BulkAccumulator()
    for (stack in stacks) {
        stack.songs.forEach { acc.addSong(it) }
        // 只分组、每专辑排一次，避免对每个专辑都全量 filter 一遍。
        stack.songs.groupBy { it.albumId }.forEach { (albumId, songs) ->
            val tracks = songs.sortedWith(stack.order)
            // 合并表可能比内存曲目慢一拍（重扫中）；索引对不上就退回整标题，别让批量崩掉。
            val rows = runCatching { stack.rowsOf(albumId, tracks) }.getOrNull()
                ?: tracks.mapIndexed { index, song -> AlbumRow.Single(song, index) }
            acc.addRows(rows)
        }
    }
    return acc.build(label)
}

/**
 * 一台在线曲库的计划：专辑用发送端的合并表（[rowsOf]），不在任何专辑里的曲目退回整标题。
 * 与本地一样，只收集文本，去重后交给控制器。
 */
suspend fun remoteBulkPlan(
    label: String,
    library: RemoteDeviceLibrary,
    rowsOf: suspend (RemoteAlbumGroup) -> List<AlbumRow>,
): BulkTextPlan {
    val acc = BulkAccumulator()
    library.songs.forEach { acc.addSong(it) }
    val covered = HashSet<String>()
    library.albums.forEach { album ->
        album.songs.forEach { covered += it.id }
        val rows = try {
            rowsOf(album)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            album.songs.mapIndexed { index, song -> AlbumRow.Single(song, index) }
        }
        acc.addRows(rows)
    }
    library.songs.filter { it.id !in covered }.forEach { acc.add(it.title) }
    return acc.build(label)
}

private class BulkAccumulator {
    private val texts = LinkedHashSet<String>()
    private val composed = LinkedHashMap<String, ComposedTitle>()

    fun addSong(song: Song) {
        add(song.artist)
        add(song.album)
    }

    fun add(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        texts += trimmed
    }

    fun addRows(rows: List<AlbumRow>) {
        rows.forEach { row ->
            when (row) {
                is AlbumRow.Single -> add(row.song.title)
                is AlbumRow.Group -> {
                    add(row.major)
                    row.items.forEach { item ->
                        // minor 为空说明拆分退化，整标题仍要翻；否则只翻小标题。
                        add(item.minor.ifBlank { item.song.title })
                    }
                }
            }
        }
        composedTitlesOf(rows).forEach { composed.putIfAbsent(it.full, it) }
    }

    fun build(label: String): BulkTextPlan = BulkTextPlan(
        label = label,
        texts = texts.toList(),
        composed = composed.values.toList(),
    )
}
