package com.zcode.android.features.files.ui

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.zcode.android.features.files.R

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zcode.android.features.files.fileIconVector
import com.zcode.android.features.files.fileKind
import com.zcode.android.features.files.fileKindLabel
import com.zcode.android.features.files.port.FilesPort
import kotlinx.coroutines.launch
import com.zcode.android.core.ui.components.minRowTouchTarget
import com.zcode.android.core.ui.components.minTouchTarget
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.saveable.rememberSaveable
import com.zcode.android.core.ui.theme.ZCodeElevation

/**
 * §23.4 read-only workspace file browser (Phase 9.2): folder navigation via
 * protocol-returned paths (INV-16), paged text viewer, binary/media handling
 * (download card only — preview rides the desktop media surfaces), bounded
 * download-to-device with share-out (INV-9: read-only everywhere).
 */
@Composable
fun FilesScreen(
    port: FilesPort,
    modifier: Modifier = Modifier,
    /**
     * G78 (vc52 Phase 11): the code-viewer line comment — the desktop's review flow
     * (codeViewer.comment.*): long-press a line → comment → submit INTO the
     * conversation with the file/line context. The phone slice lands the quoted
     * context in the composer (the prefill plane); the USER's Send makes it a
     * chat message (never an auto-send).
     */
    onLineComment: (path: String, line: Int, comment: String) -> Unit = { _, _, _ -> },
) {
    val scope = rememberCoroutineScope()
    val binaryNotice = stringResource(R.string.files_binary_use_download)
    val downloadFailed = stringResource(R.string.files_download_failed)
    val readFailedMsg = stringResource(R.string.files_read_failed)
    val root = port.workspaceRoot()
    // Directory navigation stack (INV-16: only protocol-returned paths are pushed).
    // C6: the navigation stack + open viewer survive process death.
    var stack by rememberSaveable { mutableStateOf(listOf<String>()) }
    var entries by remember { mutableStateOf(listOf<com.zcode.android.domain.model.WorkspaceFileEntry>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var viewer by rememberSaveable { mutableStateOf<String?>(null) }
    var textState by remember { mutableStateOf(listOf<com.zcode.android.domain.model.WorkspaceTextSlice>()) }
    var textLoading by remember { mutableStateOf(false) }
    // F-P0-C: a refused/broken read (slice null) used to leave the viewer a SILENT
    // BLANK panel — no error, no retry (3 receipts). The typed face + retry below.
    var textError by remember { mutableStateOf<String?>(null) }
    // B2.16: TYPED state — display strings no longer double as the state machine
    // (the old machine routed its dialog on downloadState.startsWith("binary")).
    var downloadState by remember { mutableStateOf<DownloadUi?>(null) }
    // I3: image preview bytes for the open entry (null = not an image / loading).
    var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
    // G78: the long-press line-comment dialog (path + the 1-based line + the text).
    var commentTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }

    fun currentPath(): String = stack.lastOrNull() ?: root.orEmpty()

    /**
     * F-P0-C: the viewer's text load — shared by the row tap and the error face's
     * Retry. A refused read (slice null) surfaces the typed error face instead of
     * leaving a silent blank panel.
     */
    fun reloadViewerText() {
        val path = viewer ?: return
        textError = null
        textState = emptyList()
        textLoading = true
        scope.launch {
            val readFailedMsg = readFailedMsg
            val first = port.readText(path, 0L, TEXT_CHUNK)
            if (first.slice != null) {
                textState = listOf(first.slice)
                // Binary files never render as text (protocol-gated).
                if (first.slice.isBinary) {
                    downloadState = DownloadUi.Binary(binaryNotice)
                } else {
                    downloadState = first.error?.let { DownloadUi.Failed(it) }
                }
            } else {
                textError = first.error ?: readFailedMsg
            }
            textLoading = false
        }
    }

    suspend fun load(path: String, silent: Boolean = false) {
        if (!silent) {
            loading = true
            error = null
        }
        val result = port.list(path)
        if (result.entries != entries) entries = result.entries
        error = result.error
        if (!silent) loading = false
    }

    val noWorkspaceMsg = stringResource(R.string.files_no_workspace)
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (root != null) load(root)
        else error = noWorkspaceMsg
    }
    // C4 (Phase 3E): the browser is LIVE — a cheap poll fallback for the (absent)
    // file-watcher channel; a manual pull still works (H2.5).
    var refreshing by remember { mutableStateOf(false) }
    // F-VC58-F: system Back closes open file preview -> pops folder stack -> exits FilesRoute.
    androidx.activity.compose.BackHandler(enabled = viewer != null || stack.isNotEmpty()) {
        if (viewer != null) {
            viewer = null
            textState = emptyList()
            imageBytes = null
            textError = null
        } else if (stack.isNotEmpty()) {
            scope.launch {
                stack = stack.dropLast(1)
                load(currentPath())
            }
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(5_000)
            if (root != null && viewer == null && !loading) load(currentPath(), silent = true)
        }
    }

    androidx.compose.material3.pulltorefresh.PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            scope.launch {
                refreshing = true
                if (root != null) load(currentPath())
                refreshing = false
            }
        },
        modifier = modifier.fillMaxSize(),
    ) {
    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // B2.18: the route already renders "Workspace files" — no second header.
            Text(stringResource(R.string.files_read_only), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            if (stack.isNotEmpty()) {
                com.zcode.android.core.ui.components.ZCodeChip(
                    onClick = {
                        scope.launch {
                            stack = stack.dropLast(1)
                            load(currentPath())
                        }
                    },
                    label = stringResource(R.string.files_up),
                    modifier = Modifier.minTouchTarget(),
                )
            }
        }
        // Breadcrumb (GAP-15: the visited chain root..current, each segment tappable —
        // display-only path rendering, INV-16).
        val crumbs = remember(stack) { listOf(root.orEmpty()) + stack }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            crumbs.forEachIndexed { index, crumbPath ->
                if (index > 0) {
                    Text(
                        "/",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val isCurrent = index == crumbs.lastIndex
                Text(
                    crumbPath.substringAfterLast('/').ifBlank { crumbPath.ifBlank { "—" } },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isCurrent) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .testTag("files_crumb_$index")
                        .let { m ->
                            if (isCurrent) m else m.minTouchTarget().clickable {
                                scope.launch {
                                    stack = stack.take(index)
                                    load(currentPath())
                                }
                            }
                        },
                )
            }
        }

        error?.let {
            com.zcode.android.core.ui.components.ErrorState(
                title = localizedFilesError(it),
                onRetry = { scope.launch { load(currentPath()) } },
            )
        }
        if (loading) {
            com.zcode.android.core.ui.components.LoadingSkeleton(rows = 4)
        }

        if (viewer == null) {
            if (!loading && error == null && entries.isEmpty()) {
                com.zcode.android.core.ui.components.EmptyState(
                    title = stringResource(R.string.files_empty_dir),
                    modifier = Modifier.testTag("files_empty_dir"),
                )
            } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(entries.size, key = { entries[it].path }) { index ->
                    val entry = entries[index]
                    val kind = fileKind(entry.name, entry.isDirectory)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .testTag("files_row_${entry.path}")
                            .minRowTouchTarget()
                            .clickable(role = Role.Button) {
                                if (entry.isDirectory) {
                                    scope.launch {
                                        stack = stack + entry.path
                                        load(entry.path)
                                    }
                                } else if (isImageName(entry.name)) {
                                    // I3: images PREVIEW — the file browser can finally
                                    // show a PNG (bounded read; "use Download" was the
                                    // only option before).
                                    viewer = entry.path
                                    imageBytes = null
                                    downloadState = null
                                    scope.launch {
                                        val p = port.binaryPreview(entry.path, IMAGE_PREVIEW_CAP)
                                        imageBytes = p.bytes
                                        if (p.bytes == null || p.error != null) {
                                            downloadState = DownloadUi.Failed(p.error ?: readFailedMsg)
                                        }
                                    }
                                } else {
                                    // F-P0-C: the shared read path (the error face's Retry
                                    // re-fires the same one).
                                    viewer = entry.path
                                    reloadViewerText()
                                }
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // GAP-15: desktop tree-row affordances — chevron on directories
                        // (row tap toggles/toggles-into), a typed file icon for files
                        // (WorkspaceFileTreeRowView resolveIconName families).
                        if (entry.isDirectory) {
                            Icon(
                                imageVector = Icons.Filled.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                        }
                        Icon(
                            imageVector = fileIconVector(kind),
                            contentDescription = fileKindLabel(kind),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(entry.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = true))
                    }
                }
            }
            }
        } else {
            // Text viewer (paged, INV-13: slice-by-slice loads only).
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("files_viewer")) {
                com.zcode.android.core.ui.components.ZCodeChip(
                    onClick = { viewer = null; downloadState = null },
                    label = stringResource(com.zcode.android.core.ui.R.string.action_back),
                    modifier = Modifier.minTouchTarget(),
                )
                com.zcode.android.core.ui.components.ZCodeChip(
                    onClick = {
                        if (downloadState is DownloadUi.Downloading) return@ZCodeChip
                        scope.launch {
                            downloadState = DownloadUi.Downloading
                            val result = port.download(viewer!!)
                            downloadState = when {
                                result.file != null -> DownloadUi.Done(result.bytes)
                                else -> DownloadUi.Failed(result.error ?: downloadFailed)
                            }
                        }
                    },
                    modifier = Modifier.minTouchTarget(),
                    testTag = "files_download_button",
                    label = stringResource(R.string.files_download),
                )
            }
            downloadState?.let { state ->
                Text(
                    state.display(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(
                        when (state) {
                            is DownloadUi.Binary -> "files_binary_notice"
                            else -> "files_download_state"
                        },
                    ),
                )
            }
            if (viewer != null && isImageName(viewer!!)) {
                // I3: the image preview surface.
                val bmp = imageBytes?.let { b ->
                    runCatching { android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size) }.getOrNull()
                }
                Surface(tonalElevation = ZCodeElevation.card, modifier = Modifier.fillMaxSize()) {
                    if (bmp != null) {
                        androidx.compose.foundation.Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = viewer,
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(8.dp)
                                .testTag("files_image_preview"),
                        )
                    } else if (downloadState is DownloadUi.Failed) {
                        com.zcode.android.core.ui.components.ErrorState(
                            title = localizedFilesError((downloadState as DownloadUi.Failed).message),
                        )
                    } else {
                        com.zcode.android.core.ui.components.LoadingSkeleton(rows = 4)
                    }
                }
            } else if (textError != null) {
                // F-P0-C: the refused read's typed face + retry — never a silent blank panel.
                com.zcode.android.core.ui.components.ErrorState(
                    title = localizedFilesError(textError ?: ""),
                    onRetry = { reloadViewerText() },
                    retryTestTag = "files_text_retry",
                    modifier = Modifier.testTag("files_text_error"),
                )
            } else if (textLoading && textState.isEmpty()) {
                com.zcode.android.core.ui.components.LoadingSkeleton(rows = 4)
            } else {
            Surface(tonalElevation = ZCodeElevation.card, modifier = Modifier.fillMaxSize()) {
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                // I3: scroll-end prefetch — near the last loaded line the next chunk
                // loads itself (the manual "Load more" tap is gone). The honest cap:
                // a file beyond the preview budget stops here with copy that says so.
                val oversize = (textState.firstOrNull()?.totalBytes ?: 0L) > PREVIEW_CAP_BYTES
                val lastSlice = textState.lastOrNull()
                val nearEnd by androidx.compose.runtime.remember {
                    androidx.compose.runtime.derivedStateOf {
                        val info = listState.layoutInfo
                        (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= info.totalItemsCount - 2
                    }
                }
                androidx.compose.runtime.LaunchedEffect(nearEnd, textState.size) {
                    if (nearEnd && !oversize && !textLoading &&
                        lastSlice != null && lastSlice.hasMore && !lastSlice.isBinary
                    ) {
                        textLoading = true
                        val next = port.readText(viewer!!, lastSlice.offset + lastSlice.bytesRead, TEXT_CHUNK)
                        next.slice?.let { textState = textState + it }
                        textLoading = false
                    }
                }
                // F-VC58-F: precompute cumulative starting line index per slice outside
                // LazyColumn so recycling never corrupts line numbers, and place the
                // oversize banner above LazyColumn in a Column (never overlapping line 1).
                val sliceLines = remember(textState) { textState.map { it.content.split('\n') } }
                val sliceStarts = remember(sliceLines) {
                    val starts = IntArray(sliceLines.size)
                    var acc = 0
                    for (idx in sliceLines.indices) {
                        starts[idx] = acc
                        acc += sliceLines[idx].size
                    }
                    starts
                }
                Column(Modifier.fillMaxSize()) {
                    if (oversize) {
                        Text(
                            stringResource(com.zcode.android.features.files.R.string.files_preview_cap),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("files_preview_cap"),
                        )
                    }
                    LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().padding(6.dp).testTag("files_viewer_list")) {
                        items(sliceLines.size) { index ->
                            val lines = sliceLines[index]
                            val firstLine = sliceStarts[index]
                            for ((i, line) in lines.withIndex()) {
                                // G78: long-press a line → the comment dialog (the desktop's
                                // codeViewer.comment entry point). The clickable semantics
                                // merge the row; the tag names the ABSOLUTE line.
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {},
                                            onLongClick = { commentTarget = (viewer ?: currentPath()) to (firstLine + i + 1) },
                                        )
                                        .testTag("files_line_row_${firstLine + i}"),
                                ) {
                                    Text(
                                        text = (firstLine + i + 1).toString(),
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .width(48.dp)
                                            .testTag("files_line_no_${firstLine + i}"),
                                    )
                                    Text(
                                        text = line,
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }

    // G78: the line-comment dialog (outside the viewer surface — one dialog).
    commentTarget?.let { (path, line) ->
        var commentText by remember(commentTarget) { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { commentTarget = null },
            title = { Text(stringResource(R.string.files_line_comment_title, line)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        path,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = commentText,
                        onValueChange = { commentText = it },
                        placeholder = { Text(stringResource(R.string.files_line_comment_placeholder)) },
                        modifier = Modifier.fillMaxWidth().testTag("files_comment_field"),
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        val text = commentText.trim()
                        if (text.isNotEmpty()) {
                            onLineComment(path, line, text)
                            commentTarget = null
                        }
                    },
                    enabled = commentText.isNotBlank(),
                    modifier = Modifier.testTag("files_comment_send"),
                ) { Text(stringResource(R.string.files_line_comment_send)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { commentTarget = null }) {
                    Text(stringResource(R.string.files_line_comment_cancel))
                }
            },
            modifier = Modifier.testTag("files_comment_dialog"),
        )
    }
    }

    // Malformed/error download notice dialog (never a silent failure). The routing
    // is TYPED (B2.16) — no display-string prefix matching.
    val dialogState = downloadState
    if (dialogState is DownloadUi.Binary && viewer == null && error == null) {
        AlertDialog(
            onDismissRequest = { downloadState = null },
            modifier = Modifier.testTag("files_download_dialog"),
            confirmButton = { TextButton(onClick = { downloadState = null }) { Text(stringResource(R.string.files_ok)) } },
            title = { Text(stringResource(R.string.files_dialog_title)) },
            text = { Text(dialogState.message) },
        )
    }
}

private const val TEXT_CHUNK: Long = 64L * 1024

/** I3: the honest preview budget — past it, the viewer says so instead of paging forever. */
private const val PREVIEW_CAP_BYTES: Long = 256L * 1024

/** I3: bounded image preview read (the browser can show a PNG at last). */
private const val IMAGE_PREVIEW_CAP: Long = 512L * 1024

private fun isImageName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg")


/** B2.16: the download/notice states — display text derives from the type. */
private sealed interface DownloadUi {
    data object Downloading : DownloadUi
    data class Done(val bytes: Long) : DownloadUi
    data class Failed(val message: String) : DownloadUi

    /** A binary file opened in the (text) viewer — the "use Download" notice. */
    data class Binary(val message: String) : DownloadUi
}

/** I3: the copy is LOCALIZED — these were English literals in code. */
@Composable
private fun DownloadUi.display(): String = when (this) {
    DownloadUi.Downloading -> stringResource(com.zcode.android.features.files.R.string.files_downloading)
    is DownloadUi.Done -> stringResource(com.zcode.android.features.files.R.string.files_download_done, bytes)
    is DownloadUi.Failed -> localizedFilesError(message)
    is DownloadUi.Binary -> message
}

@Composable
private fun localizedFilesError(raw: String): String {
    val lower = raw.lowercase()
    return when {
        lower.contains("workspace files unavailable") -> stringResource(R.string.files_list_unavailable)
        lower.contains("file read unavailable") -> stringResource(R.string.files_read_unavailable)
        lower.contains("preview unavailable") -> stringResource(R.string.files_preview_unavailable)
        lower.contains("download cap") -> {
            val mib = Regex("""(\d+)\s*mib""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 8
            stringResource(R.string.files_download_cap, mib)
        }
        lower == "download failed" -> stringResource(R.string.files_download_failed)
        raw == stringResource(R.string.files_no_workspace) ||
            raw == stringResource(R.string.files_read_failed) ||
            raw == stringResource(R.string.files_download_failed) -> raw
        else -> com.zcode.android.core.ui.components.friendlyFaultMessage(raw)
    }
}
