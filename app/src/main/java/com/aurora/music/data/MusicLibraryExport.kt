package com.aurora.music.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aurora.music.model.Song
import com.aurora.titlemerge.MergeInput
import com.aurora.titlemerge.MergedRow
import com.aurora.titlemerge.mergeTracks
import java.io.File

/** Writes a portable SQLite snapshot of tracks and their composition membership. */
internal fun exportMusicLibrary(
    context: Context,
    source: SupportSQLiteDatabase,
    fromFiles: Boolean,
    destination: Uri,
    roots: List<MusicRoot>,
    maxNoiseWords: Int,
) {
    val snapshot = File.createTempFile("music-library-", ".sqlite", context.cacheDir)
    try {
        val id = if (fromFiles) "key" else "mediaId"
        val path = if (fromFiles) "path" else "dataPath"
        val enabledRoots = roots.filter { it.enabled }.map { it.id }.toSet()
        val rootColumn = if (fromFiles) ", rootId" else ""
        SQLiteDatabase.openOrCreateDatabase(snapshot, null).use { output ->
            output.execSQL("PRAGMA user_version = 2")
            output.execSQL("""
                CREATE TABLE tracks (
                    id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, artist TEXT NOT NULL,
                    album TEXT NOT NULL, album_key TEXT NOT NULL, composer TEXT NOT NULL,
                    genre TEXT NOT NULL, path TEXT NOT NULL, duration_sec INTEGER NOT NULL,
                    disc_number INTEGER NOT NULL, track_number INTEGER NOT NULL,
                    clip_start_ms INTEGER NOT NULL, clip_end_ms INTEGER NOT NULL
                )
            """.trimIndent())
            output.beginTransaction()
            try {
                output.compileStatement("INSERT INTO tracks VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .use { insert ->
                        source.beginTransactionNonExclusive()
                        try {
                            source.query("""
                                SELECT $id, title, artist, album, albumKey, composer, genre, $path,
                                    durationSec, discNumber, trackNumber, clipStartMs, clipEndMs$rootColumn
                                FROM tracks WHERE available = 1
                            """.trimIndent()).use { rows ->
                                while (rows.moveToNext()) {
                                    if (fromFiles && rows.getLong(13) !in enabledRoots) continue
                                    for (column in 0..7) insert.bindString(column + 1, rows.getString(column))
                                    for (column in 8..12) insert.bindLong(column + 1, rows.getLong(column))
                                    insert.executeInsert()
                                }
                            }
                            source.setTransactionSuccessful()
                        } finally {
                            source.endTransaction()
                        }
                    }
                output.execSQL("CREATE INDEX tracks_album ON tracks (album_key, disc_number, track_number)")
                writeAlbumEntries(output, fromFiles, roots, maxNoiseWords)
                output.setTransactionSuccessful()
            } finally {
                output.endTransaction()
            }
        }
        checkNotNull(context.contentResolver.openOutputStream(destination, "wt")).use { output ->
            snapshot.inputStream().use { it.copyTo(output) }
        }
    } finally {
        snapshot.delete()
    }
}

private fun writeAlbumEntries(
    output: SQLiteDatabase,
    fromFiles: Boolean,
    roots: List<MusicRoot>,
    maxNoiseWords: Int,
) {
    output.execSQL("CREATE TABLE compositions (id INTEGER PRIMARY KEY, title TEXT NOT NULL)")
    output.execSQL("""
        CREATE TABLE album_entries (
            track_id TEXT PRIMARY KEY NOT NULL, position INTEGER NOT NULL,
            composition_id INTEGER, movement_title TEXT NOT NULL
        )
    """.trimIndent())
    val comparator = albumTrackComparator(pathFirst = fromFiles).thenBy { it.id }
    val songs = ArrayList<Song>()
    output.compileStatement("INSERT INTO compositions (title) VALUES (?)").use { composition ->
        output.compileStatement("INSERT INTO album_entries VALUES (?, ?, ?, ?)").use { entry ->
            fun addEntry(song: Song, position: Int, compositionId: Long?, movementTitle: String) {
                entry.bindString(1, song.id)
                entry.bindLong(2, position.toLong())
                if (compositionId == null) entry.bindNull(3) else entry.bindLong(3, compositionId)
                entry.bindString(4, movementTitle)
                entry.executeInsert()
            }

            fun flushAlbum() {
                if (songs.isEmpty()) return
                songs.sortWith(comparator)
                if (songs.size < 2 || (fromFiles && !mergeEnabledFor(roots, songs))) {
                    songs.forEachIndexed { index, song -> addEntry(song, index, null, "") }
                } else {
                    val rows = mergeTracks(songs.map { MergeInput(it.id, it.title) }, maxNoiseWords)
                    for (row in rows) {
                        when (row) {
                            is MergedRow.Single -> addEntry(songs[row.index], row.index, null, "")
                            is MergedRow.Group -> {
                                composition.bindString(1, row.major)
                                val compositionId = composition.executeInsert()
                                for (item in row.items) {
                                    addEntry(songs[item.index], item.index, compositionId, item.minor)
                                }
                            }
                        }
                    }
                }
                songs.clear()
            }

            output.rawQuery("""
                SELECT album_key, id, title, path, disc_number, track_number, clip_start_ms
                FROM tracks WHERE album_key NOT IN ('', ?) ORDER BY album_key
            """.trimIndent(), arrayOf(UNKNOWN_ALBUM_ID)).use { rows ->
                var albumKey = ""
                while (rows.moveToNext()) {
                    val key = rows.getString(0)
                    if (key != albumKey) {
                        flushAlbum()
                        albumKey = key
                    }
                    songs.add(Song(
                        id = rows.getString(1),
                        title = rows.getString(2),
                        path = rows.getString(3),
                        discNumber = rows.getInt(4),
                        trackNumber = rows.getInt(5),
                        clipStartMs = rows.getLong(6),
                        artist = "",
                        album = "",
                        artworkUrl = "",
                        durationSec = 0,
                    ))
                }
                flushAlbum()
            }
        }
    }
    output.execSQL("CREATE INDEX album_entries_composition ON album_entries (composition_id, position)")
}
