package com.aurora.music.data.ebook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EbookRecentsPolicyTest {

    private fun book(path: String) = EbookBook(path = path, title = path, author = "")

    @Test
    fun pinnedBooksDoNotConsumeRecentLimit() {
        val pinned = listOf(book("archive://a"), book("archive://b"))
        val recents = (1..5).map { book("/shelf/$it.epub") }
        val display = EbookRecentsPolicy.displayOrder(pinned, recents, 3)
        assertEquals(5, display.size)
        assertEquals(listOf("archive://a", "archive://b"), display.take(2).map { it.path })
        assertEquals(listOf("/shelf/1.epub", "/shelf/2.epub", "/shelf/3.epub"), display.drop(2).map { it.path })
    }

    @Test
    fun cloudCacheAndDownloadPathsAreNeverVisible() {
        assertFalse(EbookRecentsPolicy.isVisibleInRecents("/data/files/remote_ebooks/a.epub", rootId = 1, inShelf = false))
        assertFalse(EbookRecentsPolicy.isVisibleInRecents("/data/files/remote_downloads/b.epub", rootId = 1, inShelf = true))
    }

    @Test
    fun shelfScannedAndArchiveBooksAreVisible() {
        assertTrue(EbookRecentsPolicy.isVisibleInRecents("/data/files/ebooks/shelf/a.epub", rootId = -1, inShelf = true))
        assertTrue(EbookRecentsPolicy.isVisibleInRecents("/storage/emulated/0/Books/b.epub", rootId = 42, inShelf = false))
        assertTrue(EbookRecentsPolicy.isVisibleInRecents("archive://${"a".repeat(64)}", rootId = -2, inShelf = false))
        assertFalse(EbookRecentsPolicy.isVisibleInRecents("/data/files/orphan.epub", rootId = -1, inShelf = false))
    }
}
