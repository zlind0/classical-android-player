package com.aurora.music.data.ebook

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// 电子书独立库：ebook_library.db。主键 path（绝对路径唯一）。
// 扫描库与默认书架共用一张表，用 rootId 区分（默认书架 rootId = EBOOK_SHELF_ROOT_ID）。

@Entity(tableName = "ebook_roots")
data class EbookRootRow(
    @PrimaryKey val id: Long,
    val rootPath: String,
    val displayName: String,
    val storageType: String = "INTERNAL",
    val enabled: Boolean = true,
    val lastScanTime: Long = 0L,
)

@Entity(
    tableName = "ebooks",
    indices = [
        Index(value = ["rootId"]),
        Index(value = ["lastReadAt"]),
        Index(value = ["md5", "size"]),
        Index(value = ["pinnedAt"]),
    ],
)
data class EbookRow(
    @PrimaryKey val path: String,
    val md5: String = "",
    val size: Long = 0L,
    val lastModified: Long = 0L,
    val title: String = "",
    val author: String = "",
    val coverPath: String = "",
    val rootId: Long = EBOOK_SHELF_ROOT_ID,
    val inShelf: Boolean = false,
    val spineIndex: Int = 0,
    val pageIndex: Int = 0,
    val progressPct: Float = 0f,
    val lastReadAt: Long = 0L,
    /** 朗读/阅读锚点：块下标 + 块内字偏移（句子级恢复用；页码由它推导更准） */
    val blockIndex: Int = 0,
    val charOffset: Int = 0,
    /** 进度唯一编码：章:段（显示用，1-based；恢复仍以 spine/block/char 为准）。 */
    val anchorCode: String = "",
    /** 0 = 未置顶；> 0 = 置顶时间戳，最近阅读里按倒序固定在顶部。 */
    @ColumnInfo(defaultValue = "0")
    val pinnedAt: Long = 0L,
)

/** 离线压缩书库的收藏记录（bookPath = archive://<64位hash>）。 */
@Entity(
    tableName = "archive_favorites",
    indices = [Index(value = ["groupId"]), Index(value = ["favoritedAt"])],
)
data class ArchiveFavoriteRow(
    @PrimaryKey val bookPath: String,
    val groupId: String,
    val favoritedAt: Long,
)

/** 已删除（软删除）的压缩书库子目录；文件仍在分片里，可在设置里还原。 */
@Entity(
    tableName = "archive_deleted_dirs",
    primaryKeys = ["groupId", "dirPath"],
    indices = [Index(value = ["groupId"])],
)
data class ArchiveDeletedDirRow(
    val groupId: String,
    val dirPath: String,
    val deletedAt: Long,
)

/** 每本书的进度历史：按自然分钟去重（同分钟只留最后一条），每书最多留 30 条。 */
@Entity(
    tableName = "ebook_progress_history",
    primaryKeys = ["path", "minuteBucket"],
    indices = [Index(value = ["path"]), Index(value = ["updatedAt"])],
)
data class EbookProgressHistoryRow(
    val path: String,
    /** 本地自然分钟起始毫秒（见 EbookAnchorCode.minuteStart）。 */
    val minuteBucket: Long,
    val anchorCode: String = "",
    val spine: Int = 0,
    val block: Int = 0,
    val updatedAt: Long = 0L,
)

@Entity(
    tableName = "ebook_archives",
    indices = [Index(value = ["groupId"]), Index(value = ["filePath"])],
)
data class ArchiveShardRow(
    @PrimaryKey val id: String,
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
    val deviceId: String = "",
    val enabled: Boolean = true,
)

data class ShelfProgress(val path: String, val progressPct: Float)

@Dao
interface EbookDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBooks(books: List<EbookRow>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRoots(roots: List<EbookRootRow>)

    @Transaction
    suspend fun restoreRoots(backup: List<EbookRootRow>) {
        val previous = allRoots().associateBy { it.id }
        val restoredIds = backup.mapTo(hashSetOf()) { it.id }
        for (id in previous.keys - restoredIds) deleteRoot(id)
        val restored = backup.map { root ->
            val existing = previous[root.id]?.takeIf { it.rootPath == root.rootPath }
            if (existing == null) deleteBooksOfRoot(root.id)
            root.copy(lastScanTime = existing?.lastScanTime ?: 0L)
        }
        insertRoots(restored)
    }

    @Query("SELECT * FROM ebook_roots ORDER BY displayName COLLATE NOCASE ASC")
    suspend fun allRoots(): List<EbookRootRow>

    @Query("SELECT * FROM ebook_roots WHERE id = :id")
    suspend fun rootById(id: Long): EbookRootRow?

    @Query("UPDATE ebook_roots SET enabled = :enabled WHERE id = :id")
    suspend fun setRootEnabled(id: Long, enabled: Boolean)

    @Query("UPDATE ebook_roots SET lastScanTime = :time WHERE id = :id")
    suspend fun stampRoot(id: Long, time: Long)

    @Query("DELETE FROM ebook_roots WHERE id = :id")
    suspend fun deleteRoot(id: Long)

    @Query("SELECT * FROM ebooks WHERE rootId = :rootId ORDER BY title COLLATE NOCASE ASC")
    suspend fun booksOfRoot(rootId: Long): List<EbookRow>

    @Query("SELECT * FROM ebooks WHERE inShelf = 1 ORDER BY title COLLATE NOCASE ASC")
    suspend fun shelfBooks(): List<EbookRow>

    // 局域网设备的书落在 filesDir/remote_ebooks，用户下载的远程副本落在 remote_downloads；
    // 最近阅读严格只显示本地书架/本地扫描目录/离线压缩书，排除所有远程与云端缓存路径。
    @Query(
        "SELECT * FROM ebooks WHERE pinnedAt > 0 " +
            "AND path NOT LIKE '%/remote_ebooks/%' AND path NOT LIKE '%/remote_downloads/%' " +
            "AND (inShelf = 1 OR rootId = -2 OR rootId > 0) " +
            "ORDER BY pinnedAt DESC",
    )
    suspend fun pinnedBooks(): List<EbookRow>

    // 置顶书不占最近阅读名额：pinnedAt = 0 才计入，置顶书单独固定在顶部。
    @Query(
        "SELECT * FROM ebooks WHERE lastReadAt > 0 AND pinnedAt = 0 " +
            "AND path NOT LIKE '%/remote_ebooks/%' AND path NOT LIKE '%/remote_downloads/%' " +
            "AND (inShelf = 1 OR rootId = -2 OR rootId > 0) " +
            "ORDER BY lastReadAt DESC LIMIT :limit",
    )
    suspend fun recentBooks(limit: Int): List<EbookRow>

    @Query("SELECT path, progressPct FROM ebooks WHERE lastReadAt > 0 AND progressPct > 0")
    fun observeShelfProgress(): kotlinx.coroutines.flow.Flow<List<ShelfProgress>>

    @Query(
        "UPDATE ebooks SET lastReadAt = 0, pinnedAt = 0, spineIndex = 0, pageIndex = 0, " +
            "blockIndex = 0, charOffset = 0, progressPct = 0, anchorCode = '' WHERE path = :path",
    )
    suspend fun resetReadingPosition(path: String)

    @Transaction
    suspend fun clearReadingRecord(path: String) {
        resetReadingPosition(path)
        deleteHistoryOf(listOf(path))
    }

    @Query("UPDATE ebooks SET pinnedAt = :at WHERE path = :path")
    suspend fun setPinned(path: String, at: Long)

    @Query("SELECT * FROM ebooks WHERE path = :path")
    suspend fun bookByPath(path: String): EbookRow?

    @Query("SELECT * FROM ebooks WHERE md5 = :md5 AND size = :size AND inShelf = 1 LIMIT 1")
    suspend fun shelfByFingerprint(md5: String, size: Long): EbookRow?

    @Query("SELECT * FROM ebooks")
    suspend fun allBooks(): List<EbookRow>

    /** 进度写带单调保护：`at` 是该位置被观测到的时刻，比库里更旧的快照直接丢弃（返回 0）。
     * 没有这一条，锁屏/重建时阅读页手里冻结的旧位置会把后台听书推进的新进度洗回去。 */
    @Query("UPDATE ebooks SET spineIndex = :spine, pageIndex = :page, blockIndex = :block, charOffset = :charOff, progressPct = :pct, anchorCode = :code, lastReadAt = :at WHERE path = :path AND lastReadAt <= :at")
    suspend fun saveProgress(path: String, spine: Int, page: Int, block: Int, charOff: Int, pct: Float, code: String, at: Long): Int

    /** TTS 推进时的轻量保存：更新章/块/字偏移 + 最近阅读；页码归零等 UI 侧按块锚点推导回填。
     * 页码必须一起写（不能留旧章的页），否则 DB 出现“新章 + 旧页”的杂交行，
     * 下次打开时块锚点为章首（0,0）不触发推导，就会落在错页。 */
    @Query("UPDATE ebooks SET spineIndex = :spine, pageIndex = 0, blockIndex = :block, charOffset = :charOff, anchorCode = :code, lastReadAt = :at WHERE path = :path AND lastReadAt <= :at")
    suspend fun saveTtsPos(path: String, spine: Int, block: Int, charOff: Int, code: String, at: Long): Int

    @Query("DELETE FROM ebooks WHERE rootId = :rootId")
    suspend fun deleteBooksOfRoot(rootId: Long)

    @Query("DELETE FROM ebooks WHERE path IN (:paths)")
    suspend fun deleteBooks(paths: List<String>)

    // ---- 进度历史（随书一起删） ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHistory(row: EbookProgressHistoryRow)

    @Query("SELECT * FROM ebook_progress_history WHERE path = :path ORDER BY minuteBucket DESC LIMIT 30")
    suspend fun historyOf(path: String): List<EbookProgressHistoryRow>

    @Query("SELECT path FROM ebooks WHERE rootId = :rootId")
    suspend fun pathsOfRoot(rootId: Long): List<String>

    @Query("DELETE FROM ebook_progress_history WHERE path IN (:paths)")
    suspend fun deleteHistoryOf(paths: List<String>)

    @Query("DELETE FROM ebook_progress_history WHERE path = :path AND minuteBucket NOT IN (SELECT minuteBucket FROM ebook_progress_history WHERE path = :path ORDER BY minuteBucket DESC LIMIT 30)")
    suspend fun pruneHistory(path: String)

    @Transaction
    suspend fun replaceRootScan(rootId: Long, books: List<EbookRow>) {
        val oldPaths = pathsOfRoot(rootId).toSet()
        val keep = books.map { it.path }.toSet()
        deleteBooksOfRoot(rootId)
        upsertBooks(books)
        // 只清掉本次扫描已消失的书的历史，保留书的历史不动
        val gone = (oldPaths - keep).toList()
        if (gone.isNotEmpty()) deleteHistoryOf(gone)
    }

    // ---- 离线压缩书库分片（.podbooks.db） ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertArchiveShard(shard: ArchiveShardRow)

    @Query("SELECT * FROM ebook_archives ORDER BY libraryName COLLATE NOCASE ASC, shardIndex ASC")
    suspend fun allArchiveShards(): List<ArchiveShardRow>

    @Query("DELETE FROM ebook_archives WHERE id = :id")
    suspend fun deleteArchiveShard(id: String)

    @Query("DELETE FROM ebook_archives WHERE groupId = :groupId")
    suspend fun deleteArchiveGroup(groupId: String)

    // ---- 离线压缩书库收藏 ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertArchiveFavorite(row: ArchiveFavoriteRow)

    @Query("DELETE FROM archive_favorites WHERE bookPath = :bookPath")
    suspend fun deleteArchiveFavorite(bookPath: String)

    @Query("SELECT * FROM archive_favorites ORDER BY favoritedAt DESC")
    suspend fun allArchiveFavorites(): List<ArchiveFavoriteRow>

    @Query("SELECT * FROM archive_favorites WHERE groupId = :groupId ORDER BY favoritedAt DESC")
    suspend fun archiveFavoritesOf(groupId: String): List<ArchiveFavoriteRow>

    @Query("DELETE FROM archive_favorites WHERE groupId = :groupId")
    suspend fun deleteArchiveFavoritesOf(groupId: String)

    // ---- 压缩书库子目录软删除 ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertArchiveDeletedDir(row: ArchiveDeletedDirRow)

    @Query("DELETE FROM archive_deleted_dirs WHERE groupId = :groupId AND dirPath = :dirPath")
    suspend fun deleteArchiveDeletedDir(groupId: String, dirPath: String)

    @Query("SELECT * FROM archive_deleted_dirs ORDER BY deletedAt DESC")
    suspend fun allArchiveDeletedDirs(): List<ArchiveDeletedDirRow>

    @Query("SELECT * FROM archive_deleted_dirs WHERE groupId = :groupId ORDER BY deletedAt DESC")
    suspend fun archiveDeletedDirsOf(groupId: String): List<ArchiveDeletedDirRow>

    @Query("DELETE FROM archive_deleted_dirs WHERE groupId = :groupId")
    suspend fun deleteArchiveDeletedDirsOf(groupId: String)
}

val EBOOK_DB_MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `ebook_archives` (
                `id` TEXT NOT NULL,
                `groupId` TEXT NOT NULL,
                `libraryName` TEXT NOT NULL,
                `shardIndex` INTEGER NOT NULL,
                `shardTotal` INTEGER NOT NULL,
                `bookCount` INTEGER NOT NULL,
                `readableBooks` INTEGER NOT NULL,
                `sizeBytes` INTEGER NOT NULL,
                `sha256` TEXT NOT NULL,
                `builtAt` INTEGER NOT NULL,
                `codec` TEXT NOT NULL,
                `filePath` TEXT NOT NULL,
                `sourceType` TEXT NOT NULL,
                `deviceId` TEXT NOT NULL,
                `enabled` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebook_archives_groupId` ON `ebook_archives` (`groupId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebook_archives_filePath` ON `ebook_archives` (`filePath`)")
    }
}

val EBOOK_DB_MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `ebooks` ADD COLUMN `pinnedAt` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ebooks_pinnedAt` ON `ebooks` (`pinnedAt`)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `archive_favorites` (
                `bookPath` TEXT NOT NULL,
                `groupId` TEXT NOT NULL,
                `favoritedAt` INTEGER NOT NULL,
                PRIMARY KEY(`bookPath`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_favorites_groupId` ON `archive_favorites` (`groupId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_favorites_favoritedAt` ON `archive_favorites` (`favoritedAt`)")
    }
}

val EBOOK_DB_MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `archive_deleted_dirs` (
                `groupId` TEXT NOT NULL,
                `dirPath` TEXT NOT NULL,
                `deletedAt` INTEGER NOT NULL,
                PRIMARY KEY(`groupId`, `dirPath`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_archive_deleted_dirs_groupId` ON `archive_deleted_dirs` (`groupId`)")
    }
}

@Database(
    entities = [
        EbookRootRow::class,
        EbookRow::class,
        EbookProgressHistoryRow::class,
        ArchiveShardRow::class,
        ArchiveFavoriteRow::class,
        ArchiveDeletedDirRow::class,
    ],
    version = 6,
    exportSchema = false,
)
abstract class EbookDb : RoomDatabase() {
    abstract fun ebookDao(): EbookDao
}
