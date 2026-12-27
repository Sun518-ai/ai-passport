package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.audio.ImaAdpcmDecoder
import com.folotoy.passportrecorder.audio.StreamingWavWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class StreamingWavWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writesValidWavHeaderAndPcmPayload() {
        val outFile = File(tempFolder.root, "normal.wav")
        val state = ImaAdpcmDecoder.EncoderState()
        val writer = StreamingWavWriter(outFile, sessionId = 10)

        for (seq in 0 until 3) {
            val pcm = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) { (it * 10).toShort() }
            val raw = ImaAdpcmDecoder.encodeFrame(pcm, seq = seq, sessionId = 10, state = state)
            val frame = ImaAdpcmDecoder.parseFrame(raw)!!
            val res = writer.writeFrame(frame)
            assertTrue(res.accepted)
            assertEquals(0, res.insertedSilenceFrames)
        }

        val finalized = writer.finalizeFile()
        val expectedPcmBytes = 3L * StreamingWavWriter.FRAME_PCM_BYTES
        assertEquals(3, finalized.receivedFrames)
        assertEquals(0, finalized.droppedFrames)
        assertEquals(expectedPcmBytes, finalized.pcmBytes)
        assertEquals(75L, finalized.durationMs)
        assertEquals(StreamingWavWriter.WAV_HEADER_BYTES + expectedPcmBytes, outFile.length())

        verifyWavHeader(outFile.readBytes(), expectedDataBytes = expectedPcmBytes.toInt())
    }

    @Test
    fun insertsSilenceFramesOnDroppedSeqAndHandlesUint16WrapAround() {
        val outFile = File(tempFolder.root, "wrap.wav")
        val state = ImaAdpcmDecoder.EncoderState()
        val writer = StreamingWavWriter(outFile, sessionId = 3)

        val nonZeroPcm = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) { 5000 }
        val frame65534 = ImaAdpcmDecoder.parseFrame(
            ImaAdpcmDecoder.encodeFrame(nonZeroPcm, seq = 65_534, sessionId = 3, state = state)
        )!!
        // Drop seq 65535 and seq 0 (2 missing frames across uint16 wrap-around)
        val frame1 = ImaAdpcmDecoder.parseFrame(
            ImaAdpcmDecoder.encodeFrame(nonZeroPcm, seq = 1, sessionId = 3, state = state)
        )!!

        val res1 = writer.writeFrame(frame65534)
        assertTrue(res1.accepted)
        assertEquals(0, res1.insertedSilenceFrames)

        val res2 = writer.writeFrame(frame1)
        assertTrue(res2.accepted)
        assertEquals(2, res2.insertedSilenceFrames)
        assertEquals(2, res2.droppedDelta)
        assertEquals(2, res2.totalDroppedFrames)

        val finalized = writer.finalizeFile()
        val expectedPcmBytes = 4L * StreamingWavWriter.FRAME_PCM_BYTES
        assertEquals(2, finalized.receivedFrames)
        assertEquals(2, finalized.droppedFrames)
        assertEquals(expectedPcmBytes, finalized.pcmBytes)

        val bytes = outFile.readBytes()
        verifyWavHeader(bytes, expectedDataBytes = expectedPcmBytes.toInt())

        // Verify the two inserted silence frames (bytes after frame 0) are all zero
        val silenceStart = StreamingWavWriter.WAV_HEADER_BYTES + StreamingWavWriter.FRAME_PCM_BYTES
        val silenceEnd = silenceStart + 2 * StreamingWavWriter.FRAME_PCM_BYTES
        for (i in silenceStart until silenceEnd) {
            assertEquals("Expected silence byte at $i", 0.toByte(), bytes[i])
        }
    }

    @Test
    fun ignoresMismatchedSessionAndDuplicateSeq() {
        val outFile = File(tempFolder.root, "dedup.wav")
        val state = ImaAdpcmDecoder.EncoderState()
        val writer = StreamingWavWriter(outFile, sessionId = 5)

        val pcm = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) { 1000 }
        val valid0 = ImaAdpcmDecoder.parseFrame(
            ImaAdpcmDecoder.encodeFrame(pcm, seq = 0, sessionId = 5, state = state)
        )!!
        val wrongSession = ImaAdpcmDecoder.parseFrame(
            ImaAdpcmDecoder.encodeFrame(pcm, seq = 1, sessionId = 6, state = state)
        )!!

        assertTrue(writer.writeFrame(valid0).accepted)
        assertFalse(writer.writeFrame(wrongSession).accepted)
        // Duplicate seq 0 should be rejected
        assertFalse(writer.writeFrame(valid0).accepted)

        val finalized = writer.finalizeFile()
        assertEquals(1, finalized.receivedFrames)
        assertEquals(StreamingWavWriter.FRAME_PCM_BYTES.toLong(), finalized.pcmBytes)
    }

    @Test
    fun abruptDisconnectCloseRewritesPlayableWavHeader() {
        val outFile = File(tempFolder.root, "disconnect.wav")
        val state = ImaAdpcmDecoder.EncoderState()
        val writer = StreamingWavWriter(outFile, sessionId = 9)

        for (seq in 0 until 2) {
            val pcm = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME) { 1234 }
            val frame = ImaAdpcmDecoder.parseFrame(
                ImaAdpcmDecoder.encodeFrame(pcm, seq = seq, sessionId = 9, state = state)
            )!!
            writer.writeFrame(frame)
        }

        // Simulate abrupt BLE disconnect via close() without rec/stop
        writer.close()

        val expectedDataBytes = 2 * StreamingWavWriter.FRAME_PCM_BYTES
        val bytes = outFile.readBytes()
        assertEquals(StreamingWavWriter.WAV_HEADER_BYTES + expectedDataBytes, bytes.size)
        verifyWavHeader(bytes, expectedDataBytes = expectedDataBytes)
    }

    private fun verifyWavHeader(bytes: ByteArray, expectedDataBytes: Int) {
        assertTrue(bytes.size >= StreamingWavWriter.WAV_HEADER_BYTES)
        val buf = ByteBuffer.wrap(bytes, 0, StreamingWavWriter.WAV_HEADER_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)

        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals(36 + expectedDataBytes, buf.getInt(4))
        assertEquals("WAVE", String(bytes, 8, 4))
        assertEquals("fmt ", String(bytes, 12, 4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16_000, buf.getInt(24)) // Sample rate
        assertEquals(32_000, buf.getInt(28)) // Byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // Block align
        assertEquals(16.toShort(), buf.getShort(34)) // Bits per sample
        assertEquals("data", String(bytes, 36, 4))
        assertEquals(expectedDataBytes, buf.getInt(40))
    }
}
