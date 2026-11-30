package com.zcode.android.app.connect

import kotlinx.serialization.json.JsonObject

/**
 * Tolerant decoder for the relay control-plane task/workspace payloads
 * (§9.5 Q9-verified shape; production fields confirmed by the sanitized live
 * corpus `fixtures/relay/live-subscribe-16.fixture.json`).
 *
 * Tolerance rules (INV-8): unknown fields are ignored, missing optional fields
 * fall back to safe defaults, and BOTH observed shapes decode:
 *  - production bootstrap-response tasks: {taskId, title, displayStatus, createdAt,
 *    updatedAt, workspacePath, workspaceLabel, workspaceKind, provider?, unreadAt?}
 *  - MockZCode/test tasks: {id, title, status} (simplified test shape)
 * A malformed task entry is DROPPED (never crashes, never fabricates a task) and
 * counted — a task list that cannot be parsed is empty + reported, not invented.
 */
object BootstrapParser {

    data class ParsedWorkspace(
        val identityKey: String,
        val label: String,
        val path: String?,
        val kind: String?,
        /** F-VC56-A/B: Desktop 3.18.1 `project.readTree` project id (null for legacy/non-project tabs). */
        val projectId: String? = null,
    )

    data class ParsedTask(
        val taskId: String,
        val title: String,
        val statusWire: String?,
        val workspaceIdentityKey: String,
        val workspaceLabel: String?,
        val workspacePath: String?,
        val createdAtMs: Long,
        val updatedAtMs: Long,
        /** Raw desktop-reported workspace identity ("" when absent — diagnostics). */
        val workspaceIdentityRaw: String = "",
        /** A3.8: the row's `pinned` / `unreadAt` (windowHostController task row schema). */
        val pinned: Boolean = false,
        val unreadAtMs: Long? = null,
        /**
         * N-BD-5 (vc52 Phase 13): the row's optional `provider` (the production
         * task-row shape documents it) — the task list's model/provider badge.
         * Null = the desktop declared none (no badge — INV-1, never a guess).
         */
        val provider: String? = null,
    )

    data class Result(
        val workspaces: List<ParsedWorkspace>,
        val tasks: List<ParsedTask>,
        val droppedEntries: Int,
        val desktopAppVersion: String?,
    )

    /**
     * @param payload the FULL control-plane payload envelope ({zcode_type, result});
     * the `result` object is located tolerantly (payload.result / payload itself).
     */
    fun parseBootstrap(payload: JsonObject?): Result {
        val result = payload?.get("result") as? JsonObject ?: payload ?: JsonObject(emptyMap())
        return parse(result)
    }

    /** workspace-list-response result: {workspaces[], tasks?, activeWorkspaceKey?}. */
    fun parseWorkspaceList(payload: JsonObject?): Result {
        val result = payload?.get("result") as? JsonObject ?: payload ?: JsonObject(emptyMap())
        return parse(result)
    }

    private fun parse(result: JsonObject): Result {
        var dropped = 0
        val workspaces = ArrayList<ParsedWorkspace>()
        (result["workspaces"] as? kotlinx.serialization.json.JsonArray)?.forEach { entry ->
            val obj = entry as? JsonObject
            if (obj == null) {
                dropped++
                return@forEach
            }
            val path = obj.str("workspacePath")
            val identity = obj.strOrNull("workspaceIdentity")
            val key = identity?.trim()?.takeIf { it.isNotEmpty() } ?: path
            if (key.isNullOrBlank()) {
                dropped++
                return@forEach
            }
            workspaces.add(
                ParsedWorkspace(
                    identityKey = key,
                    label = humanizeWorkspaceLabel(obj.strOrNull("label"), path, key),
                    path = path,
                    kind = obj.strOrNull("kind"),
                    projectId = obj.strOrNull("projectId"),
                ),
            )
        }
        val tasks = ArrayList<ParsedTask>()
        (result["tasks"] as? kotlinx.serialization.json.JsonArray)?.forEach { entry ->
            val obj = entry as? JsonObject
            if (obj == null) {
                dropped++
                return@forEach
            }
            val id = obj.strOrNull("taskId") ?: obj.strOrNull("id")
            if (id.isNullOrBlank()) {
                dropped++
                return@forEach
            }
            val path = obj.strOrNull("workspacePath")
            val identity = obj.strOrNull("workspaceIdentity")
            val key = identity?.trim()?.takeIf { it.isNotEmpty() } ?: path ?: ""
            tasks.add(
                ParsedTask(
                    taskId = id,
                    title = obj.strOrNull("title")?.takeIf { it.isNotBlank() } ?: id,
                    statusWire = obj.strOrNull("displayStatus") ?: obj.strOrNull("status"),
                    workspaceIdentityKey = key,
                    workspaceLabel = obj.strOrNull("workspaceLabel"),
                    workspacePath = path,
                    createdAtMs = obj.longOrZero("createdAt"),
                    updatedAtMs = obj.longOrZero("updatedAt"),
                    workspaceIdentityRaw = identity ?: "",
                    pinned = (obj["pinned"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                    unreadAtMs = obj.longOrNull("unreadAt"),
                    provider = obj.strOrNull("provider"),
                ),
            )
        }
        return Result(
            workspaces = workspaces,
            tasks = tasks,
            droppedEntries = dropped,
            desktopAppVersion = result.strOrNull("desktopAppVersion"),
        )
    }

    /**
     * F-VC56-A: decode Desktop 3.18.1 `project.readTree` (`{ projects: [...], tasks: [...] }`,
     * `chunk-TCPD6WAE.js` Qr/Gd shapes). Desktop 3.18.1 removed `tasks[]` from `bootstrap-response`
     * completely; projects (with human names like "PokemonFAN" for UUID scratch dirs) and all
     * active tasks live here.
     */
    fun parseProjectTree(payload: JsonObject?): Result {
        val result = payload ?: JsonObject(emptyMap())
        var dropped = 0
        val workspaces = ArrayList<ParsedWorkspace>()
        val projectNameById = HashMap<String, String>()
        val projectNameByRoot = HashMap<String, String>()

        val rawProjects = (result["projects"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.filter { (it["deleted"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() != true }
            ?.sortedWith(compareBy<JsonObject> { it.longOrNull("position") ?: Long.MAX_VALUE }.thenBy { it.strOrNull("id") ?: "" })
            .orEmpty()

        for (proj in rawProjects) {
            val id = proj.strOrNull("id")
            val name = proj.strOrNull("name")
            val hostId = proj.strOrNull("hostId") ?: "local"
            val roots = (proj["roots"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { it as? JsonObject }
                .orEmpty()
            val primaryRoot = roots
                .firstOrNull { (it["isPrimary"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() == true }
                ?.strOrNull("rootPath")
                ?: roots.firstOrNull()?.strOrNull("rootPath")
            if (id != null && name != null) projectNameById[id] = name
            for (r in roots) {
                val rp = r.strOrNull("rootPath")
                if (rp != null && name != null) projectNameByRoot[rp] = name
            }
            if (primaryRoot.isNullOrBlank()) continue
            workspaces.add(
                ParsedWorkspace(
                    identityKey = primaryRoot,
                    label = name ?: humanizeWorkspaceLabel(null, primaryRoot, primaryRoot),
                    path = primaryRoot,
                    kind = if (hostId == "local") "local" else "remote",
                    projectId = id,
                ),
            )
        }

        val tasks = ArrayList<ParsedTask>()
        (result["tasks"] as? kotlinx.serialization.json.JsonArray)?.forEach { entry ->
            val obj = entry as? JsonObject
            if (obj == null) {
                dropped++
                return@forEach
            }
            if ((obj["deleted"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() == true) {
                return@forEach
            }
            if ((obj["archived"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() == true) {
                return@forEach
            }
            val id = obj.strOrNull("taskId") ?: obj.strOrNull("id")
            if (id.isNullOrBlank()) {
                dropped++
                return@forEach
            }
            val path = obj.strOrNull("workspacePath")
            val identity = obj.strOrNull("workspaceIdentity")
            val key = identity?.trim()?.takeIf { it.isNotEmpty() } ?: path ?: ""
            if (key.isBlank()) {
                dropped++
                return@forEach
            }
            val projectId = obj.strOrNull("projectId")
            val resolvedLabel = projectId?.let { projectNameById[it] }
                ?: path?.let { projectNameByRoot[it] }
                ?: humanizeWorkspaceLabel(obj.strOrNull("workspaceLabel"), path, key)
            tasks.add(
                ParsedTask(
                    taskId = id,
                    title = obj.strOrNull("title")?.takeIf { it.isNotBlank() } ?: id,
                    statusWire = obj.strOrNull("displayStatus") ?: obj.strOrNull("status"),
                    workspaceIdentityKey = key,
                    workspaceLabel = resolvedLabel,
                    workspacePath = path,
                    createdAtMs = obj.longOrZero("createdAt"),
                    updatedAtMs = obj.longOrZero("updatedAt"),
                    workspaceIdentityRaw = identity ?: "",
                    pinned = (obj["pinned"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
                    unreadAtMs = obj.longOrNull("unreadAt"),
                    provider = obj.strOrNull("provider"),
                ),
            )
        }

        return Result(
            workspaces = workspaces,
            tasks = tasks,
            droppedEntries = dropped,
            desktopAppVersion = null,
        )
    }

    /**
     * F-VC56-A: merge Desktop 3.18.1 `project.readTree` with `bootstrap-response`.
     * Project names and `projectId`s override bootstrap's raw basename labels (so a
     * scratch-dir project like `/Users/.../.zcode/workspace/55fce75f-...` shows its
     * real name `PokemonFAN`); extra open bootstrap tabs not backed by a project are
     * preserved with humanized labels.
     */
    fun mergeBootstrapAndProjectTree(bootstrap: Result, projectTree: Result): Result {
        val mergedWorkspaces = LinkedHashMap<String, ParsedWorkspace>()
        // Project tree first (authoritative project order, human names, projectIds).
        for (ws in projectTree.workspaces) {
            mergedWorkspaces[ws.identityKey] = ws
        }
        for (ws in bootstrap.workspaces) {
            val existing = mergedWorkspaces[ws.identityKey]
                ?: ws.path?.let { p -> mergedWorkspaces.values.firstOrNull { it.path == p } }
            if (existing == null) {
                mergedWorkspaces[ws.identityKey] = ws
            } else if (existing.kind == null && ws.kind != null) {
                mergedWorkspaces[existing.identityKey] = existing.copy(kind = ws.kind)
            }
        }
        val labelByKey = mergedWorkspaces.values.associate { it.identityKey to it.label }
        val labelByPath = mergedWorkspaces.values.mapNotNull { ws -> ws.path?.let { it to ws.label } }.toMap()
        val chosenTasks = if (projectTree.tasks.isNotEmpty()) projectTree.tasks else bootstrap.tasks
        val enrichedTasks = chosenTasks.map { t ->
            val label = labelByKey[t.workspaceIdentityKey]
                ?: t.workspacePath?.let { labelByPath[it] }
                ?: t.workspaceLabel
            if (label != null && label != t.workspaceLabel) t.copy(workspaceLabel = label) else t
        }
        return Result(
            workspaces = mergedWorkspaces.values.toList(),
            tasks = enrichedTasks,
            droppedEntries = bootstrap.droppedEntries + projectTree.droppedEntries,
            desktopAppVersion = bootstrap.desktopAppVersion ?: projectTree.desktopAppVersion,
        )
    }

    private val UUID_SEGMENT_RE = Regex("^(?:draft-)?[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /**
     * F-VC56-A: replace ugly raw UUID directory names under `.zcode/workspace/<uuid>`
     * (or `draft-<uuid>`) with a readable fallback label when no desktop project name
     * is available yet. Normal directory names pass through untouched.
     */
    internal fun humanizeWorkspaceLabel(rawLabel: String?, path: String?, key: String): String {
        val candidate = rawLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: path?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotEmpty() }
            ?: key
        val inZcodeWorkspace = (path ?: key).replace('\\', '/').contains("/.zcode/workspace/")
        if (UUID_SEGMENT_RE.matches(candidate) || (inZcodeWorkspace && candidate.startsWith("draft-"))) {
            return if (candidate.startsWith("draft-")) "Quick chat" else "Scratch workspace"
        }
        return candidate
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

    private fun JsonObject.strOrNull(key: String): String? = str(key)?.takeIf { it.isNotBlank() }

    private fun JsonObject.longOrZero(key: String): Long = longOrNull(key) ?: 0L

    private fun JsonObject.longOrNull(key: String): Long? = runCatching {
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content?.toDouble()?.toLong()
    }.getOrNull()
}
