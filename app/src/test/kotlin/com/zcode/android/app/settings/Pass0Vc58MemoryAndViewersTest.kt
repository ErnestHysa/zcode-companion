package com.zcode.android.app.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.zcode.android.core.ui.theme.ZCodeTheme
import com.zcode.android.domain.model.ModelOption
import com.zcode.android.domain.model.ModelProviderOption
import com.zcode.android.domain.model.SlashCatalogExtras
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC58-D/F regression pins:
 *  1. MemoryViewerScreen file preview sheet (`memory_file_scroll`) exposes real vertical
 *     scroll semantics (`ScrollBy`) and renders Copy + Close buttons for long memory files.
 *  2. SubagentsViewerScreen rows are clickable and open `ViewerDetailSheet`.
 *  3. ProvidersViewerScreen model rows are clickable and open `ViewerDetailSheet`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Pass0Vc58MemoryAndViewersTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `F-VC58-D - memory preview sheet is scrollable and exposes copy and close controls`() {
        val longContent = (1..120).joinToString("\n") { "Memory entry line $it with detail text" }
        val port = object : MemoryPort {
            override suspend fun snapshot(): MemoryPort.Snapshot = MemoryPort.Snapshot(
                workspaces = listOf(
                    MemoryPort.WorkspaceMemories(
                        dir = "/ws/android-native",
                        label = "android-native",
                        files = listOf(MemoryPort.MemoryFile("/ws/android-native/MEMORY.md", "MEMORY.md", longContent.length.toLong())),
                        indexMissing = false,
                    ),
                ),
                error = null,
            )

            override suspend fun readText(path: String): MemoryPort.TextPage =
                MemoryPort.TextPage(content = longContent, totalBytes = longContent.length.toLong(), truncated = false, error = null)
        }

        rule.setContent {
            ZCodeTheme {
                MemoryViewerScreen(port = port, onBack = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("memory_file_${"MEMORY.md".hashCode()}").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("memory_file_sheet").assertExists()
        rule.onNodeWithTag("memory_file_scroll").assert(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy))
        rule.onNodeWithTag("memory_file_copy").assertExists()
        rule.onNodeWithTag("memory_file_close").assertExists()
    }

    @Test
    fun `F-VC58-F - subagent rows open ViewerDetailSheet on tap`() {
        val subPort = object : SubagentsPort {
            override suspend fun subagents(): SubagentsPort.Result = SubagentsPort.Result(
                agents = listOf(SlashCatalogExtras.AgentEntryFull("Explore", "Fast codebase explorer", "builtin", enabled = true)),
                error = null,
            )
        }
        rule.setContent {
            ZCodeTheme {
                SubagentsViewerScreen(port = subPort, onBack = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("subagent_row_Explore").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("subagent_detail_sheet").assertExists()
    }

    @Test
    fun `F-VC58-F - provider model row opens ViewerDetailSheet on tap`() {
        val provPort = object : ProvidersPort {
            override suspend fun providers(): ProvidersPort.Result = ProvidersPort.Result(
                providers = listOf(
                    ModelProviderOption(
                        providerId = "zai",
                        providerName = "Z.AI",
                        models = listOf(ModelOption(id = "GLM-5.3-Flash", label = "GLM 5.3 Flash", available = true, badge = "Fast")),
                    ),
                ),
                error = null,
            )
        }
        rule.setContent {
            ZCodeTheme {
                ProvidersViewerScreen(port = provPort, onBack = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("provider_model_zai_GLM-5.3-Flash").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("provider_detail_sheet").assertExists()
    }
}
