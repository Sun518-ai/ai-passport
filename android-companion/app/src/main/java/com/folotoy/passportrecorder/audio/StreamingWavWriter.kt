package com.folotoy.passportrecorder.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Streams decoded 16kHz / 16-bit mono PCM into a `.wav` file with a 44-byte placeholder
 * header, inserts silence frames for missing sequence numbers (with `uint16` wrap-around),
 * and safely rewrites the RIFF/data WAV header upon [finalizeFile] or [close].
 */
class StreamingWavWriter(
    val outputFile: File,
    val sessionId: Int,
    val sampleRateHz: Int = ImaAdpcmDecoder.SAMPLE_RATE_HZ
) : Closeable {

    data class FrameWriteResult(
        val accepted: Boolean,
        val insertedSilenceFrames: Int,
        val droppedDelta: Int,
        val totalReceivedFrames: Int,
        val totalDroppedFrames: Int
    )

    data class FinalizedWav(
        val file: File,
        val sessionId: Int,
        val receivedFrames: Int,
        val droppedFrames: Int,
        val bookmarkCount: Int,
        val pcmBytes: Long,
        val durationMs: Long
    )

    private val raf: RandomAccessFile
    private val pcmScratch = ShortArray(ImaAdpcmDecoder.SAMPLES_PER_FRAME)
    private val byteScratch = ByteArray(FRAME_PCM_BYTES)
    private val silenceFrameBytes = ByteArray(FRAME_PCM_BYTES)

    private var hasReceivedFrame: Boolean = false
    private var expectedSeq: Int = 0
    private var receivedFrames: Int = 0
    private var droppedFrames: Int = 0
    private var bookmarkCount: Int = 0
    private var totalPcmBytes: Long = 0L
    private var finalized: Boolean = false

    init {
        outputFile.parentFile?.mkdirs()
        raf = RandomAccessFile(outputFile, "rw")
        raf.setLength(0L)
        raf.write(buildWavHeader(0L, sampleRateHz))
    }

    @Synchronized
    fun writeFrame(frame: AudioFrame): FrameWriteResult {
        if (finalized) {
            return FrameWriteResult(
                accepted = false,
                insertedSilenceFrames = 0,
                droppedDelta = 0,
                totalReceivedFrames = receivedFrames,
                totalDroppedFrames = droppedFrames
            )
        }
        if (frame.sessionId != sessionId) {
            return FrameWriteResult(
                accepted = false,
                insertedSilenceFrames = 0,
                droppedDelta = 0,
                totalReceivedFrames = receivedFrames,
                totalDroppedFrames = droppedFrames
            )
        }

        var insertedSilence = 0
        var droppedDelta = 0

        if (!hasReceivedFrame) {
            hasReceivedFrame = true
            expectedSeq = (frame.seq + 1) and 0xFFFF
        } else {
            val delta = (frame.seq - expectedSeq) and 0xFFFF
            if (delta in 1..0x7FFF) {
                droppedDelta = delta
                droppedFrames += delta
                insertedSilence = minOf(delta, MAX_SILENCE_FILL_FRAMES)
                repeat(insertedSilence) {
                    raf.write(silenceFrameBytes)
                    totalPcmBytes += FRAME_PCM_BYTES
                }
                expectedSeq = (frame.seq + 1) and 0xFFFF
            } else if (delta >= 0x8000) {
                // Duplicate or late out-of-order frame behind expectedSeq: drop safely.
                return FrameWriteResult(
                    accepted = false,
                    insertedSilenceFrames = 0,
                    droppedDelta = 0,
                    totalReceivedFrames = receivedFrames,
                    totalDroppedFrames = droppedFrames
                )
            } else {
                // delta == 0: exact next frame in sequence.
                expectedSeq = (frame.seq + 1) and 0xFFFF
            }
        }

        ImaAdpcmDecoder.decodeFrame(frame, pcmScratch)
        for (i in 0 until ImaAdpcmDecoder.SAMPLES_PER_FRAME) {
            val sample = pcmScratch[i].toInt()
            byteScratch[i * 2] = (sample and 0xFF).toByte()
            byteScratch[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
        }

        raf.write(byteScratch)
        totalPcmBytes += FRAME_PCM_BYTES
        receivedFrames += 1
        if (frame.isBookmark) {
            bookmarkCount += 1
        }

        return FrameWriteResult(
            accepted = true,
            insertedSilenceFrames = insertedSilence,
            droppedDelta = droppedDelta,
            totalReceivedFrames = receivedFrames,
            totalDroppedFrames = droppedFrames
        )
    }

    /**
     * Rewrites the 44-byte WAV header with exact `RIFF` and `data` chunk sizes, syncs to disk,
     * and closes the underlying file. Safe to call on normal `rec/stop` or abrupt BLE disconnect.
     */
    @Synchronized
    fun finalizeFile(): FinalizedWav {
        if (!finalized) {
            finalized = true
            try {
                raf.seek(0L)
                raf.write(buildWavHeader(totalPcmBytes, sampleRateHz))
                raf.fd.sync()
            } finally {
                runCatching { raf.close() }
            }
        }

        val durationMs = if (sampleRateHz > 0) {
            (totalPcmBytes / BYTES_PER_SAMPLE) * 1000L / sampleRateHz
        } else {
            0L
        }

        return FinalizedWav(
            file = outputFile,
            sessionId = sessionId,
            receivedFrames = receivedFrames,
            droppedFrames = droppedFrames,
            bookmarkCount = bookmarkCount,
            pcmBytes = totalPcmBytes,
            durationMs = durationMs
        )
    }

    override fun close() {
        finalizeFile()
    }

    companion object {
        const val WAV_HEADER_BYTES: Int = 44
        const val CHANNELS: Int = 1
        const val BITS_PER_SAMPLE: Int = 16
        const val BYTES_PER_SAMPLE: Int = BITS_PER_SAMPLE / 8
        const val FRAME_PCM_BYTES: Int = ImaAdpcmDecoder.SAMPLES_PER_FRAME * BYTES_PER_SAMPLE

        /**
         * Caps contiguous silence padding to 10 seconds (400 frames) per gap so a corrupt
         * or skipped sequence jump cannot exhaust storage.
         */
        const val MAX_SILENCE_FILL_FRAMES: Int = 400

        fun buildWavHeader(pcmBytes: Long, sampleRateHz: Int = ImaAdpcmDecoder.SAMPLE_RATE_HZ): ByteArray {
            val clampedDataSize = pcmBytes.coerceIn(0L, 0xFFFFFFFFL - 36L)
            val riffChunkSize = 36L + clampedDataSize
            val byteRate = sampleRateHz * CHANNELS * BYTES_PER_SAMPLE
            val blockAlign = CHANNELS * BYTES_PER_SAMPLE

            val buf = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('R'.code.toByte())
            buf.put('I'.code.toByte())
            buf.put('F'.code.toByte())
            buf.put('F'.code.toByte())
            buf.putInt(riffChunkSize.toInt())
            buf.put('W'.code.toByte())
            buf.put('A'.code.toByte())
            buf.put('V'.code.toByte())
            buf.put('E'.code.toByte())

            buf.put('f'.code.toByte())
            buf.put('m'.code.toByte())
            buf.put('t'.code.toByte())
            buf.put(' '.code.toByte())
            buf.putInt(16) // PCM fmt chunk size
            buf.putShort(1) // PCM format
            buf.putShort(CHANNELS.toShort())
            buf.putInt(sampleRateHz)
            buf.putInt(byteRate)
            buf.putShort(blockAlign.toShort())
            buf.putShort(BITS_PER_SAMPLE.toShort())

            buf.put('d'.code.toByte())
            buf.put('a'.code.toByte())
            buf.put('t'.code.toByte())
            buf.put('a'.code.toByte())
            buf.putInt(clampedDataSize.toInt())
            return buf.array()
        }
    }
}
