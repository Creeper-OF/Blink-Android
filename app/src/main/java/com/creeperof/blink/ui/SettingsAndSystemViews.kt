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
import com.creeperof.blink.ui.workspace.WorkspaceViewModel
import com.creeperof.blink.ui.workspace.computePaneDiffBadges
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale


@Composable
internal fun ConflictResolutionDialog(
    conflicts: List<String>,
    onDismiss: () -> Unit,
    onResolve: (ConflictPolicy) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发现 ${conflicts.size} 个同名文件") },
        text = {
            val preview = conflicts.take(3).joinToString("、") + if (conflicts.size > 3) " 等" else ""
            Text("目标目录已存在：$preview。请选择处理方式：")
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onResolve(ConflictPolicy.SKIP) }) { Text("跳过") }
                TextButton(onClick = { onResolve(ConflictPolicy.OVERWRITE) }) { Text("覆盖") }
                TextButton(onClick = { onResolve(ConflictPolicy.AUTO_RENAME) }) { Text("自动改名") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}


@Composable
internal fun SettingsDialog(
    showSystemStorage: Boolean,
    showHiddenFiles: Boolean,
    themeMode: AppThemeMode,
    onToggleSystemStorage: (Boolean) -> Unit,
    onToggleHiddenFiles: (Boolean) -> Unit,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    onEnsureNotifPermission: () -> Unit,
    onNotice: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings = remember(context) { AppSettingsStore(context) }
    var bootAutoStart by remember { mutableStateOf(settings.bootAutoStart) }
    var allowResident by remember { mutableStateOf(settings.allowBackgroundResident) }
    var batteryUnrestricted by remember {
        mutableStateOf(BlinkResidentService.isIgnoringBatteryOptimizations(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = BlinkResidentService.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleSystemStorage(!showSystemStorage) }
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示系统存储", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "在主页显示「系统」根目录入口",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = showSystemStorage,
                        onCheckedChange = onToggleSystemStorage,
                        colors = vividSwitchColors()
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleHiddenFiles(!showHiddenFiles) }
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示隐藏文件", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "显示以“.”开头的系统与配置文件",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = showHiddenFiles,
                        onCheckedChange = onToggleHiddenFiles,
                        colors = vividSwitchColors()
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("外观主题", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = themeMode == mode,
                                onClick = { onSelectThemeMode(mode) },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = "后台与自启",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )

                val updateBootAutoStart: (Boolean) -> Unit = { enable ->
                    bootAutoStart = enable
                    settings.bootAutoStart = enable
                    if (enable) {
                        onEnsureNotifPermission()
                        onNotice("已开启开机自启，将自动恢复已开启的共享与剪贴板服务")
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { updateBootAutoStart(!bootAutoStart) }
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("开机自启", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "手机重启后自动恢复上次开启的局域网文件共享与剪贴板同步",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = bootAutoStart,
                        onCheckedChange = updateBootAutoStart,
                        colors = vividSwitchColors()
                    )
                }

                val updateAllowResident: (Boolean) -> Unit = { enable ->
                    allowResident = enable
                    settings.allowBackgroundResident = enable
                    if (enable) {
                        onEnsureNotifPermission()
                    }
                    BlinkResidentService.syncResidentState(context)
                    if (enable && !batteryUnrestricted) {
                        BlinkResidentService.requestIgnoreBatteryOptimizations(context)
                    }
                    onNotice(if (enable) "已开启后台常驻守护服务" else "已关闭后台常驻守护服务")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { updateAllowResident(!allowResident) }
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("允许后台常驻", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "保持常驻守护通知与低功耗 Wi-Fi 锁，退到后台或锁屏不断连",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = allowResident,
                        onCheckedChange = updateAllowResident,
                        colors = vividSwitchColors()
                    )
                }

                Text(
                    text = if (batteryUnrestricted) {
                        "省电白名单状态：已豁免后台电池限制（推荐）"
                    } else {
                        "省电白名单状态：未豁免（建议开启防止系统杀后台或拦截自启）"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (batteryUnrestricted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )

                if (!batteryUnrestricted) {
                    OutlinedButton(
                        onClick = { BlinkResidentService.requestIgnoreBatteryOptimizations(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("一键加入后台无限制白名单")
                    }
                }
                TextButton(
                    onClick = { BlinkResidentService.openAppSystemSettings(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("打开系统自启 / 后台权限页")
                }

                HorizontalDivider()
                CacheManagementSection()
                HorizontalDivider()
                InAppUpdateSection()
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

@Composable
private fun InAppUpdateSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var statusText by remember { mutableStateOf("当前版本：v${BuildConfig.VERSION_NAME}") }
    var checking by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var availableUpdate by remember { mutableStateOf<ReleaseUpdateInfo?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(statusText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (downloading) {
            LinearProgressIndicator(progress = { downloadProgress }, modifier = Modifier.fillMaxWidth())
        }
        val upd = availableUpdate
        if (upd != null && upd.apkDownloadUrl != null && !downloading) {
            Button(
                onClick = {
                    downloading = true
                    statusText = "正在下载 ${upd.tagName}..."
                    scope.launch {
                        val dest = File(context.cacheDir, "blink_update_${upd.tagName}.apk")
                        runCatching {
                            UpdateChecker.downloadApk(upd.apkDownloadUrl, dest) { copied, total ->
                                if (total > 0) downloadProgress = (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            }
                        }.fold(
                            onSuccess = { apkFile ->
                                downloading = false
                                statusText = "下载完成，正在调起安装..."
                                installApk(context, apkFile)
                            },
                            onFailure = { err ->
                                downloading = false
                                statusText = "下载失败：${err.message}"
                            }
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("下载并更新到 ${upd.tagName}")
            }
        } else {
            OutlinedButton(
                enabled = !checking && !downloading,
                onClick = {
                    checking = true
                    statusText = "正在检查 GitHub 最新版本..."
                    scope.launch {
                        runCatching { UpdateChecker.fetchLatestRelease() }.fold(
                            onSuccess = { info ->
                                checking = false
                                if (UpdateChecker.isNewerVersion(info.tagName, BuildConfig.VERSION_NAME)) {
                                    availableUpdate = info
                                    statusText = "发现新版本：${info.tagName}"
                                } else {
                                    statusText = "当前已是最新版 (v${BuildConfig.VERSION_NAME})"
                                }
                            },
                            onFailure = { err ->
                                checking = false
                                statusText = "检查失败：${err.message}"
                            }
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (checking) "检查中..." else "检查更新")
            }
        }
    }
}


@Composable
internal fun StoragePermissionView(
    modifier: Modifier = Modifier,
    onRequest: () -> Unit
) {
    Column(
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(32.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Storage,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text("需要完整本地文件管理权限", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Blink 需要“所有文件访问权限”才能浏览本地存储并与电脑端 Blink 双向互传文件。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onRequest) { Text("前往授权") }
    }
}


internal fun checkStoragePermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
internal fun PathJumpDialog(
    currentPath: String,
    isRemote: Boolean,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    onJump: (String) -> Unit
) {
    var input by remember(currentPath) { mutableStateOf(currentPath) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isRemote) "远端路径" else "当前路径") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("输入或粘贴路径直接跳转") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = input.isNotBlank(),
                onClick = { onJump(input) }
            ) { Text("跳转") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onCopy(input.ifBlank { currentPath }) }) { Text("复制路径") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}

@Composable
private fun CacheManagementSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cacheBytes by remember { mutableLongStateOf(-1L) }
    var clearing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        cacheBytes = CacheManager.computeTotalCacheBytes(context)
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("缩略图与预览缓存", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = when {
                    clearing -> "正在清理..."
                    cacheBytes < 0L -> "正在统计..."
                    else -> "当前占用：${formatFileSize(cacheBytes)}（自动上限 256 MB）"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(
            enabled = !clearing && cacheBytes > 0L,
            onClick = {
                clearing = true
                scope.launch {
                    CacheManager.clearAllCaches(context)
                    cacheBytes = CacheManager.computeTotalCacheBytes(context)
                    clearing = false
                }
            }
        ) {
            Text("清理")
        }
    }
}

