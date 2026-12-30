package com.folotoy.passportrecorder.ble

import com.folotoy.passportrecorder.audio.ImaAdpcmDecoder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Canonical BLE dual-channel protocol constants, newline-delimited JSON framing,
 * and control message parser/serializer for the AI Passport voice recorder.
 */
object PassportProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val CONTROL_RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    val CONTROL_TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    val AUDIO_TX_UUID: UUID = UUID.fromString("6e400004-b5a3-f393-e0a9-e50e24dcca9e")
    val AUDIO_RX_UUID: UUID = UUID.fromString("6e400005-b5a3-f393-e0a9-e50e24dcca9e")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val TARGET_MTU: Int = 247
    const val MAX_LINE_BYTES: Int = 2048

    sealed class ControlMessage {
        data class RecStart(
            val sessionId: Int,
            val sampleRate: Int = ImaAdpcmDecoder.SAMPLE_RATE_HZ,
            val mode: String = "meeting",
            val rawJson: String
        ) : ControlMessage()

        data class RecPause(
            val sessionId: Int,
            val rawJson: String
        ) : ControlMessage()

        data class RecResume(
            val sessionId: Int,
            val rawJson: String
        ) : ControlMessage()

        data class RecMark(
            val sessionId: Int,
            val offsetMs: Long?,
            val rawJson: String
        ) : ControlMessage()

        data class RecStop(
            val sessionId: Int,
            val txFrames: Int?,
            val reason: String,
            val rawJson: String
        ) : ControlMessage()

        data class DeviceStatus(
            val state: String?,
            val batteryPercent: Int?,
            val batteryMv: Int?,
            val hasBatteryPercent: Boolean,
            val hasBatteryMv: Boolean,
            val deviceName: String?,
            val secured: Boolean?,
            val voiceEnabled: Boolean?,
            val hasVoiceSetting: Boolean,
            val sessionId: Int?,
            val rawJson: String
        ) : ControlMessage()

        data class MuyuTap(
            val delta: Int,
            val todayCount: Int?,
            val rawJson: String
        ) : ControlMessage()

        data class WorkflowTrigger(
            val name: String,
            val rawJson: String
        ) : ControlMessage()

        data class Unknown(
            val cmd: String,
            val rawJson: String
        ) : ControlMessage()
    }

    /**
     * Accumulates fragmented BLE notifications into complete newline-delimited UTF-8 lines.
     * Drops lines exceeding [maxLineBytes] and resynchronizes on the next `\n`.
     */
    class LineAccumulator(private val maxLineBytes: Int = MAX_LINE_BYTES) {
        private val buffer = ByteArrayOutputStream()
        private var discardingOversized: Boolean = false

        fun feed(chunk: ByteArray): List<String> {
            val lines = mutableListOf<String>()
            for (b in chunk) {
                if (b == '\n'.code.toByte()) {
                    if (!discardingOversized && buffer.size() > 0) {
                        val raw = buffer.toString(StandardCharsets.UTF_8.name())
                            .trimEnd('\r')
                        if (raw.isNotBlank()) {
                            lines.add(raw)
                        }
                    }
                    buffer.reset()
                    discardingOversized = false
                } else if (!discardingOversized) {
                    if (buffer.size() < maxLineBytes) {
                        buffer.write(b.toInt())
                    } else {
                        buffer.reset()
                        discardingOversized = true
                    }
                }
            }
            return lines
        }

        fun reset() {
            buffer.reset()
            discardingOversized = false
        }
    }

    /**
     * Parses a single JSON control line from the device.
     * Fails closed by returning `null` on malformed JSON or missing command field.
     */
    fun parseControlLine(line: String): ControlMessage? {
        val obj = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val cmd = obj.optString("cmd", "").ifBlank { obj.optString("type", "") }
        if (cmd.isBlank()) return null

        return when (cmd) {
            "rec/start" -> {
                val sessionId = obj.optInt("session_id", -1)
                if (sessionId < 0) return null
                val sampleRate = obj.optInt("sample_rate", obj.optInt("rate", ImaAdpcmDecoder.SAMPLE_RATE_HZ))
                val mode = obj.optString("mode", "meeting").ifBlank { "meeting" }
                ControlMessage.RecStart(
                    sessionId = sessionId,
                    sampleRate = sampleRate,
                    mode = mode,
                    rawJson = line
                )
            }

            "rec/pause" -> {
                val sessionId = obj.optInt("session_id", -1)
                if (sessionId < 0) return null
                ControlMessage.RecPause(sessionId = sessionId, rawJson = line)
            }

            "rec/resume" -> {
                val sessionId = obj.optInt("session_id", -1)
                if (sessionId < 0) return null
                ControlMessage.RecResume(sessionId = sessionId, rawJson = line)
            }

            "rec/mark" -> {
                val sessionId = obj.optInt("session_id", -1)
                if (sessionId < 0) return null
                val offsetMs = if (obj.has("offset_ms")) obj.optLong("offset_ms") else null
                ControlMessage.RecMark(
                    sessionId = sessionId,
                    offsetMs = offsetMs,
                    rawJson = line
                )
            }

            "rec/stop" -> {
                val sessionId = obj.optInt("session_id", -1)
                if (sessionId < 0) return null
                val txFrames = when {
                    obj.has("total_frames") -> obj.optInt("total_frames")
                    obj.has("tx_frames") -> obj.optInt("tx_frames")
                    obj.has("frames") -> obj.optInt("frames")
                    else -> null
                }
                val reason = obj.optString("reason", "")
                ControlMessage.RecStop(
                    sessionId = sessionId,
                    txFrames = txFrames,
                    reason = reason,
                    rawJson = line
                )
            }

            "device/status" -> {
                // Omitted fields leave a partial update unchanged. Explicit null clears a reading.
                val batteryKey = if (obj.has("battery")) "battery" else "batt"
                val percent = obj.opt(batteryKey)?.toString()?.toIntOrNull()
                val millivolts = obj.opt("battery_mv")?.toString()?.toIntOrNull()
                // Older firmware used a pair of zeroes for an unavailable gauge.
                val legacyUnavailable = percent == 0 && millivolts == 0

                val state = obj.optString("state", "").ifBlank { null }
                val deviceName = obj.optString("name", "").ifBlank { null }
                val secured = if (obj.has("sec")) obj.optBoolean("sec") else null
                val sessionId = if (obj.has("session_id")) obj.optInt("session_id") else null

                ControlMessage.DeviceStatus(
                    state = state,
                    batteryPercent = percent?.takeIf { !legacyUnavailable && it in 0..100 },
                    batteryMv = millivolts?.takeIf { it > 0 },
                    hasBatteryPercent = obj.has(batteryKey),
                    hasBatteryMv = obj.has("battery_mv"),
                    deviceName = deviceName,
                    secured = secured,
                    voiceEnabled = obj.opt("voice_enabled") as? Boolean,
                    hasVoiceSetting = obj.has("voice_enabled"),
                    sessionId = sessionId,
                    rawJson = line
                )
            }

            "muyu/tap" -> {
                val delta = obj.optInt("delta", 1).coerceAtLeast(1)
                val today = if (obj.has("today")) obj.optInt("today", -1).takeIf { it >= 0 } else null
                ControlMessage.MuyuTap(
                    delta = delta,
                    todayCount = today,
                    rawJson = line
                )
            }

            "workflow/trigger" -> {
                val name = obj.optString("name", "").trim()
                if (name.isBlank()) return null
                ControlMessage.WorkflowTrigger(name = name, rawJson = line)
            }

            else -> ControlMessage.Unknown(cmd = cmd, rawJson = line)
        }
    }

    /**
     * Builds the `rec/ack` response sent back to the device after finalizing a recording.
     * Example:
     * `{"cmd":"rec/ack","session_id":1,"ok":true,"rx_frames":400,"file":"20261222_161000.wav","error":""}\n`
     */
    fun buildRecAck(
        sessionId: Int,
        ok: Boolean,
        rxFrames: Int,
        fileName: String,
        error: String = ""
    ): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "rec/ack")
            put("session_id", sessionId)
            put("ok", ok)
            put("rx_frames", rxFrames)
            put("file", fileName)
            put("error", error)
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Builds the `time/sync` command sent to the device right after connecting.
     * Example:
     * `{"cmd":"time/sync","epoch":1797926800,"tz_offset":28800}\n`
     */
    fun buildTimeSync(epochSeconds: Long, tzOffsetSeconds: Int): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "time/sync")
            put("epoch", epochSeconds)
            put("tz_offset", tzOffsetSeconds)
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    fun buildVoiceSetting(enabled: Boolean): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "voice/set")
            put("enabled", enabled)
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Builds the `cheer/trigger` command sent when the phone connects to the target Wi-Fi (`coast`).
     * Example: `{"cmd":"cheer/trigger","duration_ms":5000}\n`
     */
    fun buildCheerTrigger(durationMs: Int = 5000): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "cheer/trigger")
            put("duration_ms", durationMs.coerceIn(1000, 15000))
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Builds the `muyu/weekly` easter-egg command pushed to the device on Monday 10:00 AM
     * (or when previewed manually).
     */
    fun buildMuyuWeekly(
        total: Int,
        peakDayEn: String,
        peakCount: Int,
        durationMs: Int = 8000
    ): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "muyu/weekly")
            put("total", total.coerceAtLeast(0))
            put("peak_day", peakDayEn.take(6))
            put("peak", peakCount.coerceAtLeast(0))
            put("duration_ms", durationMs.coerceIn(2000, 20000))
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Builds the `note/ack` feedback command pushed back to the device after sending
     * a voice note to the Feishu group.
     */
    fun buildNoteAck(
        ok: Boolean,
        title: String,
        body: String,
        durationMs: Int = 5000
    ): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "note/ack")
            put("ok", ok)
            put("title", title.take(30))
            put("body", body.take(60))
            put("duration_ms", durationMs.coerceIn(1500, 15000))
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Builds a declarative `config/keymap` command to bind one of the 9 hardware button slots.
     */
    fun buildKeymapSet(
        slotWireId: String,
        kind: String,
        param: String,
        label: String = ""
    ): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "config/keymap")
            put("slot", slotWireId)
            put("kind", kind)
            put("param", param.take(31))
            if (label.isNotBlank()) {
                put("label", label.take(23))
            }
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Builds a `config/keymap` reset command restoring factory slot defaults on the device.
     */
    fun buildKeymapReset(): ByteArray {
        val json = JSONObject().apply {
            put("cmd", "config/keymap")
            put("reset", true)
        }
        return (json.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    }
}
