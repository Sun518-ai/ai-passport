#pragma once

#include <stdbool.h>
#include <stdint.h>

#include "recorder_state.h"

#define RECORDER_AUDIO_IDLE_MS 3000ULL
#define RECORDER_BATTERY_SAMPLE_MS 10000ULL

typedef struct {
    unsigned users;
    uint64_t suspend_at_ms;
} recorder_audio_power_t;

// Both PCM workers take a reference for the entire stream, including buffered writes.
// The caller serializes these transitions with codec wake/suspend.
void recorder_audio_acquire(recorder_audio_power_t *audio);
void recorder_audio_release(recorder_audio_power_t *audio, uint64_t now_ms);
bool recorder_audio_suspend_due(const recorder_audio_power_t *audio, uint64_t now_ms);

typedef struct {
    uint64_t change_ms;
    uint32_t generation;
    bool secured;
    bool streaming;
    bool requested;
} recorder_link_power_t;

bool recorder_link_change_due(recorder_link_power_t *link, const recorder_state_t *state,
                              bool playing, uint64_t now_ms);

typedef struct {
    uint64_t last_attempt_ms;
    uint32_t generation;
    recorder_mode_t mode;
    bool delivered;
    bool attempted;
} recorder_report_t;

bool recorder_report_due(const recorder_report_t *report, const recorder_state_t *state,
                         uint64_t now_ms);
void recorder_report_result(recorder_report_t *report, const recorder_state_t *state,
                            uint64_t now_ms, bool sent);
