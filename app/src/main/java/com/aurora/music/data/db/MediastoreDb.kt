package com.aurora.music.data.db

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
import com.aurora.music.data.UNKNOWN_ALBUM_ID
import com.aurora.music.data.UNKNOWN_ARTIST_ID
import com.aurora.music.data.isUnknownAlbumTag
import com.aurora.music.data.isUnknownArtistTag

// MEDIASTORE 栈的独立库：library_mediastore.db。主键 mediaId，与文件栈物理隔离。
// 首次进此模式（或手动重同步）时把 MediaStore 全量结果写入；启动只读 + DATA 路径存在性检查。
// v4 → v5 归一化旧曲目查找键，并保留已同步的曲库。

@Entity(
    tableName = "tracks",
    indices = [Index(value = ["albumKey"]), Index(value = ["available"]), Index(value = ["artistId"])],
)
data class MsTrack(
    @PrimaryKey val mediaId: String,
    val title: String,
    val artist: String,
    val artistId: String,
    val album: String,
    val albumKey: String,
    val durationSec: Int,
    val year: Int = 0,
    val dateAddedSec: Long = 0,
    val displayName: String = "",
    val mime: String = "",
    val suffix: String = "",
    val bitrateKbps: Int = 0,
    val genre: String = "",
    val composer: String = "",
    val discNumber: Int = 0,
    val trackNumber: Int = 0,
    val dataPath: String = "",
    val streamUrl: String = "",
    val artworkUrl: String = "",
    val available: Boolean = true,
    // 内嵌图去重 key（track_art/c/<md5>.jpg），"" = 无；与 FILE 栈同含义。
    // 系统库同步不抽内嵌图，默认空，按需解析时只进内存+内容文件。
    val artMd5: String = "",
    val clipStartMs: Long = 0L,
    val clipEndMs: Long = 0L,
    val sourceMediaId: String = "",
    val cuePath: String = "",
)

@Entity(tableName = "albums")
data class MsAlbum(
    @PrimaryKey val albumKey: String,
    val title: String,
    val artist: String,
    val artworkUrl: String = "",
    val year: Int = 0,
    val songCount: Int = 0,
    val durationSec: Int = 0,
    val dateAddedSec: Long = 0,
)

@Entity(tableName = "merges")
data class MsMerge(
    @PrimaryKey val albumKey: String,
    val rowsJson: String,
)

data class MsAvailability(val mediaId: String, val available: Boolean)

data class MsArtistSummary(val id: String, val name: String, val artworkUrl: String?)

data class MsAlbumSummary(
    val id: String,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val year: Int,
    val songCount: Int,
    val durationSec: Int,
)

private const val MS_ARTIST_SUMMARY_SELECT = """
        SELECT artistId AS id, MIN(artist) AS name, MAX(NULLIF(artworkUrl, '')) AS artworkUrl
        FROM tracks t WHERE available = 1
"""
private const val MS_ARTIST_SUMMARY_GROUP = """ GROUP BY artistId
"""

private const val MS_ALBUM_SUMMARY_SELECT = """
        SELECT albumKey AS id, MIN(album) AS title,
               CASE WHEN COUNT(DISTINCT artist) = 1 THEN MIN(artist) ELSE 'Various artists' END AS artist,
               MAX(NULLIF(artworkUrl, '')) AS artworkUrl, MAX(year) AS year,
               COUNT(*) AS songCount, SUM(durationSec) AS durationSec
        FROM tracks t WHERE available = 1
"""
private const val MS_ALBUM_SUMMARY_GROUP = """ GROUP BY albumKey
        ORDER BY MAX(dateAddedSec) DESC, title COLLATE NOCASE, id
"""

@Dao
interface MediastoreDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<MsTrack>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlbums(albums: List<MsAlbum>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMerges(merges: List<MsMerge>)

    @Query("SELECT * FROM tracks ORDER BY title COLLATE NOCASE ASC")
    suspend fun allTracks(): List<MsTrack>

    @Query("SELECT * FROM tracks WHERE mediaId IN (:ids)")
    suspend fun tracksByIds(ids: List<String>): List<MsTrack>

    @Query("SELECT * FROM tracks WHERE albumKey = :id ORDER BY available DESC, title COLLATE NOCASE, rowid")
    suspend fun tracksByAlbum(id: String): List<MsTrack>

    @Query("SELECT * FROM tracks WHERE artistId = :id ORDER BY available DESC, title COLLATE NOCASE, rowid")
    suspend fun tracksByArtist(id: String): List<MsTrack>

    @Query("SELECT albumKey, COUNT(*) AS songCount FROM tracks WHERE artistId = :id GROUP BY albumKey")
    suspend fun artistAlbumCounts(id: String): List<ArtistAlbumCount>

    @Query("SELECT * FROM tracks WHERE artistId = :artist AND mediaId != :seed ORDER BY RANDOM() LIMIT :limit")
    suspend fun randomArtistTracks(artist: String, seed: String, limit: Int): List<MsTrack>

    @Query("""
        SELECT * FROM tracks WHERE mediaId != :seed AND (:artist IS NULL OR artistId != :artist)
        ORDER BY RANDOM() LIMIT :limit
    """)
    suspend fun randomTracks(artist: String?, seed: String, limit: Int): List<MsTrack>

    @Query("SELECT mediaId, available FROM tracks")
    suspend fun availability(): List<MsAvailability>

    @Query("SELECT * FROM tracks ORDER BY available DESC, title COLLATE NOCASE, rowid LIMIT :limit OFFSET :offset")
    suspend fun page(offset: Int, limit: Int): List<MsTrack>

    @Query("SELECT * FROM tracks WHERE available = 1 ORDER BY title COLLATE NOCASE ASC")
    suspend fun availableTracks(): List<MsTrack>

    @Query("SELECT EXISTS(SELECT 1 FROM tracks)")
    suspend fun hasTracks(): Boolean

    @Query(MS_ARTIST_SUMMARY_SELECT + MS_ARTIST_SUMMARY_GROUP)
    suspend fun artistSummaries(): List<MsArtistSummary>

    @Query(MS_ARTIST_SUMMARY_SELECT + " AND t.artistId IN (:ids)" + MS_ARTIST_SUMMARY_GROUP)
    suspend fun artistSummariesByIds(ids: List<String>): List<MsArtistSummary>

    @Query(MS_ALBUM_SUMMARY_SELECT + MS_ALBUM_SUMMARY_GROUP)
    suspend fun albumSummaries(): List<MsAlbumSummary>

    @Query(MS_ALBUM_SUMMARY_SELECT + " AND t.albumKey IN (:ids)" + MS_ALBUM_SUMMARY_GROUP)
    suspend fun albumSummariesByIds(ids: List<String>): List<MsAlbumSummary>

    @Query("SELECT * FROM albums")
    suspend fun allAlbums(): List<MsAlbum>

    @Query("SELECT * FROM merges")
    suspend fun allMerges(): List<MsMerge>

    @Query("SELECT rowsJson FROM merges WHERE albumKey = :albumId")
    suspend fun mergeJsonForAlbum(albumId: String): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAlbumMerge(merge: MsMerge)

    @Query("UPDATE merges SET rowsJson = :updated WHERE albumKey = :albumId AND rowsJson = :previous")
    suspend fun updateAlbumMerge(albumId: String, previous: String, updated: String)

    @Query("UPDATE tracks SET available = 0 WHERE mediaId IN (:ids)")
    suspend fun markUnavailable(ids: List<String>)

    @Query("UPDATE tracks SET available = 1 WHERE mediaId IN (:ids)")
    suspend fun markAvailable(ids: List<String>)

    @Query("DELETE FROM tracks")
    suspend fun clearTracks()

    @Query("DELETE FROM albums")
    suspend fun clearAlbums()

    @Query("DELETE FROM merges")
    suspend fun clearMerges()

    // 系统库重同步：三张表原子替换
    @Transaction
    suspend fun replaceAll(
        tracks: List<MsTrack>,
        albums: List<MsAlbum>,
        merges: List<MsMerge>,
    ) {
        clearTracks()
        clearAlbums()
        clearMerges()
        upsertTracks(tracks)
        upsertAlbums(albums)
        upsertMerges(merges)
    }

    @Transaction
    suspend fun clearAll() {
        clearTracks()
        clearAlbums()
        clearMerges()
    }
}

@Database(entities = [MsTrack::class, MsAlbum::class, MsMerge::class], version = 5, exportSchema = false)
abstract class MediastoreDb : RoomDatabase() {
    abstract fun mediastoreDao(): MediastoreDao

    companion object {
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.compileStatement("UPDATE tracks SET albumKey = ?, artistId = ? WHERE rowid = ?").use { update ->
                    db.query("SELECT rowid, album, artist, artistId, albumKey FROM tracks ORDER BY rowid").use { rows ->
                        while (rows.moveToNext()) {
                            val album = rows.getString(1)
                            val artistId = if (isUnknownArtistTag(rows.getString(2))) UNKNOWN_ARTIST_ID else rows.getString(3)
                            val albumKey = if (isUnknownAlbumTag(album)) UNKNOWN_ALBUM_ID else fileAlbumKey(album)
                            if (artistId == rows.getString(3) && albumKey == rows.getString(4)) continue
                            update.bindString(1, albumKey)
                            update.bindString(2, artistId)
                            update.bindLong(3, rows.getLong(0))
                            update.executeUpdateDelete()
                        }
                    }
                }
                db.execSQL("CREATE INDEX index_tracks_artistId ON tracks(artistId)")
            }
        }
    }
}
