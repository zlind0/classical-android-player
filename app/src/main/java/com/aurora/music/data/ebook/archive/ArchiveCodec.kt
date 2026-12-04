package com.aurora.music.data.ebook.archive

import com.aurora.music.data.ebook.EbookBlock
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdDictDecompress
import com.github.luben.zstd.ZstdInputStream
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * Pure in-memory decompressor and `blocks_v1` decoder for `.podbooks.db` chapter blobs.
 * Generates zero temporary files.
 */
object ArchiveCodec {

    private const val MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024L

    fun decompress(
        blob: ByteArray,
        codec: String,
        dict: ZstdDictDecompress? = null,
    ): ByteArray {
        if (blob.isEmpty()) return ByteArray(0)
        return when (codec) {
            "zstd_dict" -> {
                val frameSize = Zstd.getFrameContentSize(blob)
                if (dict != null && frameSize in 1..MAX_DECOMPRESSED_BYTES) {
                    val out = Zstd.decompress(blob, dict, frameSize.toInt())
                    if (out != null && out.size == frameSize.toInt()) return out
                }
                ZstdInputStream(ByteArrayInputStream(blob)).use { zis ->
                    if (dict != null) zis.setDict(dict)
                    zis.readBytes()
                }
            }
            "zstd" -> {
                val frameSize = Zstd.getFrameContentSize(blob)
                if (frameSize in 1..MAX_DECOMPRESSED_BYTES) {
                    val out = Zstd.decompress(blob, frameSize.toInt())
                    if (out != null && out.size == frameSize.toInt()) return out
                }
                ZstdInputStream(ByteArrayInputStream(blob)).use { it.readBytes() }
            }
            "gzip" -> GZIPInputStream(ByteArrayInputStream(blob)).use { it.readBytes() }
            "raw" -> blob
            else -> error("Unsupported archive codec: $codec")
        }
    }

    fun decodeBlocks(
        rawUtf8: ByteArray,
        contentFormat: String = "blocks_v1",
    ): List<EbookBlock> {
        if (rawUtf8.isEmpty()) return emptyList()
        val text = String(rawUtf8, Charsets.UTF_8)
        return if (contentFormat == "markdown") {
            decodeMarkdownBlocks(text)
        } else {
            decodeBlocksV1(text)
        }
    }

    fun decodeBlocksV1(text: String): List<EbookBlock> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<EbookBlock>(64)
        var start = 0
        val len = text.length
        while (start < len) {
            val nl = text.indexOf('\n', start)
            val end = if (nl < 0) len else nl
            if (end > start) {
                val first = text[start].code
                if (first in 1..6) {
                    if (end > start + 1) {
                        out.add(EbookBlock(text = text.substring(start + 1, end), level = first))
                    }
                } else {
                    out.add(EbookBlock(text = text.substring(start, end), level = 0))
                }
            }
            start = if (nl < 0) len else nl + 1
        }
        return out
    }

    private fun decodeMarkdownBlocks(text: String): List<EbookBlock> {
        val out = ArrayList<EbookBlock>(64)
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            var hashes = 0
            while (hashes < line.length && hashes < 6 && line[hashes] == '#') {
                hashes++
            }
            if (hashes in 1..6 && hashes < line.length && line[hashes] == ' ') {
                val heading = line.substring(hashes + 1).trim()
                if (heading.isNotEmpty()) {
                    out.add(EbookBlock(text = heading, level = hashes))
                    continue
                }
            }
            out.add(EbookBlock(text = line, level = 0))
        }
        return out
    }
}
