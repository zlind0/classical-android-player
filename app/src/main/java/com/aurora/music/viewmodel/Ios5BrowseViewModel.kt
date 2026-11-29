package com.aurora.music.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.music.AuroraApplication
import com.aurora.music.model.Album
import com.aurora.music.model.Artist
import com.aurora.music.model.Playlist
import com.aurora.music.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class NamedGroup(val name: String, val songs: List<Song>)

data class Ios5BrowseState(
    val loading: Boolean = true,
    /** 全库歌曲 walk 是否进行中（只有“更多 → 歌曲/风格/作曲家”会触发）。 */
    val songsLoading: Boolean = false,
    val songs: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val genres: List<NamedGroup> = emptyList(),
    val composers: List<NamedGroup> = emptyList(),
)

fun unknownGenreLabel(): String = "未知风格"
fun unknownComposerLabel(): String = "未知作曲家"

/** Single source for the MORE browse pages: library lists + genre/composer groups. */
class Ios5BrowseViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as AuroraApplication).container
    private val _state = MutableStateFlow(Ios5BrowseState())
    val state: StateFlow<Ios5BrowseState> = _state.asStateFlow()

    /** 用户是否真的进过需要全库歌曲的页面（进过之后库变化才需要重算）。 */
    @Volatile private var songsRequested = false

    init {
        viewModelScope.launch { container.libraryReload.drop(1).collect { reloadAll() } }
        loadCore()
    }

    /**
     * 只刷新专辑/艺人/歌单：这些在 LocalLibrary 里已经是现成的内存列表，几乎零成本。
     * 全库 walk（万首级分页 + 分组排序）留到真正打开“更多”里的歌曲/风格/作曲家时再做。
     */
    fun load() = loadCore()

    private fun loadCore() {
        viewModelScope.launch(Dispatchers.IO) {
            val albums = container.repository.allAlbums()
            val artists = container.repository.allArtists()
            val playlists = container.repository.allPlaylists()
            _state.update {
                it.copy(loading = false, albums = albums, artists = artists, playlists = playlists)
            }
        }
    }

    /** “更多 → 歌曲/风格/作曲家”第一次打开时调用；重复调用只算一次。 */
    fun ensureSongsLoaded() {
        if (songsRequested) return
        songsRequested = true
        loadSongs()
    }

    private fun reloadAll() {
        loadCore()
        if (songsRequested) loadSongs()
    }

    private fun loadSongs() {
        // 全库分页 walk + 分组排序放后台：万首级别在主线程做会掉帧
        viewModelScope.launch(Dispatchers.Default) {
            _state.update { it.copy(songsLoading = true) }
            val songs = container.repository.allLibrarySongs()
            val genres = songs.groupBy {
                it.genre.trim().ifBlank { unknownGenreLabel() }
            }.map { (k, v) -> NamedGroup(k, v.sortedBy { it.title.lowercase() }) }
                .sortedBy { it.name.lowercase() }
            val composers = songs.groupBy {
                it.composer.trim().ifBlank { unknownComposerLabel() }
            }.map { (k, v) -> NamedGroup(k, v.sortedBy { it.title.lowercase() }) }
                .sortedBy { it.name.lowercase() }
            _state.update {
                it.copy(
                    songsLoading = false,
                    songs = songs.sortedBy { it.title.lowercase() },
                    genres = genres,
                    composers = composers,
                )
            }
        }
    }
}
