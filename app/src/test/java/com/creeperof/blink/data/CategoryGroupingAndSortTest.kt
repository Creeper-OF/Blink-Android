package com.creeperof.blink.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CategoryGroupingAndSortTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun groupsItemsByParentFolder() {
        val cam = tempFolder.newFolder("Camera")
        val wx = tempFolder.newFolder("WeChat")
        val f1 = File(cam, "a.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        val f2 = File(cam, "b.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val f3 = File(wx, "c.png").apply { writeBytes(byteArrayOf(4)) }

        val items = listOf(f1, f2, f3).map { LocalFileItem.fromFile(it) }
        val groups = LocalFileRepository.groupByParentFolder(items)

        assertEquals(2, groups.size)
        val byName = groups.associateBy { it.folderName }
        assertEquals(2, byName["Camera"]?.count)
        assertEquals(1, byName["WeChat"]?.count)
    }

    @Test
    fun sortsByNameSizeAndTypeAscendingAndDescending() {
        val dir = tempFolder.root
        val f1 = File(dir, "b.txt").apply { writeBytes(ByteArray(30)) }
        val f2 = File(dir, "a.png").apply { writeBytes(ByteArray(10)) }
        val f3 = File(dir, "c.apk").apply { writeBytes(ByteArray(20)) }
        val items = listOf(f1, f2, f3).map { LocalFileItem.fromFile(it) }

        assertEquals(
            listOf("a.png", "b.txt", "c.apk"),
            LocalFileRepository.sortItems(items, SortSpec(SortField.NAME, true)).map { it.name }
        )
        assertEquals(
            listOf("b.txt", "c.apk", "a.png"),
            LocalFileRepository.sortItems(items, SortSpec(SortField.SIZE, false)).map { it.name }
        )
        assertEquals(
            listOf("c.apk", "a.png", "b.txt"),
            LocalFileRepository.sortItems(items, SortSpec(SortField.TYPE, true)).map { it.name }
        )
    }

    @Test
    fun scansOverOneThousandImagesWithoutDroppingPicturesFolder() = runTest {
        val dcim = tempFolder.newFolder("DCIM", "Camera")
        val pictures = tempFolder.newFolder("Pictures")
        for (i in 1..900) {
            File(dcim, "img_$i.jpg").writeBytes(byteArrayOf(1))
        }
        File(pictures, "wallpaper.png").writeBytes(byteArrayOf(2))

        val repo = LocalFileRepository()
        val found = repo.scanByCategory(tempFolder.root, FileCategory.IMAGE)
        val groups = LocalFileRepository.groupByParentFolder(found)

        assertEquals(901, found.size)
        assertTrue(groups.any { it.folderName == "Pictures" })
        assertTrue(groups.any { it.folderName == "Camera" })
    }

    @Test
    fun lightweightBucketGroupPreservesCountCoverAndThumbnailUri() {
        val coverFile = File(tempFolder.root, "cover.jpg").apply { writeBytes(byteArrayOf(7)) }
        val uri = "content://media/external/images/media/42"
        val cover = LocalFileItem(
            file = coverFile,
            name = "cover.jpg",
            path = coverFile.absolutePath,
            isDirectory = false,
            sizeBytes = 1L,
            lastModified = 123456789L,
            contentUri = uri
        )
        val group = CategoryFolderGroup(
            folderPath = tempFolder.root.absolutePath,
            folderName = "Pictures",
            items = emptyList(),
            bucketId = "1001",
            itemCount = 342,
            latestModifiedMs = 123456789L,
            cover = cover
        )

        assertEquals(342, group.count)
        assertEquals(123456789L, group.latestModified)
        assertEquals(cover, group.coverItem)
        assertEquals(uri, cover.thumbnailModel)
        assertEquals(coverFile, LocalFileItem.fromFile(coverFile).thumbnailModel)
    }

    @Test
    fun documentCategoryExcludesXmlJsonLogNoiseAndComputesAspectRatio() = runTest {
        val docs = tempFolder.newFolder("Documents", "ringtone", "gamefree", "jly4", "l")
        File(docs, "tone.xml").writeText("<tone/>")
        File(docs, "config.json").writeText("{}")
        File(docs, "debug.log").writeText("ok")
        val realPdf = File(tempFolder.root, "report.pdf").apply { writeBytes(byteArrayOf(1, 2)) }
        val realTxt = File(tempFolder.root, "notes.txt").apply { writeText("hello") }

        val repo = LocalFileRepository()
        val found = repo.scanByCategory(tempFolder.root, FileCategory.DOCUMENT)
        val names = found.map { it.name }.toSet()

        assertTrue("report.pdf" in names)
        assertTrue("notes.txt" in names)
        assertTrue("tone.xml" !in names)
        assertTrue("config.json" !in names)
        assertTrue("debug.log" !in names)

        val tall = LocalFileItem(file = realPdf, width = 1000, height = 5000)
        val wide = LocalFileItem(file = realTxt, width = 4000, height = 1000)
        assertEquals(0.45f, tall.aspectRatio!!, 0.001f)
        assertEquals(2.2f, wide.aspectRatio!!, 0.001f)
    }
}
