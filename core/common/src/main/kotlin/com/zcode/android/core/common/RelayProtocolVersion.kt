package com.zcode.android.core.common

import kotlinx.serialization.Serializable

/**
 * Relay wire protocol generation:
 * - [V1]: legacy desktop (<= 3.17.x) — `/ws`, QR carries `hash` + `t`, HMAC-SHA256
 *   `auth_challenge`/`auth_response`, `auth_init` includes `role`, `pair_status_query`
 *   includes `device_sid`, `client_ts` in milliseconds.
 * - [V2]: Desktop 3.18.1+ (and 4.0.0+) — `/api/v1/remote/ws2?token=...`, QR omits `hash`
 *   and `t`, authenticated via ZCode account OAuth JWT → short-lived relay token
 *   (`/api/v1/remote/token`), strict `auth_init` without `role`, `pair_status_query`
 *   without `device_sid`, `client_ts` in Unix seconds, direct `auth_ack`.
 */
@Serializable
enum class RelayProtocolVersion {
    V1,
    V2,
}
