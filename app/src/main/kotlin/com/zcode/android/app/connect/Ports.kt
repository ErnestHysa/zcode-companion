package com.zcode.android.app.connect

import com.zcode.android.app.pairing.wsUrlForOrigin
import com.zcode.android.core.common.error.AppError
import com.zcode.android.core.security.vault.CredentialVault
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.data.session.RecoveryCoordinator
import com.zcode.android.domain.ids.EndpointId
import com.zcode.android.domain.model.ConversationRow
import com.zcode.android.domain.model.Endpoint
import com.zcode.android.domain.model.StreamingBuffer
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.repo.ConversationCacheBounds
import com.zcode.android.domain.repo.ConversationRepository
import com.zcode.android.domain.repo.ConversationStoreOp
import com.zcode.android.domain.repo.EndpointRepository
import com.zcode.android.domain.repo.TaskRepository
import com.zcode.android.domain.state.ConnectionPhase
import com.zcode.android.domain.state.TaskStateMachine
import com.zcode.android.features.conversation.port.ConversationPort
import com.zcode.android.features.tasks.port.TasksPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Composition-root implementations of the feature ports (the ONLY meeting point of
 * features and transport-owned machinery, mirroring DefaultPairingPort — §40.2,
 * INV-2/INV-6).
 */
class DefaultTasksPort(
    private val hub: ConnectionHub,
    private val vault: CredentialVault,
    private val taskRepo: TaskRepository,
    /** Round-4: re-pair acceptance wipes the stale pairing (wired to PairingPort.unpair). */
    private val rePair: () -> Unit = {},
) : TasksPort {

    override val suggestRepair: StateFlow<Boolean> get() = hub.suggestRepair

    override fun repairPairing() = rePair()

    /** Round-7 diagnostics: cached task count (suspend — call from the export path). */
    suspend fun cachedTaskCountForDiagnostics(): Int {
        val endpointId = vault.loadMetadata()?.endpointId ?: return -1
        return taskRepo.observeAllTasks(EndpointId(endpointId)).first().size
    }

    // FIELD FIX (2026-09-30, blank task list on first pair): the old cold `flow { }`
    // emitted emptyList and COMPLETED when the vault had no metadata yet — the exact
    // state during a fresh pairing. stateIn(Eagerly) collected the completed flow and
    // the list never updated again, even after bootstrap applied 493 tasks (diagnostics
    // 2026-09-30: hub.bootstrapApplied tasks=493, UI blank). Key on the hub's endpoint
    // StateFlow instead: unpaired → empty, pairing completes → Room observer takes
    // over; the flow never completes.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override val tasks: Flow<List<Task>> =
        hub.endpoint.flatMapLatest { endpoint ->
            if (endpoint == null) flowOf(emptyList())
            else taskRepo.observeAllTasks(endpoint.endpointId)
        }

    override val phase: StateFlow<ConnectionPhase> get() = hub.phase
    override val taskLoadError: StateFlow<AppError?> get() = hub.taskLoadError
    override val lastRefreshAtMs: StateFlow<Long?> get() = hub.lastRefreshAtMs
    override val endpointName: StateFlow<String?> get() = hub.endpointName

    override suspend fun refresh(): Boolean = hub.refreshTasks()

    override fun observeWorkspaces(): Flow<List<com.zcode.android.domain.model.WorkspaceOption>> =
        hub.workspaces

    override fun observeSessionsIndex(): Flow<Map<String, com.zcode.android.domain.model.SessionIndexEntry>> =
        hub.sessionsIndex

    /** Phase 4C (C7) + F-VC56-B: scratch workspace + Desktop 3.18.1 project registration. */
    override suspend fun createScratchWorkspace(name: String): String? =
        try {
            hub.createScratchWorkspace(name)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.scratch", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            null
        }

    // ---------------------------------------------------------------- Phase 4D (L6.3+J4 / H1.1)

    override suspend fun deleteTask(taskId: String): Boolean {
        val (ws, identity) = hub.workspaceTargetForTask(taskId) ?: return false
        return try {
            hub.taskService().deleteTask(ws, identity, taskId)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.delete", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            false
        }
    }

    override suspend fun renameTask(taskId: String, title: String): Boolean {
        val (ws, identity) = hub.workspaceTargetForTask(taskId) ?: return false
        return try {
            hub.taskService().renameTask(ws, identity, taskId, title)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.rename", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            false
        }
    }

    override suspend fun setTaskArchived(taskId: String, archived: Boolean): Boolean {
        val (ws, identity) = hub.workspaceTargetForTask(taskId) ?: return false
        return try {
            hub.taskService().archiveTask(ws, identity, taskId, archived)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.archive", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            false
        }
    }

    override suspend fun searchTasks(query: String, limit: Int): com.zcode.android.features.tasks.port.TaskSearchResult {
        val scopes = hub.allWorkspaceScopes()
        if (scopes.isEmpty()) {
            return com.zcode.android.features.tasks.port.TaskSearchResult(emptyList(), 0, false)
        }
        return try {
            val result = hub.taskService().searchTasksAcross(scopes, query, limit)
            com.zcode.android.features.tasks.port.TaskSearchResult(
                hits = result.items.map { com.zcode.android.features.tasks.port.TaskSearchHit(it.taskId, it.title, it.snippets.firstOrNull()) },
                total = result.total,
                hasMore = result.hasMore,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.search", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            com.zcode.android.features.tasks.port.TaskSearchResult(emptyList(), 0, false)
        }
    }

    override suspend fun createTask(
        workspaceKey: String,
        firstText: String,
        provider: String?,
        model: String?,
    ): Boolean = hub.createTask(workspaceKey, firstText, provider, model)

    override suspend fun createTaskReturningId(
        workspaceKey: String,
        firstText: String,
        provider: String?,
        model: String?,
        thought: String?,
    ): String? = hub.createTaskReturningId(workspaceKey, firstText, provider, model, thought)

    override fun retryConnection() = hub.retry()

    // ---------------------------------------------------------------- Phase 5A (A3.8–A3.10)

    /** One guarded zcode-task call: false/null on refusal, logged under the given tag. */
    private suspend fun <T> guarded(tag: String, block: suspend (ws: String, identity: String?) -> T): T? {
        val target = hub.activeWorkspaceTarget() ?: return null
        val ws = target.first ?: return null
        return try {
            block(ws, target.second)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.$tag", formatHubException(e))
            null
        }
    }

    /** F-VC56-A: task-targeted guarded call resolving THAT task's own project workspace. */
    private suspend fun <T> guardedForTask(tag: String, taskId: String, block: suspend (ws: String, identity: String?) -> T): T? {
        val (ws, identity) = hub.workspaceTargetForTask(taskId) ?: return null
        return try {
            block(ws, identity)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("tasksport.$tag", formatHubException(e))
            null
        }
    }

    override suspend fun setTaskPinned(taskId: String, pinned: Boolean): Boolean =
        guardedForTask("pin", taskId) { ws, id -> hub.taskService().setTaskPinned(ws, id, taskId, pinned); true } ?: false

    override suspend fun setTaskUnread(taskId: String, unread: Boolean, expectedUnreadAt: Long?): Boolean =
        guardedForTask("unread", taskId) { ws, id -> hub.taskService().setTaskUnread(ws, id, taskId, unread, expectedUnreadAt); true } ?: false

    override suspend fun resumeTask(taskId: String): Boolean =
        guardedForTask("resume", taskId) { ws, id -> hub.taskService().resumeTask(ws, id, taskId); true } ?: false

    override suspend fun listArchivedTasks(): List<com.zcode.android.domain.model.TaskMeta>? {
        val scopes = hub.allWorkspaceScopes()
        if (scopes.isEmpty()) return null
        var anyOk = false
        val byId = LinkedHashMap<String, com.zcode.android.domain.model.TaskMeta>()
        for ((ws, id) in scopes) {
            try {
                val metas = hub.taskService().listArchivedTasks(ws, id)
                    .mapNotNull(com.zcode.android.domain.model.TaskMeta::decode)
                anyOk = true
                for (m in metas) byId.putIfAbsent(m.taskId, m)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                hub.log.warn("tasksport.archived", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            }
        }
        return if (anyOk) byId.values.sortedByDescending { it.updatedAtMs } else null
    }

    override suspend fun deleteArchivedTask(taskId: String): Boolean =
        guardedForTask("deleteArchived", taskId) { ws, id -> hub.taskService().deleteArchivedTask(ws, id, taskId); true } ?: false

    override suspend fun listGroupedView(): List<com.zcode.android.domain.model.GroupedTaskNode>? =
        guarded("groups") { ws, id ->
            // G102: the desktop's read() — the legacy listGroupedTaskViewStructure is
            // REMOVED in 3.18.1 (zero byte-hits); the nodes build client-side.
            com.zcode.android.data.session.groupedNodesFromTaskGroups(hub.taskService().taskGroupsRead())
        }

    override suspend fun createTaskGroup(title: String, color: com.zcode.android.domain.model.TaskGroupColor): com.zcode.android.domain.model.TaskGroupInfo? =
        guarded("createGroup") { ws, id ->
            // G102: save({title, color}) — no id = create.
            com.zcode.android.domain.model.TaskGroupInfo.decode(
                hub.taskService().taskGroupsSave(id = null, title = title, color = color.wire)
                    ?: return@guarded null,
            )
        }

    override suspend fun renameTaskGroup(groupId: String, title: String): Boolean =
        guarded("renameGroup") { ws, id -> hub.taskService().taskGroupsSave(id = groupId, title = title, color = null); true } ?: false

    override suspend fun updateTaskGroupColor(groupId: String, color: com.zcode.android.domain.model.TaskGroupColor): Boolean =
        guarded("recolorGroup") { ws, id -> hub.taskService().taskGroupsSave(id = groupId, title = null, color = color.wire); true } ?: false

    override suspend fun deleteTaskGroup(groupId: String): Boolean =
        guarded("deleteGroup") { ws, id -> hub.taskService().taskGroupsUngroup(groupId); true } ?: false

    /**
     * G102: the ONE move write — read() for the task's CURRENT parent (the desktop
     * validates the source itself: task-group.stale-source) then move({node,
     * sourceGroupId, groupId}). The ref carries the TASK's own path/identity
     * (F-VC56-A multi-project resolution) + the hostId the task-groups schema derives.
     */
    override suspend fun moveTaskToGroup(taskId: String, groupId: String?): Boolean =
        guardedForTask("moveToGroup", taskId) { ws, id ->
            val service = hub.taskService()
            val snapshot = service.taskGroupsRead()
            if (groupId != null && snapshot.groups.none { it.id == groupId }) return@guardedForTask false
            val sourceGroupId = snapshot.members.firstOrNull { it.taskId == taskId }?.groupId
            service.taskGroupsMove(
                task = service.taskGroupRef(ws, id, taskId),
                sourceGroupId = sourceGroupId,
                groupId = groupId,
            )
            true
        } ?: false
}

class DefaultConversationPort(
    private val hub: ConnectionHub,
    private val conversationRepo: ConversationRepository,
    private val vault: CredentialVault,
    /** Attachment payload cache (§23.3: app cache, LRU-managed by the caller). */
    private val attachmentCacheDir: java.io.File,
) : ConversationPort {

    override val phase: StateFlow<ConnectionPhase> get() = hub.phase

    /**
     * FIELD (2026-10-02, vc25): the workspace of every opened task, remembered at
     * open() — draft scope resolution MUST NOT depend on the live task projection.
     * The old path re-resolved the Task on every save/observe and silently no-oped
     * whenever the projection was momentarily unresolvable (E8: a draft saved into
     * the void). The workspace is known at open time and cannot change for a task
     * (§7.11 identity dedupe).
     */
    private val workspaceByTask = java.util.concurrent.ConcurrentHashMap<String, WorkspaceIdentityKey>()

    /**
     * VC61-L2: one in-memory byte cache shared by every attachment read path (row-chip
     * preview, zoom viewer, external open). Field diagnostics showed a three-photo
     * conversation re-streaming ~8 MB — the viewer path (`attachmentReadV4`) ran twice
     * per ref with zero reuse. Keyed endpoint|taskId|ref (refs are session-scoped) and
     * LRU-capped at [ATTACHMENT_CACHE_MAX_BYTES]; entries are immutable desktop objects,
     * so memory pressure is the only eviction trigger.
     */
    private val attachmentBytes = AttachmentByteCache(ATTACHMENT_CACHE_MAX_BYTES)

    private fun attachmentCacheKey(taskId: String, ref: String): String =
        "${hub.endpoint.value?.endpointId?.raw.orEmpty()}|$taskId|$ref"

    /**
     * VC61-L1: the conversation anchor is the post-subscribe snapshot epoch — it flips
     * non-null exactly when `subscribeConversationV4` has acked and the snapshot has
     * been applied. Attachment reads wait for it (bounded) so they cannot race the
     * subscription and fault `shareReadNotAuthorized`; on timeout the caller degrades
     * exactly as it would have on a refused read, minus the wire fault.
     */
    private suspend fun awaitConversationAnchor(taskId: String): Boolean =
        withTimeoutOrNull(6_000) {
            conversationRepo.observeEpoch(com.zcode.android.domain.ids.SessionId(taskId))
                .filterNotNull().first()
        } != null

    /** VC61-L2 cache entry: mediaType (from the wire) + the immutable bytes. */
    private class CachedAttachment(val mediaType: String?, val data: ByteArray)

    private class AttachmentByteCache(private val maxBytes: Int) {
        private val map = LinkedHashMap<String, CachedAttachment>(16, 0.75f, true)
        private var total = 0

        @Synchronized
        fun get(key: String): ByteArray? = map[key]?.data

        @Synchronized
        fun put(key: String, mediaType: String?, data: ByteArray) {
            if (data.isEmpty() || data.size > maxBytes) return
            map[key]?.let { total -= it.data.size }
            map[key] = CachedAttachment(mediaType, data)
            total += data.size
            while (total > maxBytes) {
                val eldest = map.entries.firstOrNull() ?: break
                map.remove(eldest.key)
                total -= eldest.value.data.size
            }
        }

        @Synchronized
        fun getWithMediaType(key: String): CachedAttachment? = map[key]
    }

    override suspend fun task(taskId: String): Task? =
        hub.currentTasks().firstOrNull { it.taskId == taskId }

    override fun observeRows(taskId: String): Flow<List<ConversationRow>> =
        conversationRepo.observeRows(com.zcode.android.domain.ids.SessionId(taskId))

    override fun observeEpoch(taskId: String): Flow<String?> =
        conversationRepo.observeEpoch(com.zcode.android.domain.ids.SessionId(taskId))

    override fun observeStale(taskId: String): Flow<Boolean> =
        hub.sessionStale(taskId)

    override fun observeTaskState(taskId: String): Flow<TaskStateMachine.State> =
        hub.sessionTaskState(taskId)

    override fun observeStreaming(taskId: String): Flow<List<StreamingBuffer>> =
        hub.sessionStreaming(taskId)

    /** §19.4 backward pagination: more history above the current tail window (vc11). */
    override fun observeHasMoreHistory(taskId: String): Flow<Boolean> =
        hub.sessionHasMoreHistory(taskId)

    override fun observeTotalRows(taskId: String): Flow<Long?> =
        hub.sessionTotalRows(taskId)

    override fun observeSessionState(taskId: String): Flow<com.zcode.android.domain.model.SessionProjectionState> =
        hub.sessionProjectionState(taskId)

    /** Phase 2 (§11.2, GAP-12): the workspace catalog → the port's slash-command views. */
    override fun observeSlashCommands(taskId: String): Flow<List<ConversationPort.SlashCommandView>> =
        kotlinx.coroutines.flow.channelFlow {
            val key = workspaceKeyFor(taskId)
            hub.workspaceCatalog(key).collect { catalog ->
                // FIELD (2026-10-12): the relay adapter does not forward
                // workspace-config subscribes for device connections
                // (fault.subscribe.sessionNotFound, live-verified) — the live catalog
                // never loads on the phone. Serve the EMBEDDED builtin catalog as the
                // floor; custom workspace commands overlay when the subscribe works.
                val live = catalog?.slashCommands?.map {
                    ConversationPort.SlashCommandView(it.name, it.description, it.inputHint, it.source)
                } ?: emptyList()
                if (live.isNotEmpty()) {
                    send(live)
                } else {
                    send(
                        com.zcode.android.features.conversation.port.BuiltinSlashCatalog.COMMANDS.map {
                            ConversationPort.SlashCommandView(it.name, it.description, it.inputHint, "builtin")
                        },
                    )
                }
            }
        }

    /** G92 (pass-0 Phase 10): the configOptions adapter — the one demoed consume. */
    override fun observeConfigOptions(taskId: String): Flow<List<ConversationPort.ConfigOptionView>> =
        kotlinx.coroutines.flow.channelFlow {
            val key = workspaceKeyFor(taskId)
            hub.workspaceCatalog(key).collect { catalog ->
                send(
                    catalog?.configOptions.orEmpty().map { o ->
                        ConversationPort.ConfigOptionView(
                            id = o.id,
                            name = o.name,
                            description = o.description,
                            category = o.category,
                            type = o.type,
                            currentValue = o.currentValue,
                            optionCount = o.options.size,
                        )
                    },
                )
            }
        }

    private suspend fun workspaceKeyFor(taskId: String): String =
        workspaceByTask[taskId]?.raw ?: task(taskId)?.workspace?.raw ?: taskId

    override suspend fun open(task: Task): Boolean {
        workspaceByTask[task.taskId] = task.workspace
        val coordinator = hub.openConversation(task) ?: return false
        // Wait for the first authoritative anchor so first paint is never an empty
        // lie (§19.4 tail-first: the snapshot apply is the paint source).
        return true
    }

    /** GAP-A3/G14: the hub releases the subscription on its own scope (the caller's VM scope may already be cancelling). */
    override fun close(taskId: String) {
        hub.closeConversation(taskId)
    }

    // ---------------------------------------------------------------- Phase 7 write path

    /** §17.4 draft scope — (endpoint, workspace identity, task); endpoint from the vault. */
    private suspend fun draftScope(taskId: String): com.zcode.android.domain.repo.DraftRepository.DraftScope? {
        val endpointId = vault.loadMetadata()?.endpointId ?: return null
        // Workspace from the open()-time record FIRST — the live projection lookup is
        // only a fallback (and can transiently fail under load: E8 silent no-op).
        val workspace = workspaceByTask[taskId]
            ?: task(taskId)?.workspace
            ?: return null
        return com.zcode.android.domain.repo.DraftRepository.DraftScope(
            endpointId = EndpointId(endpointId),
            workspace = workspace,
            taskId = taskId,
        )
    }

    override fun observeDraft(taskId: String): Flow<String?> =
        kotlinx.coroutines.flow.channelFlow {
            val scope = draftScope(taskId)
            if (scope == null) {
                kotlinx.coroutines.flow.flowOf<String?>(null).collect { send(it) }
            } else {
                hub.draftRepository().observe(scope).collect { send(it) }
            }
        }

    override suspend fun saveDraft(taskId: String, text: String) {
        val scope = draftScope(taskId)
        scope?.let { hub.draftRepository().save(it, text, System.currentTimeMillis()) }
    }

    override suspend fun clearDraft(taskId: String) {
        val scope = draftScope(taskId)
        scope?.let { hub.draftRepository().clear(it) }
    }

    override suspend fun sendPrompt(
        taskId: String,
        text: String,
        heldQueueDisposition: String?,
        requestedDelivery: String?,
        expectedHeldQueueItemIds: List<String>?,
    ): ConversationPort.SendOutcome =
        sendPromptWithContext(taskId, text, heldQueueDisposition, requestedDelivery, expectedHeldQueueItemIds, contextRefs = emptyList())

    private suspend fun sendPromptWithContext(
        taskId: String,
        text: String,
        heldQueueDisposition: String?,
        requestedDelivery: String?,
        expectedHeldQueueItemIds: List<String>?,
        contextRefs: List<Pair<String, String>>,
    ): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        // §23.2: ready (committed) composer uploads ride the sendText payload as
        // attachment refs; they are consumed on ACCEPTED (§14.2 — the overlay drops).
        val ready = composerAttachments.value[taskId].orEmpty().filter { it.state == "ready" && it.ref != null }
        // G9: a sendable shared-context import rides the send as context_refs (max 1,
        // {kind:"shared_context_import", context_id}) — caller-supplied refs win.
        val import: com.zcode.android.domain.model.SharedContextImportState? = runCatching {
            val flow: Flow<com.zcode.android.domain.model.SessionProjectionState> =
                kotlinx.coroutines.withTimeout(2_000) { hub.sessionProjectionState(taskId) }
            flow.firstOrNull()?.sharedContextImport
        }.getOrNull()
        val effectiveRefs = contextRefs.takeIf { it.isNotEmpty() }
            ?: import?.takeIf { it.sendable }?.let { listOf("shared_context_import" to it.contextId!!) }
            ?: emptyList()
        val outcome = coordinator.sendPrompt(
            taskId,
            text,
            requestedDelivery = requestedDelivery,
            heldQueueDisposition = heldQueueDisposition,
            expectedHeldQueueItemIds = expectedHeldQueueItemIds,
            contextRefs = effectiveRefs.takeIf { it.isNotEmpty() },
            attachments = ready.map {
                com.zcode.android.data.session.CommandCoordinator.AttachmentRefPayload(
                    ref = it.ref!!, fileName = it.fileName, mime = it.mime, bytes = it.bytes,
                )
            },
        )
        return when (outcome) {
            is com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted -> {
                if (ready.isNotEmpty()) {
                    composerAttachments.value = composerAttachments.value +
                        (taskId to composerAttachments.value[taskId].orEmpty().filterNot { a -> ready.any { r -> r.uploadId == a.uploadId } })
                    persistStagedRefs(taskId) // N-BH-2: the send consumed them — the draft row must not re-serve them
                }
                ConversationPort.SendOutcome.ACCEPTED
            }
            is com.zcode.android.data.session.CommandCoordinator.Outcome.BlockedOffline -> ConversationPort.SendOutcome.BLOCKED_OFFLINE
            is com.zcode.android.data.session.CommandCoordinator.Outcome.Stale -> ConversationPort.SendOutcome.STALE
            // F-P19-A (pass-0 Phase 6): the held-queue CAS mismatch carries the
            // desktop's confirmationRequired identity (the dialog re-opens; the
            // outbox verdict stays FAILED_TERMINAL one layer down).
            is com.zcode.android.data.session.CommandCoordinator.Outcome.ConfirmationRequired -> ConversationPort.SendOutcome.CONFIRMATION_REQUIRED
            is com.zcode.android.data.session.CommandCoordinator.Outcome.Failed -> ConversationPort.SendOutcome.FAILED
            is com.zcode.android.data.session.CommandCoordinator.Outcome.UnknownKept -> ConversationPort.SendOutcome.UNKNOWN_KEPT
            // N-BD-3: MissingBaseRevision = the LOCAL projection gate (no wire sent).
            is com.zcode.android.data.session.CommandCoordinator.Outcome.MissingBaseRevision -> ConversationPort.SendOutcome.NOT_READY
        }
    }

    override fun observePendingSends(taskId: String): Flow<List<ConversationPort.PendingSendView>> =
        kotlinx.coroutines.flow.channelFlow {
            val coordinator = hub.commandCoordinatorOrNull()
            if (coordinator == null) {
                kotlinx.coroutines.flow.flowOf(emptyList<com.zcode.android.data.session.CommandCoordinator.PendingSend>()).collect { list ->
                    send(list.map { ConversationPort.PendingSendView(it.commandId.raw, it.text, it.state.name, it.atMs) })
                }
            } else {
                coordinator.pendingSends.collect { list ->
                    send(
                        list.filter { it.sessionId == taskId }
                            .map { ConversationPort.PendingSendView(it.commandId.raw, it.text, it.state.name, it.atMs) },
                    )
                }
            }
        }

    override suspend fun retrySend(commandId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.retry(com.zcode.android.domain.ids.CommandId(commandId)))
    }

    override fun observePendingCommandRecovery(taskId: String): kotlinx.coroutines.flow.Flow<List<ConversationPort.RecoverableCommand>> =
        hub.pendingCommandRecovery(taskId)

    override suspend fun stopGeneration(taskId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.stopGeneration(taskId))
    }

    override suspend fun cancelBackgroundWork(taskId: String, workId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.cancelBackgroundWork(taskId, workId))
    }

    override suspend fun snoozeInteractionAutoResolution(taskId: String, interactionId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.snoozeInteractionAutoResolution(taskId, interactionId))
    }

    override suspend fun sendQueuedNow(taskId: String, queueItemId: String): ConversationPort.SendOutcome =
        queueOp(taskId) { revision, coordinator ->
            coordinator.sendQueuedNow(taskId, queueItemId, baseRevision = revision)
        }

    override suspend fun editQueueItem(taskId: String, queueItemId: String, newText: String): ConversationPort.SendOutcome =
        queueOp(taskId) { revision, coordinator ->
            coordinator.editQueueItem(taskId, queueItemId, newText, baseRevision = revision)
        }

    // I1 queue (Phase 5A): the same CAS currency (projection revision) as the other queue edits.
    override suspend fun reorderQueueItem(taskId: String, queueItemId: String, beforeQueueItemId: String?): ConversationPort.SendOutcome =
        queueOp(taskId) { revision, coordinator -> coordinator.reorderQueueItem(taskId, queueItemId, beforeQueueItemId, baseRevision = revision) }

    override suspend fun setAutoDrain(taskId: String, autoDrain: Boolean): ConversationPort.SendOutcome =
        queueOp(taskId) { revision, coordinator -> coordinator.setAutoDrain(taskId, autoDrain, baseRevision = revision) }

    override suspend fun setFollowupMode(taskId: String, mode: String): ConversationPort.SendOutcome =
        queueOp(taskId) { revision, coordinator -> coordinator.setFollowupMode(taskId, mode, baseRevision = revision) }

    // G4 (vc51): deleteQueueItem — the fifth queue verb leaves the modeled-never-sent family.
    override suspend fun deleteQueueItem(taskId: String, queueItemId: String): ConversationPort.SendOutcome =
        queueOp(taskId) { revision, coordinator -> coordinator.deleteQueueItem(taskId, queueItemId, baseRevision = revision) }

    /** CAS currency (baseRevision) comes from the session projection's latest revision. */
    private suspend fun queueOp(
        taskId: String,
        op: suspend (Long?, com.zcode.android.data.session.CommandCoordinator) -> com.zcode.android.data.session.CommandCoordinator.Outcome,
    ): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val revision = hub.sessionProjectionState(taskId).first().revision
        return mapOutcome(op(revision, coordinator))
    }

    // ---------------------------------------------------------------- slash commands (Phase 2, §11.3)

    override suspend fun compact(taskId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.compact(taskId))
    }

    /** F-P20-A: the goal send forwards the answered held-queue trio (nulls = legacy shape). */
    override suspend fun sendGoal(
        taskId: String,
        objective: String,
        displayText: String,
        heldQueueDisposition: String?,
        expectedHeldQueueItemIds: List<String>?,
    ): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(
            coordinator.sendGoalCommand(
                taskId, objective, displayText,
                heldQueueDisposition = heldQueueDisposition,
                expectedHeldQueueItemIds = expectedHeldQueueItemIds,
            ),
        )
    }

    override suspend fun resumeGoal(taskId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val revision = hub.sessionProjectionState(taskId).first().revision
        return mapOutcome(coordinator.resumeGoal(taskId, revision))
    }

    /** I1-goal (Phase 6A): `/goal pause` — same CAS currency as resumeGoal. */
    override suspend fun pauseGoal(taskId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val revision = hub.sessionProjectionState(taskId).first().revision
        return mapOutcome(coordinator.pauseGoal(taskId, revision))
    }

    /** Phase 2 (§11.4, GAP-10): both CAS currencies — revision from the projection, epoch from the store. */
    override suspend fun editUserQuery(taskId: String, rowId: Long, entityId: String, newText: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val revision = hub.sessionProjectionState(taskId).first().revision
        val epoch = conversationRepo.observeEpoch(com.zcode.android.domain.ids.SessionId(taskId)).first()
        return mapOutcome(
            coordinator.editUserQuery(
                sessionId = taskId,
                rowId = rowId,
                entityId = entityId,
                newText = newText,
                baseRevision = revision,
                baseLogEpoch = epoch,
            ),
        )
    }

    // ---------------------------------------------------------------- Phase 4A row actions (E3.2+I1+N5)

    /** Both CAS currencies, the editUserQuery pattern — revision from the projection, epoch from the store. */
    private suspend fun rowCurrencies(taskId: String): Pair<Long?, String?> =
        hub.sessionProjectionState(taskId).first().revision to
            conversationRepo.observeEpoch(com.zcode.android.domain.ids.SessionId(taskId)).first()

    override suspend fun retryTurn(taskId: String, rowId: Long, entityId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val (revision, epoch) = rowCurrencies(taskId)
        return mapOutcome(coordinator.retryTurn(taskId, rowId, entityId, revision, epoch))
    }

    override suspend fun forkAssistant(taskId: String, rowId: Long, entityId: String): ConversationPort.ForkOutcome {
        val coordinator = hub.commandCoordinatorOrNull()
            ?: return ConversationPort.ForkOutcome(ConversationPort.SendOutcome.FAILED, null)
        val (revision, epoch) = rowCurrencies(taskId)
        val outcome = coordinator.forkAssistant(taskId, rowId, entityId, revision, epoch)
        val child = (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted)
            ?.let { com.zcode.android.data.session.CommandCoordinator.forkedSessionId(it.ack) }
        hub.log.info("port.fork", "session=${taskId.take(12)} row=$rowId outcome=${outcome.javaClass.simpleName} child=${child?.take(12)}")
        return ConversationPort.ForkOutcome(mapOutcome(outcome), child)
    }

    override suspend fun createSelectionSideSession(taskId: String, firstText: String?): ConversationPort.ForkOutcome {
        val coordinator = hub.commandCoordinatorOrNull()
            ?: return ConversationPort.ForkOutcome(ConversationPort.SendOutcome.FAILED, null)
        val outcome = coordinator.createSelectionSideSession(taskId, firstText)
        val child = (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted)
            ?.let { com.zcode.android.data.session.CommandCoordinator.createdSessionId(it.ack) }
        hub.log.info("port.sideSession", "session=${taskId.take(12)} outcome=${outcome.javaClass.simpleName} child=${child?.take(12)}")
        return ConversationPort.ForkOutcome(mapOutcome(outcome), child)
    }

    override suspend fun applyFileRewind(taskId: String, rowId: Long, entityId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val (revision, epoch) = rowCurrencies(taskId)
        return mapOutcome(coordinator.applyFileRewind(taskId, rowId, entityId, revision, epoch))
    }

    override suspend fun setAssistantFeedback(taskId: String, rowId: Long, entityId: String, feedback: String?): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val (revision, epoch) = rowCurrencies(taskId)
        return mapOutcome(coordinator.setAssistantFeedback(taskId, rowId, entityId, feedback, revision, epoch))
    }

    // ---------------------------------------------------------------- Phase 5A (A3.3 + L6.4): workflow runs

    /** One guarded facade read: null on refusal/unavailable, logged under the tag. */
    private suspend fun <T> facadeRead(tag: String, block: suspend (com.zcode.android.data.session.AgentFacadeClient) -> T): T? =
        try {
            block(hub.agentFacade())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("port.$tag", formatHubException(e))
            null
        }

    override suspend fun fetchWorkflowRuns(taskId: String): List<com.zcode.android.domain.model.WorkflowRunSummary>? {
        val target = hub.workspaceTargetForTask(taskId)
        return facadeRead("workflowRuns") {
            com.zcode.android.domain.model.WorkflowRunSummary.decodeList(
                it.workflowRuns(taskId, workspacePath = target?.first, workspaceIdentity = target?.second),
            )
        }
    }

    /** G51 (vc52 Phase 11): the declared workflow-run delta plane (hub → manager). */
    override fun observeWorkflowRunPlane(taskId: String): kotlinx.coroutines.flow.Flow<com.zcode.android.domain.model.WorkflowRunPlane> =
        hub.sessionWorkflowRunPlane(taskId)

    override suspend fun fetchWorkflowRunEvents(taskId: String, runId: String, afterSequence: Long?): com.zcode.android.domain.model.WorkflowRunEventsPage? {
        val target = hub.workspaceTargetForTask(taskId)
        return facadeRead("workflowRunEvents") {
            com.zcode.android.domain.model.WorkflowRunEventsPage.decode(
                it.workflowRunEvents(taskId, runId, afterSequence, limit = 200, workspacePath = target?.first, workspaceIdentity = target?.second),
            )
        }
    }

    // Phase 5B: plans (A3.12) + trajectory/session search (A3.13).
    override suspend fun fetchPlans(taskId: String): List<com.zcode.android.domain.model.ConversationPlan>? {
        val target = hub.workspaceTargetForTask(taskId)
        return facadeRead("plans") {
            com.zcode.android.domain.model.ConversationPlan.decodeAll(
                it.plans(taskId, workspacePath = target?.first, workspaceIdentity = target?.second),
            )
        }
    }

    override suspend fun fetchTrajectory(taskId: String): com.zcode.android.domain.model.TrajectoryResult? {
        val target = hub.workspaceTargetForTask(taskId)
        return facadeRead("trajectory") {
            com.zcode.android.domain.model.TrajectoryResult.decode(
                it.modelTrajectory(taskId, workspacePath = target?.first, workspaceIdentity = target?.second),
            )
        }
    }

    override suspend fun fetchSessionMessages(taskId: String, limit: Int): List<JsonObject> {
        val target = hub.workspaceTargetForTask(taskId)
        return facadeRead("sessionMessages") {
            it.sessionMessages(taskId, limit = limit, workspacePath = target?.first, workspaceIdentity = target?.second)
        } ?: emptyList()
    }

    // A3.11: the rewind preview rides the row's CAS currencies (the editUserQuery pattern).
    override suspend fun fetchRewindPreview(taskId: String, rowId: Long, entityId: String): com.zcode.android.domain.model.RewindPreview? {
        val coordinator = hub.commandCoordinatorOrNull() ?: return null
        val (revision, epoch) = rowCurrencies(taskId) ?: return null
        val target = hub.workspaceTargetForTask(taskId)
        return facadeRead("rewindPreview") {
            com.zcode.android.domain.model.RewindPreview.decode(
                it.fileRewindPreview(
                    taskId, rowId, entityId,
                    baseRevision = revision ?: 0,
                    baseLogEpoch = epoch ?: return@facadeRead null,
                    workspacePath = target?.first,
                    workspaceIdentity = target?.second,
                ),
            )
        }
    }

    override suspend fun startSavedWorkflow(taskId: String, name: String, scope: String?, args: Map<String, String>): ConversationPort.StartWorkflowOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.StartWorkflowOutcome(ConversationPort.SendOutcome.FAILED, null)
        val argsJson = if (args.isEmpty()) null else kotlinx.serialization.json.buildJsonObject {
            args.forEach { (k, v) -> put(k, kotlinx.serialization.json.JsonPrimitive(v)) }
        }
        val outcome = coordinator.startSavedWorkflow(taskId, name, scope, argsJson)
        val reason = (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted)?.ack
            ?.takeIf { it.status == "rejected" || it.status == "failed" }?.reasonCode
            ?: (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Failed)?.let { f -> f.ack?.reasonCode }
        hub.log.info("port.startWorkflow", "session=${taskId.take(12)} name=$name outcome=${outcome.javaClass.simpleName} reason=$reason")
        return ConversationPort.StartWorkflowOutcome(mapOutcome(outcome), reason)
    }

    // G3 (vc51): the run sheet's Resume + amend actions — first send sites for the two
    // modeled-never-sent workflow words (revision-free plane, no CAS currency needed).
    override suspend fun resumeWorkflowRun(taskId: String, runId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val outcome = coordinator.resumeWorkflowRun(taskId, runId)
        hub.log.info("port.workflowResume", "session=${taskId.take(12)} run=$runId outcome=${outcome.javaClass.simpleName}")
        return mapOutcome(outcome)
    }

    override suspend fun amendWorkflowRunSettings(taskId: String, runId: String, subagentModel: String?, maxConcurrency: Int?): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val outcome = coordinator.amendWorkflowRunSettings(taskId, runId, subagentModel, maxConcurrency)
        hub.log.info(
            "port.workflowAmend",
            "session=${taskId.take(12)} run=$runId model=${subagentModel ?: "keep"} concurrency=${maxConcurrency ?: "keep"} outcome=${outcome.javaClass.simpleName}",
        )
        return mapOutcome(outcome)
    }

    private fun mapOutcome(outcome: com.zcode.android.data.session.CommandCoordinator.Outcome): ConversationPort.SendOutcome =
        when (outcome) {
            is com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted -> ConversationPort.SendOutcome.ACCEPTED
            is com.zcode.android.data.session.CommandCoordinator.Outcome.BlockedOffline -> ConversationPort.SendOutcome.BLOCKED_OFFLINE
            is com.zcode.android.data.session.CommandCoordinator.Outcome.Stale -> ConversationPort.SendOutcome.STALE
            // F-P19-A: only the sendText/sendGoal paths run the held-queue admission;
            // a ConfirmationRequired from any other command family surfaces as the
            // typed re-confirmation face anyway (never the generic refusal).
            is com.zcode.android.data.session.CommandCoordinator.Outcome.ConfirmationRequired -> ConversationPort.SendOutcome.CONFIRMATION_REQUIRED
            is com.zcode.android.data.session.CommandCoordinator.Outcome.Failed -> ConversationPort.SendOutcome.FAILED
            is com.zcode.android.data.session.CommandCoordinator.Outcome.UnknownKept -> ConversationPort.SendOutcome.UNKNOWN_KEPT
            // N-BD-3: MissingBaseRevision = the LOCAL projection gate (no wire sent).
            is com.zcode.android.data.session.CommandCoordinator.Outcome.MissingBaseRevision -> ConversationPort.SendOutcome.NOT_READY
        }

    override suspend fun answerInteraction(
        interactionId: String,
        optionId: String,
        freeText: String?,
        userInput: Boolean,
    ): ConversationPort.AnswerOutcome {
        val coordinator = hub.interactionCoordinatorOrNull() ?: return ConversationPort.AnswerOutcome.UNKNOWN_INTERACTION
        return mapAnswer(
            coordinator.submit(
                com.zcode.android.domain.ids.InteractionId(interactionId),
                optionId,
                freeText,
                if (userInput) com.zcode.android.data.session.InteractionCoordinator.AnswerKind.USER_INPUT
                else com.zcode.android.data.session.InteractionCoordinator.AnswerKind.PERMISSION,
            ),
        )
    }

    override fun observeOpenInteractions(): Flow<List<ConversationPort.InteractionSummary>> =
        kotlinx.coroutines.flow.channelFlow {
            val endpointId = vault.loadMetadata()?.endpointId
            if (endpointId == null) {
                kotlinx.coroutines.flow.flowOf(emptyList<com.zcode.android.domain.repo.InteractionRepository.InteractionRecord>()).collect {
                    send(emptyList())
                }
            } else {
                // K4: join the open interactions with the task projection so the card
                // can name the task (title by sessionId) instead of a session prefix.
                kotlinx.coroutines.flow.combine(
                    hub.interactionsStore().observeOpen(EndpointId(endpointId)),
                    hub.taskStore().observeAllTasks(EndpointId(endpointId)),
                ) { records, tasks -> interactionSummaries(records, tasks) }.collect { send(it) }
            }
        }

    override suspend fun fetchToolCallOutput(taskId: String, toolCallId: String): String? =
        try {
            val target = hub.workspaceTargetForTask(taskId)
            hub.phase9().toolCallOutput(taskId, toolCallId, target?.first, target?.second)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            hub.log.warn("port.toolOutput", "task=${taskId.take(12)} ${formatHubException(e)}")
            null
        }

    override suspend fun fetchQuotaEntitlement(): com.zcode.android.domain.model.UsageEntitlement? =
        try {
            hub.viewerTools().entitlement()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null // channel absence renders NOTHING (never a guessed 0%)
        }

    override suspend fun discardSharedContext(taskId: String, contextId: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.discardSharedContext(taskId, contextId))
    }

    override suspend fun fetchBackgroundWorkOutput(taskId: String, workId: String): Any? =
        try {
            val target = hub.workspaceTargetForTask(taskId)
            hub.phase9().backgroundBashOutput(taskId, workId, target?.first, target?.second)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            hub.log.warn("port.backgroundOutput", "task=${taskId.take(12)} ${formatHubException(e)}")
            null
        }

    override suspend fun fetchAttachmentPreview(
        taskId: String,
        ref: String,
        targetRowId: Long,
        targetEntityId: String?,
        attachmentIndex: Int,
    ): ByteArray? {
        // VC61-L2: the chip, the zoom viewer and external open share one per-reference
        // byte cache — a re-open must not re-stream the same object.
        val cacheKey = attachmentCacheKey(taskId, ref)
        attachmentBytes.get(cacheKey)?.let { return it }
        // VC61-L1: wait for the conversation anchor (the post-subscribe snapshot epoch)
        // so the first chip paint cannot race subscribeConversationV4 and fault
        // shareReadNotAuthorized — the exact field signature (the read went out ~0.84s
        // before the subscribe acked, was refused, and only the timeline re-key's
        // accidental recomposition retry recovered it).
        if (!awaitConversationAnchor(taskId)) return null
        return try {
            // G16 (vc51 Phase 4D): preview quality rides the conversation-scoped channel
            // (an 8× budget; the previewSource verdict gates the strategy and the shipped
            // host answers "chunked" for a mobile client). A refused leg degrades to the
            // §23.2 first-chunk thumbnail path (INV-11).
            //
            // F-VC59-A: the conversation-scoped channel REQUIRES the row's
            // `target` + `attachmentIndex` pair — without them Desktop 3.18.1 answers
            // `[{"expected":"object","code":"invalid_type","path":["target"]}]` and the
            // chip shows "couldn't load, retry" forever. Rows WITHOUT a wire entityId
            // (untargetable) fall back to the §23.2 first-chunk path.
            val target = hub.workspaceTargetForTask(taskId)
            val tools = hub.phase9()
            val targetable = targetEntityId?.trim()?.isNotEmpty() == true
            val bytes = if (targetable && tools.attachmentPreviewSourceKind(
                    taskId, ref, attachmentIndex = attachmentIndex,
                    targetRowId = targetRowId, targetEntityId = targetEntityId,
                    workspacePath = target?.first, workspaceIdentity = target?.second,
                ) == "chunked"
            ) {
                // VC61-L2: chips decode at ≤512px — 1 MiB covers the thumbnail budget.
                tools.attachmentPreviewQuality(
                    taskId, ref,
                    targetRowId = targetRowId, targetEntityId = targetEntityId!!, attachmentIndex = attachmentIndex,
                    workspacePath = target?.first, workspaceIdentity = target?.second,
                    maxBytes = 1 * 1024 * 1024,
                )
            } else {
                tools.attachmentPreview(
                    taskId, ref,
                    targetRowId = if (targetable) targetRowId else null,
                    targetEntityId = if (targetable) targetEntityId else null,
                    attachmentIndex = if (targetable) attachmentIndex else null,
                    workspacePath = target?.first, workspaceIdentity = target?.second,
                )
            }
            if (bytes != null && bytes.isNotEmpty()) attachmentBytes.put(cacheKey, null, bytes)
            bytes
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    /**
     * Phase 4C (C2): three INDEPENDENT legs — custom/plugin commands (`commands.list`),
     * skills (the reference catalog, session-scoped) and subagents (`subagents.list`,
     * provider-filtered like the desktop's useSubagents). One failing channel carries
     * its own error; the others still render.
     */
    /** Phase 4C (C7): the @-mention file search over the file channel. */
    override suspend fun searchWorkspaceFiles(taskId: String, query: String, refresh: Boolean): List<String> {
        val target = hub.workspaceTargetForTask(taskId) ?: return emptyList()
        return try {
            hub.viewerTools().searchWorkspaceFiles(target.first, target.second, query, refresh = refresh)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("port.fileSearch", formatHubException(e))
            emptyList()
        }
    }

    override suspend fun fetchSlashExtras(taskId: String): ConversationPort.SlashExtras {
        val target = hub.workspaceTargetForTask(taskId)
        val workspacePath = target?.first
        val workspaceIdentity = target?.second
        val tools = hub.viewerTools()
        val provider = runCatching { hub.sessionProjectionState(taskId).first().config?.provider }.getOrNull()
        val commands = runCatching { tools.slashUserCommands(workspacePath, workspaceIdentity) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrDefault(emptyList())
            .map { ConversationPort.SlashCommandView(it.name, it.description, it.inputHint, it.source) }
        val skills = runCatching { tools.skillCatalog(workspacePath, workspaceIdentity, taskId) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        val agents = runCatching { tools.subagents(workspacePath, workspaceIdentity, provider) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        skills.exceptionOrNull()?.let { hub.log.warn("port.slashSkills", formatHubException(it)) }
        agents.exceptionOrNull()?.let { hub.log.warn("port.slashAgents", formatHubException(it)) }
        return ConversationPort.SlashExtras(
            userCommands = commands,
            skills = skills.getOrNull()?.skills?.map { ConversationPort.SlashSkillView(it.name, it.description, it.scope) },
            skillsError = skills.exceptionOrNull()?.message,
            agents = agents.getOrNull()?.map { ConversationPort.SlashAgentView(it.name, it.description, it.scope) },
            agentsError = agents.exceptionOrNull()?.message,
            loading = false,
        )
    }

    override suspend fun answerUserInputQuestions(
        interactionId: String,
        answers: Map<String, List<String>>,
    ): ConversationPort.AnswerOutcome {
        val coordinator = hub.interactionCoordinatorOrNull() ?: return ConversationPort.AnswerOutcome.UNKNOWN_INTERACTION
        return mapAnswer(
            coordinator.submitElicitationAnswers(
                com.zcode.android.domain.ids.InteractionId(interactionId),
                answers,
            ),
        )
    }


    // A3.14 (Phase 5B): the decline/cancel arm of the elicitation answer.
    override suspend fun declineUserInput(interactionId: String, action: String): ConversationPort.AnswerOutcome {
        val coordinator = hub.interactionCoordinatorOrNull() ?: return ConversationPort.AnswerOutcome.UNKNOWN_INTERACTION
        return mapAnswer(coordinator.submitElicitationDecline(com.zcode.android.domain.ids.InteractionId(interactionId), action))
    }


    // ---------------------------------------------------------------- ADR-024 (Phase 5D): hooks trust

    override suspend fun respondHookReview(
        taskId: String,
        hook: com.zcode.android.domain.model.WorkspaceHookReview,
        reviewItemIds: List<String>,
    ): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.respondWorkspaceHookReview(taskId, hook, reviewItemIds))
    }

    override suspend fun toggleHookReviewItem(taskId: String, hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemId: String, enabled: Boolean): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.toggleWorkspaceHookReviewItem(taskId, hook, reviewItemId, enabled))
    }

    override suspend fun revokeHookTrust(taskId: String, hook: com.zcode.android.domain.model.WorkspaceHookReview, reviewItemIds: List<String>): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        return mapOutcome(coordinator.revokeWorkspaceHookTrust(taskId, hook, reviewItemIds))
    }

    override suspend fun grantHookTrust(hook: com.zcode.android.domain.model.WorkspaceHookReview, hookDeclarationDigest: String): Boolean =
        try {
            hub.activeTransport().grantWorkspaceHookTrust(hook.workspacePath, hook.workspaceIdentity, hook.bundleDigest, hookDeclarationDigest)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            hub.log.warn("port.hookGrant", "${e.javaClass.simpleName}: ${e.message?.take(120)}")
            false
        }

    override suspend fun answerFromInbox(interactionId: String, optionId: String, freeText: String?): ConversationPort.AnswerOutcome {
        val coordinator = hub.interactionCoordinatorOrNull() ?: return ConversationPort.AnswerOutcome.UNKNOWN_INTERACTION
        return mapAnswer(
            coordinator.submitFromStore(
                com.zcode.android.domain.ids.InteractionId(interactionId),
                optionId,
                freeText,
            ),
        )
    }

    private fun mapAnswer(outcome: com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome): ConversationPort.AnswerOutcome =
        when (outcome) {
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.Submitted -> ConversationPort.AnswerOutcome.SUBMITTED
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.RetryableKept -> ConversationPort.AnswerOutcome.RETRYABLE_KEPT
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.InertOption -> ConversationPort.AnswerOutcome.INERT_OPTION
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.RefineRequiresText -> ConversationPort.AnswerOutcome.REFINE_REQUIRES_TEXT
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.NotApprovable -> ConversationPort.AnswerOutcome.NOT_APPROVABLE
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.DuplicateNoOp -> ConversationPort.AnswerOutcome.DUPLICATE_NO_OP
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.AlreadyResolved -> ConversationPort.AnswerOutcome.ALREADY_RESOLVED
            is com.zcode.android.data.session.InteractionCoordinator.SubmitOutcome.UnknownInteraction -> ConversationPort.AnswerOutcome.UNKNOWN_INTERACTION
        }

    /**
     * §19.4 scroll-back: `rowsRange` (stateless, re-send-safe, ≤ 200 rows verified)
     * → page cache through the SAME epoch-guarded store apply path as live frames
     * (§15-S9 interplay: an epoch move rejects the page with zero mutation).
     */
    override suspend fun loadOlder(
        taskId: String,
        beforeRowId: Long,
    ): ConversationPort.LoadOlderResult {
        return try {
            if (hub.coordinatorOrNull() == null) {
                return ConversationPort.LoadOlderResult(0, hasMore = false, error = null, epochRejected = false)
            }
            val target = hub.workspaceTargetForTask(taskId)
            val page = hub.gateway().rowsRange(
                sessionId = taskId,
                beforeRowId = beforeRowId,
                limit = ConversationCacheBounds.PAGE_DEFAULT_ROWS,
                workspacePath = target?.first,
                workspaceIdentity = target?.second,
            )
            val result = conversationRepo.apply(
                ConversationStoreOp.PageFetched(
                    sessionId = com.zcode.android.domain.ids.SessionId(taskId),
                    logEpoch = page.atLogEpoch,
                    rows = page.rows,
                ),
            )
            when (result) {
                is com.zcode.android.domain.repo.StoreApplyResult.EpochRejected -> {
                    // FIELD (2026-09-30, vc16): epoch rejections were SILENT — the export
                    // could never distinguish "rejected" from "never fetched". Surface
                    // both epochs into the ring.
                    val storeEpoch = conversationRepo.currentEpoch(com.zcode.android.domain.ids.SessionId(taskId))
                    hub.log.warn(
                        "port.pageEpochRejected",
                        "session=$taskId storeEpoch=$storeEpoch pageEpoch=${page.atLogEpoch} rows=${page.rows.size}",
                    )
                    ConversationPort.LoadOlderResult(0, page.hasMore, error = null, epochRejected = true)
                }
                else -> {
                    // F-P36-A: the page apply bypasses the manager (the store op lands
                    // directly) — re-derive the paging plane from the store so the
                    // strip's hasMore/total reflect the post-page cache bound (the
                    // single-writer authority), not just the response's instant truth.
                    runCatching {
                        hub.coordinatorOrNull()?.manager(taskId)?.rederivePagingFromStore()
                    }.onFailure {
                        hub.log.warn("port.pageRederive", "${it.javaClass.simpleName}: ${it.message?.take(120)}")
                    }
                    ConversationPort.LoadOlderResult(page.rows.size, page.hasMore, error = null, epochRejected = false)
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val error = (e as? com.zcode.android.core.transport.TransportFailure)?.error
                ?: com.zcode.android.core.transport.ErrorMapping.timeout("rowsRange", 10_000)
            hub.log.warn("port.pageFault", "session=$taskId ${formatHubException(e)}")
            ConversationPort.LoadOlderResult(0, hasMore = true, error = error, epochRejected = false)
        }
    }

    // ---------------------------------------------------------------- Phase 9 (§43.2-9)

    /**
     * CAS currency snapshot for a session: (revision, logEpoch) — fileChanges and
     * the switch commands carry both (§10.1/§10.3). Null revision = projection not
     * ready → caller surfaces a typed not-ready failure (never a guessed base).
     */
    private suspend fun casCurrency(taskId: String): Pair<Long, String>? {
        val state = hub.sessionProjectionState(taskId).firstOrNull()
        val revision = state?.revision ?: return null
        val epoch = conversationRepo.currentEpoch(com.zcode.android.domain.ids.SessionId(taskId)) ?: return null
        return revision to epoch
    }

    override suspend fun fetchTurnFileChanges(
        taskId: String,
        rowId: Long,
        entityId: String,
    ): ConversationPort.TurnChangesResult {
        val currency = casCurrency(taskId)
            ?: return ConversationPort.TurnChangesResult(null, "conversation state not ready — open the task and retry")
        val (workspacePath, workspaceIdentity) = hub.workspaceTargetForTask(taskId) ?: (null to null)
        return try {
            val changes = hub.phase9().turnFileChanges(
                sessionId = taskId,
                targetRowId = rowId,
                targetEntityId = entityId,
                baseRevision = currency.first,
                baseLogEpoch = currency.second,
                workspacePath = workspacePath,
                workspaceIdentity = workspaceIdentity,
            )
            ConversationPort.TurnChangesResult(changes, null)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            hub.log.warn("port.fileChanges", "session=$taskId ${formatHubException(e)}")
            ConversationPort.TurnChangesResult(null, e.message ?: "file changes unavailable")
        }
    }

    override suspend fun switchModel(
        taskId: String,
        provider: String,
        model: String,
        thought: String,
    ): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val currency = casCurrency(taskId)
        val outcome = coordinator.switchModelConfig(taskId, provider, model, thought, currency?.first)
        return mapOutcome(outcome).also { r ->
            // FIELD (2026-10-04, vc33): "accepted" ≠ applied — the ack status (incl.
            // noop/stale reasons) is the diagnostic for "picked a model, nothing
            // changed" field reports; log it verbatim.
            val ackStatus = (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Accepted)?.ack?.status
                ?: (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Stale)?.ack?.status
                ?: (outcome as? com.zcode.android.data.session.CommandCoordinator.Outcome.Failed)?.ack?.status
            hub.log.info("port.switchModel", "session=$taskId model=$model outcome=$r ackStatus=$ackStatus")
            // §14.2 command-issuer overlay: reflect an ACCEPTED switch immediately;
            // the authoritative echo (patch/snapshot) replaces it (INV-1: echo wins).
            if (r == ConversationPort.SendOutcome.ACCEPTED &&
                ackStatus == "accepted"
            ) {
                hub.coordinatorOrNull()?.applyLocalConfigOverlay(taskId, provider, model, thought)
            }
        }
    }

    /** Phase 4C (A3.4): the effort switch — expectedRevision from the projection (echo-reconciled). */
    override suspend fun setThoughtLevel(taskId: String, thought: String): ConversationPort.SendOutcome {
        val target = hub.workspaceTargetForTask(taskId) ?: return ConversationPort.SendOutcome.FAILED
        return try {
            val revision = hub.sessionProjectionState(taskId).first().revision
            hub.viewerTools().setThoughtLevel(target.first, target.second, taskId, thought, revision)
            hub.coordinatorOrNull()?.applyLocalConfigOverlay(taskId, "", "", thought)
            ConversationPort.SendOutcome.ACCEPTED
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: com.zcode.android.core.transport.StaleRevisionFailure) {
            // N-BQ-1 (pass-0 Phase 6): the protocol plane's -32009 revision mismatch —
            // the typed stale verdict (previously collapsed to FAILED, which made the
            // enumerated SESSION_CHANGED branch dead code; three live receipts all
            // rendered the generic refusal). The honest try-again face.
            hub.log.warn("port.setThoughtLevel", "stale revision: ${e.error.developerDiagnostic.take(120)}")
            ConversationPort.SendOutcome.STALE
        } catch (e: Exception) {
            hub.log.warn("port.setThoughtLevel", formatHubException(e))
            ConversationPort.SendOutcome.FAILED
        }
    }

    override suspend fun switchMode(taskId: String, mode: String): ConversationPort.SendOutcome {
        val coordinator = hub.commandCoordinatorOrNull() ?: return ConversationPort.SendOutcome.FAILED
        val currency = casCurrency(taskId)
        return mapOutcome(coordinator.switchCollaborationMode(taskId, mode, currency?.first))
    }

    // ---- composer attachments (§23.2) — in-memory per-task overlay (Android-owned, §14.2)

    private val composerAttachments = MutableStateFlow<Map<String, List<ConversationPort.ComposerAttachment>>>(emptyMap())

    override fun observeComposerAttachments(taskId: String): Flow<List<ConversationPort.ComposerAttachment>> =
        kotlinx.coroutines.flow.flow {
            // N-BH-2: process death lost the in-memory chips but the READY refs ride
            // the draft row — restore them ONCE per process (a later explicit removal
            // writes a non-null entry, which never re-seeds).
            seedStagedFromDraft(taskId)
            composerAttachments.map { m -> m[taskId] ?: emptyList() }.collect { emit(it) }
        }

    /** N-BH-2: restore READY staged refs from the draft row (once per process). */
    private suspend fun seedStagedFromDraft(taskId: String) {
        if (composerAttachments.value[taskId] != null) return
        val scope = draftScope(taskId) ?: return
        val refs = runCatching { hub.draftRepository().observeStaged(scope).firstOrNull() }.getOrNull() ?: return
        for (r in refs) {
            upsertAttachment(
                taskId,
                ConversationPort.ComposerAttachment(r.uploadId, r.fileName, r.mime, r.bytes, "ready", 1f, r.ref),
            )
        }
        if (refs.isNotEmpty()) hub.log.info("port.stagedRestore", "task=$taskId refs=${refs.size}")
    }

    /** N-BH-2: mirror the READY staged refs into the draft row (the chips survive process death). */
    private suspend fun persistStagedRefs(taskId: String) {
        val scope = draftScope(taskId) ?: return
        val refs = composerAttachments.value[taskId].orEmpty()
            .filter { it.state == "ready" && it.ref != null }
            .map { com.zcode.android.domain.repo.DraftRepository.StagedAttachment(it.uploadId, it.fileName, it.mime, it.bytes, it.ref!!) }
        runCatching { hub.draftRepository().saveStaged(scope, refs, System.currentTimeMillis()) }
            .onFailure { hub.log.warn("port.stagedPersist", "task=$taskId ${it.javaClass.simpleName}") }
    }

    /**
     * F-P31-A (pass-0 Phase 7): the user's chip Remove is FINAL. An upload job that
     * outlives the remove (the composer-scope coroutine or the retry launch) used to
     * re-add the removed chip via its per-chunk progress upsert — then the transaction's
     * failure/commit upsert re-added it again (✗ FAILED under a banner, or worse the
     * pass-32 silent ✓ READY when the server keeps accepting post-abort chunks). Every
     * upsert is guarded on this set; removeUpload arms it BEFORE the abort/filter.
     */
    private val userRemovedUploads = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private fun upsertAttachment(taskId: String, att: ConversationPort.ComposerAttachment) {
        // F-P31-A: a user-removed chip NEVER resurrects (the desktop's remove is final).
        if (att.uploadId in userRemovedUploads) return
        val current = composerAttachments.value[taskId] ?: emptyList()
        composerAttachments.value = composerAttachments.value +
            (taskId to (current.filterNot { it.uploadId == att.uploadId } + att))
    }

    override suspend fun uploadAttachment(
        taskId: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
        uploadId: String,
        onProgress: (sent: Int, total: Int) -> Unit,
    ): ConversationPort.UploadResult {
        if (bytes.size > com.zcode.android.core.protocol.v4.AttachmentLimits.MAX_BYTES) {
            return ConversationPort.UploadResult.TooLarge
        }
        // F-P31-A: a fresh upload/retry with this id re-arms the chip (the same uploadId
        // re-enters the transaction on the one-tap Retry — only the explicit Remove arms
        // the finality guard). FIRST, before any upsert path.
        userRemovedUploads.remove(uploadId)
        // §17.6 parity (FIELD 2026-10-04, vc33: an upload started inside a reconnect
        // window hung on a dead socket and "didn't go through at all"): the offline
        // gate runs BEFORE the transaction, so the user gets an instant honest chip
        // + notice instead of a silent hang.
        if (hub.phase.value != ConnectionPhase.CONNECTED) {
            upsertAttachment(
                taskId,
                ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "failed", 0f, null, bytes),
            )
            return ConversationPort.UploadResult.BlockedOffline
        }
        val tools = hub.phase9()
        val (workspacePath, workspaceIdentity) = hub.workspaceTargetForTask(taskId) ?: (null to null)
        upsertAttachment(
            taskId,
            ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "uploading", 0f, null, bytes),
        )
        // §23.2: checksum over the WHOLE payload (wire grammar sha256:<64 hex>).
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val checksum = "sha256:" + digest.joinToString("") { "%02x".format(it) }
        val totalChunks = if (bytes.isEmpty()) 0 else (bytes.size + com.zcode.android.core.protocol.v4.AttachmentLimits.CHUNK_MAX_BYTES - 1) /
            com.zcode.android.core.protocol.v4.AttachmentLimits.CHUNK_MAX_BYTES
        return try {
            when (val begin = tools.attachmentBegin(uploadId, taskId, fileName, mime, bytes.size.toLong(), checksum, workspacePath, workspaceIdentity)) {
                is com.zcode.android.core.protocol.v4.V4Attachment.BeginResult.Committed -> {
                    upsertAttachment(taskId, ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "ready", 1f, begin.ref))
                    persistStagedRefs(taskId)
                    ConversationPort.UploadResult.Committed(begin.ref, bytes.size.toLong())
                }
                is com.zcode.android.core.protocol.v4.V4Attachment.BeginResult.Staging -> {
                    var index = begin.nextChunkIndex
                    var offset: Long = index * com.zcode.android.core.protocol.v4.AttachmentLimits.CHUNK_MAX_BYTES.toLong()
                    while (offset < bytes.size) {
                        val end = minOf(offset + com.zcode.android.core.protocol.v4.AttachmentLimits.CHUNK_MAX_BYTES, bytes.size.toLong()).toInt()
                        tools.attachmentChunk(uploadId, taskId, index, bytes.copyOfRange(offset.toInt(), end), workspacePath, workspaceIdentity)
                        index += 1
                        offset = index * com.zcode.android.core.protocol.v4.AttachmentLimits.CHUNK_MAX_BYTES.toLong()
                        onProgress(index, totalChunks)
                        upsertAttachment(
                            taskId,
                            ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "uploading", index.toFloat() / totalChunks, null),
                        )
                    }
                    val ref = tools.attachmentCommit(uploadId, taskId, workspacePath, workspaceIdentity)
                    upsertAttachment(taskId, ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "ready", 1f, ref))
                    persistStagedRefs(taskId)
                    ConversationPort.UploadResult.Committed(ref, bytes.size.toLong())
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { tools.attachmentAbort(uploadId, taskId, workspacePath, workspaceIdentity) }
            throw e
        } catch (e: com.zcode.android.data.session.Phase9Tools.AttachmentRejectedException) {
            upsertAttachment(taskId, ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "failed", 0f, null))
            ConversationPort.UploadResult.Failed(e.message)
        } catch (e: Exception) {
            if (hub.phase.value != ConnectionPhase.CONNECTED) {
                upsertAttachment(taskId, ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "failed", 0f, null))
                return ConversationPort.UploadResult.BlockedOffline
            }
            hub.log.warn("port.upload", "task=$taskId ${formatHubException(e)}")
            runCatching { tools.attachmentAbort(uploadId, taskId, workspacePath, workspaceIdentity) }
            upsertAttachment(taskId, ConversationPort.ComposerAttachment(uploadId, fileName, mime, bytes.size.toLong(), "failed", 0f, null, bytes))
            ConversationPort.UploadResult.Failed(e.message)
        }
    }

    /** One-tap retry of a FAILED upload (payload retained on the failed chip, INV-5
     *  bounded); re-enters the same transaction path with the SAME uploadId. */
    override suspend fun retryUpload(taskId: String, uploadId: String): ConversationPort.UploadResult {
        val att = composerAttachments.value[taskId]?.firstOrNull { it.uploadId == uploadId }
            ?: return ConversationPort.UploadResult.Failed("attachment not found")
        val payload = att.payload ?: return ConversationPort.UploadResult.Failed("attachment payload gone — re-attach the file")
        // Remove the failed entry first (the transaction re-adds uploading/ready).
        composerAttachments.value = (composerAttachments.value[taskId] ?: emptyList())
            .filterNot { it.uploadId == uploadId }
            .let { composerAttachments.value + (taskId to it) }
        return uploadAttachment(taskId, att.fileName, att.mime, payload, uploadId) { _, _ -> }
    }

    override suspend fun removeUpload(uploadId: String) {
        // F-P31-A: arm the finality guard FIRST — any in-flight transaction completion
        // racing this remove (progress/commit/failure upsert) is already dead.
        userRemovedUploads.add(uploadId)
        // Find the owning task + abort the transaction if it was live.
        val entry = composerAttachments.value.entries.firstOrNull { e -> e.value.any { it.uploadId == uploadId } }
        val att = entry?.value?.firstOrNull { it.uploadId == uploadId }
        if (entry != null && att != null && att.state == "uploading") {
            val target = hub.workspaceTargetForTask(entry.key)
            runCatching { hub.phase9().attachmentAbort(uploadId, entry.key, target?.first, target?.second) }
        }
        if (entry != null) {
            composerAttachments.value = composerAttachments.value +
                (entry.key to entry.value.filterNot { it.uploadId == uploadId })
            // N-BH-2: an explicit chip removal must not come back from the draft row.
            persistStagedRefs(entry.key)
        }
    }

    /** Clear a task's ready attachments after a successful send (consumed refs). */
    fun clearComposerAttachments(taskId: String) {
        composerAttachments.value = composerAttachments.value - taskId
    }

    override suspend fun fetchAttachment(
        taskId: String,
        ref: String,
        targetRowId: Long?,
        targetEntityId: String?,
        attachmentIndex: Int?,
    ): ConversationPort.AttachmentFetchResult {
        val safeRef = ref.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val out = java.io.File(attachmentCacheDir, "$taskId-$safeRef.bin")
        // VC61-L2: the viewer/external path shares the chip's byte cache — on a hit the
        // cached object is materialized to the file with NO wire round-trip (the field
        // log streamed the same ~1 MB object twice per ref).
        val cacheKey = attachmentCacheKey(taskId, ref)
        attachmentBytes.getWithMediaType(cacheKey)?.let { cached ->
            out.writeBytes(cached.data)
            return ConversationPort.AttachmentFetchResult(out, cached.mediaType, cached.data.size.toLong(), null)
        }
        // VC61-L1: the viewer has the identical subscribe race as the chip.
        if (!awaitConversationAnchor(taskId)) {
            return ConversationPort.AttachmentFetchResult(null, null, 0, "attachment unavailable")
        }
        val (workspacePath, workspaceIdentity) = hub.workspaceTargetForTask(taskId) ?: (null to null)
        // VC61-L2: the sink used to APPEND onto a pre-existing file (no truncate at
        // entry) — a second fetch of the same attachment doubled the file and corrupted
        // the image. Start clean every fetch.
        out.delete()
        return try {
            val (mediaType, totalBytes) = hub.phase9().attachmentReadAll(
                sessionId = taskId,
                ref = ref,
                targetRowId = targetRowId,
                targetEntityId = targetEntityId,
                attachmentIndex = attachmentIndex,
                sink = { chunk ->
                    if (!out.exists()) out.writeBytes(chunk) else out.appendBytes(chunk)
                },
                workspacePath = workspacePath,
                workspaceIdentity = workspaceIdentity,
            )
            val result = ConversationPort.AttachmentFetchResult(out, mediaType, totalBytes, null)
            // VC61-L2: share the fetched object with the chip/preview path.
            runCatching {
                val data = out.readBytes()
                if (data.isNotEmpty()) attachmentBytes.put(cacheKey, mediaType, data)
            }
            result
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            hub.log.warn("port.attachmentFetch", "task=$taskId ${e.javaClass.simpleName}: ${e.message?.take(120)}")
            out.delete()
            ConversationPort.AttachmentFetchResult(null, null, 0, e.message ?: "attachment unavailable")
        }
    }

    private companion object {
        /** VC61-L2: the shared in-memory attachment budget (~4 × 4 MiB objects). */
        const val ATTACHMENT_CACHE_MAX_BYTES = 16 * 1024 * 1024
    }
}

/**
 * K4 + L3 (Phase 3B): the inbox projection. Title = the task whose id equals the
 * interaction's sessionId (the phone's task ids ARE the session-level ids — the same value
 * the card navigates with), blank titles count as unresolved; the preview rides through
 * from the record (derived once at the store boundary).
 */
internal fun interactionSummaries(
    records: List<com.zcode.android.domain.repo.InteractionRepository.InteractionRecord>,
    tasks: List<com.zcode.android.domain.model.Task>,
): List<ConversationPort.InteractionSummary> {
    val titles = HashMap<String, String>(tasks.size)
    for (t in tasks) {
        val title = t.title.trim()
        if (title.isNotEmpty()) titles.putIfAbsent(t.taskId, title)
    }
    return records.map {
        ConversationPort.InteractionSummary(
            interactionId = it.interactionId.raw,
            sessionId = it.sessionId?.raw,
            kind = it.kind.name,
            lifecycle = it.lifecycle.name,
            toolName = it.toolName,
            createdAtMs = it.createdAtMs,
            taskTitle = it.sessionId?.raw?.let(titles::get),
            preview = it.preview,
        )
    }
}
