package com.zcode.android.app.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.zcode.android.core.ui.components.ZCodeModalBottomSheet

/**
 * pass-0 Phase 10 — G103: the catalog DETAIL tier. The six workspace-tool
 * viewers rendered lists whose rows were NON-CLICKABLE BY CONSTRUCTION; a tap
 * now opens this read-only bottom-sheet carrying the item's fields (the
 * G91/G82 viewer-family shape extended one tier deeper). The sheet renders
 * NOTHING but the fields it is given — every screen keeps its own honest
 * absent-face contract (no invented detail, no write affordance anywhere).
 */
data class ViewerDetailField(val label: String, val value: String?)

@Composable
fun ViewerDetailSheet(
    title: String,
    fields: List<ViewerDetailField>,
    tag: String,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(title, fields) { mutableStateOf(false) }
    val copyBody = remember(title, fields) {
        buildString {
            appendLine(title)
            for (f in fields) {
                f.value?.takeIf { it.isNotBlank() }?.let { v -> appendLine("${f.label}: $v") }
            }
        }.trim()
    }
    ZCodeModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag(tag)) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${tag}_title"),
                )
                if (copyBody.isNotBlank()) {
                    TextButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(copyBody))
                            copied = true
                        },
                        modifier = Modifier.testTag("${tag}_copy"),
                    ) {
                        Text(
                            stringResource(
                                if (copied) com.zcode.android.features.conversation.R.string.row_copied
                                else com.zcode.android.features.conversation.R.string.row_copy,
                            ),
                        )
                    }
                }
            }
            SelectionContainer {
                Column(Modifier.fillMaxWidth()) {
                    for (field in fields) {
                        field.value?.takeIf { it.isNotBlank() }?.let { value ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text(
                                    field.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .padding(end = 12.dp)
                                        .testTag("${tag}_label"),
                                )
                                Text(
                                    value,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("${tag}_value"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
