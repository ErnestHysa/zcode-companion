package com.zcode.android.features.conversation

import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.features.conversation.port.ConversationPort
import com.zcode.android.features.conversation.ui.sendNoticeText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * VC61-C06: pins that every ViewModel-emitted [SendNotice] carries a non-null [SendNotice.Key]
 * and that every [SendNotice.Key] resolves through [sendNoticeText] to localized zh-rCN text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "zh-rCN")
class SendNoticeKeyCoverageTest {

    @get:Rule
    val rule = createComposeRule()

    private class ConfigurablePort : Phase7FakePort() {
        var sendOutcome = ConversationPort.SendOutcome.ACCEPTED
        var switchModeOutcome = ConversationPort.SendOutcome.ACCEPTED
        var editOutcome = ConversationPort.SendOutcome.ACCEPTED
        var retryOutcome = ConversationPort.SendOutcome.ACCEPTED
        var stopOutcome = ConversationPort.SendOutcome.ACCEPTED
        var snoozeOutcome = ConversationPort.SendOutcome.ACCEPTED
        var queueOutcome = ConversationPort.SendOutcome.ACCEPTED
        var compactOutcome = ConversationPort.SendOutcome.ACCEPTED
        var answerOutcome = ConversationPort.AnswerOutcome.SUBMITTED
        var questionsOutcome = ConversationPort.AnswerOutcome.SUBMITTED

        override suspend fun sendPrompt(
            taskId: String,
            text: String,
            heldQueueDisposition: String?,
            requestedDelivery: String?,
            expectedHeldQueueItemIds: List<String>?,
        ) = sendOutcome

        override suspend fun switchMode(taskId: String, mode: String) = switchModeOutcome
        override suspend fun editUserQuery(taskId: String, rowId: Long, entityId: String, newText: String) = editOutcome
        override suspend fun retrySend(commandId: String) = retryOutcome
        override suspend fun stopGeneration(taskId: String) = stopOutcome
        override suspend fun snoozeInteractionAutoResolution(taskId: String, interactionId: String) = snoozeOutcome
        override suspend fun sendQueuedNow(taskId: String, queueItemId: String) = queueOutcome
        override suspend fun editQueueItem(taskId: String, queueItemId: String, newText: String) = queueOutcome
        override suspend fun compact(taskId: String) = compactOutcome
        override suspend fun answerInteraction(interactionId: String, optionId: String, freeText: String?, userInput: Boolean) = answerOutcome
        override suspend fun answerUserInputQuestions(interactionId: String, answers: Map<String, List<String>>) = questionsOutcome
    }

    @Test
    fun `every ViewModel SendNotice path emits a typed non-null Key`() = runTest {
        val port = ConfigurablePort()
        val vm = ConversationViewModel(port, backgroundScope, "s-c06")
        runCurrent()

        fun assertKey(expected: SendNotice.Key) {
            val notice = vm.state.value.sendNotice
            assertNotNull("Expected SendNotice for $expected", notice)
            assertEquals(expected, notice?.key)
        }

        // Send prompt outcomes
        for ((outcome, expected) in listOf(
            ConversationPort.SendOutcome.BLOCKED_OFFLINE to SendNotice.Key.SEND_OFFLINE,
            ConversationPort.SendOutcome.STALE to SendNotice.Key.SEND_STALE,
            ConversationPort.SendOutcome.FAILED to SendNotice.Key.SEND_REFUSED,
            ConversationPort.SendOutcome.UNKNOWN_KEPT to SendNotice.Key.SEND_UNKNOWN_KEPT,
            ConversationPort.SendOutcome.NOT_READY to SendNotice.Key.SEND_NOT_READY,
        )) {
            port.sendOutcome = outcome
            vm.onDraftChange("hello")
            vm.send()
            runCurrent()
            assertKey(expected)
        }

        // Slash refusals & offline
        vm.onDraftChange("/goal")
        vm.send()
        runCurrent()
        assertKey(SendNotice.Key.SLASH_EMPTY_GOAL)

        vm.onDraftChange("/goal clear")
        vm.send()
        runCurrent()
        assertKey(SendNotice.Key.SLASH_UNSUPPORTED_GOAL)

        port.compactOutcome = ConversationPort.SendOutcome.BLOCKED_OFFLINE
        vm.onDraftChange("/compact")
        vm.send()
        runCurrent()
        assertKey(SendNotice.Key.SLASH_OFFLINE)

        port.switchModeOutcome = ConversationPort.SendOutcome.FAILED
        vm.onDraftChange("/plan do work")
        vm.send()
        runCurrent()
        assertKey(SendNotice.Key.PLAN_SWITCH_FAILED)

        // Edit outcomes
        vm.editUserQuery(1, "e1", "   ")
        runCurrent()
        assertKey(SendNotice.Key.EDIT_BLANK)

        for ((outcome, expected) in listOf(
            ConversationPort.SendOutcome.ACCEPTED to SendNotice.Key.EDIT_SENT,
            ConversationPort.SendOutcome.BLOCKED_OFFLINE to SendNotice.Key.EDIT_OFFLINE,
            ConversationPort.SendOutcome.STALE to SendNotice.Key.EDIT_STALE,
            ConversationPort.SendOutcome.FAILED to SendNotice.Key.EDIT_REFUSED,
        )) {
            port.editOutcome = outcome
            vm.editUserQuery(1, "e1", "updated")
            runCurrent()
            assertKey(expected)
        }

        // Retry / stop / snooze / queue stale
        port.retryOutcome = ConversationPort.SendOutcome.BLOCKED_OFFLINE
        vm.retryPendingSend("cmd-1")
        runCurrent()
        assertKey(SendNotice.Key.RETRY_PENDING_OFFLINE)

        port.retryOutcome = ConversationPort.SendOutcome.FAILED
        vm.retryPendingSend("cmd-1")
        runCurrent()
        assertKey(SendNotice.Key.RETRY_PENDING_FAILED)

        port.stopOutcome = ConversationPort.SendOutcome.BLOCKED_OFFLINE
        vm.stopGeneration()
        runCurrent()
        assertKey(SendNotice.Key.STOP_OFFLINE)

        port.snoozeOutcome = ConversationPort.SendOutcome.BLOCKED_OFFLINE
        vm.snoozeInteraction("i1")
        runCurrent()
        assertKey(SendNotice.Key.SNOOZE_OFFLINE)

        port.snoozeOutcome = ConversationPort.SendOutcome.FAILED
        vm.snoozeInteraction("i1")
        runCurrent()
        assertKey(SendNotice.Key.SNOOZE_REFUSED)

        port.queueOutcome = ConversationPort.SendOutcome.STALE
        vm.sendQueuedNow("q1")
        runCurrent()
        assertKey(SendNotice.Key.QUEUE_STALE)

        // Answer outcomes
        for ((outcome, expected) in listOf(
            ConversationPort.AnswerOutcome.REFINE_REQUIRES_TEXT to SendNotice.Key.ANSWER_REFINE_REQUIRES_TEXT,
            ConversationPort.AnswerOutcome.NOT_APPROVABLE to SendNotice.Key.ANSWER_NOT_APPROVABLE,
            ConversationPort.AnswerOutcome.RETRYABLE_KEPT to SendNotice.Key.ANSWER_RETRYABLE_KEPT,
            ConversationPort.AnswerOutcome.DUPLICATE_NO_OP to SendNotice.Key.ANSWER_DUPLICATE_NO_OP,
        )) {
            port.answerOutcome = outcome
            vm.answerInteraction("int-1", "allowOnce", null, false)
            runCurrent()
            assertKey(expected)
        }

        port.questionsOutcome = ConversationPort.AnswerOutcome.RETRYABLE_KEPT
        vm.answerUserInputQuestions("int-2", mapOf("q" to listOf("a")))
        runCurrent()
        assertKey(SendNotice.Key.ANSWERS_RETRYABLE_KEPT)

        port.questionsOutcome = ConversationPort.AnswerOutcome.NOT_APPROVABLE
        vm.answerUserInputQuestions("int-2", mapOf("q" to listOf("a")))
        runCurrent()
        assertKey(SendNotice.Key.QUESTION_NOT_APPROVABLE)
    }

    @Test
    fun `every SendNotice Key resolves to localized zh-rCN text through sendNoticeText`() {
        val resolved = mutableMapOf<SendNotice.Key, String>()
        rule.setContent {
            ZCodeTheme {
                for (key in SendNotice.Key.entries) {
                    val sampleArgs = when (key) {
                        SendNotice.Key.MODEL_TRANSITION -> listOf("modelA", "modelB")
                        SendNotice.Key.ATTACHMENT_FAILED,
                        SendNotice.Key.ATTACHMENT_SENT_WITHOUT,
                        SendNotice.Key.WORKFLOW_STARTED,
                        SendNotice.Key.WORKFLOW_REFUSED,
                        SendNotice.Key.HOOK_TRUST_APPLIED,
                        SendNotice.Key.SLASH_UNSUPPORTED_GOAL,
                        -> listOf("arg1")
                        else -> emptyList()
                    }
                    val text = sendNoticeText(SendNotice("EN_FALLBACK", SendNotice.Kind.WARNING, key, sampleArgs))
                    resolved[key] = text
                    Text(text)
                }
            }
        }
        rule.waitForIdle()
        assertEquals(SendNotice.Key.entries.size, resolved.size)
        for ((key, text) in resolved) {
            assertTrue(
                "Key $key must resolve to Chinese copy on zh-rCN, got '$text'",
                text != "EN_FALLBACK" && text.any { it.code in 0x4E00..0x9FFF },
            )
        }
    }
}
