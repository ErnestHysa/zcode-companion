package com.zcode.android.features.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.ConversationRow
import com.zcode.android.features.conversation.ui.ReasoningRow
import com.zcode.android.features.conversation.ui.TimelineEntry
import com.zcode.android.features.conversation.ui.groupTimeline
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC58-A regression pins:
 *  1. Empty settled reasoning rows (Desktop encrypted/signature-only reasoning) are
 *     suppressed by `groupTimeline` and `ReasoningRow` (Desktop 3.18.1 `v_t` parity).
 *  2. Streaming reasoning rows show live "Thinking…" while blank and stream live text
 *     expanded as deltas arrive, auto-collapsing to "Thought · <duration>" when settled.
 *  3. Expanding a settled reasoning row renders full text beyond 12 lines with a Copy button.
 *  4. Decoding a reasoning row without `text` succeeds tolerantly as empty string.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc58ThinkingBlockTest {

    @get:Rule
    val rule = createComposeRule()

    private fun reasoningRow(
        rowId: Long = 10L,
        text: String,
        state: ConversationRow.TextState,
        durationMs: Long? = null,
    ) = ConversationRow.Reasoning(
        rowId = rowId,
        turnId = "turn-1",
        base = ConversationRow.Base(createdAt = 1_796_127_000_000.0, createdAtSeq = rowId),
        assistantResponseId = "resp-1",
        text = text,
        state = state,
        durationMs = durationMs,
        raw = JsonObject(emptyMap()),
    )

    @Test
    fun `empty settled reasoning row is suppressed while streaming empty reasoning stays visible`() {
        val settledEmpty = reasoningRow(1L, text = "", state = ConversationRow.TextState.COMPLETE, durationMs = 22_000L)
        val streamingEmpty = reasoningRow(2L, text = "", state = ConversationRow.TextState.STREAMING)
        val settledWithText = reasoningRow(3L, text = "Check clock", state = ConversationRow.TextState.COMPLETE, durationMs = 4_000L)

        val entries = groupTimeline(listOf(settledEmpty, streamingEmpty, settledWithText))
        val singleIds = entries.filterIsInstance<TimelineEntry.Single>().map { it.row.rowId }
        assertEquals(listOf(2L, 3L), singleIds)
    }

    @Test
    fun `reasoning row streams live text, auto-collapses with duration on settle, and expands past 12 lines with copy`() {
        val longThought = (1..20).joinToString("\n") { "Step $it: checking detail $it" }
        val rowState = mutableStateOf(
            reasoningRow(42L, text = "", state = ConversationRow.TextState.STREAMING),
        )
        val displayState = mutableStateOf("")
        val streamingState = mutableStateOf(true)

        rule.setContent {
            ZCodeTheme {
                ReasoningRow(
                    row = rowState.value,
                    displayText = displayState.value,
                    streaming = streamingState.value,
                )
            }
        }
        rule.waitForIdle()
        // Blank streaming shows compact live Thinking… indicator
        rule.onNodeWithTag("row_reasoning_streaming").assertExists()

        // Streaming text arrives -> expands live
        displayState.value = "First live thought token"
        rule.waitForIdle()
        rule.onNodeWithTag("row_reasoning_body").assertTextContains("First live thought token")

        // Settles with 20 lines + 22s duration -> auto-collapses and shows "Thought · 22s"
        rowState.value = reasoningRow(42L, text = longThought, state = ConversationRow.TextState.COMPLETE, durationMs = 22_000L)
        displayState.value = longThought
        streamingState.value = false
        rule.waitForIdle()
        rule.onAllNodesWithTag("row_reasoning_body").assertCountEquals(0)
        rule.onNodeWithText("Thought · 22s").assertExists()

        // Tapping expands to full 20-line text (not truncated at 12) + copy button
        rule.onNodeWithText("Thought · 22s").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("row_reasoning_body").assertTextContains("Step 20: checking detail 20", substring = true)
        rule.onNodeWithTag("row_reasoning_copy_42").assertExists()
    }

    @Test
    fun `reasoning decoder tolerates absent text field`() {
        val raw = buildJsonObject {
            put("rowId", JsonPrimitive(7L))
            put("turnId", JsonPrimitive("turn-7"))
            put("kind", JsonPrimitive("reasoning"))
            put("state", JsonPrimitive("streaming"))
            put("createdAt", JsonPrimitive(1_796_127_000_000.0))
            put("createdAtSeq", JsonPrimitive(7L))
        }
        val decoded = ConversationRow.Decoder.decode(raw)
        assertTrue(decoded is ConversationRow.Reasoning)
        assertEquals("", (decoded as ConversationRow.Reasoning).text)
    }
}
