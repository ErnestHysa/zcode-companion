package com.zcode.android.features.tasks.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zcode.android.core.ui.components.minTouchTarget
import com.zcode.android.core.ui.components.ZCodeButton
import com.zcode.android.core.ui.components.ZCodeModalBottomSheet
import com.zcode.android.domain.model.TaskGroupColor
import com.zcode.android.domain.model.WorkspaceOption
import com.zcode.android.features.tasks.R

/**
 * G41 (vc51) + F-VC58-B: unified workspace manager bottom sheet (single-overlay, two-page:
 * Page 1 = switch/reorder list, Page 2 = inline rename + color picker, eliminating stacked
 * AlertDialogs and giving every workspace consistent color + edit controls).
 */
@Composable
fun WorkspaceManagerSheet(
    workspaces: List<WorkspaceOption>,
    aliases: Map<String, String>,
    selectedKey: String?,
    onSelect: (key: String?) -> Unit,
    onReorder: (keysInOrder: List<String>) -> Unit,
    onRename: (key: String, alias: String?) -> Unit,
    onDismiss: () -> Unit,
    colors: Map<String, String> = emptyMap(),
    onRecolor: ((key: String, colorWire: String?) -> Unit)? = null,
) {
    var order by remember(workspaces) { mutableStateOf(workspaces.map { it.key }) }
    var editingKey by remember { mutableStateOf<String?>(null) }
    var renameText by remember { mutableStateOf("") }
    var pickedColor by remember { mutableStateOf<TaskGroupColor?>(null) }

    // VC61-T13: system back on page 2 returns to page 1 (mirroring CreateTaskSheet).
    androidx.activity.compose.BackHandler(enabled = editingKey != null) {
        editingKey = null
    }
    ZCodeModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("workspace_manager_sheet"),
    ) {
        val currentEditKey = editingKey
        if (currentEditKey != null) {
            val ws = workspaces.firstOrNull { it.key == currentEditKey }
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("workspace_editor_inline"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.workspace_edit_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { editingKey = null }) {
                        Text(stringResource(com.zcode.android.core.ui.R.string.action_back))
                    }
                }
                if (ws?.path != null) {
                    Text(
                        ws.path!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text(stringResource(R.string.workspace_name_hint)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_manager_rename_field"),
                )
                if (onRecolor != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.group_color),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.height(4.dp))
                    WorkspaceColorPickerGrid(
                        selected = pickedColor,
                        onSelect = { pickedColor = it },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.workspace_edit_sync_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(onClick = { editingKey = null }) {
                        Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                    }
                    ZCodeButton(
                        onClick = {
                            onRename(currentEditKey, renameText.trim().takeIf { it.isNotEmpty() })
                            onRecolor?.invoke(currentEditKey, pickedColor?.wire)
                            editingKey = null
                        },
                        modifier = Modifier.testTag("workspace_manager_rename_save"),
                    ) {
                        Text(stringResource(R.string.workspace_manager_rename_save))
                    }
                }
            }
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("workspace_manager"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.workspace_manager_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.workspace_manager_done))
                    }
                }
                Text(
                    stringResource(R.string.workspace_manager_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                order.forEachIndexed { index, key ->
                    val ws = workspaces.firstOrNull { it.key == key } ?: return@forEachIndexed
                    val alias = aliases[key]?.takeIf { it.isNotBlank() }
                    val wsColor = colors[key]?.let { TaskGroupColor.fromWire(it) }
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clickable { onSelect(key); onDismiss() }
                                    .padding(vertical = 6.dp)
                                    .testTag("workspace_manager_row_${key.hashCode()}"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier
                                        .size(10.dp)
                                        .background(
                                            wsColor?.let { groupColor(it) } ?: MaterialTheme.colorScheme.outlineVariant,
                                            CircleShape,
                                        ),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        alias ?: ws.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (selectedKey == key) FontWeight.SemiBold else null,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        ws.path ?: key,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    editingKey = key
                                    renameText = alias ?: ws.label
                                    pickedColor = wsColor
                                },
                                modifier = Modifier
                                    .minTouchTarget()
                                    .testTag("workspace_manager_rename_${key.hashCode()}"),
                            ) {
                                Icon(
                                    Icons.Filled.Edit,
                                    contentDescription = stringResource(R.string.workspace_edit_desc),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (index > 0) {
                                        val next = order.toMutableList().apply { add(index - 1, removeAt(index)) }
                                        order = next
                                        onReorder(next)
                                    }
                                },
                                enabled = index > 0,
                                modifier = Modifier
                                    .minTouchTarget()
                                    .testTag("workspace_manager_up_${key.hashCode()}"),
                            ) {
                                Icon(
                                    Icons.Filled.KeyboardArrowUp,
                                    contentDescription = stringResource(R.string.workspace_manager_up),
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (index < order.lastIndex) {
                                        val next = order.toMutableList().apply { add(index + 1, removeAt(index)) }
                                        order = next
                                        onReorder(next)
                                    }
                                },
                                enabled = index < order.lastIndex,
                                modifier = Modifier
                                    .minTouchTarget()
                                    .testTag("workspace_manager_down_${key.hashCode()}"),
                            ) {
                                Icon(
                                    Icons.Filled.KeyboardArrowDown,
                                    contentDescription = stringResource(R.string.workspace_manager_down),
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/**
 * F-VC58-B: Standalone bottom sheet opened directly from the pencil icon on ANY
 * `WorkspaceHeader` — matches `GroupEditorSheet`'s visual language (name + color swatches).
 */
@Composable
internal fun WorkspaceEditorSheet(
    workspaceKey: String,
    currentLabel: String,
    workspacePath: String?,
    currentColor: TaskGroupColor?,
    onDismiss: () -> Unit,
    onSave: (newName: String?, newColor: TaskGroupColor?) -> Unit,
) {
    var name by remember(workspaceKey, currentLabel) { mutableStateOf(currentLabel) }
    var color by remember(workspaceKey, currentColor) { mutableStateOf(currentColor) }
    ZCodeModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("workspace_editor_sheet"),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(
                stringResource(R.string.workspace_edit_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            if (!workspacePath.isNullOrBlank()) {
                Text(
                    workspacePath,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.workspace_name_hint)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("workspace_editor_name"),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(R.string.group_color),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            WorkspaceColorPickerGrid(
                selected = color,
                onSelect = { color = it },
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.workspace_edit_sync_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(com.zcode.android.core.ui.R.string.action_cancel))
                }
                ZCodeButton(
                    onClick = { onSave(name.trim().takeIf { it.isNotEmpty() }, color) },
                    modifier = Modifier.testTag("workspace_editor_save"),
                ) {
                    Text(stringResource(R.string.workspace_manager_rename_save))
                }
            }
        }
    }
}

@Composable
internal fun WorkspaceColorPickerGrid(
    selected: TaskGroupColor?,
    onSelect: (TaskGroupColor?) -> Unit,
) {
    // Fixed rows-of-4 chip grids (F4-RIG: FlowRow never idles inside dialogs/sheets).
    val options: List<TaskGroupColor?> = listOf(null) + TaskGroupColor.PALETTE
    options.chunked(4).forEachIndexed { rowIndex, row ->
        Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            row.forEach { c ->
                FilterChip(
                    selected = selected == c,
                    onClick = { onSelect(c) },
                    label = {
                        Text(
                            if (c == null) stringResource(R.string.workspace_color_default) else groupColorLabel(c),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(
                                    if (c == null) MaterialTheme.colorScheme.outlineVariant else groupColor(c),
                                    CircleShape,
                                ),
                        )
                    },
                    modifier = Modifier.testTag("workspace_color_${c?.wire ?: "default"}_$rowIndex"),
                )
            }
        }
    }
}
