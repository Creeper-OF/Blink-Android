package com.creeperof.blink.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.BlinkRootShell
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.WebDavEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun FilePropertiesDialog(
    file: File,
    onDismiss: () -> Unit,
    onCopiedPath: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    var isDir by remember(file) { mutableStateOf(file.isDirectory) }
    var lastModMs by remember(file) { mutableLongStateOf(file.lastModified()) }
    var permOverride by remember(file) { mutableStateOf<String?>(null) }
    var computedSize by remember(file) { mutableLongStateOf(if (file.exists() && !file.isDirectory) file.length() else -1L) }
    var itemSummary by remember(file) { mutableStateOf("") }

    var isHashing by remember(file) { mutableStateOf(false) }
    var md5Hash by remember(file) { mutableStateOf<String?>(null) }
    var sha256Hash by remember(file) { mutableStateOf<String?>(null) }

    LaunchedEffect(file) {
        withContext(Dispatchers.IO) {
            if (!file.exists() || (!file.canRead() && BlinkRootShell.hasActiveRootSession())) {
                val rootStat = BlinkRootShell.statSingle(file.absolutePath)
                if (rootStat != null && rootStat.exists) {
                    isDir = rootStat.isDirectory
                    if (rootStat.lastModified > 0L) lastModMs = rootStat.lastModified
                    if (rootStat.permissionsOctal.isNotEmpty()) {
                        permOverride = "${rootStat.permissionsOctal} (Root)"
                    }
                    if (!rootStat.isDirectory) {
                        computedSize = rootStat.sizeBytes
                        return@withContext
                    }
                }
            }

            if (isDir) {
                var bytes = 0L
                var files = 0
                var dirs = 0
                val javaTop = file.listFiles()
                if (javaTop != null) {
                    val stack = ArrayDeque<File>()
                    stack.add(file)
                    var guard = 0
                    while (stack.isNotEmpty() && guard < 20_000) {
                        guard++
                        val cur = stack.removeLast()
                        cur.listFiles()?.forEach { child ->
                            if (child.isDirectory) {
                                dirs++
                                stack.add(child)
                            } else {
                                files++
                                bytes += child.length()
                            }
                        }
                    }
                    computedSize = bytes
                    itemSummary = "$files 个文件，$dirs 个文件夹"
                } else {
                    val rootChildren = BlinkRootShell.listDirectory(file.absolutePath)
                    if (rootChildren != null) {
                        val dCnt = rootChildren.count { it.isDirectory }
                        val fCnt = rootChildren.size - dCnt
                        val directBytes = rootChildren.filterNot { it.isDirectory }.sumOf { it.sizeBytes }
                        computedSize = directBytes
                        itemSummary = "直属 $fCnt 个文件，$dCnt 个文件夹"
                    } else {
                        computedSize = 0L
                    }
                }
            } else if (computedSize < 0L) {
                computedSize = file.length()
            }
        }
    }

    val permText = permOverride ?: buildString {
        append(if (file.canRead()) "r" else "-")
        append(if (file.canWrite()) "w" else "-")
        append(if (file.canExecute()) "x" else "-")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("属性") },
        text = {
            SelectionContainer {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    PropertyRow("名称", file.name.ifEmpty { "/" })
                    PropertyRow("类型", if (isDir) "文件夹" else (file.extension.uppercase().ifEmpty { "文件" }))
                    CopyablePropertyRow(
                        label = "路径",
                        value = file.absolutePath,
                        onCopy = {
                            copyPlainText(context, "Path", file.absolutePath)
                            onCopiedPath()
                        }
                    )
                    PropertyRow(
                        "大小",
                        if (computedSize < 0L) "正在计算..." else "${formatFileSize(computedSize)} ($computedSize B)"
                    )
                    if (itemSummary.isNotEmpty()) {
                        PropertyRow("包含", itemSummary)
                    }
                    PropertyRow("修改时间", if (lastModMs > 0L) dateFmt.format(Date(lastModMs)) else "未知")
                    PropertyRow("权限", permText)

                    if (!isDir) {
                        HorizontalDivider()
                        if (md5Hash == null && !isHashing) {
                            OutlinedButton(
                                onClick = {
                                    isHashing = true
                                    scope.launch {
                                        val (md5, sha) = computeFileDigests(file)
                                        md5Hash = md5
                                        sha256Hash = sha
                                        isHashing = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("计算 MD5 / SHA-256 校验值")
                            }
                        } else if (isHashing) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text("正在计算校验值...", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            md5Hash?.let { hash ->
                                CopyablePropertyRow(
                                    label = "MD5",
                                    value = hash,
                                    onCopy = {
                                        copyPlainText(context, "MD5", hash)
                                        onCopiedPath()
                                    }
                                )
                            }
                            sha256Hash?.let { hash ->
                                CopyablePropertyRow(
                                    label = "SHA256",
                                    value = hash,
                                    onCopy = {
                                        copyPlainText(context, "SHA-256", hash)
                                        onCopiedPath()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("确定") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    copyPlainText(context, "Path", file.absolutePath)
                    onCopiedPath()
                }
            ) {
                Text("复制路径")
            }
        }
    )
}

@Composable
fun RemoteFilePropertiesDialog(
    peer: LanPeer,
    entry: WebDavEntry,
    onDismiss: () -> Unit,
    onCopiedPath: () -> Unit
) {
    val context = LocalContext.current
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val ext = entry.name.substringAfterLast('.', "").uppercase(Locale.ROOT)
    val modifiedText = if (entry.lastModified > 0L) dateFmt.format(Date(entry.lastModified)) else "未知"

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("远端属性") },
        text = {
            SelectionContainer {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    PropertyRow("名称", entry.name)
                    PropertyRow("类型", if (entry.isDirectory) "远端文件夹" else (ext.ifEmpty { "文件" }))
                    PropertyRow("设备", "${peer.deviceName} (${peer.protocol.label})")
                    PropertyRow("地址", "${peer.ip}:${peer.port}")
                    CopyablePropertyRow(
                        label = "远端路径",
                        value = entry.remotePath,
                        onCopy = {
                            copyPlainText(context, "RemotePath", entry.remotePath)
                            onCopiedPath()
                        }
                    )
                    if (!entry.isDirectory) {
                        PropertyRow("大小", "${formatFileSize(entry.sizeBytes)} (${entry.sizeBytes} B)")
                    }
                    PropertyRow("修改时间", modifiedText)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("确定") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    copyPlainText(context, "RemotePath", entry.remotePath)
                    onCopiedPath()
                }
            ) {
                Text("复制路径")
            }
        }
    )
}

private fun copyPlainText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
}

internal suspend fun computeFileDigests(file: File): Pair<String, String> = withContext(Dispatchers.IO) {
    runCatching {
        val md5 = MessageDigest.getInstance("MD5")
        val sha256 = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                md5.update(buf, 0, read)
                sha256.update(buf, 0, read)
            }
        }
        val md5Hex = md5.digest().joinToString("") { "%02x".format(it) }
        val shaHex = sha256.digest().joinToString("") { "%02x".format(it) }
        md5Hex to shaHex
    }.recoverCatching {
        BlinkRootShell.computeDigests(file.absolutePath) ?: error("root digest failed")
    }.getOrDefault("计算失败" to "计算失败")
}

@Composable
private fun PropertyRow(label: String, value: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = "$label：",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CopyablePropertyRow(label: String, value: String, onCopy: () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Top,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = "$label：",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onCopy, modifier = Modifier.size(24.dp)) {
            Icon(
                Icons.Rounded.ContentCopy,
                contentDescription = "复制$label",
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}
