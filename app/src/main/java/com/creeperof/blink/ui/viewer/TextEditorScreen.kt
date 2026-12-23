package com.creeperof.blink.ui.viewer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.creeperof.blink.data.BlinkRootShell
import com.creeperof.blink.ui.components.BlinkHudToastOverlay
import com.creeperof.blink.ui.components.rememberBlinkToastState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val MAX_INLINE_TEXT_BYTES = 2 * 1024 * 1024L

val EDITABLE_TEXT_EXTENSIONS = setOf(
    "txt", "md", "json", "xml", "log", "ini", "conf", "cfg", "yaml", "yml",
    "kt", "kts", "java", "cpp", "cc", "c", "h", "hpp", "py", "js", "ts",
    "html", "htm", "css", "sh", "bat", "ps1", "csv", "properties", "gradle", "toml",
    "prop", "rc", "list", "env"
)

private val EDITABLE_EXTENSIONLESS_NAMES = setOf(
    "hosts", "fstab", "passwd", "group", "cmdline", "mounts", "version"
)

fun isEditableTextName(name: String, sizeBytes: Long): Boolean {
    if (sizeBytes !in 0L..MAX_INLINE_TEXT_BYTES) return false
    val lower = name.lowercase()
    if (lower in EDITABLE_EXTENSIONLESS_NAMES || lower.startsWith("fstab.")) return true
    val ext = lower.substringAfterLast('.', "")
    return ext in EDITABLE_TEXT_EXTENSIONS
}

fun isEditableTextFile(file: File): Boolean {
    if (!file.isFile) return false
    return isEditableTextName(file.name, file.length())
}

private fun readTextWithRootFallback(file: File): String {
    return runCatching {
        file.readText(Charsets.UTF_8)
    }.recoverCatching { err ->
        val bytes = BlinkRootShell.readFileBytes(file.absolutePath, MAX_INLINE_TEXT_BYTES)
            ?: throw err
        bytes.toString(Charsets.UTF_8)
    }.getOrThrow()
}

private fun writeTextWithRootFallback(file: File, content: String) {
    runCatching {
        file.writeText(content, Charsets.UTF_8)
    }.recoverCatching { err ->
        val ok = BlinkRootShell.writeFileBytes(file.absolutePath, content.toByteArray(Charsets.UTF_8))
        if (!ok) throw IOException(err.message ?: "无法写入文件（可能为只读分区或无 Root 权限）")
    }.getOrThrow()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextEditorScreen(
    file: File,
    displayTitle: String? = null,
    onAfterSave: (suspend () -> Result<Unit>)? = null,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val hudToast = rememberBlinkToastState()
    var content by remember(file) { mutableStateOf("") }
    var original by remember(file) { mutableStateOf("") }
    var isLoading by remember(file) { mutableStateOf(true) }
    var isSaving by remember(file) { mutableStateOf(false) }
    var loadError by remember(file) { mutableStateOf<String?>(null) }

    val isDirty = content != original
    val titleText = displayTitle ?: file.name

    LaunchedEffect(file) {
        isLoading = true
        loadError = null
        val res = withContext(Dispatchers.IO) {
            runCatching { readTextWithRootFallback(file) }
        }
        res.fold(
            onSuccess = {
                content = it
                original = it
                isLoading = false
            },
            onFailure = {
                loadError = it.message ?: "读取文件失败"
                isLoading = false
            }
        )
    }

    var showUnsavedDialog by remember { mutableStateOf(false) }

    val requestExit: () -> Unit = {
        if (isDirty && !isSaving) {
            showUnsavedDialog = true
        } else {
            onBack()
        }
    }

    BackHandler(enabled = true) { requestExit() }

    if (showUnsavedDialog) {
        AlertDialog(
            onDismissRequest = { showUnsavedDialog = false },
            title = { Text("有未保存的修改") },
            text = { Text("确定要放弃对「$titleText」的更改并返回吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnsavedDialog = false
                        scope.launch {
                            isSaving = true
                            val localRes = withContext(Dispatchers.IO) {
                                runCatching { writeTextWithRootFallback(file, content) }
                            }
                            localRes.fold(
                                onSuccess = {
                                    if (onAfterSave != null) {
                                        val syncRes = onAfterSave()
                                        if (syncRes.isSuccess) {
                                            original = content
                                            isSaving = false
                                            onBack()
                                        } else {
                                            isSaving = false
                                            hudToast.show("回传远端失败：${syncRes.exceptionOrNull()?.message}")
                                        }
                                    } else {
                                        original = content
                                        isSaving = false
                                        onBack()
                                    }
                                },
                                onFailure = {
                                    isSaving = false
                                    hudToast.show("保存失败：${it.message}")
                                }
                            )
                        }
                    }
                ) { Text("保存并退出") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showUnsavedDialog = false
                        onBack()
                    }
                ) { Text("放弃修改") }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (isDirty) "$titleText *" else titleText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = requestExit) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !isLoading && !isSaving && loadError == null && isDirty,
                        onClick = {
                            scope.launch {
                                isSaving = true
                                val localRes = withContext(Dispatchers.IO) {
                                    runCatching { writeTextWithRootFallback(file, content) }
                                }
                                localRes.fold(
                                    onSuccess = {
                                        if (onAfterSave != null) {
                                            val syncRes = onAfterSave()
                                            syncRes.fold(
                                                onSuccess = {
                                                    original = content
                                                    hudToast.show("已保存并同步到远端")
                                                },
                                                onFailure = { err ->
                                                    hudToast.show("本地已写，但同步远端失败：${err.message}")
                                                }
                                            )
                                        } else {
                                            original = content
                                            hudToast.show("已保存")
                                        }
                                    },
                                    onFailure = {
                                        hudToast.show("保存失败：${it.message}")
                                    }
                                )
                                isSaving = false
                            }
                        }
                    ) {
                        Icon(Icons.Rounded.Save, contentDescription = "保存")
                    }
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                loadError != null -> Text(
                    text = loadError!!,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                )
                else -> BasicTextField(
                    value = content,
                    onValueChange = { content = it },
                    textStyle = TextStyle(
                        color = MaterialTheme.colorScheme.onBackground,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        lineHeight = 20.sp
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(14.dp)
                )
            }
            BlinkHudToastOverlay(state = hudToast)
        }
    }
}
