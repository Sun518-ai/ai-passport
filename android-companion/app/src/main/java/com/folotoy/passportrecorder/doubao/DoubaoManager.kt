package com.folotoy.passportrecorder.doubao

import android.content.Context
import android.util.Base64
import android.util.Log
import com.folotoy.passportrecorder.feishu.FeishuAuthManager
import com.folotoy.passportrecorder.storage.RecordingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors

data class DoubaoConfig(
    val apiBaseUrl: String = DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    val sendAudioDirectly: Boolean = false
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://ark.cn-beijing.volces.com/api/v3"
        const val DEFAULT_MODEL = "doubao-1-5-pro-32k-250115"
    }
}

enum class DoubaoStatus {
    IDLE,
    TRANSCRIBING,
    THINKING,
    DONE,
    ERROR
}

data class DoubaoUiState(
    val config: DoubaoConfig = DoubaoConfig(),
    val status: DoubaoStatus = DoubaoStatus.IDLE,
    val lastFileName: String? = null,
    val lastTranscript: String? = null,
    val lastReply: String? = null,
    val statusDetail: String = "Press DOWN on device to ask Doubao"
)

/**
 * Handles DOWN-button Doubao voice queries on Android:
 * 1) Direct multimodal audio (`input_audio`) to Volcengine Ark / OpenAI-compatible Doubao API, OR
 * 2) Feishu `speech_to_text/v1/speech/file_recognize` (16kHz PCM) -> Doubao `chat/completions`.
 */
class DoubaoManager private constructor(private val appContext: Context) {

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val feishuAuth = FeishuAuthManager(appContext)
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "DoubaoVoice") }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private val _uiState = MutableStateFlow(
        DoubaoUiState(
            config = loadConfig(),
            statusDetail = buildIdleDetail(loadConfig())
        )
    )
    val uiState: StateFlow<DoubaoUiState> = _uiState.asStateFlow()

    fun loadConfig(): DoubaoConfig {
        return DoubaoConfig(
            apiBaseUrl = prefs.getString(KEY_BASE_URL, DoubaoConfig.DEFAULT_BASE_URL)
                .orEmpty().trim().ifBlank { DoubaoConfig.DEFAULT_BASE_URL },
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty().trim(),
            model = prefs.getString(KEY_MODEL, DoubaoConfig.DEFAULT_MODEL)
                .orEmpty().trim().ifBlank { DoubaoConfig.DEFAULT_MODEL },
            sendAudioDirectly = prefs.getBoolean(KEY_AUDIO_DIRECT, false)
        )
    }

    fun saveConfig(config: DoubaoConfig) {
        val clean = config.copy(
            apiBaseUrl = config.apiBaseUrl.trim().trimEnd('/').ifBlank { DoubaoConfig.DEFAULT_BASE_URL },
            apiKey = config.apiKey.trim(),
            model = config.model.trim().ifBlank { DoubaoConfig.DEFAULT_MODEL }
        )
        prefs.edit()
            .putString(KEY_BASE_URL, clean.apiBaseUrl)
            .putString(KEY_API_KEY, clean.apiKey)
            .putString(KEY_MODEL, clean.model)
            .putBoolean(KEY_AUDIO_DIRECT, clean.sendAudioDirectly)
            .apply()
        _uiState.update {
            it.copy(
                config = clean,
                statusDetail = buildIdleDetail(clean)
            )
        }
    }

    fun processVoiceRecording(item: RecordingItem) {
        scope.launch {
            val cfg = loadConfig()
            _uiState.update {
                it.copy(
                    config = cfg,
                    status = DoubaoStatus.TRANSCRIBING,
                    lastFileName = item.displayName,
                    statusDetail = "Reading voice recording…"
                )
            }

            try {
                val wavBytes = appContext.contentResolver.openInputStream(item.uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read recording ${item.displayName}")
                if (wavBytes.size <= 44) {
                    throw IOException("Recording too short")
                }

                if (cfg.sendAudioDirectly && cfg.apiKey.isNotBlank()) {
                    _uiState.update {
                        it.copy(status = DoubaoStatus.THINKING, statusDetail = "Sending audio to Doubao…")
                    }
                    val reply = callDoubaoWithAudio(cfg, wavBytes)
                    _uiState.update {
                        it.copy(
                            status = DoubaoStatus.DONE,
                            lastTranscript = "(Audio sent directly)",
                            lastReply = reply,
                            statusDetail = "Doubao replied"
                        )
                    }
                    return@launch
                }

                // Step 1: Transcribe 16kHz mono PCM via Feishu Speech-to-Text API
                _uiState.update {
                    it.copy(status = DoubaoStatus.TRANSCRIBING, statusDetail = "Transcribing via Feishu ASR…")
                }
                val pcmBytes = wavBytes.copyOfRange(44, wavBytes.size)
                val transcript = transcribeViaFeishuAsr(pcmBytes)

                if (cfg.apiKey.isBlank()) {
                    _uiState.update {
                        it.copy(
                            status = DoubaoStatus.DONE,
                            lastTranscript = transcript,
                            lastReply = null,
                            statusDetail = "Transcribed! Add Doubao Ark API Key in Setup to auto-reply."
                        )
                    }
                    return@launch
                }

                // Step 2: Send transcript to Doubao (Volcengine Ark / OpenAI-compatible)
                _uiState.update {
                    it.copy(
                        status = DoubaoStatus.THINKING,
                        lastTranscript = transcript,
                        statusDetail = "Asking Doubao…"
                    )
                }
                val reply = callDoubaoWithText(cfg, transcript)
                _uiState.update {
                    it.copy(
                        status = DoubaoStatus.DONE,
                        lastTranscript = transcript,
                        lastReply = reply,
                        statusDetail = "Doubao replied"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Doubao voice query failed", e)
                _uiState.update {
                    it.copy(
                        status = DoubaoStatus.ERROR,
                        statusDetail = "Error: ${e.message ?: "failed"}"
                    )
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun transcribeViaFeishuAsr(pcmBytes: ByteArray): String {
        val feishuCfg = feishuAuth.loadConfig()
        if (feishuCfg.appId.isBlank() || feishuCfg.appSecret.isBlank()) {
            throw IOException("Feishu App ID/Secret required for ASR (or enable direct audio in Doubao Setup)")
        }

        // 1. Fetch tenant_access_token
        val tokenBody = JSONObject().apply {
            put("app_id", feishuCfg.appId)
            put("app_secret", feishuCfg.appSecret)
        }
        val tokenResp = postJson(
            "${feishuCfg.apiBaseUrl}/open-apis/auth/v3/tenant_access_token/internal",
            null,
            tokenBody
        )
        val tokenJson = JSONObject(tokenResp)
        if (tokenJson.optInt("code", -1) != 0) {
            throw IOException("Feishu token error: ${tokenJson.optString("msg", "unknown")}")
        }
        val tenantToken = tokenJson.optString("tenant_access_token", "")
        if (tenantToken.isBlank()) {
            throw IOException("Missing tenant_access_token")
        }

        // 2. Call speech_to_text/v1/speech/file_recognize (max 60s 16kHz PCM)
        val speechB64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val asrBody = JSONObject().apply {
            put("speech", JSONObject().put("speech", speechB64))
            put(
                "config",
                JSONObject().apply {
                    put("file_id", UUID.randomUUID().toString().replace("-", "").take(16))
                    put("format", "pcm")
                    put("engine_type", "16k_auto")
                }
            )
        }
        val asrResp = postJson(
            "${feishuCfg.apiBaseUrl}/open-apis/speech_to_text/v1/speech/file_recognize",
            tenantToken,
            asrBody
        )
        val asrJson = JSONObject(asrResp)
        if (asrJson.optInt("code", -1) != 0) {
            throw IOException("Feishu ASR (${asrJson.optInt("code")}): ${asrJson.optString("msg")}")
        }
        val text = asrJson.optJSONObject("data")?.optString("recognition_text", "").orEmpty().trim()
        if (text.isBlank()) {
            throw IOException("No speech recognized")
        }
        return text
    }

    @Throws(IOException::class)
    private fun callDoubaoWithText(cfg: DoubaoConfig, userText: String): String {
        val body = JSONObject().apply {
            put("model", cfg.model)
            put(
                "messages",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("role", "system")
                            put("content", "你是用户的随身语音助手豆包，请用简洁清晰的中文直接回答。")
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("role", "user")
                            put("content", userText)
                        }
                    )
                }
            )
        }
        val resp = postJson("${cfg.apiBaseUrl}/chat/completions", cfg.apiKey, body)
        return parseChatCompletionReply(resp)
    }

    @Throws(IOException::class)
    private fun callDoubaoWithAudio(cfg: DoubaoConfig, wavBytes: ByteArray): String {
        val wavB64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val contentArr = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("type", "input_audio")
                    put(
                        "input_audio",
                        JSONObject().apply {
                            put("data", wavB64)
                            put("format", "wav")
                        }
                    )
                }
            )
        }
        val body = JSONObject().apply {
            put("model", cfg.model)
            put(
                "messages",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("role", "system")
                            put("content", "你是用户的随身语音助手豆包，请听懂用户的语音并用简洁清晰的中文直接回答。")
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("role", "user")
                            put("content", contentArr)
                        }
                    )
                }
            )
        }
        val resp = postJson("${cfg.apiBaseUrl}/chat/completions", cfg.apiKey, body)
        return parseChatCompletionReply(resp)
    }

    @Throws(IOException::class)
    private fun postJson(urlStr: String, bearerToken: String?, body: JSONObject): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 60_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code: ${text.take(200)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun buildIdleDetail(cfg: DoubaoConfig): String {
        return if (cfg.apiKey.isNotBlank()) {
            "Ready (${cfg.model}) · Press DOWN to ask"
        } else {
            "Tap Setup to add Doubao Ark API Key (DOWN key)"
        }
    }

    companion object {
        private const val TAG = "DoubaoManager"
        private const val PREFS_NAME = "doubao_voice_prefs"
        private const val KEY_BASE_URL = "api_base_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_AUDIO_DIRECT = "send_audio_directly"

        @Volatile
        private var instance: DoubaoManager? = null

        fun getInstance(context: Context): DoubaoManager {
            return instance ?: synchronized(this) {
                instance ?: DoubaoManager(context.applicationContext).also { instance = it }
            }
        }

        @Throws(IOException::class)
        fun parseChatCompletionReply(jsonText: String): String {
            val root = JSONObject(jsonText)
            val choices = root.optJSONArray("choices")
                ?: throw IOException("Missing choices in Doubao response")
            if (choices.length() == 0) {
                throw IOException("Empty choices in Doubao response")
            }
            val msg = choices.getJSONObject(0).optJSONObject("message")
                ?: throw IOException("Missing message in Doubao response")
            val content = msg.optString("content", "").trim()
            if (content.isBlank()) {
                throw IOException("Empty reply from Doubao")
            }
            return content
        }
    }
}
