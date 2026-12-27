package com.folotoy.passportrecorder.feishu

import android.content.Context
import android.net.Uri
import com.folotoy.passportrecorder.BuildConfig
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

data class FeishuConfig(
    val appId: String = FeishuAuthManager.DEFAULT_APP_ID,
    val appSecret: String = FeishuAuthManager.DEFAULT_APP_SECRET,
    val folderToken: String = "",
    val useLarkDomain: Boolean = false,
    val autoUploadEnabled: Boolean = true,
    val manualAccessToken: String = "",
    val groupWebhook: String = FeishuAuthManager.DEFAULT_GROUP_WEBHOOK
) {
    val apiBaseUrl: String
        get() = if (useLarkDomain) "https://open.larksuite.com" else "https://open.feishu.cn"

    val accountsBaseUrl: String
        get() = if (useLarkDomain) "https://accounts.larksuite.com" else "https://accounts.feishu.cn"
}

data class FeishuAuthState(
    val config: FeishuConfig = FeishuConfig(),
    val isAuthorized: Boolean = false,
    val hasRefreshToken: Boolean = false,
    val tokenExpiresAtSec: Long = 0L,
    val grantedScope: String = "",
    val statusDetail: String = "Not configured"
)

data class FeishuTokenPayload(
    val accessToken: String,
    val refreshToken: String?,
    val expiresInSec: Long
)

/**
 * Manages Feishu/Lark OAuth 2.0 (v2) credentials, deep-link authorization callback,
 * and automatic `user_access_token` refresh directly on the Android client.
 */
class FeishuAuthManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadConfig(): FeishuConfig {
        val savedAppId = prefs.getString(KEY_APP_ID, null)?.trim()
        val savedAppSecret = prefs.getString(KEY_APP_SECRET, null)?.trim()
        val effectiveAppId = if (savedAppId.isNullOrBlank()) {
            DEFAULT_APP_ID
        } else {
            savedAppId
        }
        val effectiveAppSecret = if (savedAppSecret.isNullOrBlank()) {
            DEFAULT_APP_SECRET
        } else {
            savedAppSecret
        }
        val savedWebhook = prefs.getString(KEY_GROUP_WEBHOOK, null)?.trim()
        val effectiveWebhook = if (savedWebhook.isNullOrBlank()) DEFAULT_GROUP_WEBHOOK else savedWebhook
        return FeishuConfig(
            appId = effectiveAppId,
            appSecret = effectiveAppSecret,
            folderToken = prefs.getString(KEY_FOLDER_TOKEN, "").orEmpty().trim(),
            useLarkDomain = prefs.getBoolean(KEY_USE_LARK, false),
            autoUploadEnabled = prefs.getBoolean(KEY_AUTO_UPLOAD, true),
            manualAccessToken = prefs.getString(KEY_MANUAL_TOKEN, "").orEmpty().trim(),
            groupWebhook = effectiveWebhook
        )
    }

    fun saveConfig(config: FeishuConfig) {
        prefs.edit()
            .putString(KEY_APP_ID, config.appId.trim())
            .putString(KEY_APP_SECRET, config.appSecret.trim())
            .putString(KEY_FOLDER_TOKEN, config.folderToken.trim())
            .putBoolean(KEY_USE_LARK, config.useLarkDomain)
            .putBoolean(KEY_AUTO_UPLOAD, config.autoUploadEnabled)
            .putString(KEY_MANUAL_TOKEN, config.manualAccessToken.trim())
            .putString(KEY_GROUP_WEBHOOK, config.groupWebhook.trim())
            .apply()
    }

    fun clearTokens() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_GRANTED_SCOPE)
            .remove(KEY_MANUAL_TOKEN)
            .apply()
    }

    fun currentAuthState(nowSec: Long = System.currentTimeMillis() / 1000L): FeishuAuthState {
        val cfg = loadConfig()
        val access = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        val refresh = prefs.getString(KEY_REFRESH_TOKEN, "").orEmpty()
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        val grantedScope = prefs.getString(KEY_GRANTED_SCOPE, "").orEmpty()

        val authorized = cfg.manualAccessToken.isNotBlank() ||
            (access.isNotBlank() && (expiresAt > nowSec || refresh.isNotBlank()))

        val hasTaskScope = grantedScope.contains("task:task:write")
        val scopeTag = if (hasTaskScope) "妙记+待办" else "仅妙记(请点重新授权)"

        val detail = when {
            cfg.manualAccessToken.isNotBlank() ->
                if (cfg.autoUploadEnabled) "Token ready · Auto-upload ON" else "Token ready · Manual upload"
            authorized && cfg.autoUploadEnabled ->
                "已授权 ($scopeTag) · 自动上传开"
            authorized ->
                "已授权 ($scopeTag) · 手动上传"
            cfg.appId.isNotBlank() ->
                "就绪 (${cfg.appId}) · 点击登录飞书"
            else ->
                "未配置"
        }

        return FeishuAuthState(
            config = cfg,
            isAuthorized = authorized,
            hasRefreshToken = refresh.isNotBlank(),
            tokenExpiresAtSec = expiresAt,
            grantedScope = grantedScope,
            statusDetail = detail
        )
    }

    /**
     * Generates the Feishu/Lark OAuth 2.0 (PKCE S256) authorization URL and persists CSRF state + verifier.
     */
    fun buildAuthorizeUrl(): String {
        val cfg = loadConfig()
        require(cfg.appId.isNotBlank()) { "Please enter Feishu App ID first" }
        val state = UUID.randomUUID().toString().replace("-", "").take(16)
        val verifier = generatePkceVerifier()
        val challenge = computePkceChallenge(verifier)
        prefs.edit()
            .putString(KEY_OAUTH_STATE, state)
            .putString(KEY_PKCE_VERIFIER, verifier)
            .apply()
        return buildAuthorizeUrl(cfg.accountsBaseUrl, cfg.appId, state, challenge)
    }

    /**
     * Exchanges the OAuth callback deep-link (`passportrecorder://feishu/callback?code=...&state=...`)
     * for a `user_access_token` + `refresh_token`. Must be called off the main thread.
     */
    @Throws(IOException::class)
    fun exchangeCallbackUri(callbackUri: Uri): FeishuAuthState {
        val error = callbackUri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            val desc = callbackUri.getQueryParameter("error_description").orEmpty()
            throw IOException("Feishu authorization rejected: $error $desc".trim())
        }

        val code = callbackUri.getQueryParameter("code")
        val returnedState = callbackUri.getQueryParameter("state")
        return exchangeCode(code, returnedState)
    }

    /**
     * Exchanges a raw OAuth authorization `code` + `state` (from either deep-link or
     * local loopback callback `http://127.0.0.1:18421/callback`) for tokens.
     */
    @Throws(IOException::class)
    fun exchangeCode(code: String?, returnedState: String?): FeishuAuthState {
        if (code.isNullOrBlank()) {
            throw IOException("Missing authorization code in callback")
        }

        val expectedState = prefs.getString(KEY_OAUTH_STATE, null)
        if (!expectedState.isNullOrBlank() && returnedState != expectedState) {
            throw IOException("OAuth state mismatch; please retry authorization")
        }

        val cfg = loadConfig()
        if (cfg.appId.isBlank()) {
            throw IOException("Missing App ID")
        }
        val verifier = prefs.getString(KEY_PKCE_VERIFIER, null)

        val body = JSONObject().apply {
            put("grant_type", "authorization_code")
            put("client_id", cfg.appId)
            if (cfg.appSecret.isNotBlank()) {
                put("client_secret", cfg.appSecret)
            }
            if (!verifier.isNullOrBlank()) {
                put("code_verifier", verifier)
            }
            put("code", code)
            put("redirect_uri", REDIRECT_URI)
        }

        val tokenPayload = postTokenRequest("${cfg.apiBaseUrl}/open-apis/authen/v2/oauth/token", body)
        persistTokens(tokenPayload, grantedScope = OAUTH_SCOPE)
        prefs.edit().remove(KEY_OAUTH_STATE).remove(KEY_PKCE_VERIFIER).apply()
        return currentAuthState()
    }

    /**
     * Returns a valid `user_access_token`, automatically refreshing via `refresh_token` if needed.
     * Must be called off the main thread.
     */
    @Throws(IOException::class)
    fun getValidAccessToken(nowSec: Long = System.currentTimeMillis() / 1000L): String {
        val cfg = loadConfig()
        if (cfg.manualAccessToken.isNotBlank()) {
            return cfg.manualAccessToken
        }

        val access = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty()
        val refresh = prefs.getString(KEY_REFRESH_TOKEN, "").orEmpty()
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)

        if (access.isNotBlank() && expiresAt - REFRESH_MARGIN_SEC > nowSec) {
            return access
        }

        if (refresh.isBlank()) {
            throw IOException("Feishu authorization expired. Please authorize again.")
        }
        if (cfg.appId.isBlank()) {
            throw IOException("Missing App ID for token refresh")
        }

        val body = JSONObject().apply {
            put("grant_type", "refresh_token")
            put("client_id", cfg.appId)
            if (cfg.appSecret.isNotBlank()) {
                put("client_secret", cfg.appSecret)
            }
            put("refresh_token", refresh)
        }

        val refreshed = postTokenRequest("${cfg.apiBaseUrl}/open-apis/authen/v2/oauth/token", body)
        persistTokens(refreshed)
        return refreshed.accessToken
    }

    private fun persistTokens(payload: FeishuTokenPayload, grantedScope: String? = null) {
        val nowSec = System.currentTimeMillis() / 1000L
        val expiresAt = nowSec + payload.expiresInSec.coerceAtLeast(60L)
        val editor = prefs.edit()
            .putString(KEY_ACCESS_TOKEN, payload.accessToken)
            .putLong(KEY_EXPIRES_AT, expiresAt)
        if (!payload.refreshToken.isNullOrBlank()) {
            editor.putString(KEY_REFRESH_TOKEN, payload.refreshToken)
        }
        if (!grantedScope.isNullOrBlank()) {
            editor.putString(KEY_GRANTED_SCOPE, grantedScope)
        }
        editor.apply()
    }

    @Throws(IOException::class)
    private fun postTokenRequest(urlStr: String, body: JSONObject): FeishuTokenPayload {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Feishu OAuth HTTP $code: ${respText.take(240)}")
            }
            return parseTokenResponse(respText)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        val DEFAULT_APP_ID: String = BuildConfig.FEISHU_APP_ID
        val DEFAULT_APP_SECRET: String = BuildConfig.FEISHU_APP_SECRET
        val DEFAULT_GROUP_WEBHOOK: String = BuildConfig.FEISHU_GROUP_WEBHOOK
        const val LOOPBACK_PORT = 18421
        const val REDIRECT_URI = "http://127.0.0.1:$LOOPBACK_PORT/callback"
        const val OAUTH_SCOPE = "drive:file:upload minutes:minutes.upload:write task:task:writeonly"

        private const val PREFS_NAME = "feishu_minutes_prefs"
        private const val KEY_APP_ID = "app_id"
        private const val KEY_APP_SECRET = "app_secret"
        private const val KEY_FOLDER_TOKEN = "folder_token"
        private const val KEY_USE_LARK = "use_lark"
        private const val KEY_AUTO_UPLOAD = "auto_upload"
        private const val KEY_MANUAL_TOKEN = "manual_access_token"
        private const val KEY_GROUP_WEBHOOK = "group_webhook"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT = "expires_at_sec"
        private const val KEY_GRANTED_SCOPE = "granted_scope"
        private const val KEY_OAUTH_STATE = "oauth_state"
        private const val KEY_PKCE_VERIFIER = "pkce_verifier"
        private const val REFRESH_MARGIN_SEC = 180L

        fun generatePkceVerifier(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun computePkceChallenge(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        fun buildAuthorizeUrl(
            accountsBaseUrl: String,
            appId: String,
            state: String,
            codeChallenge: String? = null
        ): String {
            fun enc(v: String) = URLEncoder.encode(v, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val base = "$accountsBaseUrl/open-apis/authen/v1/authorize" +
                "?client_id=${enc(appId)}" +
                "&redirect_uri=${enc(REDIRECT_URI)}" +
                "&response_type=code" +
                "&scope=${enc(OAUTH_SCOPE)}" +
                "&state=${enc(state)}"
            return if (!codeChallenge.isNullOrBlank()) {
                "$base&code_challenge=${enc(codeChallenge)}&code_challenge_method=S256"
            } else {
                base
            }
        }

        @Throws(IOException::class)
        fun parseTokenResponse(jsonText: String): FeishuTokenPayload {
            val obj = runCatching { JSONObject(jsonText) }.getOrNull()
                ?: throw IOException("Invalid JSON from Feishu OAuth endpoint")
            val code = obj.optInt("code", 0)
            if (code != 0) {
                val msg = obj.optString("error_description", obj.optString("msg", "OAuth error $code"))
                throw IOException("Feishu OAuth failed ($code): $msg")
            }
            // Support both v2 top-level fields and v1 `data` wrapper.
            val container = obj.optJSONObject("data") ?: obj
            val accessToken = container.optString("access_token", "")
            if (accessToken.isBlank()) {
                throw IOException("Feishu OAuth response missing access_token")
            }
            val refreshToken = container.optString("refresh_token", "").ifBlank { null }
            val expiresIn = container.optLong("expires_in", 7200L)
            return FeishuTokenPayload(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresInSec = expiresIn
            )
        }
    }
}
