package com.folotoy.passportrecorder.ble

/** Recording and speaker transfers can overlap. Only the current GATT link owns requests. */
internal class AudioLinkPriority<Link : Any>(private val request: (Link, Boolean) -> Boolean) {
    private var current: Link? = null
    private var recording = false
    private var speaker: Any? = null
    private var requestedHigh: Boolean? = null

    @Synchronized
    fun connected(link: Link) {
        if (link === current) return
        current = link
        recording = false
        speaker = null
        requestedHigh = null
        update(link)
    }

    @Synchronized
    fun disconnected(link: Link) {
        if (link === current) {
            current = null
            speaker = null
        }
    }

    @Synchronized
    fun setRecording(link: Link, active: Boolean) {
        if (link !== current) return
        recording = active
        update(link)
    }

    @Synchronized
    fun startSpeaker(link: Link, owner: Any): Boolean {
        if (link !== current) return false
        speaker = owner
        update(link)
        return true
    }

    @Synchronized
    fun finishSpeaker(link: Link, owner: Any) {
        // Cancellation of a superseded stream can finish after the next stream starts.
        if (link !== current || speaker !== owner) return
        speaker = null
        update(link)
    }

    private fun update(link: Link) {
        val high = recording || speaker != null
        if (high != requestedHigh && request(link, high)) requestedHigh = high
    }
}
