package com.creeperof.blink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.ui.BlinkApp
import com.creeperof.blink.ui.theme.BlinkTheme
import com.creeperof.blink.ui.workspace.WorkspaceViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val workspaceViewModel: WorkspaceViewModel = viewModel()
            val state by workspaceViewModel.uiState.collectAsState()
            BlinkTheme(themeMode = state.themeMode) {
                BlinkApp(viewModel = workspaceViewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (ClipboardSyncManager.state.value.isRunning) {
            ClipboardSyncManager.syncCurrentClipboardSilently(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ClipboardSyncManager.state.value.isRunning) {
            ClipboardSyncManager.syncCurrentClipboardSilently(this)
        }
    }
}
