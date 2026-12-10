package com.aurora.music.data

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AppleMusicTrack(
    val title: String,
    val artist: String,
    val album: String,
    val composer: String,
) {
    val label get() = listOf(title, artist, album).filter(String::isNotBlank).distinct().joinToString(" · ")
}

internal data class AppleMusicIntroEntry(
    val timeMs: Long,
    val track: AppleMusicTrack,
    val text: String,
    val topics: List<String>,
    val interrupted: Boolean,
    private val retainedTopics: List<String>? = null, // Older entries stored related topics separately.
) {
    val coveredTopics get() = (topics + retainedTopics.orEmpty()).distinct()
}

internal class AppleMusicIntroHistory(
    context: Context,
    fileName: String = "apple_music_intro_history.json",
) {
    private data class Cache(
        val entries: List<AppleMusicIntroEntry> = emptyList(),
        val topics: List<String> = emptyList(),
    )

    data class ContextSnapshot(val revision: Long, val topics: List<String>)

    private val file = AtomicFile(File(context.filesDir, fileName))
    private val gson = Gson()
    private val mutex = Mutex()
    private var cache: Cache? = null
    private var revision = 0L
    private val _entries = MutableStateFlow<List<AppleMusicIntroEntry>>(emptyList())
    val entries = _entries.asStateFlow()

    suspend fun snapshot(): ContextSnapshot = access {
        ContextSnapshot(revision, it.topics)
    }

    suspend fun record(snapshot: ContextSnapshot, entry: AppleMusicIntroEntry) = access {
        if (snapshot.revision == revision) {
            save(Cache(
                entries = (listOf(entry) + it.entries).take(200),
                topics = if (entry.interrupted) it.topics else entry.coveredTopics,
            ))
        }
    }

    suspend fun clear() = access {
        save(Cache())
        revision++
    }

    private suspend fun <T> access(block: (Cache) -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = cache ?: read().also {
                cache = it
                _entries.value = it.entries
            }
            block(current)
        }
    }

    private fun read(): Cache = try {
        gson.fromJson(file.readFully().toString(Charsets.UTF_8), Cache::class.java) ?: Cache()
    } catch (_: java.io.FileNotFoundException) {
        Cache()
    }

    private fun save(next: Cache) {
        val output = file.startWrite()
        try {
            output.write(gson.toJson(next).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        cache = next
        _entries.value = next.entries
    }
}
