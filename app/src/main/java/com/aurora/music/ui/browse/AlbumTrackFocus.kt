package com.aurora.music.ui.browse

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import com.aurora.music.data.AlbumRow

@Composable
internal fun focusAlbumTrack(
    listState: LazyListState,
    songId: String?,
    rows: List<AlbumRow>,
    firstTrackIndex: Int,
    groupKey: (AlbumRow.Group) -> String,
    expandGroup: (String) -> Unit,
    onFocused: () -> Unit,
): String? {
    val rowIndex = remember(rows, songId) {
        if (songId == null) -1 else rows.indexOfFirst { row ->
            when (row) {
                is AlbumRow.Single -> row.song.id == songId
                is AlbumRow.Group -> row.items.any { it.song.id == songId }
            }
        }
    }
    // A composition is one lazy item, so reveal its movement after scrolling to the group.
    var focusedChild by remember(listState, songId) { mutableStateOf<String?>(null) }
    LaunchedEffect(listState, songId, rowIndex, firstTrackIndex) {
        if (songId == null || rowIndex < 0) return@LaunchedEffect
        val group = rows[rowIndex] as? AlbumRow.Group
        if (group != null) expandGroup(groupKey(group))
        listState.scrollToItem(firstTrackIndex + rowIndex)
        if (group == null) onFocused() else focusedChild = songId
    }
    return focusedChild
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun albumTrackFocusModifier(
    focusedChild: String?,
    songId: String,
    onFocused: () -> Unit,
): Modifier {
    if (focusedChild != songId) return Modifier
    val requester = remember { BringIntoViewRequester() }
    var placed by remember(requester) { mutableStateOf(false) }
    LaunchedEffect(requester, placed) {
        if (placed) {
            requester.bringIntoView()
            onFocused()
        }
    }
    return Modifier.bringIntoViewRequester(requester).onGloballyPositioned { placed = true }
}
