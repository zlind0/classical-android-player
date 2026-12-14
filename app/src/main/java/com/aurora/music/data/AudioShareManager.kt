package com.aurora.music.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import com.aurora.music.data.cast.RemoteAudiobookEntry
import com.aurora.music.data.cast.RemoteDownloadManager
import com.aurora.music.data.cast.RemoteUrls
import com.aurora.music.model.Song
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AudioShareManager(private val context: Context, private val downloads: RemoteDownloadManager) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cache = File(context.cacheDir, "audio_share")
    private val authority = "${context.packageName}.fileprovider"

    private data class Source(val url: String, val name: String)

    fun share(song: Song) {
        val name = song.path.substringAfterLast('/').substringAfterLast('\\')
            .takeIf { '.' in it } ?: listOf(song.title, song.suffix).filter { it.isNotBlank() }.joinToString(".")
        send(listOf(Source(song.streamUrl.ifBlank { song.path }, name)))
    }

    fun share(paths: List<String>) = send(paths.map { Source(it, File(it).name) })

    fun share(book: RemoteAudiobookEntry, index: Int? = null) {
        val chapters = if (index == null) book.chapters else listOfNotNull(book.chapters.getOrNull(index))
        send(chapters.distinctBy { it.path }.map { chapter ->
            val url = downloads.localChapterPath(book.deviceId, chapter.path)
                ?: RemoteUrls.audiobook(book.deviceId, chapter.path)
            Source(url, chapter.path.substringAfterLast('/').substringAfterLast('\\'))
        })
    }

    private fun send(files: List<Source>) {
        scope.launch {
            Toast.makeText(context, "正在准备分享…", Toast.LENGTH_SHORT).show()
            val dir = File(cache, UUID.randomUUID().toString())
            runCatching {
                val uris = withContext(Dispatchers.IO) {
                    val cutoff = System.currentTimeMillis() - 86_400_000L
                    cache.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
                    require(files.isNotEmpty())
                    ArrayList(files.distinctBy { it.url }.mapIndexed { index, source ->
                        prepare(source, File(dir, index.toString()))
                    })
                }
                val multiple = uris.size > 1
                val send = Intent(if (multiple) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
                    type = if (multiple) "audio/*" else MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(files.first().name.substringAfterLast('.', "").lowercase())
                        ?.takeIf { it.startsWith("audio/") } ?: "audio/*"
                    if (multiple) putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    else putExtra(Intent.EXTRA_STREAM, uris.first())
                    clipData = ClipData.newRawUri(files.first().name, uris.first()).apply {
                        for (i in 1 until uris.size) addItem(ClipData.Item(uris[i]))
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, "分享音频").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                withContext(Dispatchers.IO) { dir.deleteRecursively() }
                Toast.makeText(context, "无法分享，请检查源文件、网络和可用空间", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun prepare(source: Source, dir: File): Uri {
        val uri = Uri.parse(source.url)
        val local = when (uri.scheme) {
            "file" -> File(requireNotNull(uri.path))
            null -> File(source.url)
            else -> null
        }
        if (local != null) {
            require(local.isFile && local.canRead() && local.length() > 0)
            try {
                return FileProvider.getUriForFile(context, authority, local, source.name)
            } catch (_: IllegalArgumentException) {
                // Secondary storage and private downloads may be outside the provider roots.
            }
        }
        check(dir.mkdirs())
        val name = source.name.replace('/', '_').replace('\\', '_').trim('.').ifBlank { "audio" }
        val copy = File(dir, name)
        when {
            local != null -> local.copyTo(copy)
            uri.scheme == "content" -> requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                copy.outputStream().use { input.copyTo(it) }
            }
            else -> check(downloads.fetchForShare(source.url, copy))
        }
        check(copy.length() > 0)
        return FileProvider.getUriForFile(context, authority, copy)
    }
}
