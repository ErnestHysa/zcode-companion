package com.zcode.android.core.security.pairing

import com.zcode.android.core.common.RelayProtocolVersion

/**
 * QR pairing-link ingestion — architectural.md §12.2 (normative) + §6.2 (verified QR
 * builder) + Relay V2 (Desktop 3.18.1+ / 4.0.0+ `buildWebRemoteControlExternalQrUrl`).
 * Pure functions: a rejected link writes NOTHING anywhere (E2) — callers observe the
 * result type and only proceed to `CredentialVault.seal` after every gate.
 *
 * Dual-generation rules:
 *  - **V1 (desktop <= 3.17.x)**: query carries `hash` + `t` alongside `sid` (`d_`+base62),
 *    `mid`, `name`, `app_version`. Route `/remote/v4` or legacy `/remote/v3`.
 *  - **V2 (desktop >= 3.18.1, F-VC55-A)**: Desktop's `buildWebRemoteControlExternalQrUrl`
 *    explicitly strips `hash` and `t` — auth moved to ZCode account OAuth + `/api/v1/remote/ws2`.
 *    Route `/remote/v4` (or `/remote/v4/`); requires `sid` (1..128 safe UTF-8 bytes);
 *    `mid`, `name`, and `app_version` are validated when present and optional when omitted.
 *  - Partial V1 links (only `hash` without `t`, or only `t` without `hash`) fail closed
 *    as `MISSING_PARAM` (INV-14: truncated input is never silently downgraded to V2).
 */
object PairingLinkParser {

    /** Verified endpoint origins (§6.2, bundle QR builder). */
    val SUPPORTED_ORIGINS: Set<String> = setOf("https://zcode.z.ai", "https://zcode.chatglm.site")

    private const val MAX_RAW_LENGTH = 8_192
    private const val MAX_PARAM_LENGTH = 1_024
    private const val DEFAULT_V2_DESKTOP_NAME = "ZCode Desktop"
    private val SID_RE = Regex("^d_[A-Za-z0-9]{8,64}$")
    /** V2 server device_sid (schema `qf`: 1..128 UTF-8 bytes, safe identifier charset). */
    private val V2_SID_RE = Regex("^[A-Za-z0-9._-]{4,128}$")
    private val VERSION_RE = Regex("""^\d+\.\d+\.\d+([-+.][A-Za-z0-9._-]+)?$""")

    /** Envelope rules: `t` never in the future; default stale-warning window 10 min (§12.2). */
    const val DEFAULT_STALE_WARNING_MS: Long = 10 * 60 * 1000L

    sealed class Result {
        /** All gates passed. [staleWarning] and [legacyRoute] degrade to warnings, never blocks. */
        data class Ready(
            val link: PairingLink,
            val staleWarning: Boolean,
            val legacyRoute: Boolean,
            val devOrigin: Boolean,
        ) : Result()

        /** Fail-closed rejection — zero state writes (E2 / §12.2 step 5). */
        data class Rejected(val reason: Reason, val detail: String) : Result()
    }

    /** Typed rejection reasons (§33-class: parser rejection surfaces a safe failure). */
    enum class Reason {
        NOT_A_URL,
        UNSUPPORTED_ORIGIN,
        WRONG_ROUTE,
        MISSING_PARAM,
        BAD_SID,
        BAD_HASH,
        FUTURE_TIMESTAMP,
        DUPLICATE_PARAM,
        OVERSIZED_INPUT,
        BAD_APP_VERSION,
    }

    fun parse(
        raw: String,
        nowMs: Long,
        staleWarningMs: Long = DEFAULT_STALE_WARNING_MS,
    ): Result {
        if (raw.length > MAX_RAW_LENGTH) return Result.Rejected(Reason.OVERSIZED_INPUT, "link exceeds length bound")
        val trimmed = raw.trim()
        if (trimmed.any { it.code < 0x20 }) return Result.Rejected(Reason.NOT_A_URL, "control characters in link")
        val uriInput = encodeQuerySpaces(trimmed)
        val uri = try {
            java.net.URI(uriInput)
        } catch (e: Exception) {
            return Result.Rejected(Reason.NOT_A_URL, "not a URI")
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (scheme == null || host == null || uri.rawQuery == null) {
            return Result.Rejected(Reason.NOT_A_URL, "missing scheme/host/query")
        }
        // Userinfo trick (https://zcode.z.ai@evil.invalid/…) — URI.host is the real host.
        if (uri.userInfo != null) return Result.Rejected(Reason.UNSUPPORTED_ORIGIN, "userinfo in URL")

        val origin = "$scheme://$host" + if (uri.port > 0) ":${uri.port}" else ""
        val hostOrigin = "$scheme://$host"
        val devOrigin = hostOrigin in DEV_ORIGINS
        if (origin !in SUPPORTED_ORIGINS && !devOrigin) {
            return Result.Rejected(Reason.UNSUPPORTED_ORIGIN, "origin not a verified ZCode endpoint")
        }
        if (scheme == "http" && !devOrigin) {
            return Result.Rejected(Reason.UNSUPPORTED_ORIGIN, "cleartext origin outside dev loopback")
        }

        // Exact verified routes (accept `/remote/v4/` trailing slash per official SPA `S9`).
        val rawRoute = uri.path ?: ""
        val route = if (rawRoute == "/remote/v4/") "/remote/v4" else rawRoute
        val legacyRoute = route == "/remote/v3"
        if (route != "/remote/v4" && !legacyRoute) {
            return Result.Rejected(Reason.WRONG_ROUTE, "route is not /remote/v4 (or legacy /remote/v3)")
        }

        val params = LinkedHashMap<String, String>()
        for (pair in uri.rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq <= 0) null else urlDecode(pair.substring(0, eq))
            val v = if (eq <= 0) null else urlDecode(pair.substring(eq + 1))
            if (k == null || v == null) return Result.Rejected(Reason.MISSING_PARAM, "malformed query pair")
            if (k.length > MAX_PARAM_LENGTH || v.length > MAX_PARAM_LENGTH) {
                return Result.Rejected(Reason.OVERSIZED_INPUT, "parameter exceeds length bound")
            }
            if (params.containsKey(k)) return Result.Rejected(Reason.DUPLICATE_PARAM, "duplicate '$k'")
            params[k] = v
        }

        val hasHash = params.containsKey("hash")
        val hasT = params.containsKey("t")
        if (!hasHash && !hasT) {
            // Relay V2 link (Desktop 3.18.1+ / 4.0.0+): no `hash` or `t`.
            if (legacyRoute) {
                return Result.Rejected(Reason.MISSING_PARAM, "hash missing (legacy /remote/v3 requires hash)")
            }
            val sid = params["sid"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return Result.Rejected(Reason.MISSING_PARAM, "sid missing")
            if (!V2_SID_RE.matches(sid) || sid.encodeToByteArray().size > 128) {
                return Result.Rejected(Reason.BAD_SID, "deviceSid malformed")
            }
            val mid = params["mid"]?.trim().orEmpty()
            val name = params["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_V2_DESKTOP_NAME
            // Desktop 3.18.1+ always emits `app_version` (the server itself uses it to route
            // `/remote/v4` to the V2 SPA). Requiring it also ensures a truncated V1 link
            // (`?sid=d_...` with `&hash&t&...` chopped off) fails closed instead of downgrading.
            val appVersion = params["app_version"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return Result.Rejected(Reason.MISSING_PARAM, "app_version missing")
            if (!VERSION_RE.matches(appVersion)) {
                return Result.Rejected(Reason.BAD_APP_VERSION, "app_version not semver-ish")
            }
            val link = PairingLink(
                endpointOrigin = origin,
                route = route,
                deviceSid = sid,
                passHash = "",
                issuedAtMs = 0L,
                deviceMid = mid,
                desktopName = name,
                appVersion = appVersion,
                relayVersion = RelayProtocolVersion.V2,
            )
            return Result.Ready(link, staleWarning = false, legacyRoute = false, devOrigin = devOrigin)
        }

        // Relay V1 link (legacy desktop <= 3.17.x) — requires both `hash` and `t` plus all fields.
        val sid = params["sid"] ?: return Result.Rejected(Reason.MISSING_PARAM, "sid missing")
        if (!SID_RE.matches(sid)) return Result.Rejected(Reason.BAD_SID, "deviceSid is not d_+base62")

        val hash = params["hash"] ?: return Result.Rejected(Reason.MISSING_PARAM, "hash missing")
        val hashBytes = try {
            java.util.Base64.getDecoder().decode(hash)
        } catch (e: IllegalArgumentException) {
            return Result.Rejected(Reason.BAD_HASH, "hash is not base64")
        }
        // §12.2: 44 chars expected for a 32-byte digest — validate, don't assume.
        if (hashBytes.size !in 16..64) return Result.Rejected(Reason.BAD_HASH, "hash length implausible (${hashBytes.size}B)")

        val issuedAtMs = params["t"]?.toLongOrNull() ?: return Result.Rejected(Reason.MISSING_PARAM, "t missing/not epoch ms")
        if (issuedAtMs > nowMs + FUTURE_GRACE_MS) {
            return Result.Rejected(Reason.FUTURE_TIMESTAMP, "QR timestamp is in the future")
        }

        val mid = params["mid"] ?: return Result.Rejected(Reason.MISSING_PARAM, "mid missing")
        if (mid.isBlank() || mid.length > MAX_PARAM_LENGTH) return Result.Rejected(Reason.MISSING_PARAM, "mid blank/oversized")
        val name = params["name"] ?: return Result.Rejected(Reason.MISSING_PARAM, "name missing")
        if (name.isBlank() || name.length > MAX_PARAM_LENGTH) return Result.Rejected(Reason.MISSING_PARAM, "name blank/oversized")
        val appVersion = params["app_version"] ?: return Result.Rejected(Reason.MISSING_PARAM, "app_version missing")
        if (!VERSION_RE.matches(appVersion)) return Result.Rejected(Reason.BAD_APP_VERSION, "app_version not semver-ish")

        val link = PairingLink(
            endpointOrigin = origin,
            route = route,
            deviceSid = sid,
            passHash = hash,
            issuedAtMs = issuedAtMs,
            deviceMid = mid,
            desktopName = name,
            appVersion = appVersion,
            relayVersion = RelayProtocolVersion.V1,
        )
        val stale = (nowMs - issuedAtMs) > staleWarningMs
        return Result.Ready(link, staleWarning = stale, legacyRoute = legacyRoute, devOrigin = devOrigin)
    }

    /**
     * Real-world copy/paste (chat apps, share sheets) sometimes decodes `%20` in
     * `name=My%20MacBook%20Pro` into literal spaces, which `java.net.URI` rejects.
     * Re-encode literal spaces ONLY inside the query segment (between `?` and `#`)
     * when the string already begins with an http(s) scheme.
     */
    private fun encodeQuerySpaces(trimmed: String): String {
        val lower = trimmed.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return trimmed
        val qIdx = trimmed.indexOf('?')
        if (qIdx < 0) return trimmed
        val hashIdx = trimmed.indexOf('#', qIdx + 1)
        val before = trimmed.substring(0, qIdx + 1)
        val query = if (hashIdx >= 0) trimmed.substring(qIdx + 1, hashIdx) else trimmed.substring(qIdx + 1)
        if (' ' !in query) return trimmed
        val after = if (hashIdx >= 0) trimmed.substring(hashIdx) else ""
        return before + query.replace(" ", "%20") + after
    }

    private fun urlDecode(s: String): String? = try {
        // String-charset overload: the Charset variant is API 33+ (minSdk 26).
        @Suppress("DEPRECATION")
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        null
    }

    /** Dev-only origins (§6.2: "localhost dev" class). Loopback + emulator host alias. */
    private val DEV_ORIGINS: Set<String> = setOf(
        "http://localhost", "http://127.0.0.1", "http://10.0.2.2",
        "https://localhost", "https://127.0.0.1", "https://10.0.2.2",
    )

    /** `t` values slightly ahead of local clock (clock skew) are tolerated. */
    const val FUTURE_GRACE_MS: Long = 60_000
}

/**
 * A VALIDATED pairing link (value type). For V1, `passHash` is a SECRET (§9.13) — it must
 * flow only into [com.zcode.android.core.security.vault.CredentialVault.seal]; never logged
 * (INV-3), never persisted elsewhere, never rendered. For V2, `passHash` is empty and
 * authentication rides the Tink-sealed ZCode account JWT.
 */
data class PairingLink(
    val endpointOrigin: String,
    val route: String,
    val deviceSid: String,
    val passHash: String,
    val issuedAtMs: Long,
    val deviceMid: String,
    val desktopName: String,
    val appVersion: String,
    val relayVersion: RelayProtocolVersion = RelayProtocolVersion.V1,
) {
    val legacyRoute: Boolean get() = route == "/remote/v3"

    /**
     * WebSocket endpoint URL derived from the QR origin (§6.2 verified origin set;
     * V1 → `/ws`, V2 → `/api/v1/remote/ws2`).
     */
    fun wsUrl(): String {
        val wsPath = if (relayVersion == RelayProtocolVersion.V2) "/api/v1/remote/ws2" else "/ws"
        return when {
            endpointOrigin.startsWith("https://") -> endpointOrigin.replaceFirst("https://", "wss://") + wsPath
            endpointOrigin.startsWith("http://") -> endpointOrigin.replaceFirst("http://", "ws://") + wsPath
            else -> throw IllegalStateException("unsupported origin scheme")
        }
    }
}
