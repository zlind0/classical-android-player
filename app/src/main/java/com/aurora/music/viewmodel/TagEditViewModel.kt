package com.aurora.music.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.AudioTags
import com.aurora.music.data.remote.MetadataMatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TagEditState(
    val loading: Boolean = true,
    val songId: String = "",
    val path: String = "",
    val artUrl: String = "",
    val tags: AudioTags = AudioTags(),
    val matching: Boolean = false,
    val matches: List<MetadataMatch> = emptyList(),
    val matchError: String? = null,
    val pickedCoverUrl: String = "",
    val identifying: Boolean = false,
    val durationSec: Int = 0,
    val localFile: Boolean = false,
    val isClipped: Boolean = false,
)

class TagEditViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as AuroraApplication).container
    private val _state = MutableStateFlow(TagEditState())
    val state: StateFlow<TagEditState> = _state.asStateFlow()

    private var loaded: String? = null

    fun load(songId: String) {
        if (songId == loaded) return
        loaded = songId
        viewModelScope.launch {
            val song = container.repository.songFor(songId)
            val path = song?.path.orEmpty()
            // 双栈通用：有直链/直路径即本地文件（不再看 streamUrl scheme，两栈 scheme 不同；不做 exists 预检）
            // 读不到标签（文件已消失）会回落到曲目基础字段，保存时 FILE 栈直写失败会提示
            val localFile = song != null &&
                (song.streamUrl.startsWith("content://") || song.streamUrl.startsWith("file://") || path.isNotBlank())
            val isClipped = song != null && (song.clipStartMs > 0L || song.clipEndMs > 0L)
            // server item reads full current metadata so unsurfaced fields aren't wiped on save
            val sourceTags = if (isClipped) {
                null
            } else if (localFile) {
                if (path.isNotBlank()) container.tagEditor.read(path) else null
            } else {
                container.repository.readMetadata(songId)
            }
            val tags = sourceTags ?: AudioTags(
                title = song?.title.orEmpty(),
                artist = song?.artist.orEmpty(),
                album = song?.album.orEmpty(),
                albumArtist = song?.artist.orEmpty(),
                genre = song?.genre.orEmpty(),
                trackNumber = song?.trackNumber?.takeIf { it > 0 }?.toString().orEmpty(),
            )
            _state.update {
                it.copy(loading = false, songId = songId, path = path, artUrl = song?.artworkUrl.orEmpty(), tags = tags, durationSec = song?.durationSec ?: 0, localFile = localFile, isClipped = isClipped)
            }
        }
    }

    fun edit(transform: (AudioTags) -> AudioTags) = _state.update { it.copy(tags = transform(it.tags)) }

    fun matchOnline() {
        val t = _state.value.tags
        _state.update { it.copy(matching = true, matchError = null, matches = emptyList()) }
        viewModelScope.launch {
            val results = runCatching { container.musicBrainz.search(t.title, t.artist, t.album) }.getOrDefault(emptyList())
            _state.update {
                it.copy(matching = false, matches = results, matchError = if (results.isEmpty()) getApplication<Application>().getString(R.string.tagedit_no_match) else null)
            }
        }
    }

    fun identify() {
        val path = _state.value.path
        if (path.isBlank()) return
        _state.update { it.copy(identifying = true, matchError = null, matches = emptyList()) }
        val durationSec = _state.value.durationSec
        viewModelScope.launch {
            val fingerprint = runCatching { container.acoustId.fingerprint(path) }.getOrNull()
            android.util.Log.i("AuroraFp", "fingerprint(${path.substringAfterLast('/')}) len=${fingerprint?.length ?: -1}")
            when {
                fingerprint == null -> _state.update { it.copy(identifying = false, matchError = getApplication<Application>().getString(R.string.tagedit_no_fingerprint)) }
                !container.acoustId.configured -> _state.update {
                    it.copy(identifying = false, matchError = getApplication<Application>().getString(R.string.tagedit_fp_ready_fmt, fingerprint.length))
                }
                else -> {
                    val results = runCatching { container.acoustId.lookup(fingerprint, durationSec) }.getOrDefault(emptyList())
                    _state.update {
                        it.copy(identifying = false, matches = results, matchError = if (results.isEmpty()) getApplication<Application>().getString(R.string.tagedit_no_acoustid) else null)
                    }
                }
            }
        }
    }

    fun applyMatch(m: MetadataMatch) = _state.update {
        it.copy(
            tags = it.tags.copy(
                title = m.title.ifBlank { it.tags.title },
                artist = m.artist.ifBlank { it.tags.artist },
                album = m.album.ifBlank { it.tags.album },
                year = m.year.ifBlank { it.tags.year },
                trackNumber = m.trackNumber.ifBlank { it.tags.trackNumber },
            ),
            pickedCoverUrl = m.coverUrl,
            matches = emptyList(),
        )
    }
}
