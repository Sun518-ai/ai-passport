package com.folotoy.passportrecorder.audio

/**
 * Parsed 208-byte binary audio frame from the Audio Stream TX characteristic
 * (`6e400004-b5a3-f393-e0a9-e50e24dcca9e`).
 *
 * Little-endian layout:
 * - `0..1` (`uint16`): `seq` (starts at 0 per session, wraps at 65535)
 * - `2..3` (`uint16`): `sessionId`
 * - `4..5` (`int16`):  `predictor` (IMA-ADPCM predictor state BEFORE encoding this frame)
 * - `6`    (`uint8`):  `stepIndex` (`0..88`, BEFORE encoding this frame)
 * - `7`    (`uint8`):  `flags` (`0x01`=FIRST, `0x02`=BOOKMARK, `0x04`=RESUMED)
 * - `8..207` (`uint8[200]`): 400 4-bit IMA-ADPCM nibbles, low nibble first
 */
data class AudioFrame(
    val seq: Int,
    val sessionId: Int,
    val predictor: Short,
    val stepIndex: Int,
    val flags: Int,
    val payload: ByteArray
) {
    val isFirst: Boolean get() = (flags and ImaAdpcmDecoder.FLAG_FIRST) != 0
    val isBookmark: Boolean get() = (flags and ImaAdpcmDecoder.FLAG_BOOKMARK) != 0
    val isResumed: Boolean get() = (flags and ImaAdpcmDecoder.FLAG_RESUMED) != 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFrame) return false
        return seq == other.seq &&
            sessionId == other.sessionId &&
            predictor == other.predictor &&
            stepIndex == other.stepIndex &&
            flags == other.flags &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = seq
        result = 31 * result + sessionId
        result = 31 * result + predictor.toInt()
        result = 31 * result + stepIndex
        result = 31 * result + flags
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Pure-Kotlin IMA-ADPCM decoder (and encoder helper for tests) bit-exact with
 * the ESP32-C3 C firmware and Python reference receiver.
 */
object ImaAdpcmDecoder {
    const val FRAME_BYTES: Int = 208
    const val HEADER_BYTES: Int = 8
    const val PAYLOAD_BYTES: Int = 200
    const val SAMPLES_PER_FRAME: Int = 400
    const val SAMPLE_RATE_HZ: Int = 16_000
    const val FRAME_DURATION_MS: Int = 25

    const val FLAG_FIRST: Int = 0x01
    const val FLAG_BOOKMARK: Int = 0x02
    const val FLAG_RESUMED: Int = 0x04

    const val MAX_STEP_INDEX: Int = 88

    val INDEX_TABLE: IntArray = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    val STEP_TABLE: IntArray = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    data class EncoderState(
        var predictor: Int = 0,
        var stepIndex: Int = 0
    )

    /**
     * Parses a raw 208-byte BLE notification payload into an [AudioFrame].
     * Returns `null` if the length is invalid or `step_index` is out of `0..88`.
     */
    fun parseFrame(raw: ByteArray): AudioFrame? {
        if (raw.size != FRAME_BYTES) return null

        val seq = (raw[0].toInt() and 0xFF) or ((raw[1].toInt() and 0xFF) shl 8)
        val sessionId = (raw[2].toInt() and 0xFF) or ((raw[3].toInt() and 0xFF) shl 8)
        val predictorBits = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
        val predictor = predictorBits.toShort()
        val stepIndex = raw[6].toInt() and 0xFF
        val flags = raw[7].toInt() and 0xFF

        if (stepIndex > MAX_STEP_INDEX) return null

        val payload = raw.copyOfRange(HEADER_BYTES, FRAME_BYTES)
        return AudioFrame(
            seq = seq,
            sessionId = sessionId,
            predictor = predictor,
            stepIndex = stepIndex,
            flags = flags,
            payload = payload
        )
    }

    /**
     * Decodes a parsed [AudioFrame] into 400 signed 16-bit PCM samples.
     * Each frame is self-contained using the header's `predictor` and `stepIndex`.
     */
    fun decodeFrame(
        frame: AudioFrame,
        outPcm: ShortArray = ShortArray(SAMPLES_PER_FRAME)
    ): ShortArray {
        require(frame.payload.size == PAYLOAD_BYTES) {
            "Expected $PAYLOAD_BYTES payload bytes, got ${frame.payload.size}"
        }
        require(outPcm.size >= SAMPLES_PER_FRAME) {
            "Output PCM buffer must hold at least $SAMPLES_PER_FRAME samples"
        }

        var predictor = frame.predictor.toInt()
        var stepIndex = frame.stepIndex.coerceIn(0, MAX_STEP_INDEX)

        for (i in 0 until PAYLOAD_BYTES) {
            val packed = frame.payload[i].toInt() and 0xFF

            val lowNibble = packed and 0x0F
            val lowStep = STEP_TABLE[stepIndex]
            var lowDiff = lowStep shr 3
            if ((lowNibble and 1) != 0) lowDiff += lowStep shr 2
            if ((lowNibble and 2) != 0) lowDiff += lowStep shr 1
            if ((lowNibble and 4) != 0) lowDiff += lowStep
            predictor = if ((lowNibble and 8) != 0) predictor - lowDiff else predictor + lowDiff
            predictor = predictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            stepIndex = (stepIndex + INDEX_TABLE[lowNibble]).coerceIn(0, MAX_STEP_INDEX)
            outPcm[i * 2] = predictor.toShort()

            val highNibble = (packed ushr 4) and 0x0F
            val highStep = STEP_TABLE[stepIndex]
            var highDiff = highStep shr 3
            if ((highNibble and 1) != 0) highDiff += highStep shr 2
            if ((highNibble and 2) != 0) highDiff += highStep shr 1
            if ((highNibble and 4) != 0) highDiff += highStep
            predictor = if ((highNibble and 8) != 0) predictor - highDiff else predictor + highDiff
            predictor = predictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            stepIndex = (stepIndex + INDEX_TABLE[highNibble]).coerceIn(0, MAX_STEP_INDEX)
            outPcm[i * 2 + 1] = predictor.toShort()
        }

        return outPcm
    }

    /**
     * Convenience helper that parses and decodes a raw 208-byte BLE frame.
     */
    fun decodeRawFrame(
        raw: ByteArray,
        outPcm: ShortArray = ShortArray(SAMPLES_PER_FRAME)
    ): Pair<AudioFrame, ShortArray>? {
        val frame = parseFrame(raw) ?: return null
        return frame to decodeFrame(frame, outPcm)
    }

    /**
     * Encodes 400 PCM samples into a canonical 208-byte binary audio frame,
     * storing the pre-frame `predictor` and `stepIndex` in the 8-byte header
     * and advancing [state] for the next frame.
     */
    fun encodeFrame(
        pcm: ShortArray,
        seq: Int,
        sessionId: Int,
        flags: Int = 0,
        state: EncoderState = EncoderState()
    ): ByteArray {
        require(pcm.size == SAMPLES_PER_FRAME) {
            "Expected $SAMPLES_PER_FRAME PCM samples, got ${pcm.size}"
        }

        val out = ByteArray(FRAME_BYTES)
        val initialPredictor = state.predictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val initialStepIndex = state.stepIndex.coerceIn(0, MAX_STEP_INDEX)

        // Header (little-endian)
        out[0] = (seq and 0xFF).toByte()
        out[1] = ((seq ushr 8) and 0xFF).toByte()
        out[2] = (sessionId and 0xFF).toByte()
        out[3] = ((sessionId ushr 8) and 0xFF).toByte()
        out[4] = (initialPredictor and 0xFF).toByte()
        out[5] = ((initialPredictor ushr 8) and 0xFF).toByte()
        out[6] = (initialStepIndex and 0xFF).toByte()
        out[7] = (flags and 0xFF).toByte()

        var predictor = initialPredictor
        var stepIndex = initialStepIndex

        for (i in 0 until PAYLOAD_BYTES) {
            val evenSample = pcm[i * 2].toInt()
            val (lowNibble, pred1, idx1) = encodeSample(evenSample, predictor, stepIndex)
            predictor = pred1
            stepIndex = idx1

            val oddSample = pcm[i * 2 + 1].toInt()
            val (highNibble, pred2, idx2) = encodeSample(oddSample, predictor, stepIndex)
            predictor = pred2
            stepIndex = idx2

            out[HEADER_BYTES + i] = ((lowNibble and 0x0F) or ((highNibble and 0x0F) shl 4)).toByte()
        }

        state.predictor = predictor
        state.stepIndex = stepIndex
        return out
    }

    private data class EncodedSample(val nibble: Int, val predictor: Int, val stepIndex: Int)

    private fun encodeSample(sample: Int, currentPredictor: Int, currentStepIndex: Int): EncodedSample {
        val step = STEP_TABLE[currentStepIndex]
        var diff = sample - currentPredictor
        var nibble = 0
        if (diff < 0) {
            nibble = 8
            diff = -diff
        }

        var vpdiff = step shr 3
        if (diff >= step) {
            nibble = nibble or 4
            diff -= step
            vpdiff += step
        }
        val stepHalf = step shr 1
        if (diff >= stepHalf) {
            nibble = nibble or 2
            diff -= stepHalf
            vpdiff += stepHalf
        }
        val stepQuarter = step shr 2
        if (diff >= stepQuarter) {
            nibble = nibble or 1
            vpdiff += stepQuarter
        }

        val nextPredictor = if ((nibble and 8) != 0) {
            currentPredictor - vpdiff
        } else {
            currentPredictor + vpdiff
        }.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

        val nextStepIndex = (currentStepIndex + INDEX_TABLE[nibble]).coerceIn(0, MAX_STEP_INDEX)
        return EncodedSample(nibble, nextPredictor, nextStepIndex)
    }
}
