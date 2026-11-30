package com.zcode.android.core.transport

import com.zcode.android.core.common.log.ZLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * F-VC55-B: Relay V2 HTTP API client (`/api/v1/remote/token` and `/api/v1/remote/device` —
 * byte-verified against Desktop 3.18.1 `chunk-L5OJRMFK.js` `H8`/`J8` and Web SPA 3.18.1 /
 * 4.0.0 `Qbr`/`Gbr`/`ixr`/`fxr`).
 *
 * Uses the signed-in ZCode JWT (`Authorization: Bearer <jwt>`) to:
 *  1. Mint short-lived `role="terminal"` WebSocket tokens for `/api/v1/remote/ws2?token=...`;
 *  2. List desktops registered to the signed-in account for the Device Picker and for
 *     automatic `device_sid` re-binding when a desktop restarts.
 */
class RelayV2Client(
    private val http: OkHttpClient = defaultHttpClient(),
    private val log: ZLog = ZLog(sink = {}),
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    data class RelayV2Token(
        val token: String,
        val expiresInSec: Int,
    )

    data class RemoteDevice(
        val deviceSid: String,
        val deviceMid: String,
        val online: Boolean,
        val createdAt: Long,
        val name: String?,
        val platform: String?,
        val version: String?,
    )

    /**
     * `POST <origin>/api/v1/remote/token` with `{"role":"terminal"}`.
     * Throws [TransportFailure] with [ErrorMapping.accountSignInRequired] on HTTP 401,
     * and retryable [transportLoss] on network / 5xx / transient failures.
     */
    suspend fun fetchTerminalToken(origin: String, zcodeJwt: String): RelayV2Token = withContext(Dispatchers.IO) {
        val cleanOrigin = origin.trim().trimEnd('/')
        val bodyJson = buildJsonObject { put("role", JsonPrimitive("terminal")) }.toString()
        val request = Request.Builder()
            .url("$cleanOrigin/api/v1/remote/token")
            .header("Authorization", "Bearer $zcodeJwt")
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val (httpCode, rawBody) = try {
            http.newCall(request).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        } catch (e: Exception) {
            throw TransportFailure(transportLoss("relay v2 token network error: ${e.javaClass.simpleName}"))
        }

        if (httpCode == 401) {
            log.warn("relay.v2.token.401", "origin=${cleanOrigin.take(40)}")
            throw TransportFailure(ErrorMapping.accountSignInRequired("POST /api/v1/remote/token HTTP 401"))
        }
        if (httpCode !in 200..299) {
            throw TransportFailure(transportLoss("relay v2 token failed (HTTP $httpCode)"))
        }

        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: throw TransportFailure(transportLoss("relay v2 token invalid JSON"))
        if (root.intOrNull("code") != 0) {
            val msg = root.strOrNull("msg") ?: "code=${root.intOrNull("code")}"
            throw TransportFailure(transportLoss("relay v2 token rejected: $msg"))
        }
        val data = root["data"] as? JsonObject
            ?: throw TransportFailure(transportLoss("relay v2 token missing data"))
        val token = data.strOrNull("token")?.takeIf { TOKEN_RE.matches(it) }
            ?: throw TransportFailure(transportLoss("relay v2 token missing/malformed"))
        val expiresIn = data.intOrNull("expires_in")?.takeIf { it > 0 } ?: 60

        log.registerSecret(token) // INV-3: never log the relay WS token
        log.debug("relay.v2.token.ok", "expiresInSec=$expiresIn")
        RelayV2Token(token = token, expiresInSec = expiresIn)
    }

    /**
     * `GET <origin>/api/v1/remote/device` — returns desktops sorted online-first,
     * then by name / deviceMid / deviceSid (matching official SPA `ixr`).
     */
    suspend fun listDevices(origin: String, zcodeJwt: String): List<RemoteDevice> = withContext(Dispatchers.IO) {
        val cleanOrigin = origin.trim().trimEnd('/')
        val request = Request.Builder()
            .url("$cleanOrigin/api/v1/remote/device")
            .header("Authorization", "Bearer $zcodeJwt")
            .header("Cache-Control", "no-store")
            .get()
            .build()

        val (httpCode, rawBody) = try {
            http.newCall(request).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        } catch (e: Exception) {
            throw TransportFailure(transportLoss("relay v2 device list network error: ${e.javaClass.simpleName}"))
        }

        if (httpCode == 401) {
            log.warn("relay.v2.devices.401", "origin=${cleanOrigin.take(40)}")
            throw TransportFailure(ErrorMapping.accountSignInRequired("GET /api/v1/remote/device HTTP 401"))
        }
        if (httpCode !in 200..299) {
            throw TransportFailure(transportLoss("relay v2 device list failed (HTTP $httpCode)"))
        }

        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: throw TransportFailure(transportLoss("relay v2 device list invalid JSON"))
        if (root.intOrNull("code") != 0) {
            val msg = root.strOrNull("msg") ?: "code=${root.intOrNull("code")}"
            throw TransportFailure(transportLoss("relay v2 device list rejected: $msg"))
        }
        val arr = root["data"] as? JsonArray
            ?: throw TransportFailure(transportLoss("relay v2 device list missing data array"))

        val parsed = arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val sid = obj.strOrNull("device_sid") ?: return@mapNotNull null
            val mid = obj.strOrNull("device_mid") ?: ""
            val online = (obj["online"] as? JsonPrimitive)?.booleanOrNull ?: false
            val createdAt = obj.longOrNull("created_at") ?: 0L
            val meta = obj["meta"] as? JsonObject
            RemoteDevice(
                deviceSid = sid,
                deviceMid = mid,
                online = online,
                createdAt = createdAt,
                name = meta?.strOrNull("name"),
                platform = meta?.strOrNull("platform"),
                version = meta?.strOrNull("version"),
            )
        }
        parsed.sortedWith(
            compareByDescending<RemoteDevice> { it.online }
                .thenBy { it.name.isNullOrBlank() }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.orEmpty() }
                .thenBy { it.deviceMid }
                .thenBy { it.deviceSid },
        )
    }

    private fun JsonObject.strOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toIntOrNull()

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toLongOrNull()

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val TOKEN_RE = Regex("^[A-Za-z0-9._-]{8,256}$")

        /**
         * Official SPA `fxr` lost-target resolution:
         * 1. If `currentSid` is online in [devices], return it.
         * 2. Otherwise match by `deviceMid` (explicit or learned from `currentSid`'s entry):
         *    if there is EXACTLY ONE online device with that `deviceMid`, return it!
         */
        fun findReplacementDevice(
            devices: List<RemoteDevice>,
            currentSid: String,
            deviceMid: String?,
        ): RemoteDevice? {
            val current = devices.firstOrNull { it.deviceSid == currentSid }
            if (current?.online == true) return current
            val targetMid = deviceMid?.takeIf { it.isNotBlank() } ?: current?.deviceMid?.takeIf { it.isNotBlank() }
                ?: return null
            val onlineForMid = devices.filter { it.online && it.deviceMid == targetMid }
            return if (onlineForMid.size == 1) onlineForMid[0] else null
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
