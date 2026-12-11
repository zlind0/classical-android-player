package com.aurora.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aurora.music.data.AlbumRow
import com.aurora.music.data.AppContainer
import com.aurora.music.data.CoverFlowAlbum
import com.aurora.music.data.coverFlowAlbumRows
import com.aurora.music.model.Song
import com.aurora.music.ui.components.formatTime
import com.aurora.music.ui.ios5.Ios5Sans
import com.aurora.music.ui.ios5.Ios5SongDurationSize
import com.aurora.music.ui.ios5.Ios5SongTitleSize
import com.aurora.music.ui.ios5.ScaledListText
import com.aurora.music.ui.songtranslation.prefetchAlbumSongs
import com.aurora.music.ui.songtranslation.translatedText
import com.aurora.music.viewmodel.PlayerUiState
import kotlinx.coroutines.CancellationException

private val TrackListBackground = Color(0xFF18191D)
private val TrackListText = Color(0xFFF2F3F5)
private val TrackListMuted = Color(0xFF989CA5)
private val TrackListDivider = Color(0xFF34363C)
private val TrackListAccent = Color(0xFF9BC7FF)

@Composable
internal fun CoverFlowTracks(
    album: CoverFlowAlbum,
    entry: CoverFlowEntry,
    container: AppContainer,
    player: PlayerUiState,
    side: Dp,
    modifier: Modifier,
    onPlay: (List<Song>, Int) -> Unit,
) {
    var rows by remember(album) { mutableStateOf<List<AlbumRow>?>(null) }
    var expanded by remember(album) { mutableStateOf(setOf<Int>()) }
    LaunchedEffect(album) {
        rows = try {
            coverFlowAlbumRows(container, entry.source, entry.remote, album)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            album.tracks.mapIndexed { index, song -> AlbumRow.Single(song, index) }
        }
    }
    val playable = remember(album, entry.remote) {
        album.tracks.filter { song ->
            song.available && (entry.remote?.online != false || song.streamUrl.startsWith("file:"))
        }
    }
    val playableIds = remember(playable) { playable.mapTo(HashSet()) { it.id } }
    fun play(song: Song) {
        val index = playable.indexOfFirst { it.id == song.id }
        if (index >= 0) onPlay(playable, index)
    }

    val albumRows = rows
    if (albumRows != null) prefetchAlbumSongs(album.tracks, albumRows)
    val shape = RoundedCornerShape(side * 0.03f)
    Box(
        modifier.size(side).clip(shape).background(TrackListBackground)
            .border(1.dp, TrackListDivider, shape),
    ) {
        if (albumRows == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = TrackListAccent)
        } else {
            ScaledListText {
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(albumRows, key = { index, _ -> index }) { index, row ->
                        when (row) {
                            is AlbumRow.Single -> CoverFlowTrack(
                                row.song, player, row.song.id in playableIds, onClick = { play(row.song) },
                            )
                            is AlbumRow.Group -> {
                                val open = index in expanded
                                val firstPlayable = row.items.firstOrNull { it.song.id in playableIds }
                                Row(
                                    Modifier.fillMaxWidth().padding(start = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        translatedText(row.major),
                                        Modifier.weight(1f).clickable(enabled = firstPlayable != null) {
                                            firstPlayable?.let { play(it.song) }
                                        }.padding(vertical = 10.dp),
                                        color = when {
                                            firstPlayable == null -> TrackListMuted
                                            row.items.any { it.song.id == player.current.id } -> TrackListAccent
                                            else -> TrackListText
                                        },
                                        fontSize = Ios5SongTitleSize,
                                        fontFamily = Ios5Sans,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    IconButton(onClick = {
                                        expanded = if (open) expanded - index else expanded + index
                                    }) {
                                        Icon(
                                            if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                            if (open) "收起" else "展开",
                                            tint = TrackListMuted,
                                        )
                                    }
                                }
                                if (open && row.items.isNotEmpty()) {
                                    CoverFlowTrackDivider()
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .padding(start = 24.dp)
                                            .drawBehind {
                                                drawRect(TrackListDivider, size = Size(1.dp.toPx(), size.height))
                                            },
                                    ) {
                                        row.items.forEachIndexed { movementIndex, item ->
                                            if (movementIndex > 0) CoverFlowTrackDivider()
                                            CoverFlowTrack(
                                                item.song.copy(title = item.minor.ifBlank { item.song.title }),
                                                player, item.song.id in playableIds, compact = true, onClick = { play(item.song) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        CoverFlowTrackDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverFlowTrackDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(TrackListDivider))
}

@Composable
private fun CoverFlowTrack(
    song: Song,
    player: PlayerUiState,
    available: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val current = player.current.id == song.id
    Row(
        Modifier.fillMaxWidth().clickable(enabled = available, role = Role.Button, onClick = onClick)
            .heightIn(min = if (compact) 23.dp else 46.dp)
            .padding(horizontal = 12.dp, vertical = if (compact) 3.5.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            translatedText(song.title).ifBlank { "未知曲目" },
            Modifier.weight(1f),
            color = when {
                !available -> TrackListMuted
                current -> TrackListAccent
                else -> TrackListText
            },
            fontSize = Ios5SongTitleSize,
            fontFamily = Ios5Sans,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (current && player.isPlaying) {
            Text("▶", Modifier.padding(start = 8.dp), color = TrackListAccent, fontSize = Ios5SongTitleSize)
        }
        Text(
            formatTime(song.durationSec),
            Modifier.padding(start = 10.dp),
            color = TrackListMuted,
            fontSize = Ios5SongDurationSize,
        )
    }
}
