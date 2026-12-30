package com.folotoy.passportrecorder.feishu

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.DataInputStream
import androidx.core.app.NotificationCompat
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
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

enum class VoiceTaskStatus {
    IDLE,
    TRANSCRIBING,
    CREATING,
    DISPATCHED,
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
    val statusDetail: String = "输入文字发送给电脑上的 Codex，或使用工牌触发工作流和语音闪念。",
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
            .ifBlank { "请在飞书查看回复" }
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


/** All input paths share the same signed dispatch, response matching and playback policy. */
class FeishuTaskManager private constructor(private val appContext: Context) {
    private val authManager = FeishuAuthManager(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(VoiceTaskUiState())
    val uiState: StateFlow<VoiceTaskUiState> = _uiState.asStateFlow()

    fun createTaskFromVoice(item: RecordingItem) = submit("task", recording = item)

    fun sendTextTask(text: String) = submit("task", text)

    fun triggerWorkflow(workflowName: String) = submit("workflow", workflowName)

    fun retryLast() {
        _uiState.value.lastRecording?.let { createTaskFromVoice(it) }
    }

    private fun submit(kind: String, content: String = "", recording: RecordingItem? = null) {
        scope.launch {
            val id = PassportBridge.newId()
            val pm = appContext.getSystemService(PowerManager::class.java)
            val lock = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AIPassport:Bridge")?.apply {
                    acquire(if (recording == null) 240_000L else 300_000L)
                }
            }.getOrNull()
            var submitted = false
            var attempted = false
            try {
                val config = authManager.loadConfig()
                PassportBridge.configError(config)?.let { throw BridgeFailure(it) }
                val client = BridgeClient(config)
                val body = if (recording != null) {
                    if (!config.hasAppCredentials) {
                        throw BridgeFailure("语音闪念需要飞书 App ID 和 App Secret，请在设置中填写")
                    }
                    _uiState.update { it.copy(status = VoiceTaskStatus.TRANSCRIBING, statusDetail = "正在识别语音…") }
                    client.transcribe(readPcm(recording))
                } else {
                    content
                }
                val request = try {
                    PassportBridge.request(kind, body, RecorderBleService.uiState.value.voiceEnabled, config.pairingKey, id)
                } catch (_: IllegalArgumentException) {
                    throw BridgeFailure(if (kind == "workflow") "工作流名称无效" else "任务内容为空或超出 4096 字节")
                }
                _uiState.update { it.copy(status = VoiceTaskStatus.CREATING, statusDetail = "正在发送到目标群…") }
                val baselineIds = if (config.hasAppCredentials) {
                    runCatching { client.recentMessageIds() }.getOrDefault(emptySet())
                } else {
                    emptySet()
                }
                attempted = true
                val awaitReply = client.send(request) == BridgeClient.Delivery.AWAIT_REPLY
                submitted = true
                val entry = VoiceTaskHistoryItem(
                    id = id, summary = body, taskUrl = null,
                    dueHint = if (awaitReply) "已派发，等待电脑回复" else "已派发，结果请在飞书查看",
                    createdAtMs = System.currentTimeMillis()
                )
                showEntry(entry, if (awaitReply) VoiceTaskStatus.CREATING else VoiceTaskStatus.DISPATCHED)
                if (!awaitReply) {
                    RecorderBleService.pushNoteAckToDevice(true, "SENT", "See Feishu for results")
                    return@launch
                }

                val reply = pollForReply(client, id, baselineIds)
                val summary = CodexReplyParser.stripDisplayHeader(reply.body)
                val title = when {
                    !reply.ok -> "TASK ERROR"
                    kind == "task" -> "CODEX"
                    else -> "WORKFLOW"
                }
                RecorderBleService.pushNoteAckToDevice(
                    ok = reply.ok,
                    title = title,
                    body = CodexReplyParser.extractDeviceSummary(reply.body),
                    durationMs = 15000
                )
                if (request.voice && reply.voice) {
                    CodexReplyParser.extractAudioKey(reply.body)?.let { key ->
                        RecorderBleService.pushResultAudioToDevice { stillEnabled ->
                            runCatching { client.downloadAudio(key, stillEnabled) }.getOrNull()
                        }
                    }
                }
                val updated = entry.copy(
                    summary = summary,
                    dueHint = if (reply.ok) "已收到电脑回复" else "电脑执行失败"
                )
                showEntry(updated, if (reply.ok) VoiceTaskStatus.DONE else VoiceTaskStatus.ERROR)
                postTaskCreatedNotification(updated)
            } catch (e: Exception) {
                android.util.Log.w("FeishuTaskManager", "Task failed (submitted=$submitted, attempted=$attempted): ${e.javaClass.simpleName}")
                val message = when {
                    e is BridgeFailure -> e.message.orEmpty()
                    submitted -> "已派发，读取回复失败（${e.javaClass.simpleName}）。请在飞书确认结果，避免重复执行"
                    attempted -> "未能确认派发结果（${e.javaClass.simpleName}）。请先检查网络及目标群，避免重复执行"
                    else -> "未能准备任务（${e.javaClass.simpleName}），请检查录音、网络和飞书配置"
                }
                RecorderBleService.pushNoteAckToDevice(
                    false, if (submitted) "REPLY ERROR" else "SEND ERROR",
                    if (attempted) "Check Feishu before retrying" else "Check settings on phone"
                )
                _uiState.update { state ->
                    state.copy(
                        status = VoiceTaskStatus.ERROR,
                        statusDetail = message,
                        lastRecording = if (attempted) null else recording,
                        recentTasks = state.recentTasks.map { if (it.id == id) it.copy(dueHint = message) else it }
                    )
                }
            } finally {
                runCatching { if (lock?.isHeld == true) lock.release() }
            }
        }
    }

    private fun showEntry(entry: VoiceTaskHistoryItem, status: VoiceTaskStatus) {
        _uiState.update { state ->
            state.copy(
                status = status,
                statusDetail = entry.dueHint.orEmpty(),
                lastRecording = null,
                recentTasks = (listOf(entry) + state.recentTasks.filterNot { it.id == entry.id }).take(10)
            )
        }
    }

    private fun readPcm(recording: RecordingItem): ByteArray {
        val input = try {
            appContext.contentResolver.openInputStream(recording.uri)
        } catch (e: Exception) {
            throw BridgeFailure("无法打开录音文件（${e.javaClass.simpleName}）")
        } ?: throw BridgeFailure("无法读取录音文件")
        return try {
            input.use {
                // StreamingWavWriter emits a 44-byte PCM header. ASR accepts up to 60 seconds.
                val stream = DataInputStream(it)
                stream.readFully(ByteArray(44))
                val pcm = ByteArray(MAX_ASR_PCM_BYTES)
                var length = 0
                while (length < pcm.size) {
                    val count = stream.read(pcm, length, pcm.size - length)
                    if (count <= 0) break
                    length += count
                }
                if (length == 0) throw BridgeFailure("录音过短")
                if (length == pcm.size) pcm else pcm.copyOf(length)
            }
        } catch (e: BridgeFailure) {
            throw e
        } catch (e: Exception) {
            throw BridgeFailure("读取录音数据失败（${e.javaClass.simpleName}）")
        }
    }

    private suspend fun pollForReply(
        client: BridgeClient,
        id: String,
        baselineIds: Set<String>
    ): PassportBridge.Reply {
        val deadline = SystemClock.elapsedRealtime() + 205_000L
        var failures = 0
        var interval = 2000L
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            delay(minOf(interval, remaining))
            interval = minOf(8000L, interval * 3 / 2)
            try {
                client.findReply(id, baselineIds)?.let { return it }
                failures = 0
            } catch (e: BridgeFailure) {
                throw BridgeFailure("已派发，未能读取回复。${e.message}")
            } catch (_: Exception) {
                if (++failures >= 3) throw BridgeFailure("已派发，读取回复失败，请在飞书确认结果")
            }
        }
        throw BridgeFailure("已派发，未收到电脑回复。请检查电脑端守护进程与回复会话")
    }

    private fun postTaskCreatedNotification(item: VoiceTaskHistoryItem) {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                TASK_CHANNEL_ID,
                "工牌任务",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "文字任务、工牌工作流和语音闪念的回复"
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
                append("\n${item.dueHint}")
            }
        }
        val notification = NotificationCompat.Builder(appContext, TASK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setContentTitle("工牌任务 · 电脑回复")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentText(item.summary.take(180))
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm.notify(TASK_NOTIFICATION_ID, notification) }
    }

    companion object {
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
