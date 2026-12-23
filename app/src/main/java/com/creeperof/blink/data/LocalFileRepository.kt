package com.creeperof.blink.data

import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.PriorityQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class SortField(val label: String) {
    NAME("名称"),
    SIZE("大小"),
    TIME("时间"),
    TYPE("类型")
}

data class SortSpec(
    val field: SortField = SortField.NAME,
    val ascending: Boolean = true
)

enum class ViewLayoutMode(val label: String) {
    LIST("列表"),
    GRID("网格"),
    WATERFALL("瀑布流")
}

data class CategoryFolderGroup(
    val folderPath: String,
    val folderName: String,
    val items: List<LocalFileItem> = emptyList(),
    val bucketId: String? = null,
    val itemCount: Int = items.size,
    val latestModifiedMs: Long = items.maxOfOrNull { it.lastModified } ?: 0L,
    val cover: LocalFileItem? = items.firstOrNull()
) {
    val count: Int get() = if (items.isNotEmpty()) items.size else itemCount
    val latestModified: Long get() = if (items.isNotEmpty()) items.maxOfOrNull { it.lastModified } ?: latestModifiedMs else latestModifiedMs
    val coverItem: LocalFileItem? get() = cover ?: items.firstOrNull()
}

enum class ConflictPolicy {
    AUTO_RENAME,
    OVERWRITE,
    SKIP
}

class LocalFileRepository(
    private val context: Context? = null
) {

    private val ownAppDataDir: String? by lazy {
        runCatching { context?.applicationInfo?.dataDir?.let { BlinkRootShell.normalizePath(it) } }.getOrNull()
    }

    private fun notifyMediaScanner(paths: Collection<String>) {
        val ctx = context?.applicationContext ?: return
        if (paths.isEmpty()) return
        val capped = if (paths.size > 128) paths.take(128) else paths.toList()
        runCatching {
            MediaScannerConnection.scanFile(ctx, capped.toTypedArray(), null, null)
        }
    }

    private fun isOwnPrivateAppPath(normPath: String): Boolean {
        val own = ownAppDataDir ?: return false
        return normPath == own || normPath.startsWith("$own/")
    }

    /**
     * Unified directory entry loader:
     * 1. For protected Android system/container paths (`/`, `/storage`, `/storage/emulated`, `/data`,
     *    `/mnt`, `/Android/data`, `/Android/obb`), queries `BlinkRootShell.listDirectory` first so
     *    rooted devices get complete `uid=0` global-mount-namespace listings and accurate symlink /
     *    SELinux `isDirectory` metadata (never falsely showing empty folders on entering or returning to `/`).
     * 2. For standard user external storage (`/storage/emulated/0/...`), uses zero-overhead in-process
     *    `File.listFiles()` without spawning `su`, falling back to `BlinkRootShell` only if Java `opendir` fails.
     * 3. On unrooted devices where both `su` and `File.listFiles()` are blocked on `/`, `/storage`, or
     *    `/storage/emulated`, synthesizes reachable mount hierarchy nodes so upward/downward navigation stays intact.
     */
    private fun listRawDirectoryItems(dir: File): List<LocalFileItem> {
        val normPath = BlinkRootShell.normalizePath(dir.absolutePath)
        val preferRoot = !isOwnPrivateAppPath(normPath) && requiresRootFirst(normPath)

        if (preferRoot) {
            BlinkRootShell.listDirectory(normPath)?.let { return it }
            val javaFiles = if (dir.exists() && dir.isDirectory) {
                runCatching { dir.listFiles() }.getOrNull()
            } else null
            if (!javaFiles.isNullOrEmpty()) {
                return javaFiles.map { LocalFileItem.fromFile(it) }
            }
            return synthesizeNonRootMountEntries(normPath)
        }

        val javaFiles = if (dir.exists() && dir.isDirectory) {
            runCatching { dir.listFiles() }.getOrNull()
        } else null
        if (javaFiles != null) {
            return javaFiles.map { LocalFileItem.fromFile(it) }
        }

        BlinkRootShell.listDirectory(normPath)?.let { return it }
        return emptyList()
    }

    private fun synthesizeNonRootMountEntries(normPath: String): List<LocalFileItem> {
        return when (normPath) {
            "/" -> {
                val candidates = listOf(
                    "acct", "apex", "bin", "cache", "config", "data", "dev", "etc",
                    "mnt", "odm", "proc", "product", "sdcard", "storage", "sys",
                    "system", "system_ext", "vendor"
                )
                candidates.mapNotNull { name ->
                    val f = File("/", name)
                    val reachable = runCatching { f.exists() || f.isDirectory }.getOrDefault(false) ||
                        name == "storage" || name == "sdcard" || name == "system"
                    if (reachable) {
                        LocalFileItem(
                            file = f,
                            name = name,
                            path = "/$name",
                            isDirectory = true,
                            sizeBytes = 0L,
                            lastModified = runCatching { f.lastModified() }.getOrDefault(0L),
                            childCount = -1
                        )
                    } else null
                }
            }
            "/storage" -> {
                val map = LinkedHashMap<String, LocalFileItem>()
                val emulated = File("/storage/emulated")
                map[emulated.absolutePath] = LocalFileItem(
                    file = emulated,
                    name = "emulated",
                    path = "/storage/emulated",
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModified = runCatching { emulated.lastModified() }.getOrDefault(0L),
                    childCount = -1
                )
                val selfLink = File("/storage/self")
                if (runCatching { selfLink.exists() || selfLink.isDirectory }.getOrDefault(false)) {
                    map[selfLink.absolutePath] = LocalFileItem(
                        file = selfLink,
                        name = "self",
                        path = "/storage/self",
                        isDirectory = true,
                        sizeBytes = 0L,
                        lastModified = runCatching { selfLink.lastModified() }.getOrDefault(0L),
                        childCount = -1
                    )
                }
                context?.let { ctx ->
                    runCatching { AppSettingsStore.queryExternalVolumes(ctx) }.getOrNull().orEmpty().forEach { vol ->
                        val vf = File(vol.path)
                        if (vf.parentFile?.absolutePath == "/storage") {
                            map[vf.absolutePath] = LocalFileItem(
                                file = vf,
                                name = vf.name,
                                path = vf.absolutePath,
                                isDirectory = true,
                                sizeBytes = 0L,
                                lastModified = runCatching { vf.lastModified() }.getOrDefault(0L),
                                childCount = -1
                            )
                        }
                    }
                }
                map.values.toList()
            }
            "/storage/emulated" -> {
                val extDir = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
                val userZero = if (extDir != null && extDir.parentFile?.absolutePath == "/storage/emulated") {
                    extDir
                } else {
                    File("/storage/emulated/0")
                }
                listOf(
                    LocalFileItem(
                        file = userZero,
                        name = userZero.name.ifEmpty { "0" },
                        path = userZero.absolutePath,
                        isDirectory = true,
                        sizeBytes = 0L,
                        lastModified = runCatching { userZero.lastModified() }.getOrDefault(0L),
                        childCount = -1
                    )
                )
            }
            else -> emptyList()
        }
    }

    suspend fun listDirectory(
        dir: File,
        showHidden: Boolean = false,
        sortSpec: SortSpec = SortSpec()
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        val raw = listRawDirectoryItems(dir)
            .filter { showHidden || !it.name.startsWith(".") }
        sortItems(raw, sortSpec)
    }

    /**
     * Fast non-blocking child subfolder listing for the lazy drawer directory tree.
     */
    suspend fun listChildDirectories(
        dir: File,
        showHidden: Boolean = false
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        listRawDirectoryItems(dir)
            .asSequence()
            .filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) }
            .sortedBy { it.name.lowercase() }
            .toList()
    }

    /**
     * Unified fast MediaStore folder-group scan for ALL indexable categories:
     * - IMAGE / VIDEO / AUDIO: single-pass MediaStore BUCKET_ID scan
     * - DOCUMENT / APK / ARCHIVE: MediaStore.Files SQL extension index + parent folder grouping
     */
    @Suppress("DEPRECATION")
    suspend fun scanMediaCategoryBuckets(category: FileCategory, showHidden: Boolean = false): List<CategoryFolderGroup> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext emptyList()
        val extSet = extensionsForFileCategory(category)
        if (extSet != null) {
            val items = queryMediaStoreFilesByExtensions(ctx, extSet, showHidden)
            return@withContext groupByParentFolder(items)
        }
        val uri = mediaUriForCategory(category) ?: return@withContext emptyList()

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )

        class BucketAcc(
            val bucketId: String,
            val folderPath: String,
            val folderName: String,
            val latestModifiedMs: Long,
            val cover: LocalFileItem,
            var count: Int = 1
        )

        val buckets = LinkedHashMap<String, BucketAcc>(32)
        runCatching {
            ctx.contentResolver.query(
                uri,
                projection,
                "${MediaStore.MediaColumns.SIZE} > 0",
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val bucketIdIdx = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
                val bucketNameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                while (cursor.moveToNext()) {
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    if (path.isNullOrBlank() || (!showHidden && path.contains("/."))) continue

                    val rawBucketId = if (bucketIdIdx >= 0) cursor.getString(bucketIdIdx) else null
                    val parentPath = path.substringBeforeLast('/', "/")
                    val key = rawBucketId?.takeIf { it.isNotBlank() } ?: parentPath

                    val existing = buckets[key]
                    if (existing != null) {
                        existing.count++
                    } else {
                        val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                        val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                            ?.takeIf { it.isNotBlank() }
                            ?: path.substringAfterLast('/')
                        val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                        val modMs = (if (modIdx >= 0) cursor.getLong(modIdx) else 0L) * 1000L
                        val bucketName = (if (bucketNameIdx >= 0) cursor.getString(bucketNameIdx) else null)
                            ?.takeIf { it.isNotBlank() }
                            ?: parentPath.substringAfterLast('/').ifEmpty { parentPath }
                        val contentUri = if (id >= 0L) ContentUris.withAppendedId(uri, id).toString() else null

                        val coverItem = LocalFileItem(
                            file = File(path),
                            name = name,
                            path = path,
                            isDirectory = false,
                            sizeBytes = size,
                            lastModified = modMs,
                            contentUri = contentUri
                        )
                        buckets[key] = BucketAcc(
                            bucketId = rawBucketId ?: "",
                            folderPath = parentPath,
                            folderName = bucketName,
                            latestModifiedMs = modMs,
                            cover = coverItem,
                            count = 1
                        )
                    }
                }
            }
        }

        buckets.values
            .map { acc ->
                CategoryFolderGroup(
                    folderPath = acc.folderPath,
                    folderName = acc.folderName,
                    items = emptyList(),
                    bucketId = acc.bucketId.ifBlank { null },
                    itemCount = acc.count,
                    latestModifiedMs = acc.latestModifiedMs,
                    cover = acc.cover
                )
            }
            .sortedByDescending { it.latestModifiedMs }
    }

    @Suppress("DEPRECATION")
    suspend fun scanMediaBucketItems(
        category: FileCategory,
        bucketId: String?,
        folderPath: String,
        sortSpec: SortSpec = SortSpec(SortField.TIME, ascending = false),
        showHidden: Boolean = false
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext emptyList()
        val uri = mediaUriForCategory(category) ?: return@withContext emptyList()

        val isVisual = category == FileCategory.IMAGE || category == FileCategory.VIDEO
        val isImageCat = category == FileCategory.IMAGE
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DATA)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            if (isVisual) {
                add(MediaStore.MediaColumns.WIDTH)
                add(MediaStore.MediaColumns.HEIGHT)
            }
            if (isImageCat) {
                add(MediaStore.Images.Media.ORIENTATION)
            }
            if (category == FileCategory.VIDEO) {
                add(MediaStore.Video.Media.DURATION)
            }
        }.toTypedArray()

        val (selection, selectionArgs) = if (!bucketId.isNullOrBlank()) {
            "${MediaStore.MediaColumns.BUCKET_ID} = ? AND ${MediaStore.MediaColumns.SIZE} > 0" to arrayOf(bucketId)
        } else {
            val prefix = if (folderPath.endsWith("/")) "$folderPath%" else "$folderPath/%"
            "${MediaStore.MediaColumns.DATA} LIKE ? AND ${MediaStore.MediaColumns.SIZE} > 0" to arrayOf(prefix)
        }

        val result = mutableListOf<LocalFileItem>()
        runCatching {
            ctx.contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val widthIdx = if (isVisual) cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH) else -1
                val heightIdx = if (isVisual) cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT) else -1
                val orientIdx = if (isImageCat) cursor.getColumnIndex(MediaStore.Images.Media.ORIENTATION) else -1
                val durIdx = if (category == FileCategory.VIDEO) cursor.getColumnIndex(MediaStore.Video.Media.DURATION) else -1

                while (cursor.moveToNext()) {
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    if (path.isNullOrBlank() || (!showHidden && path.contains("/."))) continue
                    if (bucketId.isNullOrBlank() && path.substringBeforeLast('/', "/") != folderPath) continue

                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: path.substringAfterLast('/')
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modMs = (if (modIdx >= 0) cursor.getLong(modIdx) else 0L) * 1000L
                    val contentUri = if (id >= 0L) ContentUris.withAppendedId(uri, id).toString() else null
                    val rawW = if (widthIdx >= 0) cursor.getInt(widthIdx) else 0
                    val rawH = if (heightIdx >= 0) cursor.getInt(heightIdx) else 0
                    val orient = if (orientIdx >= 0) cursor.getInt(orientIdx) else 0
                    val (w, h) = if (orient == 90 || orient == 270) rawH to rawW else rawW to rawH

                    result += LocalFileItem(
                        file = File(path),
                        name = name,
                        path = path,
                        isDirectory = false,
                        sizeBytes = size,
                        lastModified = modMs,
                        contentUri = contentUri,
                        width = w,
                        height = h,
                        durationMs = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    )
                }
            }
        }
        sortItems(result, sortSpec)
    }

    suspend fun scanByCategory(
        rootDir: File,
        category: FileCategory,
        showHidden: Boolean = false,
        sortSpec: SortSpec = SortSpec(SortField.TIME, ascending = false)
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        if (category == FileCategory.DOWNLOAD) {
            val dlDir = File(rootDir, "Download")
            return@withContext listDirectory(dlDir, showHidden = showHidden, sortSpec = sortSpec)
        }
        if (category == FileCategory.RECENT) {
            return@withContext scanRecentFiles(rootDir, showHidden = showHidden, maxResults = 150)
        }

        if (context != null) {
            val mediaUri = mediaUriForCategory(category)
            if (mediaUri != null) {
                val fromMediaStore = queryMediaStoreCategory(context, mediaUri, showHidden)
                if (fromMediaStore.isNotEmpty()) {
                    return@withContext sortItems(fromMediaStore, sortSpec)
                }
            } else {
                val extSet = extensionsForFileCategory(category)
                if (extSet != null) {
                    val fromMediaStore = queryMediaStoreFilesByExtensions(context, extSet, showHidden)
                    if (fromMediaStore.isNotEmpty()) {
                        return@withContext sortItems(fromMediaStore, sortSpec)
                    }
                }
            }
        }

        val matches = mutableListOf<LocalFileItem>()
        val stack = ArrayDeque<File>()
        if (rootDir.exists() && rootDir.isDirectory) stack.add(rootDir)

        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (!showHidden && child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    val lower = child.name.lowercase()
                    if (lower == "android" && current == rootDir) continue
                    stack.add(child)
                } else {
                    val item = LocalFileItem.fromFile(child)
                    val hit = when (category) {
                        FileCategory.IMAGE -> item.isImage
                        FileCategory.VIDEO -> item.isVideo
                        FileCategory.AUDIO -> item.isAudio
                        FileCategory.DOCUMENT -> item.isDocument
                        FileCategory.ARCHIVE -> item.isArchive
                        FileCategory.APK -> item.isApk
                        FileCategory.DOWNLOAD, FileCategory.RECENT -> false
                    }
                    if (hit) matches += item
                }
            }
        }
        sortItems(matches, sortSpec)
    }

    suspend fun scanRecentFiles(
        rootDir: File,
        showHidden: Boolean = false,
        maxResults: Int = 150
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        if (context != null) {
            val fromMediaStore = queryMediaStoreRecent(context, maxResults, showHidden)
            if (fromMediaStore.isNotEmpty()) return@withContext fromMediaStore
        }

        val topHeap = PriorityQueue<LocalFileItem>(maxResults + 1, compareBy { it.lastModified })
        val stack = ArrayDeque<File>()
        if (rootDir.exists() && rootDir.isDirectory) stack.add(rootDir)

        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (!showHidden && child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    val lower = child.name.lowercase()
                    if (lower == "android" && current == rootDir) continue
                    stack.add(child)
                } else {
                    val mod = child.lastModified()
                    if (topHeap.size < maxResults) {
                        topHeap.offer(LocalFileItem.fromFile(child))
                    } else if ((topHeap.peek()?.lastModified ?: Long.MAX_VALUE) < mod) {
                        topHeap.poll()
                        topHeap.offer(LocalFileItem.fromFile(child))
                    }
                }
            }
        }
        topHeap.sortedByDescending { it.lastModified }
    }

    private fun mediaUriForCategory(category: FileCategory): Uri? = when (category) {
        FileCategory.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        FileCategory.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        FileCategory.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        else -> null
    }

    private fun extensionsForFileCategory(category: FileCategory): Set<String>? = when (category) {
        FileCategory.DOCUMENT -> LocalFileItem.DOC_EXTS
        FileCategory.APK -> setOf("apk")
        FileCategory.ARCHIVE -> LocalFileItem.ARCHIVE_EXTS
        else -> null
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreFilesByExtensions(ctx: Context, extensions: Set<String>, showHidden: Boolean = false): List<LocalFileItem> {
        if (extensions.isEmpty()) return emptyList()
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val likeClause = extensions.joinToString(" OR ") { "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?" }
        val selection = "${MediaStore.MediaColumns.SIZE} > 0 AND ($likeClause)"
        val selectionArgs = extensions.map { "%.$it" }.toTypedArray()

        val result = mutableListOf<LocalFileItem>()
        runCatching {
            ctx.contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                while (cursor.moveToNext()) {
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    if (path.isNullOrBlank() || (!showHidden && path.contains("/."))) continue
                    if (path.contains("/Android/data/") || path.contains("/Android/obb/")) continue

                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: path.substringAfterLast('/')
                    if (!showHidden && name.startsWith(".")) continue
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext !in extensions) continue

                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modSec = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                    val contentUri = if (id >= 0L) ContentUris.withAppendedId(uri, id).toString() else null

                    result += LocalFileItem(
                        file = File(path),
                        name = name,
                        path = path,
                        isDirectory = false,
                        sizeBytes = size,
                        lastModified = modSec * 1000L,
                        contentUri = contentUri
                    )
                }
            }
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreCategory(ctx: Context, uri: Uri, showHidden: Boolean = false): List<LocalFileItem> {
        val isImageUri = uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val isVisualUri = isImageUri || uri == MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DATA)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            if (isVisualUri) {
                add(MediaStore.MediaColumns.WIDTH)
                add(MediaStore.MediaColumns.HEIGHT)
            }
            if (isImageUri) {
                add(MediaStore.Images.Media.ORIENTATION)
            }
            if (uri == MediaStore.Video.Media.EXTERNAL_CONTENT_URI) {
                add(MediaStore.Video.Media.DURATION)
            }
        }.toTypedArray()
        val result = mutableListOf<LocalFileItem>()
        runCatching {
            ctx.contentResolver.query(
                uri,
                projection,
                "${MediaStore.MediaColumns.SIZE} > 0",
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val widthIdx = if (isVisualUri) cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH) else -1
                val heightIdx = if (isVisualUri) cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT) else -1
                val orientIdx = if (isImageUri) cursor.getColumnIndex(MediaStore.Images.Media.ORIENTATION) else -1
                val durIdx = if (uri == MediaStore.Video.Media.EXTERNAL_CONTENT_URI) cursor.getColumnIndex(MediaStore.Video.Media.DURATION) else -1
                while (cursor.moveToNext()) {
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    if (path.isNullOrBlank() || (!showHidden && path.contains("/."))) continue
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: path.substringAfterLast('/')
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modSec = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                    val contentUri = if (id >= 0L) ContentUris.withAppendedId(uri, id).toString() else null
                    val rawW = if (widthIdx >= 0) cursor.getInt(widthIdx) else 0
                    val rawH = if (heightIdx >= 0) cursor.getInt(heightIdx) else 0
                    val orient = if (orientIdx >= 0) cursor.getInt(orientIdx) else 0
                    val (w, h) = if (orient == 90 || orient == 270) rawH to rawW else rawW to rawH
                    result += LocalFileItem(
                        file = File(path),
                        name = name,
                        path = path,
                        isDirectory = false,
                        sizeBytes = size,
                        lastModified = modSec * 1000L,
                        contentUri = contentUri,
                        width = w,
                        height = h,
                        durationMs = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    )
                }
            }
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun queryMediaStoreRecent(ctx: Context, maxResults: Int, showHidden: Boolean = false): List<LocalFileItem> {
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} != ${MediaStore.Files.FileColumns.MEDIA_TYPE_NONE} AND ${MediaStore.MediaColumns.SIZE} > 0"
        val result = mutableListOf<LocalFileItem>()
        runCatching {
            ctx.contentResolver.query(
                uri,
                projection,
                selection,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val typeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
                while (cursor.moveToNext() && result.size < maxResults) {
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                    if (path.isNullOrBlank() || (!showHidden && path.contains("/."))) continue
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: path.substringAfterLast('/')
                    if (!showHidden && name.startsWith(".")) continue
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modSec = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                    val mediaType = if (typeIdx >= 0) cursor.getInt(typeIdx) else MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
                    val itemUriBase = when (mediaType) {
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        else -> uri
                    }
                    val contentUri = if (id >= 0L) ContentUris.withAppendedId(itemUriBase, id).toString() else null
                    result += LocalFileItem(
                        file = File(path),
                        name = name,
                        path = path,
                        isDirectory = false,
                        sizeBytes = size,
                        lastModified = modSec * 1000L,
                        contentUri = contentUri
                    )
                }
            }
        }
        return result
    }

    suspend fun searchRecursive(
        rootDir: File,
        query: String,
        showHidden: Boolean = false,
        maxResults: Int = 200
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return@withContext emptyList()
        val rootNorm = BlinkRootShell.normalizePath(rootDir.absolutePath)
        val rootReadable = (rootDir.exists() && rootDir.isDirectory) ||
            (requiresRootFirst(rootNorm) && BlinkRootShell.statSingle(rootNorm)?.isDirectory == true)
        if (!rootReadable) return@withContext emptyList()

        val skipKernelPseudo = SKIP_SEARCH_VIRTUAL_DIRS.none { rootNorm == it || rootNorm.startsWith("$it/") }
        val matches = mutableListOf<LocalFileItem>()
        val stack = ArrayDeque<String>()
        val visitedDirs = HashSet<String>()
        stack.add(rootNorm)
        var visited = 0
        while (stack.isNotEmpty() && matches.size < maxResults && visited < 30_000) {
            currentCoroutineContext().ensureActive()
            val curPath = stack.removeLast()
            if (!visitedDirs.add(curPath)) continue
            val children = listRawDirectoryItems(File(curPath))
            for (child in children) {
                visited++
                if (!showHidden && child.name.startsWith(".")) continue
                if (child.name.lowercase().contains(q)) {
                    matches += child
                    if (matches.size >= maxResults) break
                }
                if (child.isDirectory) {
                    val childNorm = BlinkRootShell.normalizePath(child.path)
                    if (skipKernelPseudo && SKIP_SEARCH_VIRTUAL_DIRS.any { childNorm == it || childNorm.startsWith("$it/") }) {
                        continue
                    }
                    stack.add(childNorm)
                }
            }
        }
        matches.sortedWith(compareByDescending<LocalFileItem> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    private fun pathExists(file: File): Boolean {
        if (file.exists()) return true
        val norm = BlinkRootShell.normalizePath(file.absolutePath)
        if (!isOwnPrivateAppPath(norm) && (requiresRootFirst(norm) || BlinkRootShell.hasActiveRootSession())) {
            return BlinkRootShell.statSingle(norm)?.exists == true
        }
        return false
    }

    private fun pathIsDirectory(file: File): Boolean {
        if (file.exists() && file.isDirectory) return true
        val norm = BlinkRootShell.normalizePath(file.absolutePath)
        if (!isOwnPrivateAppPath(norm) && (requiresRootFirst(norm) || BlinkRootShell.hasActiveRootSession())) {
            return BlinkRootShell.statSingle(norm)?.isDirectory == true
        }
        return false
    }

    suspend fun createFolder(parent: File, name: String): File = withContext(Dispatchers.IO) {
        val clean = sanitizeName(name)
        val target = File(parent, clean)
        if (pathExists(target)) throw IOException("同名文件或文件夹已存在：$clean")
        val createdJava = runCatching { target.mkdirs() }.getOrDefault(false)
        val created = createdJava || BlinkRootShell.mkdirs(target.absolutePath)
        if (!created) throw IOException("无法创建文件夹：$clean")
        FolderChildCountCache.invalidate(parent.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(parent.absolutePath)
        target
    }

    suspend fun createFile(parent: File, name: String): File = withContext(Dispatchers.IO) {
        val clean = sanitizeName(name)
        val target = File(parent, clean)
        if (pathExists(target)) throw IOException("同名文件或文件夹已存在：$clean")
        val createdJava = runCatching { target.createNewFile() }.getOrDefault(false)
        val created = createdJava || BlinkRootShell.createEmptyFile(target.absolutePath)
        if (!created) throw IOException("无法创建文件：$clean")
        FolderChildCountCache.invalidate(parent.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(parent.absolutePath)
        notifyMediaScanner(listOf(target.absolutePath))
        target
    }

    suspend fun renameFile(target: File, newName: String): File = withContext(Dispatchers.IO) {
        val clean = sanitizeName(newName)
        val oldPath = target.absolutePath
        val dest = File(target.parentFile, clean)
        if (pathExists(dest)) throw IOException("目标名称已存在：$clean")
        val renamedJava = runCatching { target.renameTo(dest) }.getOrDefault(false)
        val renamed = renamedJava || BlinkRootShell.rename(oldPath, dest.absolutePath)
        if (!renamed) throw IOException("重命名失败")
        FolderChildCountCache.invalidate(target.parentFile?.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(oldPath)
        FolderTreeSizeCache.invalidateAncestors(dest.absolutePath)
        notifyMediaScanner(listOf(oldPath, dest.absolutePath))
        dest
    }

    suspend fun deleteFiles(targets: List<File>) = withContext(Dispatchers.IO) {
        val deletedPaths = ArrayList<String>(targets.size)
        for (file in targets) {
            currentCoroutineContext().ensureActive()
            val abs = file.absolutePath
            val norm = BlinkRootShell.normalizePath(abs)
            if (norm == "/") throw IOException("禁止删除系统根目录 /")
            val existsJava = file.exists()
            if (!existsJava && !pathExists(file)) continue
            val parentAbs = file.parentFile?.absolutePath
            val okJava = if (existsJava) {
                runCatching { if (file.isDirectory) file.deleteRecursively() else file.delete() }.getOrDefault(false)
            } else false
            val ok = okJava || BlinkRootShell.deleteRecursively(abs)
            if (!ok) throw IOException("删除失败：${file.name}")
            deletedPaths += abs
            FolderChildCountCache.invalidate(parentAbs)
            FolderTreeSizeCache.invalidateAncestors(abs)
        }
        notifyMediaScanner(deletedPaths)
    }

    suspend fun copyFiles(
        sources: List<File>,
        destDir: File,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        require(pathIsDirectory(destDir)) { "目标目录不存在" }
        val totalBytes = sources.sumOf { estimateTreeBytes(it) }
        var copiedTotal = 0L
        val touched = ArrayList<String>()

        suspend fun streamCopyFile(srcFile: File, dstFile: File, overwrite: Boolean) {
            currentCoroutineContext().ensureActive()
            if (pathExists(dstFile) && !overwrite) return
            val copiedViaJava = runCatching {
                dstFile.parentFile?.mkdirs()
                FileInputStream(srcFile).use { input ->
                    FileOutputStream(dstFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            copiedTotal += read
                            onProgress(copiedTotal, totalBytes)
                        }
                        output.flush()
                    }
                }
                true
            }.getOrDefault(false)

            if (!copiedViaJava) {
                dstFile.parentFile?.absolutePath?.let { BlinkRootShell.mkdirs(it) }
                if (!BlinkRootShell.copyRecursively(srcFile.absolutePath, dstFile.absolutePath)) {
                    throw IOException("复制失败：${srcFile.name}")
                }
                val sz = BlinkRootShell.statSingle(dstFile.absolutePath)?.sizeBytes ?: 0L
                copiedTotal += sz
                onProgress(copiedTotal, totalBytes.coerceAtLeast(copiedTotal))
            }
            touched += dstFile.absolutePath
        }

        suspend fun copyTree(srcNode: File, dstNode: File, overwrite: Boolean) {
            currentCoroutineContext().ensureActive()
            if (srcNode.exists() && srcNode.isDirectory) {
                val mkOk = dstNode.mkdirs() || dstNode.isDirectory
                val children = srcNode.listFiles()
                if (mkOk && children != null) {
                    children.forEach { child ->
                        copyTree(child, File(dstNode, child.name), overwrite)
                    }
                    return
                }
            }
            if (pathIsDirectory(srcNode)) {
                if (overwrite && pathExists(dstNode)) {
                    BlinkRootShell.deleteRecursively(dstNode.absolutePath)
                }
                if (!BlinkRootShell.copyRecursively(srcNode.absolutePath, dstNode.absolutePath)) {
                    throw IOException("复制文件夹失败：${srcNode.name}")
                }
            } else {
                streamCopyFile(srcNode, dstNode, overwrite)
            }
        }

        for (src in sources) {
            currentCoroutineContext().ensureActive()
            if (!pathExists(src)) continue
            val direct = File(destDir, src.name)
            val target = when {
                !pathExists(direct) -> direct
                conflictPolicy == ConflictPolicy.SKIP -> continue
                conflictPolicy == ConflictPolicy.OVERWRITE -> direct
                else -> resolveUniqueDestination(destDir, src.name)
            }
            val srcCanon = runCatching { src.canonicalPath }.getOrElse { BlinkRootShell.normalizePath(src.absolutePath) }
            val dstCanon = runCatching { target.canonicalPath }.getOrElse { BlinkRootShell.normalizePath(target.absolutePath) }
            if (srcCanon == dstCanon && conflictPolicy == ConflictPolicy.OVERWRITE) {
                continue
            }
            if (pathIsDirectory(src)) {
                val sepPrefix = if (srcCanon == "/") "/" else "$srcCanon/"
                if (dstCanon.startsWith(sepPrefix)) {
                    throw IOException("不能将文件夹复制到其自身子目录中")
                }
                copyTree(src, target, overwrite = conflictPolicy == ConflictPolicy.OVERWRITE)
            } else {
                streamCopyFile(src, target, overwrite = conflictPolicy == ConflictPolicy.OVERWRITE)
            }
        }
        FolderChildCountCache.invalidate(destDir.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
        notifyMediaScanner(touched)
    }

    suspend fun moveFiles(
        sources: List<File>,
        destDir: File,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onProgress: (bytesMoved: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        require(pathIsDirectory(destDir)) { "目标目录不存在" }
        val totalBytes = sources.sumOf { estimateTreeBytes(it) }
        var movedBytes = 0L
        val touched = ArrayList<String>()
        val destCanonDir = runCatching { destDir.canonicalPath }.getOrElse { BlinkRootShell.normalizePath(destDir.absolutePath) }

        for (src in sources) {
            currentCoroutineContext().ensureActive()
            if (!pathExists(src)) continue
            val srcParentCanon = src.parentFile?.let { p ->
                runCatching { p.canonicalPath }.getOrElse { BlinkRootShell.normalizePath(p.absolutePath) }
            }
            if (srcParentCanon == destCanonDir) continue
            val srcSize = estimateTreeBytes(src)
            val oldPath = src.absolutePath
            val oldParent = src.parentFile?.absolutePath
            val direct = File(destDir, src.name)
            val target = when {
                !pathExists(direct) -> direct
                conflictPolicy == ConflictPolicy.SKIP -> continue
                conflictPolicy == ConflictPolicy.OVERWRITE -> {
                    val delJava = runCatching {
                        if (direct.isDirectory) direct.deleteRecursively() else direct.delete()
                    }.getOrDefault(false)
                    if (!delJava) BlinkRootShell.deleteRecursively(direct.absolutePath)
                    direct
                }
                else -> resolveUniqueDestination(destDir, src.name)
            }
            val srcCanon = runCatching { src.canonicalPath }.getOrElse { BlinkRootShell.normalizePath(src.absolutePath) }
            val dstCanon = runCatching { target.canonicalPath }.getOrElse { BlinkRootShell.normalizePath(target.absolutePath) }
            if (pathIsDirectory(src)) {
                val sepPrefix = if (srcCanon == "/") "/" else "$srcCanon/"
                if (dstCanon.startsWith(sepPrefix)) {
                    throw IOException("不能将文件夹移动到其自身子目录中")
                }
            }
            val movedDirect = runCatching { src.renameTo(target) }.getOrDefault(false) ||
                (requiresRootFirst(BlinkRootShell.normalizePath(oldPath)) || requiresRootFirst(destCanonDir)) &&
                BlinkRootShell.rename(oldPath, target.absolutePath)

            if (movedDirect) {
                movedBytes += srcSize
                onProgress(movedBytes, totalBytes)
                touched += oldPath
                touched += target.absolutePath
            } else {
                val baseMoved = movedBytes
                copyFiles(listOf(src), destDir, conflictPolicy) { subCopied, _ ->
                    onProgress(baseMoved + subCopied, totalBytes)
                }
                val delJava = runCatching { if (src.isDirectory) src.deleteRecursively() else src.delete() }.getOrDefault(false)
                if (!delJava) BlinkRootShell.deleteRecursively(oldPath)
                movedBytes = baseMoved + srcSize
                onProgress(movedBytes, totalBytes)
                touched += oldPath
                touched += target.absolutePath
            }
            FolderChildCountCache.invalidate(oldParent)
            FolderTreeSizeCache.invalidateAncestors(oldPath)
        }
        FolderChildCountCache.invalidate(destDir.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
        notifyMediaScanner(touched)
    }

    suspend fun zipFiles(
        sources: List<File>,
        destZip: File,
        onProgress: (bytesProcessed: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        require(sources.isNotEmpty()) { "未选择要压缩的文件" }
        destZip.parentFile?.mkdirs()
        val totalBytes = sources.sumOf { estimateTreeBytes(it) }
        var processed = 0L

        suspend fun addNode(zos: ZipOutputStream, file: File, entryName: String) {
            currentCoroutineContext().ensureActive()
            if (file.isDirectory) {
                val dirEntryName = if (entryName.endsWith("/")) entryName else "$entryName/"
                zos.putNextEntry(ZipEntry(dirEntryName))
                zos.closeEntry()
                file.listFiles()?.forEach { child ->
                    addNode(zos, child, "$dirEntryName${child.name}")
                }
            } else {
                zos.putNextEntry(ZipEntry(entryName))
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = fis.read(buf)
                        if (read <= 0) break
                        zos.write(buf, 0, read)
                        processed += read
                        onProgress(processed, totalBytes)
                    }
                }
                zos.closeEntry()
            }
        }

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip))).use { zos ->
                for (src in sources) {
                    if (!src.exists()) continue
                    addNode(zos, src, src.name)
                }
            }
        } catch (e: Throwable) {
            runCatching { destZip.delete() }
            throw e
        }
        FolderChildCountCache.invalidate(destZip.parentFile?.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(destZip.parentFile?.absolutePath)
        notifyMediaScanner(listOf(destZip.absolutePath))
        destZip
    }

    suspend fun unzipFile(
        zipFile: File,
        destDir: File,
        onProgress: (bytesExtracted: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        require(zipFile.exists() && zipFile.isFile) { "压缩包不存在" }
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath + File.separator
        val touched = ArrayList<String>()
        var extractedBytes = 0L

        ZipArchiveBrowser.openZipWithCharsetFallback(zipFile).use { zf ->
            var totalUncompressed = 0L
            val countEnum = zf.entries()
            while (countEnum.hasMoreElements()) {
                val e = countEnum.nextElement()
                if (!e.isDirectory && e.size > 0L) totalUncompressed += e.size
            }

            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                currentCoroutineContext().ensureActive()
                val entry = entries.nextElement()
                val safeName = entry.name.replace('\\', '/').trimStart('/')
                if (safeName.isEmpty()) continue
                val outFile = File(destDir, safeName)
                if (!outFile.canonicalPath.startsWith(destCanonical) && outFile.canonicalPath != destDir.canonicalPath) {
                    throw IOException("压缩包包含不安全路径：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { input ->
                        FileOutputStream(outFile).use { fos ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buf)
                                if (read <= 0) break
                                fos.write(buf, 0, read)
                                extractedBytes += read
                                onProgress(extractedBytes, totalUncompressed)
                            }
                        }
                    }
                    touched += outFile.absolutePath
                }
            }
        }
        FolderChildCountCache.invalidate(destDir.parentFile?.absolutePath)
        FolderChildCountCache.invalidate(destDir.absolutePath)
        FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
        notifyMediaScanner(touched)
        destDir
    }

    private fun estimateTreeBytes(node: File): Long {
        if (!node.exists()) {
            return BlinkRootShell.statSingle(node.absolutePath)?.sizeBytes ?: 0L
        }
        if (node.isFile) return node.length()
        var sum = 0L
        node.walkTopDown().filter { it.isFile }.forEach { sum += it.length() }
        return sum
    }

    private fun resolveUniqueDestination(destDir: File, fileName: String): File {
        var candidate = File(destDir, fileName)
        if (!pathExists(candidate)) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var index = 1
        while (pathExists(candidate)) {
            candidate = File(destDir, "$stem ($index)$ext")
            index++
        }
        return candidate
    }

    private fun sanitizeName(raw: String): String {
        val clean = raw.trim()
        require(clean.isNotEmpty() && clean != "." && clean != ".." && !clean.contains('/') && !clean.contains('\\')) {
            "名称不合法"
        }
        return clean
    }

    companion object {
        private val SKIP_SEARCH_VIRTUAL_DIRS = setOf("/proc", "/sys", "/dev")

        /**
         * Returns `true` for Android system & container paths where unprivileged `untrusted_app`
         * `File.listFiles()` / `File.isDirectory` either returns `null` (`EACCES` / SELinux denial),
         * returns a filtered empty array, or fails `getattr` on child directories like `/data`.
         */
        internal fun requiresRootFirst(normPath: String): Boolean {
            if (normPath == "/" || normPath == "/storage" || normPath == "/storage/emulated") return true
            if (normPath == "/data" || normPath.startsWith("/data/")) return true
            if (normPath == "/mnt" || normPath.startsWith("/mnt/")) return true
            if (normPath == "/metadata" || normPath.startsWith("/metadata/")) return true
            if (normPath == "/efs" || normPath.startsWith("/efs/")) return true
            if (normPath == "/cache" || normPath.startsWith("/cache/")) return true
            if (normPath == "/acct" || normPath.startsWith("/acct/")) return true
            if (normPath == "/config" || normPath.startsWith("/config/")) return true
            if (normPath.contains("/Android/data") || normPath.contains("/Android/obb")) return true
            return false
        }

        fun sortItems(
            items: List<LocalFileItem>,
            spec: SortSpec,
            folderSizeLookup: ((LocalFileItem) -> Long?)? = null
        ): List<LocalFileItem> = FastFileSorter.sortLocalItems(items, spec, folderSizeLookup)

        fun groupByParentFolder(items: List<LocalFileItem>): List<CategoryFolderGroup> {
            return items
                .groupBy { it.file.parentFile?.absolutePath ?: "/" }
                .map { (folderPath, groupItems) ->
                    val folderName = File(folderPath).name.ifEmpty { folderPath }
                    CategoryFolderGroup(
                        folderPath = folderPath,
                        folderName = folderName,
                        items = groupItems.sortedByDescending { it.lastModified }
                    )
                }
                .sortedByDescending { it.latestModified }
        }
    }
}
