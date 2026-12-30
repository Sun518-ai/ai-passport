package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.ble.PassportProtocol
import com.folotoy.passportrecorder.ble.RecorderUiState
import com.folotoy.passportrecorder.ble.VoiceSync
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSyncTest {
    private fun status(voice: String? = null): PassportProtocol.ControlMessage.DeviceStatus {
        val field = voice?.let { ""","voice_enabled":$it""" }.orEmpty()
        return PassportProtocol.parseControlLine("""{"cmd":"device/status","state":"ready"$field}""")
            as PassportProtocol.ControlMessage.DeviceStatus
    }

    @Test
    fun settingUsesExactlyOneLineAndABoolean() {
        for (enabled in listOf(false, true)) {
            val line = PassportProtocol.buildVoiceSetting(enabled).decodeToString()
            assertTrue(line.endsWith('\n'))
            assertEquals(1, line.count { it == '\n' })
            val json = JSONObject(line.trim())
            assertEquals(2, json.length())
            assertEquals("voice/set", json.getString("cmd"))
            assertEquals(enabled, json.get("enabled"))
        }
    }

    @Test
    fun defaultMuteOnlyAllowsTheImageAfterConfirmation() {
        assertFalse(RecorderUiState().voiceEnabled)
        val sync = VoiceSync()
        sync.onStatus(status("false"))
        assertFalse(sync.canSendCheer)
        sync.written()
        sync.onStatus(status("true"))
        assertFalse(sync.canSendCheer)
        sync.onStatus(status("false"))
        assertTrue(sync.canSendCheer)
        assertFalse(sync.canStream)
    }

    @Test
    fun malformedAndMismatchedValuesCannotEnablePlayback() {
        val sync = VoiceSync(true)
        sync.written()
        for (field in listOf("null", "1", "\"true\"", "false")) {
            sync.onStatus(status(field))
            assertFalse(sync.canSendCheer)
            assertFalse(sync.canStream)
        }
        sync.onStatus(status())
        sync.finish()
        assertFalse(sync.canStream)
        sync.onStatus(status("true"))
        assertTrue(sync.canStream)
        sync.onStatus(status("false"))
        assertFalse(sync.canStream)
    }

    @Test
    fun legacyFirmwareOnlyReceivesCheerAndAudioAfterExplicitOptIn() {
        for (enabled in listOf(false, true)) {
            val sync = VoiceSync(enabled)
            sync.written()
            sync.onStatus(status())
            assertFalse(sync.canSendCheer)
            sync.finish()
            assertEquals(enabled, sync.canSendCheer)
            assertEquals(enabled, sync.canStream)
        }
    }

    @Test
    fun failedWritesAndMissingRepliesNeverAuthorizePlayback() {
        val sync = VoiceSync(true)
        sync.onStatus(status())
        sync.finish()
        assertFalse(sync.canStream)
        val reconnected = VoiceSync(true)
        reconnected.written()
        reconnected.finish()
        assertFalse(reconnected.canStream)
    }
}
