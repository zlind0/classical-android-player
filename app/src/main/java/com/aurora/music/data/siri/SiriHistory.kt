package com.aurora.music.data.siri

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class SiriDebugEvent(val kind: String, val text: String)
internal data class SiriDebugSession(
    val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis(),
    val events: List<SiriDebugEvent> = emptyList(),
    val recordings: Int = 0,
)

internal class SiriHistory(context: Context) {
    private val directory = File(context.noBackupFilesDir, "siri-history")
    private val mutex = Mutex()
    private val gson = Gson()
    private var enabled = false
    private val _sessions = MutableStateFlow<List<SiriDebugSession>>(emptyList())
    val sessions = _sessions.asStateFlow()

    suspend fun setEnabled(value: Boolean) = disk {
        enabled = value
        if (value) refresh() else {
            directory.deleteRecursively()
            _sessions.value = emptyList()
        }
    }

    suspend fun event(id: String, event: SiriDebugEvent) = disk {
        if (!enabled) return@disk
        val session = read(id) ?: SiriDebugSession(id = id)
        save(session.copy(events = session.events + event))
    }

    suspend fun recording(id: String, pcm: ByteArray) = disk {
        if (!enabled || pcm.isEmpty()) return@disk
        val session = read(id) ?: SiriDebugSession(id = id)
        val folder = File(directory, id).apply { mkdirs() }
        File(folder, "${session.recordings}.wav").writeBytes(siriRecordingWav(pcm))
        save(session.copy(recordings = session.recordings + 1))
    }

    fun audio(id: String, index: Int) = File(File(directory, id), "$index.wav")

    private fun read(id: String): SiriDebugSession? = runCatching {
        val text = AtomicFile(File(File(directory, id), "session.json")).readFully().decodeToString()
        gson.fromJson(text, SiriDebugSession::class.java)
    }.getOrNull()

    private fun save(session: SiriDebugSession) {
        val folder = File(directory, session.id).apply { mkdirs() }
        val file = AtomicFile(File(folder, "session.json"))
        val stream = file.startWrite()
        try {
            stream.write(gson.toJson(session).encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        refresh()
    }

    private fun refresh() {
        val sessions = directory.listFiles().orEmpty().mapNotNull { read(it.name) }.sortedByDescending { it.createdAt }
        sessions.drop(20).forEach { File(directory, it.id).deleteRecursively() }
        _sessions.value = sessions.take(20)
    }

    private suspend fun <T> disk(action: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { action() }
    }
}
