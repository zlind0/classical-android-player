package com.aurora.music.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class SonicStore(context: Context) {
    private val file = File(context.filesDir, "sonic_features.json")
    private val gson = Gson()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = AtomicBoolean(false)

    private class Persisted(
        val version: Int = 0,
        val vectors: MutableMap<String, FloatArray> = mutableMapOf(),
    )

    // 启动时后台解析（全库向量可能很大，以前在 Application.onCreate 主线程上同步读）。
    @Volatile private var data: Persisted = Persisted(SonicFeatures.VERSION)
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    init {
        scope.launch { ensureLoaded() }
    }

    /** 后台还没读完就被访问时，在调用线程同步补读一次。 */
    private fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(lock) {
            if (loaded.get()) return
            data = load()
            _count.value = data.vectors.size
            loaded.set(true)
        }
    }

    private fun load(): Persisted = runCatching {
        if (!file.exists()) return@runCatching Persisted(SonicFeatures.VERSION)
        val type = object : TypeToken<Persisted>() {}.type
        val p = gson.fromJson<Persisted>(file.readText(), type) ?: Persisted(SonicFeatures.VERSION)
        if (p.version != SonicFeatures.VERSION) Persisted(SonicFeatures.VERSION)
        else {
            p.vectors.entries.removeAll { it.value.size != SonicFeatures.DIMS }
            p
        }
    }.getOrDefault(Persisted(SonicFeatures.VERSION))

    fun has(id: String): Boolean { ensureLoaded(); return data.vectors.containsKey(id) }
    fun get(id: String): FloatArray? { ensureLoaded(); return data.vectors[id] }

    fun put(id: String, vec: FloatArray) {
        ensureLoaded()
        synchronized(lock) {
            data.vectors[id] = vec
            persist()
        }
        _count.value = data.vectors.size
    }

    // insert without writing to disk caller must flush
    fun putDeferred(id: String, vec: FloatArray) {
        ensureLoaded()
        synchronized(lock) { data.vectors[id] = vec }
        _count.value = data.vectors.size
    }

    fun flush() = synchronized(lock) { ensureLoaded(); persist() }

    fun snapshot(): Map<String, FloatArray> = synchronized(lock) {
        ensureLoaded()
        HashMap(data.vectors)
    }

    fun retainOnly(ids: Set<String>) {
        ensureLoaded()
        synchronized(lock) {
            val before = data.vectors.size
            data.vectors.keys.retainAll(ids)
            if (data.vectors.size != before) persist()
        }
        _count.value = data.vectors.size
    }

    private fun persist() = runCatching { file.writeText(gson.toJson(data)) }
}
