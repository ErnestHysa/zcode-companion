package com.zcode.android.features.conversation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.ModelOption
import com.zcode.android.domain.model.ModelProviderOption
import com.zcode.android.features.conversation.ui.ModelPickerContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC56-C (field 2026-11-30, S23 Ultra):
 * Even when the caller has NO active session-projected `thoughtLevels` (such as the New Task
 * sheet passing `thoughtLevels = emptyList()`), `ModelPickerContent` MUST expand each model's
 * own Desktop 3.18.1 `reasoningLevels` (`config.optionSpecs.reasoningLevel.values`) inline in
 * a wrapping FlowRow and forward the chosen thinking level to `onPick`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc56ModelReasoningLevelsTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `F-VC56-C - tapping a model with per-model reasoningLevels expands all chips even when thoughtLevels is empty`() {
        var picked: Triple<String, String, String?>? = null
        val providers = listOf(
            ModelProviderOption(
                providerId = "account:zai-individual-coding-plan",
                providerName = "Z.ai",
                models = listOf(
                    ModelOption(
                        id = "glm-5.3-flash",
                        label = "GLM-5.3-Flash",
                        reasoningLevels = listOf("off", "low", "medium", "high", "max"),
                    ),
                ),
            ),
        )
        rule.setContent {
            ZCodeTheme {
                ModelPickerContent(
                    current = null,
                    currentThought = null,
                    thoughtLevels = emptyList(), // exact New Task sheet condition!
                    modelOptionsProvider = { providers },
                    onPick = { p, m, t -> picked = Triple(p, m, t) },
                    onDismiss = {},
                    title = "Choose model",
                    rowTagPrefix = "composer_model_row_",
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("composer_model_row_glm-5.3-flash", useUnmergedTree = true).performClick()
        rule.waitForIdle()

        // All 5 levels render cleanly in FlowRow without clipping.
        for (lvl in listOf("off", "low", "medium", "high", "max")) {
            rule.onNodeWithTag("thought_option_$lvl", useUnmergedTree = true).assertIsDisplayed()
        }

        rule.onNodeWithTag("thought_option_high", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(Triple("account:zai-individual-coding-plan", "glm-5.3-flash", "high"), picked)
    }
}
