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

    /**
     * 只在原文不存在时插入（合并组的完整标题由 major/minor 译文合成，不是大模型直接翻的）。
     * 返回真正写进去的条目：调用方只把这些 key 放进内存缓存，避免和库里已有译文不一致。
     */
    fun insertOnly(results: Map<String, String>, targetLang: String): Map<String, String> {
        if (results.isEmpty()) return emptyMap()
        val written = LinkedHashMap<String, String>()
        val now = System.currentTimeMillis()
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                results.forEach { (source, translated) ->
                    if (source.isBlank() || translated.isBlank()) return@forEach
                    val values = ContentValues().apply {
                        put("source", source)
                        put("translated", translated)
                        put("target_lang", targetLang)
                        put("updated_ms", now)
                    }
                    val row = db.insertWithOnConflict(
                        "translations",
                        null,
                        values,
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                    if (row >= 0) written[source] = translated
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return written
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

    /** 整表条目数（所有目标语言）。局域网同步只用来展示量级。 */
    fun countAll(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM translations", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    data class MergeResult(val inserted: Int = 0, val replaced: Int = 0) {
        val added: Int get() = inserted + replaced
    }

    /**
     * 局域网同步：把对端当前语言的条目并入本机。
     *
     * - 本机没有这个原文：直接插入；
     * - 本机已有且语言相同：保留本机（冲突时永远不覆盖本机译文）；
     * - 本机已有但语言不同：用对端的当前语言条目覆盖。旧语言的缓存行对当前语言本来
     *   就不会命中，留着只会让「当前语言条目数」永远比对方少一条；界面下次翻译同一
     *   原文时也会把它覆盖掉，这里只是提前补齐。
     *
     * 返回值只用于展示/记录同步量。
     */
    fun mergeFromPeer(entries: List<Entry>): MergeResult {
        val incoming = entries
            .filter { it.source.isNotBlank() && it.translated.isNotBlank() }
            .distinctBy { it.source }
        if (incoming.isEmpty()) return MergeResult()
        var inserted = 0
        var replaced = 0
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val existing = HashMap<String, String>()
                // SQLite 变量上限 999，分批查已有条目的语言。
                incoming.map { it.source }.chunked(400).forEach { chunk ->
                    val placeholders = chunk.joinToString(",") { "?" }
                    db.rawQuery(
                        "SELECT source, target_lang FROM translations WHERE source IN ($placeholders)",
                        chunk.toTypedArray(),
                    ).use { c ->
                        while (c.moveToNext()) existing[c.getString(0)] = c.getString(1)
                    }
                }
                val now = System.currentTimeMillis()
                incoming.forEach { e ->
                    val localLang = existing[e.source]
                    val values = ContentValues().apply {
                        put("source", e.source)
                        put("translated", e.translated)
                        put("target_lang", e.targetLang)
                        put("updated_ms", if (e.updatedMs > 0L) e.updatedMs else now)
                    }
                    when {
                        localLang == null -> {
                            val row = db.insertWithOnConflict(
                                "translations",
                                null,
                                values,
                                SQLiteDatabase.CONFLICT_IGNORE,
                            )
                            if (row >= 0) inserted += 1
                        }
                        localLang == e.targetLang -> Unit // 真冲突：保留本机
                        else -> if (db.update("translations", values, "source = ?", arrayOf(e.source)) > 0) {
                            replaced += 1
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return MergeResult(inserted, replaced)
    }

    /** 数据库主文件大小（WAL 很小，管理页只做量级展示）。 */
    fun bytes(): Long = runCatching { dbFile.length() }.getOrDefault(0L)

    private companion object {
        const val DB_NAME = "song_translation.db"
    }
}
