package com.aurora.music.data.ebook.archive

import android.database.sqlite.SQLiteDatabase
import android.util.LruCache
import com.aurora.music.data.ebook.EbookChapter
import com.aurora.music.data.ebook.EbookTocEntry
import com.aurora.music.data.ebook.ParsedEbook
import com.github.luben.zstd.ZstdDictDecompress
import java.io.Closeable
import java.io.File
import kotlin.random.Random

/**
 * Thread-safe, strictly read-only reader for a single `.podbooks.db` shard.
 * Opens SQLite with [SQLiteDatabase.OPEN_READONLY] and executes zero write statements,
 * guaranteeing zero `-wal`/`-shm`/`-journal` files and zero temp files.
 */
class ArchiveShardReader(
    val shardId: String,
    val filePath: String,
    sourceType: String,
    deviceId: String,
    enabled: Boolean = true,
) : Closeable {

    private val lock = Any()
    private val db: SQLiteDatabase
    private val ddict: ZstdDictDecompress?
    private val contentFormat: String
    private val maxBookId: Long
    private val chapterCache = LruCache<Long, EbookChapter>(16)
    @Volatile private var closed = false

    val meta: ArchiveShardMeta

    init {
        val f = File(filePath)
        require(f.isFile) { "Archive file not found: $filePath" }
        db = SQLiteDatabase.openDatabase(
            filePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        )
        try {
            val metaStrings = HashMap<String, String>()
            var dictBytes: ByteArray? = null
            db.rawQuery("SELECT key, value FROM meta", null).use { c ->
                while (c.moveToNext()) {
                    val k = c.getString(0)
                    if (k == "zstd_dict") {
                        dictBytes = c.getBlob(1)
                    } else {
                        val raw = c.getBlob(1)
                        metaStrings[k] = if (raw != null) String(raw, Charsets.UTF_8) else ""
                    }
                }
            }
            require(metaStrings["magic"] == "podbooks") { "Invalid archive magic" }
            val codec = metaStrings["codec"] ?: "zstd"
            contentFormat = metaStrings["content_format"] ?: "blocks_v1"
            ddict = if (codec == "zstd_dict" && dictBytes != null && dictBytes!!.isNotEmpty()) {
                ZstdDictDecompress(dictBytes)
            } else {
                null
            }
            val groupId = metaStrings["archive_group_id"].orEmpty().ifBlank { shardId }
            val shardIndex = metaStrings["shard_index"]?.toIntOrNull() ?: 1
            val shardTotal = metaStrings["shard_total"]?.toIntOrNull() ?: 1
            val bookCount = metaStrings["book_count"]?.toIntOrNull()
                ?: queryLong("SELECT COUNT(*) FROM books").toInt()
            val readableBooks = metaStrings["readable_books"]?.toIntOrNull()
                ?: queryLong("SELECT COUNT(*) FROM books WHERE readable_chapters > 0").toInt()
            val builtAt = metaStrings["built_at"]?.toLongOrNull() ?: f.lastModified()
            val libraryName = metaStrings["library_name"].orEmpty().ifBlank { f.nameWithoutExtension }

            maxBookId = queryLong("SELECT COALESCE(MAX(id), 0) FROM books")
            meta = ArchiveShardMeta(
                id = shardId,
                groupId = groupId,
                libraryName = libraryName,
                shardIndex = shardIndex,
                shardTotal = shardTotal,
                bookCount = bookCount,
                readableBooks = readableBooks,
                sizeBytes = f.length(),
                sha256 = "",
                builtAt = builtAt,
                codec = codec,
                filePath = filePath,
                sourceType = sourceType,
                deviceId = deviceId,
                enabled = enabled,
            )
        } catch (t: Throwable) {
            runCatching { db.close() }
            throw t
        }
    }

    private fun queryLong(sql: String, args: Array<String>? = null): Long {
        db.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    private fun readBookRow(c: android.database.Cursor): ArchiveBookSummary {
        val hashBytes = c.getBlob(1) ?: ByteArray(0)
        val coverBytes = c.getBlob(7)
        return ArchiveBookSummary(
            bookId = c.getLong(0),
            shardId = shardId,
            contentHashHex = hashBytes.toHexLower(),
            title = c.getString(2).orEmpty(),
            author = c.getString(3).orEmpty(),
            format = c.getString(4).orEmpty(),
            relPath = c.getString(5).orEmpty(),
            dirPath = c.getString(6).orEmpty(),
            coverHashHex = coverBytes?.toHexLower().orEmpty(),
            chapterCount = c.getInt(8),
            readableChapters = c.getInt(9),
            totalChars = c.getInt(10),
        )
    }

    fun listDir(dirPath: String, limit: Int, offset: Int): ArchiveDirListing = synchronized(lock) {
        if (closed) return ArchiveDirListing(emptyList(), emptyList())
        val normDir = dirPath.trim('/')
        val dirs = HashMap<String, Int>()
        val likeArg = if (normDir.isEmpty()) "%" else "$normDir/%"
        val dirSql = if (normDir.isEmpty()) {
            "SELECT dir_path, COUNT(*) FROM books WHERE dir_path != '' GROUP BY dir_path"
        } else {
            "SELECT dir_path, COUNT(*) FROM books WHERE dir_path LIKE ? GROUP BY dir_path"
        }
        val args = if (normDir.isEmpty()) null else arrayOf(likeArg)
        db.rawQuery(dirSql, args).use { c ->
            while (c.moveToNext()) {
                val full = c.getString(0).orEmpty()
                val cnt = c.getInt(1)
                val rel = if (normDir.isEmpty()) full else full.removePrefix("$normDir/")
                if (rel.isEmpty() || rel == full && normDir.isNotEmpty()) continue
                val childName = rel.substringBefore('/')
                if (childName.isNotEmpty()) {
                    val childDir = if (normDir.isEmpty()) childName else "$normDir/$childName"
                    dirs[childDir] = (dirs[childDir] ?: 0) + cnt
                }
            }
        }
        val subDirs = dirs.entries
            .sortedBy { it.key.lowercase() }
            .map { (dp, cnt) -> ArchiveSubDir(dp, dp.substringAfterLast('/'), cnt) }

        val books = ArrayList<ArchiveBookSummary>()
        db.rawQuery(
            """
            SELECT id, content_hash, title, author, format, rel_path, dir_path,
                   cover_hash, chapter_count, readable_chapters, total_chars
            FROM books
            WHERE dir_path = ?
            ORDER BY title COLLATE NOCASE ASC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            arrayOf(normDir, limit.toString(), offset.toString()),
        ).use { c ->
            while (c.moveToNext()) books.add(readBookRow(c))
        }
        ArchiveDirListing(subDirs, books)
    }

    fun search(query: String, limit: Int, offset: Int = 0): List<ArchiveBookSummary> = synchronized(lock) {
        if (closed) return emptyList()
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val pat = "%$q%"
        val out = ArrayList<ArchiveBookSummary>()
        db.rawQuery(
            """
            SELECT id, content_hash, title, author, format, rel_path, dir_path,
                   cover_hash, chapter_count, readable_chapters, total_chars
            FROM books
            WHERE title LIKE ?1 OR author LIKE ?1
            ORDER BY title COLLATE NOCASE ASC
            LIMIT ?2 OFFSET ?3
            """.trimIndent(),
            arrayOf(pat, limit.toString(), offset.toString()),
        ).use { c ->
            while (c.moveToNext()) out.add(readBookRow(c))
        }
        out
    }

    /**
     * A random batch of readable books under [dirPath] (whole shard when blank).
     * Used by the archive library's "random selection" mode.
     */
    fun randomBooks(dirPath: String, limit: Int): List<ArchiveBookSummary> = synchronized(lock) {
        if (closed || limit <= 0) return emptyList()
        val normDir = dirPath.trim('/')
        val where: String
        val args: Array<String>
        if (normDir.isEmpty()) {
            where = "readable_chapters > 0"
            args = arrayOf(limit.toString())
        } else {
            where = "(dir_path = ? OR dir_path LIKE ?) AND readable_chapters > 0"
            args = arrayOf(normDir, "$normDir/%", limit.toString())
        }
        val out = ArrayList<ArchiveBookSummary>(limit)
        db.rawQuery(
            """
            SELECT id, content_hash, title, author, format, rel_path, dir_path,
                   cover_hash, chapter_count, readable_chapters, total_chars
            FROM books
            WHERE $where
            ORDER BY RANDOM()
            LIMIT ?
            """.trimIndent(),
            args,
        ).use { c ->
            while (c.moveToNext()) out.add(readBookRow(c))
        }
        out
    }

    fun findBookByHash(contentHashHex: String): ArchiveBookSummary? = synchronized(lock) {
        if (closed) return null
        val clean = contentHashHex.lowercase()
        if (clean.length != 64 || !clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
        db.rawQuery(
            """
            SELECT id, content_hash, title, author, format, rel_path, dir_path,
                   cover_hash, chapter_count, readable_chapters, total_chars
            FROM books
            WHERE content_hash = X'$clean'
            LIMIT 1
            """.trimIndent(),
            null,
        ).use { c ->
            return if (c.moveToFirst()) readBookRow(c) else null
        }
    }

    fun loadBookSkeleton(bookId: Long): ParsedEbook? = synchronized(lock) {
        if (closed) return null
        var title = ""
        var author = ""
        var coverHashHex = ""
        db.rawQuery(
            "SELECT title, author, cover_hash FROM books WHERE id = ? LIMIT 1",
            arrayOf(bookId.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return null
            title = c.getString(0).orEmpty()
            author = c.getString(1).orEmpty()
            coverHashHex = c.getBlob(2)?.toHexLower().orEmpty()
        }

        val chapters = ArrayList<EbookChapter>()
        db.rawQuery(
            "SELECT idx, title, char_count FROM chapters WHERE book_id = ? ORDER BY idx ASC",
            arrayOf(bookId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val cTitle = c.getString(1).orEmpty().ifBlank { "第 ${chapters.size + 1} 章" }
                val chars = c.getInt(2)
                chapters.add(EbookChapter(title = cTitle, blocks = emptyList(), charCount = chars))
            }
        }
        if (chapters.isEmpty()) return null

        val toc = ArrayList<EbookTocEntry>()
        db.rawQuery(
            "SELECT chapter_idx, block_idx, level, title FROM toc WHERE book_id = ? ORDER BY ord ASC",
            arrayOf(bookId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val ci = c.getInt(0).coerceIn(0, chapters.lastIndex)
                val bi = c.getInt(1).coerceAtLeast(0)
                val lv = c.getInt(2).coerceIn(1, 6)
                val t = c.getString(3).orEmpty()
                if (t.isNotBlank()) toc.add(EbookTocEntry(ci, bi, t, lv))
            }
        }
        if (toc.isEmpty()) {
            chapters.forEachIndexed { ci, ch ->
                toc.add(EbookTocEntry(ci, 0, ch.title, 1))
            }
        }

        return ParsedEbook(
            title = title,
            author = author,
            coverPath = archiveCoverUri(shardId, coverHashHex),
            chapters = chapters,
            toc = toc,
        )
    }

    fun chapterTitles(bookId: Long): List<String> = synchronized(lock) {
        if (closed) return emptyList()
        val out = ArrayList<String>()
        db.rawQuery(
            "SELECT title FROM chapters WHERE book_id = ? ORDER BY idx ASC",
            arrayOf(bookId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(c.getString(0).orEmpty().ifBlank { "第 ${out.size + 1} 章" })
            }
        }
        out
    }

    fun loadChapter(bookId: Long, chapterIdx: Int): EbookChapter? {
        val cacheKey = (bookId shl 20) or (chapterIdx.toLong() and 0xFFFFFL)
        synchronized(lock) {
            if (closed) return null
            chapterCache.get(cacheKey)?.let { return it }
            var title = ""
            var blob: ByteArray? = null
            db.rawQuery(
                "SELECT title, content FROM chapters WHERE book_id = ? AND idx = ? LIMIT 1",
                arrayOf(bookId.toString(), chapterIdx.toString()),
            ).use { c ->
                if (!c.moveToFirst()) return null
                title = c.getString(0).orEmpty()
                blob = c.getBlob(1)
            }
            val rawBlob = blob ?: return null
            val rawUtf8 = ArchiveCodec.decompress(rawBlob, meta.codec, ddict)
            val blocks = ArchiveCodec.decodeBlocks(rawUtf8, contentFormat)
            val ch = EbookChapter(
                title = title.ifBlank { "第 ${chapterIdx + 1} 章" },
                blocks = blocks,
                charCount = blocks.sumOf { it.text.length },
            )
            chapterCache.put(cacheKey, ch)
            return ch
        }
    }

    fun loadCoverBytes(coverHashHex: String): ByteArray? = synchronized(lock) {
        if (closed) return null
        val clean = coverHashHex.lowercase()
        if (clean.length != 32 && clean.length != 64) return null
        if (!clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
        db.rawQuery("SELECT data FROM covers WHERE hash = X'$clean' LIMIT 1", null).use { c ->
            return if (c.moveToFirst()) c.getBlob(0) else null
        }
    }

    fun pickRandomReadable(rng: Random, dirPrefix: String = ""): Pair<ArchiveBookSummary, Int>? =
        synchronized(lock) {
            if (closed || meta.readableBooks <= 0 || maxBookId <= 0) return null
            val normPrefix = dirPrefix.trim('/')
            var pickedBook: ArchiveBookSummary? = null

            if (normPrefix.isEmpty()) {
                repeat(16) {
                    val target = rng.nextLong(1L, maxBookId + 1L)
                    db.rawQuery(
                        """
                        SELECT id, content_hash, title, author, format, rel_path, dir_path,
                               cover_hash, chapter_count, readable_chapters, total_chars
                        FROM books
                        WHERE id >= ? AND readable_chapters > 0
                        ORDER BY id ASC LIMIT 1
                        """.trimIndent(),
                        arrayOf(target.toString()),
                    ).use { c ->
                        if (c.moveToFirst()) pickedBook = readBookRow(c)
                    }
                    if (pickedBook == null) {
                        db.rawQuery(
                            """
                            SELECT id, content_hash, title, author, format, rel_path, dir_path,
                                   cover_hash, chapter_count, readable_chapters, total_chars
                            FROM books
                            WHERE readable_chapters > 0
                            ORDER BY id ASC LIMIT 1
                            """.trimIndent(),
                            null,
                        ).use { c ->
                            if (c.moveToFirst()) pickedBook = readBookRow(c)
                        }
                    }
                    if (pickedBook != null) return@repeat
                }
            } else {
                val like = "$normPrefix/%"
                val count = queryLong(
                    "SELECT COUNT(*) FROM books WHERE (dir_path = ?1 OR dir_path LIKE ?2) AND readable_chapters > 0",
                    arrayOf(normPrefix, like),
                ).toInt()
                if (count <= 0) return null
                val off = rng.nextInt(count)
                db.rawQuery(
                    """
                    SELECT id, content_hash, title, author, format, rel_path, dir_path,
                           cover_hash, chapter_count, readable_chapters, total_chars
                    FROM books
                    WHERE (dir_path = ?1 OR dir_path LIKE ?2) AND readable_chapters > 0
                    LIMIT 1 OFFSET ?3
                    """.trimIndent(),
                    arrayOf(normPrefix, like, off.toString()),
                ).use { c ->
                    if (c.moveToFirst()) pickedBook = readBookRow(c)
                }
            }

            val book = pickedBook ?: return null
            val chapterIndices = ArrayList<Int>()
            db.rawQuery(
                "SELECT idx FROM chapters WHERE book_id = ? AND (flags & 1) = 1",
                arrayOf(book.bookId.toString()),
            ).use { c ->
                while (c.moveToNext()) chapterIndices.add(c.getInt(0))
            }
            val chIdx = if (chapterIndices.isNotEmpty()) {
                chapterIndices[rng.nextInt(chapterIndices.size)]
            } else {
                0
            }
            book to chIdx
        }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            chapterCache.evictAll()
            runCatching { ddict?.close() }
            runCatching { db.close() }
        }
    }
}
