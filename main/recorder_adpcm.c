#include "recorder_adpcm.h"

#include <string.h>

static const int16_t s_ima_step_table[89] = {
    7,     8,     9,     10,    11,    12,    13,    14,
    16,    17,    19,    21,    23,    25,    28,    31,
    34,    37,    41,    45,    50,    55,    60,    66,
    73,    80,    88,    97,    107,   118,   130,   143,
    157,   173,   190,   209,   230,   253,   279,   307,
    337,   371,   408,   449,   494,   544,   598,   658,
    724,   796,   876,   963,   1060,  1166,  1282,  1411,
    1552,  1707,  1878,  2066,  2272,  2499,  2749,  3024,
    3327,  3660,  4026,  4428,  4871,  5358,  5894,  6484,
    7132,  7845,  8630,  9493,  10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794,
    32767
};

static const int8_t s_ima_index_table[16] = {
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8
};

static int16_t recorder_clamp_pcm(int32_t value)
{
    if (value > 32767) {
        return 32767;
    }
    if (value < -32768) {
        return -32768;
    }
    return (int16_t)value;
}

static uint8_t recorder_clamp_step_index(int32_t index)
{
    if (index < 0) {
        return 0U;
    }
    if (index > (int32_t)RECORDER_ADPCM_MAX_STEP_INDEX) {
        return RECORDER_ADPCM_MAX_STEP_INDEX;
    }
    return (uint8_t)index;
}

static uint32_t recorder_isqrt64(uint64_t value)
{
    uint64_t result = 0;
    uint64_t bit = 1ULL << 62;

    while (bit > value) {
        bit >>= 2;
    }
    while (bit != 0ULL) {
        if (value >= result + bit) {
            value -= result + bit;
            result = (result >> 1) + bit;
        } else {
            result >>= 1;
        }
        bit >>= 2;
    }
    return (uint32_t)result;
}

void recorder_adpcm_init(recorder_adpcm_state_t *state)
{
    if (state == NULL) {
        return;
    }
    state->predictor = 0;
    state->step_index = 0U;
}

uint8_t recorder_adpcm_encode_sample(recorder_adpcm_state_t *state, int16_t sample)
{
    int32_t step;
    int32_t diff;
    int32_t delta;
    int32_t pred;
    uint8_t nibble = 0U;

    if (state == NULL) {
        return 0U;
    }
    if (state->step_index > RECORDER_ADPCM_MAX_STEP_INDEX) {
        state->step_index = RECORDER_ADPCM_MAX_STEP_INDEX;
    }

    step = s_ima_step_table[state->step_index];
    diff = (int32_t)sample - (int32_t)state->predictor;
    if (diff < 0) {
        nibble = 8U;
        diff = -diff;
    }

    delta = step >> 3;
    if (diff >= step) {
        nibble |= 4U;
        diff -= step;
        delta += step;
    }
    step >>= 1;
    if (diff >= step) {
        nibble |= 2U;
        diff -= step;
        delta += step;
    }
    step >>= 1;
    if (diff >= step) {
        nibble |= 1U;
        delta += step;
    }

    pred = (int32_t)state->predictor + ((nibble & 8U) != 0U ? -delta : delta);
    state->predictor = recorder_clamp_pcm(pred);
    state->step_index = recorder_clamp_step_index(
        (int32_t)state->step_index + (int32_t)s_ima_index_table[nibble]);
    return nibble;
}

int16_t recorder_adpcm_decode_sample(recorder_adpcm_state_t *state, uint8_t nibble)
{
    int32_t step;
    int32_t delta;
    int32_t pred;

    if (state == NULL) {
        return 0;
    }
    if (state->step_index > RECORDER_ADPCM_MAX_STEP_INDEX) {
        state->step_index = RECORDER_ADPCM_MAX_STEP_INDEX;
    }

    nibble &= 0x0FU;
    step = s_ima_step_table[state->step_index];
    delta = step >> 3;
    if ((nibble & 4U) != 0U) {
        delta += step;
    }
    if ((nibble & 2U) != 0U) {
        delta += step >> 1;
    }
    if ((nibble & 1U) != 0U) {
        delta += step >> 2;
    }

    pred = (int32_t)state->predictor + ((nibble & 8U) != 0U ? -delta : delta);
    state->predictor = recorder_clamp_pcm(pred);
    state->step_index = recorder_clamp_step_index(
        (int32_t)state->step_index + (int32_t)s_ima_index_table[nibble]);
    return state->predictor;
}

bool recorder_adpcm_encode_frame(recorder_adpcm_state_t *state, uint16_t seq,
                                 uint16_t session_id, uint8_t flags,
                                 const int16_t pcm_samples[RECORDER_AUDIO_FRAME_SAMPLES],
                                 uint8_t out_frame[RECORDER_AUDIO_FRAME_BYTES])
{
    uint16_t pred_u16;
    size_t i;

    if (state == NULL || pcm_samples == NULL || out_frame == NULL ||
        state->step_index > RECORDER_ADPCM_MAX_STEP_INDEX) {
        return false;
    }

    pred_u16 = (uint16_t)state->predictor;
    out_frame[0] = (uint8_t)(seq & 0xFFU);
    out_frame[1] = (uint8_t)((seq >> 8) & 0xFFU);
    out_frame[2] = (uint8_t)(session_id & 0xFFU);
    out_frame[3] = (uint8_t)((session_id >> 8) & 0xFFU);
    out_frame[4] = (uint8_t)(pred_u16 & 0xFFU);
    out_frame[5] = (uint8_t)((pred_u16 >> 8) & 0xFFU);
    out_frame[6] = state->step_index;
    out_frame[7] = flags;

    for (i = 0; i < RECORDER_AUDIO_FRAME_PAYLOAD_BYTES; ++i) {
        uint8_t low = recorder_adpcm_encode_sample(state, pcm_samples[i * 2U]);
        uint8_t high = recorder_adpcm_encode_sample(state, pcm_samples[i * 2U + 1U]);
        out_frame[RECORDER_AUDIO_FRAME_HEADER_BYTES + i] =
            (uint8_t)((low & 0x0FU) | ((high & 0x0FU) << 4));
    }
    return true;
}

bool recorder_adpcm_unpack_header(const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES],
                                  recorder_audio_frame_header_t *out_header)
{
    uint16_t pred_u16;

    if (frame == NULL || out_header == NULL) {
        return false;
    }
    if (frame[6] > RECORDER_ADPCM_MAX_STEP_INDEX) {
        return false;
    }

    out_header->seq = (uint16_t)((uint16_t)frame[0] | ((uint16_t)frame[1] << 8));
    out_header->session_id = (uint16_t)((uint16_t)frame[2] | ((uint16_t)frame[3] << 8));
    pred_u16 = (uint16_t)((uint16_t)frame[4] | ((uint16_t)frame[5] << 8));
    out_header->predictor = (int16_t)pred_u16;
    out_header->step_index = frame[6];
    out_header->flags = frame[7];
    return true;
}

bool recorder_adpcm_decode_frame(const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES],
                                 recorder_audio_frame_header_t *out_header,
                                 int16_t out_pcm[RECORDER_AUDIO_FRAME_SAMPLES])
{
    recorder_audio_frame_header_t header;
    recorder_adpcm_state_t state;
    size_t i;

    if (frame == NULL || out_pcm == NULL) {
        return false;
    }
    if (!recorder_adpcm_unpack_header(frame, &header)) {
        return false;
    }

    state.predictor = header.predictor;
    state.step_index = header.step_index;
    for (i = 0; i < RECORDER_AUDIO_FRAME_PAYLOAD_BYTES; ++i) {
        uint8_t packed = frame[RECORDER_AUDIO_FRAME_HEADER_BYTES + i];
        out_pcm[i * 2U] = recorder_adpcm_decode_sample(&state, packed & 0x0FU);
        out_pcm[i * 2U + 1U] = recorder_adpcm_decode_sample(&state, (packed >> 4) & 0x0FU);
    }
    if (out_header != NULL) {
        *out_header = header;
    }
    return true;
}

uint8_t recorder_pcm_rms_level(const int16_t *pcm_samples, size_t sample_count)
{
    uint64_t sum_squares = 0;
    uint32_t rms;
    uint32_t level;
    size_t i;

    if (pcm_samples == NULL || sample_count == 0U) {
        return 0U;
    }
    for (i = 0; i < sample_count; ++i) {
        int64_t sample = (int64_t)pcm_samples[i];
        sum_squares += (uint64_t)(sample * sample);
    }
    rms = recorder_isqrt64(sum_squares / (uint64_t)sample_count);
    /* Map 0..16384 RMS linearly to 0..100 so normal voice fills the meter cleanly. */
    level = (rms * 100U) / 16384U;
    if (level > 100U) {
        level = 100U;
    }
    return (uint8_t)level;
}
