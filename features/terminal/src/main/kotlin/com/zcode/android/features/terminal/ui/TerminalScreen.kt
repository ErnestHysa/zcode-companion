package com.zcode.android.features.terminal.ui

import androidx.compose.ui.res.stringResource
import com.zcode.android.features.terminal.R

import androidx.compose.foundation.background
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zcode.android.core.common.ansi.AnsiParser
import com.zcode.android.features.terminal.port.TerminalPort
import com.zcode.android.core.ui.components.ZCodeButton
import com.zcode.android.core.ui.components.minTouchTarget
import android.content.Context
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.zcode.android.core.ui.theme.ZCodeElevation

/**
 * §21 terminal surface. Streaming output with ANSI SGR colors, bounded ring
 * (512 KiB — the dropped-bytes counter renders honestly when nonzero),
 * autoscroll + pause, search. Read-only by default; the ONLY input surface is
 * the ADR-022 armed composer (G104 executed): the input opt-in + a per-attach
 * arm gate it (the Arm button on Live; the armed banner stays visible while
 * armed; a single-line field sends `\r` on Enter and a dedicated Ctrl-C sends
 * `\u0003`; arming auto-clears on detach/exit/background/10-min idle). Every
 * §14.4-adjacent state renders (INV-11): idle/attaching/live/exited/refused/
 * capability-off/opt-in-required.
 */
@Composable
fun TerminalScreen(
    port: TerminalPort,
    modifier: Modifier = Modifier,
) {
    val state by port.state.collectAsState()
    val snapshot by port.snapshot.collectAsState()
    val optIn by port.optIn.collectAsState()
    // ADR-022 (G104): the armed input tier's renders read the gate flows.
    val armed by port.armed.collectAsState()
    val inputOptIn by port.inputOptIn.collectAsState()
    // C6: pause/search survive process death.
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchMode by rememberSaveable { mutableStateOf(false) }
    var paused by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var copied by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val matches = remember(searchQuery, snapshot) {
        if (searchMode) port.search(searchQuery) else emptyList()
    }

    // ADR-022 gate 4: the arm auto-clears when the app leaves the foreground —
    // a backgrounded armed terminal is exactly the T23 lost-phone window.
    val lifecycle = (context as? LifecycleOwner)?.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) port.disarm()
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }

    // §19.2 scroll anchoring: autoscroll only while at bottom and not paused.
    // §30.5: reduced motion → instant snap (no animation).
    val reducedMotion = com.zcode.android.core.ui.components.rememberReducedMotion()
    val atBottom by remember {
        androidx.compose.runtime.derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index
            last == null || last >= (info.totalItemsCount - 2).coerceAtLeast(0)
        }
    }
    LaunchedEffect(snapshot.plainText.size, paused) {
        if (!paused && atBottom && snapshot.plainText.isNotEmpty() && !searchMode) {
            if (reducedMotion) listState.scrollToItem(snapshot.plainText.size - 1)
            else listState.animateScrollToItem(snapshot.plainText.size - 1)
        }
    }

    Column(modifier = modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Header: posture indicator (VIEW-ONLY / INPUT ARMED — §21 visible persistent
        // indicator; the badge swaps the moment an arm is held) + state line.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(if (armed) R.string.terminal_input_armed_badge else R.string.terminal_view_only_badge),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = if (armed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .background(if (armed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            when (val s = state) {
                is TerminalPort.TerminalState.Live ->
                    Text(s.shell?.let { stringResource(R.string.terminal_status_live, it) } ?: stringResource(R.string.terminal_status_live_plain), style = MaterialTheme.typography.bodySmall)
                is TerminalPort.TerminalState.Exited ->
                    Text(s.code?.let { stringResource(R.string.terminal_status_exited, it.toString()) } ?: stringResource(R.string.terminal_status_exited_no_status), style = MaterialTheme.typography.bodySmall)
                TerminalPort.TerminalState.Attaching -> Text(stringResource(R.string.terminal_status_attaching), style = MaterialTheme.typography.bodySmall)
                TerminalPort.TerminalState.Idle -> Text(stringResource(R.string.terminal_status_idle), style = MaterialTheme.typography.bodySmall)
                else -> Unit
            }
            Spacer(Modifier.weight(1f))
            com.zcode.android.core.ui.components.ZCodeChip(
                onClick = { paused = !paused },
                label = stringResource(if (paused) R.string.terminal_resume else R.string.terminal_pause),
                modifier = Modifier.minTouchTarget(),
            )
            com.zcode.android.core.ui.components.ZCodeChip(
                onClick = {
                    searchMode = !searchMode
                    if (!searchMode) searchQuery = ""
                },
                label = stringResource(R.string.terminal_search),
                modifier = Modifier.minTouchTarget(),
                selected = searchMode,
            )
        }

        when {
            !optIn -> OptInGate(
                enabled = optIn,
                onToggle = { enabled -> scope.launch { port.setOptIn(enabled) } },
                onContinue = { scope.launch { port.attach() } },
            )
            state is TerminalPort.TerminalState.CapabilityOff -> StateCard(
                stringResource(R.string.terminal_not_exposed),
                // N-CC-1: the capability may appear after a reconnect — attach() re-runs
                // the hello gate, so a labeled re-probe is an honest recovery affordance.
                retry = { scope.launch { port.attach() } },
                retryLabel = stringResource(R.string.terminal_attach),
            )
            state is TerminalPort.TerminalState.Refused -> {
                val reason = (state as TerminalPort.TerminalState.Refused).reason
                com.zcode.android.core.ui.components.ErrorState(
                    title = com.zcode.android.core.ui.components.friendlyFaultMessage(reason),
                    detail = reason.take(140),
                    onRetry = { scope.launch { port.attach() } },
                    retryLabel = stringResource(R.string.terminal_attach),
                    retryTestTag = "terminal_retry",
                )
            }
            state is TerminalPort.TerminalState.Idle -> StateCard(stringResource(R.string.terminal_not_attached), retry = { scope.launch { port.attach() } }, retryLabel = stringResource(R.string.terminal_attach))
            state is TerminalPort.TerminalState.Attaching -> Column(Modifier.fillMaxWidth().padding(16.dp)) {
                // VC61-G-05: the shared skeleton is the attaching face (§18.3 skeletons
                // over spinners) with the attaching line kept for TalkBack.
                com.zcode.android.core.ui.components.LoadingSkeleton(Modifier.testTag("terminal_loading"), rows = 3)
                Text(
                    stringResource(R.string.terminal_attaching),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> {
                val lineA11y = stringResource(R.string.terminal_line_a11y)
                if (searchMode) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.terminal_search_output)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (searchQuery.isNotBlank()) {
                        Text(
                            androidx.compose.ui.res.pluralStringResource(R.plurals.terminal_search_matches, matches.size, matches.size),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                Surface(tonalElevation = ZCodeElevation.card, modifier = Modifier.weight(1f).fillMaxWidth()) {
                    // J7: copy-OUT is read-side — the visible buffer is selectable and one
                    // action copies it (paste stays ADR-gated, A3.18).
                    SelectionContainer(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(6.dp)) {
                        items(snapshot.lines.size, key = { it }) { index ->
                            val spans = snapshot.lines[index]
                            val isMatch = searchMode && searchQuery.isNotBlank() &&
                                snapshot.plainText.getOrNull(index)?.lowercase()?.contains(searchQuery.lowercase()) == true
                            Text(
                                text = spans.toAnnotatedString(isMatch, MaterialTheme.colorScheme),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(if (isMatch) MaterialTheme.colorScheme.tertiaryContainer else Color.Transparent)
                                    .semantics { stateDescription = lineA11y.format(index + 1) },
                            )
                        }
                        if (snapshot.droppedBytes > 0) {
                            item {
                                Text(
                                    stringResource(R.string.terminal_dropped_bytes, snapshot.droppedBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    }
                }
                // ADR-022 (G104 executed): the armed input tier. The Arm affordance
                // exists ONLY on Live with the input opt-in held; the composer exists
                // ONLY while an arm is held (the port's typed gate is the last line
                // of defense — write/resize throw while disarmed, zero wire calls).
                val isLive = state is TerminalPort.TerminalState.Live
                if (isLive && inputOptIn && !armed) {
                    ZCodeButton(
                        onClick = { scope.launch { port.arm() } },
                        modifier = Modifier.testTag("terminal_arm_input"),
                    ) { Text(stringResource(R.string.terminal_arm_input)) }
                }
                if (isLive && armed) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().testTag("terminal_input_armed_banner"),
                    ) {
                        Text(
                            stringResource(R.string.terminal_input_armed_banner),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        var command by remember { mutableStateOf("") }
                        OutlinedTextField(
                            value = command,
                            onValueChange = { command = it },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Ascii,
                                imeAction = ImeAction.Send,
                            ),
                            keyboardActions = KeyboardActions(onSend = {
                                val chunk = command + "\r" // ADR-022: Enter sends \r
                                command = ""
                                scope.launch { port.write(chunk) }
                            }),
                            label = { Text(stringResource(R.string.terminal_composer_label)) },
                            modifier = Modifier.weight(1f).testTag("terminal_composer"),
                        )
                        ZCodeButton(
                            onClick = { scope.launch { port.write("\u0003") } },
                            modifier = Modifier.testTag("terminal_ctrl_c"),
                        ) { Text(stringResource(R.string.terminal_ctrl_c)) }
                    }
                }
                // Detach affordance — ends the session (and the arm, ADR-022).
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    com.zcode.android.core.ui.components.ZCodeChip(
                        onClick = {
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("terminal", snapshot.plainText.joinToString("\n")))
                            copied = true
                        },
                        label = stringResource(if (copied) R.string.terminal_copied else R.string.terminal_copy_output),
                        modifier = Modifier.minTouchTarget(),
                        testTag = "terminal_copy_output",
                    )
                    com.zcode.android.core.ui.components.ZCodeChip(
                        onClick = { port.detach() },
                        label = stringResource(R.string.terminal_detach),
                        modifier = Modifier.minTouchTarget(),
                    )
                }
            }
        }
    }
}

@Composable
private fun OptInGate(enabled: Boolean, onToggle: (Boolean) -> Unit, onContinue: () -> Unit) {
    StateCard(
        text = stringResource(R.string.terminal_consent_body),
        extra = {
            // N-BG-3 (vc52 Phase 9): the label toggles too — the Switch was the only
            // hit target (two label taps produced zero events and looked like a dead
            // screen), and the row now exposes the checked state to accessibility.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .toggleable(
                        value = enabled,
                        role = Role.Switch,
                        onValueChange = onToggle,
                    )
                    .testTag("terminal_optin_row"),
            ) {
                Switch(checked = enabled, onCheckedChange = null)
                Text(stringResource(R.string.terminal_enable), style = MaterialTheme.typography.bodyMedium)
            }
            if (enabled) {
                ZCodeButton(onClick = onContinue) { Text(stringResource(R.string.terminal_attach)) }
            }
        },
    )
}

@Composable
private fun StateCard(text: String, retryLabel: String? = null, retry: (() -> Unit)? = null, extra: @Composable (() -> Unit)? = null) {
    com.zcode.android.core.ui.components.EmptyState(
        title = text,
        action = if (extra != null || retry != null) {
            {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    extra?.invoke()
                    retry?.let {
                        ZCodeButton(onClick = it, modifier = Modifier.testTag("terminal_retry")) {
                            Text(retryLabel ?: "")
                        }
                    }
                }
            }
        } else {
            null
        },
    )
}

/** ANSI spans → AnnotatedString (palette indices < 16 resolve THEME-AWARE). */
private fun List<AnsiParser.Span>.toAnnotatedString(
    highlight: Boolean,
    scheme: androidx.compose.material3.ColorScheme,
): AnnotatedString = buildAnnotatedString {
    for (span in this@toAnnotatedString) {
        val style = SpanStyle(
            color = span.fg?.let { terminalColor(it, scheme) } ?: Color.Unspecified,
            background = when {
                highlight -> scheme.tertiaryContainer.copy(alpha = 0.4f)
                else -> span.bg?.let { terminalColor(it, scheme) } ?: Color.Unspecified
            },
            fontWeight = if (span.bold) FontWeight.Bold else null,
            fontStyle = if (span.italic) androidx.compose.ui.text.font.FontStyle.Italic else null,
            textDecoration = if (span.underline) androidx.compose.ui.text.style.TextDecoration.Underline else null,
        )
        pushStyle(style)
        append(span.text)
        pop()
    }
}

/**
 * Palette 0–15; packed RGB (≥ 0x1000000) passes through. B2.8: the white entries
 * (7/15) resolve to the surface's own INK ROLE — the old literal
 * `Color(0xFFFFFFFF)` painted invisible white-on-light on `surfaceVariant`. The
 * remaining entries keep their ANSI hue literals: they are mid-tones legible on
 * both the designed light and dark surfaces.
 */
internal fun terminalColor(value: Int, scheme: androidx.compose.material3.ColorScheme): Color = when {
    value >= 0x1000000 -> Color(value)
    else -> when (value) {
        0 -> Color(0xFF666666); 1 -> Color(0xFFCD3131); 2 -> Color(0xFF0DBC79)
        3 -> Color(0xFFE5E510); 4 -> Color(0xFF2472C8); 5 -> Color(0xFFBC3FBC)
        6 -> Color(0xFF11A8CD); 7 -> scheme.onSurface; 8 -> Color(0xFF767676)
        9 -> Color(0xFFF14C4C); 10 -> Color(0xFF23D18B); 11 -> Color(0xFFF5F543)
        12 -> Color(0xFF3B8EEA); 13 -> Color(0xFFD670D6); 14 -> Color(0xFF29B8DB)
        else -> scheme.onSurface // 15 (bright white)
    }
}
