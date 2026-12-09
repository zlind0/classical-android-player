package com.aurora.music.data

import com.aurora.music.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

class CoverFlowAlbumsTest {
    @Test
    fun recurringEmbeddedCoverKeepsItsTracksTogether() {
        val tracks = listOf(song(1, "red"), song(2, "blue"), song(3, "red"))
        val groups = splitCoverFlowAlbum("album", "Album", "Artist", tracks)

        assertEquals(listOf(listOf("1", "3"), listOf("2")), groups.map { it.tracks.map(Song::id) })
        assertEquals(listOf("red.jpg", "blue.jpg"), groups.map(CoverFlowAlbum::artworkUrl))
    }

    @Test
    fun remoteCoverIdentitySurvivesDifferentImageUrls() {
        val tracks = listOf(
            song(1, "server-red").copy(artworkKey = "sha1:red"),
            song(2, "blue").copy(artworkKey = "sha1:blue"),
            song(3, "cached-red").copy(artworkKey = "sha1:red"),
        )
        val groups = splitCoverFlowAlbum("album", "Album", "Artist", tracks)

        assertEquals(listOf(listOf("1", "3"), listOf("2")), groups.map { it.tracks.map(Song::id) })
    }

    @Test
    fun reusedAlbumIdAndArtworkDoNotMergeDifferentAlbumTitles() {
        val tracks = listOf(song(1, "red"), song(2, "red").copy(album = "Another Album"))
        val groups = splitCoverFlowAlbum("album", "Album", "Artist", tracks)

        assertEquals(listOf("Album", "Another Album"), groups.map(CoverFlowAlbum::title))
    }

    @Test
    fun initialFocusUsesThePlayingTracksCoverWithinAnAlbum() {
        val first = song(1, "red").copy(albumId = "album")
        val current = song(2, "blue").copy(albumId = "album")
        val groups = splitCoverFlowAlbum("album", "Album", "Artist", listOf(first, current))

        assertEquals(1, coverFlowStartIndex(groups, current))
        assertEquals(1, coverFlowStartIndex(groups, current.copy(id = "old-2")))
        assertEquals(0, coverFlowStartIndex(groups, null))
    }

    @Test
    fun initialFocusMatchesThePlayingCueChapterAfterARescan() {
        val first = song(1, "red").copy(path = "/disc.flac")
        val current = song(2, "blue").copy(path = "/disc.flac", clipStartMs = 20_000)
        val groups = splitCoverFlowAlbum("album", "Album", "Artist", listOf(first, current))

        assertEquals(1, coverFlowStartIndex(groups, current.copy(id = "old-2", trackArtworkUrl = "")))
    }

    private fun song(number: Int, color: String) = Song(
        id = number.toString(),
        title = "Track $number",
        artist = "Artist",
        album = "Album",
        artworkUrl = "album-cover.jpg",
        trackArtworkUrl = "$color.jpg",
        durationSec = 60,
        trackNumber = number,
    )
}
