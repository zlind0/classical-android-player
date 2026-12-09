package com.aurora.music.data.siri

import com.aurora.music.data.SavedStackEntry
import com.aurora.music.data.SavedUiState
import com.aurora.music.data.normalizeUiState
import com.aurora.music.model.Song
import com.aurora.music.navigation.Ios5Routes
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SiriTest {
    @Test
    fun queuedRecordingSuppliesTheContinuationAfterTheRequiredSelection() {
        val edit = planSiriQueueInsert(listOf("A1", "A2", "A3", "A4"), 0, 3, true, emptySet(),
            listOf("B2"), listOf("B3", "B4"))
        assertEquals(SiriQueueInsert(3, true, listOf("B2", "B3", "B4")), edit)
        val plan = listOf("A1", "A2", "A3") + edit.remainingIds
        assertEquals(SiriQueueInsert(4, true, listOf("C1", "C2")),
            planSiriQueueInsert(plan, 1, 4, true, emptySet(), listOf("C1"), listOf("C2")))
    }

    @Test
    fun ordinaryPlaybackQueuesAfterTheCurrentCompositionAndKeepsTheRest() {
        val current = listOf("A1", "A2", "A3", "D1")
        assertEquals(SiriQueueInsert(3, false, listOf("B1", "D1")),
            planSiriQueueInsert(current, 1, null, false, setOf("A1", "A2", "A3"),
                listOf("B1"), listOf("B2")))
    }

    @Test
    fun oldVideoTabResumesUnderMore() {
        val detail = SavedStackEntry("old-video-detail", "ios5_video_browse?device=test", "Video folder")
        val video = SavedStackEntry("old-videos", Ios5Routes.VIDEOS, "视频")
        val oldState = SavedUiState(activeTab = Ios5Routes.VIDEOS,
            tabStacks = mapOf(Ios5Routes.VIDEOS to listOf(video, detail)))
        val (state, migrated) = normalizeUiState(oldState)
        assertTrue(migrated)
        assertEquals(Ios5Routes.MORE, state.activeTab)
        assertEquals(listOf(Ios5Routes.MORE, video.route, detail.route),
            state.tabStacks?.get(Ios5Routes.MORE)?.map { it.route })
    }

    @Test
    fun groupedSearchUsesShortIdsAndResolvesTheWholeWorkInAlbumOrder() {
        val work = "Piano Concerto No. 3 in C minor, Op. 37"
        val songs = listOf("I. Allegro con brio", "II. Largo", "III. Rondo").mapIndexed { index, movement ->
            Song("/private/${index + 1}", "$work: $movement", "Soloist", "Concertos", "", 240,
                albumId = "album:concertos", composer = "Béethoven", trackNumber = index + 1, discNumber = 1)
        }
        val library = SiriLibrary(songs, false, { true }, 0)
        val query = JsonParser.parseString("""{"query":{"and":["Beethoven",{"or":["No. 3","Op. 37"]}]}}""").asJsonObject
        val group = (library.search(query)["entries"] as List<*>).single() as Map<*, *>
        val id = group["id"].toString()
        assertTrue(id.matches(Regex("[0-9a-z]{6}")))
        assertEquals("composition", group["type"])
        val selected = library.selection(JsonParser.parseString("""{"track_ids":["$id"]}""").asJsonObject)
        assertEquals(songs.map { it.id }, selected.map { it.id })
        query.addProperty("expand", true)
        assertEquals(3, (library.search(query)["entries"] as List<*>).size)
        val window = JsonParser.parseString("""{"entry_id":"$id","before":"INF","after":"INF","expand":true,"limit":2}""").asJsonObject
        assertEquals(2, (library.albumEntries(window)["entries"] as List<*>).size)
        assertEquals(2, library.albumEntries(window)["next_offset"])
    }
}
