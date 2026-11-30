package com.zcode.android.app.pairing

import com.zcode.android.core.common.RelayProtocolVersion

/**
 * QR/page origin → relay WS endpoint (§6.2 scheme mapping, §11.3 endpoint model, F-VC55-B).
 * Shared by the pairing port (first connect) and the Phase 6 connection hub (cold-start
 * reconnect) — one mapping, never two.
 *  - V1 (legacy desktop <= 3.17.x): `/ws`
 *  - V2 (desktop 3.18.1+ / 4.0.0+): `/api/v1/remote/ws2`
 */
fun wsUrlForOrigin(
    origin: String,
    version: RelayProtocolVersion = RelayProtocolVersion.V1,
): String {
    val path = if (version == RelayProtocolVersion.V2) "/api/v1/remote/ws2" else "/ws"
    return when {
        origin.startsWith("https://") -> origin.replaceFirst("https://", "wss://") + path
        origin.startsWith("http://") -> origin.replaceFirst("http://", "ws://") + path
        else -> throw IllegalArgumentException("unsupported origin scheme")
    }
}
