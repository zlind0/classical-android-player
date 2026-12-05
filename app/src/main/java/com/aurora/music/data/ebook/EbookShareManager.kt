package com.aurora.music.data.ebook

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.aurora.music.data.cast.RemoteDownloadManager
import com.aurora.music.data.cast.RemoteEbookEntry
import com.aurora.music.data.cast.RemoteLibraryManager
import com.aurora.music.data.ebook.archive.ArchiveCoverTranscoder
import com.aurora.music.data.ebook.archive.EbookArchiveManager
import com.aurora.music.data.ebook.archive.archiveBookHash
import com.aurora.music.data.ebook.archive.isArchiveBookPath
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 统一电子书分享：本地原文件 / 离线压缩书合成 EPUB / 云端书先落盘再分享。
 * 分享缓存放在 cacheDir/ebook_share，惰性清理超过 24 小时的旧文件。
 */
class EbookShareManager(
    context: Context,
    private val ebookStore: EbookStore,
    private val archives: EbookArchiveManager,
    private val remoteLibrary: RemoteLibraryManager,
    private val remoteDownloads: RemoteDownloadManager,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val shareDir: File get() = File(appContext.cacheDir, "ebook_share").apply { mkdirs() }

    /** 异步分享；[onResult] 在主线程回调错误信息（null = 已成功拉起分享面板）。 */
    fun share(path: String, remoteEntry: RemoteEbookEntry? = null, onResult: (String?) -> Unit = {}) {
        scope.launch {
            cleanupOld()
            val file = runCatching { materialize(path, remoteEntry) }.getOrNull()
            if (file == null || !file.isFile || file.length() <= 0L) {
                withContext(Dispatchers.Main) {
                    onResult(
                        if (remoteEntry != null) "云端原文件不可用，无法分享"
                        else "原文件不存在，无法分享",
                    )
                }
                return@launch
            }
            val uri = runCatching {
                FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
            }.getOrNull() ?: runCatching {
                // 外置 SD 卡等不在 external-path 覆盖范围的卷：复制到分享缓存再发。
                val copy = File(shareDir, uniqueName(file.name))
                file.copyTo(copy, overwrite = true)
                FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", copy)
            }.getOrNull()
            if (uri == null) {
                withContext(Dispatchers.Main) { onResult("无法生成分享文件") }
                return@launch
            }
            withContext(Dispatchers.Main) {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeOf(file.name)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(appContext.contentResolver, file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(intent, "分享电子书").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { appContext.startActivity(chooser) }
                    .onFailure { onResult("没有可用的分享应用") }
                    .onSuccess { onResult(null) }
            }
        }
    }

    private suspend fun materialize(path: String, remoteEntry: RemoteEbookEntry?): File? {
        if (isArchiveBookPath(path)) return synthesizeArchive(path)
        if (remoteEntry != null) return materializeRemote(remoteEntry)
        val local = File(path)
        return if (local.isFile) local else null
    }

    private suspend fun synthesizeArchive(bookPath: String): File? {
        val hash = archiveBookHash(bookPath) ?: return null
        val book = archives.materializeFullBook(bookPath) ?: return null
        val base = safeName(book.title.ifBlank { "book" })
        val out = File(shareDir, "$base-${hash.take(12)}.epub")
        if (out.isFile && out.length() > 0L) return out
        val cover = ArchiveCoverTranscoder.transcode(archives.coverBytesForBook(bookPath))
            ?.let { EpubSynthesizer.Cover(it.bytes, it.extension) }
        val tmp = File(shareDir, "$base-${hash.take(12)}.epub.tmp")
        runCatching { if (tmp.exists()) tmp.delete() }
        return runCatching {
            EpubSynthesizer.synthesize(book, tmp, cover)
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            out
        }.getOrNull()
    }

    private suspend fun materializeRemote(entry: RemoteEbookEntry): File? {
        val cached = remoteDownloads.localEbookPath(entry.deviceId, entry.remotePath)
            ?.let { File(it) }
            ?.takeIf { it.isFile && it.length() > 0L }
        val source = cached ?: remoteLibrary.fetchEbookFile(entry) ?: return null
        if (source.parentFile?.absolutePath == shareDir.absolutePath) return source
        val name = remoteFileName(entry, source)
        val dest = File(shareDir, uniqueName(name))
        return runCatching {
            source.copyTo(dest, overwrite = true)
            dest
        }.getOrNull()
    }

    private fun remoteFileName(entry: RemoteEbookEntry, source: File): String {
        val fromPath = entry.remotePath.substringAfterLast('/').substringAfterLast('\\')
        if (fromPath.contains('.') && isEbookFile(fromPath)) return fromPath
        val ext = source.extension.ifBlank {
            when {
                entry.mime.contains("epub") -> "epub"
                entry.mime.contains("mobi") -> "mobi"
                entry.mime.contains("amazon") -> "azw3"
                else -> "epub"
            }
        }
        val title = safeName(entry.displayTitle.ifBlank { fromPath.ifBlank { "book" } })
        return "$title.$ext"
    }

    private fun uniqueName(name: String): String {
        val clean = safeName(name.substringBeforeLast('.')) +
            "." + name.substringAfterLast('.', "epub").ifBlank { "epub" }
        var candidate = File(shareDir, clean)
        var i = 1
        while (candidate.exists()) {
            candidate = File(
                shareDir,
                clean.substringBeforeLast('.') + " ($i)." + clean.substringAfterLast('.'),
            )
            i++
        }
        return candidate.name
    }

    private fun safeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        return base.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
            .trim()
            .trim('.')
            .ifBlank { "book" }
            .take(80)
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "epub" -> "application/epub+zip"
        "mobi" -> "application/x-mobipocket-ebook"
        "azw" -> "application/vnd.amazon.ebook"
        "azw3" -> "application/vnd.amazon.mobi8-ebook"
        else -> "application/octet-stream"
    }

    private fun cleanupOld() {
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        runCatching {
            shareDir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) f.delete()
            }
        }
    }
}
