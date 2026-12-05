package com.aurora.music.data.ebook.archive

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.aurora.music.data.ebook.ArchiveDeletedDirRow
import com.aurora.music.data.ebook.ArchiveFavoriteRow
import com.aurora.music.data.ebook.ArchiveShardRow
import com.aurora.music.data.ebook.EbookChapter
import com.aurora.music.data.ebook.EbookDao
import com.aurora.music.data.ebook.ParsedEbook
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Manages mounted `.podbooks.db` offline compressed ebook archive shards.
 * Shards are grouped strictly by `groupId` (`archive_group_id`) so separate
 * book libraries never mix. All reading and cover decoding run strictly
 * read-only in memory with zero temporary files.
 */
class EbookArchiveManager(
    context: Context,
    private val dao: EbookDao,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val readers = ConcurrentHashMap<String, ArchiveShardReader>()
    private val hashToShard = ConcurrentHashMap<String, String>()
    private val mountLock = Any()

    private val _groups = MutableStateFlow<List<ArchiveLibraryGroup>>(emptyList())
    val groups: StateFlow<List<ArchiveLibraryGroup>> = _groups.asStateFlow()

    /** 已软删除的子目录；文件仍在分片里，可在设置里还原。 */
    private val _deletedDirs = MutableStateFlow<List<ArchiveDeletedDir>>(emptyList())
    val deletedDirs: StateFlow<List<ArchiveDeletedDir>> = _deletedDirs.asStateFlow()

    private val _shards = MutableStateFlow<List<ArchiveShardMeta>>(emptyList())
    val shards: StateFlow<List<ArchiveShardMeta>> = _shards.asStateFlow()

    private val _favorites = MutableStateFlow<Set<String>>(emptySet())
    /** 所有已收藏的压缩书 bookPath（archive://hash），供气泡菜单 O(1) 判定。 */
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    init {
        scope.launch { reloadFromDb() }
    }

    suspend fun reloadFromDb() = withContext(Dispatchers.IO) {
        val rows = dao.allArchiveShards()
        val opened = ArrayList<ArchiveShardMeta>(rows.size)
        synchronized(mountLock) {
            val activeIds = rows.map { it.id }.toSet()
            readers.keys.filter { it !in activeIds }.forEach { oldId ->
                readers.remove(oldId)?.close()
            }
            for (row in rows) {
                val f = File(row.filePath)
                if (!f.isFile) continue
                val existing = readers[row.id]
                val reader = if (existing != null && existing.meta.enabled == row.enabled) {
                    existing
                } else {
                    // enabled 变了（软删除/还原）：必须重建 reader，resolveBook 读的是 meta.enabled。
                    if (existing != null) readers.remove(row.id)?.close()
                    runCatching {
                        ArchiveShardReader(
                            shardId = row.id,
                            filePath = row.filePath,
                            sourceType = row.sourceType,
                            deviceId = row.deviceId,
                            enabled = row.enabled,
                        )
                    }.getOrNull()?.also { readers[row.id] = it }
                }
                if (reader != null) {
                    opened.add(
                        reader.meta.copy(
                            sha256 = row.sha256,
                            sizeBytes = f.length(),
                        ),
                    )
                }
            }
        }
        publish(opened)
        _favorites.value = dao.allArchiveFavorites().map { it.bookPath }.toSet()
        _deletedDirs.value = dao.allArchiveDeletedDirs().map {
            ArchiveDeletedDir(it.groupId, it.dirPath, it.deletedAt)
        }
    }

    private fun publish(list: List<ArchiveShardMeta>) {
        _shards.value = list
        _groups.value = list
            .groupBy { it.groupId }
            .values
            .map { shardList ->
                val sorted = shardList.sortedBy { it.shardIndex }
                val first = sorted.first()
                ArchiveLibraryGroup(
                    groupId = first.groupId,
                    libraryName = first.libraryName,
                    shards = sorted,
                    totalBooks = sorted.sumOf { it.bookCount },
                    totalReadableBooks = sorted.sumOf { it.readableBooks },
                    totalSizeBytes = sorted.sumOf { it.sizeBytes },
                    sourceType = first.sourceType,
                    deviceId = first.deviceId,
                )
            }
            .sortedBy { it.libraryName.lowercase() }
    }

    suspend fun mountLocalFile(filePath: String): ArchiveShardMeta? =
        mountFileInternal(filePath, ARCHIVE_SOURCE_LOCAL, deviceId = "", sha256Hint = "")

    suspend fun mountDownloadedShard(
        filePath: String,
        deviceId: String,
        expectedSha256: String = "",
    ): ArchiveShardMeta? =
        mountFileInternal(filePath, ARCHIVE_SOURCE_LAN, deviceId = deviceId, sha256Hint = expectedSha256)

    /** Imports a SAF content:// URI (used only when the OS hides the real filesystem path). */
    suspend fun mountContentUri(uri: Uri): ArchiveShardMeta? = withContext(Dispatchers.IO) {
        val directPath = resolveFilePathFromUri(uri)
        if (directPath != null && File(directPath).isFile) {
            return@withContext mountLocalFile(directPath)
        }
        val name = queryDisplayName(uri) ?: "library.podbooks.db"
        if (!isArchiveFile(name)) return@withContext null
        val destDir = File(appContext.filesDir, "ebook_archives/imported")
        destDir.mkdirs()
        val tmp = File(destDir, "${name}.part")
        try {
            appContext.contentResolver.openInputStream(uri)?.use { ins ->
                tmp.outputStream().use { out -> ins.copyTo(out) }
            } ?: return@withContext null
            val dest = File(destDir, name)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) return@withContext null
            mountLocalFile(dest.absolutePath)
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private suspend fun mountFileInternal(
        filePath: String,
        sourceType: String,
        deviceId: String,
        sha256Hint: String,
    ): ArchiveShardMeta? = withContext(Dispatchers.IO) {
        val f = File(filePath)
        if (!f.isFile || f.length() < 1024) return@withContext null
        val probe = runCatching {
            ArchiveShardReader(
                shardId = "probe:${f.absolutePath.hashCode()}",
                filePath = f.absolutePath,
                sourceType = sourceType,
                deviceId = deviceId,
            )
        }.getOrNull() ?: return@withContext null

        val meta = probe.meta
        probe.close()

        val id = "${meta.groupId}:${meta.shardIndex}"
        val row = ArchiveShardRow(
            id = id,
            groupId = meta.groupId,
            libraryName = meta.libraryName,
            shardIndex = meta.shardIndex,
            shardTotal = meta.shardTotal,
            bookCount = meta.bookCount,
            readableBooks = meta.readableBooks,
            sizeBytes = f.length(),
            sha256 = sha256Hint,
            builtAt = meta.builtAt,
            codec = meta.codec,
            filePath = f.absolutePath,
            sourceType = sourceType,
            deviceId = deviceId,
            enabled = true,
        )
        synchronized(mountLock) {
            readers.remove(id)?.close()
        }
        dao.upsertArchiveShard(row)
        reloadFromDb()
        _shards.value.firstOrNull { it.id == id }
    }

    suspend fun removeGroup(groupId: String, deleteLanFiles: Boolean = true) =
        withContext(Dispatchers.IO) {
            val groupShards = dao.allArchiveShards().filter { it.groupId == groupId }
            synchronized(mountLock) {
                for (s in groupShards) {
                    readers.remove(s.id)?.close()
                    hashToShard.entries.removeIf { it.value == s.id }
                }
            }
            dao.deleteArchiveGroup(groupId)
            dao.deleteArchiveFavoritesOf(groupId)
            dao.deleteArchiveDeletedDirsOf(groupId)
            _favorites.value = dao.allArchiveFavorites().map { it.bookPath }.toSet()
            reloadDeletedDirs()
            if (deleteLanFiles) {
                val managedPrefix = File(appContext.filesDir, "ebook_archives").absolutePath
                for (s in groupShards) {
                    if (s.sourceType == ARCHIVE_SOURCE_LAN || s.filePath.startsWith(managedPrefix)) {
                        runCatching { File(s.filePath).delete() }
                    }
                }
            }
            reloadFromDb()
        }

    /** 软删除一个子目录：文件与收藏保留，随机阅读/选书/搜索立即不再命中。 */
    suspend fun deleteDirectory(groupId: String, dirPath: String): Boolean = withContext(Dispatchers.IO) {
        val norm = dirPath.trim('/')
        if (norm.isEmpty()) return@withContext false
        dao.upsertArchiveDeletedDir(
            ArchiveDeletedDirRow(groupId, norm, System.currentTimeMillis()),
        )
        reloadDeletedDirs()
        true
    }

    /** 还原一个已删除的子目录。 */
    suspend fun restoreDirectory(groupId: String, dirPath: String): Boolean = withContext(Dispatchers.IO) {
        val norm = dirPath.trim('/')
        if (norm.isEmpty()) return@withContext false
        dao.deleteArchiveDeletedDir(groupId, norm)
        reloadDeletedDirs()
        true
    }

    private suspend fun reloadDeletedDirs() {
        _deletedDirs.value = dao.allArchiveDeletedDirs().map {
            ArchiveDeletedDir(it.groupId, it.dirPath, it.deletedAt)
        }
    }

    /** 该目录本身或其任意父目录被删除时返回 true。 */
    private fun isDirDeleted(groupId: String, dirPath: String): Boolean {
        val norm = dirPath.trim('/')
        if (norm.isEmpty()) return false
        return _deletedDirs.value.any { d ->
            d.groupId == groupId && (norm == d.dirPath || norm.startsWith(d.dirPath + "/"))
        }
    }

    fun deletedDirsOf(groupId: String): List<ArchiveDeletedDir> =
        _deletedDirs.value.filter { it.groupId == groupId }

    fun groupById(groupId: String): ArchiveLibraryGroup? =
        _groups.value.firstOrNull { it.groupId == groupId }

    /** 切换收藏；返回切换后的状态（true = 已收藏）。解析不到书时返回 false 且不改库。 */
    suspend fun toggleFavorite(bookPath: String): Boolean = withContext(Dispatchers.IO) {
        val currently = bookPath in _favorites.value
        if (!setFavorite(bookPath, !currently)) return@withContext currently
        !currently
    }

    /** 显式设置收藏状态。返回是否成功。 */
    suspend fun setFavorite(bookPath: String, favorited: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (favorited) {
            val (reader, _) = resolveBook(bookPath) ?: return@withContext false
            dao.upsertArchiveFavorite(
                ArchiveFavoriteRow(
                    bookPath = bookPath,
                    groupId = reader.meta.groupId,
                    favoritedAt = System.currentTimeMillis(),
                ),
            )
        } else {
            dao.deleteArchiveFavorite(bookPath)
        }
        _favorites.value = dao.allArchiveFavorites().map { it.bookPath }.toSet()
        true
    }

    /** 当前分组下所有收藏的压缩书，按收藏时间倒序；封面 URI 直接来自已挂载分片。 */
    suspend fun favoriteBooks(groupId: String): List<ArchiveBookSummary> = withContext(Dispatchers.IO) {
        dao.archiveFavoritesOf(groupId)
            .mapNotNull { row -> resolveBook(row.bookPath)?.second }
            .filterNot { isDirDeleted(groupId, it.dirPath) }
            .distinctBy { it.bookPath }
    }

    /** 分享/合成 EPUB 用：取某本压缩书的封面原始字节（可能是 AVIF）。 */
    fun coverBytesForBook(bookPath: String): ByteArray? {
        val (reader, book) = resolveBook(bookPath) ?: return null
        if (book.coverHashHex.isBlank()) return null
        return reader.loadCoverBytes(book.coverHashHex)
    }

    fun isShardDownloaded(shardId: String): Boolean =
        _shards.value.any { it.id == shardId && File(it.filePath).isFile }

    private fun readersForGroup(groupId: String): List<ArchiveShardReader> {
        val ids = _shards.value.filter { it.groupId == groupId && it.enabled }.map { it.id }
        return ids.mapNotNull { readers[it] }
    }

    suspend fun listDir(
        groupId: String,
        dirPath: String,
        limit: Int = 60,
        offset: Int = 0,
    ): ArchiveDirListing = withContext(Dispatchers.IO) {
        val groupReaders = readersForGroup(groupId)
        if (groupReaders.isEmpty() || isDirDeleted(groupId, dirPath)) {
            return@withContext ArchiveDirListing(emptyList(), emptyList())
        }

        val dirCounts = HashMap<String, Int>()
        val allBooks = ArrayList<ArchiveBookSummary>()
        val fetchPerShard = (offset + limit).coerceAtLeast(limit)
        for (reader in groupReaders) {
            val part = reader.listDir(dirPath, limit = fetchPerShard, offset = 0)
            for (d in part.dirs) {
                if (isDirDeleted(groupId, d.dirPath)) continue
                dirCounts[d.dirPath] = (dirCounts[d.dirPath] ?: 0) + d.bookCount
            }
            allBooks.addAll(part.books)
        }
        val mergedDirs = dirCounts.entries
            .sortedBy { it.key.lowercase() }
            .map { (dp, cnt) -> ArchiveSubDir(dp, dp.substringAfterLast('/'), cnt) }
        val sortedBooks = allBooks
            .filterNot { isDirDeleted(groupId, it.dirPath) }
            .sortedBy { it.title.lowercase() }
            .drop(offset)
            .take(limit)
        ArchiveDirListing(mergedDirs, sortedBooks)
    }

    suspend fun search(
        groupId: String,
        query: String,
        limit: Int = 100,
    ): List<ArchiveBookSummary> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val groupReaders = readersForGroup(groupId)
        val out = ArrayList<ArchiveBookSummary>()
        for (reader in groupReaders) {
            out.addAll(reader.search(q, limit = limit, offset = 0))
        }
        out.filterNot { isDirDeleted(groupId, it.dirPath) }
            .sortedBy { it.title.lowercase() }
            .take(limit)
    }

    suspend fun searchAll(query: String, limit: Int = 100): List<ArchiveBookSummary> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isEmpty()) return@withContext emptyList()
            val out = ArrayList<ArchiveBookSummary>()
            for (reader in readers.values) {
                if (!reader.meta.enabled) continue
                out.addAll(
                    reader.search(q, limit = limit, offset = 0)
                        .filterNot { isDirDeleted(reader.meta.groupId, it.dirPath) },
                )
            }
            out.sortedBy { it.title.lowercase() }.take(limit)
        }

    /**
     * A random batch of readable books from [groupId] (optionally limited to a
     * directory subtree). Shards are sampled independently, merged and shuffled
     * so the batch does not get dominated by the first shard.
     */
    suspend fun randomBooks(
        groupId: String,
        dirPath: String = "",
        count: Int = 20,
    ): List<ArchiveBookSummary> = withContext(Dispatchers.IO) {
        if (count <= 0) return@withContext emptyList()
        val groupReaders = readersForGroup(groupId).filter { it.meta.readableBooks > 0 }
        if (groupReaders.isEmpty()) return@withContext emptyList()
        val out = ArrayList<ArchiveBookSummary>()
        for (reader in groupReaders) {
            out.addAll(reader.randomBooks(dirPath, count))
        }
        out.filterNot { isDirDeleted(groupId, it.dirPath) }
            .shuffled(Random.Default)
            .take(count)
    }

    fun resolveBook(bookPath: String): Pair<ArchiveShardReader, ArchiveBookSummary>? {
        val hash = archiveBookHash(bookPath) ?: return null
        hashToShard[hash]?.let { sid ->
            readers[sid]?.takeIf { it.meta.enabled }?.let { r ->
                val book = r.findBookByHash(hash)
                if (book != null) {
                    if (isDirDeleted(r.meta.groupId, book.dirPath)) return null
                    return r to book
                }
            }
        }
        for (reader in readers.values) {
            if (!reader.meta.enabled) continue
            val book = reader.findBookByHash(hash) ?: continue
            if (isDirDeleted(reader.meta.groupId, book.dirPath)) return null
            hashToShard[hash] = reader.shardId
            return reader to book
        }
        return null
    }

    suspend fun openBookSkeleton(bookPath: String): ParsedEbook? = withContext(Dispatchers.IO) {
        val (reader, book) = resolveBook(bookPath) ?: return@withContext null
        reader.loadBookSkeleton(book.bookId)
    }

    suspend fun loadChapter(bookPath: String, chapterIdx: Int): EbookChapter? =
        withContext(Dispatchers.IO) {
            val (reader, book) = resolveBook(bookPath) ?: return@withContext null
            reader.loadChapter(book.bookId, chapterIdx)
        }

    suspend fun materializeFullBook(bookPath: String): ParsedEbook? = withContext(Dispatchers.IO) {
        val (reader, book) = resolveBook(bookPath) ?: return@withContext null
        val skeleton = reader.loadBookSkeleton(book.bookId) ?: return@withContext null
        val fullChapters = skeleton.chapters.indices.map { ci ->
            reader.loadChapter(book.bookId, ci) ?: skeleton.chapters[ci]
        }
        skeleton.copy(chapters = fullChapters)
    }

    fun loadCoverBytes(shardId: String, coverHashHex: String): ByteArray? =
        readers[shardId]?.loadCoverBytes(coverHashHex)

    suspend fun pickRandomCandidate(
        groupId: String,
        dirPrefix: String = "",
        rng: Random = Random.Default,
    ): ArchiveRandomCandidate? = withContext(Dispatchers.IO) {
        if (isDirDeleted(groupId, dirPrefix)) return@withContext null
        val candidates = readersForGroup(groupId).filter { it.meta.readableBooks > 0 }
        if (candidates.isEmpty()) return@withContext null
        val totalWeight = candidates.sumOf { it.meta.readableBooks }.coerceAtLeast(1)

        repeat(12) {
            var pick = rng.nextInt(totalWeight)
            var chosen = candidates.last()
            for (r in candidates) {
                if (pick < r.meta.readableBooks) {
                    chosen = r
                    break
                }
                pick -= r.meta.readableBooks
            }
            val (book, chIdx) = chosen.pickRandomReadable(rng, dirPrefix) ?: return@repeat
            if (isDirDeleted(groupId, book.dirPath)) return@repeat
            val chapter = chosen.loadChapter(book.bookId, chIdx) ?: return@repeat
            val (blockIdx, charOff) = ArchiveFeedFilter.pickBlock(
                chapterTitle = chapter.title,
                blocks = chapter.blocks,
                rng = rng,
                maxAttempts = 5,
            ) ?: return@repeat
            val titles = chosen.chapterTitles(book.bookId)
            return@withContext ArchiveRandomCandidate(
                book = book,
                chapterCount = titles.size.coerceAtLeast(book.chapterCount),
                chapterTitles = titles,
                chapterIdx = chIdx,
                chapterTitle = chapter.title,
                blocks = chapter.blocks,
                blockIdx = blockIdx,
                charOffset = charOff,
            )
        }
        null
    }

    private fun resolveFilePathFromUri(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        val path = uri.path ?: return null
        if (path.startsWith("/storage/") && File(path).isFile) return path
        if (path.startsWith("/document/primary:")) {
            val rel = path.removePrefix("/document/primary:")
            val candidate = "/storage/emulated/0/$rel"
            if (File(candidate).isFile) return candidate
        }
        return null
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
    }.getOrNull()

    fun sha256OfFile(file: File): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().toHexLower()
    }.getOrDefault("")
}
