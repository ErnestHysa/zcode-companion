package com.zcode.android.core.transport

import com.zcode.android.core.common.log.ZLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * F-VC55-B: ZCode polling browser OAuth client (`/api/v1/oauth/cli/init` +
 * `/api/v1/oauth/cli/poll/{flowId}` — byte-verified against Desktop 3.18.1
 * `host/index.js`, Web SPA 3.18.1 `Kyr`/`qyr`, Web SPA 4.0.0 `zxr`/`Bxr`, and live
 * `https://zcode.z.ai` 2026-11-30).
 *
 * Works across all three live providers (`zai`, `zai_cn`, `bigmodel`) with server-hosted
 * callbacks so the user authenticates in their default mobile browser (preserving existing
 * cookies/passkeys) while the app polls for the resulting ZCode JWT.
 */
class ZCodeAccountAuthClient(
    private val http: OkHttpClient = defaultHttpClient(),
    private val log: ZLog = ZLog(sink = {}),
    private val clock: () -> Long = System::currentTimeMillis,
    private val randomBytes: (Int) -> ByteArray = { n -> ByteArray(n).also(SecureRandom()::nextBytes) },
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    enum class OAuthProvider(val wireId: String) {
        ZAI("zai"),
        ZAI_CN("zai_cn"),
        BIGMODEL("bigmodel");

        companion object {
            fun fromWireId(id: String): OAuthProvider =
                entries.firstOrNull { it.wireId == id } ?: ZAI
        }
    }

    data class OAuthFlow(
        val origin: String,
        val provider: OAuthProvider,
        val flowId: String,
        val pollToken: String,
        val authorizeUrl: String,
        val expiresAtMs: Long,
        val pollIntervalMs: Long,
    )

    data class OAuthReadyAccount(
        val origin: String,
        val provider: OAuthProvider,
        val zcodeJwtToken: String,
        val businessAccessToken: String?,
        val userId: String,
        val displayName: String,
        val avatarUrl: String?,
    )

    sealed class PollOutcome {
        data object Pending : PollOutcome()
        data class Ready(val account: OAuthReadyAccount) : PollOutcome()
        data class Failed(val message: String, val retryable: Boolean) : PollOutcome()
    }

    /**
     * Initiate a polling OAuth flow at [origin] for [provider].
     * Returns an [OAuthFlow] whose [OAuthFlow.authorizeUrl] is opened in the browser.
     */
    suspend fun initFlow(origin: String, provider: OAuthProvider): OAuthFlow = withContext(Dispatchers.IO) {
        val cleanOrigin = origin.trim().trimEnd('/')
        val pollToken = randomBytes(32).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        log.registerSecret(pollToken) // INV-3: poll secret never lands in logs

        val bodyJson = buildJsonObject { put("provider", JsonPrimitive(provider.wireId)) }.toString()
        val request = Request.Builder()
            .url("$cleanOrigin/api/v1/oauth/cli/init")
            .header("Authorization", "Bearer $pollToken")
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val respBody = http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OAuth init failed (HTTP ${resp.code})")
            }
            raw
        }

        val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
            ?: throw IllegalStateException("OAuth init returned invalid JSON")
        val code = root.intOrNull("code")
        if (code != 0) {
            val msg = root.strOrNull("msg") ?: "OAuth init failed (code=$code)"
            throw IllegalStateException(msg)
        }
        val data = root["data"] as? JsonObject
            ?: throw IllegalStateException("OAuth init response missing data")

        val flowId = data.strOrNull("flow_id")?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("OAuth init missing flow_id")
        val authorizeUrl = data.strOrNull("authorize_url")?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("OAuth init missing authorize_url")
        val expiresAtSec = data.longOrNull("expires_at")
            ?: throw IllegalStateException("OAuth init missing expires_at")
        val pollIntervalSec = data.longOrNull("poll_interval_sec")
            ?: throw IllegalStateException("OAuth init missing poll_interval_sec")

        val authUri = runCatching { URI(authorizeUrl) }.getOrNull()
            ?: throw IllegalStateException("OAuth authorize_url is not a valid URI")
        val authScheme = authUri.scheme?.lowercase()
        val originIsDevLoopback = isDevLoopbackOrigin(cleanOrigin)
        if (authScheme != "https" && !(authScheme == "http" && originIsDevLoopback)) {
            throw IllegalStateException("OAuth authorize_url must use https")
        }
        if (authUri.rawQuery?.contains("state=") != true && !originIsDevLoopback) {
            throw IllegalStateException("OAuth authorize_url missing state parameter")
        }

        // 4.0.0 clock-skew hardening: compute lifetime against server_time when supplied.
        val serverNowMs = data.longOrNull("server_time")?.times(1_000L) ?: clock()
        val lifetimeMs = (expiresAtSec * 1_000L - serverNowMs).coerceAtMost(MAX_FLOW_LIFETIME_MS)
        val pollIntervalMs = (pollIntervalSec * 1_000L).coerceAtLeast(MIN_POLL_INTERVAL_MS)
        if (lifetimeMs <= 0 || pollIntervalMs >= lifetimeMs) {
            throw IllegalStateException("OAuth flow lifetime invalid")
        }

        val effectivePollToken = data.strOrNull("poll_token")?.takeIf { it.isNotBlank() } ?: pollToken
        log.registerSecret(effectivePollToken)
        log.info("oauth.init.ok", "provider=${provider.wireId} intervalMs=$pollIntervalMs lifetimeMs=$lifetimeMs")
        OAuthFlow(
            origin = cleanOrigin,
            provider = provider,
            flowId = flowId,
            pollToken = effectivePollToken,
            authorizeUrl = authorizeUrl,
            expiresAtMs = clock() + lifetimeMs,
            pollIntervalMs = pollIntervalMs,
        )
    }

    /** Perform one poll against `/api/v1/oauth/cli/poll/{flowId}`. */
    suspend fun pollOnce(flow: OAuthFlow): PollOutcome = withContext(Dispatchers.IO) {
        if (clock() >= flow.expiresAtMs) {
            return@withContext PollOutcome.Failed("Sign-in timed out — please try again", retryable = false)
        }
        val encodedFlowId = URLEncoder.encode(flow.flowId, "UTF-8")
        val request = Request.Builder()
            .url("${flow.origin}/api/v1/oauth/cli/poll/$encodedFlowId")
            .header("Authorization", "Bearer ${flow.pollToken}")
            .header("Cache-Control", "no-store")
            .get()
            .build()

        val (httpCode, rawBody) = try {
            http.newCall(request).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        } catch (e: Exception) {
            return@withContext PollOutcome.Failed("Network error while checking sign-in: ${e.javaClass.simpleName}", retryable = true)
        }

        if (httpCode in 400..499 && httpCode != 408 && httpCode != 429) {
            return@withContext PollOutcome.Failed("Sign-in session rejected (HTTP $httpCode)", retryable = false)
        }
        if (httpCode !in 200..299) {
            return@withContext PollOutcome.Failed("Temporary server error (HTTP $httpCode)", retryable = true)
        }

        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: return@withContext PollOutcome.Failed("Invalid sign-in response", retryable = false)
        val code = root.intOrNull("code")
        if (code != 0) {
            val msg = root.strOrNull("msg") ?: "Sign-in failed (code=$code)"
            return@withContext PollOutcome.Failed(msg, retryable = false)
        }
        val data = root["data"] as? JsonObject
            ?: return@withContext PollOutcome.Failed("Sign-in response missing data", retryable = false)

        return@withContext when (data.strOrNull("status")) {
            "pending" -> PollOutcome.Pending
            "failed" -> PollOutcome.Failed("Authorization failed or was cancelled", retryable = false)
            "ready" -> parseReadyAccount(flow, data)
            else -> PollOutcome.Failed("Unexpected sign-in status", retryable = false)
        }
    }

    private fun parseReadyAccount(flow: OAuthFlow, data: JsonObject): PollOutcome {
        val token = data.strOrNull("token")?.takeIf { it.isNotBlank() }
            ?: return PollOutcome.Failed("Sign-in completed without a ZCode session token", retryable = false)
        val user = data["user"] as? JsonObject
        val userId = user?.strOrNull("user_id")?.takeIf { it.isNotBlank() }
            ?: return PollOutcome.Failed("Sign-in completed without user identity", retryable = false)
        val displayName = user.strOrNull("name")
            ?: user.strOrNull("email")
            ?: userId
        val avatarUrl = user.strOrNull("avatar")
        val zaiToken = (data["zai"] as? JsonObject)?.strOrNull("access_token")
        val bmObj = data["bigmodel"] as? JsonObject
        val bmToken = bmObj?.strOrNull("access_token") ?: bmObj?.strOrNull("accessToken")
        val bizToken = if (flow.provider == OAuthProvider.BIGMODEL) bmToken else zaiToken

        log.registerSecret(token)
        if (!bizToken.isNullOrBlank()) log.registerSecret(bizToken)
        log.info("oauth.poll.ready", "provider=${flow.provider.wireId} userId=${userId.take(8)}…")
        return PollOutcome.Ready(
            OAuthReadyAccount(
                origin = flow.origin,
                provider = flow.provider,
                zcodeJwtToken = token,
                businessAccessToken = bizToken,
                userId = userId,
                displayName = displayName,
                avatarUrl = avatarUrl,
            ),
        )
    }

    private fun JsonObject.strOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toIntOrNull()

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toLongOrNull()

    private fun isDevLoopbackOrigin(origin: String): Boolean {
        val uri = runCatching { URI(origin) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_FLOW_LIFETIME_MS = 10 * 60 * 1_000L
        private const val MIN_POLL_INTERVAL_MS = 1_000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
