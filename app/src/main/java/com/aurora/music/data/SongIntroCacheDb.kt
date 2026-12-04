package com.aurora.music.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 歌曲介绍文本缓存：独立 SQLite 文件 `song_intro_cache.db`。
 *
 * 按曲目标题（trim 后）与介绍类型（detailed / brief）联合主键存储：
 * 同一首曲子的「详细介绍」和「过渡式简略介绍」互不覆盖。
 */
class SongIntroCacheDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, 1) {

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
        val updatedMs: Long,
    )

    /** 局域网合并结果：只统计真正新写入的条目。 */
    data class MergeResult(val added: Int = 0)

    private val writeLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _stats = MutableStateFlow(CacheStats())
    val stats: StateFlow<CacheStats> = _stats.asStateFlow()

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
                PRIMARY KEY (title, kind)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun normalizeTitleKey(title: String): String = title.trim()

    fun get(title: String, kind: IntroKind): String? {
        val key = normalizeTitleKey(title)
        if (key.isEmpty()) return null
        return readableDatabase.rawQuery(
            "SELECT content FROM song_intros WHERE title = ? AND kind = ?",
            arrayOf(key, kind.dbValue),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }

    fun put(title: String, kind: IntroKind, content: String, model: String = "") {
        val key = normalizeTitleKey(title)
        val text = content.trim()
        if (key.isEmpty() || text.isEmpty()) return
        synchronized(writeLock) {
            val values = ContentValues().apply {
                put("title", key)
                put("kind", kind.dbValue)
                put("content", text)
                put("model", model)
                put("updated_ms", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict(
                "song_intros",
                null,
                values,
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
        refreshStats()
    }

    /**
     * 把对端的介绍条目并入本机。同一标题 + 类型永远保留本机内容，
     * 只补本机没有的条目，避免同步把用户听过的旧解说覆盖掉。
     */
    fun mergeFromPeer(entries: List<Entry>): MergeResult {
        if (entries.isEmpty()) return MergeResult()
        var added = 0
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val stmt = db.compileStatement(
                    "INSERT OR IGNORE INTO song_intros(title, kind, content, model, updated_ms) " +
                        "VALUES (?, ?, ?, ?, ?)",
                )
                try {
                    val now = System.currentTimeMillis()
                    entries.forEach { entry ->
                        val key = normalizeTitleKey(entry.title)
                        val text = entry.content.trim()
                        if (key.isEmpty() || text.isEmpty()) return@forEach
                        stmt.bindString(1, key)
                        stmt.bindString(2, entry.kind.dbValue)
                        stmt.bindString(3, text)
                        stmt.bindString(4, entry.model)
                        stmt.bindLong(5, entry.updatedMs.takeIf { it > 0L } ?: now)
                        if (stmt.executeInsert() != -1L) added++
                    }
                } finally {
                    stmt.close()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        if (added > 0) refreshStats()
        return MergeResult(added)
    }

    fun clearAll() {
        synchronized(writeLock) {
            writableDatabase.delete("song_intros", null, null)
        }
        _stats.value = CacheStats()
    }

    fun all(): List<Entry> {
        val out = ArrayList<Entry>()
        readableDatabase.rawQuery(
            "SELECT title, kind, content, model, updated_ms FROM song_intros " +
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
                )
            }
        }
        return out
    }

    fun update(title: String, kind: IntroKind, content: String) {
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
                "title = ? AND kind = ?",
                arrayOf(key, kind.dbValue),
            )
        }
        refreshStats()
    }

    fun delete(title: String, kind: IntroKind) {
        val key = normalizeTitleKey(title)
        if (key.isEmpty()) return
        synchronized(writeLock) {
            writableDatabase.delete(
                "song_intros",
                "title = ? AND kind = ?",
                arrayOf(key, kind.dbValue),
            )
        }
        refreshStats()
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

    fun refreshStats() {
        runCatching { counts() }.getOrNull()?.let { _stats.value = it }
    }

    private companion object {
        const val DB_NAME = "song_intro_cache.db"
    }
}
