package com.aurora.music.data.llm

import com.aurora.music.data.AlbumRow
import com.aurora.music.data.ComposedTitle
import com.aurora.music.data.MergedItem
import com.aurora.music.data.cast.RemoteAlbumGroup
import com.aurora.music.data.cast.RemoteDeviceLibrary
import com.aurora.music.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private fun song(
    title: String,
    albumId: String,
    album: String = "Album",
    artist: String = "Bach",
    id: String = "$albumId/$title",
): Song = Song(
    id = id,
    title = title,
    artist = artist,
    album = album,
    artworkUrl = "",
    durationSec = 60,
    albumId = albumId,
    path = "/music/$albumId/$title.flac",
)

/** 整库批量翻译的收集规则：艺人/专辑 + 合并行的大标题/小标题/单曲标题 + 合成关系。 */
class TranslationBulkPlanTest {

    @Test
    fun localPlan_collectsArtistAlbumAndMergedParts() {
        val i = song("Symphony No.1 I", "a1")
        val ii = song("Symphony No.1 II", "a1")
        val single = song("Standalone", "b1", album = "Other Album")
        val rowsByAlbum = mapOf(
            "a1" to listOf(
                AlbumRow.Group(
                    "Symphony No.1",
                    listOf(MergedItem(i, 0, "I"), MergedItem(ii, 1, "II")),
                ),
            ),
        )
        val plan = localBulkPlan(
            "本地曲库",
            listOf(
                BulkTranslationStack(
                    songs = listOf(i, ii, single),
                    order = compareBy { it.title },
                    rowsOf = { albumId, _ -> rowsByAlbum[albumId] },
                ),
            ),
        )

        assertEquals("本地曲库", plan.label)
        // 合并组只收 major/minor，完整标题由 composed 提供；单曲收完整标题。
        assertEquals(
            setOf("Bach", "Album", "Other Album", "Symphony No.1", "I", "II", "Standalone"),
            plan.texts.toSet(),
        )
        assertTrue(plan.texts.none { it == "Symphony No.1 I" })
        assertEquals(
            listOf(
                ComposedTitle("Symphony No.1 I", "Symphony No.1", "I"),
                ComposedTitle("Symphony No.1 II", "Symphony No.1", "II"),
            ),
            plan.composed,
        )
    }

    @Test
    fun localPlan_fallsBackToFullTitleWhenNoMergeTable() {
        val a = song("Same Part I", "a1")
        val b = song("Same Part II", "a1")
        val plan = localBulkPlan(
            "本地曲库",
            listOf(
                BulkTranslationStack(
                    songs = listOf(a, b),
                    order = compareBy { it.title },
                    rowsOf = { _, _ -> null },
                ),
            ),
        )
        assertTrue(plan.texts.containsAll(listOf("Same Part I", "Same Part II")))
        assertTrue(plan.composed.isEmpty())
    }

    @Test
    fun localPlan_dedupesAcrossStacks() {
        val media = listOf(song("Track", "a1", id = "m1"))
        val file = listOf(song("Track", "a2", album = "Album2", id = "f1"))
        val plan = localBulkPlan(
            "本地曲库",
            listOf(
                BulkTranslationStack(media, compareBy { it.id }) { _, _ -> null },
                BulkTranslationStack(file, compareBy { it.id }) { _, _ -> null },
            ),
        )
        // 同名艺人/曲名只出现一次，专辑不同各保留一条。
        assertEquals(1, plan.texts.count { it == "Bach" })
        assertEquals(1, plan.texts.count { it == "Track" })
        assertEquals(setOf("Bach", "Album", "Album2", "Track"), plan.texts.toSet())
    }

    @Test
    fun remotePlan_usesSenderMergeTableAndKeepsLooseSongs() {
        val i = song("Symphony No.1 I", "ra", id = "remote:1")
        val ii = song("Symphony No.1 II", "ra", id = "remote:2")
        val single = song("Encore", "rb", album = "Encore Album", id = "remote:3")
        val loose = song("Bonus", "rc", album = "Bonus Album", id = "remote:4")
        val mergedAlbum = RemoteAlbumGroup(
            id = "ra",
            title = "Symphony",
            artist = "Bach",
            artworkUrl = "",
            songs = listOf(i, ii),
            mergeTitles = true,
        )
        val singleAlbum = RemoteAlbumGroup(
            id = "rb",
            title = "Encore Album",
            artist = "Bach",
            artworkUrl = "",
            songs = listOf(single),
            mergeTitles = false,
        )
        val library = RemoteDeviceLibrary(
            deviceId = "dev",
            deviceName = "客厅 NAS",
            host = "10.0.0.2",
            port = 8080,
            online = true,
            fetchedAt = 0L,
            songs = listOf(i, ii, single, loose),
            albums = listOf(mergedAlbum, singleAlbum),
        )
        val plan = kotlinx.coroutines.runBlocking { remoteBulkPlan("客厅 NAS", library) { album ->
            when (album.id) {
                "ra" -> listOf(
                    AlbumRow.Group(
                        "Symphony No.1",
                        listOf(MergedItem(i, 0, "I"), MergedItem(ii, 1, "II")),
                    ),
                )
                else -> album.songs.mapIndexed { index, s -> AlbumRow.Single(s, index) }
            }
        } }

        assertTrue(
            plan.texts.containsAll(
                listOf("Bach", "Symphony No.1", "I", "II", "Encore", "Bonus", "Encore Album", "Bonus Album"),
            ),
        )
        assertTrue(plan.texts.none { it == "Symphony No.1 I" })
        assertEquals(
            listOf(
                ComposedTitle("Symphony No.1 I", "Symphony No.1", "I"),
                ComposedTitle("Symphony No.1 II", "Symphony No.1", "II"),
            ),
            plan.composed,
        )
    }
}
