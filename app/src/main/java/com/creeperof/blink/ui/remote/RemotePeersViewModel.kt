package com.creeperof.blink.ui.remote

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.protocol.LanDiscoveryClient
import com.creeperof.blink.protocol.LanPeer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class RemotePeersUiState(
    val discoveredPeers: List<LanPeer> = emptyList(),
    val manualPeers: List<LanPeer> = emptyList(),
    val isScanning: Boolean = false,
    val statusNote: String? = null
)

class RemotePeersViewModel(application: Application) : AndroidViewModel(application) {
    private val peerStore = SavedPeerStore(application)

    private val _uiState = MutableStateFlow(
        RemotePeersUiState(manualPeers = peerStore.loadManualPeers())
    )
    val uiState: StateFlow<RemotePeersUiState> = _uiState.asStateFlow()

    init {
        scanLan()
    }

    fun scanLan() {
        viewModelScope.launch {
            _uiState.update { it.copy(isScanning = true, statusNote = null) }
            val result = runCatching {
                LanDiscoveryClient.discoverPeers(getApplication(), timeoutMs = 1500)
            }
            result.fold(
                onSuccess = { peers ->
                    _uiState.update {
                        it.copy(
                            discoveredPeers = peers,
                            manualPeers = peerStore.loadManualPeers(),
                            isScanning = false,
                            statusNote = if (peers.isEmpty()) {
                                "未发现局域网内的电脑端 Blink，请确认电脑与手机在同一 Wi-Fi 并已开启 Blink 共享服务"
                            } else {
                                null
                            }
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isScanning = false,
                            statusNote = "扫描失败：${err.message ?: "请检查 Wi-Fi 连接"}"
                        )
                    }
                }
            )
        }
    }

    fun addManualPeer(peer: LanPeer) {
        peerStore.saveManualPeer(peer)
        _uiState.update { it.copy(manualPeers = peerStore.loadManualPeers()) }
    }

    fun removeManualPeer(peerId: String) {
        peerStore.removeManualPeer(peerId)
        _uiState.update { it.copy(manualPeers = peerStore.loadManualPeers()) }
    }
}
