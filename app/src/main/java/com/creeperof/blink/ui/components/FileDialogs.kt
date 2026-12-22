package com.creeperof.blink.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.protocol.BlinkNfsClient
import com.creeperof.blink.protocol.BlinkSmbClient
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.service.ClipboardFloatingBallManager
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.PhoneShareManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * High-contrast Switch palette ensuring unchecked switches remain vivid and unmistakably
 * interactive rather than looking dim or unsupported on Material 3 dialog surfaces.
 */
@Composable
fun vividSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
    checkedTrackColor = MaterialTheme.colorScheme.primary,
    checkedBorderColor = MaterialTheme.colorScheme.primary,
    checkedIconColor = MaterialTheme.colorScheme.primary,
    uncheckedThumbColor = MaterialTheme.colorScheme.primary,
    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    uncheckedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.78f),
    uncheckedIconColor = MaterialTheme.colorScheme.onPrimary
)

@Composable
fun BlinkServiceToggleCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    badgeLabel: String = if (checked) "运行中" else "就绪可开启",
    onCheckedChange: (Boolean) -> Unit
) {
    val borderColor = if (checked) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.48f)
    }
    val containerColor = if (checked) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val badgeBg = if (checked) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val badgeFg = if (checked) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(1.5.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onCheckedChange(!checked) }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = badgeBg
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = vividSwitchColors(),
                thumbContent = {
                    Icon(
                        imageVector = if (checked) Icons.Rounded.Check else Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize)
                    )
                }
            )
        }
    }
}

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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PeerAuthDialog(
    peerName: String,
    protocol: RemoteProtocol = RemoteProtocol.WEBDAV,
    initialCredentials: PeerCredentials?,
    onDismiss: () -> Unit,
    onConfirm: (PeerCredentials) -> Unit
) {
    val context = LocalContext.current
    var username by remember { mutableStateOf(initialCredentials?.username ?: if (protocol == RemoteProtocol.SFTP) "root" else "blink") }
    var password by remember { mutableStateOf(initialCredentials?.password ?: "") }
    var usePrivateKey by remember { mutableStateOf(initialCredentials?.hasPrivateKey == true) }
    var privateKeyPem by remember { mutableStateOf(initialCredentials?.privateKeyPem ?: "") }
    var privateKeyPassphrase by remember { mutableStateOf(initialCredentials?.privateKeyPassphrase ?: "") }

    val keyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { loaded ->
                privateKeyPem = loaded.trim()
                usePrivateKey = true
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("连接 $peerName") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(if (protocol == RemoteProtocol.SFTP) "请输入 SFTP 账号密码或导入 SSH 私钥：" else "请输入远端存储的账号密码：")
                if (protocol == RemoteProtocol.SFTP) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !usePrivateKey,
                            onClick = { usePrivateKey = false },
                            label = { Text("密码登录") }
                        )
                        FilterChip(
                            selected = usePrivateKey,
                            onClick = { usePrivateKey = true },
                            label = { Text("SSH 私钥认证") }
                        )
                    }
                }
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(if (protocol == RemoteProtocol.SMB) "用户名（访客可留空）" else "用户名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (protocol == RemoteProtocol.SFTP && usePrivateKey) {
                    OutlinedButton(
                        onClick = { keyFilePicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (privateKeyPem.isBlank()) "从本地选择私钥文件 (.pem / id_ed25519 / id_rsa)" else "已载入私钥（点击重新选择）")
                    }
                    OutlinedTextField(
                        value = privateKeyPem,
                        onValueChange = { privateKeyPem = it },
                        label = { Text("或粘贴 PEM / OpenSSH 私钥全文") },
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = privateKeyPassphrase,
                        onValueChange = { privateKeyPassphrase = it },
                        label = { Text("私钥口令 Passphrase（无口令留空）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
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
            val canConnect = when {
                protocol == RemoteProtocol.SMB -> true
                protocol == RemoteProtocol.SFTP && usePrivateKey -> username.isNotBlank() && privateKeyPem.isNotBlank()
                else -> username.isNotBlank()
            }
            TextButton(
                onClick = {
                    onConfirm(
                        PeerCredentials(
                            username = username.trim(),
                            password = if (protocol == RemoteProtocol.SFTP && usePrivateKey) "" else password,
                            privateKeyPem = if (protocol == RemoteProtocol.SFTP && usePrivateKey) privateKeyPem.trim() else "",
                            privateKeyPassphrase = if (protocol == RemoteProtocol.SFTP && usePrivateKey) privateKeyPassphrase else ""
                        )
                    )
                },
                enabled = canConnect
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
    var useSftpPrivateKey by remember(seed, initialCredentials) {
        mutableStateOf(initialCredentials?.hasPrivateKey == true)
    }
    var privateKeyPem by remember(seed, initialCredentials) {
        mutableStateOf(initialCredentials?.privateKeyPem ?: "")
    }
    var privateKeyPassphrase by remember(seed, initialCredentials) {
        mutableStateOf(initialCredentials?.privateKeyPassphrase ?: "")
    }

    var discoveredRoots by remember(protocol, host) { mutableStateOf<List<String>>(emptyList()) }
    var isProbingRoots by remember { mutableStateOf(false) }
    var probeHint by remember(protocol, host) { mutableStateOf<String?>(null) }

    val keyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { loaded ->
                privateKeyPem = loaded.trim()
                useSftpPrivateKey = true
            }
        }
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
                                if (proto == RemoteProtocol.SFTP && username.isBlank()) username = "root"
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
                            label = { Text("SMB 共享名（可留空自动列出全部共享）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(
                            enabled = host.isNotBlank() && !isProbingRoots,
                            onClick = {
                                val pInt = port.toIntOrNull() ?: 445
                                isProbingRoots = true
                                probeHint = null
                                scope.launch {
                                    val tempPeer = LanPeer(deviceName = "Probe", ip = host.trim(), port = pInt, protocol = RemoteProtocol.SMB)
                                    val creds = if (username.isNotBlank()) PeerCredentials(username.trim(), password) else null
                                    val res = runCatching { BlinkSmbClient().listServerShares(tempPeer, creds) }
                                    isProbingRoots = false
                                    res.fold(
                                        onSuccess = { shares ->
                                            discoveredRoots = shares
                                            probeHint = if (shares.isEmpty()) "未发现公开磁盘共享（可留空直接添加）" else "点击下方共享名快速填入（或留空浏览全部）："
                                        },
                                        onFailure = { err ->
                                            probeHint = err.message ?: "探测失败，可先填写下方账号密码后再探测"
                                        }
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isProbingRoots) "正在探测 SMB 共享目录…" else "一键探测主机共享文件夹")
                        }
                    }
                    RemoteProtocol.NFS -> {
                        OutlinedTextField(
                            value = basePath,
                            onValueChange = { basePath = it },
                            label = { Text("NFS 导出路径（可留空自动列出全部挂载点）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(
                            enabled = host.isNotBlank() && !isProbingRoots,
                            onClick = {
                                val pInt = port.toIntOrNull() ?: 2049
                                isProbingRoots = true
                                probeHint = null
                                scope.launch {
                                    val tempPeer = LanPeer(deviceName = "Probe", ip = host.trim(), port = pInt, protocol = RemoteProtocol.NFS)
                                    val res = runCatching { BlinkNfsClient().listServerExports(tempPeer) }
                                    isProbingRoots = false
                                    res.fold(
                                        onSuccess = { exports ->
                                            discoveredRoots = exports
                                            probeHint = "点击下方导出路径填入（或留空浏览全部挂载点）："
                                        },
                                        onFailure = { err ->
                                            probeHint = err.message ?: "探测失败，请确认 NFS rpc.mountd 可访问"
                                        }
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isProbingRoots) "正在探测 NFS 导出挂载点…" else "一键探测 NFS 导出路径")
                        }
                    }
                    RemoteProtocol.SFTP -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !useSftpPrivateKey,
                                onClick = { useSftpPrivateKey = false },
                                label = { Text("密码认证") }
                            )
                            FilterChip(
                                selected = useSftpPrivateKey,
                                onClick = { useSftpPrivateKey = true },
                                label = { Text("SSH 私钥 (.pem / Ed25519 / RSA)") }
                            )
                        }
                    }
                }

                if ((protocol == RemoteProtocol.SMB || protocol == RemoteProtocol.NFS) && (probeHint != null || discoveredRoots.isNotEmpty())) {
                    probeHint?.let { hint ->
                        Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (discoveredRoots.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = basePath.isBlank(),
                                onClick = { basePath = "" },
                                label = { Text("全部根目录") }
                            )
                            discoveredRoots.forEach { item ->
                                FilterChip(
                                    selected = basePath == item,
                                    onClick = { basePath = item },
                                    label = { Text(item) }
                                )
                            }
                        }
                    }
                }

                if (protocol != RemoteProtocol.NFS) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(if (protocol == RemoteProtocol.SMB) "用户名（留空为访客登录）" else "用户名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (protocol == RemoteProtocol.SFTP && useSftpPrivateKey) {
                        OutlinedButton(
                            onClick = { keyFilePicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (privateKeyPem.isBlank()) "从本地导入私钥文件 (.pem / id_ed25519 / id_rsa)" else "已载入私钥（点击更换）")
                        }
                        OutlinedTextField(
                            value = privateKeyPem,
                            onValueChange = { privateKeyPem = it },
                            label = { Text("或粘贴 PEM / OpenSSH 私钥全文") },
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = privateKeyPassphrase,
                            onValueChange = { privateKeyPassphrase = it },
                            label = { Text("私钥口令 Passphrase（无口令留空）") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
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
            }
        },
        confirmButton = {
            val portInt = port.toIntOrNull()
            val authReady = if (protocol == RemoteProtocol.SFTP && useSftpPrivateKey) {
                privateKeyPem.isNotBlank()
            } else true
            TextButton(
                onClick = {
                    if (host.isNotBlank() && portInt != null && portInt in 1..65535 && authReady) {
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
                        val useKey = protocol == RemoteProtocol.SFTP && useSftpPrivateKey && privateKeyPem.isNotBlank()
                        val creds = if (protocol != RemoteProtocol.NFS && (username.isNotBlank() || useKey)) {
                            PeerCredentials(
                                username = username.trim().ifBlank { if (useKey) "root" else "" },
                                password = if (useKey) "" else password,
                                privateKeyPem = if (useKey) privateKeyPem.trim() else "",
                                privateKeyPassphrase = if (useKey) privateKeyPassphrase else ""
                            )
                        } else {
                            null
                        }
                        onConfirm(peer, creds)
                    }
                },
                enabled = host.isNotBlank() && portInt != null && portInt in 1..65535 && authReady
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
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiScope = rememberCoroutineScope()
    val settings = remember(context) { AppSettingsStore(context) }
    val state by ClipboardSyncManager.state.collectAsState()
    val floatingBallShowing by ClipboardFloatingBallManager.isShowing.collectAsState()

    var floatingBallEnabled by remember { mutableStateOf(settings.clipboardFloatingBallEnabled) }
    var canOverlay by remember { mutableStateOf(ClipboardFloatingBallManager.canDrawOverlays(context)) }
    var pendingOverlayGrant by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = ClipboardFloatingBallManager.canDrawOverlays(context)
                canOverlay = granted
                if (pendingOverlayGrant && granted) {
                    pendingOverlayGrant = false
                    settings.clipboardFloatingBallEnabled = true
                    floatingBallEnabled = true
                    ClipboardFloatingBallManager.syncState(context)
                    onNotice(
                        if (ClipboardSyncManager.state.value.isRunning) {
                            "已授权并开启贴边快捷悬浮球（长按胶囊可随时隐藏）"
                        } else {
                            "已授权悬浮窗，开启剪贴板双向同步后自动显示悬浮球"
                        }
                    )
                } else {
                    floatingBallEnabled = settings.clipboardFloatingBallEnabled
                    ClipboardFloatingBallManager.syncState(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var portText by remember {
        mutableStateOf(
            (if (state.isRunning) state.port else settings.clipboardPort).toString()
        )
    }
    var roomKey by remember {
        mutableStateOf(if (state.isRunning) state.roomKey else settings.clipboardRoomKey)
    }
    val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 }
    val cleanRoom = roomKey.trim()
    val pendingRunningChanges = state.isRunning &&
        parsedPort != null &&
        (state.port != parsedPort || state.roomKey != cleanRoom)

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            ClipboardSyncManager.pushLocalImageUri(context, uri, forceManual = true) { _, msg ->
                onNotice(msg)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("局域网剪贴板同步 (端口 ${parsedPort ?: ClipboardSyncProtocol.DEFAULT_PORT})") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                BlinkServiceToggleCard(
                    title = "剪贴板双向同步",
                    subtitle = if (state.isRunning) {
                        "端口 ${state.port} · 在线 ${state.onlinePeers.size} 台 · 收到电脑内容自动写入手机剪贴板并通知"
                    } else {
                        "点击开启文本 + 截图/图片双向同步（免点击自动写入手机剪贴板）"
                    },
                    checked = state.isRunning,
                    onCheckedChange = { enable ->
                        if (enable) {
                            val targetPort = parsedPort
                            if (targetPort == null) {
                                onNotice("请输入有效的端口号 (1 - 65535)")
                            } else {
                                settings.clipboardPort = targetPort
                                settings.clipboardRoomKey = cleanRoom
                                ClipboardSyncManager.start(
                                    context = context,
                                    roomKey = cleanRoom,
                                    port = targetPort
                                )
                            }
                        } else {
                            parsedPort?.let { settings.clipboardPort = it }
                            settings.clipboardRoomKey = cleanRoom
                            ClipboardSyncManager.stop(context)
                        }
                    }
                )

                val ballChecked = floatingBallEnabled && canOverlay
                val ballBadge = when {
                    ballChecked && floatingBallShowing -> "贴边显示中"
                    ballChecked -> "已开启"
                    pendingOverlayGrant || (floatingBallEnabled && !canOverlay) -> "待授悬浮窗"
                    else -> "按需开启"
                }
                val ballSubtitle = when {
                    ballChecked && state.isRunning ->
                        "半透明停靠屏幕侧边，平时不抢焦点不挡打字 · 点击秒发剪贴板 / 拖入文字或图片直发 / 长按隐藏"
                    ballChecked ->
                        "已按需开启；启动上方「剪贴板双向同步」后自动在屏幕侧边显示"
                    pendingOverlayGrant || (floatingBallEnabled && !canOverlay) ->
                        "需要授予「显示在其他应用上层」权限后方可显示，点击前往授权"
                    else ->
                        "默认关闭；开启后在屏幕边缘显示迷你半透明胶囊，后台复制后点一下或拖入内容即可发往电脑"
                }
                BlinkServiceToggleCard(
                    title = "贴边快捷悬浮球",
                    subtitle = ballSubtitle,
                    checked = ballChecked,
                    badgeLabel = ballBadge,
                    onCheckedChange = { wantEnable ->
                        if (wantEnable) {
                            if (!ClipboardFloatingBallManager.canDrawOverlays(context)) {
                                pendingOverlayGrant = true
                                onNotice("请授予 Blink「显示在其他应用上层」权限，返回后自动开启悬浮球")
                                ClipboardFloatingBallManager.openOverlayPermissionSettings(context)
                            } else {
                                pendingOverlayGrant = false
                                settings.clipboardFloatingBallEnabled = true
                                floatingBallEnabled = true
                                ClipboardFloatingBallManager.syncState(context)
                                onNotice(
                                    if (state.isRunning) {
                                        "已开启贴边快捷悬浮球（长按胶囊可随时隐藏）"
                                    } else {
                                        "已开启贴边快捷悬浮球（启动剪贴板双向同步后自动显示）"
                                    }
                                )
                            }
                        } else {
                            pendingOverlayGrant = false
                            settings.clipboardFloatingBallEnabled = false
                            floatingBallEnabled = false
                            ClipboardFloatingBallManager.syncState(context)
                            onNotice("已关闭贴边快捷悬浮球")
                        }
                    }
                )

                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("UDP / TCP 同步端口（默认 52442，需与电脑端一致）") },
                    singleLine = true,
                    isError = parsedPort == null,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = roomKey,
                    onValueChange = { roomKey = it },
                    label = { Text("房间口令（留空为公共房间，需与电脑端一致）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (pendingRunningChanges) {
                    Text(
                        text = "已修改端口或房间口令，点击右下角「完成」即可保存并重启同步生效",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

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
                            .heightIn(max = 200.dp)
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
                                            val ok = ClipboardSyncManager.applyImageToAndroidClipboard(
                                                context,
                                                imgFile,
                                                item.mimeType
                                            )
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
                                                        val ok = ClipboardSyncManager.applyImageToAndroidClipboard(
                                                            context,
                                                            imgFile,
                                                            item.mimeType
                                                        )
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
                                                    Text("分享/打开", style = MaterialTheme.typography.labelSmall)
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
        confirmButton = {
            TextButton(
                onClick = {
                    val targetPort = parsedPort
                    if (targetPort == null) {
                        onNotice("请输入有效的端口号 (1 - 65535)")
                        return@TextButton
                    }
                    val prevSavedPort = settings.clipboardPort
                    val prevSavedRoom = settings.clipboardRoomKey
                    settings.clipboardPort = targetPort
                    settings.clipboardRoomKey = cleanRoom

                    if (state.isRunning && (state.port != targetPort || state.roomKey != cleanRoom)) {
                        ClipboardSyncManager.start(
                            context = context,
                            roomKey = cleanRoom,
                            port = targetPort
                        )
                        onNotice("剪贴板同步已切换至端口 $targetPort 并生效")
                    } else if (!state.isRunning && (prevSavedPort != targetPort || prevSavedRoom != cleanRoom)) {
                        onNotice("已保存剪贴板同步配置（端口 $targetPort）")
                    }
                    onDismiss()
                }
            ) {
                Text("完成")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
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
    val normalizedRoot = rootPath.trim().ifEmpty { storageRoot }
    val cleanUser = username.trim().ifEmpty { "blink" }

    val pendingRunningChanges = state.isRunning && parsedPort != null && (
        state.port != parsedPort ||
            state.rootPath != normalizedRoot ||
            state.readOnly != readOnly ||
            state.requireAuth != requireAuth ||
            state.username != cleanUser ||
            state.password != password
        )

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
        title = { Text("局域网文件共享 (端口 ${parsedPort ?: 52440})") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "开启后启动标准 RFC 4918 WebDAV 文件服务器（支持电脑端 Blink 自动发现、Windows 资源管理器映射与任意浏览器网页直传）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                BlinkServiceToggleCard(
                    title = "局域网文件共享服务",
                    subtitle = if (state.isRunning) {
                        "端口 ${state.port} · " + (if (state.readOnly) "只读模式" else "读写模式") + " · 局域网设备可直接访问"
                    } else {
                        "点击开启 WebDAV 与网页文件共享服务器（自动记忆上次端口与目录）"
                    },
                    checked = state.isRunning,
                    onCheckedChange = { enable ->
                        if (enable) {
                            val targetPort = parsedPort
                            val targetDir = File(normalizedRoot)
                            when {
                                targetPort == null -> onNotice("请输入有效的端口号 (1 - 65535)")
                                requireAuth && password.isEmpty() -> onNotice("启用密码保护时请先设置访问密码")
                                !targetDir.exists() || !targetDir.isDirectory -> onNotice("所选共享目录不存在")
                                else -> {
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
                            parsedPort?.let { settings.phoneSharePort = it }
                            settings.phoneShareRootPath = normalizedRoot
                            settings.phoneShareReadOnly = readOnly
                            settings.phoneShareRequireAuth = requireAuth
                            settings.phoneShareUsername = cleanUser
                            settings.phoneSharePassword = password
                            PhoneShareManager.stop(context)
                        }
                    }
                )

                if (state.isRunning) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("Blink Share URL", state.davUrl))
                                onNotice("已复制局域网 WebDAV 地址")
                            }
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("局域网 WebDAV 地址（点击复制）", style = MaterialTheme.typography.labelSmall)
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
                                onNotice("已复制浏览器网页共享地址")
                            }
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("浏览器网页共享中心（任意设备浏览器打开，点击复制）", style = MaterialTheme.typography.labelSmall)
                            Spacer(Modifier.height(2.dp))
                            Text(state.webUrl, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("文件服务端口（默认 52440）") },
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { readOnly = !readOnly }
                ) {
                    Checkbox(
                        checked = readOnly,
                        onCheckedChange = { readOnly = it }
                    )
                    Text("只读共享（禁止远端设备写入或删除）")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { requireAuth = !requireAuth }
                ) {
                    Checkbox(
                        checked = requireAuth,
                        onCheckedChange = { requireAuth = it }
                    )
                    Text("启用账号密码保护")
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

                if (pendingRunningChanges) {
                    Text(
                        text = "已修改端口或共享配置，点击右下角「完成」即可保存并热重启生效",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val targetPort = parsedPort
                    val targetDir = File(normalizedRoot)
                    when {
                        targetPort == null -> {
                            onNotice("请输入有效的端口号 (1 - 65535)")
                            return@TextButton
                        }
                        requireAuth && password.isEmpty() -> {
                            onNotice("启用密码保护时请先设置访问密码")
                            return@TextButton
                        }
                        !targetDir.exists() || !targetDir.isDirectory -> {
                            onNotice("所选共享目录不存在")
                            return@TextButton
                        }
                    }

                    val prevPort = settings.phoneSharePort
                    val prevRoot = settings.phoneShareRootPath
                    val prevRo = settings.phoneShareReadOnly
                    val prevAuth = settings.phoneShareRequireAuth
                    val prevUser = settings.phoneShareUsername
                    val prevPass = settings.phoneSharePassword

                    settings.phoneSharePort = targetPort
                    settings.phoneShareRootPath = targetDir.absolutePath
                    settings.phoneShareReadOnly = readOnly
                    settings.phoneShareRequireAuth = requireAuth
                    settings.phoneShareUsername = cleanUser
                    settings.phoneSharePassword = password

                    val runningChanged = state.isRunning && (
                        state.port != targetPort ||
                            state.rootPath != targetDir.absolutePath ||
                            state.readOnly != readOnly ||
                            state.requireAuth != requireAuth ||
                            state.username != cleanUser ||
                            state.password != password
                        )
                    val savedChanged = prevPort != targetPort ||
                        prevRoot != targetDir.absolutePath ||
                        prevRo != readOnly ||
                        prevAuth != requireAuth ||
                        prevUser != cleanUser ||
                        prevPass != password

                    if (runningChanged) {
                        val started = PhoneShareManager.start(
                            context = context,
                            port = targetPort,
                            rootDir = targetDir,
                            readOnly = readOnly,
                            requireAuth = requireAuth,
                            username = cleanUser,
                            password = password
                        )
                        if (!started) {
                            onNotice(PhoneShareManager.state.value.error ?: "端口 $targetPort 启动失败")
                            return@TextButton
                        }
                        onNotice("局域网文件共享配置已更新并生效（端口 $targetPort）")
                    } else if (!state.isRunning && savedChanged) {
                        onNotice("已保存局域网文件共享配置（端口 $targetPort）")
                    }
                    onDismiss()
                }
            ) {
                Text("完成")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
