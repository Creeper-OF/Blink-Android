package com.creeperof.blink.data

import com.creeperof.blink.protocol.WebDavEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Calendar

class FileGroupingAndClipboardFileTest {

    @Test
    fun pinyinInitialResolver_handlesChinesePolyphonicAsciiDigitsAndSymbols() {
        assertEquals("J", PinyinInitialResolver.resolveBucket("截图_20261211_120000.png"))
        assertEquals("J", PinyinInitialResolver.resolveBucket("剪贴板_20261211_120000.txt"))
        assertEquals("T", PinyinInitialResolver.resolveBucket("图片备份"))
        assertEquals("S", PinyinInitialResolver.resolveBucket("视频素材.mp4"))
        assertEquals("W", PinyinInitialResolver.resolveBucket("文档资料.pdf"))
        assertEquals("Y", PinyinInitialResolver.resolveBucket("音乐收藏.flac"))
        assertEquals("Z", PinyinInitialResolver.resolveBucket("桌面归档.zip"))
        // Polyphonic & Level-2 Hanzi
        assertEquals("C", PinyinInitialResolver.resolveBucket("重庆出差.docx"))
        assertEquals("X", PinyinInitialResolver.resolveBucket("厦门旅拍"))
        assertEquals("X", PinyinInitialResolver.resolveBucket("鑫隆报表.xlsx"))
        assertEquals("Z", PinyinInitialResolver.resolveBucket("喆林笔记.md"))
        // Latin, digits, symbols
        assertEquals("B", PinyinInitialResolver.resolveBucket("blink-v0.9.2.apk"))
        assertEquals("0-9", PinyinInitialResolver.resolveBucket("2026年度总结.pptx"))
        assertEquals("#", PinyinInitialResolver.resolveBucket("_临时缓存.tmp"))
    }

    @Test
    fun clipboardFileNaming_avoidsSameSecondCollisionsCaseInsensitively() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 11, 22, 50, 8)
            set(Calendar.MILLISECOND, 0)
        }
        val ts = cal.timeInMillis

        val firstImg = ClipboardFileNaming.nextImageFileName(emptyList(), ts)
        assertEquals("截图_20261211_225008.png", firstImg)

        val secondImg = ClipboardFileNaming.nextImageFileName(
            listOf("截图_20261211_225008.PNG"),
            ts
        )
        assertEquals("截图_20261211_225008 (2).png", secondImg)

        val thirdImg = ClipboardFileNaming.nextImageFileName(
            listOf("截图_20261211_225008.png", "截图_20261211_225008 (2).png"),
            ts
        )
        assertEquals("截图_20261211_225008 (3).png", thirdImg)

        val firstTxt = ClipboardFileNaming.nextTextFileName(emptyList(), ts)
        assertEquals("剪贴板_20261211_225008.txt", firstTxt)

        val secondTxt = ClipboardFileNaming.nextTextFileName(listOf(firstTxt), ts)
        assertEquals("剪贴板_20261211_225008 (2).txt", secondTxt)
    }

    @Test
    fun fileListGrouper_groupsByDateTypeSizeAndInitial() {
        // Anchor: Friday, 2026-12-18 15:00:00 (mid-month Friday so Today, Yesterday, Earlier This Week, Last Week, This Month, This Year, Older are all distinct!)
        val anchorCal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 18, 15, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nowMs = anchorCal.timeInMillis
        fun timeAt(year: Int, month: Int, day: Int, hour: Int = 10): Long =
            Calendar.getInstance().apply {
                set(year, month, day, hour, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

        val entries = listOf(
            WebDavEntry("今日截图.png", "/今日截图.png", false, 2_500_000L, timeAt(2026, Calendar.DECEMBER, 18, 11)),
            WebDavEntry("昨日录音.mp3", "/昨日录音.mp3", false, 8_000_000L, timeAt(2026, Calendar.DECEMBER, 17, 9)),
            WebDavEntry("周二文档.pdf", "/周二文档.pdf", false, 500_000L, timeAt(2026, Calendar.DECEMBER, 15, 9)),
            WebDavEntry("上周备份.zip", "/上周备份.zip", false, 200_000_000L, timeAt(2026, Calendar.DECEMBER, 9, 9)),
            WebDavEntry("月初安装包.apk", "/月初安装包.apk", false, 40_000_000L, timeAt(2026, Calendar.DECEMBER, 2, 9)),
            WebDavEntry("春季视频.mp4", "/春季视频.mp4", false, 2_000_000_000L, timeAt(2026, Calendar.APRIL, 10, 9)),
            WebDavEntry("2024老文件夹", "/2024老文件夹", true, 0L, timeAt(2024, Calendar.MAY, 1, 9))
        )

        val byDate = FileListGrouper.groupRemoteEntries(entries, FileGroupMode.DATE, nowMs)
        assertEquals(
            listOf("今天", "昨天", "本周早些时候", "上周", "本月", "今年", "更早"),
            byDate.map { it.title }
        )

        val byType = FileListGrouper.groupRemoteEntries(entries, FileGroupMode.TYPE, nowMs)
        assertEquals(
            listOf("文件夹", "图像", "视频", "音频", "文档与代码", "压缩包", "应用安装包"),
            byType.map { it.title }
        )

        val byInitial = FileListGrouper.groupRemoteEntries(entries, FileGroupMode.NAME_INITIAL, nowMs)
        assertEquals(listOf("C", "J", "S", "Y", "Z", "0-9"), byInitial.map { it.title })
    }

    @Test
    fun folderTreeSizeCache_aggregatesSortsAndInvalidatesAncestors() {
        val root = Files.createTempDirectory("blink_treesize_test").toFile()
        try {
            FolderTreeSizeCache.invalidateAncestors(null)
            val smallDir = File(root, "alpha_small").apply { mkdirs() }
            val bigDir = File(root, "beta_big").apply { mkdirs() }
            val nested = File(bigDir, "sub").apply { mkdirs() }

            File(smallDir, "a.bin").writeBytes(ByteArray(1024))
            File(bigDir, "b.bin").writeBytes(ByteArray(4096))
            val deepFile = File(nested, "c.bin").apply { writeBytes(ByteArray(8192)) }

            assertEquals(1024L, FolderTreeSizeCache.computeBlocking(smallDir))
            assertEquals(12288L, FolderTreeSizeCache.computeBlocking(bigDir))
            assertEquals(8192L, FolderTreeSizeCache.computeBlocking(nested))

            // Verify SortField.SIZE sorts directories by aggregated size!
            val items = listOf(LocalFileItem.fromFile(smallDir), LocalFileItem.fromFile(bigDir))
            val sortedDesc = LocalFileRepository.sortItems(items, SortSpec(SortField.SIZE, ascending = false))
            assertEquals(listOf("beta_big", "alpha_small"), sortedDesc.map { it.name })

            // Mutating deepFile invalidates nested, bigDir, and root while leaving sibling smallDir intact!
            FolderTreeSizeCache.invalidateAncestors(deepFile.absolutePath)
            assertNull(FolderTreeSizeCache.peek(nested.absolutePath))
            assertNull(FolderTreeSizeCache.peek(bigDir.absolutePath))
            assertNotNull(FolderTreeSizeCache.peek(smallDir.absolutePath))
        } finally {
            FolderTreeSizeCache.invalidateAncestors(null)
            root.deleteRecursively()
        }
    }
}
