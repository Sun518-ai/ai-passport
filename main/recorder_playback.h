#pragma once

#include "recorder_adpcm.h"
#include "recorder_state.h"

#define RECORDER_SPEAKER_FRAMES 32U

// Speaker requests only. The microphone and the manual tap remain independent.
// The caller holds the speaker lock during queue and permission changes.
typedef struct {
    uint8_t frames[RECORDER_SPEAKER_FRAMES][RECORDER_AUDIO_FRAME_BYTES];
    size_t head;
    size_t count;
    uint32_t generation;
    uint32_t revision;
    bool secure;
    bool enabled;
    bool tap;
    recorder_action_type_t feedback;
} recorder_playback_t;

void recorder_playback_link(recorder_playback_t *p, uint32_t generation, bool secure);
bool recorder_playback_set(recorder_playback_t *p, uint32_t generation, bool enabled);
bool recorder_playback_request(recorder_playback_t *p, uint32_t generation,
                               recorder_action_type_t action);
bool recorder_playback_push(recorder_playback_t *p, uint32_t generation,
                            const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES]);
bool recorder_playback_pop(recorder_playback_t *p, uint32_t revision,
                           uint8_t frame[RECORDER_AUDIO_FRAME_BYTES]);
bool recorder_playback_current(const recorder_playback_t *p, uint32_t revision);
