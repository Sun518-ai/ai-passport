package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.ble.AudioLinkPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioLinkPriorityTest {
    private val link = Any()
    private val requests = mutableListOf<Boolean>()
    private val priority = AudioLinkPriority<Any> { _, high -> requests.add(high) }

    @Test
    fun idlePauseResumeAndStopOnlyRequestOnTransitions() {
        priority.connected(link)
        priority.setRecording(link, false)
        priority.setRecording(link, true)
        priority.setRecording(link, true)
        priority.setRecording(link, false)
        priority.setRecording(link, true)
        priority.setRecording(link, false)
        assertEquals(listOf(false, true, false, true, false), requests)
    }

    @Test
    fun replacementPlaybackAndRecordingHoldHighUntilBothFinish() {
        val old = Any()
        val current = Any()
        priority.connected(link)
        assertTrue(priority.startSpeaker(link, old))
        assertTrue(priority.startSpeaker(link, current))
        priority.finishSpeaker(link, old)
        priority.setRecording(link, true)
        priority.finishSpeaker(link, current)
        assertEquals(listOf(false, true), requests)
        priority.startSpeaker(link, current)
        priority.setRecording(link, false)
        assertEquals(listOf(false, true), requests)
        priority.finishSpeaker(link, current)
        assertEquals(listOf(false, true, false), requests)
    }

    @Test
    fun reconnectIgnoresCallbacksAndCancellationFromTheOldLink() {
        val old = Any()
        val owner = Any()
        priority.connected(old)
        priority.startSpeaker(old, owner)
        priority.disconnected(old)
        assertFalse(priority.startSpeaker(old, owner))
        priority.connected(link)
        priority.disconnected(old)
        priority.setRecording(old, true)
        priority.finishSpeaker(old, owner)
        priority.setRecording(link, true)
        priority.setRecording(old, false)
        assertEquals(listOf(false, true, false, true), requests)
    }

    @Test
    fun rejectedRequestMayBeRetriedByNextStatus() {
        val retry = AudioLinkPriority<Any> { _, high ->
            requests.add(high)
            requests.size != 2
        }
        retry.connected(link)
        retry.setRecording(link, true)
        retry.setRecording(link, true)
        retry.setRecording(link, true)
        assertEquals(listOf(false, true, true), requests)
    }
}
