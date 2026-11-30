package com.aurora.music.ui.search

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aurora.music.model.Song
import com.aurora.music.ui.components.Artwork
import com.aurora.music.ui.ios5.Ios5Cell
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5MusicCell
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5Loading
import com.aurora.music.ui.ios5.Ios5NavBar
import com.aurora.music.ui.ios5.Ios5SearchBar
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.Ios5SongRow
import com.aurora.music.ui.ios5.ios5Rows
import com.aurora.music.ui.songtranslation.prefetchSongs
import com.aurora.music.ui.songtranslation.prefetchTranslations
import com.aurora.music.util.accentFor
import com.aurora.music.viewmodel.PlayerUiState
import com.aurora.music.viewmodel.SearchViewModel

@Composable
fun Ios5SearchPage(
    scope: String,
    player: PlayerUiState,
    onBack: () -> Unit,
    onOpenDetail: (kind: String, id: String, title: String) -> Unit,
    onPlaySongs: (List<Song>, Int) -> Unit,
) {
    val vm: SearchViewModel = viewModel()
    val st by vm.state.collectAsStateWithLifecycle()
    val recents by vm.recentSearches.collectAsStateWithLifecycle()
    var savedQuery by com.aurora.music.ui.rememberEntryStringState("query")
    androidx.compose.runtime.LaunchedEffect(savedQuery) {
        if (savedQuery != st.query) vm.onQuery(savedQuery)
    }
    Column(Modifier.fillMaxSize()) {
        Ios5NavBar(title = "搜索", onBack = onBack)
        Ios5SearchBar(
            value = st.query,
            onValueChange = {
                savedQuery = it
                vm.onQuery(it)
            },
            placeholder = "曲名 / 艺人 / 专辑",
        )
        if (st.loading) {
            Ios5Loading()
            return
        }
        // 搜索结果可能是长列表：一次把全部结果入队，不等滚动。
        val r = st.results
        prefetchSongs(r.songs)
        prefetchTranslations(
            remember(r.albums, r.artists, r.playlists) {
                buildList {
                    r.albums.forEach {
                        add(it.title)
                        add(it.artist)
                    }
                    r.artists.forEach { add(it.name) }
                    r.playlists.forEach {
                        add(it.title)
                        add(it.subtitle)
                    }
                }
            },
        )
        LazyColumn(
            state = com.aurora.music.ui.rememberPersistentLazyListState("search:$scope"),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            val showSongs = scope == "all" || scope == "songs"
            val showAlbums = scope == "all" || scope == "albums"
            val showArtists = scope == "all" || scope == "artists"
            if (st.query.isBlank()) {
                if (recents.isNotEmpty()) {
                    item { Ios5SectionTitle("最近搜索") }
                    item {
                        Ios5Group(Modifier.padding(horizontal = 12.dp)) {
                            recents.forEachIndexed { i, q ->
                                if (i > 0) Ios5CellDivider()
                                Ios5Cell(title = q, showChevron = false, onClick = { savedQuery = q; vm.onQuery(q) })
                            }
                        }
                    }
                } else {
                    item { Ios5Empty("输入关键词开始搜索") }
                }
                return@LazyColumn
            }
            if (showSongs && r.songs.isNotEmpty()) {
                item { Ios5SectionTitle("歌曲（${r.songs.size}）") }
                ios5Rows(r.songs, key = { it.id }) { i, s ->
                    Ios5SongRow(s, s.id == player.current.id, player.isPlaying) {
                        vm.commit()
                        onPlaySongs(r.songs, i)
                    }
                }
            }
            if (showAlbums && r.albums.isNotEmpty()) {
                item { Ios5SectionTitle("专辑（${r.albums.size}）") }
                ios5Rows(r.albums, key = { it.id }) { _, a ->
                    Ios5MusicCell(
                        title = a.title,
                        subtitle = a.artist,
                        onClick = { vm.commit(); onOpenDetail("album", a.id, a.title) },
                        leading = { Artwork(a.artworkUrl, accentFor(a.id), Modifier.size(44.dp), corner = 6.dp) },
                    )
                }
            }
            if (showArtists && r.artists.isNotEmpty()) {
                item { Ios5SectionTitle("艺人（${r.artists.size}）") }
                ios5Rows(r.artists, key = { it.id }) { _, a ->
                    Ios5MusicCell(
                        title = a.name,
                        onClick = { vm.commit(); onOpenDetail("artist", a.id, a.name) },
                        leading = { Artwork(a.imageUrl, accentFor(a.id), Modifier.size(40.dp), corner = 20.dp) },
                    )
                }
            }
            if (scope == "all" && r.playlists.isNotEmpty()) {
                item { Ios5SectionTitle("歌单（${r.playlists.size}）") }
                ios5Rows(r.playlists, key = { it.id }) { _, p ->
                    Ios5MusicCell(
                        title = p.title,
                        subtitle = p.subtitle,
                        onClick = { vm.commit(); onOpenDetail("playlist", p.id, p.title) },
                        leading = { Artwork(p.coverUrl, p.accent, Modifier.size(40.dp), corner = 6.dp) },
                    )
                }
            }
            if (r.songs.isEmpty() && r.albums.isEmpty() && r.artists.isEmpty() && r.playlists.isEmpty()) {
                item { Ios5Empty("没有找到 “${st.query}”") }
            }
        }
    }
}
