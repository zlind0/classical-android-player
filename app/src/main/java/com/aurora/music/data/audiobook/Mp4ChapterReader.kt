package com.aurora.music.data.audiobook

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 读取 m4b / m4a / mp4 里的内嵌章节。
 *
 * 常见两种章节存放方式：
 * 1. QuickTime 章节轨：音轨的 `tref/chap` 指向一条文字轨，每个 sample = 一章
 *    （start 由 stts 给出，标题是 sample 数据里的 2 字节长度前缀 + 文本）；
 * 2. Nero 章节表：`moov/udta/chpl`，直接列出起点（100ns 单位）和标题（兼容 v0/v1）。
 *
 * 只做只读解析，不依赖 MediaMetadataRetriever（Android 没有章节 API）。
 * 支持 [File] 与 [FileChannel]（供 MediaStore content:// 经 ParcelFileDescriptor 使用）。
 */
object Mp4ChapterReader {

    data class Chapter(val startMs: Long, val title: String)

    private data class Box(val type: String, val start: Long, val end: Long)

    private data class Track(
        val id: Long,
        val start: Long,
        val end: Long,
        val chapterTrackId: Long?,
    )

    private const val MAX_SAMPLES = 100_000
    private const val MAX_TITLE_BYTES = 4096

    fun read(file: File): List<Chapter> = runCatching {
        RandomAccessFile(file, "r").use { raf -> read(raf.channel) }
    }.getOrDefault(emptyList())

    fun read(channel: FileChannel): List<Chapter> = runCatching {
        val reader = ChannelReader(channel)
        val fileEnd = reader.length()
        val moov = boxes(reader, 0L, fileEnd).firstOrNull { it.type == "moov" }
            ?: return@runCatching emptyList()
        val tracks = children(reader, moov, "trak").mapNotNull { parseTrack(reader, it) }
        val referenced = tracks.mapNotNull { it.chapterTrackId }.toSet()
        val chapterTrack = tracks.firstOrNull { it.id in referenced }
        val fromTrack = chapterTrack?.let { readChapterTrack(reader, it) }.orEmpty()
        val raw = if (fromTrack.isNotEmpty()) {
            fromTrack
        } else {
            children(reader, moov, "udta").flatMap { readNeroChapters(reader, it) }
        }
        raw.filter { it.startMs >= 0L }
            .sortedBy { it.startMs }
            .distinctBy { it.startMs }
    }.getOrDefault(emptyList())

    // 小包装：统一 FileChannel 的顺序/定位读取，避免每次 readByte 都要分配 ByteBuffer。
    private class ChannelReader(private val ch: FileChannel) {
        private val size = ch.size()
        private var pos = 0L
        private val scratch = ByteBuffer.allocate(8)

        fun length(): Long = size
        fun filePointer(): Long = pos
        fun seek(p: Long) { pos = p.coerceIn(0L, size) }
        fun skipBytes(n: Int) { pos = (pos + n).coerceIn(0L, size) }

        fun readFully(dst: ByteArray, off: Int = 0, len: Int = dst.size) {
            val buf = ByteBuffer.wrap(dst, off, len)
            while (buf.hasRemaining()) {
                val n = ch.read(buf, pos)
                if (n < 0) throw EOFException()
                pos += n
            }
        }

        fun read(dst: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            val buf = ByteBuffer.wrap(dst, off, len)
            val n = ch.read(buf, pos)
            if (n > 0) pos += n
            return n
        }

        fun readUnsignedByte(): Int {
            scratch.clear().limit(1)
            while (scratch.hasRemaining()) {
                val n = ch.read(scratch, pos)
                if (n < 0) throw EOFException()
                pos += n
            }
            return scratch.get(0).toInt() and 0xFF
        }

        fun readInt(): Int {
            scratch.clear().limit(4)
            while (scratch.hasRemaining()) {
                val n = ch.read(scratch, pos)
                if (n < 0) throw EOFException()
                pos += n
            }
            scratch.flip()
            return scratch.int
        }

        fun readLong(): Long {
            scratch.clear().limit(8)
            while (scratch.hasRemaining()) {
                val n = ch.read(scratch, pos)
                if (n < 0) throw EOFException()
                pos += n
            }
            scratch.flip()
            return scratch.long
        }
    }

    // ---- MP4 box 遍历 ----

    private fun boxes(reader: ChannelReader, start: Long, end: Long): List<Box> {
        val out = ArrayList<Box>()
        var pos = start
        while (pos + 8 <= end) {
            reader.seek(pos)
            val size32 = reader.readInt().toLong() and 0xFFFFFFFFL
            val type = readType(reader)
            var header = 8L
            val size = when (size32) {
                0L -> end - pos
                1L -> {
                    if (pos + 16 > end) break
                    header = 16L
                    reader.readLong()
                }
                else -> size32
            }
            if (size < header || pos + size > end) break
            out.add(Box(type, pos + header, pos + size))
            pos += size
        }
        return out
    }

    private fun readType(reader: ChannelReader): String {
        val b = ByteArray(4)
        reader.readFully(b)
        return String(b, Charsets.US_ASCII)
    }

    private fun children(reader: ChannelReader, box: Box, type: String): List<Box> =
        boxes(reader, box.start, box.end).filter { it.type == type }

    private fun child(reader: ChannelReader, box: Box, type: String): Box? =
        boxes(reader, box.start, box.end).firstOrNull { it.type == type }

    private fun readU32(reader: ChannelReader): Long = reader.readInt().toLong() and 0xFFFFFFFFL

    // ---- 轨道 ----

    private fun parseTrack(reader: ChannelReader, box: Box): Track? {
        val tkhd = child(reader, box, "tkhd") ?: return null
        reader.seek(tkhd.start)
        val version = reader.readUnsignedByte()
        reader.skipBytes(3)
        reader.skipBytes(if (version == 1) 16 else 8)
        val id = readU32(reader)
        val tref = child(reader, box, "tref")
        val chapterTrackId = tref?.let { t ->
            children(reader, t, "chap").firstOrNull()?.let { chap ->
                reader.seek(chap.start)
                readU32(reader)
            }
        }
        return Track(id, box.start, box.end, chapterTrackId)
    }

    // ---- QuickTime 文字章节轨 ----

    private fun readChapterTrack(reader: ChannelReader, track: Track): List<Chapter> {
        val trackBox = Box("trak", track.start, track.end)
        val mdia = child(reader, trackBox, "mdia") ?: return emptyList()
        val minf = child(reader, mdia, "minf") ?: return emptyList()
        val stbl = child(reader, minf, "stbl") ?: return emptyList()
        val mdhd = child(reader, mdia, "mdhd") ?: return emptyList()
        val stts = child(reader, stbl, "stts") ?: return emptyList()
        val stsz = child(reader, stbl, "stsz") ?: return emptyList()
        val stsc = child(reader, stbl, "stsc") ?: return emptyList()
        val chunks = readChunkOffsets(reader, stbl) ?: return emptyList()

        val timescale = readTimescale(reader, mdhd).takeIf { it > 0 } ?: return emptyList()

        // stsz：每章 sample 的字节数
        reader.seek(stsz.start + 4)
        val constantSize = readU32(reader)
        val sampleCount = readU32(reader).toInt()
        if (sampleCount <= 0 || sampleCount > MAX_SAMPLES) return emptyList()
        val sizes = LongArray(sampleCount)
        if (constantSize > 0) {
            sizes.fill(constantSize)
        } else {
            repeat(sampleCount) { sizes[it] = readU32(reader) }
        }

        // stts：sample 起始时间（以 timescale 为单位）
        val starts = LongArray(sampleCount)
        run {
            reader.seek(stts.start + 4)
            val entryCount = readU32(reader).toInt().coerceIn(0, MAX_SAMPLES)
            var sample = 0
            var time = 0L
            repeat(entryCount) {
                val count = readU32(reader).toInt()
                val delta = readU32(reader)
                if (count < 0 || sample + count > sampleCount) return emptyList()
                repeat(count) {
                    starts[sample++] = time
                    time += delta
                }
            }
            if (sample < sampleCount) return emptyList()
        }

        // stsc：chunk 里装多少个 sample，配合 stco/co64 得到每个 sample 的文件偏移
        val stscEntries = ArrayList<Triple<Int, Int, Int>>()
        run {
            reader.seek(stsc.start + 4)
            val entryCount = readU32(reader).toInt().coerceIn(0, MAX_SAMPLES)
            repeat(entryCount) {
                stscEntries.add(Triple(readU32(reader).toInt(), readU32(reader).toInt(), readU32(reader).toInt()))
            }
        }
        if (stscEntries.isEmpty()) return emptyList()
        val offsets = LongArray(sampleCount)
        var chunkIndex = 0
        var sampleIndex = 0
        while (sampleIndex < sampleCount && chunkIndex < chunks.size) {
            val chunkNumber = chunkIndex + 1
            val perChunk = samplesPerChunk(stscEntries, chunkNumber).coerceIn(1, 10_000)
            var offset = chunks[chunkIndex]
            repeat(perChunk) {
                if (sampleIndex >= sampleCount) return@repeat
                offsets[sampleIndex] = offset
                offset += sizes[sampleIndex]
                sampleIndex++
            }
            chunkIndex++
        }
        if (sampleIndex < sampleCount) return emptyList()

        val out = ArrayList<Chapter>(sampleCount)
        val buffer = ByteArray(MAX_TITLE_BYTES)
        for (i in 0 until sampleCount) {
            val size = sizes[i].coerceAtMost(MAX_TITLE_BYTES.toLong()).toInt()
            if (size < 2) {
                out.add(Chapter(starts[i] * 1000L / timescale, ""))
                continue
            }
            reader.seek(offsets[i])
            var read = 0
            while (read < size) {
                val n = reader.read(buffer, read, size - read)
                if (n <= 0) break
                read += n
            }
            if (read < 2) {
                out.add(Chapter(starts[i] * 1000L / timescale, ""))
                continue
            }
            val titleLen = ((buffer[0].toInt() and 0xFF) shl 8) or (buffer[1].toInt() and 0xFF)
            val titleBytes = titleLen.coerceIn(0, read - 2)
            val title = decodeText(buffer.copyOfRange(2, 2 + titleBytes)).trim()
            out.add(Chapter(starts[i] * 1000L / timescale, title))
        }
        return out
    }

    private fun samplesPerChunk(entries: List<Triple<Int, Int, Int>>, chunkNumber: Int): Int {
        var result = 1
        for ((firstChunk, perChunk, _) in entries) {
            if (firstChunk <= chunkNumber) result = perChunk else break
        }
        return result
    }

    private fun readTimescale(reader: ChannelReader, mdhd: Box): Long {
        reader.seek(mdhd.start)
        val version = reader.readUnsignedByte()
        reader.skipBytes(3)
        reader.skipBytes(if (version == 1) 16 else 8)
        return readU32(reader)
    }

    private fun readChunkOffsets(reader: ChannelReader, stbl: Box): LongArray? {
        val stco = child(reader, stbl, "stco")
        val co64 = child(reader, stbl, "co64")
        val box = stco ?: co64 ?: return null
        reader.seek(box.start + 4)
        val count = readU32(reader).toInt()
        if (count <= 0 || count > MAX_SAMPLES) return null
        val out = LongArray(count)
        for (i in 0 until count) {
            out[i] = if (co64 != null) reader.readLong() else readU32(reader)
        }
        return out
    }

    // ---- Nero chpl ----

    private fun readNeroChapters(reader: ChannelReader, udta: Box): List<Chapter> {
        val chpl = child(reader, udta, "chpl") ?: return emptyList()
        if (chpl.end - chpl.start < 8) return emptyList()
        reader.seek(chpl.start)
        val version = reader.readUnsignedByte()
        if (version != 0 && version != 1) return emptyList()
        reader.skipBytes(3) // flags
        val count = if (version == 1) {
            if (chpl.end - chpl.start < 9) return emptyList()
            reader.skipBytes(4) // reserved
            reader.readUnsignedByte()
        } else {
            readU32(reader).toInt().coerceIn(0, MAX_SAMPLES)
        }
        if (count <= 0) return emptyList()
        val out = ArrayList<Chapter>(count)
        repeat(count) {
            if (reader.filePointer() + 9 > chpl.end) return@repeat
            val start100ns = reader.readLong()
            val len = reader.readUnsignedByte()
            if (reader.filePointer() + len > chpl.end) return@repeat
            val bytes = ByteArray(len)
            reader.readFully(bytes)
            out.add(Chapter(start100ns / 10_000L, decodeText(bytes).trim()))
        }
        return out
    }

    // ---- 文本解码 ----

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, macRoman())
        }
    }

    private fun macRoman(): Charset =
        runCatching { Charset.forName("x-MacRoman") }.getOrDefault(Charsets.ISO_8859_1)
}
