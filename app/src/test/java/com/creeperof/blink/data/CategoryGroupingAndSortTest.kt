package com.creeperof.blink.data

import org.junit.Assert.assertEquals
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
}
