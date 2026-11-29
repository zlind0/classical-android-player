package com.aurora.music.data

import android.content.Context
import com.aurora.music.data.remote.ArtistInfo
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// bumping VERSION invalidates the cache so a schema change can't read back half-null gson missing-key trap
class ArtistInfoStore(context: Context, private val clock: () -> Long = { System.currentTimeMillis() }) {
    private val file = File(context.filesDir, "artist_info.json")
    private val gson = Gson()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = AtomicBoolean(false)

    private class Entry(val info: ArtistInfo = ArtistInfo(), val fetchedAtMs: Long = 0)
    private class Persisted(val version: Int = 0, val entries: MutableMap<String, Entry> = mutableMapOf())

    // 启动时后台解析艺人资料缓存，不占 Application.onCreate 主线程。
    @Volatile private var data: Persisted = Persisted(VERSION)

    init {
        scope.launch { ensureLoaded() }
    }

    /** 后台还没读完就被访问时，在调用线程同步补读一次。 */
    private fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(lock) {
            if (loaded.get()) return
            data = load()
            loaded.set(true)
        }
    }

    private fun load(): Persisted = runCatching {
        if (!file.exists()) return@runCatching Persisted(VERSION)
        val type = object : TypeToken<Persisted>() {}.type
        val p = gson.fromJson<Persisted>(file.readText(), type) ?: Persisted(VERSION)
        if (p.version != VERSION) Persisted(VERSION) else p
    }.getOrDefault(Persisted(VERSION))

    private fun key(name: String) = name.trim().lowercase()

    fun get(name: String): ArtistInfo? = synchronized(lock) {
        ensureLoaded()
        val e = data.entries[key(name)] ?: return null
        val ttl = if (e.info.found) FRESH_MS else MISS_MS
        if (clock() - e.fetchedAtMs > ttl) null else e.info
    }

    fun put(name: String, info: ArtistInfo) {
        synchronized(lock) {
            ensureLoaded()
            data.entries[key(name)] = Entry(info, clock())
            runCatching { file.writeText(gson.toJson(data)) }
        }
    }

    private companion object {
        const val VERSION = 1
        const val FRESH_MS = 30L * 24 * 60 * 60 * 1000
        const val MISS_MS = 3L * 24 * 60 * 60 * 1000
    }
}
