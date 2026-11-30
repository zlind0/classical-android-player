package com.aurora.music.data.llm

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/**
 * 曲库元数据翻译缓存：单独一个 SQLite 文件 `song_translation.db`。
 *
 * 一行 = 一条原文 → 译文。原文是主键；目标语言只参与命中判断，不参与主键。
 * 换目标语言后同一原文会重译并覆盖旧译文，和「每个原文都是 key」的约定一致。
 */
class SongTranslationDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, 1) {

    data class Entry(
        val source: String,
        val translated: String,
        val targetLang: String,
        val updatedMs: Long,
    )

    private val dbFile: File = context.getDatabasePath(DB_NAME)
    private val writeLock = Any()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE translations(
                source       TEXT PRIMARY KEY,
                translated   TEXT NOT NULL,
                target_lang  TEXT NOT NULL,
                updated_ms   INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_translations_lang ON translations(target_lang)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** 只返回目标语言匹配的译文；语言不同视为未命中。 */
    fun lookupBatch(sources: List<String>, targetLang: String): Map<String, String> {
        if (sources.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        // SQLite 变量上限 999，分批查。
        sources.chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.toTypedArray() + targetLang
            readableDatabase.rawQuery(
                "SELECT source, translated FROM translations " +
                    "WHERE source IN ($placeholders) AND target_lang = ?",
                args,
            ).use { c ->
                while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
            }
        }
        return out
    }

    fun upsert(results: Map<String, String>, targetLang: String) {
        if (results.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(writeLock) {
            writableDatabase.beginTransaction()
            try {
                results.forEach { (source, translated) ->
                    if (source.isBlank() || translated.isBlank()) return@forEach
                    val values = ContentValues().apply {
                        put("source", source)
                        put("translated", translated)
                        put("target_lang", targetLang)
                        put("updated_ms", now)
                    }
                    writableDatabase.insertWithOnConflict(
                        "translations",
                        null,
                        values,
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
                writableDatabase.setTransactionSuccessful()
            } finally {
                writableDatabase.endTransaction()
            }
        }
    }

    fun all(targetLang: String): List<Entry> {
        val out = ArrayList<Entry>()
        readableDatabase.rawQuery(
            "SELECT source, translated, target_lang, updated_ms FROM translations " +
                "WHERE target_lang = ? ORDER BY source COLLATE NOCASE",
            arrayOf(targetLang),
        ).use { c ->
            while (c.moveToNext()) {
                out += Entry(
                    source = c.getString(0),
                    translated = c.getString(1),
                    targetLang = c.getString(2),
                    updatedMs = c.getLong(3),
                )
            }
        }
        return out
    }

    fun update(source: String, translated: String, targetLang: String) {
        if (source.isBlank() || translated.isBlank()) return
        synchronized(writeLock) {
            writableDatabase.update(
                "translations",
                ContentValues().apply {
                    put("translated", translated)
                    put("target_lang", targetLang)
                    put("updated_ms", System.currentTimeMillis())
                },
                "source = ?",
                arrayOf(source),
            )
        }
    }

    fun delete(source: String) {
        synchronized(writeLock) {
            writableDatabase.delete("translations", "source = ?", arrayOf(source))
        }
    }

    fun clearAll() {
        synchronized(writeLock) {
            writableDatabase.delete("translations", null, null)
        }
    }

    fun count(targetLang: String): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM translations WHERE target_lang = ?",
            arrayOf(targetLang),
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** 数据库主文件大小（WAL 很小，管理页只做量级展示）。 */
    fun bytes(): Long = runCatching { dbFile.length() }.getOrDefault(0L)

    private companion object {
        const val DB_NAME = "song_translation.db"
    }
}
