package com.example.data.remote

import com.example.data.local.AccountRepository
import com.example.data.model.AccountModel
import com.example.data.model.AccountType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

data class DeviceCodePrompt(
    val userCode: String,
    val deviceCode: String,
    val verificationUri: String,
    val expiresInSec: Int,
    val intervalSec: Int
)

private data class MsOAuthTokens(
    val accessToken: String,
    val refreshToken: String?
)

private data class McAuthResult(
    val accessToken: String,
    val expiresAtMs: Long
)

private data class McProfileInfo(
    val uuid: String,
    val username: String,
    val skinUrl: String?
)

/**
 * Zero-WebView Microsoft OAuth 2.0 Device Code & Silent Refresh Manager.
 * Uses external system browser / Chrome Custom Tabs and OkHttp to complete:
 *   1. Microsoft OAuth Access + Refresh Tokens
 *   2. Xbox Live (XBL) Token + User Hash (uhs)
 *   3. Xbox Security Token Service (XSTS) Token
 *   4. Minecraft Services Access Token
 *   5. Minecraft Profile (UUID, Username, Skin URL)
 */
class MicrosoftAuthManager(
    private val httpClient: OkHttpClient
) {
    private sealed class DevicePollResult {
        data class Success(val tokens: MsOAuthTokens) : DevicePollResult()
        data class Pending(val slowDown: Boolean) : DevicePollResult()
    }

    suspend fun requestDeviceCode(
        clientId: String = DEFAULT_PUBLIC_CLIENT_ID
    ): Result<DeviceCodePrompt> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("client_id", clientId)
                .add("scope", "XboxLive.signin offline_access")
                .build()
            val req = Request.Builder()
                .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode")
                .post(form)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Microsoft Device Code HTTP ${resp.code}: ${body.take(240)}")
                }
                val json = parseJsonObject(body, "Microsoft Device Code")
                val userCode = json.optString("user_code")
                val deviceCode = json.optString("device_code")
                if (userCode.isBlank() || deviceCode.isBlank()) {
                    throw IOException("Microsoft Device Code response missing required codes.")
                }
                DeviceCodePrompt(
                    userCode = userCode,
                    deviceCode = deviceCode,
                    verificationUri = json.optString("verification_uri", "https://www.microsoft.com/link"),
                    expiresInSec = json.optInt("expires_in", 900),
                    intervalSec = json.optInt("interval", 5).coerceAtLeast(2)
                )
            }
        }
    }

    /**
     * Polls Microsoft token endpoint until the user approves the code or times out,
     * then executes the XBL -> XSTS -> Minecraft token & profile exchange chain.
     */
    suspend fun pollUntilSignedIn(
        prompt: DeviceCodePrompt,
        clientId: String = DEFAULT_PUBLIC_CLIENT_ID,
        maxWaitSec: Int = 180
    ): Result<AccountModel> = withContext(Dispatchers.IO) {
        runCatching {
            val deadlineMs = System.currentTimeMillis() + (minOf(prompt.expiresInSec, maxWaitSec) * 1000L)
            var intervalMs = prompt.intervalSec * 1000L

            var msTokens: MsOAuthTokens? = null
            while (System.currentTimeMillis() < deadlineMs) {
                when (val attempt = tryExchangeDeviceCode(prompt.deviceCode, clientId)) {
                    is DevicePollResult.Success -> {
                        msTokens = attempt.tokens
                        break
                    }
                    is DevicePollResult.Pending -> {
                        if (attempt.slowDown) {
                            intervalMs = (intervalMs + 5000L).coerceAtMost(20_000L)
                        }
                        delay(intervalMs)
                    }
                }
            }
            val tokens = msTokens ?: throw IOException("Microsoft login timed out. Tap Complete Sign-In after approving.")
            completeXboxAndMinecraftChain(tokens)
        }
    }

    /**
     * Single-shot verification if the user clicks "Complete Sign-In" manually.
     */
    suspend fun completeDeviceCodeNow(
        deviceCode: String,
        clientId: String = DEFAULT_PUBLIC_CLIENT_ID
    ): Result<AccountModel> = withContext(Dispatchers.IO) {
        runCatching {
            val tokens = when (val attempt = tryExchangeDeviceCode(deviceCode, clientId)) {
                is DevicePollResult.Success -> attempt.tokens
                is DevicePollResult.Pending -> throw IOException("Authorization still pending in browser. Approve the code first.")
            }
            completeXboxAndMinecraftChain(tokens)
        }
    }

    /**
     * Silently refreshes an expired Microsoft account before game launch using its saved refresh_token.
     */
    suspend fun ensureFreshAccountForLaunch(
        account: AccountModel,
        repository: AccountRepository,
        clientId: String = DEFAULT_PUBLIC_CLIENT_ID
    ): Result<AccountModel> = withContext(Dispatchers.IO) {
        if (!account.isMicrosoft || !account.isTokenExpired()) {
            return@withContext Result.success(account)
        }
        val refreshToken = account.refreshToken
        if (refreshToken.isNullOrBlank()) {
            return@withContext Result.failure(
                IOException("Microsoft session expired and no refresh token is saved. Please sign in again.")
            )
        }
        runCatching {
            val freshMsTokens = refreshMsTokens(refreshToken, clientId)
            val refreshed = completeXboxAndMinecraftChain(freshMsTokens)
            repository.upsertAndActivate(refreshed)
            refreshed
        }
    }

    private fun tryExchangeDeviceCode(deviceCode: String, clientId: String): DevicePollResult {
        val form = FormBody.Builder()
            .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
            .add("client_id", clientId)
            .add("device_code", deviceCode)
            .build()
        val req = Request.Builder()
            .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/token")
            .post(form)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val err = runCatching { JSONObject(body).optString("error", "") }.getOrDefault("")
                if (err == "authorization_pending") {
                    return DevicePollResult.Pending(slowDown = false)
                }
                if (err == "slow_down") {
                    return DevicePollResult.Pending(slowDown = true)
                }
                val reason = err.ifBlank { "HTTP ${resp.code}" }
                throw IOException("Microsoft OAuth error: $reason")
            }
            val json = parseJsonObject(body, "Microsoft OAuth Token")
            val accessToken = json.optString("access_token")
            if (accessToken.isBlank()) {
                throw IOException("Microsoft OAuth response missing access_token.")
            }
            return DevicePollResult.Success(
                MsOAuthTokens(
                    accessToken = accessToken,
                    refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() }
                )
            )
        }
    }

    private fun refreshMsTokens(refreshToken: String, clientId: String): MsOAuthTokens {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .add("scope", "XboxLive.signin offline_access")
            .build()
        val req = Request.Builder()
            .url("https://login.microsoftonline.com/consumers/oauth2/v2.0/token")
            .post(form)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Microsoft token refresh failed (HTTP ${resp.code})")
            }
            val json = parseJsonObject(body, "Microsoft Token Refresh")
            val accessToken = json.optString("access_token")
            if (accessToken.isBlank()) {
                throw IOException("Microsoft refresh response missing access_token.")
            }
            return MsOAuthTokens(
                accessToken = accessToken,
                refreshToken = json.optString("refresh_token").takeIf { it.isNotBlank() } ?: refreshToken
            )
        }
    }

    private fun completeXboxAndMinecraftChain(msTokens: MsOAuthTokens): AccountModel {
        val (xblToken, uhs) = authenticateXboxLive(msTokens.accessToken)
        val xstsToken = authorizeXsts(xblToken)
        val mcAuth = loginMinecraftWithXbox(uhs, xstsToken)
        val profile = fetchMinecraftProfile(mcAuth.accessToken)

        return AccountModel(
            id = "msa_${profile.uuid}",
            username = profile.username,
            uuid = profile.uuid,
            accountType = AccountType.MICROSOFT,
            accessToken = mcAuth.accessToken,
            refreshToken = msTokens.refreshToken,
            tokenExpiresAtMs = mcAuth.expiresAtMs,
            skinUrl = profile.skinUrl
        )
    }

    private fun authenticateXboxLive(msAccessToken: String): Pair<String, String> {
        val payload = JSONObject().apply {
            put("Properties", JSONObject().apply {
                put("AuthMethod", "RPS")
                put("SiteName", "user.auth.xboxlive.com")
                put("RpsTicket", "d=$msAccessToken")
            })
            put("RelyingParty", "http://auth.xboxlive.com")
            put("TokenType", "JWT")
        }
        val req = Request.Builder()
            .url("https://user.auth.xboxlive.com/user/authenticate")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("XBL auth failed: HTTP ${resp.code}")
            val json = parseJsonObject(body, "Xbox Live Auth")
            val token = json.optString("Token")
            val uhs = json.optJSONObject("DisplayClaims")
                ?.optJSONArray("xui")
                ?.optJSONObject(0)
                ?.optString("uhs")
                .orEmpty()
            if (token.isBlank() || uhs.isBlank()) {
                throw IOException("Xbox Live auth response missing Token or uhs claim.")
            }
            return token to uhs
        }
    }

    private fun authorizeXsts(xblToken: String): String {
        val payload = JSONObject().apply {
            put("Properties", JSONObject().apply {
                put("SandboxId", "RETAIL")
                put("UserTokens", JSONArray().put(xblToken))
            })
            put("RelyingParty", "rp://api.minecraftservices.com/")
            put("TokenType", "JWT")
        }
        val req = Request.Builder()
            .url("https://xsts.auth.xboxlive.com/xsts/authorize")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val xerr = runCatching { JSONObject(body).optLong("XErr", 0L) }.getOrDefault(0L)
                val reason = when (xerr) {
                    2148916233L -> "This Microsoft account has no Xbox profile yet."
                    2148916238L -> "Child/underage Xbox account requires family consent."
                    else -> "XSTS authorization failed (HTTP ${resp.code})"
                }
                throw IOException(reason)
            }
            val token = parseJsonObject(body, "XSTS Auth").optString("Token")
            if (token.isBlank()) {
                throw IOException("XSTS response missing Token.")
            }
            return token
        }
    }

    private fun loginMinecraftWithXbox(uhs: String, xstsToken: String): McAuthResult {
        val payload = JSONObject().apply {
            put("identityToken", "XBL3.0 x=$uhs;$xstsToken")
        }
        val req = Request.Builder()
            .url("https://api.minecraftservices.com/authentication/login_with_xbox")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Minecraft auth failed: HTTP ${resp.code}")
            val json = parseJsonObject(body, "Minecraft Services Auth")
            val accessToken = json.optString("access_token")
            if (accessToken.isBlank()) {
                throw IOException("Minecraft Services auth response missing access_token.")
            }
            val expiresInSec = json.optLong("expires_in", 86400L)
            return McAuthResult(
                accessToken = accessToken,
                expiresAtMs = System.currentTimeMillis() + (expiresInSec * 1000L)
            )
        }
    }

    private fun fetchMinecraftProfile(mcAccessToken: String): McProfileInfo {
        val req = Request.Builder()
            .url("https://api.minecraftservices.com/minecraft/profile")
            .header("Authorization", "Bearer $mcAccessToken")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Minecraft Java profile not found (HTTP ${resp.code})")
            }
            val json = parseJsonObject(body, "Minecraft Profile")
            val rawId = json.optString("id")
            val username = json.optString("name")
            if (rawId.isBlank() || username.isBlank()) {
                throw IOException("Minecraft profile response missing id or name.")
            }
            val formattedUuid = formatDashedUuid(rawId)
            val skins = json.optJSONArray("skins")
            var activeSkinUrl: String? = null
            if (skins != null) {
                for (i in 0 until skins.length()) {
                    val skinObj = skins.optJSONObject(i) ?: continue
                    if (skinObj.optString("state") == "ACTIVE" || activeSkinUrl == null) {
                        activeSkinUrl = skinObj.optString("url").takeIf { it.isNotBlank() }
                    }
                }
            }
            return McProfileInfo(
                uuid = formattedUuid,
                username = username,
                skinUrl = activeSkinUrl
            )
        }
    }

    private fun parseJsonObject(rawBody: String, stage: String): JSONObject {
        if (rawBody.isBlank()) {
            throw IOException("$stage returned empty response body.")
        }
        return try {
            JSONObject(rawBody)
        } catch (e: JSONException) {
            throw IOException("$stage returned malformed JSON: ${e.message}")
        }
    }

    companion object {
        private const val DEFAULT_PUBLIC_CLIENT_ID = "00000000402b5328"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun formatDashedUuid(raw: String): String {
            val clean = raw.replace("-", "")
            if (clean.length != 32) return raw
            return "${clean.substring(0, 8)}-${clean.substring(8, 12)}-" +
                "${clean.substring(12, 16)}-${clean.substring(16, 20)}-${clean.substring(20, 32)}"
        }
    }
}
