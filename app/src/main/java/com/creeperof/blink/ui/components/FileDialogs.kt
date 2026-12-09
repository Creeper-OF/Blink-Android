package com.creeperof.blink.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.PhoneShareManager
import java.io.File

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initialValue: String = "",
    confirmLabel: String = "确定",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(label) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
fun ConfirmDeleteDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("删除") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
fun PeerAuthDialog(
    peerName: String,
    initialCredentials: PeerCredentials?,
    onDismiss: () -> Unit,
    onConfirm: (PeerCredentials) -> Unit
) {
    var username by remember { mutableStateOf(initialCredentials?.username ?: "blink") }
    var password by remember { mutableStateOf(initialCredentials?.password ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("连接 $peerName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("请输入远端存储的账号密码：")
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("用户名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(PeerCredentials(username.trim(), password)) },
                enabled = username.isNotBlank()
            ) {
                Text("连接")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AddManualPeerDialog(
    editingPeer: LanPeer? = null,
    presetPeer: LanPeer? = null,
    initialCredentials: PeerCredentials? = null,
    onDismiss: () -> Unit,
    onConfirm: (LanPeer, PeerCredentials?) -> Unit
) {
    val seed = editingPeer ?: presetPeer
    var protocol by remember(seed) { mutableStateOf(seed?.protocol ?: RemoteProtocol.WEBDAV) }
    var name by remember(seed) { mutableStateOf(seed?.deviceName ?: "") }
    var host by remember(seed) { mutableStateOf(seed?.ip ?: "") }
    var port by remember(seed) { mutableStateOf((seed?.port ?: 52440).toString()) }
    var basePath by remember(seed) { mutableStateOf(seed?.basePath ?: "") }
    var useHttps by remember(seed) { mutableStateOf(seed?.useHttps ?: false) }
    var allowSelfSigned by remember(seed) { mutableStateOf(seed?.allowSelfSigned ?: false) }
    var username by remember(seed, initialCredentials) {
        mutableStateOf(
            initialCredentials?.username
                ?: if (editingPeer == null && presetPeer == null) "blink" else ""
        )
    }
    var password by remember(seed, initialCredentials) {
        mutableStateOf(initialCredentials?.password ?: "")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editingPeer == null) "添加远端存储" else "编辑远端存储") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RemoteProtocol.entries.forEach { proto ->
                        FilterChip(
                            selected = protocol == proto,
                            onClick = {
                                protocol = proto
                                port = when (proto) {
                                    RemoteProtocol.WEBDAV -> if (useHttps) "443" else "52440"
                                    RemoteProtocol.SFTP -> "22"
                                    RemoteProtocol.SMB -> "445"
                                    RemoteProtocol.NFS -> "2049"
                                }
                                if (proto == RemoteProtocol.SMB && username == "blink") username = ""
                            },
                            label = { Text(proto.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("主机 IP 或域名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter { ch -> ch.isDigit() } },
                    label = {
                        Text(
                            when (protocol) {
                                RemoteProtocol.WEBDAV -> "端口 (Blink 52440 / HTTPS 443)"
                                RemoteProtocol.SFTP -> "端口 (默认 22 / Blink 2222)"
                                RemoteProtocol.SMB -> "端口 (默认 445)"
                                RemoteProtocol.NFS -> "端口 (默认 2049)"
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                when (protocol) {
                    RemoteProtocol.WEBDAV -> {
                        OutlinedTextField(
                            value = basePath,
                            onValueChange = { basePath = it },
                            label = { Text("自定义路径（Blink 留空，第三方如 /dav）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = useHttps,
                                onCheckedChange = { checked ->
                                    useHttps = checked
                                    if (checked && port == "52440") port = "443"
                                    else if (!checked && port == "443") port = "52440"
                                }
                            )
                            Text("使用 HTTPS")
                        }
                        if (useHttps) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = allowSelfSigned, onCheckedChange = { allowSelfSigned = it })
                                Text("信任局域网自签证书")
                            }
                        }
                    }
                    RemoteProtocol.SMB -> {
                        OutlinedTextField(
                            value = basePath,
                            onValueChange = { basePath = it },
                            label = { Text("SMB 共享名（必填，如 Public / Movies）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    RemoteProtocol.NFS -> {
                        OutlinedTextField(
                            value = basePath,
                            onValueChange = { basePath = it },
                            label = { Text("NFS 导出路径（必填，如 /volume1/share）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    RemoteProtocol.SFTP -> Unit
                }
                if (protocol != RemoteProtocol.NFS) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(if (protocol == RemoteProtocol.SMB) "用户名（留空为访客登录）" else "用户名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            val portInt = port.toIntOrNull()
            val pathValid = when (protocol) {
                RemoteProtocol.SMB, RemoteProtocol.NFS -> basePath.isNotBlank()
                else -> true
            }
            TextButton(
                onClick = {
                    if (host.isNotBlank() && portInt != null && portInt in 1..65535 && pathValid) {
                        val peer = LanPeer(
                            deviceName = name.trim().ifBlank { "${protocol.label} · ${host.trim()}" },
                            ip = host.trim(),
                            port = portInt,
                            requireAuth = protocol != RemoteProtocol.NFS,
                            webDavEnabled = protocol == RemoteProtocol.WEBDAV,
                            sftpEnabled = protocol == RemoteProtocol.SFTP,
                            sftpPort = if (protocol == RemoteProtocol.SFTP) portInt else 2222,
                            useHttps = useHttps && protocol == RemoteProtocol.WEBDAV,
                            isManual = true,
                            protocol = protocol,
                            basePath = if (protocol == RemoteProtocol.SFTP) "" else basePath.trim(),
                            deviceId = editingPeer?.deviceId ?: "",
                            allowSelfSigned = useHttps && protocol == RemoteProtocol.WEBDAV && allowSelfSigned
                        )
                        val creds = if (protocol != RemoteProtocol.NFS && username.isNotBlank()) {
                            PeerCredentials(username.trim(), password)
                        } else {
                            null
                        }
                        onConfirm(peer, creds)
                    }
                },
                enabled = host.isNotBlank() && portInt != null && portInt in 1..65535 && pathValid
            ) {
                Text(if (editingPeer == null) "添加" else "保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
fun PeerReorderDialog(
    peer: LanPeer,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onPinTop: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(peer.deviceName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${peer.protocol.label} · ${peer.ip}:${peer.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(onClick = { onEdit(); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                    Text("编辑主机 / 端口 / 路径")
                }
                if (canMoveUp) {
                    OutlinedButton(onClick = { onPinTop(); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                        Text("置顶")
                    }
                    OutlinedButton(onClick = { onMoveUp(); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                        Text("上移一位")
                    }
                }
                if (canMoveDown) {
                    OutlinedButton(onClick = { onMoveDown(); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                        Text("下移一位")
                    }
                }
                OutlinedButton(onClick = { onDelete(); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                    Text("从远端存储列表中移除", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
fun ClipboardSyncDialog(
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()
    val settings = remember(context) { AppSettingsStore(context) }
    val state by ClipboardSyncManager.state.collectAsState()
    var portText by remember {
        mutableStateOf(
            (if (state.isRunning) state.port else settings.clipboardPort).toString()
        )
    }
    var roomKey by remember {
        mutableStateOf(if (state.isRunning) state.roomKey else settings.clipboardRoomKey)
    }
    val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            ClipboardSyncManager.pushLocalImageUri(context, uri) { _, msg ->
                onNotice(msg)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("局域网剪贴板同步 (端口 ${parsedPort ?: ClipboardSyncProtocol.DEFAULT_PORT})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("文本 + 截图/图片双向同步", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (state.isRunning) {
                                "已在线：${state.onlinePeers.size} 台设备 · 手机截屏自动秒推电脑"
                            } else {
                                "关闭状态（开启后支持文本与最高 16 MB 截图同步）"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.isRunning,
                        onCheckedChange = { enable ->
                            if (enable) {
                                val targetPort = parsedPort
                                if (targetPort == null) {
                                    onNotice("请输入有效的端口号 (1 - 65535)")
                                } else {
                                    settings.clipboardPort = targetPort
                                    settings.clipboardRoomKey = roomKey.trim()
                                    ClipboardSyncManager.start(
                                        context = context,
                                        roomKey = roomKey.trim(),
                                        port = targetPort
                                    )
                                }
                            } else {
                                ClipboardSyncManager.stop(context)
                            }
                        }
                    )
                }

                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("UDP / TCP 同步端口（默认 52442，需与电脑端一致）") },
                    singleLine = true,
                    enabled = !state.isRunning,
                    isError = parsedPort == null,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = roomKey,
                    onValueChange = { roomKey = it },
                    label = { Text("房间口令（留空为公共房间，需与电脑端一致）") },
                    singleLine = true,
                    enabled = !state.isRunning,
                    modifier = Modifier.fillMaxWidth()
                )

                state.lastError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }

                if (state.isRunning) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Button(
                            onClick = {
                                ClipboardSyncManager.pushCurrentAndroidClipboard(context) { _, msg ->
                                    onNotice(msg)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("推送剪贴板", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { imagePickerLauncher.launch("image/*") },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("选图发电脑", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                if (state.onlinePeers.isNotEmpty()) {
                    Text(
                        text = "在线设备：${state.onlinePeers.joinToString("、") { it.deviceName }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                if (state.history.isNotEmpty()) {
                    Text("最近同步记录（文本点击复制，图片支持分享/存相册）：", style = MaterialTheme.typography.labelMedium)
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 210.dp)
                    ) {
                        items(state.history.take(12)) { item ->
                            val imgFile = item.imageFilePath?.let { File(it) }?.takeIf { it.isFile }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (imgFile != null) {
                                            val ok = ClipboardSyncManager.applyImageToAndroidClipboard(context, imgFile)
                                            onNotice(if (ok) "图片已写入系统剪贴板" else "图片暂存已过期")
                                        } else {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Blink", item.text))
                                            onNotice("已复制到剪贴板")
                                        }
                                    }
                            ) {
                                if (imgFile != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(8.dp)
                                    ) {
                                        AsyncImage(
                                            model = imgFile,
                                            contentDescription = item.text,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(52.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = if (item.isOutgoing) "手机 → 电脑" else "来自 ${item.sender}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = item.text,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                TextButton(
                                                    onClick = {
                                                        val ok = ClipboardSyncManager.applyImageToAndroidClipboard(context, imgFile)
                                                        onNotice(if (ok) "图片已写入系统剪贴板" else "图片暂存已过期")
                                                    }
                                                ) {
                                                    Text("复制", style = MaterialTheme.typography.labelSmall)
                                                }
                                                TextButton(
                                                    onClick = {
                                                        val share = ClipboardSyncManager.createShareImageIntent(
                                                            context,
                                                            imgFile,
                                                            item.mimeType
                                                        )
                                                        if (share != null) {
                                                            runCatching { context.startActivity(share) }
                                                        } else {
                                                            onNotice("图片暂存已过期")
                                                        }
                                                    }
                                                ) {
                                                    Text("分享", style = MaterialTheme.typography.labelSmall)
                                                }
                                                TextButton(
                                                    onClick = {
                                                        uiScope.launch {
                                                            val saved = withContext(Dispatchers.IO) {
                                                                ClipboardSyncManager.saveClipboardImageToGallery(context, imgFile)
                                                            }
                                                            onNotice(
                                                                if (saved != null) "已存至相册 Pictures/Blink/${saved.name}"
                                                                else "保存失败"
                                                            )
                                                        }
                                                    }
                                                ) {
                                                    Text("存相册", style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text(
                                            text = if (item.isOutgoing) "手机 → 电脑" else "来自 ${item.sender}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = item.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhoneShareDialog(
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit
) {
    val context = LocalContext.current
    val settings = remember(context) { AppSettingsStore(context) }
    val state by PhoneShareManager.state.collectAsState()
    val storageRoot = remember { Environment.getExternalStorageDirectory().absolutePath }

    var portText by remember {
        mutableStateOf((if (state.isRunning) state.port else settings.phoneSharePort).toString())
    }
    var rootPath by remember {
        mutableStateOf(if (state.isRunning) state.rootPath else settings.phoneShareRootPath)
    }
    var readOnly by remember {
        mutableStateOf(if (state.isRunning) state.readOnly else settings.phoneShareReadOnly)
    }
    var requireAuth by remember {
        mutableStateOf(if (state.isRunning) state.requireAuth else settings.phoneShareRequireAuth)
    }
    var username by remember {
        mutableStateOf(if (state.isRunning) state.username else settings.phoneShareUsername)
    }
    var password by remember {
        mutableStateOf(if (state.isRunning) state.password else settings.phoneSharePassword)
    }
    val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 }

    val quickFolders = remember(storageRoot) {
        listOf(
            "全部主存" to storageRoot,
            "Download" to "$storageRoot/Download",
            "DCIM" to "$storageRoot/DCIM",
            "Movies" to "$storageRoot/Movies"
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手机反向共享给电脑") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "开启后启动标准 RFC 4918 WebDAV 服务（兼容电脑端 Blink 自动发现、Windows 资源管理器映射与任意浏览器网页直传）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("开启共享服务", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = state.isRunning,
                        onCheckedChange = { enable ->
                            if (enable) {
                                val targetPort = parsedPort
                                val targetDir = File(rootPath.trim().ifEmpty { storageRoot })
                                when {
                                    targetPort == null -> onNotice("请输入有效的端口号 (1 - 65535)")
                                    requireAuth && password.isEmpty() -> onNotice("启用密码保护时请先设置访问密码")
                                    !targetDir.exists() || !targetDir.isDirectory -> onNotice("所选共享目录不存在")
                                    else -> {
                                        val cleanUser = username.trim().ifEmpty { "blink" }
                                        settings.phoneSharePort = targetPort
                                        settings.phoneShareRootPath = targetDir.absolutePath
                                        settings.phoneShareReadOnly = readOnly
                                        settings.phoneShareRequireAuth = requireAuth
                                        settings.phoneShareUsername = cleanUser
                                        settings.phoneSharePassword = password
                                        PhoneShareManager.start(
                                            context = context,
                                            port = targetPort,
                                            rootDir = targetDir,
                                            readOnly = readOnly,
                                            requireAuth = requireAuth,
                                            username = cleanUser,
                                            password = password
                                        )
                                    }
                                }
                            } else {
                                PhoneShareManager.stop(context)
                            }
                        }
                    )
                }
                if (!state.isRunning) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                        label = { Text("WebDAV 服务端口（默认 52440）") },
                        singleLine = true,
                        isError = parsedPort == null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("共享根目录：", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        quickFolders.forEach { (label, path) ->
                            FilterChip(
                                selected = rootPath.trimEnd('/') == path.trimEnd('/'),
                                onClick = { rootPath = path },
                                label = { Text(label) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = rootPath,
                        onValueChange = { rootPath = it },
                        label = { Text("共享目录路径") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = readOnly,
                            onCheckedChange = {
                                readOnly = it
                                settings.phoneShareReadOnly = it
                            }
                        )
                        Text("只读共享（禁止电脑端写入删除）")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = requireAuth,
                            onCheckedChange = {
                                requireAuth = it
                                settings.phoneShareRequireAuth = it
                            }
                        )
                        Text("启用密码保护")
                    }
                    if (requireAuth) {
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = { Text("访问用户名（默认 blink）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("访问密码") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Blink Share URL", state.davUrl))
                                onNotice("已复制手机 WebDAV 地址")
                            }
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("手机 WebDAV 地址（点击复制）", style = MaterialTheme.typography.labelSmall)
                            Spacer(Modifier.height(2.dp))
                            Text(state.davUrl, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Blink Web URL", state.webUrl))
                                onNotice("已复制浏览器直传网页地址")
                            }
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("浏览器网页直传中心（任意设备浏览器打开，点击复制）", style = MaterialTheme.typography.labelSmall)
                            Spacer(Modifier.height(2.dp))
                            Text(state.webUrl, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Text(
                        text = "当前共享目录：${state.rootPath}" + if (state.readOnly) "（只读）" else "（可读写）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}
