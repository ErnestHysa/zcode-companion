package com.zcode.android.features.tasks

import com.zcode.android.features.tasks.port.AutomationsPort

/**
 * VC61-L5: process-lifetime read caches for the automations/workflow surfaces.
 *
 * The field census showed the wire storm's shape: everything here was route-local
 * `remember` state, so every Tasks entry re-issued `listAutomations` (~129 KB) and
 * BOTH workflow RPCs from a blank screen — x54/x54/x29 in one session against 27
 * navigations. Entries now paint the cached value instantly and refresh in the
 * background; a fresh-enough cache skips the wire entirely. Mutating verbs bypass
 * (force) and write through.
 *
 * One workspace is active at a time on this surface (the screens render the focused
 * workspace's lists), so a single slot keyed by the workspace key is the honest
 * shape — a switch invalidates by key mismatch.
 */
internal object AppScopeReads {
    /**
     * The owning port instance. A DIFFERENT port (app restart is impossible here —
     * this is the test seam: every test fake is a fresh instance) automatically
     * invalidates every slot, so per-test fakes never see a previous test's cache.
     */
    @Volatile var owner: Any? = null

    fun resetFor(newOwner: Any) {
        if (owner !== newOwner) {
            owner = newOwner
            lists = null; listsAtMs = 0L; listsWorkspaceKey = null
            workflowsList = null; workflowRuns = null; workflowsAtMs = 0L; workflowsWorkspaceKey = null
            groups = null; groupsAtMs = 0L; groupsWorkspaceKey = null
        }
    }

    @Volatile var listsWorkspaceKey: String? = null
    @Volatile var lists: AutomationsPort.Lists? = null
    @Volatile var listsAtMs: Long = 0L

    @Volatile var workflowsWorkspaceKey: String? = null
    @Volatile var workflowsList: com.zcode.android.domain.model.SavedWorkflowList? = null
    @Volatile var workflowRuns: List<com.zcode.android.domain.model.SavedWorkflowRun>? = null
    @Volatile var workflowsAtMs: Long = 0L

    @Volatile var groupsWorkspaceKey: String? = null
    @Volatile var groups: List<com.zcode.android.domain.model.GroupedTaskNode>? = null
    @Volatile var groupsAtMs: Long = 0L

    /** VC61-L5: inside this age a cached read satisfies a passive entry (never a
     *  user refresh or a mutation write-through — those always re-fetch). */
    const val FRESH_MS = 30_000L

    fun invalidateLists() {
        listsAtMs = 0L
    }

    fun invalidateWorkflows() {
        workflowsAtMs = 0L
    }

    fun invalidateGroups() {
        groupsAtMs = 0L
    }
}
