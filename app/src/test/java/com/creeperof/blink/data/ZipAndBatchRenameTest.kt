package com.creeperof.blink.data

import com.creeperof.blink.ui.components.BatchRenameMode
import com.creeperof.blink.ui.components.BatchRenamePlanner
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipAndBatchRenameTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun listsZipHierarchyAndExtractsSingleEntry() = runTest {
        val zipFile = File(tempFolder.root, "sample.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("docs/readme.txt"))
            zos.write("hello blink".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("docs/sub/note.md"))
            zos.write("# title".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("cover.jpg"))
            zos.write(byteArrayOf(1, 2, 3))
            zos.closeEntry()
        }

        val rootEntries = ZipArchiveBrowser.listZipDirectory(zipFile, "")
        assertEquals(listOf("docs", "cover.jpg"), rootEntries.map { it.name })
        assertTrue(rootEntries[0].isDirectory)

        val docsEntries = ZipArchiveBrowser.listZipDirectory(zipFile, "docs")
        assertEquals(listOf("sub", "readme.txt"), docsEntries.map { it.name })

        val extracted = File(tempFolder.root, "out/readme.txt")
        ZipArchiveBrowser.extractEntryToFile(zipFile, "docs/readme.txt", extracted)
        assertEquals("hello blink", extracted.readText())
    }

    @Test
    fun batchRenamePlannerHandlesPrefixReplaceAndSequence() {
        val f1 = File(tempFolder.root, "photo_a.jpg").apply { writeBytes(byteArrayOf(1)) }
        val f2 = File(tempFolder.root, "photo_b.png").apply { writeBytes(byteArrayOf(2)) }

        val pref = BatchRenamePlanner.plan(listOf(f1, f2), BatchRenameMode.PREFIX_SUFFIX, "2026_", "_hd")
        assertEquals(listOf("2026_photo_a_hd.jpg", "2026_photo_b_hd.png"), pref.map { it.newName })

        val rep = BatchRenamePlanner.plan(listOf(f1, f2), BatchRenameMode.FIND_REPLACE, "photo", "img")
        assertEquals(listOf("img_a.jpg", "img_b.png"), rep.map { it.newName })

        val seq = BatchRenamePlanner.plan(listOf(f1, f2), BatchRenameMode.SEQUENCE, "Trip", "")
        assertEquals(listOf("Trip_001.jpg", "Trip_002.png"), seq.map { it.newName })
    }
}
