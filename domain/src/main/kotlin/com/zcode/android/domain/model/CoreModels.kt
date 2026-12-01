package com.zcode.android.domain.model

import com.zcode.android.domain.ids.EndpointId
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import kotlinx.serialization.json.JsonObject

/**
 * Core §16 domain models: Endpoint, Workspace, Task, Session. Every model is an
 * immutable data class; optional fields stay nullable; status enums are tolerant
 * (unknown cases preserved as `UNKNOWN(raw)` — INV-8, §16 "status enum tolerant").
 */

enum class EndpointKind { RELAY_ZAI, DIRECT_SERVER }

/** §16 Endpoint — descriptor-level view; credential material never lives here (§11.3). */
data class Endpoint(
    val endpointId: EndpointId,
    val kind: EndpointKind,
    val displayName: String,
    val wsUrl: String,
    val pairedAtMs: Long,
    val deviceSid: String? = null,
    val deviceMid: String? = null,
    val desktopAppVersion: String? = null,
    /** Ordered failover candidates (LAN → tailnet → tunnel), §11.3. */
    val candidates: List<String> = emptyList(),
    /** Display-only workspace metadata from pairing (never identity, INV-12/16). */
    val workspacePath: String? = null,
    val workspaceIdentity: String? = null,
    val lastHealthyAtMs: Long? = null,
)

/** §16 Workspace — identity = (endpointId, workspaceIdentityKey), never a path. */
data class Workspace(
    val endpointId: EndpointId,
    val identityKey: WorkspaceIdentityKey,
    val displayLabel: String,
    val kind: WorkspaceKind,
    /** Display-only (INV-16). */
    val path: String? = null,
    val remoteSessionId: String? = null,
) {
    enum class WorkspaceKind { LOCAL, REMOTE, CONVERSATION }
}

/** §7.8-verified session status set + tolerant unknown (INV-8). */
enum class TaskStatus(val wire: String) {
    IDLE("idle"),
    RUNNING("running"),
    WAITING("waiting"),
    PAUSED("paused"),
    COMPLETED("completed"),
    ERROR("error"),
    UNKNOWN("");

    companion object {
        /** Tolerant parse: unknown wire values → UNKNOWN (raw preserved by caller). */
        fun fromWire(value: String?): TaskStatus =
            entries.firstOrNull { it.wire == value } ?: UNKNOWN
    }
}

/** §16 Task — projection; Android never authoritative (INV-1). */
data class Task(
    val taskId: String,
    val title: String,
    val status: TaskStatus,
    val workspace: WorkspaceIdentityKey,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val mode: String? = null,
    val model: String? = null,
    val archivedAtMs: Long? = null,
    val summary: TaskSummary? = null,
    val pinned: Boolean = false,
    /** Raw status string when status == UNKNOWN (INV-8 raw retention). */
    val rawStatus: String? = null,
    /** Display-only workspace label from the task plane (INV-12: never an identity). */
    val workspaceLabel: String? = null,
    /**
     * A3.8 (Phase 5A): the desktop's unread marker — the bootstrap task row's
     * `unreadAt` (windowHostController task row schema) and the `setTaskUnread`
     * echo. Null = read. The phone never derives unread locally (INV-1).
     */
    val unreadAt: Long? = null,
    /**
     * N-BD-5 (vc52 Phase 13): the bootstrap row's optional `provider` — the
     * task list's per-task model/provider badge (the desktop's per-task chip).
     * Null = the desktop declared none (no badge — INV-1).
     */
    val provider: String? = null,
) {
    /** Per-turn/summary file change rollup (TurnFileChangeSummary semantics, §22). */
    data class TaskSummary(val additions: Long, val deletions: Long, val files: Long)

    /** Archived tasks sort after live ones (§7.8 listTasks semantics). */
    val isArchived: Boolean get() = archivedAtMs != null

    /** A3.8: unread is a wire fact (`unreadAt` set), never a local guess. */
    val isUnread: Boolean get() = unreadAt != null
}

/** Protocol-level session info (§16 Session — strict-schema port vocabulary). */
data class Session(
    val sessionId: String,
    val workspace: WorkspaceIdentityKey,
    val status: TaskStatus,
    val mode: String?,
    val title: String?,
    val model: String? = null,
    val thoughtLevel: String? = null,
    val createdAtMs: Long? = null,
    val updatedAtMs: Long? = null,
)

/**
 * ModelOption / ModeOption (§16) — picker vocabulary; availability is
 * capability/snapshot-declared, never client-guessed (§42 INV-6).
 */
data class ModelOption(
    val id: String,
    val label: String,
    val available: Boolean = true,
    /** D4: the desktop picker's `badgeLabel` — a wire-fed display tag, never synthesized. */
    val badge: String? = null,
    /**
     * F-VC56-C: supported reasoning/thinking levels from Desktop 3.18.1's
     * `model-selection.getView` (`config.optionSpecs.reasoningLevel.values`). Empty when
     * the host did not report per-model levels (callers fall back to session-projected levels).
     */
    val reasoningLevels: List<String> = emptyList(),
)
data class ModeOption(val id: String, val label: String, val available: Boolean = true)

/**
 * NotificationRecord (§16) — broker-side dedupe/identity record. The broker itself is
 * Phase 8; the record model and its persistence contract belong to the §16 table.
 */
data class NotificationRecord(
    val notificationKey: String,
    val taskId: String?,
    val kind: Kind,
    val createdAtMs: Long,
    val seenAtMs: Long? = null,
    val interactionId: String? = null,
) {
    enum class Kind {
        APPROVAL_NEEDED, USER_INPUT_NEEDED, TASK_FINISHED, TASK_FAILED, CONNECTION_LOST,
        /** G64 (vc52 Phase 11): a remote computer-use task blocked on macOS permissions. */
        CUA_PERMISSION;

        /**
         * F-33-E (vc52 Phase 7): the ONE attention-kind predicate — badge/inbox live
         * on the Room open-lifecycle set; every BROKER-plane surface (widget count,
         * deep-link target, re-post, seeding diff) shares THIS constant instead of
         * copy-pasted `kind == APPROVAL || kind == USER_INPUT` logic.
         */
        val isAttention: Boolean get() = this == APPROVAL_NEEDED || this == USER_INPUT_NEEDED
    }
}

/**
 * StreamingBuffer (§16) — per-row accumulated text, IN-MEMORY ONLY, never persisted
 * (§14.2 "Streaming deltas … never persisted"). Replaced wholesale per delta apply.
 */
data class StreamingBuffer(val rowId: Long, val text: String, val lastSeq: Long)

/**
 * Diff (§16) — reviewable file-change rollup; binary entries are non-renderable
 * placeholders (§22). Hunks live in the Phase 9 renderer's parser, not the cache.
 */
data class Diff(
    val patchHash: String,
    val files: List<FileChange>,
    val writeCount: Int? = null,
    val toolNames: List<String> = emptyList(),
) {
    data class FileChange(
        val path: String,
        val additions: Long,
        val deletions: Long,
        val binary: Boolean = false,
    )
}

/** FileRef (§16) — ephemeral per-view reference; nothing persists (§17.3). */
data class FileRef(val workspace: WorkspaceIdentityKey, val path: String, val sizeBytes: Long? = null, val mime: String? = null)

/** Attachment metadata (§16) — payloads live in cacheDir, LRU 128 MiB / TTL 7 d (§17.3). */
data class Attachment(
    val attachmentId: String,
    val mime: String,
    val sizeBytes: Long,
    val direction: Direction,
    val chunkCursor: Long? = null,
    val localUri: String? = null,
) {
    enum class Direction { UPLOAD, DOWNLOAD }
}

/** GitState (§16) — per-view summary from the git channel; nothing persists. */
data class GitState(val branch: String?, val statusSummary: String, val logHead: String? = null)

/**
 * ETag validator for task snapshots (§7.8 `getTaskSnapshotWithEtag`): cache validation
 * only, never an identity (§9.13). `raw` retains the header value verbatim.
 */
data class SnapshotEtag(val raw: String)

/**
 * App preferences (§17.2 DataStore-proto store; §27 user-visible controls). Defaults
 * are the §24.1/§27 privacy defaults: minimal lock-screen content, screenshots of
 * sensitive surfaces protected, cache on (UX cost warning ships with the toggle).
 * Schema is additive-first (§32.3): new fields optional, never renumbered.
 */
data class AppPreferences(
    /** §24.2 lock-screen visibility: minimal = category-only text (default). */
    val notificationContentLevel: NotificationContentLevel = NotificationContentLevel.MINIMAL,
    /** §27 recents screenshot protection (FLAG_SECURE toggle). */
    val screenshotProtection: Boolean = true,
    /** §27 conversation cache on/off (off = re-fetch always; UX cost warned). */
    val conversationCacheEnabled: Boolean = true,
    /** §25.3 auto-reconnect probe: the ONLY periodic work (≥15 min, network-constrained). */
    val autoReconnectProbe: Boolean = false,
    /** §21 view-only terminal opt-in — default OFF (terminal = critical sensitivity, §13.3). */
    val terminalOptIn: Boolean = false,
    /** ADR-022 gate 3: the credential-confirmed terminal INPUT opt-in — default OFF,
     * flipped ON only behind the device-credential confirm (the arm, layer 4, is
     * per-attach and never persisted). */
    val terminalInputOptIn: Boolean = false,
    /** §11.6 selected (active) endpoint — null = the paired relay endpoint (Phase 10). */
    val selectedEndpointId: String? = null,
    /** §24.5 Live-connection FGS auto-timeout in minutes (0 = no timeout). FIELD
     *  (vc35 user feedback): the fixed 30-minute window stranded users who stepped
     *  away — approvals stopped arriving mid-work. Customizable, default 30. */
    val liveConnectionTimeoutMinutes: Int = 30,
    /** F-VC58-E: keep connection alive in background via LiveConnectionService — default ON
     *  so switching to a messaging app and returning stays instant without a 15–20s reconnect. */
    val liveConnectionEnabled: Boolean = true,
    // ---- Phase 4F (H1.4-phase1): the first phone preferences (the desktop's
    // settings.appearance / notification groups; the phone followed the system only) ----
    /** themeMode: LIGHT | DARK | SYSTEM (default = the pre-Phase-4F behavior). */
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** Per-category toggles (the channel-level switches; null = unset → channel default ON). */
    val notifyApprovals: Boolean = true,
    val notifyTaskOutcomes: Boolean = true,
    val notifyConnection: Boolean = true,
    /**
     * G63 (vc52 Phase 13): the notification-sound mute (the desktop's per-notification
     * "Notification sound" toggle). Default ON — an upgrade must never silently lose
     * its sound. OFF routes the task-status family to the silent twin channel
     * ([com.zcode.android.core.notifications.NotificationChannels.TASK_STATUS_SILENT]);
     * approvals/questions are never muted by it.
     */
    val notifySound: Boolean = true,
    // ---- G43-P24 (vc52 Phase 13): the update plane ----
    /**
     * The user-skipped release ("Skip this version"): the banner/notification
     * prompt suppresses for EXACTLY this versionCode; a newer release (or a
     * cleared marker) prompts again. Null = nothing skipped.
     */
    val skippedUpdateVersionCode: Long? = null,
    /** The What's-new record (written at the install handoff; shown once). */
    val whatsNewVersionCode: Long? = null,
    val whatsNewVersionName: String? = null,
    val whatsNewNotes: String? = null,
    /** true = the sheet was consumed (or never owed); false = show it once. */
    val whatsNewShown: Boolean = true,
    /** H1.5 (Phase 6B): the skippable post-pairing pass ran once (never re-shown). */
    val onboardingDone: Boolean = false,
    /** G4/AC6 (vc51): the default interaction behavior (settings.zcodeInteractionBehavior) —
     *  "queue" | "guide"; null = follow the desktop (no local default). Seeds the composer's
     *  follow-up steering while the session's wire followupMode is unset. */
    val interactionBehavior: String? = null,
    /** G36 (vc51): the presentation mode (lib/interfaceMode.ts "office" | "coding") —
     *  office gates the timeline's tool-detail rendering to summaries/results;
     *  coding (default) shows commands/output/changes. NOT a port of the desktop
     *  store — a phone-side persisted setting with the same vocabulary. */
    val interfaceMode: InterfaceMode = InterfaceMode.CODING,
    /** G41 (vc51): the workspace management plane over the RECEIVED workspaces —
     *  display order (key list; unlisted keys keep wire order), local display
     *  aliases (rename-class), and the selected workspace (null = All). The
     *  desktop's Projects manager (add/open/remote) stays desktop-side (the
     *  companion receives; it does not open folders). */
    val workspaceOrder: List<String> = emptyList(),
    val workspaceAliases: Map<String, String> = emptyMap(),
    /** F-VC58-B: per-workspace color swatch wire names (`TaskGroupColor.wire`), persisted locally. */
    val workspaceColors: Map<String, String> = emptyMap(),
    val selectedWorkspaceKey: String? = null,
    /** G37 (vc51): the in-app locale (SYSTEM = follow the device; zh-CN resources ship). */
    val appLocale: AppLocale = AppLocale.SYSTEM,
    /** G38 (vc51): the in-app text-scale multiplier (0.85/1.0/1.15; sp already tracks the OS scale). */
    val fontScale: Float = 1.0f,
    /** G39 (vc51): the task aging policy over the archive verb (0 = off, the manual-only default). */
    val taskAutoArchiveDays: Int = 0,
    /** G68 (vc52 Phase 12): opt-in view-state/diagnostic self-reporting — default OFF. */
    val mobileSelfReport: Boolean = false,
) {
    enum class NotificationContentLevel { MINIMAL, CONTENT }

    enum class ThemeMode { LIGHT, DARK, SYSTEM, ZAI_LIGHT, ZAI_DARK }

    /** G37: the in-app locale (SYSTEM = the device's; zh-CN ships in values-zh-rCN). */
    enum class AppLocale {
        SYSTEM, EN, ZH_RCN;

        /** The java.util.Locale tag for the context wrap (null = system default). */
        val javaTag: String? get() = when (this) {
            EN -> "en"
            ZH_RCN -> "zh-CN"
            SYSTEM -> null
        }

        companion object {
            fun fromWire(value: String?): AppLocale = when (value) {
                "EN" -> EN
                "ZH_RCN" -> ZH_RCN
                else -> SYSTEM
            }
        }
    }

    /** interfaceMode.ts: office | coding; the legacy "general"/"concise" map to office. */
    enum class InterfaceMode { OFFICE, CODING;

        /** The desktop wire spelling (interfaceMode.ts) — what the phone STORES (F-36-C). */
        val wire: String get() = name.lowercase()

        companion object {
            /**
             * F-36-C (vc52 Phase 7): CASE-INSENSITIVE + legacy-tolerant. The pre-fix
             * writer stored the enum NAME ("OFFICE") and this mapper matched only the
             * lowercase wire spellings, so "OFFICE" fell through to CODING forever —
             * the shipped G36 feature was unreachable on device. Reading
             * case-insensitively rescues every existing install's stored value; the
             * writer now stores [wire] (the desktop spelling) so new values are
             * byte-identical to the wire.
             */
            fun fromWire(value: String?): InterfaceMode = when (value?.lowercase()) {
                "office", "general", "concise" -> OFFICE
                "coding" -> CODING
                else -> CODING
            }
        }
    }
}

/** Workspace list entry as delivered by bootstrap / workspace-list-response (§9.5, Q9). */
data class WorkspaceListEntry(
    val workspaceKey: String,
    val workspacePath: String?,
    val label: String?,
    val raw: JsonObject? = null,
)


/**
 * A workspace offered by the paired desktop (bootstrap `workspaces[]`). Display
 * metadata only — identity is `key` (§7.11: workspaceIdentity?.trim() ||
 * workspacePath; INV-12: never a bare path where an identity exists).
 */
data class WorkspaceOption(
    val key: String,
    val label: String,
    val path: String?,
    /**
     * G69 (vc52 Phase 13): the bootstrap workspace row's `kind` (Local / Remote /
     * Conversation — the desktop's task-home badge); null = the desktop declared
     * none (no badge — INV-1, never a guess).
     */
    val kind: String? = null,
    /**
     * F-VC56-A/B: Desktop 3.18.1 `project.readTree` project id (when backed by a
     * desktop project). Threaded into `sendConversationCommandV4` on `createSession`
     * so new tasks attach to that project instead of landing unclassified.
     */
    val projectId: String? = null,
)
