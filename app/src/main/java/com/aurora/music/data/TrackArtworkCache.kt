package com.aurora.music.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.aurora.music.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 本文件封面解析：播放时必须显示“这一文件”的内嵌图，而不是
 * MediaStore 专辑级 albumart（同专辑所有曲目共用一张，多为专辑里
 * 其他文件的图）或专辑列表里随机挑出来的那张总封面。
 *
 * 优先级：文件内嵌图 > Song.artworkUrl(albumart) > 同目录 cover 文件 > 空。
 *
 * 去重（内容寻址）：内嵌图按图片字节 MD5 只存一份
 * （filesDir/track_art/c/<md5>.jpg），多首歌共用一张图时只占一份空间。
 * 歌→图的映射存在歌曲数据库行内（artMd5），这里只管内容文件 + 内存。
 */
object TrackArtworkCache {

    private val mem = ConcurrentHashMap<String, String>()
    // artMd5 → file:// URI。启动重建曲库时同一张封面会被几千首歌反复查，
    // 缓存后不必每首都走一遍 Uri.fromFile 的路径编码。
    private val uriByMd5 = ConcurrentHashMap<String, String>()
    private val MD5_RE = Regex("[0-9a-f]{32}")

    private fun contentDir(context: Context) = File(context.filesDir, "track_art/c")

    private fun contentFile(context: Context, md5: String): File {
        val target = File(contentDir(context), "$md5.jpg")
        if (!target.isFile) {
            val legacy = File(context.cacheDir, "track_art/c/$md5.jpg")
            if (legacy.isFile && legacy.length() > 0) {
                runCatching {
                    target.parentFile?.mkdirs()
                    if (!legacy.renameTo(target) && !target.isFile) {
                        if (writeValidated(target, legacy.readBytes())) legacy.delete()
                    }
                }
                if (!target.isFile && legacy.isFile) return legacy
            }
        }
        return target
    }

    fun migrateEmbeddedArtwork(context: Context) {
        File(context.cacheDir, "track_art/c").listFiles()?.forEach { file ->
            val md5 = file.nameWithoutExtension
            if (file.extension == "jpg" && md5.matches(MD5_RE)) contentFile(context, md5)
        }
    }

    fun contentUriIfValid(context: Context, md5: String): String? {
        if (!md5.matches(MD5_RE)) return null
        val f = contentFile(context, md5)
        return if (f.isFile && f.length() > 0) Uri.fromFile(f).toString() else null
    }

    fun embeddedMd5(context: Context, artworkUrl: String): String? {
        val path = Uri.parse(artworkUrl).takeIf { it.scheme == "file" }?.path ?: return null
        val file = File(path)
        if (file.parentFile != contentDir(context) && file.parentFile != File(context.cacheDir, "track_art/c")) {
            return null
        }
        return file.nameWithoutExtension.takeIf { file.extension == "jpg" && it.matches(MD5_RE) }
    }

    private fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        val hex = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xff
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0f]
        }
        return String(out)
    }

    /** 内存命中才返回（同步快查，无 IO 阻塞）；未命中返回 ""，调用方用 song.artworkUrl。 */
    fun cachedSync(context: Context, song: Song): String {
        if (song.trackArtworkUrl.isNotBlank()) return song.trackArtworkUrl
        if (song.id.isBlank()) return song.artworkUrl
        mem[song.id]?.let { return it }
        return ""
    }

    suspend fun resolve(context: Context, song: Song): String = withContext(Dispatchers.IO) {
        if (song.trackArtworkUrl.isNotBlank()) return@withContext song.trackArtworkUrl
        if (song.id.isBlank()) return@withContext song.artworkUrl
        mem[song.id]?.let { return@withContext it }
        // 局域网远程曲目：内嵌图已经在发送端由 /media/songart 提供，不要在接收端
        // 用 MediaMetadataRetriever 把整首歌再拉一遍。
        if (song.path.isBlank() && com.aurora.music.data.cast.RemoteUrls.isRemoteStream(song.streamUrl)) {
            return@withContext song.artworkUrl
        }
        // 本文件的内嵌图（按需抽一次，进内容文件 + 内存；DB 行的 artMd5 由扫描/改标签时写入）
        if (extractEmbedded(context, song)) {
            mem[song.id]?.let { return@withContext it }
        }
        //  fallback：专辑级 art / 目录封面（列表用的那张）/ 目录里随机一张图片
        val fallback = song.artworkUrl.ifBlank {
            folderCover(song).ifBlank { randomFolderImage(song) }
        }
        return@withContext fallback
    }

    /** 行内 artMd5 → 内容文件 URI（不预检存在，供展示层直接用；缺失由默认图兜底）。 */
    fun contentUri(context: Context, artMd5: String): String {
        if (!artMd5.matches(MD5_RE)) return ""
        uriByMd5[artMd5]?.let { return it }
        val uri = runCatching { Uri.fromFile(contentFile(context, artMd5)).toString() }.getOrDefault("")
        if (uri.isNotEmpty() && !uri.startsWith(Uri.fromFile(context.cacheDir).toString() + "/")) {
            uriByMd5[artMd5] = uri
        }
        return uri
    }

    /**
     * 存内嵌图字节进缓存（扫描/改标签时调用，已知 bytes 非空）。
     * 按图片 MD5 去重：相同图片只落盘一次，多首歌共享。
     * 返回图片 md5（"" = 无效），调用方随歌曲行一起入库。IO 线程调用。
     */
    fun saveEmbedded(context: Context, songId: String, bytes: ByteArray): String {
        if (songId.isBlank() || bytes.isEmpty()) return ""
        val md5 = runCatching { md5Hex(bytes) }.getOrNull() ?: return ""
        val content = contentFile(context, md5)
        if (!(content.isFile && content.length() > 0)) {
            if (!writeValidated(content, bytes) && !(content.isFile && content.length() > 0)) {
                // 并发写入时别人可能刚好先落盘，再确认一次，避免误判失败
                return ""
            }
        } else {
            runCatching { content.setLastModified(System.currentTimeMillis()) }
        }
        val uri = Uri.fromFile(content).toString()
        mem[songId] = uri
        return md5
    }

    private fun writeValidated(out: File, bytes: ByteArray): Boolean {
        return runCatching {
            out.parentFile?.mkdirs()
            val tmp = File.createTempFile(out.name, ".tmp", out.parentFile)
            try {
                tmp.writeBytes(bytes)
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(tmp.absolutePath, opts)
                opts.outWidth > 0 && opts.outHeight > 0 &&
                    (tmp.renameTo(out) || (out.isFile && out.length() > 0))
            } finally {
                tmp.delete()
            }
        }.getOrDefault(false)
    }

    private fun extractEmbedded(context: Context, song: Song): Boolean {
        val bytes = readEmbeddedBytes(context, song) ?: return false
        if (bytes.isEmpty()) return false
        return saveEmbedded(context, song.id, bytes).isNotBlank()
    }

    private fun readEmbeddedBytes(context: Context, song: Song): ByteArray? {
        val mmr = MediaMetadataRetriever()
        return try {
            var set = false
            // 优先直读文件路径：最准且不需要 ContentResolver 权限（缺失抛异常走兜底，不预检 exists）
            val p = song.path
            if (p.isNotBlank()) {
                set = runCatching { mmr.setDataSource(p); true }.getOrDefault(false)
            }
            if (!set && song.streamUrl.isNotBlank()) {
                val u = runCatching { Uri.parse(song.streamUrl) }.getOrNull()
                if (u != null) {
                    set = when (u.scheme?.lowercase()) {
                        "file" -> runCatching {
                            mmr.setDataSource(u.path ?: song.streamUrl); true
                        }.getOrDefault(false)
                        "content" -> runCatching {
                            mmr.setDataSource(context, u); true
                        }.getOrDefault(false)
                        else -> runCatching {
                            mmr.setDataSource(song.streamUrl); true
                        }.getOrDefault(false)
                    }
                } else {
                    set = runCatching { mmr.setDataSource(song.streamUrl); true }.getOrDefault(false)
                }
            }
            if (!set) return null
            runCatching { mmr.embeddedPicture }.getOrNull()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun folderCover(song: Song): String {
        val p = song.path
        if (p.isBlank()) return ""
        val dir = runCatching { File(p).parentFile }.getOrNull() ?: return ""
        for (name in arrayOf("cover.jpg", "cover.jpeg", "folder.jpg", "cover.png", "folder.png", "front.jpg")) {
            val c = File(dir, name)
            if (runCatching { c.isFile && c.canRead() }.getOrDefault(false)) {
                return runCatching { Uri.fromFile(c).toString() }.getOrDefault("")
            }
        }
        return ""
    }

    /**
     * 没有内嵌图、也没有专辑图/标准封面名时：从歌曲所在文件夹里随机挑一张图片当封面。
     * 每个文件夹只随机一次（结果缓存，含"没有图片"），否则每次重绘都换一张图。
     * 投屏（/art）与正在播放界面都走 [resolve]，所以两边天然一致。
     */
    private fun randomFolderImage(song: Song): String {
        val p = song.path
        if (p.isBlank()) return ""
        val dir = runCatching { File(p).absoluteFile.parentFile }.getOrNull() ?: return ""
        val key = dir.absolutePath
        folderRandom[key]?.let { return it }
        val picked = runCatching {
            val images = dir.listFiles()?.filter { f ->
                f.isFile && f.canRead() && f.length() in 1..MAX_FOLDER_IMAGE_BYTES &&
                    f.extension.lowercase() in IMAGE_EXTENSIONS
            }.orEmpty()
            if (images.isEmpty()) "" else runCatching { Uri.fromFile(images.random()).toString() }
                .getOrDefault("")
        }.getOrDefault("")
        folderRandom[key] = picked
        return picked
    }

    /** 文件夹随机图缓存：目录绝对路径 → 图片 URI（"" = 该目录没有可用图片）。 */
    private val folderRandom = ConcurrentHashMap<String, String>()

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "avif")

    /** 超过这个大小的文件基本不是封面图；也和投屏 /art 的 12MB 上限保持一致。 */
    private const val MAX_FOLDER_IMAGE_BYTES = 12L * 1024 * 1024

    fun invalidate(songId: String) {
        mem.remove(songId)
    }

    fun invalidateAll() {
        mem.clear()
        folderRandom.clear()
    }
}
