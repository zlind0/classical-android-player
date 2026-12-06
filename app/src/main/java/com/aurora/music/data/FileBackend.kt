package com.aurora.music.data

import com.aurora.music.model.Album
import com.aurora.music.model.Artist
import com.aurora.music.model.DetailInfo
import com.aurora.music.model.Playlist
import com.aurora.music.model.Song
import com.aurora.music.util.accentFor

// FILE 栈的 backend：使用 library_files.db 与 MusicRootsStore，
// 全程不碰 MediaStore。曲目 id 体系为 "file:<path>"，与 MediaStore 栈不互通。
class FileBackend(
    private val roots: MusicRootsStore,
    private val store: LocalStore,
    override val session: Session,
) : MediaBackend {

    private fun songs(): List<Song> = roots.allSongs()

    private fun albums(): List<Album> = roots.fileAlbums()

    private fun artists(): List<Artist> = roots.fileArtists()

    private fun LocalPlaylist.toPlaylist(byId: Map<String, Song>): Playlist {
        val tracks = trackIds.orEmpty().mapNotNull { byId[it] }
        return Playlist(
            id = id,
            title = title ?: "",
            subtitle = (subtitle ?: "").ifBlank { "${tracks.size} song${if (tracks.size == 1) "" else "s"}" },
            coverUrl = tracks.firstOrNull { it.artworkUrl.isNotBlank() }?.artworkUrl ?: "",
            songCount = tracks.size,
            accent = accentFor(id),
        )
    }

    override suspend fun ping(): Boolean = true

    override suspend fun home(): HomeData {
        val albums = allAlbums()
        return HomeData(
            newReleases = albums.take(20),
            mostPlayed = albums.sortedByDescending { it.songCount }.take(20),
            playlists = allPlaylists(),
            artists = allArtists().take(40),
            starred = starredSongs().take(40),
        )
    }

    override suspend fun allAlbums(): List<Album> = roots.browseAlbums()
    override suspend fun allArtists(): List<Artist> = roots.browseArtists()
    override suspend fun allPlaylists(): List<Playlist> {
        val playlists = store.playlists()
        val byId = roots.songsByIds(playlists.flatMap { it.trackIds.orEmpty() })
        return playlists.map { it.toPlaylist(byId) }
    }
    override suspend fun allSongs(): List<Song> = songs()

    override suspend fun songsPage(offset: Int, count: Int): List<Song> =
        roots.browseSongsPage(offset, count)

    override suspend fun starredSongs(): List<Song> {
        val liked = store.likedIds()
        return roots.songsByIds(liked).values.sortedWith(
            compareByDescending<Song> { it.available }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.path }
                .thenBy { it.clipStartMs },
        )
    }

    override suspend fun starredCount(): Int = starredSongs().size

    override suspend fun starredIds(): Set<String> = store.likedIds()

    override suspend fun songFor(id: String): Song? = roots.songsByIds(listOf(id))[id]

    override suspend fun likedSongIds(ids: List<String>): Set<String> {
        val liked = store.likedIds()
        return ids.filterTo(HashSet()) { it in liked }
    }

    override suspend fun search(query: String): SearchResults {
        val q = query.trim()
        if (q.isBlank()) return SearchResults()
        return SearchResults(
            songs = songs().filter { it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true) }.take(60),
            albums = albums().filter { it.title.contains(q, true) || it.artist.contains(q, true) }.take(30),
            artists = artists().filter { it.name.contains(q, true) }.take(30),
            playlists = allPlaylists().filter { it.title.contains(q, true) }.take(20),
        )
    }

    override suspend fun radio(seedId: String): List<Song> = roots.radio(seedId)

    override suspend fun detail(kind: String, id: String): DetailData? {
        return when (kind) {
            "album" -> {
                val album = roots.browseAlbums(setOf(id)).firstOrNull() ?: return null
                val tracks = roots.browseAlbumSongs(id)
                DetailData(
                    info = DetailInfo(album.title, album.artist, album.artworkUrl, accentFor(id), false, tracks.size, album.typeLabel),
                    tracks = tracks,
                    mergeRows = roots.browseAlbumMerges(id, tracks),
                )
            }
            "artistAlbums" -> {
                val artist = roots.browseArtists(id).firstOrNull() ?: return null
                val groups = roots.artistAlbumCounts(id)
                val count = groups.sumOf { it.songCount }
                val albums = roots.browseAlbums(groups.mapTo(HashSet()) { it.albumKey })
                DetailData(
                    info = DetailInfo(artist.name, "", artist.imageUrl, accentFor(id), true, count, "Artist"),
                    tracks = emptyList(),
                    albums = albums,
                )
            }
            "artist" -> {
                val artist = roots.browseArtists(id).firstOrNull() ?: return null
                val tracks = roots.browseArtistSongs(id)
                val aids = tracks.map { it.albumId }.toSet()
                val albs = roots.browseAlbums(aids)
                DetailData(
                    info = DetailInfo(artist.name, "${tracks.size} song${if (tracks.size == 1) "" else "s"}", artist.imageUrl, accentFor(id), true, tracks.size, "Artist"),
                    tracks = tracks,
                    albums = albs,
                )
            }
            "artistSongs" -> {
                val artist = roots.browseArtists(id).firstOrNull() ?: return null
                val tracks = roots.browseArtistSongs(id)
                DetailData(
                    info = DetailInfo("所有歌曲", artist.name, artist.imageUrl, accentFor(id), false, tracks.size, "Artist"),
                    tracks = tracks,
                )
            }
            "playlist" -> {
                val pl = store.playlist(id) ?: return null
                val byId = roots.songsByIds(pl.trackIds.orEmpty())
                val tracks = pl.trackIds.orEmpty().mapNotNull { byId[it] }
                DetailData(
                    info = DetailInfo(pl.title ?: "", pl.subtitle ?: "", tracks.firstOrNull { it.artworkUrl.isNotBlank() }?.artworkUrl ?: "", accentFor(id), false, tracks.size, "Playlist"),
                    tracks = tracks,
                )
            }
            "liked" -> {
                val tracks = starredSongs()
                DetailData(
                    info = DetailInfo("Liked Songs", "${tracks.size} song${if (tracks.size == 1) "" else "s"}", tracks.firstOrNull()?.artworkUrl ?: "", accentFor("liked"), false, tracks.size, "Liked"),
                    tracks = tracks,
                )
            }
            else -> null
        }
    }

    override suspend fun setStarred(id: String, starred: Boolean, kind: String): Boolean = store.setLiked(id, starred)

    override suspend fun createPlaylist(name: String): Boolean { store.createPlaylist(name); return true }

    override suspend fun createPlaylistWithId(name: String): String? = store.createPlaylist(name)

    override suspend fun updatePlaylist(id: String, name: String?, comment: String?): Boolean {
        store.updatePlaylist(id, name, comment); return true
    }

    override suspend fun deletePlaylist(id: String): Boolean { store.deletePlaylist(id); return true }

    override suspend fun addToPlaylist(playlistId: String, trackIds: List<String>): Boolean { store.addTracks(playlistId, trackIds); return true }
    suspend fun removeFromPlaylist(playlistId: String, trackIds: List<String>): Boolean { store.removeTracks(playlistId, trackIds); return true }

    override val supportsFolders: Boolean get() = true

    override suspend fun browseFolder(folderId: String): FolderContent? {
        val all = songs()
        if (all.isEmpty()) return null
        val dirs = all.map { it.path.substringBeforeLast('/') }
        val base = folderId.ifBlank {
            var prefix = dirs.first().split('/')
            for (d in dirs) {
                val seg = d.split('/')
                var i = 0
                while (i < prefix.size && i < seg.size && prefix[i] == seg[i]) i++
                prefix = prefix.subList(0, i)
            }
            prefix.joinToString("/")
        }
        if (base.isBlank()) return null
        val here = all.filter { it.path.substringBeforeLast('/') == base }.sortedBy { it.title.lowercase() }
        val subdirs = dirs.asSequence()
            .filter { it != base && it.startsWith("$base/") }
            .map { it.removePrefix("$base/").substringBefore('/') }
            .distinct().sortedBy { it.lowercase() }.toList()
        return FolderContent(
            id = base,
            title = if (folderId.isBlank()) "Folders" else base.substringAfterLast('/'),
            folders = subdirs.map { FolderNode("$base/$it", it) },
            songs = here,
        )
    }

    override suspend fun serverLyrics(song: Song): Lyrics? = null

    override fun streamUrl(songId: String, maxBitrate: Int, lossless: Boolean): String =
        songs().firstOrNull { it.id == songId }?.streamUrl ?: ""

    override fun coverArtUrl(id: String, size: Int): String =
        albums().firstOrNull { it.id == id }?.artworkUrl
            ?: songs().firstOrNull { it.id == id }?.artworkUrl ?: ""
}
