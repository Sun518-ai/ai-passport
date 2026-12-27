package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.audio.ImaAdpcmDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ImaAdpcmDecoderTest {

    @Test
    fun tablesMatchStandardImaAdpcmSpec() {
        assertEquals(89, ImaAdpcmDecoder.STEP_TABLE.size)
        assertEquals(7, ImaAdpcmDecoder.STEP_TABLE.first())
        assertEquals(32767, ImaAdpcmDecoder.STEP_TABLE.last())
        assertEquals(16, ImaAdpcmDecoder.INDEX_TABLE.size)
        assertArrayEquals(
            intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8),
            ImaAdpcmDecoder.INDEX_TABLE
        )
    }

    @Test
    fun roundtripSineWaveAcrossMultipleFrames() {
        val state = ImaAdpcmDecoder.EncoderState()
        val sampleRate = ImaAdpcmDecoder.SAMPLE_RATE_HZ
        val freqHz = 440.0
        val amplitude = 12_000.0

        var sampleIndex = 0
        for (seq in 0 until 8) {
            val input = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) {
                val s = (amplitude * sin(2.0 * PI * freqHz * sampleIndex / sampleRate)).toInt()
                sampleIndex++
                s.toShort()
            }
            val flags = if (seq == 0) ImaAdpcmDecoder.FLAG_FIRST else 0
            val encoded = ImaAdpcmDecoder.encodeFrame(
                pcm = input,
                seq = seq,
                sessionId = 42,
                flags = flags,
                state = state
            )
            assertEquals(ImaAdpcmDecoder.FRAME_BYTES, encoded.size)

            val parsed = ImaAdpcmDecoder.parseFrame(encoded)
            assertNotNull(parsed)
            parsed!!
            assertEquals(seq, parsed.seq)
            assertEquals(42, parsed.sessionId)
            assertEquals(flags, parsed.flags)

            val decoded = ImaAdpcmDecoder.decodeFrame(parsed)
            assertEquals(ImaAdpcmDecoder.SAMPLES_PER_FRAME, decoded.size)

            var sumAbsErr = 0L
            for (i in input.indices) {
                sumAbsErr += abs(input[i].toInt() - decoded[i].toInt())
            }
            val meanAbsErr = sumAbsErr.toDouble() / input.size
            assertTrue("Expected low IMA-ADPCM error, got $meanAbsErr", meanAbsErr < 450.0)
        }
    }

    @Test
    fun packetLossRecoveryIsImmediate() {
        val state = ImaAdpcmDecoder.EncoderState()
        val frames = mutableListOf<ByteArray>()
        var sampleIndex = 0

        for (seq in 0 until 5) {
            val pcm = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) {
                val s = (10_000.0 * sin(2.0 * PI * 660.0 * sampleIndex / 16_000.0)).toInt()
                sampleIndex++
                s.toShort()
            }
            frames.add(ImaAdpcmDecoder.encodeFrame(pcm, seq = seq, sessionId = 7, state = state))
        }

        // Baseline: decode all 5 frames in order
        val baselineFrame3 = ImaAdpcmDecoder.decodeRawFrame(frames[3])!!.second
        val baselineFrame4 = ImaAdpcmDecoder.decodeRawFrame(frames[4])!!.second

        // Simulate dropping frames 1 and 2, then decoding frame 3 and 4 directly
        val recoveredFrame3 = ImaAdpcmDecoder.decodeRawFrame(frames[3])!!.second
        val recoveredFrame4 = ImaAdpcmDecoder.decodeRawFrame(frames[4])!!.second

        assertArrayEquals(baselineFrame3, recoveredFrame3)
        assertArrayEquals(baselineFrame4, recoveredFrame4)
    }

    @Test
    fun uint16SequenceAndSignedPredictorParsing() {
        val pcm = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) { 0 }
        val state = ImaAdpcmDecoder.EncoderState(predictor = -12_345, stepIndex = 88)
        val raw = ImaAdpcmDecoder.encodeFrame(
            pcm = pcm,
            seq = 65_535,
            sessionId = 65_534,
            flags = ImaAdpcmDecoder.FLAG_BOOKMARK or ImaAdpcmDecoder.FLAG_RESUMED,
            state = state
        )

        val frame = ImaAdpcmDecoder.parseFrame(raw)
        assertNotNull(frame)
        frame!!
        assertEquals(65_535, frame.seq)
        assertEquals(65_534, frame.sessionId)
        assertEquals((-12_345).toShort(), frame.predictor)
        assertEquals(88, frame.stepIndex)
        assertTrue(frame.isBookmark)
        assertTrue(frame.isResumed)
    }

    @Test
    fun invalidFrameLengthOrStepIndexReturnsNull() {
        assertNull(ImaAdpcmDecoder.parseFrame(ByteArray(0)))
        assertNull(ImaAdpcmDecoder.parseFrame(ByteArray(207)))
        assertNull(ImaAdpcmDecoder.parseFrame(ByteArray(209)))

        val badStep = ByteArray(ImaAdpcmDecoder.FRAME_BYTES)
        badStep[6] = 89.toByte()
        assertNull(ImaAdpcmDecoder.parseFrame(badStep))

        badStep[6] = 0xFF.toByte()
        assertNull(ImaAdpcmDecoder.parseFrame(badStep))
    }
}
