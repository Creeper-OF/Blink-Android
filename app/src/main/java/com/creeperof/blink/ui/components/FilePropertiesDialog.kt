package com.creeperof.blink.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    var computedSize by remember(file) { mutableLongStateOf(if (file.isDirectory) -1L else file.length()) }
    var itemSummary by remember(file) { mutableStateOf("") }

    LaunchedEffect(file) {
        if (file.isDirectory) {
            val (totalBytes, fileCount, dirCount) = withContext(Dispatchers.IO) {
                var bytes = 0L
                var files = 0
                var dirs = 0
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
                Triple(bytes, files, dirs)
            }
            computedSize = totalBytes
            itemSummary = "$fileCount 个文件，$dirCount 个文件夹"
        }
    }

    val permText = buildString {
        append(if (file.canRead()) "r" else "-")
        append(if (file.canWrite()) "w" else "-")
        append(if (file.canExecute()) "x" else "-")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("属性") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PropertyRow("名称", file.name)
                PropertyRow("类型", if (file.isDirectory) "文件夹" else (file.extension.uppercase().ifEmpty { "文件" }))
                PropertyRow("路径", file.absolutePath)
                PropertyRow(
                    "大小",
                    if (computedSize < 0L) "正在计算..." else "${formatFileSize(computedSize)} ($computedSize B)"
                )
                if (itemSummary.isNotEmpty()) {
                    PropertyRow("包含", itemSummary)
                }
                PropertyRow("修改时间", dateFmt.format(Date(file.lastModified())))
                PropertyRow("权限", permText)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("确定") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Path", file.absolutePath))
                    onCopiedPath()
                }
            ) {
                Text("复制路径")
            }
        }
    )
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
