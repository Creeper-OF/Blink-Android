package com.creeperof.blink.ui.viewer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val MAX_INLINE_TEXT_BYTES = 2 * 1024 * 1024L

val EDITABLE_TEXT_EXTENSIONS = setOf(
    "txt", "md", "json", "xml", "log", "ini", "conf", "cfg", "yaml", "yml",
    "kt", "kts", "java", "cpp", "cc", "c", "h", "hpp", "py", "js", "ts",
    "html", "htm", "css", "sh", "bat", "ps1", "csv", "properties", "gradle", "toml"
)

fun isEditableTextFile(file: File): Boolean {
    if (!file.isFile) return false
    val ext = file.extension.lowercase()
    return ext in EDITABLE_TEXT_EXTENSIONS && file.length() <= MAX_INLINE_TEXT_BYTES
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextEditorScreen(
    file: File,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var content by remember(file) { mutableStateOf("") }
    var original by remember(file) { mutableStateOf("") }
    var isLoading by remember(file) { mutableStateOf(true) }
    var loadError by remember(file) { mutableStateOf<String?>(null) }

    val isDirty = content != original

    LaunchedEffect(file) {
        isLoading = true
        loadError = null
        val res = withContext(Dispatchers.IO) {
            runCatching { file.readText(Charsets.UTF_8) }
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

    BackHandler(enabled = true) { onBack() }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (isDirty) "${file.name} *" else file.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !isLoading && loadError == null && isDirty,
                        onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching { file.writeText(content, Charsets.UTF_8) }
                                }
                                res.fold(
                                    onSuccess = {
                                        original = content
                                        snackbar.showSnackbar("已保存")
                                    },
                                    onFailure = {
                                        snackbar.showSnackbar("保存失败：${it.message}")
                                    }
                                )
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
        }
    }
}
