package com.aurora.music.data

import android.content.Context

import com.aurora.music.data.cast.RemoteAlbumGroup
import com.aurora.music.data.cast.RemoteDeviceLibrary
import com.aurora.music.data.cast.remoteAlbumKey
import com.aurora.music.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CoverFlowAlbum(
    val albumId: String,
    val title: String,
    val artist: String,
    val artworkUrl: String,
    val tracks: List<Song>,
    val remoteAlbum: RemoteAlbumGroup? = null,
)

private val coverOrder = albumTrackComparator(pathFirst = false).thenBy { it.id }

internal suspend fun loadCoverFlowAlbums(
    context: Context,
    container: AppContainer,
    source: LibrarySource,
    remote: RemoteDeviceLibrary?,
): List<CoverFlowAlbum> = withContext(Dispatchers.Default) {
    if (remote != null) {
        return@withContext remote.albums.flatMap { album ->
            val tracks = if (remote.online) album.songs else album.songs.map { song ->
                if (song.path.isBlank()) return@map song
                val localCover = TrackArtworkCache.resolve(context, song.copy(trackArtworkUrl = ""))
                val hash = TrackArtworkCache.embeddedMd5(context, localCover).orEmpty()
                if (hash.isBlank()) song.copy(trackArtworkUrl = song.artworkUrl)
                else song.copy(trackArtworkUrl = localCover, artworkMd5 = hash)
            }
            splitCoverFlowAlbum(album.id, album.title, album.artist, tracks, album)
        }.sortedWith(coverFlowAlbumOrder)
    }

    val songs = if (source == LibrarySource.FILE) {
        container.musicRoots.ensureLoaded()
        container.musicRoots.allSongs().map { song ->
            if (song.artworkMd5.isNotBlank()) song
            else song.copy(artworkMd5 = TrackArtworkCache.embeddedMd5(context, song.artworkUrl).orEmpty())
        }
    } else {
        container.localLibrary.songsWithTrackArtwork()
    }
    songs.groupBy { remoteAlbumKey(it.albumId, it.artist, it.album) }.flatMap { (id, tracks) ->
        val ordered = tracks.sortedWith(albumTrackComparator(pathFirst = source == LibrarySource.FILE))
        val first = ordered.first()
        splitCoverFlowAlbum(id, first.album, first.artist, ordered)
    }.sortedWith(coverFlowAlbumOrder)
}

internal fun splitCoverFlowAlbum(
    albumId: String,
    title: String,
    artist: String,
    tracks: List<Song>,
    remoteAlbum: RemoteAlbumGroup? = null,
): List<CoverFlowAlbum> =
    tracks.groupBy { song ->
        val cover = song.artworkKey.ifBlank {
            song.artworkMd5.ifBlank { song.trackArtworkUrl.ifBlank { song.artworkUrl } }
        }
        song.album.ifBlank { title }.trim().lowercase() to cover
    }.values.map { group ->
        val artwork = group.firstOrNull { it.trackArtworkUrl.startsWith("file:") }?.trackArtworkUrl
            ?: group.firstOrNull { it.trackArtworkUrl.isNotBlank() }?.trackArtworkUrl
            ?: group.first().artworkUrl
        CoverFlowAlbum(albumId, group.first().album.ifBlank { title }, artist, artwork, group, remoteAlbum)
    }

internal fun coverFlowStartIndex(albums: List<CoverFlowAlbum>, current: Song?): Int {
    if (current == null || current.id.isBlank()) return 0
    val exact = albums.indexOfFirst { album -> album.tracks.any { it.id == current.id } }
    if (exact >= 0) return exact

    // The queue can still point to a track ID from before a media rescan.
    val sameMedia = albums.indexOfFirst { album ->
        album.tracks.any { track ->
            track.clipStartMs == current.clipStartMs && (
                current.path.isNotBlank() && track.path == current.path ||
                    current.streamUrl.isNotBlank() && track.streamUrl == current.streamUrl
                )
        }
    }
    if (sameMedia >= 0) return sameMedia

    val candidates = albums.indices.filter { index ->
        val album = albums[index]
        if (current.albumId.isNotBlank()) {
            album.tracks.any { it.albumId == current.albumId }
        } else {
            current.album.isNotBlank() && album.title.equals(current.album, ignoreCase = true) &&
                album.tracks.any { it.artist.equals(current.artist, ignoreCase = true) }
        }
    }
    return candidates.firstOrNull { index ->
        albums[index].tracks.any { track ->
            current.artworkKey.isNotBlank() && track.artworkKey == current.artworkKey ||
                current.artworkMd5.isNotBlank() && track.artworkMd5 == current.artworkMd5 ||
                current.trackArtworkUrl.isNotBlank() && track.trackArtworkUrl == current.trackArtworkUrl
        }
    } ?: candidates.firstOrNull() ?: 0
}

private val coverFlowAlbumOrder = compareBy<CoverFlowAlbum> { it.artist.lowercase() }
    .thenBy { it.title.lowercase() }
    .thenComparator { left, right ->
        coverOrder.compare(left.tracks.minWith(coverOrder), right.tracks.minWith(coverOrder))
    }
    .thenBy { it.albumId }

internal suspend fun coverFlowAlbumRows(
    container: AppContainer,
    source: LibrarySource,
    remote: RemoteDeviceLibrary?,
    album: CoverFlowAlbum,
): List<AlbumRow> = withContext(Dispatchers.IO) {
    val originalRows = when {
        remote != null && album.remoteAlbum != null ->
            container.remoteLibrary.albumRowsFor(remote.deviceId, album.remoteAlbum)
        source == LibrarySource.FILE -> {
            val tracks = container.musicRoots.browseAlbumSongs(album.albumId)
            mapMergeRows(container.musicRoots.browseAlbumMerges(album.albumId, tracks), tracks)
        }
        else -> {
            val tracks = container.localLibrary.browseAlbumSongs(album.albumId)
            mapMergeRows(container.localLibrary.browseAlbumMerges(album.albumId, tracks), tracks)
        }
    }
    val indexById = album.tracks.withIndex().associate { it.value.id to it.index }
    val included = mutableSetOf<Int>()
    val rows = originalRows.mapNotNull { row ->
        when (row) {
            is AlbumRow.Single -> indexById[row.song.id]?.let { index ->
                included += index
                AlbumRow.Single(album.tracks[index], index)
            }
            is AlbumRow.Group -> {
                val items = row.items.mapNotNull { item ->
                    indexById[item.song.id]?.let { index ->
                        included += index
                        item.copy(song = album.tracks[index], index = index)
                    }
                }
                if (items.isEmpty()) null else row.copy(items = items)
            }
        }
    }
    rows + album.tracks.mapIndexedNotNull { index, song ->
        if (index in included) null else AlbumRow.Single(song, index)
    }
}
