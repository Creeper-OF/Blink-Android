package com.creeperof.blink.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.media3.common.MimeTypes
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.viewer.ExternalSubtitleTrack
import com.creeperof.blink.ui.viewer.MediaViewerPayload
import com.creeperof.blink.ui.viewer.isEditableTextFile
import com.creeperof.blink.ui.viewer.isEditableTextName
import com.creeperof.blink.ui.workspace.PaneId
import com.creeperof.blink.ui.workspace.PaneState
import com.creeperof.blink.ui.workspace.WorkspaceViewModel
import com.creeperof.blink.ui.workspace.downloadRemoteEntryToDefaultDir
import com.creeperof.blink.ui.workspace.resolveSavedLocalFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

internal data class RemoteEditSession(
    val localFile: File,
    val peer: LanPeer,
    val remoteParentDir: String,
    val remoteFileName: String,
    val credentials: PeerCredentials?
)

internal data class PendingDualPaneConflict(
    val move: Boolean,
    val conflicts: List<String>
)

/**
 * Unified smart remote file open pipeline (`v0.9.7` Instant-Open Edition):
 * 1. Directory -> navigate into remote directory.
 * 2. Editable remote text file -> open in-place remote text editor (zero-copy save back to server).
 * 3. Images -> open gallery immediately (0ms local when saved; `<= 20 MB` auto-saves via `lazyFileLoader`;
 *    `> 20 MB` uses 256 MB LRU preview cache).
 * 4. Video & Audio:
 *    - Already saved locally (`savedLocal != null`) -> play directly from `savedLocal` (0ms, zero network)!
 *    - Any un-saved remote audio/video (both `<= 20 MB` and `> 20 MB`!) -> **immediately launches
 *      `MediaViewerScreen` streaming via `RemoteStreamProxyServer`** (0ms UI transition, 300ms fast-start
 *      playback, head/tail `moov` hot-block RAM cache, never blocking on full-file download!).
 * 5. Remote `.zip` Archives:
 *    - Already saved locally -> open local `ZipArchiveBrowser` (0ms).
 *    - Un-saved remote `.zip` (`sizeBytes > 0`) -> **open online via tail Central Directory range read**
 *      (`openRemoteZipArchive`, `< 100ms` without downloading multi-GB archives!).
 * 6. Other files (`.apk`, PDF, Office, binaries):
 *    - Download with resumable `.blinktmp` support and auto-open/install when complete.
 */
internal fun handleRemoteOpen(
    context: Context,
    peer: LanPeer,
    fromHub: Boolean,
    entry: WebDavEntry,
    pane: PaneState,
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    paneScope: CoroutineScope,
    onOpenMedia: (MediaViewerPayload) -> Unit,
    onOpenRemoteTextEditor: (RemoteEditSession) -> Unit
) {
    if (entry.isDirectory) {
        viewModel.openRemotePeer(peer, entry.remotePath, paneId, fromHub = fromHub)
        return
    }

    if (isEditableTextName(entry.name, entry.sizeBytes)) {
        paneScope.launch {
            Toast.makeText(context, "正在载入远端文本…", Toast.LENGTH_SHORT).show()
            val res = viewModel.downloadRemoteToCache(
                peer = peer,
                entry = entry,
                credentials = pane.credentials,
                subDir = "blink_remote_edit"
            )
            res.fold(
                onSuccess = { localTemp ->
                    val parentDir = entry.remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    onOpenRemoteTextEditor(
                        RemoteEditSession(
                            localFile = localTemp,
                            peer = peer,
                            remoteParentDir = parentDir,
                            remoteFileName = entry.name,
                            credentials = pane.credentials
                        )
                    )
                },
                onFailure = { err ->
                    Toast.makeText(context, "载入失败：${err.message}", Toast.LENGTH_SHORT).show()
                }
            )
        }
        return
    }

    // 1. Remote Images
    if (entry.isImage) {
        val images = pane.remoteEntries.filter { it.isImage }
        val idx = images.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
        val gallery = images.map { img ->
            val savedImg = pane.savedRemoteFiles[img.remotePath]
            val isSmallImg = img.sizeBytes in 1L..WorkspaceViewModel.AUTO_SAVE_REMOTE_THRESHOLD_BYTES
            MediaViewerPayload(
                title = img.name,
                localFile = savedImg,
                remotePeer = peer,
                remoteEntry = img,
                remoteCredentials = pane.credentials,
                lazyFileLoader = if (savedImg != null) null else ({
                    if (isSmallImg) {
                        viewModel.downloadSmallRemoteFileToLocalSaved(peer, img, pane.credentials).getOrNull()
                    } else {
                        viewModel.downloadRemoteToCache(peer, img, pane.credentials, subDir = "blink_remote_preview").getOrNull()
                    }
                })
            )
        }
        val active = gallery.getOrNull(idx)
        onOpenMedia(
            MediaViewerPayload(
                title = entry.name,
                localFile = active?.localFile,
                remotePeer = peer,
                remoteEntry = entry,
                remoteCredentials = pane.credentials,
                galleryItems = gallery,
                initialIndex = idx,
                lazyFileLoader = active?.lazyFileLoader
            )
        )
        return
    }

    val savedLocal = pane.savedRemoteFiles[entry.remotePath] ?: viewModel.resolveSavedLocalFile(peer.id, entry)

    // 2. Remote Video & Audio — Instant Streaming for ALL un-saved media (no blocking pre-download!)
    if (entry.isVideo || entry.isAudio) {
        fun buildMediaPlaylist(overrideTargetLocal: File? = null): Pair<List<MediaViewerPayload>, Int> {
            val siblings = pane.remoteEntries.filter { if (entry.isVideo) it.isVideo else it.isAudio }
            val idx = siblings.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
            val playlist = siblings.map { sEntry ->
                val sibSaved = if (sEntry.remotePath == entry.remotePath && overrideTargetLocal != null) {
                    overrideTargetLocal
                } else {
                    pane.savedRemoteFiles[sEntry.remotePath]
                }
                val streamUrl = if (sibSaved != null) null else RemoteStreamProxyServer.registerStream(
                    peer = peer,
                    remotePath = sEntry.remotePath,
                    fileName = sEntry.name,
                    sizeBytes = sEntry.sizeBytes,
                    credentials = pane.credentials,
                    forThumbnail = false
                )
                MediaViewerPayload(
                    title = sEntry.name,
                    localFile = sibSaved,
                    remoteUrl = streamUrl,
                    isVideo = sEntry.isVideo,
                    isAudio = sEntry.isAudio,
                    remotePeer = peer,
                    remoteEntry = sEntry,
                    remoteCredentials = pane.credentials,
                    externalSubtitles = if (sEntry.isVideo) {
                        findRemoteSubtitles(sEntry.name, pane.remoteEntries) { sub ->
                            val savedSub = pane.savedRemoteFiles[sub.remotePath]
                            if (savedSub != null) {
                                Uri.fromFile(savedSub).toString()
                            } else {
                                RemoteStreamProxyServer.registerStream(
                                    peer = peer,
                                    remotePath = sub.remotePath,
                                    fileName = sub.name,
                                    sizeBytes = sub.sizeBytes,
                                    credentials = pane.credentials,
                                    forThumbnail = false
                                )
                            }
                        }
                    } else emptyList()
                )
            }
            return playlist to idx
        }

        if (savedLocal != null) {
            val (playlist, idx) = buildMediaPlaylist(overrideTargetLocal = savedLocal)
            onOpenMedia(
                MediaViewerPayload(
                    title = entry.name,
                    localFile = savedLocal,
                    isVideo = entry.isVideo,
                    isAudio = entry.isAudio,
                    remotePeer = peer,
                    remoteEntry = entry,
                    remoteCredentials = pane.credentials,
                    galleryItems = playlist,
                    initialIndex = idx,
                    externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                )
            )
        } else {
            val (playlist, idx) = buildMediaPlaylist()
            val firstUrl = playlist.getOrNull(idx)?.remoteUrl ?: RemoteStreamProxyServer.registerStream(
                peer = peer,
                remotePath = entry.remotePath,
                fileName = entry.name,
                sizeBytes = entry.sizeBytes,
                credentials = pane.credentials,
                forThumbnail = false
            )
            onOpenMedia(
                MediaViewerPayload(
                    title = entry.name,
                    remoteUrl = firstUrl,
                    isVideo = entry.isVideo,
                    isAudio = entry.isAudio,
                    remotePeer = peer,
                    remoteEntry = entry,
                    remoteCredentials = pane.credentials,
                    galleryItems = playlist,
                    initialIndex = idx,
                    externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                )
            )
        }
        return
    }

    // 3. Remote `.zip` Archives — Zero-Full-Download Tail Central Directory Instant Open!
    if (entry.extension == "zip") {
        if (savedLocal != null) {
            viewModel.openZipArchive(savedLocal.absolutePath, "", paneId)
        } else if (entry.sizeBytes >= 22L) {
            viewModel.openRemoteZipArchive(
                peer = peer,
                zipEntry = entry,
                innerPath = "",
                paneId = paneId,
                fromHub = fromHub
            )
        } else {
            viewModel.downloadRemoteEntryToDefaultDir(
                paneId = paneId,
                entry = entry,
                onSaved = { downloaded -> viewModel.openZipArchive(downloaded.absolutePath, "", paneId) }
            )
        }
        return
    }

    // 4. Other files (.apk, PDF, Office, binaries)
    fun openSavedNonMediaFile(localFile: File) {
        when {
            localFile.extension.equals("zip", ignoreCase = true) ->
                viewModel.openZipArchive(localFile.absolutePath, "", paneId)
            localFile.extension.equals("apk", ignoreCase = true) ->
                installApk(context, localFile)
            else ->
                openLocalFileWithExternalApp(context, localFile)
        }
    }

    if (savedLocal != null) {
        openSavedNonMediaFile(savedLocal)
    } else {
        val autoOpenAfterSave = entry.sizeBytes in 1L..WorkspaceViewModel.AUTO_SAVE_REMOTE_THRESHOLD_BYTES ||
            entry.extension == "apk"
        viewModel.downloadRemoteEntryToDefaultDir(
            paneId = paneId,
            entry = entry,
            onSaved = if (autoOpenAfterSave) ({ downloaded -> openSavedNonMediaFile(downloaded) }) else null
        )
    }
}

internal fun installApk(context: Context, apkFile: File) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        Toast.makeText(context, "请先授予 Blink「安装未知应用」权限，授权后再次点击即可安装", Toast.LENGTH_LONG).show()
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "调起安装器失败：${it.message}", Toast.LENGTH_SHORT).show()
    }
}

internal fun shareLocalFiles(context: Context, files: List<File>) {
    runCatching {
        val uris = ArrayList<Uri>(files.map {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
        })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "分享文件"))
    }
}

internal fun handleLocalOpen(
    context: Context,
    item: LocalFileItem,
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    onOpenMedia: (MediaViewerPayload) -> Unit,
    onOpenTextEditor: (File) -> Unit
) {
    when {
        item.isDirectory -> viewModel.openLocalDir(item.path, paneId)
        item.isZip -> viewModel.openZipArchive(item.path, "", paneId)
        item.isApk -> installApk(context, item.file)
        (!item.isDirectory && isEditableTextName(item.name, item.sizeBytes)) || isEditableTextFile(item.file) -> onOpenTextEditor(item.file)
        item.isImage || item.isVideo || item.isAudio -> {
            if (item.isImage) {
                val images = viewModel.uiState.value.pane(paneId).localItems.filter { it.isImage }
                val idx = images.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                val gallery = images.map { img ->
                    MediaViewerPayload(
                        title = img.name,
                        localFile = img.file
                    )
                }
                onOpenMedia(
                    MediaViewerPayload(
                        title = item.name,
                        localFile = item.file,
                        galleryItems = gallery,
                        initialIndex = idx
                    )
                )
            } else {
                val siblings = viewModel.uiState.value.pane(paneId).localItems
                    .filter { if (item.isVideo) it.isVideo else it.isAudio }
                val idx = siblings.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                val playlist = siblings.map { sItem ->
                    MediaViewerPayload(
                        title = sItem.name,
                        localFile = sItem.file,
                        isVideo = sItem.isVideo,
                        isAudio = sItem.isAudio,
                        externalSubtitles = if (sItem.isVideo) findLocalSubtitles(sItem.file) else emptyList()
                    )
                }
                onOpenMedia(
                    MediaViewerPayload(
                        title = item.name,
                        localFile = item.file,
                        isVideo = item.isVideo,
                        isAudio = item.isAudio,
                        galleryItems = playlist,
                        initialIndex = idx,
                        externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                    )
                )
            }
        }
        else -> openLocalFileWithExternalApp(context, item.file)
    }
}

internal fun openLocalFileWithExternalApp(context: Context, file: File) {
    if (file.extension.equals("apk", ignoreCase = true)) {
        installApk(context, file)
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "打开方式"))
    }.onFailure {
        Toast.makeText(context, "未找到可打开该文件的应用", Toast.LENGTH_SHORT).show()
    }
}

internal fun subtitleMimeType(fileName: String): String? {
    return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "vtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        else -> null
    }
}

private fun findLocalSubtitles(videoFile: File): List<ExternalSubtitleTrack> {
    val parent = videoFile.parentFile ?: return emptyList()
    val stem = videoFile.nameWithoutExtension.lowercase(Locale.ROOT)
    val files = parent.listFiles().orEmpty()
    val matched = mutableListOf<ExternalSubtitleTrack>()
    for (f in files) {
        if (!f.isFile) continue
        val mime = subtitleMimeType(f.name) ?: continue
        val subStem = f.nameWithoutExtension.lowercase(Locale.ROOT)
        val isPrimary = subStem == stem || subStem.startsWith("$stem.")
        matched += ExternalSubtitleTrack(
            label = f.name,
            uri = Uri.fromFile(f).toString(),
            mimeType = mime,
            isDefault = isPrimary
        )
    }
    return matched.sortedByDescending { it.isDefault }
}

private fun findRemoteSubtitles(
    videoName: String,
    dirEntries: List<WebDavEntry>,
    urlBuilder: (WebDavEntry) -> String
): List<ExternalSubtitleTrack> {
    val stem = videoName.substringBeforeLast('.', videoName).lowercase(Locale.ROOT)
    val matched = mutableListOf<ExternalSubtitleTrack>()
    for (e in dirEntries) {
        if (e.isDirectory) continue
        val mime = subtitleMimeType(e.name) ?: continue
        val subStem = e.name.substringBeforeLast('.', e.name).lowercase(Locale.ROOT)
        val isPrimary = subStem == stem || subStem.startsWith("$stem.")
        matched += ExternalSubtitleTrack(
            label = e.name,
            uri = urlBuilder(e),
            mimeType = mime,
            isDefault = isPrimary
        )
    }
    return matched.sortedByDescending { it.isDefault }
}
