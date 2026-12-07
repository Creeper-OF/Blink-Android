package com.creeperof.blink.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.TransferDirection
import com.creeperof.blink.data.TransferStatus
import com.creeperof.blink.data.TransferTask
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.service.TransferManager

@Composable
fun TransferBanner(
    tasks: List<TransferTask>,
    onDismissCompleted: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latest = tasks.firstOrNull()
    AnimatedVisibility(visible = latest != null, modifier = modifier) {
        if (latest == null) return@AnimatedVisibility
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val icon = when (latest.status) {
                        TransferStatus.COMPLETED -> Icons.Rounded.CheckCircle
                        TransferStatus.FAILED -> Icons.Rounded.ErrorOutline
                        TransferStatus.CANCELLED -> Icons.Rounded.Cancel
                        TransferStatus.RUNNING -> if (latest.direction == TransferDirection.DOWNLOAD) {
                            Icons.Rounded.CloudDownload
                        } else {
                            Icons.Rounded.CloudUpload
                        }
                    }
                    val tint = when (latest.status) {
                        TransferStatus.COMPLETED -> MaterialTheme.colorScheme.primary
                        TransferStatus.FAILED -> MaterialTheme.colorScheme.error
                        TransferStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
                        TransferStatus.RUNNING -> MaterialTheme.colorScheme.primary
                    }
                    Icon(icon, contentDescription = null, tint = tint)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = latest.fileName,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitle = when (latest.status) {
                            TransferStatus.RUNNING -> {
                                val verb = if (latest.direction == TransferDirection.DOWNLOAD) "正在下载" else "正在上传"
                                if (latest.totalBytes > 0) {
                                    "$verb ${formatFileSize(latest.bytesTransferred)} / ${formatFileSize(latest.totalBytes)}"
                                } else {
                                    "$verb ${formatFileSize(latest.bytesTransferred)}"
                                }
                            }
                            TransferStatus.COMPLETED -> if (latest.direction == TransferDirection.DOWNLOAD) "已下载到 Download/Blink" else "上传完成"
                            TransferStatus.FAILED -> latest.errorMessage ?: "传输失败"
                            TransferStatus.CANCELLED -> "传输已取消"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (latest.status == TransferStatus.RUNNING) {
                        IconButton(onClick = { TransferManager.cancelTask(latest.id, context) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "取消传输")
                        }
                    } else {
                        if (latest.status == TransferStatus.FAILED || latest.status == TransferStatus.CANCELLED) {
                            IconButton(onClick = { TransferManager.retryTask(latest.id) }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "重试")
                            }
                        }
                        IconButton(onClick = onDismissCompleted) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭")
                        }
                    }
                }
                if (latest.status == TransferStatus.RUNNING) {
                    if (latest.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = { latest.progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}
