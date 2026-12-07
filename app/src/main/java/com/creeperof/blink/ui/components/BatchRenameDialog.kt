package com.creeperof.blink.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.creeperof.blink.protocol.WebDavEntry
import java.io.File

enum class BatchRenameMode(val label: String) {
    PREFIX_SUFFIX("前后缀"),
    FIND_REPLACE("查找替换"),
    SEQUENCE("序号命名")
}

data class RemoteBatchRenameEntry(
    val source: WebDavEntry,
    val newName: String
)

data class BatchRenameEntry(
    val source: File,
    val newName: String
)

object BatchRenamePlanner {
    fun plan(
        files: List<File>,
        mode: BatchRenameMode,
        arg1: String,
        arg2: String,
        startIndex: Int = 1
    ): List<BatchRenameEntry> {
        return files.mapIndexed { idx, file ->
            val oldName = file.name
            val dot = if (file.isDirectory) -1 else oldName.lastIndexOf('.')
            val stem = if (dot > 0) oldName.substring(0, dot) else oldName
            val ext = if (dot > 0) oldName.substring(dot) else ""

            val rawNew = when (mode) {
                BatchRenameMode.PREFIX_SUFFIX -> "${arg1}${stem}${arg2}${ext}"
                BatchRenameMode.FIND_REPLACE -> {
                    val replaced = if (arg1.isEmpty()) stem else stem.replace(arg1, arg2)
                    "$replaced$ext"
                }
                BatchRenameMode.SEQUENCE -> {
                    val base = arg1.trim().ifEmpty { "File" }
                    val num = (startIndex + idx).toString().padStart(3, '0')
                    "${base}_${num}${ext}"
                }
            }.trim().replace('/', '_').replace('\\', '_')

            BatchRenameEntry(source = file, newName = rawNew.ifEmpty { oldName })
        }
    }

    fun planRemote(
        entries: List<WebDavEntry>,
        mode: BatchRenameMode,
        arg1: String,
        arg2: String,
        startIndex: Int = 1
    ): List<RemoteBatchRenameEntry> {
        return entries.mapIndexed { idx, entry ->
            val oldName = entry.name
            val dot = if (entry.isDirectory) -1 else oldName.lastIndexOf('.')
            val stem = if (dot > 0) oldName.substring(0, dot) else oldName
            val ext = if (dot > 0) oldName.substring(dot) else ""

            val rawNew = when (mode) {
                BatchRenameMode.PREFIX_SUFFIX -> "${arg1}${stem}${arg2}${ext}"
                BatchRenameMode.FIND_REPLACE -> {
                    val replaced = if (arg1.isEmpty()) stem else stem.replace(arg1, arg2)
                    "$replaced$ext"
                }
                BatchRenameMode.SEQUENCE -> {
                    val base = arg1.trim().ifEmpty { "File" }
                    val num = (startIndex + idx).toString().padStart(3, '0')
                    "${base}_${num}${ext}"
                }
            }.trim().replace('/', '_').replace('\\', '_')

            RemoteBatchRenameEntry(source = entry, newName = rawNew.ifEmpty { oldName })
        }
    }
}

@Composable
fun BatchRenameDialog(
    files: List<File>,
    onConfirm: (List<BatchRenameEntry>) -> Unit,
    onDismiss: () -> Unit
) {
    var mode by remember { mutableStateOf(BatchRenameMode.PREFIX_SUFFIX) }
    var arg1 by remember { mutableStateOf("") }
    var arg2 by remember { mutableStateOf("") }

    val preview = remember(files, mode, arg1, arg2) {
        BatchRenamePlanner.plan(files, mode, arg1, arg2)
    }
    val hasChanges = preview.any { it.newName != it.source.name }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量重命名（${files.size} 项）", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    BatchRenameMode.entries.forEach { m ->
                        FilterChip(
                            selected = mode == m,
                            onClick = {
                                mode = m
                                arg1 = ""
                                arg2 = ""
                            },
                            label = { Text(m.label, fontSize = 12.sp) },
                            modifier = Modifier.height(30.dp)
                        )
                    }
                }

                when (mode) {
                    BatchRenameMode.PREFIX_SUFFIX -> {
                        OutlinedTextField(
                            value = arg1,
                            onValueChange = { arg1 = it },
                            label = { Text("添加前缀") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = arg2,
                            onValueChange = { arg2 = it },
                            label = { Text("添加后缀（扩展名前）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    BatchRenameMode.FIND_REPLACE -> {
                        OutlinedTextField(
                            value = arg1,
                            onValueChange = { arg1 = it },
                            label = { Text("查找内容") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = arg2,
                            onValueChange = { arg2 = it },
                            label = { Text("替换为") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    BatchRenameMode.SEQUENCE -> {
                        OutlinedTextField(
                            value = arg1,
                            onValueChange = { arg1 = it },
                            label = { Text("基础名称（生成 名称_001）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                HorizontalDivider()
                Text("实时预览", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 150.dp)
                ) {
                    items(preview.take(20), key = { it.source.absolutePath }) { row ->
                        Text(
                            text = "${row.source.name}  →  ${row.newName}",
                            fontSize = 11.sp,
                            color = if (row.newName != row.source.name) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(
                enabled = hasChanges,
                onClick = { onConfirm(preview) }
            ) {
                Text("应用重命名")
            }
        }
    )
}


@Composable
fun RemoteBatchRenameDialog(
    entries: List<WebDavEntry>,
    onConfirm: (List<RemoteBatchRenameEntry>) -> Unit,
    onDismiss: () -> Unit
) {
    var mode by remember { mutableStateOf(BatchRenameMode.PREFIX_SUFFIX) }
    var arg1 by remember { mutableStateOf("") }
    var arg2 by remember { mutableStateOf("") }

    val preview = remember(entries, mode, arg1, arg2) {
        BatchRenamePlanner.planRemote(entries, mode, arg1, arg2)
    }
    val hasChanges = preview.any { it.newName != it.source.name }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("远端批量重命名（${entries.size} 项）", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    BatchRenameMode.entries.forEach { m ->
                        FilterChip(
                            selected = mode == m,
                            onClick = {
                                mode = m
                                arg1 = ""
                                arg2 = ""
                            },
                            label = { Text(m.label, fontSize = 12.sp) }
                        )
                    }
                }
                when (mode) {
                    BatchRenameMode.PREFIX_SUFFIX -> {
                        OutlinedTextField(value = arg1, onValueChange = { arg1 = it }, label = { Text("前缀") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = arg2, onValueChange = { arg2 = it }, label = { Text("后缀（扩展名前）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    BatchRenameMode.FIND_REPLACE -> {
                        OutlinedTextField(value = arg1, onValueChange = { arg1 = it }, label = { Text("查找文本") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = arg2, onValueChange = { arg2 = it }, label = { Text("替换为") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    BatchRenameMode.SEQUENCE -> {
                        OutlinedTextField(value = arg1, onValueChange = { arg1 = it }, label = { Text("基础名称（如 Video）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                }
                HorizontalDivider()
                Text("预览（前 ${minOf(preview.size, 8)} 项）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
                ) {
                    items(preview.take(8)) { item ->
                        Text(
                            text = "${item.source.name}  →  ${item.newName}",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = hasChanges, onClick = { onConfirm(preview) }) { Text("应用重命名") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
