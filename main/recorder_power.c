#include "recorder_power.h"

#define RECORDER_ACTIVE_REPORT_MS 1000ULL
#define RECORDER_IDLE_REPORT_MS 15000ULL

void recorder_audio_acquire(recorder_audio_power_t *audio)
{
    ++audio->users;
    audio->suspend_at_ms = 0;
}

void recorder_audio_release(recorder_audio_power_t *audio, uint64_t now_ms)
{
    if (audio->users && --audio->users == 0) {
        audio->suspend_at_ms = now_ms + RECORDER_AUDIO_IDLE_MS;
    }
}

bool recorder_audio_suspend_due(const recorder_audio_power_t *audio, uint64_t now_ms)
{
    return audio->users == 0 && audio->suspend_at_ms && now_ms >= audio->suspend_at_ms;
}

bool recorder_link_change_due(recorder_link_power_t *link, const recorder_state_t *state,
                              bool playing, uint64_t now_ms)
{
    bool streaming = playing || state->mode == RECORDER_MODE_RECORDING;
    if (!state->ble_secure) {
        link->secured = false;
        return false;
    }
    if (!link->secured || link->generation != state->connection_generation ||
        link->streaming != streaming) {
        link->secured = true;
        link->generation = state->connection_generation;
        link->streaming = streaming;
        link->change_ms = now_ms;
        link->requested = false;
    }
    // Give the phone's own priority request time to finish. Never fight a peer
    // which refuses a parameter change or overrules the peripheral's request.
    if (link->requested || now_ms - link->change_ms < (streaming ? 500ULL : 20000ULL)) {
        return false;
    }
    link->requested = true;
    return true;
}

bool recorder_report_due(const recorder_report_t *report, const recorder_state_t *state,
                         uint64_t now_ms)
{
    if (!state->ble_secure) {
        return false;
    }
    if (!report->attempted || state->connection_generation != report->generation ||
        state->mode != report->mode) {
        return true;
    }
    // A secure link can still be waiting for CCCD subscription. Retry at most 1 Hz.
    uint64_t interval = !report->delivered || state->mode == RECORDER_MODE_RECORDING
                            ? RECORDER_ACTIVE_REPORT_MS : RECORDER_IDLE_REPORT_MS;
    return now_ms - report->last_attempt_ms >= interval;
}

void recorder_report_result(recorder_report_t *report, const recorder_state_t *state,
                            uint64_t now_ms, bool sent)
{
    report->last_attempt_ms = now_ms;
    report->generation = state->connection_generation;
    report->mode = state->mode;
    report->delivered = sent;
    report->attempted = true;
}
