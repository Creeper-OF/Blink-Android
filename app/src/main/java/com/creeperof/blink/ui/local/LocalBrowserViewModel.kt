package com.creeperof.blink.ui.local

import android.os.Environment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.data.SortOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

enum class ClipboardMode {
    COPY,
    MOVE
}

data class PendingClipboard(
    val files: List<File>,
    val mode: ClipboardMode
)

data class LocalBrowserUiState(
    val rootDir: File = Environment.getExternalStorageDirectory(),
    val currentDir: File = Environment.getExternalStorageDirectory(),
    val activeCategory: FileCategory? = null,
    val items: List<LocalFileItem> = emptyList(),
    val isLoading: Boolean = false,
    val isGridView: Boolean = false,
    val showHidden: Boolean = false,
    val sortOrder: SortOrder = SortOrder.NAME_ASC,
    val searchQuery: String = "",
    val selectedPaths: Set<String> = emptySet(),
    val clipboard: PendingClipboard? = null,
    val message: String? = null
) {
    val isSelectionMode: Boolean get() = selectedPaths.isNotEmpty()
    val isAtRoot: Boolean get() = activeCategory == null && currentDir.absolutePath == rootDir.absolutePath

    val visibleItems: List<LocalFileItem>
        get() = if (searchQuery.isBlank()) {
            items
        } else {
            val q = searchQuery.trim().lowercase()
            items.filter { it.name.lowercase().contains(q) }
        }
}

class LocalBrowserViewModel(
    private val repository: LocalFileRepository = LocalFileRepository()
) : ViewModel() {

    private val _uiState = MutableStateFlow(LocalBrowserUiState())
    val uiState: StateFlow<LocalBrowserUiState> = _uiState.asStateFlow()

    fun refresh() {
        val state = _uiState.value
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val result = runCatching {
                if (state.activeCategory != null) {
                    repository.scanByCategory(state.rootDir, state.activeCategory)
                } else {
                    repository.listDirectory(state.currentDir, state.showHidden, state.sortOrder)
                }
            }
            result.fold(
                onSuccess = { list ->
                    _uiState.update { it.copy(items = list, isLoading = false, selectedPaths = emptySet()) }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isLoading = false, message = err.message ?: "读取目录失败") }
                }
            )
        }
    }

    fun openDirectory(dir: File) {
        _uiState.update {
            it.copy(
                currentDir = dir,
                activeCategory = null,
                searchQuery = "",
                selectedPaths = emptySet()
            )
        }
        refresh()
    }

    fun openCategory(category: FileCategory) {
        _uiState.update {
            it.copy(
                activeCategory = category,
                searchQuery = "",
                selectedPaths = emptySet()
            )
        }
        refresh()
    }

    fun navigateUp(): Boolean {
        val state = _uiState.value
        if (state.isSelectionMode) {
            clearSelection()
            return true
        }
        if (state.activeCategory != null) {
            _uiState.update { it.copy(activeCategory = null, searchQuery = "") }
            refresh()
            return true
        }
        if (state.currentDir.absolutePath != state.rootDir.absolutePath) {
            val parent = state.currentDir.parentFile ?: return false
            openDirectory(parent)
            return true
        }
        return false
    }

    fun toggleGridView() {
        _uiState.update { it.copy(isGridView = !it.isGridView) }
    }

    fun toggleShowHidden() {
        _uiState.update { it.copy(showHidden = !it.showHidden) }
        refresh()
    }

    fun setSortOrder(order: SortOrder) {
        _uiState.update { it.copy(sortOrder = order) }
        refresh()
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun toggleSelection(path: String) {
        _uiState.update { state ->
            val next = state.selectedPaths.toMutableSet()
            if (!next.add(path)) next.remove(path)
            state.copy(selectedPaths = next)
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedPaths = emptySet()) }
    }

    fun startClipboard(mode: ClipboardMode) {
        val selected = selectedFiles()
        if (selected.isEmpty()) return
        _uiState.update {
            it.copy(
                clipboard = PendingClipboard(selected, mode),
                selectedPaths = emptySet(),
                message = if (mode == ClipboardMode.COPY) {
                    "已选择 ${selected.size} 项，请进入目标目录粘贴"
                } else {
                    "已剪切 ${selected.size} 项，请进入目标目录粘贴"
                }
            )
        }
    }

    fun cancelClipboard() {
        _uiState.update { it.copy(clipboard = null) }
    }

    fun pasteHere() {
        val clip = _uiState.value.clipboard ?: return
        val destDir = _uiState.value.currentDir
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val result = runCatching {
                when (clip.mode) {
                    ClipboardMode.COPY -> repository.copyFiles(clip.files, destDir)
                    ClipboardMode.MOVE -> repository.moveFiles(clip.files, destDir)
                }
            }
            result.fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            clipboard = null,
                            message = if (clip.mode == ClipboardMode.COPY) "复制完成" else "移动完成"
                        )
                    }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isLoading = false, message = err.message ?: "粘贴失败") }
                }
            )
        }
    }

    fun createFolder(name: String) {
        val parent = _uiState.value.currentDir
        viewModelScope.launch {
            runCatching { repository.createFolder(parent, name) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "已创建文件夹：$name") }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(message = err.message ?: "创建失败") }
                }
            )
        }
    }

    fun renameItem(target: File, newName: String) {
        viewModelScope.launch {
            runCatching { repository.renameFile(target, newName) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "已重命名为 $newName", selectedPaths = emptySet()) }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(message = err.message ?: "重命名失败") }
                }
            )
        }
    }

    fun deleteSelected(explicitTargets: List<File>? = null) {
        val targets = explicitTargets ?: selectedFiles()
        if (targets.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            runCatching { repository.deleteFiles(targets) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(selectedPaths = emptySet(), message = "已删除 ${targets.size} 项") }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isLoading = false, message = err.message ?: "删除失败") }
                }
            )
        }
    }

    fun zipSelected(archiveName: String) {
        val targets = selectedFiles()
        if (targets.isEmpty()) return
        val fileName = if (archiveName.lowercase().endsWith(".zip")) archiveName else "$archiveName.zip"
        val destZip = File(_uiState.value.currentDir, fileName)
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            runCatching { repository.zipFiles(targets, destZip) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(selectedPaths = emptySet(), message = "已压缩为 $fileName") }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isLoading = false, message = err.message ?: "压缩失败") }
                }
            )
        }
    }

    fun unzipItem(zipFile: File) {
        val destDir = File(zipFile.parentFile ?: _uiState.value.currentDir, zipFile.nameWithoutExtension)
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            runCatching { repository.unzipFile(zipFile, destDir) }.fold(
                onSuccess = {
                    _uiState.update { it.copy(message = "已解压到 ${destDir.name}") }
                    refresh()
                },
                onFailure = { err ->
                    _uiState.update { it.copy(isLoading = false, message = err.message ?: "解压失败") }
                }
            )
        }
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun selectedFiles(): List<File> {
        val paths = _uiState.value.selectedPaths
        return _uiState.value.items.filter { it.path in paths }.map { it.file }
    }
}
