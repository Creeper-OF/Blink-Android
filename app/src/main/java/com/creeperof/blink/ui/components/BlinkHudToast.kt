package com.creeperof.blink.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Stable
class BlinkToastState {
    var message by mutableStateOf<String?>(null)
        private set
    var seq by mutableLongStateOf(0L)
        private set

    fun show(text: String) {
        message = text
        seq++
    }

    fun dismiss() {
        message = null
    }
}

@Composable
fun rememberBlinkToastState(): BlinkToastState = remember { BlinkToastState() }

/**
 * Lightweight, semi-transparent, click-through HUD toast pill positioned slightly elevated
 * above bottom floating controls, with half the duration of standard Material Snackbars (1.8s).
 */
@Composable
fun BlinkHudToastOverlay(
    state: BlinkToastState,
    bottomOffset: Dp = 112.dp,
    durationMs: Long = 1800L,
    modifier: Modifier = Modifier
) {
    val msg = state.message
    val seq = state.seq

    LaunchedEffect(seq, msg) {
        if (msg != null) {
            delay(durationMs)
            state.dismiss()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(bottom = bottomOffset, start = 24.dp, end = 24.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        AnimatedVisibility(
            visible = msg != null,
            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.94f, animationSpec = tween(150)),
            exit = fadeOut(tween(180)) + scaleOut(targetScale = 0.96f, animationSpec = tween(180))
        ) {
            val shape = RoundedCornerShape(20.dp)
            Box(
                modifier = Modifier
                    .widthIn(max = 288.dp)
                    .clip(shape)
                    .background(Color(0xB316181D))
                    .border(0.6.dp, Color.White.copy(alpha = 0.16f), shape)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    text = msg.orEmpty(),
                    color = Color.White.copy(alpha = 0.95f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
