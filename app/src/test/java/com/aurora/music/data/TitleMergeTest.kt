package com.aurora.music.data

import com.aurora.music.model.Song
import com.aurora.titlemerge.MERGE_NOISE_MAX_DEFAULT
import com.aurora.titlemerge.MergeInput
import com.aurora.titlemerge.MergedItem
import com.aurora.titlemerge.MergedRow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun song(title: String, index: Int, path: String = "/music/$title.flac"): Song =
    Song(
        id = "t$index",
        title = title,
        artist = "Bach",
        album = "Bach",
        artworkUrl = "",
        durationSec = 60,
        path = path,
    )

/** 引擎逻辑见 :lib-titlemerge；这里只测 app 适配（查表映射 + 曲库开关）。 */
class TitleMergeTest {

    @Test
    fun albumMergeRows_reusesCacheForTheSameTrackOrder() = runBlocking {
        val songs = listOf(song("Symphony No.1 I", 0), song("Symphony No.1 II", 1))
        val json = buildMergeJson(songs)
        val rows = albumMergeRows(json, songs, MERGE_NOISE_MAX_DEFAULT) {
            error("A cache hit should not rewrite the album")
        }
        assertEquals(parseMergeJson(json), rows)
    }

    @Test
    fun albumMergeRows_rebuildsCacheAfterTrackOrderChanges() = runBlocking {
        val songs = listOf(song("Symphony No.1 I", 0), song("Symphony No.1 II", 1))
        val reordered = songs.reversed()
        var replacement: String? = null
        val rows = albumMergeRows(buildMergeJson(songs), reordered, MERGE_NOISE_MAX_DEFAULT) {
            replacement = it
        }
        val newCache = requireNotNull(replacement)
        assertEquals(parseMergeJson(buildMergeJson(reordered)), rows)
        assertEquals(rows, albumMergeRows(newCache, reordered, MERGE_NOISE_MAX_DEFAULT) {
            error("The refreshed cache should match the reordered tracks")
        })
    }

    @Test
    fun mapMergeRows_identityWhenNoTable() {
        val songs = listOf(song("A", 0), song("B", 1))
        val rows = mapMergeRows(null, songs)
        assertEquals(2, rows.size)
        assertTrue(rows.all { it is AlbumRow.Single })
    }

    @Test
    fun mapMergeRows_mapsLibRowsToSongs() {
        val songs = listOf(song("Symphony No.1 I", 0), song("Symphony No.1 II", 1))
        val lib = listOf(
            MergedRow.Group("Symphony No.1", listOf(MergedItem(0, "I"), MergedItem(1, "II"))),
        )
        val rows = mapMergeRows(lib, songs)
        val g = rows.single() as AlbumRow.Group
        assertEquals("Symphony No.1", g.major)
        assertEquals(listOf("t0", "t1"), g.items.map { it.song.id })
        assertEquals(listOf(0, 1), g.items.map { it.index })
        assertEquals("II", g.items[1].minor)
    }

    @Test
    fun lookupMergedTitle_hitsAndMisses() {
        val songs = listOf(song("Symphony No.1 I", 0), song("Symphony No.1 II", 1))
        val lib = listOf(
            MergedRow.Group("Symphony No.1", listOf(MergedItem(0, "I"), MergedItem(1, "II"))),
        )
        assertEquals("Symphony No.1" to "II", lookupMergedTitle(lib, songs, "t1"))
        assertNull(lookupMergedTitle(lib, songs, "nope"))
        assertNull(lookupMergedTitle(null, songs, "t1"))
    }

    @Test
    fun mergeEnabledFor_respectsRoots() {
        val roots = listOf(
            MusicRoot(1, "/a", "A", StorageType.INTERNAL, mergeTitles = true),
            MusicRoot(2, "/b", "B", StorageType.INTERNAL, mergeTitles = false),
        )
        val inA = listOf(song("X 1", 0, "/a/x.flac"), song("X 2", 1, "/a/y.flac"))
        val mixed = inA + listOf(song("X 3", 2, "/b/z.flac"))
        assertTrue(mergeEnabledFor(emptyList(), mixed))
        assertTrue(mergeEnabledFor(roots, inA))
        assertTrue(!mergeEnabledFor(roots, mixed))
    }

    @Test
    fun naturalOrder_numericChunks() {
        val titles = listOf(
            "Symphony No.11", "Symphony No.2", "Symphony No.1",
            "Album 10", "Album 2", "album 1", "Op.2", "Op.10", "Op.1",
        )
        assertEquals(
            listOf(
                "album 1", "Album 2", "Album 10",
                "Op.1", "Op.2", "Op.10",
                "Symphony No.1", "Symphony No.2", "Symphony No.11",
            ),
            titles.sortedWith(naturalStringOrder),
        )
    }

    @Test
    fun libEngine_smoke() {
        // 库本身行为由 :lib-titlemerge 单测覆盖；这里只确认接得上
        val lib = com.aurora.titlemerge.mergeTracks(
            listOf(MergeInput("a", "Nocturne Op.9 No.1"), MergeInput("b", "Nocturne Op.9 No.2")),
        )
        assertEquals(1, lib.size)
        assertTrue(lib.single() is MergedRow.Group)
    }

    @Test
    fun mergeJson_roundTrip() {
        val songs = listOf(song("Symphony No.1 I", 0), song("Symphony No.1 II", 1), song("Other", 2))
        val json = buildMergeJson(songs)
        assertTrue(json.isNotBlank())
        val rows = parseMergeJson(json)
        // lookup 走反序列化后的行，结果与直接算一致
        assertEquals(lookupMergedTitle(com.aurora.titlemerge.mergeTracks(songs.map { MergeInput(it.id, it.title) }), songs, "t1"), lookupMergedTitle(rows, songs, "t1"))
        assertEquals("Symphony No.1" to "I", lookupMergedTitle(rows, songs, "t0"))
        assertNull(lookupMergedTitle(rows, songs, "t2"))
    }

    @Test
    fun mergeJson_badInputFallsBackToEmpty() {
        assertTrue(parseMergeJson("").isEmpty())
        assertTrue(parseMergeJson("not json").isEmpty())
        assertTrue(parseMergeJson("[{\"type\":\"x\"}]").isEmpty())
    }

    @Test
    fun composedTitles_onlyGroupsWithRealMinor() {
        val songs = listOf(
            song("Symphony No.1 I", 0),
            song("Symphony No.1 II", 1),
            song("Standalone", 2),
        )
        val rows = listOf(
            AlbumRow.Group(
                "Symphony No.1",
                listOf(
                    com.aurora.music.data.MergedItem(songs[0], 0, "I"),
                    com.aurora.music.data.MergedItem(songs[1], 1, "II"),
                ),
            ),
            AlbumRow.Single(songs[2], 2),
        )
        val composed = composedTitlesOf(rows)
        assertEquals(
            listOf(
                ComposedTitle("Symphony No.1 I", "Symphony No.1", "I"),
                ComposedTitle("Symphony No.1 II", "Symphony No.1", "II"),
            ),
            composed,
        )
    }

    @Test
    fun composedTitles_skipsDegenerateMembers() {
        val songs = listOf(song("Same", 0), song("Same Same", 1))
        val rows = listOf(
            AlbumRow.Group(
                "Same",
                listOf(
                    com.aurora.music.data.MergedItem(songs[0], 0, ""),      // minor 为空：整标题自己翻
                    com.aurora.music.data.MergedItem(songs[1], 1, "Same Same"),  // minor == 完整标题：不合成
                ),
            ),
        )
        assertTrue(composedTitlesOf(rows).isEmpty())
        // 队列行模型的重载：只按 (完整标题, minor) 过滤
        assertTrue(composedTitlesOf("Same", listOf("Same" to "", "Same Same" to "Same Same")).isEmpty())
        assertEquals(
            listOf(ComposedTitle("Song A", "Song", "A")),
            composedTitlesOf("Song", listOf("Song A" to "A")),
        )
    }

    @Test
    fun composeTitle_joinsWithSingleSpace() {
        assertEquals("第五交响曲 第一乐章", composeTitle("第五交响曲", "第一乐章"))
        assertEquals("第五交响曲", composeTitle("第五交响曲", "  "))
        assertEquals("第一乐章", composeTitle("", "第一乐章"))
        assertEquals("A B", composeTitle(" A ", " B "))
    }
}
