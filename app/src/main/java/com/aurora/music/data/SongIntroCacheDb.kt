package com.aurora.music.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 歌曲介绍文本缓存：独立 SQLite 文件 `song_intro_cache.db`。
 *
 * Cache entries retain their display title and use a separate identity to disambiguate recordings.
 */
class SongIntroCacheDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, 3) {

    data class CacheStats(
        val detailed: Int = 0,
        val brief: Int = 0,
    ) {
        val total: Int get() = detailed + brief
    }

    data class Entry(
        val title: String,
        val kind: IntroKind,
        val content: String,
        val model: String,
        val updatedMs: Long = 0,
        val requestId: String? = null,
        val requestTitle: String? = null,
        val movementTitle: String? = null,
        val movementIndex: Int? = null,
        val identity: String = "",
    )

    /** 局域网合并结果：只统计真正新写入的条目。 */
    data class MergeResult(val added: Int = 0)

    private val writeLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _stats = MutableStateFlow(CacheStats())
    val stats: StateFlow<CacheStats> = _stats.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    init {
        scope.launch { refreshStats() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE song_intros(
                title      TEXT NOT NULL,
                kind       TEXT NOT NULL,
                content    TEXT NOT NULL,
                model      TEXT NOT NULL DEFAULT '',
                updated_ms INTEGER NOT NULL,
                request_id TEXT,
                request_title TEXT,
                movement_title TEXT,
                movement_index INTEGER,
                identity TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (title, kind, identity)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE song_intros ADD COLUMN request_id TEXT")
            db.execSQL("ALTER TABLE song_intros ADD COLUMN request_title TEXT")
            db.execSQL("ALTER TABLE song_intros ADD COLUMN movement_title TEXT")
            db.execSQL("ALTER TABLE song_intros ADD COLUMN movement_index INTEGER")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE song_intros RENAME TO song_intros_legacy")
            onCreate(db)
            db.execSQL(
                """INSERT INTO song_intros
                    (title, kind, content, model, updated_ms, request_id, request_title, movement_title, movement_index)
                   SELECT title, kind, content, model, updated_ms, request_id, request_title, movement_title, movement_index
                   FROM song_intros_legacy""",
            )
            db.execSQL("DROP TABLE song_intros_legacy")
        }
    }

    fun normalizeTitleKey(title: String): String = title.trim()

    fun get(title: String, kind: IntroKind, identity: String): String? {
        val key = normalizeTitleKey(title)
        if (key.isEmpty()) return null
        return readableDatabase.rawQuery(
            "SELECT content FROM song_intros WHERE title = ? AND kind = ? AND identity = ?",
            arrayOf(key, kind.dbValue, identity),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }

    fun putRequest(title: String, entries: List<Entry>) {
        val requestId = UUID.randomUUID().toString()
        writeEntries(
            entries.map { it.copy(requestId = requestId, requestTitle = title) },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /** 同一标题和类型保留本机内容，只补本机缺失的缓存。 */
    fun mergeFromPeer(entries: List<Entry>): MergeResult =
        MergeResult(writeEntries(entries, SQLiteDatabase.CONFLICT_IGNORE))

    private fun writeEntries(entries: List<Entry>, conflict: Int): Int {
        if (entries.isEmpty()) return 0
        var written = 0
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val now = System.currentTimeMillis()
                for (entry in entries) {
                    val key = normalizeTitleKey(entry.title)
                    val text = entry.content.trim()
                    if (key.isEmpty() || text.isEmpty()) continue
                    val values = ContentValues().apply {
                        put("title", key)
                        put("kind", entry.kind.dbValue)
                        put("identity", entry.identity)
                        put("content", text)
                        put("model", entry.model)
                        put("updated_ms", entry.updatedMs.takeIf { it > 0L } ?: now)
                        put("request_id", entry.requestId)
                        put("request_title", entry.requestTitle)
                        put("movement_title", entry.movementTitle)
                        put("movement_index", entry.movementIndex)
                    }
                    if (db.insertWithOnConflict("song_intros", null, values, conflict) != -1L) written++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        if (written > 0) notifyChanged()
        return written
    }

    fun clearAll() {
        synchronized(writeLock) {
            writableDatabase.delete("song_intros", null, null)
        }
        notifyChanged()
    }

    fun all(): List<Entry> {
        val out = ArrayList<Entry>()
        readableDatabase.rawQuery(
            "SELECT title, kind, content, model, updated_ms, request_id, request_title, movement_title, movement_index, identity FROM song_intros " +
                "ORDER BY updated_ms DESC, title COLLATE NOCASE",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val kind = if (c.getString(1) == IntroKind.BRIEF.dbValue) {
                    IntroKind.BRIEF
                } else {
                    IntroKind.DETAILED
                }
                out += Entry(
                    title = c.getString(0),
                    kind = kind,
                    content = c.getString(2),
                    model = c.getString(3),
                    updatedMs = c.getLong(4),
                    requestId = c.getString(5),
                    requestTitle = c.getString(6),
                    movementTitle = c.getString(7),
                    movementIndex = if (c.isNull(8)) null else c.getInt(8),
                    identity = c.getString(9),
                )
            }
        }
        return out
    }

    fun update(title: String, kind: IntroKind, content: String, identity: String) {
        val key = normalizeTitleKey(title)
        val text = content.trim()
        if (key.isEmpty() || text.isEmpty()) return
        synchronized(writeLock) {
            val values = ContentValues().apply {
                put("content", text)
                put("updated_ms", System.currentTimeMillis())
            }
            writableDatabase.update(
                "song_intros",
                values,
                "title = ? AND kind = ? AND identity = ?",
                arrayOf(key, kind.dbValue, identity),
            )
        }
        notifyChanged()
    }

    fun delete(title: String, kind: IntroKind, identity: String) {
        val key = normalizeTitleKey(title)
        if (key.isEmpty()) return
        synchronized(writeLock) {
            writableDatabase.delete(
                "song_intros",
                "title = ? AND kind = ? AND identity = ?",
                arrayOf(key, kind.dbValue, identity),
            )
        }
        notifyChanged()
    }

    fun counts(): CacheStats {
        var detailed = 0
        var brief = 0
        readableDatabase.rawQuery(
            "SELECT kind, COUNT(*) FROM song_intros GROUP BY kind",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                when (c.getString(0)) {
                    IntroKind.DETAILED.dbValue -> detailed = c.getInt(1)
                    IntroKind.BRIEF.dbValue -> brief = c.getInt(1)
                }
            }
        }
        return CacheStats(detailed = detailed, brief = brief)
    }

    private fun notifyChanged() {
        refreshStats()
        _revision.update { it + 1 }
    }

    fun refreshStats() {
        runCatching { counts() }.getOrNull()?.let { _stats.value = it }
    }

    private companion object {
        const val DB_NAME = "song_intro_cache.db"
    }
}
