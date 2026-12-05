package com.aurora.music.data.ebook

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubSynthesizerTest {

    private fun sampleBook(): ParsedEbook {
        val ch1 = EbookChapter(
            title = "第一章 & <测试>",
            blocks = listOf(
                EbookBlock("第一章 & <测试>", level = 1),
                EbookBlock("正文含非法控制字符\u0001，以及 & < > 转义。", level = 0),
                EbookBlock(
                    text = "跳转第二章",
                    level = 0,
                    links = listOf(EbookLink(0, 5, chapter = 1, block = 1)),
                ),
            ),
        )
        val ch2 = EbookChapter(
            title = "第二章",
            blocks = listOf(
                EbookBlock("第二章", level = 1),
                EbookBlock("目标段落", level = 0),
            ),
        )
        return ParsedEbook(
            title = "合成 & 测试",
            author = "作者 <A>",
            chapters = listOf(ch1, ch2),
            toc = listOf(
                EbookTocEntry(0, 0, "第一部分", 1),
                EbookTocEntry(0, 2, "第一节", 2),
                EbookTocEntry(1, 0, "第二部分", 1),
            ),
        )
    }

    private fun synthesize(book: ParsedEbook, cover: ByteArray?): File {
        val out = File.createTempFile("epub_synth_test", ".epub")
        EpubSynthesizer.synthesize(
            book,
            out,
            cover?.let { EpubSynthesizer.Cover(it, "jpg") },
        )
        return out
    }

    @Test
    fun mimetypeIsFirstEntryStoredAndExact() {
        val file = synthesize(sampleBook(), null)
        ZipFile(file).use { zip ->
            val entries = zip.entries().toList()
            val first = entries.first()
            assertEquals("mimetype", first.name)
            assertEquals(java.util.zip.ZipEntry.STORED, first.method)
            assertArrayEquals(
                "application/epub+zip".toByteArray(Charsets.US_ASCII),
                zip.getInputStream(first).readBytes(),
            )
        }
    }

    @Test
    fun xmlEscapingAndControlCharacterCleaning() {
        val file = synthesize(sampleBook(), null)
        ZipFile(file).use { zip ->
            val ch1 = zip.getInputStream(zip.getEntry("OEBPS/text/ch0001.xhtml")).readBytes()
                .toString(Charsets.UTF_8)
            assertTrue(ch1.contains("第一章 &amp; &lt;测试&gt;"))
            assertTrue(ch1.contains("&amp; &lt; &gt;"))
            assertFalse(ch1.contains('\u0001'))
            assertTrue(ch1.contains("<a href=\"ch0002.xhtml#b1\">跳转第二章</a>"))
        }
    }

    @Test
    fun nestedTocAndCoverAreGenerated() {
        val file = synthesize(sampleBook(), byteArrayOf(1, 2, 3, 4))
        ZipFile(file).use { zip ->
            val ncx = zip.getInputStream(zip.getEntry("OEBPS/toc.ncx")).readBytes()
                .toString(Charsets.UTF_8)
            assertTrue(ncx.contains("第一部分"))
            assertTrue(ncx.contains("第一节"))
            assertTrue(ncx.contains("text/ch0001.xhtml#b2"))
            // 第一节 是 第一部分 的嵌套 navPoint
            assertTrue(ncx.indexOf("第一节") > ncx.indexOf("第一部分"))

            val nav = zip.getInputStream(zip.getEntry("OEBPS/nav.xhtml")).readBytes()
                .toString(Charsets.UTF_8)
            assertTrue(nav.contains("<ol>"))
            assertTrue(nav.contains("text/ch0002.xhtml#b0"))

            assertNotNull(zip.getEntry("OEBPS/text/cover.xhtml"))
            assertArrayEquals(
                byteArrayOf(1, 2, 3, 4),
                zip.getInputStream(zip.getEntry("OEBPS/images/cover.jpg")).readBytes(),
            )
        }
    }

    @Test
    fun roundTripThroughEpubParser() {
        val book = sampleBook()
        val cover = byteArrayOf(9, 8, 7, 6)
        val file = synthesize(book, cover)

        val meta = EpubParser.parseMeta(file)
        assertEquals("合成 & 测试", meta.title)
        assertEquals("作者 <A>", meta.author)
        assertArrayEquals(cover, meta.cover)

        val parsed = EpubParser.parseFull(file)
        assertEquals(book.title, parsed.title)
        assertEquals(book.author, parsed.author)
        assertEquals(2, parsed.chapters.size)
        assertEquals("第一章 & <测试>", parsed.chapters[0].blocks[0].text)
        assertEquals(
            "正文含非法控制字符，以及 & < > 转义。",
            parsed.chapters[0].blocks[1].text,
        )
        assertEquals("跳转第二章", parsed.chapters[0].blocks[2].text)
        val link = parsed.chapters[0].blocks[2].links.single()
        assertEquals(1, link.chapter)
        assertEquals(1, link.block)
        assertEquals("目标段落", parsed.chapters[1].blocks[1].text)
        assertTrue(parsed.toc.any { it.title == "第一节" && it.level == 2 })
    }
}
