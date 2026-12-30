package com.folotoy.passportrecorder.ble

/** One preference on one connection. Replacing this object invalidates outstanding audio downloads. */
internal class VoiceSync(val enabled: Boolean = false) {
    private var sent = false
    private var sawVoiceField = false
    private var sawLegacyStatus = false
    var confirmed = false
        private set
    var finished = false
        private set

    // Legacy cheer always plays audio, so silent image-only delivery requires confirmation.
    val canSendCheer: Boolean
        get() = confirmed || (enabled && sent && finished && sawLegacyStatus && !sawVoiceField)
    val canStream: Boolean
        get() = enabled && canSendCheer

    fun written() {
        sent = true
    }

    fun onStatus(status: PassportProtocol.ControlMessage.DeviceStatus) {
        if (status.hasVoiceSetting) {
            sawVoiceField = true
            confirmed = sent && status.voiceEnabled == enabled
        } else if (status.state != null) {
            sawLegacyStatus = true
        }
    }

    fun finish() {
        finished = true
    }
}
