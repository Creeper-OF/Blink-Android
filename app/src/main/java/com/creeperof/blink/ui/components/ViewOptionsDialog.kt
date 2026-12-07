package com.creeperof.blink.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.SortField
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.data.ViewApplyScope
import com.creeperof.blink.data.ViewLayoutMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewOptionsDialog(
    targetLabel: String,
    viewLayoutMode: ViewLayoutMode,
    categoryGrouped: Boolean,
    showHiddenFiles: Boolean,
    sortSpec: SortSpec,
    showGroupingOption: Boolean,
    onSelectLayoutMode: (ViewLayoutMode) -> Unit,
    onSelectCategoryGrouped: (Boolean) -> Unit,
    onToggleHiddenFiles: (Boolean) -> Unit,
    onSelectSortSpec: (SortSpec) -> Unit,
    onApplyScope: (ViewApplyScope) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("查看")
                Text(
                    text = "默认仅更改「$targetLabel」",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 1. 查看方式：列表 / 网格 / 瀑布流
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("查看方式", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ViewLayoutMode.entries.forEach { mode ->
                            val icon = when (mode) {
                                ViewLayoutMode.LIST -> Icons.AutoMirrored.Rounded.ViewList
                                ViewLayoutMode.GRID -> Icons.Rounded.GridView
                                ViewLayoutMode.WATERFALL -> Icons.Rounded.Dashboard
                            }
                            FilterChip(
                                selected = viewLayoutMode == mode,
                                onClick = { onSelectLayoutMode(mode) },
                                label = { Text(mode.label) },
                                leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            )
                        }
                    }
                }

                // 2. 分组显示 vs 平铺（分类页适用）
                if (showGroupingOption) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("展示方式", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = categoryGrouped,
                                onClick = { onSelectCategoryGrouped(true) },
                                label = { Text("分组（按文件夹）") }
                            )
                            FilterChip(
                                selected = !categoryGrouped,
                                onClick = { onSelectCategoryGrouped(false) },
                                label = { Text("平铺（最近文件）") }
                            )
                        }
                    }
                }

                // 3. 显示隐藏文件夹
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("显示隐藏文件/文件夹", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = showHiddenFiles, onCheckedChange = onToggleHiddenFiles)
                }

                HorizontalDivider()

                // 4. 排序区：名称 / 大小 / 时间 / 类型 + 升序 / 降序
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("排序方式", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilterChip(
                            selected = true,
                            onClick = { onSelectSortSpec(sortSpec.copy(ascending = !sortSpec.ascending)) },
                            label = { Text(if (sortSpec.ascending) "升序" else "降序") },
                            leadingIcon = {
                                Icon(
                                    if (sortSpec.ascending) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                label = { Text(field.label) }
                            )
                        }
                    }
                }

                HorizontalDivider()

                // 5. 作用域扩展按钮（不点击则默认仅当前文件夹生效）
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("批量应用范围（可选）", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                onApplyScope(ViewApplyScope.CURRENT_AND_SUBFOLDERS)
                                onDismiss()
                            }
                        ) {
                            Text("应用到当前及子文件夹")
                        }
                        OutlinedButton(
                            onClick = {
                                onApplyScope(ViewApplyScope.GLOBAL)
                                onDismiss()
                            }
                        ) {
                            Text("应用到全局")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成（仅当前）") }
        }
    )
}
