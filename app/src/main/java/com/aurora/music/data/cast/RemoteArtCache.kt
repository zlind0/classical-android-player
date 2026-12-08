package com.aurora.music.data.cast

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 远程资料库封面缓存：艺人/专辑/图书/有声书封面统一按逻辑 key 落盘。
 *
 * 缓存键是 `deviceId + 资源类型 + key`，不是完整 URL：局域网与公网中继只是同一台设备的
 * 两个端点，切换传输方式后同一个封面依然命中同一份文件，不必重新下载。
 * 下载地址仍由调用方按当前端点拼出来。
 *
 * 存到 filesDir/remote_library/art/<device>/<sha1(deviceId|key)>.img，设备连续 7 天
 * 没有成功连接时由 [RemoteLibraryManager] 调 [clearDevice] 一起删掉。
 */
object RemoteArtCache {

    @Volatile
    var enabled: Boolean = false
        private set

    @Synchronized
    fun setEnabled(context: Context, value: Boolean) {
        enabled = value
        if (!value) clearAll(context)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun root(context: Context): File =
        File(context.applicationContext.filesDir, "remote_library/art")

    // deviceId/key → sha1 文件名。toLibrary 每次重建都会对同一批封面重复算哈希，
    // 缓存后省掉 MessageDigest + 十六进制格式化。
    private val hashCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val deviceDirCache = java.util.concurrent.ConcurrentHashMap<String, File>()

    private fun deviceDir(context: Context, deviceId: String): File {
        val base = root(context)
        val key = "${base.absolutePath}|$deviceId"
        return deviceDirCache.getOrPut(key) {
            File(base, sha1(deviceId))
        }
    }

    private fun fileFor(context: Context, deviceId: String, key: String): File {
        val cacheKey = "$deviceId|$key"
        // 上限保护：超大远端库也不至于把哈希表撑爆，超了就整体重建。
        if (hashCache.size > 20_000) hashCache.clear()
        val name = hashCache.getOrPut(cacheKey) { sha1(cacheKey) }
        return File(deviceDir(context, deviceId), "$name.img")
    }

    /** 已缓存返回 file://，否则原 URL（在线时由 Coil 先显示，随后被后台下载替换）。 */
    fun cachedOrRemote(context: Context, deviceId: String, key: String, url: String): String {
        if (url.isBlank() || !enabled) return url
        val f = fileFor(context, deviceId, key)
        return if (f.isFile && f.length() > 0) Uri.fromFile(f).toString() else url
    }

    fun isCached(context: Context, deviceId: String, key: String): Boolean {
        val f = fileFor(context, deviceId, key)
        return f.isFile && f.length() > 0
    }

    /**
     * [entries] 是 逻辑 key → 当前端点 URL；已缓存的 key 直接跳过。
     * 返回失败条数；调用方可以据此在下一轮补拉。
     */
    suspend fun prefetch(context: Context, deviceId: String, entries: Collection<Pair<String, String>>): Int {
        val ctx = context.applicationContext
        var failed = 0
        entries.asSequence()
            .filter { (_, url) -> url.startsWith("http://") || url.startsWith("https://") }
            .distinctBy { it.first }
            .forEach { (key, url) ->
                // 端点切换时旧任务会被取消：别继续给旧端点发请求。
                kotlin.coroutines.coroutineContext.ensureActive()
                val dest = fileFor(ctx, deviceId, key)
                if (dest.isFile && dest.length() > 0) return@forEach
                val tmp = synchronized(this) {
                    if (!enabled) return failed
                    runCatching {
                        dest.parentFile?.mkdirs()
                        File.createTempFile(dest.name, ".part", dest.parentFile)
                    }.getOrNull()
                }
                if (tmp == null) {
                    failed++
                    return@forEach
                }
                try {
                    val ok = runCatching {
                        val req = Request.Builder().url(url).get().build()
                        client.newCall(req).execute().use { response ->
                            if (!response.isSuccessful) return@use false
                            val body = response.body ?: return@use false
                            tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                            true
                        }
                    }.getOrDefault(false)
                    val jobContext = kotlin.coroutines.coroutineContext
                    synchronized(this) {
                        jobContext.ensureActive()
                        if (enabled && (!ok || tmp.length() == 0L || !tmp.renameTo(dest))) failed++
                    }
                } finally {
                    tmp.delete()
                }
            }
        return failed
    }

    fun clearDevice(context: Context, deviceId: String) {
        runCatching { deviceDir(context, deviceId).deleteRecursively() }
    }

    fun deviceBytes(context: Context, deviceId: String): Long = runCatching {
        val dir = File(root(context), sha1(deviceId))
        if (!dir.isDirectory) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    fun clearAll(context: Context) {
        runCatching { root(context).deleteRecursively() }
    }

    private fun sha1(s: String): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xff
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0f]
        }
        String(out)
    }.getOrDefault(s.hashCode().toString())
}
