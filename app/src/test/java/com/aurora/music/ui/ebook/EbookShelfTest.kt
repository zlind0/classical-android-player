package com.aurora.music.ui.ebook

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class EbookShelfTest {
    @Test
    fun matchesDesktopBindingsIncludingUnsignedOverflowAndSurrogatePairs() {
        // Reference values from displayBooks in player.js.
        assertEquals(0, bindingIndex("三体"))
        assertEquals(1, bindingIndex("𠮷野家"))
        assertEquals(2, bindingIndex("The Great Gatsby"))
        assertEquals(3, bindingIndex("E"))
        assertEquals(4, bindingIndex("📚书架"))
        assertEquals(5, bindingIndex("A"))
    }

    @Test
    fun missingTitleUsesTheFilenameIncludingItsExtension() {
        assertEquals("三体", shelfTitle("三体", "/books/file.epub"))
        assertEquals("三体.epub", shelfTitle("", "/books/三体.epub"))
        assertEquals("三体.azw3", shelfTitle("", "C:\\books\\三体.azw3"))
    }

    @Test
    fun reservesBothSidePanelsBeforeFittingBooks() {
        assertEquals(1, ShelfLayout(247.dp).columns)
        assertEquals(2, ShelfLayout(248.dp).columns)
        assertEquals(2, ShelfLayout(353.dp).columns)
        assertEquals(3, ShelfLayout(354.dp).columns)
        assertEquals(3, ShelfLayout(411.dp).columns)
        assertEquals(8, ShelfLayout(960.dp).columns)
        assertEquals(42.dp, ShelfLayout(1800.dp).side)
    }
}
