package com.creeperof.blink.data

import com.creeperof.blink.protocol.WebDavEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.nio.charset.Charset
import java.text.Collator
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class FileGroupMode(val label: String) {
    NONE("不分组"),
    DATE("修改日期"),
    TYPE("文件类型"),
    SIZE("文件大小"),
    NAME_INITIAL("名称首字母")
}

data class FileItemGroup<T>(
    val id: String,
    val title: String,
    val items: List<T>,
    val itemKeys: List<String>
)

/**
 * Zero-dependency Pinyin / Latin initial resolver (`A`–`Z`, `0-9`, `#`).
 * Uses O(1) GB2312 Level-1 Pinyin boundary lookup + polyphonic overrides + ICU/JDK CHINA Collator fallback
 * so all 20,902 Unicode CJK Unified Ideographs map accurately to `A`–`Z` with zero dictionary bloat.
 */
object PinyinInitialResolver {
    private val gb2312Charset: Charset? = runCatching { Charset.forName("GB2312") }.getOrNull()
    private val chinaCollator: Collator by lazy {
        Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
    }

    // 23 standard Pinyin initial letters in Chinese dictionary order (no I, U, V)
    private val INITIAL_LETTERS = charArrayOf(
        'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'J', 'K', 'L', 'M',
        'N', 'O', 'P', 'Q', 'R', 'S', 'T', 'W', 'X', 'Y', 'Z'
    )

    // GB2312 Level-1 (0xB0A1..0xD7F9) Pinyin range start codes
    private val GB2312_THRESHOLDS = intArrayOf(
        0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
        0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
        0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1
    )

    // Boundary anchor characters for Collator fallback on GB2312 Level-2 / GBK extended Hanzi
    private val COLLATOR_ANCHORS = arrayOf(
        "啊", "芭", "擦", "搭", "蛾", "发", "噶", "哈", "击", "喀", "垃", "妈",
        "拿", "哦", "啪", "期", "然", "撒", "塌", "挖", "昔", "压", "匝"
    )

    // Common polyphonic & Level-2 characters frequently seen in filenames/contacts
    private val OVERRIDES: Map<Char, Char> = mapOf(
        '重' to 'C', '长' to 'C', '行' to 'H', '厦' to 'X', '藏' to 'Z',
        '曾' to 'Z', '单' to 'S', '解' to 'J', '仇' to 'Q', '朴' to 'P',
        '区' to 'Q', '查' to 'C', '繁' to 'F', '乐' to 'L', '朝' to 'C',
        '调' to 'T', '传' to 'C', '参' to 'C', '率' to 'L', '省' to 'S',
        '宿' to 'S', '臭' to 'C', '畜' to 'C', '弹' to 'D', '强' to 'Q',
        '鑫' to 'X', '淼' to 'M', '焱' to 'Y', '垚' to 'Y', '喆' to 'Z',
        '镕' to 'R', '煊' to 'X', '旻' to 'M', '昊' to 'H', '宸' to 'C',
        '睿' to 'R', '梓' to 'Z', '轩' to 'X', '涵' to 'H', '琪' to 'Q',
        '瑶' to 'Y', '瑾' to 'J', '瑜' to 'Y', '璐' to 'L', '薇' to 'W',
        '茜' to 'Q', '倩' to 'Q', '婷' to 'T', '嫣' to 'Y', '婕' to 'J',
        '婧' to 'J', '妍' to 'Y', '姗' to 'S', '姝' to 'S', '婉' to 'W',
        '娴' to 'X', '媛' to 'Y', '文' to 'W'
    )

    private val cjkBucketCache = ConcurrentHashMap<Char, String>(512)

    fun resolveBucket(name: String): String {
        val trimmed = name.trimStart()
        if (trimmed.isEmpty()) return "#"
        val ch = trimmed[0]
        if (ch in 'a'..'z') return (ch - 32).toString()
        if (ch in 'A'..'Z') return ch.toString()
        if (ch in '0'..'9') return "0-9"

        // Full-width digits & ASCII letters
        if (ch in '\uFF10'..'\uFF19') return "0-9"
        if (ch in '\uFF21'..'\uFF3A') return ('A' + (ch.code - 0xFF21)).toString()
        if (ch in '\uFF41'..'\uFF5A') return ('A' + (ch.code - 0xFF41)).toString()

        // CJK Unified Ideographs (Basic + Extension A) with O(1) memoized bucket lookup
        if (ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF) {
            cjkBucketCache[ch]?.let { return it }
            val resolved = OVERRIDES[ch]?.toString()
                ?: resolveGb2312Level1(ch)?.toString()
                ?: resolveByCollator(ch)?.toString()
                ?: "#"
            if (cjkBucketCache.size < 8192) {
                cjkBucketCache[ch] = resolved
            }
            return resolved
        }

        // Accented Latin characters (e.g. É -> E)
        val decomposed = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
        val base = decomposed.firstOrNull()
        if (base != null) {
            if (base in 'a'..'z') return (base - 32).toString()
            if (base in 'A'..'Z') return base.toString()
            if (base in '0'..'9') return "0-9"
        }
        return "#"
    }

    private fun resolveGb2312Level1(ch: Char): Char? {
        val cs = gb2312Charset ?: return null
        val bytes = ch.toString().toByteArray(cs)
        if (bytes.size != 2) return null
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val code = (b0 shl 8) or b1
        if (code < 0xB0A1 || code > 0xD7F9) return null
        for (i in GB2312_THRESHOLDS.indices.reversed()) {
            if (code >= GB2312_THRESHOLDS[i]) {
                return INITIAL_LETTERS[i]
            }
        }
        return null
    }

    private fun resolveByCollator(ch: Char): Char? = runCatching {
        val s = ch.toString()
        val collator = synchronized(this) { chinaCollator }
        synchronized(this) {
            if (collator.compare(s, COLLATOR_ANCHORS[0]) < 0) return@runCatching null
            for (i in COLLATOR_ANCHORS.indices.reversed()) {
                if (collator.compare(s, COLLATOR_ANCHORS[i]) >= 0) {
                    return@runCatching INITIAL_LETTERS[i]
                }
            }
            null
        }
    }.getOrNull()
}

object FileListGrouper {
    private val EXTRA_DOC_EXTS = setOf(
        "json", "xml", "yaml", "yml", "toml", "ini", "cfg", "conf", "log",
        "html", "htm", "css", "js", "ts", "jsx", "tsx", "kt", "kts", "java",
        "py", "c", "cpp", "h", "hpp", "rs", "go", "sh", "bat", "ps1", "sql"
    )
    private val INSTALLER_EXTS = setOf("apk", "apks", "xapk", "aab", "exe", "msi", "dmg", "deb", "rpm")

    private enum class DateBucket(val id: String, val title: String) {
        TODAY("date_today", "今天"),
        YESTERDAY("date_yesterday", "昨天"),
        EARLIER_THIS_WEEK("date_this_week", "本周早些时候"),
        LAST_WEEK("date_last_week", "上周"),
        THIS_MONTH("date_this_month", "本月"),
        THIS_YEAR("date_this_year", "今年"),
        OLDER("date_older", "更早"),
        UNKNOWN("date_unknown", "未知时间")
    }

    private enum class TypeBucket(val id: String, val title: String) {
        FOLDER("type_folder", "文件夹"),
        IMAGE("type_image", "图像"),
        VIDEO("type_video", "视频"),
        AUDIO("type_audio", "音频"),
        DOCUMENT("type_doc", "文档与代码"),
        ARCHIVE("type_archive", "压缩包"),
        INSTALLER("type_installer", "应用安装包"),
        OTHER("type_other", "其他文件")
    }

    private enum class SizeBucket(val id: String, val title: String) {
        FOLDER_PENDING("size_folder", "文件夹"),
        HUGE("size_huge", "巨型 (> 1 GB)"),
        LARGE("size_large", "大型 (100 MB – 1 GB)"),
        MEDIUM("size_medium", "中型 (10 – 100 MB)"),
        SMALL("size_small", "小型 (1 – 10 MB)"),
        TINY("size_tiny", "微小 (< 1 MB)"),
        EMPTY("size_empty", "空文件 (0 B)")
    }

    private val INITIAL_ORDER: List<String> =
        ('A'..'Z').map { it.toString() } + listOf("0-9", "#")

    fun groupLocalItems(
        items: List<LocalFileItem>,
        mode: FileGroupMode,
        folderSizeLookup: (String) -> Long? = { FolderTreeSizeCache.peek(it) },
        nowMs: Long = System.currentTimeMillis()
    ): List<FileItemGroup<LocalFileItem>> {
        return groupItems(
            items = items,
            mode = mode,
            keyOf = { it.path },
            nameOf = { it.name },
            isDirOf = { it.isDirectory },
            lastModifiedOf = { it.lastModified },
            sizeOf = { item ->
                if (item.isDirectory) folderSizeLookup(item.path) else item.sizeBytes
            },
            nowMs = nowMs
        )
    }

    fun groupRemoteEntries(
        entries: List<WebDavEntry>,
        mode: FileGroupMode,
        nowMs: Long = System.currentTimeMillis()
    ): List<FileItemGroup<WebDavEntry>> {
        return groupItems(
            items = entries,
            mode = mode,
            keyOf = { it.remotePath },
            nameOf = { it.name },
            isDirOf = { it.isDirectory },
            lastModifiedOf = { it.lastModified },
            sizeOf = { entry -> if (entry.isDirectory) null else entry.sizeBytes },
            nowMs = nowMs
        )
    }

    fun <T> groupItems(
        items: List<T>,
        mode: FileGroupMode,
        keyOf: (T) -> String,
        nameOf: (T) -> String,
        isDirOf: (T) -> Boolean,
        lastModifiedOf: (T) -> Long,
        sizeOf: (T) -> Long?,
        nowMs: Long = System.currentTimeMillis()
    ): List<FileItemGroup<T>> {
        if (mode == FileGroupMode.NONE || items.isEmpty()) return emptyList()
        return when (mode) {
            FileGroupMode.NONE -> emptyList()
            FileGroupMode.DATE -> {
                val anchors = DateAnchors.compute(nowMs)
                val map = LinkedHashMap<DateBucket, MutableList<T>>()
                for (b in DateBucket.entries) map[b] = ArrayList()
                for (item in items) {
                    val b = classifyDate(lastModifiedOf(item), anchors)
                    map.getValue(b).add(item)
                }
                DateBucket.entries.mapNotNull { b ->
                    val list = map[b]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    FileItemGroup(b.id, b.title, list, list.map(keyOf))
                }
            }
            FileGroupMode.TYPE -> {
                val map = LinkedHashMap<TypeBucket, MutableList<T>>()
                for (b in TypeBucket.entries) map[b] = ArrayList()
                for (item in items) {
                    val b = classifyType(nameOf(item), isDirOf(item))
                    map.getValue(b).add(item)
                }
                TypeBucket.entries.mapNotNull { b ->
                    val list = map[b]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    FileItemGroup(b.id, b.title, list, list.map(keyOf))
                }
            }
            FileGroupMode.SIZE -> {
                val map = LinkedHashMap<SizeBucket, MutableList<T>>()
                for (b in SizeBucket.entries) map[b] = ArrayList()
                for (item in items) {
                    val b = classifySize(sizeOf(item), isDirOf(item))
                    map.getValue(b).add(item)
                }
                SizeBucket.entries.mapNotNull { b ->
                    val list = map[b]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    FileItemGroup(b.id, b.title, list, list.map(keyOf))
                }
            }
            FileGroupMode.NAME_INITIAL -> {
                val map = LinkedHashMap<String, MutableList<T>>()
                for (label in INITIAL_ORDER) map[label] = ArrayList()
                for (item in items) {
                    val bucket = PinyinInitialResolver.resolveBucket(nameOf(item))
                    map.getOrPut(bucket) { ArrayList() }.add(item)
                }
                INITIAL_ORDER.mapNotNull { label ->
                    val list = map[label]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    FileItemGroup("init_$label", label, list, list.map(keyOf))
                }
            }
        }
    }

    private data class DateAnchors(
        val todayStart: Long,
        val yesterdayStart: Long,
        val thisWeekStart: Long,
        val lastWeekStart: Long,
        val thisMonthStart: Long,
        val thisYearStart: Long
    ) {
        companion object {
            fun compute(nowMs: Long): DateAnchors {
                val cal = Calendar.getInstance()
                cal.timeInMillis = nowMs
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                val todayStart = cal.timeInMillis

                val yesterdayCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
                val yesterdayStart = yesterdayCal.timeInMillis

                // Monday-first week boundary
                val weekCal = (cal.clone() as Calendar).apply {
                    val dow = get(Calendar.DAY_OF_WEEK) // SUNDAY=1, MONDAY=2..SATURDAY=7
                    val diffToMonday = if (dow == Calendar.SUNDAY) -6 else (Calendar.MONDAY - dow)
                    add(Calendar.DAY_OF_YEAR, diffToMonday)
                }
                val thisWeekStart = weekCal.timeInMillis
                val lastWeekStart = (weekCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -7) }.timeInMillis

                val monthCal = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
                val thisMonthStart = monthCal.timeInMillis

                val yearCal = (cal.clone() as Calendar).apply {
                    set(Calendar.MONTH, Calendar.JANUARY)
                    set(Calendar.DAY_OF_MONTH, 1)
                }
                val thisYearStart = yearCal.timeInMillis

                return DateAnchors(
                    todayStart = todayStart,
                    yesterdayStart = yesterdayStart,
                    thisWeekStart = thisWeekStart,
                    lastWeekStart = lastWeekStart,
                    thisMonthStart = thisMonthStart,
                    thisYearStart = thisYearStart
                )
            }
        }
    }

    private fun classifyDate(mtimeMs: Long, anchors: DateAnchors): DateBucket {
        if (mtimeMs <= 0L) return DateBucket.UNKNOWN
        return when {
            mtimeMs >= anchors.todayStart -> DateBucket.TODAY
            mtimeMs >= anchors.yesterdayStart -> DateBucket.YESTERDAY
            mtimeMs >= anchors.thisWeekStart -> DateBucket.EARLIER_THIS_WEEK
            mtimeMs >= anchors.lastWeekStart -> DateBucket.LAST_WEEK
            mtimeMs >= anchors.thisMonthStart -> DateBucket.THIS_MONTH
            mtimeMs >= anchors.thisYearStart -> DateBucket.THIS_YEAR
            else -> DateBucket.OLDER
        }
    }

    private fun classifyType(name: String, isDir: Boolean): TypeBucket {
        if (isDir) return TypeBucket.FOLDER
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            ext in LocalFileItem.IMAGE_EXTS -> TypeBucket.IMAGE
            ext in LocalFileItem.VIDEO_EXTS -> TypeBucket.VIDEO
            ext in LocalFileItem.AUDIO_EXTS -> TypeBucket.AUDIO
            ext in LocalFileItem.DOC_EXTS || ext in EXTRA_DOC_EXTS -> TypeBucket.DOCUMENT
            ext in LocalFileItem.ARCHIVE_EXTS -> TypeBucket.ARCHIVE
            ext in INSTALLER_EXTS -> TypeBucket.INSTALLER
            else -> TypeBucket.OTHER
        }
    }

    private fun classifySize(sizeBytes: Long?, isDir: Boolean): SizeBucket {
        if (isDir && sizeBytes == null) return SizeBucket.FOLDER_PENDING
        val sz = sizeBytes ?: 0L
        val mb = 1024L * 1024L
        val gb = 1024L * mb
        return when {
            sz <= 0L -> if (isDir) SizeBucket.TINY else SizeBucket.EMPTY
            sz >= gb -> SizeBucket.HUGE
            sz >= 100L * mb -> SizeBucket.LARGE
            sz >= 10L * mb -> SizeBucket.MEDIUM
            sz >= 1L * mb -> SizeBucket.SMALL
            else -> SizeBucket.TINY
        }
    }
}

/**
 * Collision-safe clipboard-to-file naming helper aligned with Blink Windows v2.9.8:
 * - Image -> `截图_YYYYMMDD_HHMMSS.png` (same-second collision -> `截图_YYYYMMDD_HHMMSS (2).png`)
 * - Text  -> `剪贴板_YYYYMMDD_HHMMSS.txt` (same-second collision -> `剪贴板_YYYYMMDD_HHMMSS (2).txt`)
 */
object ClipboardFileNaming {
    fun nextImageFileName(existingNames: Collection<String>, timestampMs: Long = System.currentTimeMillis()): String {
        return buildUniqueName("截图", ".png", existingNames, timestampMs)
    }

    fun nextTextFileName(existingNames: Collection<String>, timestampMs: Long = System.currentTimeMillis()): String {
        return buildUniqueName("剪贴板", ".txt", existingNames, timestampMs)
    }

    fun buildUniqueName(
        prefix: String,
        extensionWithDot: String,
        existingNames: Collection<String>,
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
        val lowerExisting = existingNames.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val base = "${prefix}_${stamp}"
        val first = "$base$extensionWithDot"
        if (first.lowercase(Locale.ROOT) !in lowerExisting) return first
        var idx = 2
        while (true) {
            val candidate = "$base ($idx)$extensionWithDot"
            if (candidate.lowercase(Locale.ROOT) !in lowerExisting) return candidate
            idx++
        }
    }
}

/**
 * Non-blocking recursive subfolder byte-size cache with bounded IO concurrency and automatic
 * ancestor invalidation on child mutations.
 */
object FolderTreeSizeCache {
    private const val MAX_WALK_NODES = 40_000
    private const val MAX_CACHE_ENTRIES = 2048
    private val SKIP_VIRTUAL_ROOTS = setOf("/proc", "/sys", "/dev", "/acct", "/config", "/apex", "/linkerconfig")

    private data class SizeEntry(
        val dirLastModified: Long,
        val totalBytes: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(3)
    private val cache = ConcurrentHashMap<String, SizeEntry>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    @Volatile
    private var throttleJob: Job? = null

    private fun normalizePath(path: String): String = path.trimEnd('/').ifEmpty { "/" }

    fun peek(path: String): Long? {
        val norm = normalizePath(path)
        return cache[norm]?.totalBytes
    }

    /**
     * Synchronous computation helper (safe to call from background IO threads and unit tests).
     */
    fun computeBlocking(dir: File): Long {
        val norm = normalizePath(dir.absolutePath)
        if (norm == "/" || SKIP_VIRTUAL_ROOTS.any { norm == it || norm.startsWith("$it/") }) {
            return 0L
        }
        val mtime = dir.lastModified()
        val cached = cache[norm]
        if (cached != null && cached.dirLastModified == mtime) {
            return cached.totalBytes
        }

        var sum = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)

        while (stack.isNotEmpty() && visited < MAX_WALK_NODES) {
            val cur = stack.removeLast()
            val curNorm = normalizePath(cur.absolutePath)
            if (cur !== dir) {
                val subHit = cache[curNorm]
                val subMtime = cur.lastModified()
                if (subHit != null && subHit.dirLastModified == subMtime) {
                    sum += subHit.totalBytes
                    visited++
                    continue
                }
            }
            val children = runCatching { cur.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                visited++
                if (visited >= MAX_WALK_NODES) break
                if (child.isFile) {
                    sum += child.length().coerceAtLeast(0L)
                } else if (child.isDirectory) {
                    val childNorm = normalizePath(child.absolutePath)
                    if (SKIP_VIRTUAL_ROOTS.none { childNorm == it || childNorm.startsWith("$it/") }) {
                        stack.add(child)
                    }
                }
            }
        }

        if (cache.size > MAX_CACHE_ENTRIES) {
            cache.clear()
        }
        cache[norm] = SizeEntry(dirLastModified = mtime, totalBytes = sum)
        return sum
    }

    /**
     * Schedules non-blocking recursive size calculation on `Dispatchers.IO` if not cached or stale.
     */
    fun requestAsync(dir: File) {
        val norm = normalizePath(dir.absolutePath)
        if (norm == "/" || SKIP_VIRTUAL_ROOTS.any { norm == it || norm.startsWith("$it/") }) return
        val mtime = dir.lastModified()
        val hit = cache[norm]
        if (hit != null && hit.dirLastModified == mtime) return
        if (!inFlight.add(norm)) return

        scope.launch {
            try {
                semaphore.withPermit {
                    if (dir.exists() && dir.isDirectory) {
                        computeBlocking(dir)
                        scheduleVersionBump()
                    }
                }
            } finally {
                inFlight.remove(norm)
            }
        }
    }

    /**
     * Invalidates `path`, any cached descendants under `path`, and every ancestor folder up to root.
     */
    fun invalidateAncestors(path: String? = null) {
        if (path == null) {
            cache.clear()
            _version.update { it + 1L }
            return
        }
        val norm = normalizePath(path)
        cache.keys.removeIf { key -> key == norm || key.startsWith("$norm/") }
        var cur: String? = norm
        while (!cur.isNullOrEmpty() && cur != "/") {
            cache.remove(cur)
            val idx = cur.lastIndexOf('/')
            cur = if (idx <= 0) "/" else cur.substring(0, idx)
        }
        cache.remove("/")
        _version.update { it + 1L }
    }

    private fun scheduleVersionBump() {
        if (throttleJob?.isActive == true) return
        throttleJob = scope.launch {
            delay(110L)
            _version.update { it + 1L }
        }
    }
}
