package com.creeperof.blink.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.creeperof.blink.data.TransferDirection
import com.creeperof.blink.data.TransferStatus
import com.creeperof.blink.data.TransferTask
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.service.TransferManager

/**
 * Self-contained transfer progress banner that subscribes to `TransferManager.tasks` locally
 * (avoiding whole-workspace recomposition on progress ticks) and opens a full Transfer Queue
 * management dialog on tap, with 1-tap target locate (`定位`) on completed items.
 */
@Composable
fun TransferBanner(
    onLocateTask: ((TransferTask) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val tasks by TransferManager.tasks.collectAsState()
    var showQueueDialog by remember { mutableStateOf(false) }

    val runningTasks = tasks.filter { it.status == TransferStatus.RUNNING }
    val primary = runningTasks.firstOrNull() ?: tasks.firstOrNull()

    AnimatedVisibility(visible = primary != null, modifier = modifier) {
        if (primary == null) return@AnimatedVisibility
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clickable { showQueueDialog = true }
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val icon = iconForTask(primary)
                    val tint = tintForTask(primary)
                    Icon(icon, contentDescription = null, tint = tint)
                    Column(modifier = Modifier.weight(1f)) {
                        val queueSuffix = if (tasks.size > 1) "（队列 ${tasks.size} 项 · 点击查看）" else ""
                        Text(
                            text = "${primary.fileName}$queueSuffix",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = subtitleForTask(primary),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (primary.status == TransferStatus.RUNNING) {
                        IconButton(onClick = { TransferManager.cancelTask(primary.id, context) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "取消传输")
                        }
                    } else {
                        if (primary.canLocate && onLocateTask != null) {
                            FilledTonalButton(
                                onClick = { onLocateTask(primary) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Icon(Icons.Rounded.MyLocation, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("定位", fontSize = 11.sp)
                            }
                        }
                        if (primary.status == TransferStatus.FAILED || primary.status == TransferStatus.CANCELLED) {
                            IconButton(onClick = { TransferManager.retryTask(primary.id) }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "重试")
                            }
                        }
                        IconButton(onClick = { TransferManager.dismissCompleted() }) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭")
                        }
                    }
                }
                if (primary.status == TransferStatus.RUNNING) {
                    if (primary.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = { primary.progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    if (showQueueDialog && tasks.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showQueueDialog = false },
            title = { Text("传输与文件操作队列（${tasks.size}）") },
            text = {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                ) {
                    items(tasks, key = { it.id }) { task ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(iconForTask(task), contentDescription = null, tint = tintForTask(task))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = task.fileName,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = subtitleForTask(task),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (task.status == TransferStatus.RUNNING) {
                                    IconButton(onClick = { TransferManager.cancelTask(task.id, context) }) {
                                        Icon(Icons.Rounded.Close, contentDescription = "取消")
                                    }
                                } else {
                                    if (task.canLocate && onLocateTask != null) {
                                        TextButton(
                                            onClick = {
                                                showQueueDialog = false
                                                onLocateTask(task)
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            modifier = Modifier.height(30.dp)
                                        ) {
                                            Icon(Icons.Rounded.MyLocation, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("定位", fontSize = 11.sp)
                                        }
                                    }
                                    if (task.status == TransferStatus.FAILED || task.status == TransferStatus.CANCELLED) {
                                        IconButton(onClick = { TransferManager.retryTask(task.id) }) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = "重试")
                                        }
                                    }
                                }
                            }
                            if (task.status == TransferStatus.RUNNING && task.totalBytes > 0) {
                                LinearProgressIndicator(
                                    progress = { task.progress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showQueueDialog = false }) { Text("关闭") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (runningTasks.isNotEmpty()) {
                        TextButton(onClick = { TransferManager.cancelAllRunning(context) }) {
                            Text("全部取消", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (tasks.any { it.status != TransferStatus.RUNNING }) {
                        TextButton(onClick = {
                            TransferManager.dismissCompleted()
                            if (TransferManager.tasks.value.isEmpty()) showQueueDialog = false
                        }) {
                            Text("清除已完成")
                        }
                    }
                }
            }
        )
    }
}

private fun iconForTask(task: TransferTask) = when (task.status) {
    TransferStatus.COMPLETED -> Icons.Rounded.CheckCircle
    TransferStatus.FAILED -> Icons.Rounded.ErrorOutline
    TransferStatus.CANCELLED -> Icons.Rounded.Cancel
    TransferStatus.RUNNING -> when (task.direction) {
        TransferDirection.DOWNLOAD -> Icons.Rounded.CloudDownload
        TransferDirection.UPLOAD -> Icons.Rounded.CloudUpload
        TransferDirection.LOCAL -> Icons.Rounded.FolderCopy
    }
}

@Composable
private fun tintForTask(task: TransferTask) = when (task.status) {
    TransferStatus.COMPLETED -> MaterialTheme.colorScheme.primary
    TransferStatus.FAILED -> MaterialTheme.colorScheme.error
    TransferStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
    TransferStatus.RUNNING -> MaterialTheme.colorScheme.primary
}

private fun subtitleForTask(task: TransferTask): String = when (task.status) {
    TransferStatus.RUNNING -> {
        val verb = when (task.direction) {
            TransferDirection.DOWNLOAD -> "正在下载"
            TransferDirection.UPLOAD -> "正在上传"
            TransferDirection.LOCAL -> "正在处理"
        }
        if (task.totalBytes > 0) {
            "$verb ${formatFileSize(task.bytesTransferred)} / ${formatFileSize(task.totalBytes)}"
        } else if (task.bytesTransferred > 0) {
            "$verb ${formatFileSize(task.bytesTransferred)}"
        } else {
            "$verb..."
        }
    }
    TransferStatus.COMPLETED -> task.destinationLabel.ifBlank {
        when (task.direction) {
            TransferDirection.DOWNLOAD -> "已保存到本地"
            TransferDirection.UPLOAD -> "上传完成"
            TransferDirection.LOCAL -> "操作完成"
        }
    }
    TransferStatus.FAILED -> task.errorMessage ?: "操作失败"
    TransferStatus.CANCELLED -> "已取消"
}
