package com.zcode.android.features.conversation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.BackgroundWork
import com.zcode.android.domain.model.GoalState
import com.zcode.android.domain.model.PendingInteraction
import com.zcode.android.domain.model.PermissionOption
import com.zcode.android.domain.model.SessionProjectionState
import com.zcode.android.features.conversation.port.ConversationPort
import com.zcode.android.features.conversation.ui.ApprovalCard
import com.zcode.android.features.conversation.ui.AttachmentStrip
import com.zcode.android.features.conversation.ui.SessionSummaryPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * VC61-C09: pins that single/bounded-line variable-length text surfaces use
 * `TextOverflow.Ellipsis` rather than default `TextOverflow.Clip` at narrow width (360dp)
 * and 2.0x font scale.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "w360dp-h640dp")
class TextOverflowEllipsisTest {

    @get:Rule
    val rule = createComposeRule()

    private fun assertEllipsized(node: androidx.compose.ui.semantics.SemanticsNode, label: String) {
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
        action?.invoke(results)
        assertTrue("$label: expected TextLayoutResult", results.isNotEmpty())
        val layout = results.first()
        assertEquals(
            "$label: expected TextOverflow.Ellipsis (not TextOverflow.Clip)",
            TextOverflow.Ellipsis,
            layout.layoutInput.overflow,
        )
    }

    @Test
    fun `summary capsule ellipsizes rather than clips at 360dp and 2x fontScale`() {
        val state = SessionProjectionState(
            goal = GoalState(
                targetId = "g1",
                objective = "Ship",
                summaryTitle = "Ship",
                timeUsedSeconds = 3725L,
                activeRunStartedAtMs = null,
                status = "running",
                iteration = 42,
                verifications = emptyList(),
            ),
            backgroundWorks = listOf(
                BackgroundWork(workId = "bw1", kind = "bash", title = "build", status = "running", cancellable = true),
            ),
        )
        val turnRow = com.zcode.android.domain.model.ConversationRow.TurnHeader(
            rowId = 1L,
            turnId = "t1",
            base = com.zcode.android.domain.model.ConversationRow.Base(createdAt = 1.0, createdAtSeq = 1L),
            origin = "user",
            executionKind = null,
            state = com.zcode.android.domain.model.ConversationRow.TurnState.RUNNING,
            startedAt = 1_000.0,
            endedAt = 3_726_000.0,
            activeMs = 3_725_000L,
            sourceCommandId = null,
            historyRoundCount = null,
            fileChanges = null,
            raw = kotlinx.serialization.json.buildJsonObject {},
        )
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                ZCodeTheme {
                    SessionSummaryPanel(
                        sessionState = state,
                        rows = listOf(turnRow),
                    )
                }
            }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithTag("summary_capsule").assertIsDisplayed().fetchSemanticsNode()
        assertEllipsized(node, "summary_capsule")
    }

    @Test
    fun `attachment strip filename ellipsizes rather than clips at 360dp and 2x fontScale`() {
        val longName = "very_long_production_diagnostics_screenshot_capture_2026_12_02_final_v42.png"
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                ZCodeTheme {
                    AttachmentStrip(
                        attachments = listOf(
                            ConversationPort.ComposerAttachment(
                                uploadId = "u1",
                                fileName = longName,
                                mime = "image/png",
                                bytes = 512_000L,
                                state = "ready",
                                progress = 1f,
                                ref = "ref-1",
                            ),
                        ),
                        onRemove = {},
                    )
                }
            }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithText(longName, substring = true).assertIsDisplayed().fetchSemanticsNode()
        assertEllipsized(node, "AttachmentStrip filename")
    }

    @Test
    fun `approval card detail text uses ellipsis rather than clip`() {
        val detailJson = kotlinx.serialization.json.buildJsonObject {
            put("command", kotlinx.serialization.json.JsonPrimitive("echo " + "long_arg_".repeat(50)))
        }
        val interaction = PendingInteraction(
            interactionId = "perm-c09",
            kind = PendingInteraction.Kind.PERMISSION,
            anchorRowId = null,
            createdAtMs = 1L,
            permission = PendingInteraction.PermissionPayload(
                toolCallId = "tc-1",
                toolName = "Bash",
                summary = "Run shell command",
                detail = detailJson,
                options = listOf(PermissionOption("allowOnce"), PermissionOption("deny")),
                freeText = false,
                raw = kotlinx.serialization.json.buildJsonObject {},
            ),
            userInput = null,
            raw = kotlinx.serialization.json.buildJsonObject {},
        )
        rule.setContent {
            ZCodeTheme {
                ApprovalCard(interaction = interaction, busy = false, onAnswer = { _, _ -> })
            }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithText("long_arg_", substring = true).assertIsDisplayed().fetchSemanticsNode()
        assertEllipsized(node, "ApprovalCard detail")
    }
}
