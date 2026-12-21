package com.creeperof.blink.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MimeTypes
import com.creeperof.blink.BuildConfig
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.CacheManager
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteThumbRequest
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.ReleaseUpdateInfo
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.UpdateChecker
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.service.BlinkResidentService
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.PhoneShareManager
import com.creeperof.blink.ui.components.AddManualPeerDialog
import com.creeperof.blink.ui.components.BatchRenameDialog
import com.creeperof.blink.ui.components.BlinkHudToastOverlay
import com.creeperof.blink.ui.components.ClipboardSyncDialog
import com.creeperof.blink.ui.components.ConfirmDeleteDialog
import com.creeperof.blink.ui.components.FilePropertiesDialog
import com.creeperof.blink.ui.components.FloatingSelectionDock
import com.creeperof.blink.ui.components.PeerAuthDialog
import com.creeperof.blink.ui.components.PeerReorderDialog
import com.creeperof.blink.ui.components.PhoneShareDialog
import com.creeperof.blink.ui.components.RemoteBatchRenameDialog
import com.creeperof.blink.ui.components.RemoteFilePropertiesDialog
import com.creeperof.blink.ui.components.SelectionMenuAction
import com.creeperof.blink.ui.components.TextInputDialog
import com.creeperof.blink.ui.components.TransferBanner
import com.creeperof.blink.ui.components.ViewOptionsDialog
import com.creeperof.blink.ui.components.rememberBlinkToastState
import com.creeperof.blink.ui.components.vividSwitchColors
import com.creeperof.blink.ui.viewer.ExternalSubtitleTrack
import com.creeperof.blink.ui.viewer.MediaViewerPayload
import com.creeperof.blink.ui.viewer.MediaViewerScreen
import com.creeperof.blink.ui.viewer.TextEditorScreen
import com.creeperof.blink.ui.viewer.isEditableTextFile
import com.creeperof.blink.ui.viewer.isEditableTextName
import com.creeperof.blink.ui.workspace.BlinkDrawerContent
import com.creeperof.blink.ui.workspace.ClipboardOp
import com.creeperof.blink.ui.workspace.PaneContentView
import com.creeperof.blink.ui.workspace.PaneId
import com.creeperof.blink.ui.workspace.PaneMode
import com.creeperof.blink.ui.workspace.*
import com.creeperof.blink.ui.workspace.computePaneDiffBadges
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
 * Unified smart remote file open pipeline:
 * 1. Directory -> navigate into remote directory.
 * 2. Editable remote text file -> open in-place remote text editor (zero-copy save back to server).
 * 3. Images:
 *    - Already saved locally (`savedLocal != null`) -> open immediately from `savedLocal` (0ms, zero network).
 *    - Small image (`<= 20 MB`) -> open gallery immediately; `lazyFileLoader` saves directly to
 *      `Download/Blink` and registers in `RemoteSavedRegistry` (lighting up bottom-right saved badge!).
 *    - Huge image (`> 20 MB`) -> open gallery immediately; `lazyFileLoader` caches into temporary
 *      256 MB LRU `blink_remote_preview`.
 * 4. Video & Audio:
 *    - Already saved locally (`savedLocal != null`) -> play directly from `savedLocal` (0ms, zero network)!
 *    - Small audio/video (`1 B .. 20 MB`) -> save directly to `Download/Blink`, light up saved badge,
 *      and play from saved local file!
 *    - Large audio/video (`> 20 MB` or unknown stream length) -> stream online immediately via
 *      `RemoteStreamProxyServer` across ALL 4 protocols (WebDAV / SFTP / SMB / NFS) with Range seeking
 *      and external subtitles!
 * 5. Other files (`.apk`, `.zip`, PDF, Office docs, archives, binaries):
 *    - Already saved locally -> `.apk` installs, `.zip` opens in-place archive browser, others open
 *      directly via external app with zero re-download!
 *    - Not yet saved -> download to `Download/Blink`, record in `RemoteSavedRegistry` (lighting up
 *      bottom-right saved badge!), and automatically open/install/browse on completion when `<= 20 MB`
 *      or `.apk` / `.zip`!
 */
internal fun handleRemoteOpen(
    context: Context,
    peer: LanPeer,
    fromHub: Boolean,
    entry: WebDavEntry,
    pane: com.creeperof.blink.ui.workspace.PaneState,
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    paneScope: kotlinx.coroutines.CoroutineScope,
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

    // 1. Remote Images (unified across all 4 protocols!)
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

    // Check verified local saved copy for Video / Audio / APK / ZIP / Document
    val savedLocal = pane.savedRemoteFiles[entry.remotePath] ?: viewModel.resolveSavedLocalFile(peer.id, entry)

    // 2. Remote Video & Audio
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
                    credentials = pane.credentials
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
                                    credentials = pane.credentials
                                )
                            }
                        }
                    } else emptyList()
                )
            }
            return playlist to idx
        }

        val isSmallMedia = entry.sizeBytes in 1L..WorkspaceViewModel.AUTO_SAVE_REMOTE_THRESHOLD_BYTES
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
        } else if (isSmallMedia) {
            Toast.makeText(context, "正在保存到本地并播放：${entry.name}", Toast.LENGTH_SHORT).show()
            viewModel.downloadRemoteEntryToDefaultDir(paneId, entry) { downloadedFile ->
                val (playlist, idx) = buildMediaPlaylist(overrideTargetLocal = downloadedFile)
                onOpenMedia(
                    MediaViewerPayload(
                        title = entry.name,
                        localFile = downloadedFile,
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
        } else {
            val (playlist, idx) = buildMediaPlaylist()
            val firstUrl = playlist.getOrNull(idx)?.remoteUrl ?: RemoteStreamProxyServer.registerStream(
                peer = peer,
                remotePath = entry.remotePath,
                fileName = entry.name,
                sizeBytes = entry.sizeBytes,
                credentials = pane.credentials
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

    // 3. Other files (.apk, .zip, PDF, Office, binaries)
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
            entry.extension == "apk" ||
            entry.extension == "zip"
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
        isEditableTextFile(item.file) -> onOpenTextEditor(item.file)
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
