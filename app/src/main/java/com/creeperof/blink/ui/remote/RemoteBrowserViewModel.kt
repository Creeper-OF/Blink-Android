package com.creeperof.blink.ui.remote

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.protocol.BlinkRemoteException
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.service.TransferManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class RemoteBrowserUiState(
    val peer: LanPeer? = null,
    val currentPath: String = "/",
    val entries: List<WebDavEntry> = emptyList(),
    val isLoading: Boolean = false,
    val isGridView: Boolean = false,
    val needsAuth: Boolean = false,
    val credentials: PeerCredentials? = null,
    val error: String? = null,
    val message: String? = null
) {
    val isAtRoot: Boolean get() = currentPath == "/"
}

class RemoteBrowserViewModel(application: Application) : AndroidViewModel(application) {
    private val client = BlinkWebDavClient()
    private val peerStore = SavedPeerStore(application)

    private val _uiState = MutableStateFlow(RemoteBrowserUiState())
    val uiState: StateFlow<RemoteBrowserUiState> = _uiState.asStateFlow()

    fun attachPeer(peer: LanPeer) {
        val savedCreds = peerStore.getCredentials(peer.id)
        _uiState.value = RemoteBrowserUiState(
            peer = peer,
            currentPath = "/",
            credentials = savedCreds
        )
        loadDirectory("/")
    }

    fun loadDirectory(path: String = _uiState.value.currentPath) {
        val peer = _uiState.value.peer ?: return
        val creds = _uiState.value.credentials
        viewModelScope.launch {
            _uiState.update { it.copy(currentPath = path, isLoading = true, error = null, needsAuth = false) }
            runCatching { client.listDirectory(peer, path, creds) }.fold(
                onSuccess = { list ->
                    if (creds != null) peerStore.saveCredentials(peer.id, creds)
                    _uiState.update { it.copy(entries = list, isLoading = false, needsAuth = false) }
                },
                onFailure = { err ->
                    when (err) {
                        is BlinkRemoteException.AuthRequired -> {
                            _uiState.update { it.copy(isLoading = false, needsAuth = true) }
                        }
                        else -> {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = err.message ?: "无法连接到电脑端 Blink"
                                )
                            }
                        }
                    }
                }
            )
        }
    }

    fun submitCredentials(credentials: PeerCredentials) {
        _uiState.update { it.copy(credentials = credentials, needsAuth = false) }
        loadDirectory(_uiState.value.currentPath)
    }

    fun dismissAuth() {
        _uiState.update { it.copy(needsAuth = false) }
    }

    fun navigateUp(): Boolean {
        val current = _uiState.value.currentPath
        if (current == "/") return false
        val parent = current.substringBeforeLast('/', "").ifEmpty { "/" }
        loadDirectory(parent)
        return true
    }

    fun toggleGridView() {
        _uiState.update { it.copy(isGridView = !it.isGridView) }
    }

    fun createFolder(name: String) {
        val peer = _uiState.value.peer ?: return
        val current = _uiState.value.currentPath
        val creds = _uiState.value.credentials
        viewModelScope.launch {
            runCatching { client.createDirectory(peer, current, name, creds) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "已在电脑端创建文件夹：$name") }
                    loadDirectory(current)
                },
                onFailure = { err ->
                    _uiState.update { it.copy(message = err.message ?: "创建文件夹失败") }
                }
            )
        }
    }

    fun deleteEntry(entry: WebDavEntry) {
        val peer = _uiState.value.peer ?: return
        val creds = _uiState.value.credentials
        viewModelScope.launch {
            runCatching { client.deleteEntry(peer, entry.remotePath, creds) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "已删除：${entry.name}") }
                    loadDirectory(_uiState.value.currentPath)
                },
                onFailure = { err ->
                    _uiState.update { it.copy(message = err.message ?: "删除失败") }
                }
            )
        }
    }

    fun downloadEntry(entry: WebDavEntry) {
        val peer = _uiState.value.peer ?: return
        val app = getApplication<Application>()
        val downloadRoot = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Blink"
        )
        val destFile = File(downloadRoot, entry.name)
        TransferManager.enqueueDownload(
            context = app,
            peer = peer,
            remotePath = entry.remotePath,
            fileName = entry.name,
            destFile = destFile,
            credentials = _uiState.value.credentials
        ) { result ->
            result.fold(
                onSuccess = { _uiState.update { s -> s.copy(message = "已下载到 Download/Blink/${entry.name}") } },
                onFailure = { err -> _uiState.update { s -> s.copy(message = err.message ?: "下载失败") } }
            )
        }
    }

    fun uploadFromUri(uri: Uri) {
        val peer = _uiState.value.peer ?: return
        val remoteDir = _uiState.value.currentPath
        if (remoteDir == "/") {
            _uiState.update { it.copy(message = "请先进入一个具体的共享目录再上传文件") }
            return
        }
        val app = getApplication<Application>()
        val creds = _uiState.value.credentials
        viewModelScope.launch {
            val tempFile = withContext(Dispatchers.IO) {
                copyUriToTempFile(app, uri)
            }
            if (tempFile == null) {
                _uiState.update { it.copy(message = "无法读取所选本地文件") }
                return@launch
            }
            TransferManager.enqueueUpload(
                context = app,
                peer = peer,
                remoteDirPath = remoteDir,
                localFile = tempFile,
                credentials = creds
            ) { result ->
                tempFile.delete()
                result.fold(
                    onSuccess = {
                        _uiState.update { s -> s.copy(message = "已上传：${tempFile.name}") }
                        loadDirectory(remoteDir)
                    },
                    onFailure = { err ->
                        _uiState.update { s -> s.copy(message = err.message ?: "上传失败") }
                    }
                )
            }
        }
    }

    fun buildMediaUrl(entry: WebDavEntry): String? {
        val peer = _uiState.value.peer ?: return null
        return client.buildDavUrl(peer, entry.remotePath, isDirectory = false)
    }

    fun buildAuthHeader(): String? = client.buildAuthHeader(_uiState.value.credentials)

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private fun copyUriToTempFile(app: Application, uri: Uri): File? {
        return runCatching {
            val displayName = resolveDisplayName(app, uri) ?: "upload_${System.currentTimeMillis()}"
            val cacheDir = File(app.cacheDir, "blink_uploads").apply { mkdirs() }
            val outFile = File(cacheDir, displayName)
            app.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null
            outFile
        }.getOrNull()
    }

    private fun resolveDisplayName(app: Application, uri: Uri): String? {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
