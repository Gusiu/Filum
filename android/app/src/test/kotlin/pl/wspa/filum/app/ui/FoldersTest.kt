package pl.wspa.filum.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * What the Folders screen says about each item: whether the scan leaves it out, and why. The
 * screen asks the rules the scan applies, so the two cannot disagree unnoticed.
 */
class FoldersTest {

    private val excluded = setOf("DCIM/Camera", "Documents/old.pdf")

    @Test
    fun `an item the person excluded is theirs to include again`() {
        assertEquals(Exclusion.OWN, exclusionOf("DCIM/Camera", isDirectory = true, excluded))
        assertEquals(Exclusion.OWN, exclusionOf("Documents/old.pdf", isDirectory = false, excluded))
    }

    @Test
    fun `what lies in an excluded folder is excluded with it`() {
        assertEquals(Exclusion.BY_FOLDER, exclusionOf("DCIM/Camera/IMG_0001.JPG", isDirectory = false, excluded))
        assertEquals(Exclusion.BY_FOLDER, exclusionOf("DCIM/Camera/2026", isDirectory = true, excluded))
    }

    @Test
    fun `a sibling whose name only begins the same is not excluded`() {
        assertEquals(Exclusion.NONE, exclusionOf("DCIM/Camera2", isDirectory = true, excluded))
        assertEquals(Exclusion.NONE, exclusionOf("Documents/old.pdf.bak", isDirectory = false, excluded))
    }

    @Test
    fun `what the scan always skips shows as always skipped`() {
        assertEquals(Exclusion.ALWAYS, exclusionOf("Android/data", isDirectory = true, emptySet()))
        assertEquals(Exclusion.ALWAYS, exclusionOf("DCIM/.thumbnails", isDirectory = true, emptySet()))
        assertEquals(Exclusion.ALWAYS, exclusionOf("Pictures/.thumbnails/1.jpg", isDirectory = false, emptySet()))
        assertEquals(Exclusion.ALWAYS, exclusionOf("DCIM/Camera/.trashed-1-IMG.JPG", isDirectory = false, emptySet()))
    }

    @Test
    fun `Android media and ordinary items are in the backup`() {
        assertEquals(Exclusion.NONE, exclusionOf("Android/media", isDirectory = true, emptySet()))
        assertEquals(Exclusion.NONE, exclusionOf("DCIM/Camera/IMG_0001.JPG", isDirectory = false, emptySet()))
    }

    @Test
    fun `inside an excluded folder the person's exclusion is the reason shown`() {
        assertEquals(Exclusion.BY_FOLDER, exclusionOf("DCIM/Camera/.thumbnails", isDirectory = true, excluded))
    }

    private fun folder(path: String, itemCount: Int) = FolderItem(
        path, path.substringAfterLast('/'), "/storage/emulated/0/$path",
        isDirectory = true, itemCount = itemCount, size = 0,
    )

    @Test
    fun `a folder reads as the number of items it holds`() {
        assertEquals("1 item", detail(folder("Music", 1), Exclusion.NONE))
        assertEquals("12 items", detail(folder("Music", 12), Exclusion.NONE))
        assertEquals("unavailable", detail(folder("Music", -1), Exclusion.NONE))
    }

    @Test
    fun `only a top-level folder not yet excluded is suggested`() {
        assertEquals("3 items - often worth skipping", detail(folder("Download", 3), Exclusion.NONE))
        assertEquals("3 items", detail(folder("Documents/Download", 3), Exclusion.NONE))
        assertEquals("3 items", detail(folder("Download", 3), Exclusion.OWN))
    }

    @Test
    fun `the reason an item is left out follows what it holds`() {
        assertEquals("3 items - in an excluded folder", detail(folder("DCIM/Camera/2026", 3), Exclusion.BY_FOLDER))

        // Below 1024 bytes formatBytes prints whole bytes, so the text does not depend on the locale.
        val file = FolderItem(
            "Android/data/x", "x", "/storage/emulated/0/Android/data/x",
            isDirectory = false, itemCount = 0, size = 512,
        )
        assertEquals("512 B - always skipped", detail(file, Exclusion.ALWAYS))
    }
}
