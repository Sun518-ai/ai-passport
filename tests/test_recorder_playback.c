#include "recorder_playback.h"

#include <assert.h>
#include <string.h>

static void test_mute_cancels_speech_but_not_local_taps(void)
{
    recorder_playback_t p = {0};
    uint8_t frame[RECORDER_AUDIO_FRAME_BYTES] = {1};
    uint8_t out[RECORDER_AUDIO_FRAME_BYTES];
    assert(!recorder_playback_set(&p, 0, true));
    assert(!recorder_playback_push(&p, 0, frame));
    recorder_playback_link(&p, 5, true);
    assert(!recorder_playback_push(&p, 5, frame));
    assert(!recorder_playback_request(&p, 5, RECORDER_ACTION_CHEER));
    assert(!recorder_playback_request(&p, 5, RECORDER_ACTION_NOTE_ACK));
    assert(!recorder_playback_request(&p, 5, RECORDER_ACTION_MUYU_WEEKLY));
    assert(recorder_playback_request(&p, 5, RECORDER_ACTION_MUYU_TAP));
    assert(!recorder_playback_set(&p, 3, true));
    assert(recorder_playback_set(&p, 5, true));
    uint32_t previous = p.revision;
    assert(!recorder_playback_request(&p, 3, RECORDER_ACTION_CHEER));
    assert(recorder_playback_request(&p, 5, RECORDER_ACTION_CHEER));
    assert(!recorder_playback_push(&p, 3, frame));
    assert(recorder_playback_push(&p, 5, frame));
    assert(recorder_playback_set(&p, 5, true));
    assert(p.count == 1 && p.feedback == RECORDER_ACTION_CHEER);
    assert(recorder_playback_current(&p, previous));
    assert(recorder_playback_set(&p, 5, false));
    assert(p.count == 0 && p.tap && p.feedback == RECORDER_ACTION_NONE);
    assert(recorder_playback_set(&p, 5, true));
    assert(!recorder_playback_current(&p, previous));
    assert(!recorder_playback_pop(&p, p.revision, out));
    assert(recorder_playback_push(&p, 5, frame));
    assert(!recorder_playback_pop(&p, previous, out));
    assert(recorder_playback_pop(&p, p.revision, out));
    assert(memcmp(frame, out, sizeof(frame)) == 0);
}

static void test_stream_wrap_and_disconnect(void)
{
    recorder_playback_t p = {0};
    uint8_t frame[RECORDER_AUDIO_FRAME_BYTES] = {0};
    uint8_t out[RECORDER_AUDIO_FRAME_BYTES];
    recorder_playback_link(&p, 1, true);
    assert(recorder_playback_set(&p, 1, true));
    for (unsigned i = 0; i < RECORDER_SPEAKER_FRAMES; ++i) {
        frame[0] = (uint8_t)i;
        assert(recorder_playback_push(&p, 1, frame));
    }
    assert(!recorder_playback_push(&p, 1, frame));
    for (unsigned i = 0; i < RECORDER_SPEAKER_FRAMES * 2; ++i) {
        assert(recorder_playback_pop(&p, p.revision, out));
        assert(out[0] == i);
        frame[0] = (uint8_t)(i + RECORDER_SPEAKER_FRAMES);
        assert(recorder_playback_push(&p, 1, frame));
    }
    assert(recorder_playback_request(&p, 1, RECORDER_ACTION_MUYU_WEEKLY));
    recorder_playback_link(&p, 1, false);
    assert(!p.enabled && p.count == 0 && p.feedback == RECORDER_ACTION_NONE);
    assert(!recorder_playback_set(&p, 1, true));
    recorder_playback_link(&p, 1, true);
    assert(!p.enabled);
    assert(recorder_playback_set(&p, 1, true));
    recorder_playback_link(&p, 3, true);
    assert(!p.enabled && !recorder_playback_set(&p, 1, true));
    assert(!recorder_playback_push(&p, 3, frame));
}

int main(void)
{
    test_mute_cancels_speech_but_not_local_taps();
    test_stream_wrap_and_disconnect();
    return 0;
}
