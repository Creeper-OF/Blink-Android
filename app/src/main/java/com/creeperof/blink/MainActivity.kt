package com.creeperof.blink

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.ui.BlinkApp
import com.creeperof.blink.ui.theme.BlinkTheme
import com.creeperof.blink.ui.workspace.WorkspaceViewModel

class MainActivity : ComponentActivity() {
    private val workspaceViewModel: WorkspaceViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleShareIntentIfPresent(intent)
        }
        setContent {
            val state by workspaceViewModel.uiState.collectAsState()
            BlinkTheme(themeMode = state.themeMode) {
                BlinkApp(viewModel = workspaceViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntentIfPresent(intent)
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

    private fun handleShareIntentIfPresent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) return
        val type = incoming.type.orEmpty()
        // Consume once so configuration changes never replay the share action
        incoming.action = Intent.ACTION_MAIN

        if (type.startsWith("image/", ignoreCase = true)) {
            val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                incoming.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            val clipUri = streamUri ?: incoming.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            if (clipUri != null) {
                ClipboardSyncManager.pushSharedImageWithAutoStart(this, clipUri) { _, msg ->
                    workspaceViewModel.showMessage(msg)
                }
            }
        } else if (type.startsWith("text/", ignoreCase = true)) {
            val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotEmpty() }
            if (sharedText != null) {
                ClipboardSyncManager.pushSharedTextWithAutoStart(this, sharedText) { _, msg ->
                    workspaceViewModel.showMessage(msg)
                }
            }
        }
    }
}
