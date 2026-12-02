package com.zcode.android.features.tasks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30], qualifiers = "zh-rCN")
class Vc61ZhStringParityTest {

    @Test
    fun `all 19 previously missing zh-rCN keys resolve to Chinese copy`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val keys = listOf(
            R.string.task_live_activity to "Live",
            R.string.task_live_waiting to "Needs you",
            R.string.task_live_ended to "Ended",
            R.string.tasks_ws_manage to "Manage",
            R.string.workspace_manager_title to "Workspaces",
            R.string.workspace_manager_hint to "Tap to switch, reorder, rename, or pick a color for any workspace.",
            R.string.workspace_manager_rename_save to "Save",
            R.string.workspace_manager_done to "Done",
            R.string.tasks_search_clear to "Clear search",
            R.string.workspace_manager_up to "Move up",
            R.string.workspace_manager_down to "Move down",
            R.string.workflow_rename_action to "Rename",
            R.string.workflow_move_action to "Move to project…",
            R.string.workflow_delete_action to "Delete",
            R.string.workflow_delete_title to "Delete %1\$s?",
            R.string.workflow_delete_body to "The workflow file %1\$s is removed from disk. This cannot be undone.",
            R.string.workflow_rename_title to "Edit %1\$s",
            R.string.workflow_move_title to "Move %1\$s to…",
            R.string.workflow_move_none to "No other workspace is available to receive this workflow.",
            R.string.workflow_management_unavailable to "The management request could not be sent.",
            R.string.workflow_management_refused to "The desktop refused: %1\$s",
        )
        for ((resId, englishDefault) in keys) {
            val resolved = ctx.getString(resId)
            assertTrue("Expected non-blank zh string for $resId", resolved.isNotBlank())
            assertFalse(
                "Expected localized zh string for $resId, but got English default: $resolved",
                resolved == englishDefault,
            )
        }
    }
}
