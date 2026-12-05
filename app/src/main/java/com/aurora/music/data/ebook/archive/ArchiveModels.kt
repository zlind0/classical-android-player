package com.aurora.music.data.ebook.archive

import android.net.Uri
import com.aurora.music.data.ebook.EbookBlock

const val ARCHIVE_BOOK_PREFIX = "archive://"
const val ARCHIVE_COVER_PREFIX = "archive-cover://"
const val EBOOK_ARCHIVE_ROOT_ID = -2L
const val ARCHIVE_SOURCE_LOCAL = "LOCAL_FILE"
const val ARCHIVE_SOURCE_LAN = "LAN_DOWNLOAD"

fun isArchiveBookPath(path: String): Boolean = path.startsWith(ARCHIVE_BOOK_PREFIX)

fun archiveBookHash(path: String): String? =
    if (path.startsWith(ARCHIVE_BOOK_PREFIX)) {
        path.removePrefix(ARCHIVE_BOOK_PREFIX).lowercase().takeIf { it.length == 64 }
    } else {
        null
    }

fun archiveBookPath(contentHashHex: String): String =
    "$ARCHIVE_BOOK_PREFIX${contentHashHex.lowercase()}"

fun archiveCoverUri(shardId: String, coverHashHex: String): String =
    if (coverHashHex.isBlank()) "" else "${ARCHIVE_COVER_PREFIX}cover/${Uri.encode(shardId)}/$coverHashHex"

fun isArchiveFile(name: String): Boolean = name.lowercase().endsWith(".podbooks.db")

fun ByteArray.toHexLower(): String {
    val hex = CharArray(size * 2)
    val digits = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        hex[i * 2] = digits[v ushr 4]
        hex[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(hex)
}

fun hexToBytes(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(hex[i * 2], 16)
        val lo = Character.digit(hex[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

data class ArchiveShardMeta(
    val id: String,
    val groupId: String,
    val libraryName: String,
    val shardIndex: Int,
    val shardTotal: Int,
    val bookCount: Int,
    val readableBooks: Int,
    val sizeBytes: Long,
    val sha256: String,
    val builtAt: Long,
    val codec: String,
    val filePath: String,
    val sourceType: String,
    val deviceId: String,
    val enabled: Boolean = true,
)

data class ArchiveLibraryGroup(
    val groupId: String,
    val libraryName: String,
    val shards: List<ArchiveShardMeta>,
    val totalBooks: Int,
    val totalReadableBooks: Int,
    val totalSizeBytes: Long,
    val sourceType: String,
    val deviceId: String,
)

data class ArchiveBookSummary(
    val bookId: Long,
    val shardId: String,
    val contentHashHex: String,
    val title: String,
    val author: String,
    val format: String,
    val relPath: String,
    val dirPath: String,
    val coverHashHex: String,
    val chapterCount: Int,
    val readableChapters: Int,
    val totalChars: Int,
) {
    val bookPath: String get() = archiveBookPath(contentHashHex)
    val coverUri: String get() = archiveCoverUri(shardId, coverHashHex)
}

data class ArchiveSubDir(
    val dirPath: String,
    val name: String,
    val bookCount: Int,
)

/** 已软删除的压缩书库子目录（用于设置页还原）。 */
data class ArchiveDeletedDir(
    val groupId: String,
    val dirPath: String,
    val deletedAt: Long,
)

data class ArchiveDirListing(
    val dirs: List<ArchiveSubDir>,
    val books: List<ArchiveBookSummary>,
)

data class ArchiveRandomCandidate(
    val book: ArchiveBookSummary,
    val chapterCount: Int,
    val chapterTitles: List<String>,
    val chapterIdx: Int,
    val chapterTitle: String,
    val blocks: List<EbookBlock>,
    val blockIdx: Int,
    val charOffset: Int,
)
