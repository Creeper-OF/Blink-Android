package com.creeperof.blink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class SelectionMenuAction(
    val label: String,
    val isDestructive: Boolean = false,
    val onClick: () -> Unit
)

/**
 * Text-first collapsible floating selection dock & paste capsule.
 * - Replaces crowded TopAppBar action icons with clear Chinese text buttons at thumb height.
 * - Single-pane shows: 复制 · 剪切 · 删除 · 更多 (with collapse-to-pill toggle).
 * - Dual-pane shows: 复制到对侧 · 移动到对侧 · 删除 · 更多.
 * - When clipboard is active (and not selecting), transforms into a clean bottom-right Paste pill.
 */
@Composable
fun FloatingSelectionDock(
    isSelectionMode: Boolean,
    selectedCount: Int,
    isDualPane: Boolean,
    isZipMode: Boolean,
    canCopyOrMove: Boolean,
    onCopy: () -> Unit,
    onCutOrMove: () -> Unit,
    onDelete: () -> Unit,
    onExtractZip: () -> Unit,
    moreActions: List<SelectionMenuAction>,
    pasteLabel: String?,
    onPaste: () -> Unit,
    onCancelPaste: () -> Unit,
    modifier: Modifier = Modifier
) {
    var collapsedToBall by remember { mutableStateOf(false) }
    var moreExpanded by remember { mutableStateOf(false) }

    // Reset collapsed/menu state whenever selection exits
    LaunchedEffect(isSelectionMode) {
        if (!isSelectionMode) {
            collapsedToBall = false
            moreExpanded = false
        }
    }

    // Back press closes the "More" popup first before exiting selection mode
    BackHandler(enabled = isSelectionMode && moreExpanded) {
        moreExpanded = false
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 14.dp),
        contentAlignment = Alignment.BottomEnd
    ) {
        // 1. Selection floating capsule / ball
        AnimatedVisibility(
            visible = isSelectionMode,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 })
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // "More" pure-text floating menu above the capsule
                AnimatedVisibility(
                    visible = moreExpanded && !collapsedToBall && moreActions.isNotEmpty(),
                    enter = fadeIn() + scaleIn(initialScale = 0.92f),
                    exit = fadeOut() + scaleOut(targetScale = 0.92f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 8.dp,
                        shadowElevation = 10.dp,
                        border = BorderStroke(
                            width = 0.8.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        ),
                        modifier = Modifier.widthIn(min = 164.dp, max = 230.dp)
                    ) {
                        Column(modifier = Modifier.padding(vertical = 6.dp)) {
                            moreActions.forEachIndexed { idx, action ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            moreExpanded = false
                                            action.onClick()
                                        }
                                        .padding(horizontal = 18.dp, vertical = 12.dp)
                                ) {
                                    Text(
                                        text = action.label,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (action.isDestructive) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (idx < moreActions.lastIndex) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                        modifier = Modifier.padding(horizontal = 12.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Collapsible capsule <-> floating ball
                AnimatedContent(
                    targetState = collapsedToBall,
                    transitionSpec = {
                        (fadeIn(spring(stiffness = Spring.StiffnessMedium)) + scaleIn(initialScale = 0.88f)) togetherWith
                            (fadeOut(spring(stiffness = Spring.StiffnessMedium)) + scaleOut(targetScale = 0.88f))
                    },
                    label = "selection_dock_collapse"
                ) { isBall ->
                    if (isBall) {
                        Surface(
                            onClick = { collapsedToBall = false },
                            shape = RoundedCornerShape(28.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            tonalElevation = 6.dp,
                            shadowElevation = 8.dp,
                            border = BorderStroke(
                                width = 1.dp,
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                            )
                        ) {
                            Text(
                                text = "操作 ($selectedCount)",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 13.dp)
                            )
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(28.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            tonalElevation = 8.dp,
                            shadowElevation = 10.dp,
                            border = BorderStroke(
                                width = 0.8.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                            )
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                if (isZipMode) {
                                    DockTextAction(
                                        label = "提取选中",
                                        color = MaterialTheme.colorScheme.primary,
                                        onClick = onExtractZip
                                    )
                                } else {
                                    if (canCopyOrMove) {
                                        DockTextAction(
                                            label = if (isDualPane) "复制到对侧" else "复制",
                                            onClick = {
                                                moreExpanded = false
                                                onCopy()
                                            }
                                        )
                                        DockTextAction(
                                            label = if (isDualPane) "移动到对侧" else "剪切",
                                            onClick = {
                                                moreExpanded = false
                                                onCutOrMove()
                                            }
                                        )
                                    }
                                    DockTextAction(
                                        label = "删除",
                                        color = MaterialTheme.colorScheme.error,
                                        onClick = {
                                            moreExpanded = false
                                            onDelete()
                                        }
                                    )
                                    if (moreActions.isNotEmpty()) {
                                        DockTextAction(
                                            label = if (moreExpanded) "收起菜单" else "更多",
                                            color = MaterialTheme.colorScheme.primary,
                                            onClick = { moreExpanded = !moreExpanded }
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        moreExpanded = false
                                        collapsedToBall = true
                                    },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.KeyboardArrowDown,
                                        contentDescription = "收起为悬浮球",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Floating Paste pill (when not selecting and clipboard is active)
        AnimatedVisibility(
            visible = !isSelectionMode && pasteLabel != null,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 })
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 8.dp,
                shadowElevation = 10.dp,
                border = BorderStroke(
                    width = 0.8.dp,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                )
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
                ) {
                    TextButton(onClick = onCancelPaste) {
                        Text("取消", fontSize = 13.sp)
                    }
                    Button(
                        onClick = onPaste,
                        shape = RoundedCornerShape(22.dp)
                    ) {
                        Text(
                            text = pasteLabel.orEmpty(),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DockTextAction(
    label: String,
    color: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    TextButton(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp)
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = color,
            maxLines = 1
        )
    }
}
