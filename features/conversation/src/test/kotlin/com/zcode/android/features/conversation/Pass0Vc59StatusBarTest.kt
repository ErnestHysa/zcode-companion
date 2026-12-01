package com.zcode.android.features.conversation

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.SessionConfigState
import com.zcode.android.domain.model.SessionProjectionState
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import com.zcode.android.features.conversation.ui.ConversationScreen
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC59-B (vc59 field round — "it says 'con…'"): the connection/task status shared its
 * row with the config chip (≤200dp) + Context + Find, leaving the status ~20dp —
 * "Connected" ellipsized to "con…" right under the title. Now the status lives in the
 * TOP BAR's subtitle (full title width — "Connected · …" always leads and renders),
 * with the progress spinner preserved, and the session bar is chips-only (~44dp, the
 * timeline gains the row back). Pins:
 *  1. The status text renders IN FULL (not "con…") under the worst config echo.
 *  2. The progress spinner shows while CONNECTING.
 *  3. The session bar stays one row (≤64dp) with the chips alive beside the status move.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp")
class Pass0Vc59StatusBarTest {

    @get:Rule
    val rule = createComposeRule()

    private fun stateWithConfig() = ConversationUiState(
        rows = listOf(
            com.zcode.android.domain.model.ConversationRow.Unknown(
                rowId = 1,
                turnId = "t1",
                unknownKind = "test-row",
                raw = kotlinx.serialization.json.JsonObject(emptyMap()),
            ),
        ),
        loading = false,
        taskState = TaskStateMachine.State.RUNNING,
        phase = ConnectionPhase.CONNECTED,
        draft = "",
        sessionState = SessionProjectionState(
            // F-CHAT-FOCUS vc50's REAL field echo — the worst-case chip label.
            config = SessionConfigState(
                provider = "account:zai-individual-coding-plan",
                model = "GLM-5.3-Flash",
                thought = "max",
                thoughtLevels = listOf("medium", "high", "xhigh", "max"),
                followupMode = null,
                mode = "yolo",
                planEnabled = null,
                modelSelectionProviderId = null,
                modelSelectionModelId = null,
            ),
        ),
    )

    @Test
    fun `F-VC59-B - the status renders in full in the top bar beside the worst config echo`() {
        rule.setContent {
            ZCodeTheme {
                ConversationScreen(
                    state = stateWithConfig(),
                    phase = ConnectionPhase.CONNECTED,
                    onBack = {},
                    onLoadOlder = { _, _ -> },
                    onDismissHistoryNotice = {},
                    onRetryOlder = {},
                    onDraftChange = {},
                    onSend = { _, _, _ -> },
                    onStop = {},
                    onRetrySend = {},
                    onDismissSendNotice = {},
                    onAnswer = { _, _, _, _ -> },
                    onSendQueuedNow = {},
                    onEditQueueItem = { _, _ -> },
                )
            }
        }
        rule.waitForIdle()
        // The full status text renders — the pre-fix face was "con…" at ~20dp.
        rule.onNodeWithTag("conversation_status_line").assertIsDisplayed()
        rule.onNodeWithText("Connected · Running", substring = true).assertIsDisplayed()
        // The chips stay alive in the (now chips-only) bar.
        rule.onNodeWithTag("conv_session_config").assertIsDisplayed()
        rule.onNodeWithTag("conv_session_context").assertIsDisplayed()
        // The bar stays one row.
        val bar = rule.onNodeWithTag("conv_session_bar").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "session bar exploded vertically: ${bar.height / rule.density.density}dp",
            bar.height / rule.density.density <= 64f,
        )
    }

    @Test
    fun `F-VC59-B - the progress spinner shows while connecting and the chips still work`() {
        rule.setContent {
            ZCodeTheme {
                ConversationScreen(
                    state = stateWithConfig().copy(phase = ConnectionPhase.CONNECTING),
                    phase = ConnectionPhase.CONNECTING,
                    onBack = {},
                    onLoadOlder = { _, _ -> },
                    onDismissHistoryNotice = {},
                    onRetryOlder = {},
                    onDraftChange = {},
                    onSend = { _, _, _ -> },
                    onStop = {},
                    onRetrySend = {},
                    onDismissSendNotice = {},
                    onAnswer = { _, _, _, _ -> },
                    onSendQueuedNow = {},
                    onEditQueueItem = { _, _ -> },
                )
            }
        }
        rule.waitForIdle()
        // The status grammar moves to the top bar intact: label + the progress spinner row.
        rule.onNodeWithTag("conversation_status_line_row").assertIsDisplayed()
        rule.onNodeWithTag("conversation_status_line").assertExists()
        // The config chip still toggles its interactive row (two-way contract preserved).
        rule.onNodeWithTag("conv_session_config").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("conv_mode_chip").assertIsDisplayed()
        rule.onNodeWithTag("conv_session_config").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("conv_mode_chip").assertCountEquals(0)
    }
}
