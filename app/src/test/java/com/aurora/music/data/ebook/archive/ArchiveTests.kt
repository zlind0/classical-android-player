package com.aurora.music.data.ebook.archive

import com.aurora.music.data.ebook.EbookBlock
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveTests {

    @Test
    fun `decodeBlocksV1 parses heading levels and paragraph blocks`() {
        val raw = listOf(
            "\u0002第一章 初遇",
            "第一段正文内容，里面包含很多文字描述。",
            "",
            "\u0003第一节",
            "第二段正文内容。",
        ).joinToString("\n")

        val blocks = ArchiveCodec.decodeBlocksV1(raw)
        assertEquals(4, blocks.size)

        assertEquals(2, blocks[0].level)
        assertEquals("第一章 初遇", blocks[0].text)

        assertEquals(0, blocks[1].level)
        assertEquals("第一段正文内容，里面包含很多文字描述。", blocks[1].text)

        assertEquals(3, blocks[2].level)
        assertEquals("第一节", blocks[2].text)

        assertEquals(0, blocks[3].level)
        assertEquals("第二段正文内容。", blocks[3].text)
    }

    @Test
    fun `decodeBlocks falls back cleanly for markdown format`() {
        val md = "## 标题\n正文第一段。\n\n正文第二段。".toByteArray(Charsets.UTF_8)
        val blocks = ArchiveCodec.decodeBlocks(md, contentFormat = "markdown")
        assertEquals(3, blocks.size)
        assertEquals(2, blocks[0].level)
        assertEquals("标题", blocks[0].text)
        assertEquals(0, blocks[1].level)
        assertEquals("正文第一段。", blocks[1].text)
    }

    @Test
    fun `decompressGzip round-trips compressed payload`() {
        val original = "中文测试段落内容。\n".repeat(20).toByteArray(Charsets.UTF_8)
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(original) }
        val decoded = ArchiveCodec.decompress(
            blob = baos.toByteArray(),
            codec = "gzip",
            dict = null,
        )
        assertEquals(original.toList(), decoded.toList())
    }

    @Test
    fun `archive URI and hex helpers format and parse hashes`() {
        val hash = "0123456789abcdef".repeat(4)
        val path = archiveBookPath(hash.uppercase())
        assertEquals("archive://$hash", path)
        assertTrue(isArchiveBookPath(path))
        assertEquals(hash, archiveBookHash(path))
        assertNull(archiveBookHash("archive://short"))
        assertFalse(isArchiveBookPath("/sdcard/book.epub"))
        assertTrue(isArchiveFile("/storage/lib_001.podbooks.db"))
        assertFalse(isArchiveFile("/storage/book.epub"))

        val bytes = hexToBytes("00ff10ab")
        assertNotNull(bytes)
        assertEquals("00ff10ab", bytes!!.toHexLower())
        assertNull(hexToBytes("0ab"))
    }

    @Test
    fun `ArchiveFeedFilter accepts clean section and rejects banned or short or url sections`() {
        val goodParagraph = "清晨的雾气缓缓散开，河面上浮起一层淡淡的微光，远处的钟声沉稳地响了三下，提醒着早起的旅人。"
        val cleanBlocks = listOf(EbookBlock("第一章 启程", level = 1)) +
            List(12) { idx -> EbookBlock("$goodParagraph 第${idx + 1}节", level = 0) }

        assertTrue(ArchiveFeedFilter.accepts("第一章 启程", cleanBlocks, 3))
        assertFalse(ArchiveFeedFilter.accepts("第一章 启程", cleanBlocks, 0)) // heading itself
        assertFalse(ArchiveFeedFilter.accepts("版权信息", cleanBlocks, 3))
        assertFalse(ArchiveFeedFilter.accepts("目录", cleanBlocks, 3))

        val pick = ArchiveFeedFilter.pickBlock("第一章 启程", cleanBlocks, Random(42), maxAttempts = 10)
        assertNotNull(pick)
        assertTrue(pick!!.first in 1..12)
        assertTrue(pick.second in 0 until cleanBlocks[pick.first].text.length)

        val shortSection = listOf(EbookBlock("短章", level = 1)) +
            List(5) { EbookBlock(goodParagraph, level = 0) }
        assertFalse(ArchiveFeedFilter.accepts("短章", shortSection, 2))

        val urlBlocks = cleanBlocks.toMutableList().apply {
            this[4] = EbookBlock("更多资料请访问 https://example.com/notes 查看详情。", level = 0)
        }
        assertFalse(ArchiveFeedFilter.accepts("第一章 启程", urlBlocks, 3))

        val footnoteBlocks = listOf(EbookBlock("正文", level = 1)) +
            (1..12).map { i -> EbookBlock("[$i] 这是一条很长的注释内容，用于验证连续脚注过滤规则。", level = 0) }
        assertFalse(ArchiveFeedFilter.accepts("正文", footnoteBlocks, 5))
    }
}
