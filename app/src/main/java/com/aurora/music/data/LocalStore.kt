package com.aurora.music.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

// fields nullable-safe for gson forward compat
data class LocalPlaylist(
    val id: String = "",
    val title: String? = "",
    val subtitle: String? = "",
    val trackIds: List<String>? = emptyList(),
)

internal data class LocalState(
    val playlists: List<LocalPlaylist>? = emptyList(),
    val likedIds: List<String>? = emptyList(),
)

class LocalStore(context: Context) {
    private val file = File(context.filesDir, "local_store.json")
    private val gson = Gson()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = AtomicBoolean(false)

    // 启动时后台解析歌单/红心，别占 Application.onCreate 主线程。
    @Volatile private var state: LocalState = LocalState()

    init {
        scope.launch { ensureLoaded() }
    }

    /** 后台还没读完就被访问时，在调用线程同步补读一次（文件很小）。 */
    private fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(lock) {
            if (loaded.get()) return
            state = load()
            loaded.set(true)
        }
    }

    private fun load(): LocalState = runCatching {
        if (!file.exists()) return LocalState()
        gson.fromJson(file.readText(), object : TypeToken<LocalState>() {}.type) ?: LocalState()
    }.getOrDefault(LocalState())

    private fun persist() {
        runCatching { file.writeText(gson.toJson(state)) }
    }

    fun playlists(): List<LocalPlaylist> { ensureLoaded(); return state.playlists.orEmpty() }
    fun playlist(id: String): LocalPlaylist? { ensureLoaded(); return state.playlists.orEmpty().firstOrNull { it.id == id } }

    fun createPlaylist(name: String): String = synchronized(lock) {
        ensureLoaded()
        val id = "local-pl-" + UUID.randomUUID().toString().take(8)
        state = state.copy(playlists = state.playlists.orEmpty() + LocalPlaylist(id, name, "", emptyList()))
        persist()
        id
    }

    fun updatePlaylist(id: String, name: String?, subtitle: String?) = synchronized(lock) {
        ensureLoaded()
        state = state.copy(playlists = state.playlists.orEmpty().map {
            if (it.id == id) it.copy(title = name ?: it.title, subtitle = subtitle ?: it.subtitle) else it
        })
        persist()
    }

    fun deletePlaylist(id: String) = synchronized(lock) {
        ensureLoaded()
        state = state.copy(playlists = state.playlists.orEmpty().filterNot { it.id == id })
        persist()
    }

    fun addTracks(id: String, trackIds: List<String>) = synchronized(lock) {
        ensureLoaded()
        state = state.copy(playlists = state.playlists.orEmpty().map {
            if (it.id == id) it.copy(trackIds = (it.trackIds.orEmpty() + trackIds).distinct()) else it
        })
        persist()
    }

    fun removeTracks(id: String, trackIds: List<String>) = synchronized(lock) {
        ensureLoaded()
        val drop = trackIds.toSet()
        state = state.copy(playlists = state.playlists.orEmpty().map {
            if (it.id == id) it.copy(trackIds = it.trackIds.orEmpty().filterNot { t -> t in drop }) else it
        })
        persist()
    }

    fun exportJson(): String { ensureLoaded(); return gson.toJson(state) }
    internal fun parseBackup(json: String): LocalState {
        val restored = requireNotNull(gson.fromJson(json, LocalState::class.java))
        val playlists: List<LocalPlaylist?> = restored.playlists.orEmpty()
        val likes: List<String?> = restored.likedIds.orEmpty()
        require(playlists.all { it?.id?.isNotBlank() == true } && likes.none { it == null })
        return restored
    }

    internal fun restoreBackup(restored: LocalState) = synchronized(lock) {
        ensureLoaded()
        file.writeText(gson.toJson(restored))
        state = restored
    }

    fun likedIds(): Set<String> { ensureLoaded(); return state.likedIds.orEmpty().toSet() }

    fun setLiked(id: String, liked: Boolean): Boolean = synchronized(lock) {
        ensureLoaded()
        val cur = state.likedIds.orEmpty()
        val next = if (liked) (cur + id).distinct() else cur.filterNot { it == id }
        state = state.copy(likedIds = next)
        persist()
        true
    }
}
