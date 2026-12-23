package com.creeperof.blink

import com.creeperof.blink.data.BlinkRootShell
import com.creeperof.blink.data.FolderChildCountCache
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.ui.viewer.isEditableTextName
import com.creeperof.blink.ui.workspace.stepUpLocalPath
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V0911RootSystemRootAndSettingsPerfTest {

    @After
    fun tearDown() {
        BlinkRootShell.configureForTesting(
            shellCommands = null,
            allowNonZeroUid = false,
            disabled = false
        )
        FolderChildCountCache.invalidate(null)
    }

    @Test
    fun rootShellListsRealSystemRootAndStepsUpFromSubdirectoriesWithoutEmptyList() = runBlocking {
        BlinkRootShell.configureForTesting(
            shellCommands = listOf(listOf("sh")),
            allowNonZeroUid = true,
            disabled = false
        )
        val repo = LocalFileRepository()

        // 1. Direct entry into system root "/"
        val rootItems = repo.listDirectory(File("/"), showHidden = false)
        assertTrue("System root / should never be empty with root shell active", rootItems.isNotEmpty())
        val names = rootItems.map { it.name }.toSet()
        assertTrue("Expected /etc in root listing: $names", "etc" in names)
        assertTrue("Expected /tmp in root listing: $names", "tmp" in names)

        // Symlinked or real system directories in / (e.g. /bin, /etc) must resolve isDirectory = true
        val etcItem = rootItems.first { it.name == "etc" }
        assertTrue("/etc must be recognized as directory", etcItem.isDirectory)
        assertEquals("/etc", etcItem.path)

        val binItem = rootItems.firstOrNull { it.name == "bin" }
        if (binItem != null) {
            assertTrue("/bin (even when symlinked to /usr/bin) must resolve isDirectory = true", binItem.isDirectory)
        }

        // 2. Enter subdirectory /etc, verify non-empty, then step back up ("返回") to "/"
        val subItems = repo.listDirectory(File(etcItem.path), showHidden = false)
        assertTrue("/etc should contain entries", subItems.isNotEmpty())
        val parentPath = stepUpLocalPath(etcItem.path)
        assertEquals("/", parentPath)

        val returnedRootItems = repo.listDirectory(File(parentPath!!), showHidden = false)
        assertTrue("Returning to / must still list all root entries", returnedRootItems.size == rootItems.size)

        // 3. Drawer lazy folder tree on "/"
        val drawerRootDirs = repo.listChildDirectories(File("/"), showHidden = false)
        assertTrue("Drawer subfolder tree for / must not be empty", drawerRootDirs.isNotEmpty())
        assertTrue(drawerRootDirs.all { it.isDirectory })
    }

    @Test
    fun rootShellHandlesSymlinkDirsBrokenLinksSpecialCharsAndPreventsCommandInjection() {
        BlinkRootShell.configureForTesting(
            shellCommands = listOf(listOf("sh")),
            allowNonZeroUid = true,
            disabled = false
        )
        val tempRoot = Files.createTempDirectory("blink_v0911_root_").toFile()
        try {
            val realDataDir = File(tempRoot, "data").apply { mkdirs() }
            File(realDataDir, "sub.txt").writeText("hello")
            val hiddenDir = File(tempRoot, ".magisk").apply { mkdirs() }
            assertTrue(hiddenDir.isDirectory)

            val targetFile = File(tempRoot, "build.prop").apply { writeText("ro.blink.version=0.9.11\n") }
            val adversarialName = "-dash 'quote' 中文 | pipe \$(echo INJECTED).prop"
            File(tempRoot, adversarialName).writeText("safe=1")

            // Symlink to directory (like /sdcard -> /storage/self/primary)
            Files.createSymbolicLink(
                File(tempRoot, "sdcard").toPath(),
                realDataDir.toPath()
            )
            // Symlink to regular file
            Files.createSymbolicLink(
                File(tempRoot, "linked_build.prop").toPath(),
                targetFile.toPath()
            )
            // Broken symlink (like /charger -> /nonexistent)
            Files.createSymbolicLink(
                File(tempRoot, "charger").toPath(),
                File(tempRoot, "nonexistent_target").toPath()
            )

            val listed = BlinkRootShell.listDirectory(tempRoot.absolutePath)
            assertNotNull(listed)
            val byName = listed!!.associateBy { it.name }

            assertTrue("Regular dir must be directory", byName.getValue("data").isDirectory)
            assertTrue("Hidden dir must be listed in raw root scan", byName.getValue(".magisk").isDirectory)
            assertTrue("Symlink to directory (/sdcard) must have isDirectory = true", byName.getValue("sdcard").isDirectory)
            assertFalse("Broken symlink (/charger) must still appear with isDirectory = false", byName.getValue("charger").isDirectory)

            val linkedFile = byName.getValue("linked_build.prop")
            assertFalse(linkedFile.isDirectory)
            assertEquals("Symlink to file should report target file byte size", targetFile.length(), linkedFile.sizeBytes)

            val advItem = byName[adversarialName]
            assertNotNull("Adversarial filename with quotes/pipes/$() must be preserved verbatim", advItem)
            assertEquals(6L, advItem!!.sizeBytes)

            // Active root child count & virtual /proc skip
            assertEquals(6, BlinkRootShell.countDirectoryChildren(tempRoot.absolutePath, showHidden = false))
            assertEquals(7, BlinkRootShell.countDirectoryChildren(tempRoot.absolutePath, showHidden = true))
            assertEquals(-1, FolderChildCountCache.resolve(File("/proc"), showHidden = true))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun rootShellReadWriteStatDigestsAndSafetyGuardWorkEndToEnd() {
        BlinkRootShell.configureForTesting(
            shellCommands = listOf(listOf("sh")),
            allowNonZeroUid = true,
            disabled = false
        )
        val tempDir = Files.createTempDirectory("blink_v0911_io_").toFile()
        try {
            val newDir = File(tempDir, "adb/modules")
            assertTrue(BlinkRootShell.mkdirs(newDir.absolutePath))

            val propFile = File(newDir, "module.prop")
            val payload = "id=blink_root\nname=Blink Root Engine\nauthor=Creeper-OF\r\nbinary=\u0000\u0001\u0002".toByteArray(Charsets.UTF_8)
            assertTrue(BlinkRootShell.writeFileBytes(propFile.absolutePath, payload))

            val stat = BlinkRootShell.statSingle(propFile.absolutePath)
            assertNotNull(stat)
            assertTrue(stat!!.exists)
            assertFalse(stat.isDirectory)
            assertEquals(payload.size.toLong(), stat.sizeBytes)

            val readBack = BlinkRootShell.readFileBytes(propFile.absolutePath)
            assertNotNull(readBack)
            assertArrayEquals("Binary & CRLF bytes must round-trip bit-for-bit over persistent shell", payload, readBack)

            val digests = BlinkRootShell.computeDigests(propFile.absolutePath)
            assertNotNull(digests)
            assertEquals(32, digests!!.first.length)
            assertEquals(64, digests.second.length)

            // Hard safety guard: deleting "/" must ALWAYS be rejected
            assertFalse("BlinkRootShell must refuse to delete /", BlinkRootShell.deleteRecursively("/"))
            assertFalse("BlinkRootShell must refuse to delete ///", BlinkRootShell.deleteRecursively("///"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun nonRootFallbackStillSynthesizesReachableMountHierarchyForSlashAndStorage() = runBlocking {
        BlinkRootShell.configureForTesting(disabled = true)
        val repo = LocalFileRepository()

        val slashItems = repo.listDirectory(File("/"), showHidden = false)
        assertTrue("Even when root is unavailable, / must not be empty", slashItems.isNotEmpty())

        val storageItems = repo.listDirectory(File("/storage"), showHidden = false)
        assertTrue("Even when root is unavailable, /storage must expose emulated mount", storageItems.any { it.name == "emulated" })

        val emulatedItems = repo.listDirectory(File("/storage/emulated"), showHidden = false)
        assertTrue("Even when root is unavailable, /storage/emulated must expose user 0", emulatedItems.any { it.name == "0" })
    }

    @Test
    fun systemRootConfigExtensionsAndPathNormalizationWorkCleanly() {
        assertEquals("/", BlinkRootShell.normalizePath("/"))
        assertEquals("/", BlinkRootShell.normalizePath("///"))
        assertEquals("/system/etc", BlinkRootShell.normalizePath("//system//etc///"))

        assertTrue(isEditableTextName("build.prop", 4096L))
        assertTrue(isEditableTextName("init.rc", 8192L))
        assertTrue(isEditableTextName("hosts", 512L))
        assertTrue(isEditableTextName("fstab.qcom", 2048L))
        assertFalse(isEditableTextName("lib64.so", 4096L))
    }
}
