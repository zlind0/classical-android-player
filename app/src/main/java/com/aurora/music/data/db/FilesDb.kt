package com.aurora.music.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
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
import com.aurora.music.data.fileAlbumKey
import com.aurora.music.data.fileArtistKey

// FILE 栈的独立库：library_files.db。主键 key（普通文件为 path，章节曲目为 path#startMs），与 MediaStore 栈物理隔离。
// 深扫（加库/手动重扫）时写入；启动只读 + File.exists() 存在性检查。
// v5 → v6 回填曲目查找键并保留已扫描的曲库。

@Entity(
    tableName = "tracks",
    indices = [
        Index(value = ["rootId", "available"]), Index(value = ["available"]), Index(value = ["path"]),
        Index(value = ["albumKey", "rootId"]), Index(value = ["artistKey", "rootId"]),
    ],
)
data class FileTrack(
    @PrimaryKey val key: String,
    val path: String,
    val rootId: Long,
    val size: Long,
    val lastModified: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationSec: Int,
    val artworkUrl: String = "",
    val codec: String = "",
    val available: Boolean = true,
    // 自带内嵌图（扫描时已提取进 track_art 缓存）；专辑封面优先从这类歌里抽。
    // artMd5 = 去重内容文件 track_art/c/<md5>.jpg 的 key（"" = 无内嵌图）。
    // 歌→图的映射直接存行内，不再另建索引文件。
    val hasEmbedded: Boolean? = null,
    val artMd5: String = "",
    val clipStartMs: Long = 0L,
    val clipEndMs: Long = 0L,
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    val composer: String = "",
    val genre: String = "",
    val cuePath: String = "",
    val cueMtime: Long = 0L,
    @ColumnInfo(defaultValue = "''") val albumKey: String = "",
    @ColumnInfo(defaultValue = "''") val artistKey: String = "",
)

@Entity(
    tableName = "albums",
    primaryKeys = ["rootId", "albumId"],
    indices = [Index(value = ["rootId"]), Index(value = ["albumId", "rootId"])],
)
data class FileAlbum(
    val rootId: Long,
    val albumId: String,
    val title: String,
    val artist: String,
    val artworkUrl: String = "",
    val songCount: Int = 0,
    val durationSec: Int = 0,
)

// 标题合并预计算：全局主键 albumKey（归一专辑名，跨文件夹同名即同专辑），
// 深扫/库变更时全量重算一次，UI 只查表。
@Entity(tableName = "merges")
data class FileMerge(
    @PrimaryKey val albumId: String,
    val rowsJson: String,
)

data class FileArtistSummary(val id: String, val name: String, val artMd5: String?, val artworkUrl: String?)

data class FileAlbumSummary(
    val id: String,
    val title: String,
    val artist: String,
    val songCount: Int,
    val durationSec: Int,
    val artworkUrl: String?,
)

private const val FILE_ARTIST_SUMMARY_SELECT = """
        SELECT artistKey AS id, MIN(artist) AS name,
               MAX(NULLIF(artMd5, '')) AS artMd5, MAX(NULLIF(artworkUrl, '')) AS artworkUrl
        FROM tracks t WHERE rootId IN (:roots) AND available = 1
"""
private const val FILE_ARTIST_SUMMARY_GROUP = """ GROUP BY artistKey
"""

private const val FILE_ALBUM_SUMMARY_SELECT = """
        SELECT t.albumKey AS id, MIN(t.album) AS title, COUNT(*) AS songCount,
               SUM(t.durationSec) AS durationSec,
               CASE WHEN COUNT(DISTINCT t.artist) = 1 THEN MIN(t.artist) ELSE 'Various artists' END AS artist,
               (SELECT a.artworkUrl FROM albums a WHERE a.albumId = t.albumKey
                   AND a.rootId IN (:roots) AND a.artworkUrl != ''
                   ORDER BY a.songCount DESC, a.rootId LIMIT 1) AS artworkUrl
        FROM tracks t WHERE t.rootId IN (:roots) AND t.available = 1
"""
private const val FILE_ALBUM_SUMMARY_GROUP = """ GROUP BY t.albumKey
"""

data class ArtistAlbumCount(val albumKey: String, val songCount: Int)

@Dao
interface FilesDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<FileTrack>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlbums(albums: List<FileAlbum>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMerges(merges: List<FileMerge>)

    @Query("SELECT * FROM tracks WHERE rootId = :rootId ORDER BY path COLLATE NOCASE ASC, clipStartMs ASC")
    suspend fun tracksOfRoot(rootId: Long): List<FileTrack>

    @Query("SELECT * FROM tracks WHERE rootId IN (:rootIds) AND available = 1 ORDER BY path COLLATE NOCASE ASC, clipStartMs ASC")
    suspend fun availableTracks(rootIds: List<Long>): List<FileTrack>

    @Query("SELECT * FROM tracks ORDER BY path COLLATE NOCASE ASC, clipStartMs ASC")
    suspend fun allTrackRows(): List<FileTrack>

    @Query("SELECT * FROM tracks WHERE rootId IN (:rootIds) ORDER BY path COLLATE NOCASE ASC, clipStartMs ASC")
    suspend fun allTracks(rootIds: List<Long>): List<FileTrack>

    @Query("SELECT * FROM tracks WHERE `key` IN (:keys)")
    suspend fun tracksByKeys(keys: List<String>): List<FileTrack>

    @Query("SELECT * FROM tracks WHERE albumKey = :key AND rootId IN (:roots) ORDER BY available DESC, path COLLATE NOCASE, clipStartMs")
    suspend fun tracksByAlbum(key: String, roots: List<Long>): List<FileTrack>

    @Query("SELECT * FROM tracks WHERE artistKey = :key AND rootId IN (:roots) ORDER BY available DESC, path COLLATE NOCASE, clipStartMs")
    suspend fun tracksByArtist(key: String, roots: List<Long>): List<FileTrack>

    @Query("""
        SELECT albumKey, COUNT(*) AS songCount FROM tracks
        WHERE artistKey = :key AND rootId IN (:roots) GROUP BY albumKey
    """)
    suspend fun artistAlbumCounts(key: String, roots: List<Long>): List<ArtistAlbumCount>

    @Query("""
        SELECT * FROM tracks WHERE artistKey = :artist AND rootId IN (:roots) AND `key` != :seed
        ORDER BY RANDOM() LIMIT :limit
    """)
    suspend fun randomArtistTracks(roots: List<Long>, artist: String, seed: String, limit: Int): List<FileTrack>

    @Query("""
        SELECT * FROM tracks WHERE rootId IN (:roots) AND `key` != :seed
          AND (:artist IS NULL OR artistKey != :artist)
        ORDER BY RANDOM() LIMIT :limit
    """)
    suspend fun randomTracks(roots: List<Long>, artist: String?, seed: String, limit: Int): List<FileTrack>

    @Query("SELECT * FROM tracks WHERE rootId IN (:roots) ORDER BY available DESC, path COLLATE NOCASE, clipStartMs, rowid LIMIT :limit OFFSET :offset")
    suspend fun page(roots: List<Long>, offset: Int, limit: Int): List<FileTrack>

    @Query(FILE_ARTIST_SUMMARY_SELECT + FILE_ARTIST_SUMMARY_GROUP)
    suspend fun artistSummaries(roots: List<Long>): List<FileArtistSummary>

    @Query(FILE_ARTIST_SUMMARY_SELECT + " AND t.artistKey IN (:ids)" + FILE_ARTIST_SUMMARY_GROUP)
    suspend fun artistSummariesByIds(roots: List<Long>, ids: List<String>): List<FileArtistSummary>

    @Query(FILE_ALBUM_SUMMARY_SELECT + FILE_ALBUM_SUMMARY_GROUP)
    suspend fun albumSummaries(roots: List<Long>): List<FileAlbumSummary>

    @Query(FILE_ALBUM_SUMMARY_SELECT + " AND t.albumKey IN (:ids)" + FILE_ALBUM_SUMMARY_GROUP)
    suspend fun albumSummariesByIds(roots: List<Long>, ids: List<String>): List<FileAlbumSummary>

    @Query("""
        SELECT * FROM albums WHERE albumId IN (:ids) AND rootId IN (:roots) AND artworkUrl != ''
        ORDER BY songCount DESC, rootId
    """)
    suspend fun albumArtwork(ids: List<String>, roots: List<Long>): List<FileAlbum>

    @Query("SELECT * FROM albums WHERE rootId IN (:rootIds)")
    suspend fun albumsOfRoots(rootIds: List<Long>): List<FileAlbum>

    @Query("SELECT * FROM merges")
    suspend fun allMerges(): List<FileMerge>

    @Query("SELECT rowsJson FROM merges WHERE albumId = :albumId")
    suspend fun mergeJsonForAlbum(albumId: String): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAlbumMerge(merge: FileMerge)

    @Query("UPDATE merges SET rowsJson = :updated WHERE albumId = :albumId AND rowsJson = :previous")
    suspend fun updateAlbumMerge(albumId: String, previous: String, updated: String)

    @Query("DELETE FROM merges")
    suspend fun clearMerges()

    @Query("DELETE FROM tracks")
    suspend fun clearTracks()

    @Query("DELETE FROM albums")
    suspend fun clearAlbums()

    @Transaction
    suspend fun clearAll() {
        clearTracks()
        clearAlbums()
        clearMerges()
    }

    @Transaction
    suspend fun replaceMerges(merges: List<FileMerge>) {
        clearMerges()
        upsertMerges(merges)
    }

    @Query("SELECT COUNT(*) FROM tracks WHERE rootId = :rootId AND available = 1")
    suspend fun availableCount(rootId: Long): Int

    @Query("UPDATE tracks SET available = 0 WHERE path IN (:paths)")
    suspend fun markUnavailable(paths: List<String>)

    @Query("UPDATE tracks SET available = 1 WHERE path IN (:paths)")
    suspend fun markAvailable(paths: List<String>)

    @Query("DELETE FROM tracks WHERE rootId = :rootId")
    suspend fun deleteTracksOfRoot(rootId: Long)

    @Query("DELETE FROM albums WHERE rootId = :rootId")
    suspend fun deleteAlbumsOfRoot(rootId: Long)

    @Query("DELETE FROM albums WHERE albumId LIKE 'dir:%'")
    suspend fun deleteLegacyDirAlbums(): Int

    @Query("DELETE FROM tracks WHERE rootId = :rootId AND available = 0")
    suspend fun deleteUnavailableOfRoot(rootId: Long): Int

    // 深扫落盘：一个 root 的 tracks/albums 原子替换，陈旧行不可能残留。
    // merges 是全局表，深扫后由调用方全量重算（replaceMerges），这里不动。
    @Transaction
    suspend fun replaceRootScan(
        rootId: Long,
        tracks: List<FileTrack>,
        albums: List<FileAlbum>,
    ) {
        deleteTracksOfRoot(rootId)
        deleteAlbumsOfRoot(rootId)
        upsertTracks(tracks)
        upsertAlbums(albums)
    }

    @Transaction
    suspend fun deleteRoot(rootId: Long) {
        deleteTracksOfRoot(rootId)
        deleteAlbumsOfRoot(rootId)
    }
}

@Database(entities = [FileTrack::class, FileAlbum::class, FileMerge::class], version = 6, exportSchema = false)
abstract class FilesDb : RoomDatabase() {
    abstract fun filesDao(): FilesDao

    companion object {
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN albumKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE tracks ADD COLUMN artistKey TEXT NOT NULL DEFAULT ''")
                db.compileStatement("UPDATE tracks SET albumKey = ?, artistKey = ? WHERE rowid = ?").use { update ->
                    db.query("SELECT rowid, album, artist FROM tracks ORDER BY rowid").use { rows ->
                        while (rows.moveToNext()) {
                            update.bindString(1, fileAlbumKey(rows.getString(1)))
                            update.bindString(2, fileArtistKey(rows.getString(2)))
                            update.bindLong(3, rows.getLong(0))
                            update.executeUpdateDelete()
                        }
                    }
                }
                db.execSQL("CREATE INDEX index_tracks_albumKey_rootId ON tracks(albumKey, rootId)")
                db.execSQL("CREATE INDEX index_tracks_artistKey_rootId ON tracks(artistKey, rootId)")
                db.execSQL("CREATE INDEX index_albums_albumId_rootId ON albums(albumId, rootId)")
            }
        }
    }
}
