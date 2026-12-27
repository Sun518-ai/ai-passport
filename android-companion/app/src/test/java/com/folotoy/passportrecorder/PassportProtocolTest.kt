package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.ble.PassportProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class PassportProtocolTest {

    @Test
    fun lineAccumulatorHandlesFragmentsAndOversizedLines() {
        val acc = PassportProtocol.LineAccumulator(maxLineBytes = 32)
        assertEquals(emptyList<String>(), acc.feed("{\"cmd\":\"rec/".toByteArray()))
        assertEquals(
            listOf("{\"cmd\":\"rec/start\"}"),
            acc.feed("start\"}\r\n".toByteArray())
        )

        // Feed oversized line (> 32 bytes) followed by a valid line
        val oversized = ("x".repeat(40) + "\n{\"cmd\":\"rec/stop\"}\n").toByteArray()
        assertEquals(listOf("{\"cmd\":\"rec/stop\"}"), acc.feed(oversized))
    }

    @Test
    fun parsesControlMessagesAndFailsClosedOnMalformedJson() {
        val start = PassportProtocol.parseControlLine("""{"cmd":"rec/start","session_id":7,"sample_rate":16000}""")
        assertTrue(start is PassportProtocol.ControlMessage.RecStart)
        start as PassportProtocol.ControlMessage.RecStart
        assertEquals(7, start.sessionId)
        assertEquals(16_000, start.sampleRate)

        val stop = PassportProtocol.parseControlLine("""{"cmd":"rec/stop","session_id":7,"tx_frames":400,"reason":"button"}""")
        assertTrue(stop is PassportProtocol.ControlMessage.RecStop)
        stop as PassportProtocol.ControlMessage.RecStop
        assertEquals(400, stop.txFrames)
        assertEquals("button", stop.reason)

        val status = PassportProtocol.parseControlLine("""{"cmd":"device/status","battery":85,"name":"AI-Passport","sec":true}""")
        assertTrue(status is PassportProtocol.ControlMessage.DeviceStatus)
        status as PassportProtocol.ControlMessage.DeviceStatus
        assertEquals(85, status.batteryPercent)
        assertEquals("AI-Passport", status.deviceName)
        assertEquals(true, status.secured)

        assertNull(PassportProtocol.parseControlLine("{not-json"))
        assertNull(PassportProtocol.parseControlLine("""{"cmd":"rec/start"}""")) // missing session_id
    }

    @Test
    fun buildsNewlineTerminatedRecAckAndTimeSync() {
        val ackText = String(
            PassportProtocol.buildRecAck(
                sessionId = 1,
                ok = true,
                rxFrames = 400,
                fileName = "20261222_161000.wav",
                error = ""
            ),
            StandardCharsets.UTF_8
        )
        assertTrue(ackText.endsWith("\n"))
        val ackJson = JSONObject(ackText.trim())
        assertEquals("rec/ack", ackJson.getString("cmd"))
        assertEquals(1, ackJson.getInt("session_id"))
        assertEquals(true, ackJson.getBoolean("ok"))
        assertEquals(400, ackJson.getInt("rx_frames"))
        assertEquals("20261222_161000.wav", ackJson.getString("file"))
        assertEquals("", ackJson.getString("error"))

        val syncText = String(
            PassportProtocol.buildTimeSync(epochSeconds = 1797926800L, tzOffsetSeconds = 28800),
            StandardCharsets.UTF_8
        )
        assertTrue(syncText.endsWith("\n"))
        val syncJson = JSONObject(syncText.trim())
        assertEquals("time/sync", syncJson.getString("cmd"))
        assertEquals(1797926800L, syncJson.getLong("epoch"))
        assertEquals(28800, syncJson.getInt("tz_offset"))
    }
}
