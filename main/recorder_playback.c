#include "recorder_playback.h"

#include <string.h>

static void mute(recorder_playback_t *p)
{
    p->enabled = false;
    p->head = p->count = 0;
    p->feedback = RECORDER_ACTION_NONE;
    // A rapid off/on must not resume an old utterance already held by the worker.
    ++p->revision;
}

void recorder_playback_link(recorder_playback_t *p, uint32_t generation, bool secure)
{
    if (p->generation != generation || !secure) {
        mute(p);
    }
    p->generation = generation;
    p->secure = secure;
}

bool recorder_playback_set(recorder_playback_t *p, uint32_t generation, bool enabled)
{
    if (!p->secure || p->generation != generation) {
        return false;
    }
    if (!enabled) {
        mute(p);
    } else {
        p->enabled = true;
    }
    return true;
}

bool recorder_playback_request(recorder_playback_t *p, uint32_t generation,
                               recorder_action_type_t action)
{
    if (action == RECORDER_ACTION_MUYU_TAP) {
        p->tap = true;
        return true;
    }
    if (!p->enabled || p->generation != generation ||
        (action != RECORDER_ACTION_CHEER && action != RECORDER_ACTION_NOTE_ACK &&
         action != RECORDER_ACTION_MUYU_WEEKLY)) {
        return false;
    }
    // Coalesce bursts of feedback, keeping the greeting ahead of short tones.
    if (p->feedback != RECORDER_ACTION_CHEER) {
        p->feedback = action;
    }
    return true;
}

bool recorder_playback_push(recorder_playback_t *p, uint32_t generation,
                            const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES])
{
    if (!p->enabled || generation != p->generation || p->count == RECORDER_SPEAKER_FRAMES) {
        return false;
    }
    size_t next = (p->head + p->count) % RECORDER_SPEAKER_FRAMES;
    memcpy(p->frames[next], frame, RECORDER_AUDIO_FRAME_BYTES);
    ++p->count;
    return true;
}

bool recorder_playback_current(const recorder_playback_t *p, uint32_t revision)
{
    return p->enabled && p->revision == revision;
}

bool recorder_playback_pop(recorder_playback_t *p, uint32_t revision,
                           uint8_t frame[RECORDER_AUDIO_FRAME_BYTES])
{
    if (!recorder_playback_current(p, revision) || p->count == 0) {
        return false;
    }
    memcpy(frame, p->frames[p->head], RECORDER_AUDIO_FRAME_BYTES);
    p->head = (p->head + 1U) % RECORDER_SPEAKER_FRAMES;
    --p->count;
    return true;
}
