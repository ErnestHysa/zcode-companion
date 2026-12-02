package com.zcode.android.features.conversation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.SessionControl
import com.zcode.android.domain.model.SessionProjectionState
import com.zcode.android.domain.model.WorkspaceHookReview
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import com.zcode.android.features.conversation.ui.ConversationScreen
import com.zcode.android.features.conversation.ui.HookTrustReviewCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * VC61-C01: pins exact string/plural key parity between `values/strings.xml` and
 * `values-zh-rCN/strings.xml` in `features/conversation`, and verifies zh-rCN runtime
 * resolution on the find bar and workspace hook-review card.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "zh-rCN")
class ConversationI18nParityTest {

    @get:Rule
    val rule = createComposeRule()

    private fun resFile(relative: String): File {
        val direct = File("src/main/res/$relative")
        if (direct.exists()) return direct
        val fromRoot = File("features/conversation/src/main/res/$relative")
        if (fromRoot.exists()) return fromRoot
        error("Could not locate $relative from ${File(".").absolutePath}")
    }

    private fun extractNames(file: File, tag: String): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName(tag)
        return buildSet {
            for (i in 0 until nodes.length) {
                val name = nodes.item(i).attributes?.getNamedItem("name")?.nodeValue
                if (name != null) add(name)
            }
        }
    }

    @Test
    fun `en and zh-rCN string and plural keys are strictly identical`() {
        val enFile = resFile("values/strings.xml")
        val zhFile = resFile("values-zh-rCN/strings.xml")

        val enStrings = extractNames(enFile, "string")
        val zhStrings = extractNames(zhFile, "string")
        assertEquals("Missing zh-rCN string keys", emptySet<String>(), enStrings - zhStrings)
        assertEquals("Extra zh-rCN string keys", emptySet<String>(), zhStrings - enStrings)

        val enPlurals = extractNames(enFile, "plurals")
        val zhPlurals = extractNames(zhFile, "plurals")
        assertEquals("Missing zh-rCN plural keys", emptySet<String>(), enPlurals - zhPlurals)
        assertEquals("Extra zh-rCN plural keys", emptySet<String>(), zhPlurals - enPlurals)
    }

    @Test
    fun `zh-rCN resolves find bar and hook review strings to Chinese`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val findNone = context.getString(R.string.conv_find_none)
        val hookTitle = context.getString(R.string.hook_review_title)
        assertFalse("conv_find_none must not stay English on zh-rCN", findNone == "No matches")
        assertFalse("hook_review_title must not stay English on zh-rCN", hookTitle == "Workspace hook review")
        assertTrue("conv_find_none should contain CJK", findNone.any { it.code in 0x4E00..0x9FFF })
        assertTrue("hook_review_title should contain CJK", hookTitle.any { it.code in 0x4E00..0x9FFF })

        rule.setContent {
            ZCodeTheme {
                HookTrustReviewCard(
                    hook = WorkspaceHookReview(
                        reviewFlowId = "flow-zh",
                        generation = 1,
                        interactionId = "hook-zh-1",
                        sessionId = "s1",
                        taskId = "t1",
                        runId = "r1",
                        workspaceIdentity = "/ws",
                        workspaceLabel = "ws",
                        bundleDigest = "digest",
                        createdAtMs = 1L,
                        deadlineAtMs = 2L,
                        workspacePath = "/ws",
                        remoteSessionId = null,
                        summary = WorkspaceHookReview.Summary(eventCount = 1, hookCount = 1, pendingCount = 1),
                        items = listOf(
                            WorkspaceHookReview.Item(
                                reviewItemId = "item-1",
                                event = "pre_tool_use",
                                matcher = "Bash",
                                type = "command",
                                displayName = "Hook 1",
                                displayCommand = "./h.sh",
                                sourcePath = "/ws/.zcode/hooks.json",
                                executionMode = "foreground",
                                configuredEnabled = true,
                                editable = false,
                                trustState = "pending_trust",
                            ),
                        ),
                    ),
                    busy = false,
                    onTrustSelected = { _ -> },
                    onRevoke = { _ -> },
                    onToggleItem = { _, _ -> },
                    onGrantPersistent = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText(hookTitle).assertIsDisplayed()
    }

    @Test
    fun `zh-rCN find bar renders localized no-matches text`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val findNone = context.getString(R.string.conv_find_none)
        rule.setContent {
            ZCodeTheme {
                ConversationScreen(
                    state = ConversationUiState(
                        rows = emptyList(),
                        loading = false,
                        taskState = TaskStateMachine.State.IDLE,
                        phase = ConnectionPhase.CONNECTED,
                    ),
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
        rule.onNodeWithTag("conv_find_open").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("conv_find_query").performTextInput("zzzz")
        rule.waitForIdle()
        rule.onNodeWithText(findNone).assertIsDisplayed()
    }

    @Test
    fun `VC61-C02 zh-rCN top-bar status line localizes task state and active work kind`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val waiting = context.getString(R.string.status_state_waiting)
        val generating = context.getString(R.string.work_kind_generating)
        assertFalse(waiting == "Waiting")
        assertFalse(generating == "generating")

        rule.setContent {
            ZCodeTheme {
                ConversationScreen(
                    state = ConversationUiState(
                        rows = emptyList(),
                        loading = false,
                        taskState = TaskStateMachine.State.WAITING_FOR_USER,
                        phase = ConnectionPhase.CONNECTED,
                        sessionState = SessionProjectionState(
                            control = SessionControl(
                                phase = "running",
                                sessionEnded = false,
                                canStop = true,
                                stopState = SessionControl.StopState.STOPPABLE,
                                activeWorks = listOf(SessionControl.ActiveWork("primaryTurn", "exec-1")),
                            ),
                        ),
                    ),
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
        val node = rule.onNodeWithTag("conversation_status_line").assertIsDisplayed().fetchSemanticsNode()
        val text = node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }
            .joinToString("") { it.text }
        assertTrue("Expected localized waiting label '$waiting' in '$text'", text.contains(waiting))
        assertTrue("Expected localized work kind '$generating' in '$text'", text.contains(generating))
        assertFalse("English 'Waiting' must not appear in zh-rCN status line: '$text'", text.contains("Waiting"))
        assertFalse("English 'generating' must not appear in zh-rCN status line: '$text'", text.contains("generating"))
    }

    @Test
    fun `VC61-C03 zh-rCN timeline day header renders localized Today`() {
        val nowMs = System.currentTimeMillis()
        val epochDay = nowMs / java.util.concurrent.TimeUnit.DAYS.toMillis(1)
        val row = com.zcode.android.domain.model.ConversationRow.Decoder.decode(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"rowId":1,"turnId":"t1","kind":"assistantText","entityId":"e1","createdAt":$nowMs,"createdAtSeq":1,"text":"hello","state":"complete"}""",
            ).let { it as kotlinx.serialization.json.JsonObject },
        )
        rule.setContent {
            ZCodeTheme {
                ConversationScreen(
                    state = ConversationUiState(
                        rows = listOf(row),
                        loading = false,
                        taskState = TaskStateMachine.State.IDLE,
                        phase = ConnectionPhase.CONNECTED,
                    ),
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
        rule.onNodeWithTag("timeline_day_$epochDay").assertIsDisplayed()
        rule.onNodeWithText("今天").assertIsDisplayed()
    }
}
