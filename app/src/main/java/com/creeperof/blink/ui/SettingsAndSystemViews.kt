package com.creeperof.blink.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.creeperof.blink.BuildConfig
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.CacheManager
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.ReleaseUpdateInfo
import com.creeperof.blink.protocol.UpdateChecker
import com.creeperof.blink.protocol.UpdateRouteMode
import com.creeperof.blink.service.BlinkResidentService
import com.creeperof.blink.ui.components.vividSwitchColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

private enum class SettingsSubPage {
    MAIN,
    BACKGROUND_AND_AUTOSTART
}

/**
 * Hoisted state holder for in-app update checking & downloading so navigating into
 * `后台与自启` and returning to `设置` preserves checked release status & progress in 0ms.
 */
@Stable
private class HoistedUpdateUiState(settings: AppSettingsStore) {
    var routeMode by mutableStateOf(settings.updateRouteMode)
    var customMirrorUrl by mutableStateOf(settings.customUpdateMirrorUrl)
    var statusText by mutableStateOf("当前版本：v${BuildConfig.VERSION_NAME}")
    var checking by mutableStateOf(false)
    var downloading by mutableStateOf(false)
    var downloadProgress by mutableFloatStateOf(0f)
    var availableUpdate by mutableStateOf<ReleaseUpdateInfo?>(null)
}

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
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val dialogScope = rememberCoroutineScope()
    val settings = remember(context) { AppSettingsStore(context) }

    var subPage by remember { mutableStateOf(SettingsSubPage.MAIN) }
    var bootAutoStart by remember { mutableStateOf(settings.bootAutoStart) }
    var allowResident by remember { mutableStateOf(settings.allowBackgroundResident) }
    var batteryUnrestricted by remember {
        mutableStateOf(BlinkResidentService.isIgnoringBatteryOptimizations(context))
    }

    // 1. Hoist scroll state, disk cache accounting, and update state to SettingsDialog root
    // so returning from `后台与自启` never re-runs disk cache traversal or loses update status!
    val mainScrollState = rememberScrollState()
    var cacheBytes by remember { mutableLongStateOf(-1L) }
    var clearingCache by remember { mutableStateOf(false) }
    val updateUiState = remember(settings) { HoistedUpdateUiState(settings) }

    // 2. Lock dialog body min-height to the measured main Settings height so Android's PopupWindow
    // never shrinks/stretches via `WindowManager.updateViewLayout` across sub-page transitions!
    var lockedMainHeightPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        cacheBytes = CacheManager.computeTotalCacheBytes(context)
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
        onDismissRequest = {
            if (subPage != SettingsSubPage.MAIN) {
                subPage = SettingsSubPage.MAIN
            } else {
                onDismiss()
            }
        },
        title = {
            // Fixed 32.dp header height prevents top bar vertical jump when back arrow appears/disappears
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.height(32.dp)
            ) {
                if (subPage != SettingsSubPage.MAIN) {
                    IconButton(
                        onClick = { subPage = SettingsSubPage.MAIN },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回上级设置"
                        )
                    }
                    Text("后台与自启")
                } else {
                    Text("设置")
                }
            }
        },
        text = {
            BackHandler(enabled = subPage != SettingsSubPage.MAIN) {
                subPage = SettingsSubPage.MAIN
            }

            val minBodyHeightModifier = if (lockedMainHeightPx > 0) {
                Modifier.heightIn(min = with(density) { lockedMainHeightPx.toDp() })
            } else {
                Modifier
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(minBodyHeightModifier)
            ) {
                // 3. Disable default `StiffnessMediumLow` SizeTransform spring (`snap()` + `clip = false`)
                // and use crisp 110ms/80ms opacity transition for 0-jank instant sub-page return!
                AnimatedContent(
                    targetState = subPage,
                    transitionSpec = {
                        (fadeIn(animationSpec = tween(durationMillis = 110)) togetherWith
                            fadeOut(animationSpec = tween(durationMillis = 80)))
                            .using(SizeTransform(clip = false) { _, _ -> snap() })
                    },
                    label = "settings_subpage"
                ) { page ->
                    when (page) {
                        SettingsSubPage.MAIN -> {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onSizeChanged { sz ->
                                        if (sz.height > lockedMainHeightPx) {
                                            lockedMainHeightPx = sz.height
                                        }
                                    }
                                    .verticalScroll(mainScrollState)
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

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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

                                val bgSummary = buildString {
                                    append("自启：").append(if (bootAutoStart) "已开" else "已关")
                                    append(" · 常驻：").append(if (allowResident) "已开" else "已关")
                                    append(" · ").append(if (batteryUnrestricted) "省电已豁免" else "省电未豁免")
                                }
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { subPage = SettingsSubPage.BACKGROUND_AND_AUTOSTART }
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.PowerSettingsNew,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "后台与自启",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium
                                            )
                                            Text(
                                                text = bgSummary,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Icon(
                                            imageVector = Icons.Rounded.ChevronRight,
                                            contentDescription = "进入后台与自启设置",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                HorizontalDivider()
                                CacheManagementSection(
                                    cacheBytes = cacheBytes,
                                    clearing = clearingCache,
                                    onClearCache = {
                                        clearingCache = true
                                        dialogScope.launch {
                                            CacheManager.clearAllCaches(context)
                                            cacheBytes = CacheManager.computeTotalCacheBytes(context)
                                            clearingCache = false
                                        }
                                    }
                                )
                                HorizontalDivider()
                                InAppUpdateSection(
                                    context = context,
                                    settings = settings,
                                    uiState = updateUiState,
                                    coroutineScope = dialogScope
                                )
                            }
                        }

                        SettingsSubPage.BACKGROUND_AND_AUTOSTART -> {
                            BackgroundAndAutoStartSubPage(
                                context = context,
                                settings = settings,
                                bootAutoStart = bootAutoStart,
                                allowResident = allowResident,
                                batteryUnrestricted = batteryUnrestricted,
                                onBootAutoStartChange = { bootAutoStart = it },
                                onAllowResidentChange = { allowResident = it },
                                onEnsureNotifPermission = onEnsureNotifPermission,
                                onNotice = onNotice
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
        dismissButton = if (subPage != SettingsSubPage.MAIN) {
            {
                TextButton(onClick = { subPage = SettingsSubPage.MAIN }) {
                    Text("返回设置")
                }
            }
        } else null
    )
}

@Composable
private fun BackgroundAndAutoStartSubPage(
    context: Context,
    settings: AppSettingsStore,
    bootAutoStart: Boolean,
    allowResident: Boolean,
    batteryUnrestricted: Boolean,
    onBootAutoStartChange: (Boolean) -> Unit,
    onAllowResidentChange: (Boolean) -> Unit,
    onEnsureNotifPermission: () -> Unit,
    onNotice: (String) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
    ) {
        val updateBootAutoStart: (Boolean) -> Unit = { enable ->
            onBootAutoStartChange(enable)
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
            onAllowResidentChange(enable)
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

        HorizontalDivider()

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
        OutlinedButton(
            onClick = { BlinkResidentService.openAppSystemSettings(context) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("打开系统自启 / 后台权限页")
        }
    }
}

@Composable
private fun InAppUpdateSection(
    context: Context,
    settings: AppSettingsStore,
    uiState: HoistedUpdateUiState,
    coroutineScope: CoroutineScope
) {
    var routeMenuOpen by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                Text("版本更新", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = uiState.statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !uiState.checking && !uiState.downloading) { routeMenuOpen = true }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudSync,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = uiState.routeMode.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Icon(
                            imageVector = Icons.Rounded.ArrowDropDown,
                            contentDescription = "切换更新线路",
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                DropdownMenu(
                    expanded = routeMenuOpen,
                    onDismissRequest = { routeMenuOpen = false }
                ) {
                    UpdateRouteMode.entries.forEach { option ->
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = uiState.routeMode == option, onClick = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text(option.label, style = MaterialTheme.typography.bodySmall)
                                }
                            },
                            onClick = {
                                routeMenuOpen = false
                                uiState.routeMode = option
                                settings.updateRouteMode = option
                            }
                        )
                    }
                }
            }
        }

        if (uiState.routeMode == UpdateRouteMode.CUSTOM_MIRROR) {
            OutlinedTextField(
                value = uiState.customMirrorUrl,
                onValueChange = {
                    uiState.customMirrorUrl = it
                    settings.customUpdateMirrorUrl = it
                },
                label = { Text("自定义镜像地址（如 https://gh-proxy.com）") },
                singleLine = true,
                enabled = !uiState.checking && !uiState.downloading,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (uiState.downloading) {
            LinearProgressIndicator(
                progress = { uiState.downloadProgress },
                modifier = Modifier.fillMaxWidth()
            )
        }

        val upd = uiState.availableUpdate
        if (upd != null && upd.apkDownloadUrl != null && !uiState.downloading) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        val snapshotRoute = uiState.routeMode
                        val snapshotCustomUrl = uiState.customMirrorUrl
                        uiState.downloading = true
                        uiState.downloadProgress = 0f
                        uiState.statusText = "正在连接更新线路下载 ${upd.tagName}..."
                        coroutineScope.launch {
                            val dest = File(context.cacheDir, "blink_update_${upd.tagName}.apk")
                            var activeNodeLabel = snapshotRoute.label
                            runCatching {
                                UpdateChecker.downloadApk(
                                    url = upd.apkDownloadUrl,
                                    destFile = dest,
                                    routeMode = snapshotRoute,
                                    customMirrorUrl = snapshotCustomUrl,
                                    expectedSizeBytes = upd.apkSizeBytes,
                                    onRouteAttempt = { nodeLabel ->
                                        activeNodeLabel = nodeLabel
                                    },
                                    onProgress = { copied, total ->
                                        if (total > 0L) {
                                            val frac = (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                            uiState.downloadProgress = frac
                                            uiState.statusText = "正在经 $activeNodeLabel 下载 ${upd.tagName} (${(frac * 100).toInt()}%)..."
                                        } else {
                                            uiState.statusText = "正在经 $activeNodeLabel 下载 ${upd.tagName} (${formatFileSize(copied)})..."
                                        }
                                    }
                                )
                            }.fold(
                                onSuccess = { (apkFile, usedRoute) ->
                                    uiState.downloading = false
                                    uiState.statusText = "下载完成（$usedRoute），正在调起安装..."
                                    installApk(context, apkFile)
                                },
                                onFailure = { err ->
                                    uiState.downloading = false
                                    uiState.statusText = "下载失败：${err.message}"
                                }
                            )
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("立即下载并更新 ${upd.tagName}")
                }
            }
        } else {
            OutlinedButton(
                enabled = !uiState.checking && !uiState.downloading,
                onClick = {
                    val snapshotRoute = uiState.routeMode
                    val snapshotCustomUrl = uiState.customMirrorUrl
                    uiState.checking = true
                    uiState.statusText = if (snapshotRoute == UpdateRouteMode.DIRECT_GITHUB) {
                        "正在直连 GitHub 检查最新版本..."
                    } else {
                        "正在通过镜像线路检查最新版本..."
                    }
                    coroutineScope.launch {
                        runCatching {
                            UpdateChecker.fetchLatestRelease(
                                routeMode = snapshotRoute,
                                customMirrorUrl = snapshotCustomUrl
                            )
                        }.fold(
                            onSuccess = { info ->
                                uiState.checking = false
                                if (UpdateChecker.isNewerVersion(info.tagName, BuildConfig.VERSION_NAME)) {
                                    uiState.availableUpdate = info
                                    uiState.statusText = "发现新版本：${info.tagName}（${info.resolvedRouteLabel}）"
                                } else {
                                    uiState.statusText = "当前已是最新版 v${BuildConfig.VERSION_NAME}（${info.resolvedRouteLabel}）"
                                }
                            },
                            onFailure = { err ->
                                uiState.checking = false
                                uiState.statusText = "检查失败：${err.message}"
                            }
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (uiState.checking) "正在检查..." else "检查更新")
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
private fun CacheManagementSection(
    cacheBytes: Long,
    clearing: Boolean,
    onClearCache: () -> Unit
) {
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
            onClick = onClearCache
        ) {
            Text("清理")
        }
    }
}
