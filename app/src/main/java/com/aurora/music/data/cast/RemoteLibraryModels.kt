package com.aurora.music.data.cast

import android.net.Uri
import com.aurora.music.model.Song
import java.io.File

// 局域网资料库协议（v1）：
// - 发现沿用 _aurora-cast._tcp / UDP 47823，拿到 host/port 后拉 /library/all；
// - 数据只读，媒体文件全部走 /media/*，支持 Range（音乐/有声书）与整文件下载（电子书）。
// - 所有 id/path 都用 URL 参数传，避免中文/空格在 HTTP 头里出问题。

/** 音乐曲目（最小元信息；专辑/艺人由客户端从曲目聚合，保证顺序稳定）。 */
data class RemoteTrackWire(
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumId: String = "",
    val artistId: String = "",
    val durationSec: Int = 0,
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    val hasArt: Boolean = false,
    /** 发送端该曲目所在库开启了“曲名合成”时才合并。 */
    val mergeTitles: Boolean = true,
    /** 仅用于与本地完全一致的专辑内排序（FILE 栈按路径）。 */
    val path: String = "",
    /** 合并文件/CUE 章节的区间毫秒（endMs = 0 表示播到文件末尾）。 */
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    /** 同文件多章共享的物理媒体 id；为空时回退使用 [id]。 */
    val mediaId: String = "",
    val artMd5: String? = null,
    val artKey: String? = null,
) {
    val mediaKey: String get() = mediaId.ifBlank { id }
}

/** 桌面端构建的分片离线压缩电子书包（`.podbooks.db`）元数据。 */
data class RemoteEbookArchiveWire(
    val id: String = "",
    val groupId: String = "",
    val shardIndex: Int = 1,
    val shardTotal: Int = 1,
    val fileName: String = "",
    val bookCount: Int = 0,
    val readableBooks: Int = 0,
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    val builtAt: Long = 0L,
)

/** 电子书顶层目录：默认书架 + 各扫描根；远程端按它还原本地“书库→目录→书”的层级。 */
data class RemoteEbookRootWire(
    val key: String = "",
    val rootPath: String = "",
    val displayName: String = "",
    val shelf: Boolean = false,
    val bookCount: Int = 0,
    /** 发送端在该书库启用了快速扫描（随机取书），客户端进入后默认随机展示。 */
    val fastScan: Boolean = false,
    val archives: List<RemoteEbookArchiveWire> = emptyList(),
)

/** `GET /library/ebook/scan` 的按需解析结果；只有快速扫描书库会调用。 */
data class RemoteEbookDetail(
    val path: String = "",
    val title: String = "",
    val author: String = "",
    val size: Long = 0L,
    val rootKey: String = "",
    val hasCover: Boolean = false,
)

/** `POST /library/ebook/scan` 的批量按需解析响应。 */
data class RemoteEbookScanResponse(
    val books: List<RemoteEbookDetail> = emptyList(),
)

/** `GET /library/ebook/random` 与 `/library/ebook/search` 的响应。 */
data class RemoteEbookListResponse(
    val books: List<RemoteEbookWire> = emptyList(),
)

// ---- 随机阅读 feed 协议（desktop-app /library/ebook/feed/*） ----

data class FeedResumeWire(
    val path: String = "",
    val chapter: Int = 0,
    val block: Int = 0,
    val char: Int = 0,
)

data class FeedBlockWire(
    val text: String = "",
    val level: Int = 0,
)

data class FeedChapterWire(
    val title: String = "",
    val blocks: List<FeedBlockWire> = emptyList(),
)

data class FeedBookWire(
    val path: String = "",
    val title: String = "",
    val author: String = "",
    val chapterCount: Int = 0,
    val chapterTitles: List<String> = emptyList(),
    val chapterIndex: Int = 0,
    val chapterTitle: String = "",
    val blockIndex: Int = 0,
    val charOffset: Int = 0,
    val chapter: FeedChapterWire = FeedChapterWire(),
    val images: List<String> = emptyList(),
)

data class FeedSnapshotWire(
    val sessionId: String = "",
    val index: Int = 0,
    val books: List<FeedBookWire> = emptyList(),
)

data class FeedChapterResponseWire(
    val path: String = "",
    val chapterIndex: Int = 0,
    val chapter: FeedChapterWire = FeedChapterWire(),
)

/** 客户端为某个远程随机书库保存的当前随机结果；未点“重新随机”前保持不变。 */data class RemoteEbookRandomState(
    val deviceId: String = "",
    val rootKey: String = "",
    val paths: List<String> = emptyList(),
    val count: Int = 20,
    val updatedAt: Long = 0L,
) {
    val key: String get() = "$deviceId|$rootKey"
}

/** “历史随机”里的一批旧结果。 */
data class RemoteEbookRandomHistory(
    val deviceId: String = "",
    val rootKey: String = "",
    val paths: List<String> = emptyList(),
    val count: Int = 20,
    val createdAt: Long = 0L,
)

/** 随机书库自己的最近阅读，不进入电子书 Tab 的全局最近阅读。 */
data class RemoteEbookRandomRecent(
    val deviceId: String = "",
    val rootKey: String = "",
    val path: String = "",
    val lastReadAt: Long = 0L,
) {
    val key: String get() = "$deviceId|$rootKey|$path"
}

data class RemoteEbookWire(
    val path: String = "",
    val title: String = "",
    val author: String = "",
    val size: Long = 0L,
    val hasCover: Boolean = false,
    /** 发送端是否已经解析过这本书；false = 快速扫描占位，需要按需解析。 */
    val metaScanned: Boolean = false,
    val rootKey: String = "",
    /** 中继 stat 的 mime；只有 `#id` 伪路径时用于选择解析器后缀。 */
    val mime: String = "",
    /** 中继只有 file id、没有路径/书名时的降级条目：按 id 显示，可用 `#id` 伪路径打开。 */
    val idOnly: Boolean = false,
)

data class RemoteChapterWire(
    val path: String = "",
    val title: String = "",
    val trackNumber: Int = 0,
    val durationSec: Int = 0,
    val size: Long = 0L,
    /** m4b 内嵌章节：文件内起点毫秒（普通文件为 0）。 */
    val startMs: Long = 0L,
    /** m4b 内嵌章节：文件内终点毫秒（0 = 播到文件末尾）。 */
    val endMs: Long = 0L,
)

data class RemoteAudiobookWire(
    val id: String = "",
    val title: String = "",
    val hasCover: Boolean = false,
    val chapters: List<RemoteChapterWire> = emptyList(),
)

// ---- 短视频协议（desktop-app /library/video/*） ----

/** 一个短视频根目录。只有它进 `/library/all` 快照，文件列表/随机批次都走实时接口。 */
data class RemoteVideoRootWire(
    val key: String = "",
    val rootPath: String = "",
    val displayName: String = "",
    val videoCount: Long = 0L,
)

/** 一个视频文件。服务端只按扩展名收录，时长/分辨率由本地播放器读。 */
data class RemoteVideoWire(
    val path: String = "",
    val relPath: String = "",
    val dirPath: String = "",
    val name: String = "",
    val title: String = "",
    val size: Long = 0L,
    val mtime: Long = 0L,
) {
    val displayTitle: String get() = title.ifBlank { name.substringBeforeLast('.') }
}

/** 文件浏览器里的一个子目录。 */
data class RemoteVideoDirWire(
    val path: String = "",
    val name: String = "",
    val videoCount: Long = 0L,
    val subdirCount: Long = 0L,
    val deepCount: Long = 0L,
)

/** `GET /library/video/list` 的响应。 */
data class RemoteVideoListingWire(
    val path: String = "",
    val dirs: List<RemoteVideoDirWire> = emptyList(),
    val videos: List<RemoteVideoWire> = emptyList(),
)

/** `GET /library/video/random` 的响应。 */
data class RemoteVideoBatchWire(
    val videos: List<RemoteVideoWire> = emptyList(),
)

/** 一台设备的完整资料库快照（磁盘也缓存这一份）。 */
data class RemoteLibraryWire(
    val deviceId: String = "",
    val deviceName: String = "",
    val generatedAt: Long = 0L,
    /** 库内容变化时才更新的时间戳；客户端据此跳过启动时的全量 meta 传输。 */
    val libraryUpdatedAt: Long = 0L,
    /** 发送端当前音乐栈是 FILE（按路径排序）还是 MEDIA（按碟号/曲号）。 */
    val musicPathOrder: Boolean = false,
    val music: List<RemoteTrackWire> = emptyList(),
    val ebookRoots: List<RemoteEbookRootWire> = emptyList(),
    val ebooks: List<RemoteEbookWire> = emptyList(),
    val audiobooks: List<RemoteAudiobookWire> = emptyList(),
    val videoRoots: List<RemoteVideoRootWire> = emptyList(),
)

// ---- 客户端可用模型 ----

data class RemoteArtistGroup(
    val name: String,
    val songs: List<Song>,
    val imageUrl: String = "",
)

data class RemoteAlbumGroup(
    val id: String,
    val title: String,
    val artist: String,
    val artworkUrl: String,
    val songs: List<Song>,
    val mergeTitles: Boolean = true,
)

/** 一台远程设备在 UI 里的一份只读资料库。songs 已转成可直接播放的 [Song]。 */
data class RemoteDeviceLibrary(
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val port: Int,
    val online: Boolean,
    val fetchedAt: Long,
    val songs: List<Song> = emptyList(),
    val artists: List<RemoteArtistGroup> = emptyList(),
    val albums: List<RemoteAlbumGroup> = emptyList(),
    val ebookRoots: List<RemoteEbookRootWire> = emptyList(),
    val ebooks: List<RemoteEbookWire> = emptyList(),
    val audiobooks: List<RemoteAudiobookWire> = emptyList(),
    val videoRoots: List<RemoteVideoRootWire> = emptyList(),
    /** 这台设备是否有用户显式下载的条目；离线时也要保留在 UI 里。 */
    val hasDownloads: Boolean = false,
    /** 最近一次同步是否经过公网中继（本机回环代理），而不是局域网直连。 */
    val relay: Boolean = false,
    /**
     * 中继可达但 NAS 离线：列表已裁剪为“中继完整缓存 + 本地下载”，
     * 实时接口（随机阅读/视频/搜索）不可用。
     */
    val cacheOnly: Boolean = false,
) {
    val baseUrl: String get() = "http://$host:$port"
    val hasMusic: Boolean get() = songs.isNotEmpty()

    /** 列表标题后缀：中继可达但 NAS 离线时提示只显示云端缓存。 */
    val statusSuffix: String
        get() = when {
            cacheOnly -> "（源设备离线 · 仅缓存）"
            !online -> "（离线）"
            else -> ""
        }
}

data class RemoteEbookEntry(
    val deviceId: String,
    val deviceName: String,
    val remotePath: String,
    val title: String,
    val author: String,
    val coverUrl: String,
    val size: Long,
    val localPath: String = "",
    val lastReadAt: Long = 0L,
    val mime: String = "",
) {
    val key: String get() = "$deviceId|$remotePath"
    val displayTitle: String get() = title.ifBlank { remotePath.substringAfterLast('/').substringBeforeLast('.') }
}

data class RemoteAudiobookEntry(
    val deviceId: String,
    val deviceName: String,
    val bookId: String,
    val title: String,
    val coverUrl: String,
    val chapters: List<RemoteChapterWire>,
    val currentIndex: Int = 0,
    val positionMs: Long = 0L,
    val lastPlayedAt: Long = 0L,
) {
    val key: String get() = "$deviceId|$bookId"
    val displayTitle: String get() = title.ifBlank { bookId.substringAfterLast('/') }
}

/** 服务端给 /media/… 返回的资源：本地文件（支持 Range）、content:// 或内存字节。 */
sealed interface LibraryResource {
    val mime: String

    data class LocalFile(val file: File, override val mime: String) : LibraryResource

    data class ContentUri(val uri: Uri, override val mime: String) : LibraryResource

    data class Bytes(val bytes: ByteArray, override val mime: String) : LibraryResource
}

/** `GET /library/version` 的轻量响应：只带库内容时间戳，不传全量 meta。 */
data class RemoteLibraryVersion(
    val version: Long = 0L,
)

/** 本机 HTTP 服务把 /library/… 与 /media/… 委托给这个 provider。 */
interface RemoteLibraryProvider {
    fun libraryJson(): String

    /** path 形如 "music?id=..." / "ebook?path=..."，由 EbookCastHttpServer 直接转交。 */
    fun serve(out: java.io.OutputStream, headers: Map<String, String>, query: Map<String, String>): Boolean
}

/**
 * 局域网翻译缓存同步的服务端：对端先问 `count` 决定要不要拉全量，再取 `entries`。
 * 只暴露当前目标语言的条目，和设置页「已缓存 N 条」的口径一致。
 */
interface TranslationLibraryProvider {
    /** 返回 null 表示本机此刻不对外提供（同步开关关闭）。 */
    fun translationStatsJson(lang: String): String?

    fun translationEntriesJson(lang: String): String?
}

/**
 * 局域网歌曲介绍缓存同步的服务端。介绍按标题 + 类型存储，不区分目标语言，
 * 所以比译文同步少一个 lang 参数；同样先问条数再决定要不要拉全量。
 */
interface IntroCacheLibraryProvider {
    /** 返回 null 表示本机此刻不对外提供（同步开关关闭）。 */
    fun introStatsJson(): String?

    fun introEntriesJson(): String?
}
