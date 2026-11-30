package com.zcode.android.data.session

import com.zcode.android.core.protocol.bytes.RpcSerialization.RpcValue
import com.zcode.android.core.transport.AppTransport
import com.zcode.android.core.transport.ErrorMapping
import com.zcode.android.core.transport.TransportFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * L6.3+J4 + H1.1 (gaps-and-polish Phase 4D): the task lifecycle + search plane on
 * the `zcode-task` service channel (the shipped 3.14.5 facade: deleteTask/renameTask/
 * archiveTask/unarchiveTask/listArchivedTasks at bundle offsets ~436469–447279 — the
 * SAME object literal as the verified `listTasks`; and `listTaskList({kind,
 * workspaceScopes, sortBy, search?, limit?})` → {items(with searchSnippet), total,
 * hasMore}, zcodeTaskListTypes.ts). All calls take the workspace-target form.
 */
class TaskServiceClient(private val transport: AppTransport) {

    private suspend fun taskCall(method: String, params: JsonObject): JsonObject {
        val raw = transport.channelCall(
            "zcode-task", method,
            RpcValue.Arr(listOf(RpcValue.Obj(params))),
            30_000,
        )
        return (raw as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("zcode-task.$method result not an object"))
    }

    private fun target(workspacePath: String, workspaceIdentity: String?): JsonObject = buildJsonObject {
        put("workspacePath", JsonPrimitive(workspacePath))
        workspaceIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
    }

    /** Desktop confirmDialog.taskDelete*: "records cannot be recovered" — a typed confirm precedes this. */
    suspend fun deleteTask(workspacePath: String, workspaceIdentity: String?, taskId: String): JsonObject =
        taskCall("deleteTask", buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
        })

    suspend fun renameTask(workspacePath: String, workspaceIdentity: String?, taskId: String, title: String): JsonObject =
        taskCall("renameTask", buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
            put("title", JsonPrimitive(title))
        })

    /** archived=false is the unarchive path (desktop archiveTask/unarchiveTask are one flag). */
    suspend fun archiveTask(workspacePath: String, workspaceIdentity: String?, taskId: String, archived: Boolean): JsonObject =
        taskCall(if (archived) "archiveTask" else "unarchiveTask", buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
        })

    suspend fun listArchivedTasks(workspacePath: String, workspaceIdentity: String?): List<JsonObject> =
        taskListCall("listArchivedTasks", target(workspacePath, workspaceIdentity))

    /** Array-shaped task-list words (`listTaskMetas(...).map(Be)` on the host). */
    private suspend fun taskListCall(method: String, params: JsonObject): List<JsonObject> {
        val raw = transport.channelCall("zcode-task", method, RpcValue.Arr(listOf(RpcValue.Obj(params))), 30_000)
        val arr = (raw as? RpcValue.Arr)?.items
            ?: ((raw as? RpcValue.Obj)?.json as? JsonObject)?.get("tasks") as? kotlinx.serialization.json.JsonArray
            ?: throw TransportFailure(ErrorMapping.protocolFault("$method result not an array"))
        return arr.mapNotNull { (it as? RpcValue.Obj)?.json as? JsonObject ?: it as? JsonObject }
    }

    // ---------------------------------------------------------------- Phase 5A (A3.8–A3.10)

    /**
     * `setTaskPinned {workspacePath, workspaceIdentity?, taskId, pinned}` (host/index.js
     * ≈446555: persists the meta flag and emits task_pinned / task_unpinned). The echo
     * (the updated meta) is returned; the phone re-reads the projection anyway.
     */
    suspend fun setTaskPinned(workspacePath: String, workspaceIdentity: String?, taskId: String, pinned: Boolean): JsonObject =
        taskCall("setTaskPinned", buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
            put("pinned", JsonPrimitive(pinned))
        })

    /**
     * `setTaskUnread {…, taskId, unread, expectedUnreadAt?}` (≈446695): unread=true stamps
     * `unreadAt = now`; unread=false clears it (with the CAS-style `expectedUnreadAt` the
     * desktop's mark-read path sends so a newer unread marker is never clobbered).
     */
    suspend fun setTaskUnread(
        workspacePath: String,
        workspaceIdentity: String?,
        taskId: String,
        unread: Boolean,
        expectedUnreadAt: Long? = null,
    ): JsonObject = taskCall("setTaskUnread", buildJsonObject {
        target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
        put("taskId", JsonPrimitive(taskId))
        put("unread", JsonPrimitive(unread))
        if (!unread && expectedUnreadAt != null) put("expectedUnreadAt", JsonPrimitive(expectedUnreadAt))
    })

    /**
     * `resumeTask {taskId, workspacePath, workspaceIdentity?, model?, thoughtLevel?}`
     * (≈434126): re-opens a completed/idle task's session (the desktop's "continue"
     * for finished tasks). Model/thought omitted → the host resolves them itself.
     */
    suspend fun resumeTask(workspacePath: String, workspaceIdentity: String?, taskId: String): JsonObject =
        taskCall("resumeTask", buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
        })

    suspend fun listTasks(workspacePath: String, workspaceIdentity: String?): List<JsonObject> =
        taskListCall("listTasks", target(workspacePath, workspaceIdentity))

    suspend fun listPinnedTasks(workspacePath: String, workspaceIdentity: String?): List<JsonObject> =
        taskListCall("listPinnedTasks", target(workspacePath, workspaceIdentity))

    /** `deleteArchivedTask {…, taskId}` — the archived viewer's permanent delete. */
    suspend fun deleteArchivedTask(workspacePath: String, workspaceIdentity: String?, taskId: String): JsonObject =
        taskCall("deleteArchivedTask", buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
        })

    // ---- custom groups (host/chunk-IKTGKLU2.js task_groups): title + closed color set

    private fun scopes(workspacePath: String, workspaceIdentity: String?): kotlinx.serialization.json.JsonArray =
        kotlinx.serialization.json.JsonArray(listOf(target(workspacePath, workspaceIdentity)))

    /** `createTaskGroup {title?, color?, workspaceScopes}` → `{id, title, color, createdAt, updatedAt}`. */
    suspend fun createTaskGroup(workspacePath: String, workspaceIdentity: String?, title: String, color: String): JsonObject =
        taskCall("createTaskGroup", buildJsonObject {
            put("title", JsonPrimitive(title))
            put("color", JsonPrimitive(color))
            put("workspaceScopes", scopes(workspacePath, workspaceIdentity))
        })

    suspend fun renameTaskGroup(workspacePath: String, workspaceIdentity: String?, groupId: String, title: String): JsonObject =
        taskCall("renameTaskGroup", buildJsonObject {
            put("groupId", JsonPrimitive(groupId))
            put("title", JsonPrimitive(title))
            put("workspaceScopes", scopes(workspacePath, workspaceIdentity))
        })

    suspend fun updateTaskGroupColor(workspacePath: String, workspaceIdentity: String?, groupId: String, color: String): JsonObject =
        taskCall("updateTaskGroupColor", buildJsonObject {
            put("groupId", JsonPrimitive(groupId))
            put("color", JsonPrimitive(color))
            put("workspaceScopes", scopes(workspacePath, workspaceIdentity))
        })

    /** `deleteTaskGroup {groupId, workspaceScopes}` → Promise<void>; members fall back to top level. */
    suspend fun deleteTaskGroup(workspacePath: String, workspaceIdentity: String?, groupId: String) {
        transport.channelCall(
            "zcode-task", "deleteTaskGroup",
            RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
                put("groupId", JsonPrimitive(groupId))
                put("workspaceScopes", scopes(workspacePath, workspaceIdentity))
            }))),
            30_000,
        )
    }

    /** `listGroupedTaskViewStructure {workspaceScopes}` → `{nodes:[{type:"group",group,tasks}|{type:"task",task}]}`. */
    suspend fun listGroupedTaskViewStructure(workspacePath: String, workspaceIdentity: String?): JsonObject =
        taskCall("listGroupedTaskViewStructure", buildJsonObject {
            put("workspaceScopes", scopes(workspacePath, workspaceIdentity))
        })

    /**
     * `applyGroupedTaskViewOrder {workspaceScopes, topLevelNodes:[{type:"group",groupId}|
     * {type:"task", task:{workspacePath, workspaceIdentity?, taskId}}], groups:[{groupId,
     * taskRefs:[taskRef…]}]}` — the ONE write that moves tasks between groups; the host
     * refuses pinned/archived/deleted members ("Grouped task order 包含不可见 task").
     */
    suspend fun applyGroupedTaskViewOrder(
        workspacePath: String,
        workspaceIdentity: String?,
        topLevel: List<GroupedOrderNode>,
        groups: Map<String, List<String>>,
    ): JsonObject {
        fun ref(taskId: String) = buildJsonObject {
            target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
            put("taskId", JsonPrimitive(taskId))
        }
        return taskCall("applyGroupedTaskViewOrder", buildJsonObject {
            put("workspaceScopes", scopes(workspacePath, workspaceIdentity))
            put("topLevelNodes", kotlinx.serialization.json.JsonArray(topLevel.map { node ->
                when (node) {
                    is GroupedOrderNode.Group -> buildJsonObject { put("type", JsonPrimitive("group")); put("groupId", JsonPrimitive(node.groupId)) }
                    is GroupedOrderNode.Task -> buildJsonObject { put("type", JsonPrimitive("task")); put("task", ref(node.taskId)) }
                }
            }))
            put("groups", kotlinx.serialization.json.JsonArray(groups.map { (groupId, taskIds) ->
                buildJsonObject {
                    put("groupId", JsonPrimitive(groupId))
                    put("taskRefs", kotlinx.serialization.json.JsonArray(taskIds.map(::ref)))
                }
            }))
        })
    }

    sealed class GroupedOrderNode {
        data class Group(val groupId: String) : GroupedOrderNode()
        data class Task(val taskId: String) : GroupedOrderNode()
    }

    // ---------------------------------------------------------------- G102 (desktop 3.18.1): the task-groups channel

    /**
     * The custom-group plane on its dedicated channel. Desktop 3.18.1 REMOVED the
     * legacy `zcode-task` group verbs (zero byte-hits — Part AO.L G102) and moved
     * the plane to `task-groups` (chunk-TCPD6WAE.js `createTaskGroupService`):
     * read() / save({id?,title?,color?}) / ungroup(groupId) / move({node,
     * sourceGroupId, groupId, anchor?}) / admit({tasks,placement?}) + `state:task-
     * groups` broadcasts. save UNIFIES create+rename+recolor (absent fields keep
     * the stored value); move REPLACES the legacy read-modify-write
     * applyGroupedTaskViewOrder (the desktop validates the source group itself:
     * task-group.stale-source).
     *
     * The task REF is a STRICT schema (`qr`): {hostId, workspacePath,
     * workspaceIdentity?, taskId} — hostId = remoteHostIdFromWorkspaceIdentity
     * (chunk-7SAPNXNZ `bW`: a `remote:scheme:…:path`-shaped identity carries its
     * host prefix) ?? "local". The phone companions talk to the paired desktop's
     * LOCAL workspaces (no remote prefix) — "local".
     */

    data class TaskGroupsGroup(val id: String, val title: String, val color: String?, val createdAt: Long?, val updatedAt: Long?)
    data class TaskGroupsMember(val groupId: String, val workspaceKey: String, val taskId: String, val sortOrder: Long?)
    data class TaskGroupsOrderNode(val type: String, val key: String, val sortOrder: Long?)

    /** The `read()` projection: {groups:[…], members:[…], order:[…]} (all required). */
    data class TaskGroupsSnapshot(
        val groups: List<TaskGroupsGroup>,
        val members: List<TaskGroupsMember>,
        val order: List<TaskGroupsOrderNode>,
    )

    private suspend fun taskGroupsCall(method: String, arg: RpcValue): RpcValue =
        transport.channelCall("task-groups", method, arg, 30_000)

    /** `read()` — the whole group plane (no args). */
    suspend fun taskGroupsRead(): TaskGroupsSnapshot {
        val obj = (taskGroupsCall("read", RpcValue.Arr(emptyList())) as? RpcValue.Obj)?.json as? JsonObject
            ?: throw TransportFailure(ErrorMapping.protocolFault("task-groups.read result not an object"))
        fun str(o: JsonObject, key: String): String? = (o[key] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
        fun num(o: JsonObject, key: String): Long? = (o[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()
        val groups = (obj["groups"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { g ->
            (g as? JsonObject)?.let { o ->
                str(o, "id")?.let { TaskGroupsGroup(it, str(o, "title") ?: "", str(o, "color"), num(o, "createdAt"), num(o, "updatedAt")) }
            }
        } ?: emptyList()
        val members = (obj["members"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { m ->
            (m as? JsonObject)?.let { o ->
                val gid = str(o, "groupId") ?: return@mapNotNull null
                val wk = str(o, "workspaceKey") ?: return@mapNotNull null
                val tid = str(o, "taskId") ?: return@mapNotNull null
                TaskGroupsMember(gid, wk, tid, num(o, "sortOrder"))
            }
        } ?: emptyList()
        val order = (obj["order"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { n ->
            (n as? JsonObject)?.let { o ->
                val type = str(o, "type") ?: return@mapNotNull null
                val key = str(o, "key") ?: return@mapNotNull null
                TaskGroupsOrderNode(type, key, num(o, "sortOrder"))
            }
        } ?: emptyList()
        return TaskGroupsSnapshot(groups, members, order)
    }

    /**
     * `save({id?, title?, color?})` — create (no id) / rename / recolor in ONE word;
     * absent fields keep the stored value (the desktop's save semantics). Returns
     * the saved group object (null on a non-object ack).
     */
    suspend fun taskGroupsSave(id: String?, title: String?, color: String?): JsonObject? {
        val body = buildJsonObject {
            id?.let { put("id", JsonPrimitive(it)) }
            title?.let { put("title", JsonPrimitive(it)) }
            color?.let { put("color", JsonPrimitive(it)) }
        }
        return (taskGroupsCall("save", RpcValue.Arr(listOf(RpcValue.Obj(body)))) as? RpcValue.Obj)?.json as? JsonObject
    }

    /** `ungroup(groupId)` — the desktop's delete: members fall back to top level. */
    suspend fun taskGroupsUngroup(groupId: String) {
        taskGroupsCall("ungroup", RpcValue.Arr(listOf(RpcValue.Str(groupId))))
    }

    /**
     * The task-groups task REF (`qr`, strict): {hostId, workspacePath,
     * workspaceIdentity?, taskId}. hostId = the remote-identity prefix (the
     * `remote:scheme:…:path` shape) or "local" — the desktop's own derivation
     * (chunk-7SAPNXNZ remoteHostIdFromWorkspaceIdentity); a mismatch faults
     * task-group.host-identity-mismatch.
     */
    fun taskGroupRef(workspacePath: String, workspaceIdentity: String?, taskId: String): JsonObject = buildJsonObject {
        put("hostId", JsonPrimitive(hostIdForWorkspaceIdentity(workspaceIdentity)))
        put("workspacePath", JsonPrimitive(workspacePath))
        workspaceIdentity?.let { put("workspaceIdentity", JsonPrimitive(it)) }
        put("taskId", JsonPrimitive(taskId))
    }

    /** `move({node, sourceGroupId, groupId, anchor?})` — the ONE move write. */
    suspend fun taskGroupsMove(task: JsonObject, sourceGroupId: String?, groupId: String?): JsonObject? {
        val body = buildJsonObject {
            put("node", buildJsonObject { put("type", JsonPrimitive("task")); put("task", task) })
            if (sourceGroupId == null) put("sourceGroupId", kotlinx.serialization.json.JsonNull) else put("sourceGroupId", JsonPrimitive(sourceGroupId))
            if (groupId == null) put("groupId", kotlinx.serialization.json.JsonNull) else put("groupId", JsonPrimitive(groupId))
        }
        return (taskGroupsCall("move", RpcValue.Arr(listOf(RpcValue.Obj(body)))) as? RpcValue.Obj)?.json as? JsonObject
    }

    private fun hostIdForWorkspaceIdentity(workspaceIdentity: String?): String {
        val id = workspaceIdentity ?: return "local"
        // A `remote:scheme:…:<workspacePath>` identity carries its host as the
        // prefix before the LAST ":<path>" separator (the desktop's bW/Kc pair;
        // ssh's third segment separator is ":/" so the path always starts "/").
        if (!id.startsWith("remote:")) return "local"
        val sep = id.lastIndexOf(":/")
        return if (sep > "remote:".length) id.substring(0, sep) else "local"
    }

    // ---------------------------------------------------------------- Phase 5C (A3.15): assistant feedback (snapshot plane)

    /**
     * `setAssistantMessageFeedback {…, taskId, turnIndex, feedback}` (host/index.js
     * ≈440502): mutates the task SNAPSHOT's assistant message at `turnIndex`
     * (`messages.filter(role=="assistant")[turnIndex].feedback = feedback`) and returns
     * the updated snapshot — the persisted half of the row Like/Dislike (the v4 command
     * `setAssistantFeedback` is the conversation-plane half, Phase 4A). `feedback` is
     * "like" | "dislike" | null (clear).
     */
    suspend fun setAssistantMessageFeedback(
        workspacePath: String,
        workspaceIdentity: String?,
        taskId: String,
        turnIndex: Int,
        feedback: String?,
    ): JsonObject = taskCall("setAssistantMessageFeedback", buildJsonObject {
        target(workspacePath, workspaceIdentity).forEach { (k, v) -> put(k, v) }
        put("taskId", JsonPrimitive(taskId))
        put("turnIndex", JsonPrimitive(turnIndex))
        if (feedback == null) put("feedback", kotlinx.serialization.json.JsonNull) else put("feedback", JsonPrimitive(feedback))
    })

    // ---- off-peak pause / continue (the `off-peak-task` channel; A3.10 erratum)

    /**
     * A3.10 as shipped: `pauseTask` / `continueTask` are methods of the host's
     * `OffPeakTaskService` (host/index.js ≈1204961: `pauseTask(t){repo.setPaused(t,true)}`
     * / `continueTask(t){repo.setPaused(t,false) … batchStatus(ticket)}`), served on the
     * `off-peak-task` channel the phone already reads with `list`. They take the off-peak
     * task id as the bare positional arg (ProxyChannel array-wrapped). They are NOT
     * `zcode-task` words — the finding's attribution is recorded as an erratum.
     */
    suspend fun offPeakPause(offPeakTaskId: String): JsonObject? = offPeakCall("pauseTask", offPeakTaskId)

    suspend fun offPeakContinue(offPeakTaskId: String): JsonObject? = offPeakCall("continueTask", offPeakTaskId)

    /** L6.2 (Phase 6B): `cancelTask(t)` — terminal `cancelled`; a running task is stopped. */
    suspend fun offPeakCancel(offPeakTaskId: String): JsonObject? = offPeakCall("cancelTask", offPeakTaskId)

    // ---- G29 (vc51 Phase 4C): the off-peak AUTHORING verbs (create/update/delete on
    // the same channel; the desktop's OffPeakTaskService words).

    /**
     * `createTask {title, prompt, workspacePath?}` — the desktop's create result is the
     * `{ok:true, task}` | `{ok:false, failureStage, errorCategory, errorCode}` union
     * (asar $_/U9); null = the wire refused (the port degrades to the failed copy).
     */
    suspend fun offPeakCreate(title: String, prompt: String, workspacePath: String?): JsonObject? =
        transport.channelCall("off-peak-task", "createTask", RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject {
            put("title", JsonPrimitive(title))
            put("prompt", JsonPrimitive(prompt))
            workspacePath?.let { put("workspacePath", JsonPrimitive(it)) }
        }))), 30_000).let { (it as? RpcValue.Obj)?.json as? JsonObject }

    /** `deleteTask(t)` — removes the row (history rows offer it). */
    suspend fun offPeakDelete(offPeakTaskId: String): JsonObject? = offPeakCall("deleteTask", offPeakTaskId)

    // ---- H1.6 (Phase 6B): the `feedback` channel — create + list (ticketed issue reporting)

    /**
     * The host's feedback service IS reachable for the phone (registered in the same
     * local collection as the hooks service, no scoping stub — bundle-pinned
     * host/index.js ≈1376102). `create` posts {title?, description, type
     * bug|feature|performance|usage, severity, module, source, locale, contact?};
     * the HOST adds its device-mid + auth and POSTs /feedback/ticket (the phone
     * holds no credentials). severity/module carry the desktop lightweight-form
     * defaults ("P2-中"/"其它" — wire literals, zh by protocol convention).
     */
    suspend fun feedbackCreate(
        type: String,
        description: String,
        contact: String?,
        title: String?,
        locale: String,
    ): JsonObject? = transport.channelCall(
        "feedback",
        "create",
        // F-VC56-D: Desktop's feedback channel is a ProxyChannel (St.fromService),
        // so promise call args MUST be array-wrapped (a bare Obj arrived as undefined).
        RpcValue.Arr(
            listOf(
                RpcValue.Obj(
                    buildJsonObject {
                        title?.takeIf { it.isNotBlank() }?.let { put("title", JsonPrimitive(it)) }
                        put("description", JsonPrimitive(description))
                        put("type", JsonPrimitive(type))
                        put("severity", JsonPrimitive("P2-中"))
                        put("module", JsonPrimitive("其它"))
                        put("source", JsonPrimitive("android-app"))
                        put("locale", JsonPrimitive(locale))
                        contact?.takeIf { it.isNotBlank() }?.let { put("contact", JsonPrimitive(it)) }
                    },
                ),
            ),
        ),
        30_000,
    ).let { (it as? RpcValue.Obj)?.json as? JsonObject }

    suspend fun feedbackList(): JsonObject? = transport.channelCall(
        "feedback",
        "list",
        RpcValue.Arr(listOf(RpcValue.Obj(buildJsonObject { }))),
        30_000,
    ).let { (it as? RpcValue.Obj)?.json as? JsonObject }

    private suspend fun offPeakCall(method: String, offPeakTaskId: String): JsonObject? {
        val raw = transport.channelCall("off-peak-task", method, RpcValue.Arr(listOf(RpcValue.Str(offPeakTaskId))), 30_000)
        return (raw as? RpcValue.Obj)?.json as? JsonObject
    }

    data class SearchResult(val items: List<Hit>, val total: Int, val hasMore: Boolean)

    data class Hit(val taskId: String, val title: String, val snippets: List<String>)

    /** H1.1: the desktop's full-text task search (searchable_text/snippets on the index). */
    suspend fun searchTasks(workspacePath: String, workspaceIdentity: String?, query: String, limit: Int = 20): SearchResult =
        searchTasksAcross(listOf(workspacePath to workspaceIdentity), query, limit)

    /** F-VC56-A: full-text task search across ALL known desktop workspaces (multi-project parity). */
    suspend fun searchTasksAcross(
        workspaceScopes: List<Pair<String, String?>>,
        query: String,
        limit: Int = 20,
    ): SearchResult {
        val uniqueScopes = workspaceScopes
            .filter { it.first.isNotBlank() }
            .distinctBy { (wp, wi) -> wi?.trim()?.takeIf { it.isNotEmpty() } ?: wp }
        if (uniqueScopes.isEmpty()) return SearchResult(emptyList(), 0, false)
        val params = buildJsonObject {
            put("kind", JsonPrimitive("active"))
            put(
                "workspaceScopes",
                kotlinx.serialization.json.JsonArray(uniqueScopes.map { (wp, wi) -> target(wp, wi) }),
            )
            put("sortBy", JsonPrimitive("updated"))
            put("search", JsonPrimitive(query))
            put("limit", JsonPrimitive(limit))
        }
        val obj = taskCall("listTaskList", params)
        val items = (obj["items"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { o ->
                val taskId = (o["taskId"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                Hit(
                    taskId = taskId,
                    title = (o["title"] as? JsonPrimitive)?.content ?: "",
                    snippets = (o["searchSnippets"] as? kotlinx.serialization.json.JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: (o["searchSnippet"] as? JsonPrimitive)?.content?.let { listOf(it) }
                        ?: emptyList(),
                )
            }
            ?: emptyList()
        return SearchResult(
            items = items,
            total = (obj["total"] as? JsonPrimitive)?.content?.toIntOrNull() ?: items.size,
            hasMore = (obj["hasMore"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
        )
    }
}


/**
 * G102: build the screen's [GroupedTaskNode] list from a task-groups `read()`
 * snapshot — the desktop's own `children()` semantics (repository chunk-TCPD6WAE
 * ue.children): the saved order drives the layout (group nodes for existing
 * groups; task nodes for tasks NOT currently in any group), members slot under
 * their group in sortOrder, and un-ordered groups/members append at the end.
 */
fun groupedNodesFromTaskGroups(read: TaskServiceClient.TaskGroupsSnapshot): List<com.zcode.android.domain.model.GroupedTaskNode> {
    val groupsById = read.groups.associateBy { it.id }
    val memberGroupIds = read.members.map { it.groupId }.toSet()
    val emitted = LinkedHashMap<String, com.zcode.android.domain.model.GroupedTaskNode>()
    fun groupNode(groupId: String): com.zcode.android.domain.model.GroupedTaskNode.Group? {
        val g = groupsById[groupId] ?: return null
        val info = com.zcode.android.domain.model.TaskGroupInfo(
            id = g.id,
            title = g.title.ifBlank { "New Group" },
            color = com.zcode.android.domain.model.TaskGroupColor.fromWire(g.color),
            createdAtMs = g.createdAt ?: 0,
            updatedAtMs = g.updatedAt ?: 0,
        )
        return com.zcode.android.domain.model.GroupedTaskNode.Group(
            info,
            read.members.filter { it.groupId == groupId }
                .sortedWith(compareBy(nullsLast()) { it.sortOrder })
                .map { it.taskId },
        )
    }
    // The saved order first: loose task nodes, then group nodes (existing only).
    read.order.forEach { node ->
        when (node.type) {
            "task" -> {
                // task order keys are JSON.stringify([workspaceKey, taskId]) (Q()).
                val taskId = runCatching {
                    val arr = Json.parseToJsonElement(node.key) as? kotlinx.serialization.json.JsonArray
                    (arr?.lastOrNull() as? kotlinx.serialization.json.JsonPrimitive)?.content
                }.getOrNull()
                val memberSomewhere = read.members.any { it.taskId == taskId }
                if (!taskId.isNullOrBlank() && !memberSomewhere && taskId !in emitted.keys) {
                    emitted[taskId] = com.zcode.android.domain.model.GroupedTaskNode.Single(taskId)
                }
            }
            "group" -> {
                if (node.key in groupsById && node.key !in emitted.keys) {
                    groupNode(node.key)?.let { emitted[node.key] = it }
                }
            }
        }
    }
    // Appends: groups never ordered (the desktop's `!a.has(d.id)` tail).
    read.groups.forEach { g ->
        if (g.id !in emitted.keys) groupNode(g.id)?.let { emitted[g.id] = it }
    }
    return emitted.values.toList()
}

