package com.aurora.music.data

import com.google.gson.Gson
import java.io.File

/**
 * 目录树快照：目录路径 → 该目录的 lastModified。
 *
 * 文件的新增 / 删除 / 改名都会改变父目录的 mtime（内容改写不会，但存在性检查
 * 也不关心内容），所以启动时只要 stat 一遍目录（通常几百个），就能判断整棵树
 * 有没有变化；一致就完全跳过检查，不一致再只对变化目录里的曲目做 exists()。
 *
 * 这样避免每次冷启动对几千首曲目逐个 File.exists()。
 */
class FileTreeSnapshot(private val file: File) {
    private val gson = Gson()

    private data class Persisted(
        val version: Int = VERSION,
        val dirs: Map<String, Long> = emptyMap(),
    )

    fun load(): Map<String, Long> = runCatching {
        if (!file.isFile) return@runCatching emptyMap()
        val p = gson.fromJson(file.readText(), Persisted::class.java) ?: return@runCatching emptyMap()
        if (p.version != VERSION) emptyMap() else p.dirs
    }.getOrDefault(emptyMap())

    fun save(dirs: Map<String, Long>) {
        runCatching { file.writeText(gson.toJson(Persisted(dirs = dirs))) }
    }

    companion object {
        private const val VERSION = 1

        /** 取曲目所在目录；没有 `/` 或为空时返回 ""。 */
        fun dirOf(path: String): String =
            if (path.contains('/')) path.substringBeforeLast('/') else ""

        /** 由一组曲目路径生成「目录 → mtime」快照（每个目录只 stat 一次）。 */
        fun build(paths: Collection<String>): Map<String, Long> {
            val dirs = HashSet<String>()
            for (p in paths) {
                if (p.isBlank()) continue
                val d = dirOf(p)
                if (d.isNotEmpty()) dirs.add(d)
            }
            return dirs.associateWith { runCatching { File(it).lastModified() }.getOrDefault(0L) }
        }

        /** 快照里 mtime 已经变化的目录（含整个目录被删掉的情况）。 */
        fun changedDirs(snapshot: Map<String, Long>): Set<String> =
            snapshot.filter { (dir, mtime) ->
                runCatching { File(dir).lastModified() }.getOrDefault(0L) != mtime
            }.keys
    }
}
