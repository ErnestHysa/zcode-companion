package com.zcode.android.data.store

import androidx.datastore.core.DataStore
import com.zcode.android.data.StorageCorruption
import com.zcode.android.data.proto.AppPreferencesProto
import com.zcode.android.data.proto.EndpointDescriptorProto
import com.zcode.android.data.proto.EndpointStoreProto
import com.zcode.android.domain.ids.EndpointId
import com.zcode.android.domain.model.AppPreferences
import com.zcode.android.domain.model.Endpoint
import com.zcode.android.domain.model.EndpointKind
import com.zcode.android.domain.repo.EndpointRepository
import com.zcode.android.domain.repo.PreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * DataStore-proto endpoint registry + preference store (§4.6/§17.2). Additive-first
 * mapping (§32.3): absent optional fields fall back to domain defaults; enum values
 * unknown to this build fail closed to the documented default (never guessed).
 */
class EndpointRepositoryImpl(private val dataStore: DataStore<EndpointStoreProto>) : EndpointRepository {

    override fun observeEndpoints(): Flow<List<Endpoint>> =
        dataStore.data.map { it.endpointsList.map { p -> p.toDomain() } }

    override suspend fun endpoints(): List<Endpoint> = dataStore.data.first().endpointsList.map { it.toDomain() }

    override suspend fun save(endpoint: Endpoint) {
        dataStore.updateData { store ->
            val others = store.endpointsList.filter { it.endpointId != endpoint.endpointId.raw }
            store.toBuilder()
                .clearEndpoints()
                .addAllEndpoints(others)
                .addEndpoints(endpoint.toProto())
                .setSchemaVersion(SCHEMA_VERSION)
                .build()
        }
    }

    override suspend fun delete(endpointId: EndpointId) {
        dataStore.updateData { store ->
            store.toBuilder()
                .clearEndpoints()
                .addAllEndpoints(store.endpointsList.filter { it.endpointId != endpointId.raw })
                .build()
        }
    }

    override suspend fun deleteAll() {
        dataStore.updateData { it.toBuilder().clearEndpoints().build() }
    }

    private fun EndpointDescriptorProto.toDomain(): Endpoint {
        val id = endpointId ?: throw StorageCorruption("endpoint row without endpoint_id")
        val kind = when (kind) {
            "DIRECT_SERVER" -> EndpointKind.DIRECT_SERVER
            "RELAY_ZAI", null, "" -> EndpointKind.RELAY_ZAI // relay is the verified default class
            else -> throw StorageCorruption("endpoint kind `$kind` unknown")
        }
        return Endpoint(
            endpointId = EndpointId(id),
            kind = kind,
            displayName = displayName.orEmpty(),
            wsUrl = wsUrl.orEmpty(),
            pairedAtMs = pairedAtMs ?: 0L,
            deviceSid = deviceSid,
            deviceMid = deviceMid,
            desktopAppVersion = desktopAppVersion,
            candidates = candidatesList,
            workspacePath = workspacePath,
            workspaceIdentity = workspaceIdentity,
            lastHealthyAtMs = if (hasLastHealthyAtMs()) lastHealthyAtMs else null,
        )
    }

    private fun Endpoint.toProto(): EndpointDescriptorProto {
        // NOTE: no `apply {}` here — the generated builder exposes properties with the
        // SAME names (deviceSid, …), which shadow the Endpoint's fields inside the
        // lambda and write empty strings (caught by the round-trip test).
        val builder = EndpointDescriptorProto.newBuilder()
            .setEndpointId(endpointId.raw)
            .setKind(kind.name)
            .setDisplayName(displayName)
            .setWsUrl(wsUrl)
            .setPairedAtMs(pairedAtMs)
        deviceSid?.let { builder.deviceSid = it }
        deviceMid?.let { builder.deviceMid = it }
        desktopAppVersion?.let { builder.desktopAppVersion = it }
        builder.addAllCandidates(candidates)
        workspacePath?.let { builder.workspacePath = it }
        workspaceIdentity?.let { builder.workspaceIdentity = it }
        lastHealthyAtMs?.let { builder.lastHealthyAtMs = it }
        return builder.build()
    }

    companion object { const val SCHEMA_VERSION = 1 }
}

class PreferencesRepositoryImpl(private val dataStore: DataStore<AppPreferencesProto>) : PreferencesRepository {

    override fun observe(): Flow<AppPreferences> = dataStore.data.map { it.toDomain() }

    override suspend fun current(): AppPreferences = dataStore.data.first().toDomain()

    override suspend fun update(transform: (AppPreferences) -> AppPreferences) {
        dataStore.updateData { proto -> transform(proto.toDomain()).toProto() }
    }

    private fun AppPreferencesProto.toDomain(): AppPreferences = AppPreferences(
        notificationContentLevel = when (notificationContentLevel) {
            "CONTENT" -> AppPreferences.NotificationContentLevel.CONTENT
            else -> AppPreferences.NotificationContentLevel.MINIMAL // absent/unknown → §24.2 default
        },
        // §24.1/§27 privacy defaults when the field was never written (additive-first:
        // unset optional field → domain default, never the proto zero-value).
        screenshotProtection = if (hasScreenshotProtection()) screenshotProtection else true,
        conversationCacheEnabled = if (hasConversationCacheEnabled()) conversationCacheEnabled else true,
        autoReconnectProbe = if (hasAutoReconnectProbe()) autoReconnectProbe else false,
        terminalOptIn = if (hasTerminalOptIn()) terminalOptIn else false,
        // ADR-022 gate 3 (additive-first: unset optional field → the domain default OFF).
        terminalInputOptIn = if (hasTerminalInputOptIn()) terminalInputOptIn else false,
        selectedEndpointId = if (hasSelectedEndpointId()) selectedEndpointId else null,
        liveConnectionTimeoutMinutes = if (hasLiveConnectionTimeoutMinutes()) liveConnectionTimeoutMinutes else 30,
        // F-VC58-E: additive-first — unset optional field defaults ON so both fresh installs
        // and users upgrading from vc58 keep the connection alive when switching apps.
        liveConnectionEnabled = if (hasLiveConnectionEnabled()) liveConnectionEnabled else true,
        // Phase 4F (H1.4-phase1): additive-first — unset → the pre-Phase-4F behavior.
        themeMode = when (themeMode) {
            "LIGHT" -> com.zcode.android.domain.model.AppPreferences.ThemeMode.LIGHT
            "DARK" -> com.zcode.android.domain.model.AppPreferences.ThemeMode.DARK
            "ZAI_LIGHT" -> com.zcode.android.domain.model.AppPreferences.ThemeMode.ZAI_LIGHT
            "ZAI_DARK" -> com.zcode.android.domain.model.AppPreferences.ThemeMode.ZAI_DARK
            else -> com.zcode.android.domain.model.AppPreferences.ThemeMode.SYSTEM
        },
        notifyApprovals = if (hasNotifyApprovals()) notifyApprovals else true,
        notifyTaskOutcomes = if (hasNotifyTaskOutcomes()) notifyTaskOutcomes else true,
        notifyConnection = if (hasNotifyConnection()) notifyConnection else true,
        onboardingDone = if (hasOnboardingDone()) onboardingDone else false,
        // G4/AC6 (vc51): additive-first — unset → no local default (the pre-G4 behavior).
        interactionBehavior = if (hasInteractionBehavior()) interactionBehavior.takeIf { it == "queue" || it == "guide" } else null,
        // G36 (vc51): additive-first — unset/unknown → CODING (the phone's ONE fixed
        // presentation before this setting; legacy "general"/"concise" map to OFFICE).
        interfaceMode = com.zcode.android.domain.model.AppPreferences.InterfaceMode.fromWire(
            if (hasInterfaceMode()) interfaceMode else null,
        ),
        // G41 (vc51) + F-VC58-B: additive-first — empty map/list → the wire order, no aliases/colors.
        workspaceOrder = workspaceOrderList.toList(),
        workspaceAliases = workspaceAliasesMap,
        workspaceColors = workspaceColorsMap,
        selectedWorkspaceKey = if (hasSelectedWorkspaceKey()) selectedWorkspaceKey else null,
        // G37/G38/G39 (vc51): additive-first — absent fields keep the historical defaults.
        appLocale = com.zcode.android.domain.model.AppPreferences.AppLocale.fromWire(
            if (hasAppLocale()) appLocale else null,
        ),
        fontScale = if (hasFontScaleMilli()) fontScaleMilli / 1000f else 1.0f,
        taskAutoArchiveDays = if (hasTaskAutoArchiveDays()) taskAutoArchiveDays else 0,
        mobileSelfReport = hasMobileSelfReport() && mobileSelfReport,
        // G63 (vc52 Phase 13): additive-first — absent → audible (an upgrade never
        // silently loses its sound; only an explicit false mutes).
        notifySound = if (hasNotifySound()) notifySound else true,
        // G43-P24 (vc52 Phase 13): additive-first — absent → nothing skipped, nothing recorded.
        skippedUpdateVersionCode = if (hasSkippedUpdateVersionCode()) skippedUpdateVersionCode else null,
        whatsNewVersionCode = if (hasWhatsNewVersionCode()) whatsNewVersionCode else null,
        whatsNewVersionName = if (hasWhatsNewVersionName()) whatsNewVersionName else null,
        whatsNewNotes = if (hasWhatsNewNotes()) whatsNewNotes else null,
        whatsNewShown = if (hasWhatsNewShown()) whatsNewShown else true,
    )

    private fun AppPreferences.toProto(): AppPreferencesProto {
        // Capture BEFORE the builder scope: the builder exposes its own
        // selectedEndpointId property, which would shadow the model's inside apply{}.
        val selected = selectedEndpointId
        val behavior = interactionBehavior
        val mode = interfaceMode
        val wsOrder = workspaceOrder
        val wsAliases = workspaceAliases
        val wsColors = workspaceColors
        val wsSelected = selectedWorkspaceKey
        val liveEnabled = liveConnectionEnabled
        val locale = appLocale
        val scale = fontScale
        val archiveDays = taskAutoArchiveDays
        val selfReport = mobileSelfReport
        val sound = notifySound
        val skippedVc = skippedUpdateVersionCode
        val wnVc = whatsNewVersionCode
        val wnName = whatsNewVersionName
        val wnNotes = whatsNewNotes
        val wnShown = whatsNewShown
        return AppPreferencesProto.newBuilder()
            .setLiveConnectionTimeoutMinutes(liveConnectionTimeoutMinutes)
            .setLiveConnectionEnabled(liveEnabled)
            .setSchemaVersion(EndpointRepositoryImpl.SCHEMA_VERSION)
            .setNotificationContentLevel(notificationContentLevel.name)
            .setScreenshotProtection(screenshotProtection)
            .setConversationCacheEnabled(conversationCacheEnabled)
            .setAutoReconnectProbe(autoReconnectProbe)
            .setTerminalOptIn(terminalOptIn)
            .setTerminalInputOptIn(terminalInputOptIn)
            .setThemeMode(themeMode.name)
            .setNotifyApprovals(notifyApprovals)
            .setNotifyTaskOutcomes(notifyTaskOutcomes)
            .setNotifyConnection(notifyConnection)
            .setOnboardingDone(onboardingDone)
            .apply { selected?.let { setSelectedEndpointId(it) } }
            .apply { behavior?.let { setInteractionBehavior(it) } }
            // F-36-C (vc52 Phase 7): the DESKTOP wire spelling ("office"/"coding") —
            // the writer used to store the enum NAME ("OFFICE"), which the wire
            // mapper fell through to CODING on every read (the G36 feature was
            // unreachable on device; the reader is case-insensitive for the
            // already-poisoned installs).
            .setInterfaceMode(mode.wire)
            .setAppLocale(locale.name)
            .setFontScaleMilli((scale * 1000).toInt())
            .setTaskAutoArchiveDays(archiveDays)
            .setMobileSelfReport(selfReport)
            .setNotifySound(sound)
            .apply { skippedVc?.let { setSkippedUpdateVersionCode(it) } }
            .apply { wnVc?.let { setWhatsNewVersionCode(it) } }
            .apply { wnName?.let { setWhatsNewVersionName(it) } }
            .apply { wnNotes?.let { setWhatsNewNotes(it) } }
            .setWhatsNewShown(wnShown)
            .apply {
                wsOrder.forEach { addWorkspaceOrder(it) }
                wsAliases.forEach { (k, v) -> putWorkspaceAliases(k, v) }
                wsColors.forEach { (k, v) -> putWorkspaceColors(k, v) }
                wsSelected?.let { setSelectedWorkspaceKey(it) }
            }
            .build()
    }
}
