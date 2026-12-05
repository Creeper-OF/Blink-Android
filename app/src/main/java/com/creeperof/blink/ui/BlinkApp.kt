package com.creeperof.blink.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.service.TransferManager
import com.creeperof.blink.ui.components.TransferBanner
import com.creeperof.blink.ui.local.LocalBrowserScreen
import com.creeperof.blink.ui.local.LocalBrowserViewModel
import com.creeperof.blink.ui.remote.RemoteBrowserScreen
import com.creeperof.blink.ui.remote.RemoteBrowserViewModel
import com.creeperof.blink.ui.remote.RemotePeersScreen
import com.creeperof.blink.ui.remote.RemotePeersViewModel
import com.creeperof.blink.ui.viewer.MediaViewerPayload
import com.creeperof.blink.ui.viewer.MediaViewerScreen

@Composable
fun BlinkApp() {
    val localViewModel: LocalBrowserViewModel = viewModel()
    val peersViewModel: RemotePeersViewModel = viewModel()
    val remoteBrowserViewModel: RemoteBrowserViewModel = viewModel()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var activePeer by remember { mutableStateOf<LanPeer?>(null) }
    var mediaPayload by remember { mutableStateOf<MediaViewerPayload?>(null) }

    val transferTasks by TransferManager.tasks.collectAsState()

    val currentMedia = mediaPayload
    if (currentMedia != null) {
        MediaViewerScreen(
            payload = currentMedia,
            onBack = { mediaPayload = null }
        )
        return
    }

    Scaffold(
        bottomBar = {
            if (activePeer == null) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                        label = { Text("本地文件") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Rounded.Devices, contentDescription = null) },
                        label = { Text("电脑互联") }
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            TransferBanner(
                tasks = transferTasks,
                onDismissCompleted = { TransferManager.dismissCompleted() }
            )
            Box(modifier = Modifier.weight(1f)) {
                if (activePeer != null) {
                    RemoteBrowserScreen(
                        viewModel = remoteBrowserViewModel,
                        onExitPeer = { activePeer = null },
                        onOpenRemoteMedia = { title, url, auth, isVideo, isAudio ->
                            mediaPayload = MediaViewerPayload(
                                title = title,
                                remoteUrl = url,
                                authHeader = auth,
                                isVideo = isVideo,
                                isAudio = isAudio
                            )
                        }
                    )
                } else if (selectedTab == 0) {
                    LocalBrowserScreen(
                        viewModel = localViewModel,
                        onOpenLocalMedia = { file, isVideo, isAudio ->
                            mediaPayload = MediaViewerPayload(
                                title = file.name,
                                localFile = file,
                                isVideo = isVideo,
                                isAudio = isAudio
                            )
                        }
                    )
                } else {
                    RemotePeersScreen(
                        viewModel = peersViewModel,
                        onOpenPeer = { peer ->
                            activePeer = peer
                            remoteBrowserViewModel.attachPeer(peer)
                        }
                    )
                }
            }
        }
    }
}
