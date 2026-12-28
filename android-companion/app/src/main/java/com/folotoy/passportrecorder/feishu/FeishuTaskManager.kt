package com.folotoy.passportrecorder.feishu

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import com.folotoy.passportrecorder.BuildConfig
import com.folotoy.passportrecorder.ble.RecorderBleService
import com.folotoy.passportrecorder.storage.RecordingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

enum class VoiceTaskStatus {
    IDLE,
    TRANSCRIBING,
    CREATING,
    DONE,
    ERROR
}

data class VoiceTaskHistoryItem(
    val id: String,
    val summary: String,
    val taskUrl: String?,
    val dueHint: String?,
    val createdAtMs: Long
)

data class VoiceTaskUiState(
    val status: VoiceTaskStatus = VoiceTaskStatus.IDLE,
    val statusDetail: String = "长按设备下键（DOWN）说一句话，识别文字后发到飞书私聊",
    val lastRecording: RecordingItem? = null,
    val recentTasks: List<VoiceTaskHistoryItem> = emptyList()
)

data class ParsedDueInfo(
    val timestampMs: Long,
    val label: String
)

/**
 * Lightweight local Chinese due-date extractor so spoken reminders like
 * "明天下午把方案发给张三" automatically get a sensible Feishu Task due time.
 */
object FeishuTaskDueParser {
    fun inferDue(
        text: String,
        now: LocalDateTime = LocalDateTime.now(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): ParsedDueInfo? {
        val (targetDate, dateLabel) = when {
            text.contains("今晚") -> now.toLocalDate() to "今晚 21:00"
            text.contains("今天") || text.contains("今日") -> now.toLocalDate() to "今天 18:00"
            text.contains("明天") || text.contains("明日") -> now.toLocalDate().plusDays(1) to "明天 18:00"
            text.contains("后天") -> now.toLocalDate().plusDays(2) to "后天 18:00"
            else -> return null
        }

        val targetTime = when {
            text.contains("今晚") || text.contains("晚上") -> LocalTime.of(21, 0)
            text.contains("上午") || text.contains("早上") -> LocalTime.of(11, 0)
            text.contains("中午") -> LocalTime.of(13, 0)
            else -> LocalTime.of(18, 0)
        }

        val dt = LocalDateTime.of(targetDate, targetTime)
        val effective = if (dt.isBefore(now.plusMinutes(5))) now.plusHours(1) else dt
        val epochMs = effective.atZone(zoneId).toInstant().toEpochMilli()
        return ParsedDueInfo(timestampMs = epochMs, label = dateLabel)
    }
}

/**
 * Extracts a clean display reply and an ASCII-safe summary for the ESP32-C3 screen
 * from the Mac bridge's `🤖 [Codex]` Feishu message.
 */
object CodexReplyParser {
    private val DEVICE_LINE_REGEX = Regex("(?im)^\\s*DEVICE\\s*[:：]\\s*(.+)\\s*$")
    private val AUDIO_KEY_REGEX = Regex("(?im)^\\s*AUDIO_KEY\\s*[:：]\\s*(\\S+)\\s*$")

    fun stripDisplayHeader(rawReply: String): String {
        return rawReply
            .removePrefix("🤖 [Codex]")
            .lines()
            .filterNot { DEVICE_LINE_REGEX.matches(it) || AUDIO_KEY_REGEX.matches(it) }
            .joinToString("\n")
            .trim()
            .ifBlank { rawReply.removePrefix("🤖 [Codex]").trim() }
    }

    fun extractAudioKey(rawReply: String): String? {
        val match = AUDIO_KEY_REGEX.find(rawReply) ?: return null
        return match.groupValues[1].trim().ifBlank { null }
    }

    fun extractDeviceSummary(rawReply: String, maxChars: Int = 56): String {
        val match = DEVICE_LINE_REGEX.find(rawReply)
        val candidate = if (match != null) {
            match.groupValues[1].trim()
        } else {
            stripDisplayHeader(rawReply)
                .replace(Regex("[\\r\\n]+"), " ")
                .trim()
        }
        val ascii = buildString {
            for (ch in candidate) {
                if (ch.code in 0x20..0x7E) append(ch)
            }
        }.replace(Regex("\\s+"), " ").trim()

        return if (ascii.isNotBlank()) {
            ascii.take(maxChars)
        } else {
            "Codex replied (see Feishu)"
        }
    }
}

/**
 * Converts a short voice memo streamed from the ESP32-C3 (HOLD DOWN key) into a
 * Feishu Task via Feishu Speech-to-Text (`speech_to_text/v1/speech/file_recognize`)
 * + Feishu Task v2 (`POST /open-apis/task/v2/tasks`) using the user's OAuth token.
 */
class FeishuTaskManager private constructor(private val appContext: Context) {

    private val authManager = FeishuAuthManager(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var cachedUserOpenId: String? = null

    private val _uiState = MutableStateFlow(VoiceTaskUiState())
    val uiState: StateFlow<VoiceTaskUiState> = _uiState.asStateFlow()

    fun createTaskFromVoice(item: RecordingItem) {
        scope.launch {
            _uiState.update {
                it.copy(
                    status = VoiceTaskStatus.TRANSCRIBING,
                    statusDetail = "正在飞书语音转文字…",
                    lastRecording = item
                )
            }

            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AIPassport:CodexVoiceWait")?.apply {
                    setReferenceCounted(false)
                    acquire(210_000L)
                }
            }.getOrNull()

            try {
                val wavBytes = appContext.contentResolver.openInputStream(item.uri)?.use { it.readBytes() }
                    ?: throw IOException("无法读取录音文件")
                if (wavBytes.size <= 44) {
                    throw IOException("录音太短，未采集到语音")
                }

                // Feishu file_recognize accepts <= 60s of 16kHz 16-bit mono PCM (1,920,000 bytes).
                val pcmLen = (wavBytes.size - 44).coerceAtMost(MAX_ASR_PCM_BYTES)
                val pcmBytes = wavBytes.copyOfRange(44, 44 + pcmLen)
                val transcript = transcribeViaFeishuAsr(pcmBytes)

                _uiState.update {
                    it.copy(
                        status = VoiceTaskStatus.CREATING,
                        statusDetail = "识别成功：「${transcript.take(24)}」，正在发送到「工牌闪念」群…"
                    )
                }

                val cfg = authManager.loadConfig()
                val tenantToken = runCatching { fetchTenantAccessToken(cfg) }.getOrNull()
                val baselineIds = if (tenantToken != null) {
                    runCatching { fetchRecentMessageIds(cfg.apiBaseUrl, tenantToken, PAIPAI_P2P_CHAT_ID) }
                        .getOrDefault(emptySet())
                } else {
                    emptySet()
                }
                val sentAtSec = System.currentTimeMillis() / 1000L
                val msgId = sendToFeishuGroupWebhook(text = "🎙️ 工牌闪念\n$transcript")

                val entry = VoiceTaskHistoryItem(
                    id = msgId.ifBlank { UUID.randomUUID().toString() },
                    summary = transcript,
                    taskUrl = null,
                    dueHint = "已发给本机 Codex，等待执行结果…",
                    createdAtMs = System.currentTimeMillis()
                )
                _uiState.update { state ->
                    state.copy(
                        status = VoiceTaskStatus.CREATING,
                        statusDetail = "已发送，等待本机 Codex 返回结果…",
                        recentTasks = (listOf(entry) + state.recentTasks).take(10)
                    )
                }

                // Wait for Mac bridge's `🤖 [Codex]` reply in 「派派」 P2P, then push card + voice to device.
                val (codexReply, pollError) = pollForCodexReply(
                    cfg = cfg,
                    initialToken = tenantToken,
                    baselineIds = baselineIds,
                    sentAtSec = sentAtSec
                )
                if (codexReply != null) {
                    val cleanFull = CodexReplyParser.stripDisplayHeader(codexReply)
                    val deviceBody = CodexReplyParser.extractDeviceSummary(codexReply)
                    RecorderBleService.pushNoteAckToDevice(
                        ok = true,
                        title = "CODEX",
                        body = deviceBody,
                        durationMs = 15000
                    )
                    val audioKey = CodexReplyParser.extractAudioKey(codexReply)
                    val spokenOnDevice = if (audioKey != null) {
                        val adpcm = runCatching { downloadFeishuFileBytes(audioKey) }.getOrNull()
                        if (adpcm != null && adpcm.size >= 208) {
                            RecorderBleService.pushAudioToDevice(adpcm)
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                    val updatedEntry = entry.copy(
                        summary = cleanFull,
                        dueHint = if (spokenOnDevice) {
                            "Codex 已语音播报并推送至设备"
                        } else {
                            "Codex 已回复并推送至设备"
                        }
                    )
                    _uiState.update { state ->
                        state.copy(
                            status = VoiceTaskStatus.DONE,
                            statusDetail = "Codex：${cleanFull.take(48)}",
                            recentTasks = (listOf(updatedEntry) + state.recentTasks.filterNot { it.id == entry.id }).take(10)
                        )
                    }
                    postTaskCreatedNotification(updatedEntry)
                } else {
                    _uiState.update { state ->
                        state.copy(
                            status = VoiceTaskStatus.DONE,
                            statusDetail = "等待 Codex 回复超时（${pollError ?: "3分钟内未收到新回复"}）"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Voice-to-Feishu-Group failed", e)
                RecorderBleService.pushNoteAckToDevice(
                    ok = false,
                    title = "SEND FAILED",
                    body = (e.message ?: "Error").take(50)
                )
                _uiState.update {
                    it.copy(
                        status = VoiceTaskStatus.ERROR,
                        statusDetail = "发送失败：${e.message ?: "未知错误"}"
                    )
                }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
            }
        }
    }

    fun retryLast() {
        val last = _uiState.value.lastRecording ?: return
        createTaskFromVoice(last)
    }

    /**
     * Deterministic workflow trigger from device (e.g. UP double-click -> `book_room`).
     * Bypasses LLM completely on the Mac bridge and streams the booked room result + voice back.
     */
    fun triggerWorkflow(workflowName: String) {
        scope.launch {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AIPassport:WorkflowWait")?.apply {
                    setReferenceCounted(false)
                    acquire(60_000L)
                }
            }.getOrNull()

            _uiState.update {
                it.copy(
                    status = VoiceTaskStatus.CREATING,
                    statusDetail = "正在执行固化工作流：$workflowName（不走模型）…"
                )
            }
            try {
                val cfg = authManager.loadConfig()
                val tenantToken = runCatching { fetchTenantAccessToken(cfg) }.getOrNull()
                val baselineIds = if (tenantToken != null) {
                    runCatching { fetchRecentMessageIds(cfg.apiBaseUrl, tenantToken, PAIPAI_P2P_CHAT_ID) }
                        .getOrDefault(emptySet())
                } else {
                    emptySet()
                }
                val sentAtSec = System.currentTimeMillis() / 1000L
                val msgId = sendToFeishuGroupWebhook(text = "⚡ WORKFLOW:$workflowName")

                val entry = VoiceTaskHistoryItem(
                    id = msgId.ifBlank { UUID.randomUUID().toString() },
                    summary = "⚡ 一键工作流：$workflowName",
                    taskUrl = null,
                    dueHint = "正在执行工作流：$workflowName…",
                    createdAtMs = System.currentTimeMillis()
                )
                _uiState.update { state ->
                    state.copy(recentTasks = (listOf(entry) + state.recentTasks).take(10))
                }

                val (reply, pollError) = pollForCodexReply(
                    cfg = cfg,
                    initialToken = tenantToken,
                    baselineIds = baselineIds,
                    sentAtSec = sentAtSec,
                    timeoutMs = 45_000L,
                    intervalMs = 1_500L
                )
                if (reply != null) {
                    val cleanFull = CodexReplyParser.stripDisplayHeader(reply)
                    val deviceBody = CodexReplyParser.extractDeviceSummary(reply)
                    RecorderBleService.pushNoteAckToDevice(
                        ok = !cleanFull.contains("失败") && !cleanFull.contains("没有空闲"),
                        title = "ROOM BOOKED",
                        body = deviceBody,
                        durationMs = 15000
                    )
                    val audioKey = CodexReplyParser.extractAudioKey(reply)
                    if (audioKey != null) {
                        val adpcm = runCatching { downloadFeishuFileBytes(audioKey) }.getOrNull()
                        if (adpcm != null && adpcm.size >= 208) {
                            RecorderBleService.pushAudioToDevice(adpcm)
                        }
                    }
                    val updated = entry.copy(summary = cleanFull, dueHint = "工作流执行完成并已播报")
                    _uiState.update { state ->
                        state.copy(
                            status = VoiceTaskStatus.DONE,
                            statusDetail = cleanFull.take(48),
                            recentTasks = (listOf(updated) + state.recentTasks.filterNot { it.id == entry.id }).take(10)
                        )
                    }
                    postTaskCreatedNotification(updated)
                } else {
                    RecorderBleService.pushNoteAckToDevice(
                        ok = false,
                        title = "WORKFLOW ERR",
                        body = (pollError ?: "Timeout").take(50),
                        durationMs = 8000
                    )
                    _uiState.update {
                        it.copy(
                            status = VoiceTaskStatus.ERROR,
                            statusDetail = "工作流超时（${pollError ?: "未收到返回"}）"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Workflow $workflowName failed", e)
                RecorderBleService.pushNoteAckToDevice(
                    ok = false,
                    title = "WORKFLOW ERR",
                    body = (e.message ?: "Error").take(50),
                    durationMs = 8000
                )
                _uiState.update {
                    it.copy(
                        status = VoiceTaskStatus.ERROR,
                        statusDetail = "工作流失败：${e.message ?: "未知错误"}"
                    )
                }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
            }
        }
    }

    fun createTestTask(onResult: (Result<String>) -> Unit = {}) {
        scope.launch {
            _uiState.update {
                it.copy(
                    status = VoiceTaskStatus.CREATING,
                    statusDetail = "正在测试发送到「工牌闪念」群…"
                )
            }
            try {
                val summary = "🎙️ AI Passport 测试消息（${java.time.LocalTime.now().withNano(0)}）"
                val msgId = sendToFeishuGroupWebhook(text = summary)
                RecorderBleService.pushNoteAckToDevice(
                    ok = true,
                    title = "SENT TO GROUP!",
                    body = "Test message delivered"
                )
                val entry = VoiceTaskHistoryItem(
                    id = msgId.ifBlank { UUID.randomUUID().toString() },
                    summary = summary,
                    taskUrl = null,
                    dueHint = "已发到「工牌闪念」群",
                    createdAtMs = System.currentTimeMillis()
                )
                _uiState.update { state ->
                    state.copy(
                        status = VoiceTaskStatus.DONE,
                        statusDetail = "已发送到「工牌闪念」群并回传设备！",
                        recentTasks = (listOf(entry) + state.recentTasks).take(10)
                    )
                }
                postTaskCreatedNotification(entry)
                onResult(Result.success(summary))
            } catch (e: Exception) {
                Log.e(TAG, "Test Feishu Group failed", e)
                RecorderBleService.pushNoteAckToDevice(
                    ok = false,
                    title = "SEND FAILED",
                    body = (e.message ?: "Error").take(50)
                )
                _uiState.update {
                    it.copy(
                        status = VoiceTaskStatus.ERROR,
                        statusDetail = "测试发群失败：${e.message ?: "未知错误"}"
                    )
                }
                onResult(Result.failure(e))
            }
        }
    }

    @Throws(IOException::class)
    private fun sendToFeishuGroupWebhook(text: String): String {
        val cfg = authManager.loadConfig()
        val webhook = cfg.groupWebhook.trim()
        if (webhook.isBlank()) {
            throw IOException("未配置「工牌闪念」群 Webhook 地址")
        }
        val body = JSONObject().apply {
            put("msg_type", "text")
            put("content", JSONObject().put("text", text))
        }
        val respText = postJson(
            stepName = "发送工牌闪念群",
            urlStr = webhook,
            bearerToken = null,
            body = body
        )
        val json = JSONObject(respText)
        val code = json.optInt("code", json.optInt("StatusCode", 0))
        if (code != 0) {
            val msg = json.optString("msg", json.optString("StatusMessage", "unknown"))
            throw IOException("群机器人返回错误 ($code): $msg")
        }
        return UUID.randomUUID().toString()
    }

    /**
     * Polls the configured P2P reply chat for the Mac bridge's `🤖 [Codex]` final reply
     * not in [baselineIds]. Immune to phone/server clock skew.
     */
    private suspend fun pollForCodexReply(
        cfg: FeishuConfig,
        initialToken: String?,
        baselineIds: Set<String>,
        sentAtSec: Long,
        timeoutMs: Long = 190_000L,
        intervalMs: Long = 2_000L
    ): Pair<String?, String?> {
        val deadline = System.currentTimeMillis() + timeoutMs
        val tenantToken = initialToken ?: runCatching { fetchTenantAccessToken(cfg) }.getOrElse {
            return null to "获取应用令牌失败: ${it.message}"
        }
        var lastError: String? = null

        while (System.currentTimeMillis() < deadline) {
            delay(intervalMs)
            val res = runCatching {
                fetchLatestCodexMessageAfter(
                    apiBaseUrl = cfg.apiBaseUrl,
                    bearerToken = tenantToken,
                    chatId = PAIPAI_P2P_CHAT_ID,
                    baselineIds = baselineIds,
                    sentAtSec = sentAtSec
                )
            }
            if (res.isSuccess) {
                val reply = res.getOrNull()
                if (!reply.isNullOrBlank()) {
                    return reply to null
                }
            } else {
                lastError = res.exceptionOrNull()?.message
            }
        }
        return null to lastError
    }

    @Throws(IOException::class)
    private fun fetchRecentMessageIds(
        apiBaseUrl: String,
        bearerToken: String,
        chatId: String
    ): Set<String> {
        val items = fetchChatMessageItems(apiBaseUrl, bearerToken, chatId)
        val ids = HashSet<String>()
        for (i in 0 until items.length()) {
            val id = items.optJSONObject(i)?.optString("message_id", "").orEmpty()
            if (id.isNotBlank()) ids.add(id)
        }
        return ids
    }

    @Throws(IOException::class)
    private fun fetchChatMessageItems(
        apiBaseUrl: String,
        bearerToken: String,
        chatId: String
    ): org.json.JSONArray {
        val url = "$apiBaseUrl/open-apis/im/v1/messages" +
            "?container_id_type=chat&container_id=$chatId&sort_type=ByCreateTimeDesc&page_size=6"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $bearerToken")
        }
        val respText = try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code: ${text.take(120)}")
            }
            text
        } finally {
            conn.disconnect()
        }
        val root = JSONObject(respText)
        val code = root.optInt("code", -1)
        if (code != 0) {
            throw IOException("API $code: ${root.optString("msg", "unknown")}")
        }
        return root.optJSONObject("data")?.optJSONArray("items") ?: org.json.JSONArray()
    }

    @Throws(IOException::class)
    private fun downloadFeishuFileBytes(fileKey: String): ByteArray {
        val cfg = authManager.loadConfig()
        val tenantToken = fetchTenantAccessToken(cfg)
        val url = "${cfg.apiBaseUrl}/open-apis/im/v1/files/$fileKey"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $tenantToken")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("Download audio HTTP $code")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun fetchLatestCodexMessageAfter(
        apiBaseUrl: String,
        bearerToken: String,
        chatId: String,
        baselineIds: Set<String>,
        sentAtSec: Long
    ): String? {
        val items = fetchChatMessageItems(apiBaseUrl, bearerToken, chatId)
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val mid = item.optString("message_id", "")
            if (mid.isNotBlank() && mid in baselineIds) continue
            if (baselineIds.isEmpty()) {
                val createTimeMs = item.optString("create_time", "0").toLongOrNull() ?: 0L
                val createSec = if (createTimeMs > 10_000_000_000L) createTimeMs / 1000L else createTimeMs
                if (createSec < sentAtSec - 15L) continue
            }

            val rawBody = item.optJSONObject("body")?.optString("content", "").orEmpty()
            val text = runCatching { JSONObject(rawBody).optString("text", "") }
                .getOrDefault(rawBody)
                .trim()
            if (text.startsWith(CODEX_REPLY_PREFIX)) {
                return text
            }
        }
        return null
    }

    @Throws(IOException::class)
    private fun fetchTenantAccessToken(cfg: FeishuConfig): String {
        if (cfg.appId.isBlank() || cfg.appSecret.isBlank()) {
            throw IOException("缺少飞书 App ID / Secret")
        }
        val tokenResp = postJson(
            stepName = "获取应用令牌",
            urlStr = "${cfg.apiBaseUrl}/open-apis/auth/v3/tenant_access_token/internal",
            bearerToken = null,
            body = JSONObject().apply {
                put("app_id", cfg.appId)
                put("app_secret", cfg.appSecret)
            }
        )
        val tokenJson = JSONObject(tokenResp)
        if (tokenJson.optInt("code", -1) != 0) {
            throw IOException("获取飞书应用令牌失败: ${tokenJson.optString("msg", "unknown")}")
        }
        val tenantToken = tokenJson.optString("tenant_access_token", "")
        if (tenantToken.isBlank()) {
            throw IOException("tenant_access_token 为空")
        }
        return tenantToken
    }

    @Throws(IOException::class)
    private fun sendFeishuPrivateMessage(text: String): String {
        val cfg = authManager.loadConfig()
        val userToken = authManager.getValidAccessToken()
        val myOpenId = fetchCurrentUserOpenId(cfg.apiBaseUrl, userToken)
            ?: throw IOException("无法获取当前用户 open_id，请先重新授权飞书")
        val tenantToken = fetchTenantAccessToken(cfg)

        val contentJson = JSONObject().put("text", text).toString()
        val body = JSONObject().apply {
            put("receive_id", myOpenId)
            put("msg_type", "text")
            put("content", contentJson)
        }
        val respText = postJson(
            stepName = "发送飞书私聊",
            urlStr = "${cfg.apiBaseUrl}/open-apis/im/v1/messages?receive_id_type=open_id",
            bearerToken = tenantToken,
            body = body
        )
        val json = JSONObject(respText)
        val code = json.optInt("code", -1)
        if (code != 0) {
            throw IOException("发送飞书私聊失败 ($code): ${json.optString("msg", "unknown")}")
        }
        return json.optJSONObject("data")?.optString("message_id", "").orEmpty()
    }

    @Throws(IOException::class)
    private fun transcribeViaFeishuAsr(pcmBytes: ByteArray): String {
        val cfg = authManager.loadConfig()
        if (cfg.appId.isBlank() || cfg.appSecret.isBlank()) {
            throw IOException("缺少飞书 App ID / Secret，无法调用语音识别")
        }

        val tokenResp = postJson(
            stepName = "获取应用令牌",
            urlStr = "${cfg.apiBaseUrl}/open-apis/auth/v3/tenant_access_token/internal",
            bearerToken = null,
            body = JSONObject().apply {
                put("app_id", cfg.appId)
                put("app_secret", cfg.appSecret)
            }
        )
        val tokenJson = JSONObject(tokenResp)
        if (tokenJson.optInt("code", -1) != 0) {
            throw IOException("获取飞书应用令牌失败: ${tokenJson.optString("msg", "unknown")}")
        }
        val tenantToken = tokenJson.optString("tenant_access_token", "")
        if (tenantToken.isBlank()) {
            throw IOException("tenant_access_token 为空")
        }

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
            stepName = "飞书语音识别",
            urlStr = "${cfg.apiBaseUrl}/open-apis/speech_to_text/v1/speech/file_recognize",
            bearerToken = tenantToken,
            body = asrBody
        )
        val asrJson = JSONObject(asrResp)
        if (asrJson.optInt("code", -1) != 0) {
            throw IOException("飞书语音识别失败 (${asrJson.optInt("code")}): ${asrJson.optString("msg")}")
        }
        val text = asrJson.optJSONObject("data")?.optString("recognition_text", "").orEmpty().trim()
        if (text.isBlank()) {
            throw IOException("未识别到有效语音内容")
        }
        return text
    }

    private data class CreatedTaskResult(val guid: String, val url: String?)

    private fun fetchCurrentUserOpenId(apiBaseUrl: String, userToken: String): String? {
        cachedUserOpenId?.let { return it }
        return runCatching {
            val conn = (URL("$apiBaseUrl/open-apis/authen/v1/user_info").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer $userToken")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val json = JSONObject(text)
                if (json.optInt("code", -1) != 0) return@runCatching null
                val openId = json.optJSONObject("data")?.optString("open_id", "").orEmpty().trim()
                if (openId.isNotBlank()) {
                    cachedUserOpenId = openId
                    openId
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    @Throws(IOException::class)
    private fun createFeishuTask(summary: String, due: ParsedDueInfo?): CreatedTaskResult {
        val cfg = authManager.loadConfig()
        val userToken = authManager.getValidAccessToken()
        val myOpenId = fetchCurrentUserOpenId(cfg.apiBaseUrl, userToken)

        val body = JSONObject().apply {
            put("summary", summary.take(200))
            put("description", "来自 AI Passport 语音闪念")
            if (!myOpenId.isNullOrBlank()) {
                put(
                    "members",
                    org.json.JSONArray().put(
                        JSONObject().apply {
                            put("id", myOpenId)
                            put("type", "user")
                            put("role", "assignee")
                        }
                    )
                )
            }
            if (due != null) {
                put(
                    "due",
                    JSONObject().apply {
                        put("timestamp", due.timestampMs.toString())
                        put("is_all_day", false)
                    }
                )
            }
        }

        val respText = postJson(
            stepName = "创建飞书待办",
            urlStr = "${cfg.apiBaseUrl}/open-apis/task/v2/tasks?user_id_type=open_id",
            bearerToken = userToken,
            body = body
        )
        val json = JSONObject(respText)
        val code = json.optInt("code", -1)
        if (code != 0) {
            val msg = json.optString("msg", "unknown")
            throw IOException("飞书建待办失败 ($code): $msg（请确认已在飞书后台开通 task:task:writeonly 并重新授权）")
        }
        val taskObj = json.optJSONObject("data")?.optJSONObject("task")
        val guid = taskObj?.optString("guid", "").orEmpty()
        val url = taskObj?.optString("url", "").orEmpty().ifBlank { null }
        return CreatedTaskResult(guid = guid, url = url)
    }

    private fun postTaskCreatedNotification(item: VoiceTaskHistoryItem) {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                TASK_CHANNEL_ID,
                "语音闪念待办",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "通过 AI Passport 语音闪念创建的飞书待办提醒"
            }
            nm.createNotificationChannel(ch)
        }

        val openIntent = if (!item.taskUrl.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW, Uri.parse(item.taskUrl))
        } else {
            appContext.packageManager.getLaunchIntentForPackage(appContext.packageName) ?: Intent()
        }
        val pi = PendingIntent.getActivity(
            appContext,
            TASK_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = buildString {
            append(item.summary)
            if (!item.dueHint.isNullOrBlank()) {
                append("\n截止：${item.dueHint}")
            }
        }
        val notification = NotificationCompat.Builder(appContext, TASK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setContentTitle("💬 语音闪念已发到飞书私聊")
            .setContentText(item.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm.notify(TASK_NOTIFICATION_ID, notification) }
    }

    @Throws(IOException::class)
    private fun postJson(stepName: String, urlStr: String, bearerToken: String?, body: JSONObject): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw IOException("[$stepName] HTTP $status: ${text.take(240)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "FeishuTaskManager"
        private val PAIPAI_P2P_CHAT_ID: String = BuildConfig.FEISHU_PAIPAI_P2P_CHAT_ID
        private const val CODEX_REPLY_PREFIX = "🤖 [Codex]"
        private const val MAX_ASR_PCM_BYTES = 16000 * 2 * 60 // 60 seconds @ 16kHz 16-bit mono
        private const val TASK_CHANNEL_ID = "feishu_voice_task"
        private const val TASK_NOTIFICATION_ID = 4301

        @Volatile
        private var instance: FeishuTaskManager? = null

        fun getInstance(context: Context): FeishuTaskManager {
            return instance ?: synchronized(this) {
                instance ?: FeishuTaskManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
