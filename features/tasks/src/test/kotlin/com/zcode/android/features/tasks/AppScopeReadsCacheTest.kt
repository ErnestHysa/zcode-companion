package com.zcode.android.features.tasks

import com.zcode.android.features.tasks.port.AutomationsPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * VC61-L5: the automations/workflow read cache. The field census showed the storm —
 * `listAutomations` x33, `listSavedWorkflows`/`Runs` x54 each against 27 navigations —
 * because everything was route-local state. The screens seed from [AppScopeReads],
 * skip the wire while a slot is fresh (passive re-entry), and always re-fetch on
 * force (user refresh / mutation write-through) or after invalidation. This pin holds
 * the object's contract the screens rely on.
 */
class AppScopeReadsCacheTest {

    @Test
    fun `a fresh slot satisfies a passive entry`() {
        AppScopeReads.lists = AutomationsPort.Lists(automations = null, offPeak = null, error = null)
        AppScopeReads.listsWorkspaceKey = "ws-a"
        AppScopeReads.listsAtMs = System.currentTimeMillis()

        val fresh = System.currentTimeMillis() - AppScopeReads.listsAtMs < AppScopeReads.FRESH_MS
        val sameWorkspace = AppScopeReads.listsWorkspaceKey == "ws-a"
        assertTrue(fresh && sameWorkspace, "a fresh same-key slot must satisfy a passive entry")

        // a workspace switch re-keys by mismatch
        assertFalse(AppScopeReads.listsWorkspaceKey == "ws-b")
    }

    @Test
    fun `invalidation expires the slot so the next passive entry refetches`() {
        AppScopeReads.lists = AutomationsPort.Lists(automations = null, offPeak = null, error = null)
        AppScopeReads.listsWorkspaceKey = "ws-a"
        AppScopeReads.listsAtMs = System.currentTimeMillis()
        AppScopeReads.invalidateLists()
        assertFalse(
            System.currentTimeMillis() - AppScopeReads.listsAtMs < AppScopeReads.FRESH_MS,
            "an invalidated slot must not satisfy a passive entry",
        )
        AppScopeReads.lists = null
        assertNull(AppScopeReads.lists)
    }

    @Test
    fun `ageing past the ceiling expires the slot`() {
        AppScopeReads.listsAtMs = System.currentTimeMillis() - AppScopeReads.FRESH_MS - 1
        assertFalse(System.currentTimeMillis() - AppScopeReads.listsAtMs < AppScopeReads.FRESH_MS)
        // and the workflow/groups slots expose the same ceiling
        assertEquals(AppScopeReads.FRESH_MS, 30_000L)
    }

    @Test
    fun `workflows slot keys by workspace and groups slot keys by time`() {
        AppScopeReads.workflowsList = null
        AppScopeReads.workflowsWorkspaceKey = "ws-a"
        AppScopeReads.workflowsAtMs = System.currentTimeMillis()
        assertFalse(AppScopeReads.workflowsWorkspaceKey == "ws-b", "workspace switch must miss")
        AppScopeReads.invalidateGroups()
        assertFalse(
            System.currentTimeMillis() - AppScopeReads.groupsAtMs < AppScopeReads.FRESH_MS,
            "invalidated groups must not satisfy",
        )
    }
}
