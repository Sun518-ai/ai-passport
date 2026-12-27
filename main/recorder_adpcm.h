#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define RECORDER_AUDIO_SAMPLE_RATE 16000U
#define RECORDER_AUDIO_CHANNELS 1U
#define RECORDER_AUDIO_FRAME_MS 25U
#define RECORDER_AUDIO_FRAME_SAMPLES 400U
#define RECORDER_AUDIO_FRAME_HEADER_BYTES 8U
#define RECORDER_AUDIO_FRAME_PAYLOAD_BYTES 200U
#define RECORDER_AUDIO_FRAME_BYTES \
    (RECORDER_AUDIO_FRAME_HEADER_BYTES + RECORDER_AUDIO_FRAME_PAYLOAD_BYTES)
#define RECORDER_ADPCM_MAX_STEP_INDEX 88U

#define RECORDER_FRAME_FLAG_FIRST 0x01U
#define RECORDER_FRAME_FLAG_BOOKMARK 0x02U
#define RECORDER_FRAME_FLAG_RESUMED 0x04U

typedef struct {
    int16_t predictor;
    uint8_t step_index;
} recorder_adpcm_state_t;

typedef struct {
    uint16_t seq;
    uint16_t session_id;
    int16_t predictor;
    uint8_t step_index;
    uint8_t flags;
} recorder_audio_frame_header_t;

void recorder_adpcm_init(recorder_adpcm_state_t *state);
uint8_t recorder_adpcm_encode_sample(recorder_adpcm_state_t *state, int16_t sample);
int16_t recorder_adpcm_decode_sample(recorder_adpcm_state_t *state, uint8_t nibble);

bool recorder_adpcm_encode_frame(recorder_adpcm_state_t *state, uint16_t seq,
                                 uint16_t session_id, uint8_t flags,
                                 const int16_t pcm_samples[RECORDER_AUDIO_FRAME_SAMPLES],
                                 uint8_t out_frame[RECORDER_AUDIO_FRAME_BYTES]);

bool recorder_adpcm_unpack_header(const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES],
                                  recorder_audio_frame_header_t *out_header);

bool recorder_adpcm_decode_frame(const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES],
                                 recorder_audio_frame_header_t *out_header,
                                 int16_t out_pcm[RECORDER_AUDIO_FRAME_SAMPLES]);

uint8_t recorder_pcm_rms_level(const int16_t *pcm_samples, size_t sample_count);
