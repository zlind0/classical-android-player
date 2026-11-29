package com.aurora.music.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// plan §32 LoudnessAnalysis: nullable so pre-v0.6 JSON without these keys still parses
// (Gson injects null for missing keys instead of Kotlin defaults).
data class RgEntry(
    val track: Float = 0f,
    val album: Float = 0f,
    val lufs: Float? = null,
    val lra: Float? = null,
    val peak: Float? = null,
    val version: Int? = null,
)

// keyed by absolute path so gains survive a mediastore rescan that renumbers ids
class ReplayGainStore(context: Context) {
    private val file = File(context.filesDir, "rg_gains.json")
    private val gson = Gson()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = AtomicBoolean(false)

    // 启动时后台解析：全库每首一条，以前是在 Application.onCreate 的主线程上同步读的。
    @Volatile private var map: Map<String, RgEntry> = emptyMap()

    init {
        scope.launch { ensureLoaded() }
    }

    /** 后台还没读完就被访问（启动瞬间的库重建等）时，在调用线程同步补读一次。 */
    private fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(lock) {
            if (loaded.get()) return
            map = load()
            loaded.set(true)
        }
    }

    private fun load(): Map<String, RgEntry> = runCatching {
        if (!file.exists()) emptyMap()
        else gson.fromJson<Map<String, RgEntry>>(file.readText(), object : TypeToken<Map<String, RgEntry>>() {}.type) ?: emptyMap()
    }.getOrDefault(emptyMap())

    private fun persist() = runCatching { file.writeText(gson.toJson(map)) }

    fun get(path: String): RgEntry? { ensureLoaded(); return map[path] }

    fun lufsFor(path: String): Float? { ensureLoaded(); return map[path]?.lufs }

    fun avgLufs(): Float? {
        ensureLoaded()
        val vs = map.values.mapNotNull { it.lufs }
        if (vs.isEmpty()) return null
        return vs.average().toFloat()
    }

    fun gainsFor(path: String): Pair<Float, Float>? {
        ensureLoaded()
        return map[path]?.takeIf { it.track != 0f || it.album != 0f }?.let { it.track to it.album }
    }

    fun putAll(entries: Map<String, RgEntry>) {
        if (entries.isEmpty()) return
        ensureLoaded()
        synchronized(lock) {
            map = map + entries
            persist()
        }
    }

    val size: Int get() { ensureLoaded(); return map.size }

    fun clear() {
        ensureLoaded()
        synchronized(lock) { map = emptyMap(); persist() }
    }
}
