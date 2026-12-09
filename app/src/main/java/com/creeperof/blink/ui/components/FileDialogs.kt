package com.creeperof.blink.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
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
    initialCredentials: PeerCredentials? = null,
    onDismiss: () -> Unit,
    onConfirm: (LanPeer, PeerCredentials?) -> Unit
) {
    var protocol by remember(editingPeer) { mutableStateOf(editingPeer?.protocol ?: RemoteProtocol.WEBDAV) }
    var name by remember(editingPeer) { mutableStateOf(editingPeer?.deviceName ?: "") }
    var host by remember(editingPeer) { mutableStateOf(editingPeer?.ip ?: "") }
    var port by remember(editingPeer) { mutableStateOf((editingPeer?.port ?: 52440).toString()) }
    var basePath by remember(editingPeer) { mutableStateOf(editingPeer?.basePath ?: "") }
    var useHttps by remember(editingPeer) { mutableStateOf(editingPeer?.useHttps ?: false) }
    var allowSelfSigned by remember(editingPeer) { mutableStateOf(editingPeer?.allowSelfSigned ?: false) }
    var username by remember(editingPeer, initialCredentials) {
        mutableStateOf(initialCredentials?.username ?: if (editingPeer == null) "blink" else "")
    }
    var password by remember(editingPeer, initialCredentials) {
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
                                    RemoteProtocol.WEBDAV -> "52440"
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
                                RemoteProtocol.WEBDAV -> "端口 (默认 52440)"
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
                            Checkbox(checked = useHttps, onCheckedChange = { useHttps = it })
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
                        Text("双向实时同步", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = if (state.isRunning) "已在线：${state.onlinePeers.size} 台设备" else "关闭状态",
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
                    label = { Text("UDP 同步端口（默认 52442，需与电脑端一致）") },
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
                    Button(
                        onClick = {
                            val ok = ClipboardSyncManager.pushCurrentAndroidClipboard(context)
                            onNotice(if (ok) "已将当前剪贴板推送到电脑" else "当前系统剪贴板为空")
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("立即推送手机当前剪贴板到电脑")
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
                    Text("最近同步记录（点击复制）：", style = MaterialTheme.typography.labelMedium)
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                    ) {
                        items(state.history.take(8)) { item ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("Blink", item.text))
                                        onNotice("已复制到剪贴板")
                                    }
                            ) {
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
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

@Composable
fun PhoneShareDialog(
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit
) {
    val context = LocalContext.current
    val settings = remember(context) { AppSettingsStore(context) }
    val state by PhoneShareManager.state.collectAsState()
    var portText by remember { mutableStateOf((if (state.isRunning) state.port else settings.phoneSharePort).toString()) }
    var readOnly by remember { mutableStateOf(state.readOnly) }
    var requireAuth by remember { mutableStateOf(state.requireAuth) }
    var password by remember { mutableStateOf(state.password) }
    val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手机反向共享给电脑") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "开启后将在局域网启动轻量 WebDAV 服务并响应 52441 发现包，电脑端 Blink 可直接扫描并挂载手机存储。",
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
                                if (targetPort == null) {
                                    onNotice("请输入有效的端口号 (1 - 65535)")
                                } else if (requireAuth && password.isEmpty()) {
                                    onNotice("启用密码保护时请先设置访问密码")
                                } else {
                                    settings.phoneSharePort = targetPort
                                    PhoneShareManager.start(
                                        context = context,
                                        port = targetPort,
                                        readOnly = readOnly,
                                        requireAuth = requireAuth,
                                        password = password
                                    )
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = readOnly, onCheckedChange = { readOnly = it })
                        Text("只读共享（禁止电脑端写入删除）")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = requireAuth, onCheckedChange = { requireAuth = it })
                        Text("启用密码保护（用户名 blink）")
                    }
                    if (requireAuth) {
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
                }
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}
