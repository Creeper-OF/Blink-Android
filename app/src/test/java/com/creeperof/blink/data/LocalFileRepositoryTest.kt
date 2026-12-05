package com.creeperof.blink.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalFileRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val repo = LocalFileRepository()

    @Test
    fun createsRenamesCopiesMovesAndDeletesFiles() = runTest {
        val root = tempFolder.root
        val dirA = repo.createFolder(root, "FolderA")
        val dirB = repo.createFolder(root, "FolderB")

        val note = File(dirA, "note.txt").apply { writeText("blink") }
        val renamed = repo.renameFile(note, "note_v2.txt")
        assertTrue(renamed.exists())
        assertFalse(note.exists())

        repo.copyFiles(listOf(renamed), dirB)
        assertTrue(File(dirB, "note_v2.txt").exists())

        // Copying again creates a non-colliding copy
        repo.copyFiles(listOf(renamed), dirB)
        assertTrue(File(dirB, "note_v2 (1).txt").exists())

        repo.moveFiles(listOf(renamed), dirB)
        assertFalse(renamed.exists())
        assertTrue(File(dirB, "note_v2 (2).txt").exists())

        repo.deleteFiles(listOf(dirA))
        assertFalse(dirA.exists())
    }

    @Test
    fun zipsAndUnzipsFilesCleanly() = runTest {
        val root = tempFolder.root
        val srcDir = repo.createFolder(root, "pack")
        File(srcDir, "a.txt").writeText("alpha")
        File(srcDir, "b.txt").writeText("beta")

        val zipFile = File(root, "bundle.zip")
        repo.zipFiles(listOf(srcDir), zipFile)
        assertTrue(zipFile.exists() && zipFile.length() > 0)

        val outDir = File(root, "extracted")
        repo.unzipFile(zipFile, outDir)
        assertEquals("alpha", File(outDir, "pack/a.txt").readText())
        assertEquals("beta", File(outDir, "pack/b.txt").readText())
    }

    @Test
    fun scansCategoryFilesAndIgnoresHidden() = runTest {
        val root = tempFolder.root
        val pics = repo.createFolder(root, "Pictures")
        File(pics, "photo.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(pics, ".hidden.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(pics, "song.mp3").writeBytes(byteArrayOf(4, 5, 6))

        val images = repo.scanByCategory(root, FileCategory.IMAGE)
        assertEquals(1, images.size)
        assertEquals("photo.jpg", images[0].name)
    }
}
