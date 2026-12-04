package com.aurora.music.data.cast

import com.aurora.music.data.relay.RelayFileId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NAS 离线时，客户端只保留中继完整缓存里的条目。
 * 这里验证 wire 裁剪：音乐/电子书/有声书按 file_id 过滤，目录计数重算，
 * 视频目录和快速扫描书库整体隐藏。
 */
class RemoteLibraryCacheFilterTest {

    private fun id(kind: String, key: String): String = RelayFileId.hex(RelayFileId.of(kind, key))

    private fun wire() = RemoteLibraryWire(
        music = listOf(
            RemoteTrackWire(id = "1", title = "cached", albumId = "a"),
            RemoteTrackWire(id = "2", title = "nas-only", albumId = "a"),
        ),
        ebookRoots = listOf(
            RemoteEbookRootWire(key = "10", rootPath = "/books", displayName = "书库", bookCount = 2),
            RemoteEbookRootWire(key = "11", rootPath = "/empty", displayName = "空的", bookCount = 1),
            RemoteEbookRootWire(key = "12", displayName = "快速扫描", fastScan = true, bookCount = 50),
        ),
        ebooks = listOf(
            RemoteEbookWire(path = "/books/cached.epub", title = "cached", rootKey = "10"),
            RemoteEbookWire(path = "/books/nas.epub", title = "nas", rootKey = "10"),
        ),
        audiobooks = listOf(
            RemoteAudiobookWire(
                id = "book-a",
                title = "partly cached",
                chapters = listOf(
                    RemoteChapterWire(path = "/ab/a/01.mp3"),
                    RemoteChapterWire(path = "/ab/a/02.mp3"),
                ),
            ),
            RemoteAudiobookWire(
                id = "book-b",
                title = "nas only",
                chapters = listOf(RemoteChapterWire(path = "/ab/b/01.mp3")),
            ),
        ),
        videoRoots = listOf(RemoteVideoRootWire(key = "1", displayName = "视频", videoCount = 3)),
    )

    @Test
    fun keepsOnlyCompleteCachedEntries() {
        val ids = setOf(
            id("music", "1"),
            id("ebook", "/books/cached.epub"),
            id("audiobook", "/ab/a/02.mp3"),
        )

        val out = filterWireForCache(wire(), ids)

        assertEquals(listOf("1"), out.music.map { it.id })
        assertEquals(listOf("/books/cached.epub"), out.ebooks.map { it.path })
        // 有一章可用就保留整本，索引不变；纯 NAS 的书消失。
        assertEquals(listOf("book-a"), out.audiobooks.map { it.id })
        assertEquals(2, out.audiobooks.single().chapters.size)
        // 目录只保留仍有书的普通根目录，计数按剩余书重算。
        assertEquals(listOf("10"), out.ebookRoots.map { it.key })
        assertEquals(1, out.ebookRoots.single().bookCount)
        assertTrue(out.videoRoots.isEmpty())
    }

    @Test
    fun emptyCacheHidesEverything() {
        val out = filterWireForCache(wire(), emptySet())
        assertTrue(out.music.isEmpty())
        assertTrue(out.ebooks.isEmpty())
        assertTrue(out.audiobooks.isEmpty())
        assertTrue(out.ebookRoots.isEmpty())
        assertTrue(out.videoRoots.isEmpty())
    }

    @Test
    fun matchesChapterTracksBySharedMediaId() {
        val chapterWire = RemoteLibraryWire(
            music = listOf(
                RemoteTrackWire(
                    id = "10#0",
                    title = "Movement I",
                    albumId = "sym",
                    startMs = 0L,
                    endMs = 5000L,
                    mediaId = "f:2:shared",
                ),
                RemoteTrackWire(
                    id = "10#5000",
                    title = "Movement II",
                    albumId = "sym",
                    startMs = 5000L,
                    endMs = 10000L,
                    mediaId = "f:2:shared",
                ),
                RemoteTrackWire(
                    id = "11#0",
                    title = "Uncached",
                    albumId = "sym",
                    mediaId = "f:2:missing",
                ),
            ),
        )
        val out = filterWireForCache(chapterWire, setOf(id("music", "f:2:shared")))
        assertEquals(listOf("10#0", "10#5000"), out.music.map { it.id })
    }
}