package com.creeperof.blink.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.creeperof.blink.data.FileGroupMode
import com.creeperof.blink.data.SortField
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.data.ViewApplyScope
import com.creeperof.blink.data.ViewLayoutMode
import com.creeperof.blink.data.WaterfallOrientation

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewOptionsDialog(
    targetLabel: String,
    viewLayoutMode: ViewLayoutMode,
    waterfallOrientation: WaterfallOrientation,
    categoryGrouped: Boolean,
    groupMode: FileGroupMode = FileGroupMode.NONE,
    showHiddenFiles: Boolean,
    sortSpec: SortSpec,
    showGroupingOption: Boolean,
    showFileGroupModeOption: Boolean = true,
    onSelectLayoutMode: (ViewLayoutMode) -> Unit,
    onSelectWaterfallOrientation: (WaterfallOrientation) -> Unit,
    onSelectCategoryGrouped: (Boolean) -> Unit,
    onSelectGroupMode: (FileGroupMode) -> Unit = {},
    onToggleHiddenFiles: (Boolean) -> Unit,
    onSelectSortSpec: (SortSpec) -> Unit,
    onApplyScope: (ViewApplyScope) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("查看", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "默认仅更改「$targetLabel」",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                // 1. 查看方式
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("查看方式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        ViewLayoutMode.entries.forEach { mode ->
                            val icon = when (mode) {
                                ViewLayoutMode.LIST -> Icons.AutoMirrored.Rounded.ViewList
                                ViewLayoutMode.GRID -> Icons.Rounded.GridView
                                ViewLayoutMode.WATERFALL -> Icons.Rounded.Dashboard
                            }
                            FilterChip(
                                selected = viewLayoutMode == mode,
                                onClick = { onSelectLayoutMode(mode) },
                                label = { Text(mode.label, fontSize = 12.sp) },
                                leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp)) },
                                modifier = Modifier.height(32.dp)
                            )
                        }
                    }
                }

                // 1.5 瀑布流朝向（仅瀑布流模式下显示）
                if (viewLayoutMode == ViewLayoutMode.WATERFALL) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("瀑布流朝向", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            WaterfallOrientation.entries.forEach { orient ->
                                FilterChip(
                                    selected = waterfallOrientation == orient,
                                    onClick = { onSelectWaterfallOrientation(orient) },
                                    label = { Text(orient.label, fontSize = 11.sp) },
                                    modifier = Modifier.height(30.dp)
                                )
                            }
                        }
                    }
                }

                // 2. 媒体分类页文件夹分组 vs 平铺
                if (showGroupingOption) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        FilterChip(
                            selected = categoryGrouped,
                            onClick = { onSelectCategoryGrouped(true) },
                            label = { Text("按目录分组", fontSize = 12.sp) },
                            modifier = Modifier.height(32.dp)
                        )
                        FilterChip(
                            selected = !categoryGrouped,
                            onClick = { onSelectCategoryGrouped(false) },
                            label = { Text("全部平铺", fontSize = 12.sp) },
                            modifier = Modifier.height(32.dp)
                        )
                    }
                }

                // 2.5 文件列表多维分组（本地与远端目录通用）
                if (showFileGroupModeOption) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("分组方式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FileGroupMode.entries.forEach { gm ->
                                FilterChip(
                                    selected = groupMode == gm,
                                    onClick = { onSelectGroupMode(gm) },
                                    label = { Text(gm.label, fontSize = 12.sp) },
                                    modifier = Modifier.height(30.dp)
                                )
                            }
                        }
                    }
                }

                // 3. 显示隐藏文件（全局生效）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示隐藏文件/文件夹", style = MaterialTheme.typography.bodySmall)
                        Text("全局生效", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = showHiddenFiles, onCheckedChange = onToggleHiddenFiles)
                }

                HorizontalDivider()

                // 4. 排序区（紧凑单行标题 + 紧凑芯片）
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("排序方式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilterChip(
                            selected = true,
                            onClick = { onSelectSortSpec(sortSpec.copy(ascending = !sortSpec.ascending)) },
                            label = { Text(if (sortSpec.ascending) "升序" else "降序", fontSize = 12.sp) },
                            leadingIcon = {
                                Icon(
                                    if (sortSpec.ascending) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            modifier = Modifier.height(30.dp)
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SortField.entries.forEach { field ->
                            FilterChip(
                                selected = sortSpec.field == field,
                                onClick = {
                                    if (sortSpec.field == field) {
                                        onSelectSortSpec(sortSpec.copy(ascending = !sortSpec.ascending))
                                    } else {
                                        onSelectSortSpec(sortSpec.copy(field = field))
                                    }
                                },
                                label = { Text(field.label, fontSize = 12.sp) },
                                modifier = Modifier.height(30.dp)
                            )
                        }
                    }
                }

                HorizontalDivider()

                // 5. 紧凑作用域按钮
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = {
                            onApplyScope(ViewApplyScope.CURRENT_AND_SUBFOLDERS)
                            onDismiss()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f).height(34.dp)
                    ) {
                        Text("含子文件夹", fontSize = 11.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            onApplyScope(ViewApplyScope.GLOBAL)
                            onDismiss()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f).height(34.dp)
                    ) {
                        Text("应用到全局", fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成（仅当前）") }
        }
    )
}
