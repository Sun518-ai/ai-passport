#include "recorder_state.h"

#include <stdio.h>
#include <string.h>

static void recorder_copy_str(char *dst, size_t dst_size, const char *src)
{
    size_t len = 0U;

    if (dst == NULL || dst_size == 0U) {
        return;
    }
    if (src != NULL) {
        while (len + 1U < dst_size && src[len] != '\0') {
            ++len;
        }
        memcpy(dst, src, len);
    }
    dst[len] = '\0';
}

static uint32_t recorder_compute_elapsed_ms(const recorder_state_t *state, uint64_t now_ms)
{
    uint64_t delta = 0ULL;
    uint64_t total;

    if (state->mode == RECORDER_MODE_RECORDING && now_ms >= state->rec_segment_start_ms) {
        delta = now_ms - state->rec_segment_start_ms;
    }
    total = (uint64_t)state->elapsed_accum_ms + delta;
    return total > UINT32_MAX ? UINT32_MAX : (uint32_t)total;
}

static uint16_t recorder_next_session_id(uint16_t current)
{
    uint16_t next = (uint16_t)(current + 1U);
    return next == 0U ? 1U : next;
}

static void recorder_set_stop_action(const recorder_state_t *state, uint64_t now_ms,
                                     recorder_action_type_t type,
                                     recorder_stop_reason_t reason,
                                     recorder_action_t *out_action)
{
    out_action->type = type;
    out_action->session_id = state->session_id;
    out_action->seq = state->current_seq;
    out_action->elapsed_ms = recorder_compute_elapsed_ms(state, now_ms);
    out_action->total_frames = state->total_frames;
    out_action->dropped_frames = state->dropped_frames;
    out_action->connection_generation = state->connection_generation;
    out_action->stop_reason = reason;
}

const char *recorder_mode_to_string(recorder_mode_t mode)
{
    switch (mode) {
    case RECORDER_MODE_OFFLINE:
        return "offline";
    case RECORDER_MODE_PAIRING:
        return "pairing";
    case RECORDER_MODE_READY:
        return "ready";
    case RECORDER_MODE_RECORDING:
        return "recording";
    case RECORDER_MODE_PAUSED:
        return "paused";
    case RECORDER_MODE_ERROR:
        return "error";
    default:
        return "offline";
    }
}

static int32_t recorder_compute_local_day_id(const recorder_state_t *state, uint64_t now_ms)
{
    int64_t elapsed_sec = 0;
    int64_t local_sec;

    if (state == NULL || !state->time_synced) {
        return 0;
    }
    if (now_ms >= state->time_sync_mono_ms) {
        elapsed_sec = (int64_t)((now_ms - state->time_sync_mono_ms) / 1000ULL);
    }
    local_sec = state->synced_epoch + elapsed_sec + (int64_t)state->synced_tz_offset;
    if (local_sec < 0) {
        return 0;
    }
    return (int32_t)(local_sec / 86400LL);
}

static void recorder_rollover_muyu_day(recorder_state_t *state, uint64_t now_ms)
{
    int32_t day_id = recorder_compute_local_day_id(state, now_ms);

    if (day_id <= 0) {
        return;
    }
    if (state->muyu_day_id != 0 && state->muyu_day_id != day_id) {
        state->merit_count = 0U;
    }
    state->muyu_day_id = day_id;
}

static void recorder_refresh_screen_awake(recorder_state_t *state, uint64_t now_ms)
{
    bool force_on = state->mode == RECORDER_MODE_RECORDING ||
                    state->mode == RECORDER_MODE_PAUSED ||
                    state->passkey_visible ||
                    state->unpair_confirm_open ||
                    state->muyu_visible ||
                    state->cheer_visible ||
                    state->weekly_visible ||
                    state->note_visible;

    state->screen_awake = force_on || (now_ms < state->screen_until_ms);
}

void recorder_state_init(recorder_state_t *state)
{
    if (state == NULL) {
        return;
    }
    memset(state, 0, sizeof(*state));
    state->mode = RECORDER_MODE_OFFLINE;
    state->screen_awake = true;
    state->screen_until_ms = RECORDER_SCREEN_IDLE_TIMEOUT_MS;
    recorder_copy_str(state->status_text, sizeof(state->status_text), "Waiting for BLE");
}

void recorder_state_restore_muyu(recorder_state_t *state, int32_t day_id,
                                 uint32_t today_count, uint32_t unsynced_delta)
{
    if (state == NULL) {
        return;
    }
    state->muyu_day_id = day_id;
    state->merit_count = today_count;
    state->muyu_unsynced_delta = unsynced_delta;
}

void recorder_state_update_telemetry(recorder_state_t *state, uint8_t audio_level,
                                     uint8_t buf_pct, uint16_t current_seq,
                                     uint32_t total_frames, uint32_t dropped_frames,
                                     bool audio_subscribed)
{
    if (state == NULL) {
        return;
    }
    state->audio_level = audio_level > 100U ? 100U : audio_level;
    state->buf_pct = buf_pct > 100U ? 100U : buf_pct;
    state->current_seq = current_seq;
    state->total_frames = total_frames;
    state->dropped_frames = dropped_frames;
    state->audio_subscribed = audio_subscribed;
}

void recorder_state_update_battery(recorder_state_t *state, bool available,
                                   uint8_t percent, uint16_t millivolts)
{
    if (state == NULL) {
        return;
    }
    state->battery_available = available;
    state->battery_percent = percent > 100U ? 100U : percent;
    state->battery_mv = millivolts;
}

void recorder_state_reduce(recorder_state_t *state, const recorder_event_t *event,
                           uint64_t now_ms, recorder_action_t *out_action)
{
    if (out_action != NULL) {
        memset(out_action, 0, sizeof(*out_action));
    }
    if (state == NULL || event == NULL) {
        return;
    }

    switch (event->type) {
    case RECORDER_EVENT_TICK:
        if (state->mode == RECORDER_MODE_RECORDING) {
            state->elapsed_ms = recorder_compute_elapsed_ms(state, now_ms);
        }
        if (state->muyu_visible && now_ms >= state->muyu_until_ms) {
            state->muyu_visible = false;
        }
        if (state->cheer_visible && now_ms >= state->cheer_until_ms) {
            state->cheer_visible = false;
        }
        if (state->weekly_visible && now_ms >= state->weekly_until_ms) {
            state->weekly_visible = false;
        }
        if (state->note_visible && now_ms >= state->note_until_ms) {
            state->note_visible = false;
        }
        break;

    case RECORDER_EVENT_BLE_CONNECTED:
        state->ble_connected = true;
        state->ble_secure = false;
        state->audio_subscribed = false;
        state->passkey_visible = false;
        state->unpair_confirm_open = false;
        state->connection_generation = event->connection_generation;
        state->mode = RECORDER_MODE_PAIRING;
        recorder_copy_str(state->status_text, sizeof(state->status_text), "Securing link");
        break;

    case RECORDER_EVENT_BLE_PASSKEY:
        if (!state->ble_connected ||
            event->connection_generation != state->connection_generation) {
            break;
        }
        state->passkey_visible = true;
        state->passkey = event->passkey;
        state->unpair_confirm_open = false;
        state->mode = RECORDER_MODE_PAIRING;
        recorder_copy_str(state->status_text, sizeof(state->status_text), "Enter passkey");
        break;

    case RECORDER_EVENT_BLE_ENCRYPTION:
        if (!state->ble_connected ||
            event->connection_generation != state->connection_generation) {
            break;
        }
        state->passkey_visible = false;
        state->ble_secure = event->secure;
        if (event->secure) {
            if (state->mode == RECORDER_MODE_PAIRING || state->mode == RECORDER_MODE_OFFLINE) {
                state->mode = RECORDER_MODE_READY;
                recorder_copy_str(state->status_text, sizeof(state->status_text),
                                  "Ready to record");
            }
        } else {
            if ((state->mode == RECORDER_MODE_RECORDING ||
                 state->mode == RECORDER_MODE_PAUSED) &&
                out_action != NULL) {
                recorder_set_stop_action(state, now_ms, RECORDER_ACTION_ABORT_RECORDING,
                                         RECORDER_STOP_DISCONNECT, out_action);
                state->elapsed_ms = out_action->elapsed_ms;
            }
            state->mode = RECORDER_MODE_PAIRING;
            recorder_copy_str(state->status_text, sizeof(state->status_text),
                              "Encryption failed");
        }
        break;

    case RECORDER_EVENT_BLE_DISCONNECTED:
        if (state->ble_connected &&
            (state->mode == RECORDER_MODE_RECORDING || state->mode == RECORDER_MODE_PAUSED) &&
            out_action != NULL) {
            recorder_set_stop_action(state, now_ms, RECORDER_ACTION_ABORT_RECORDING,
                                     RECORDER_STOP_DISCONNECT, out_action);
            state->elapsed_ms = out_action->elapsed_ms;
        }
        state->ble_connected = false;
        state->ble_secure = false;
        state->audio_subscribed = false;
        state->passkey_visible = false;
        state->unpair_confirm_open = false;
        state->connection_generation = event->connection_generation;
        state->audio_level = 0U;
        state->buf_pct = 0U;
        state->mode = RECORDER_MODE_OFFLINE;
        recorder_copy_str(state->status_text, sizeof(state->status_text), "BLE disconnected");
        break;

    case RECORDER_EVENT_BOND_DELETE_RESULT:
        state->unpair_confirm_open = false;
        if (event->success) {
            recorder_copy_str(state->status_text, sizeof(state->status_text), "Bonds cleared");
        } else {
            recorder_copy_str(state->status_text, sizeof(state->status_text), "Unpair failed");
        }
        break;

    case RECORDER_EVENT_RX_ACK:
        if (!state->ble_secure ||
            event->connection_generation != state->connection_generation ||
            event->rx.type != RECORDER_RX_REC_ACK) {
            break;
        }
        state->has_ack = true;
        state->last_ack_ok = event->rx.data.rec_ack.ok;
        state->last_ack_session_id = event->rx.data.rec_ack.session_id;
        state->last_ack_rx_frames = event->rx.data.rec_ack.rx_frames;
        recorder_copy_str(state->last_ack_file, sizeof(state->last_ack_file),
                          event->rx.data.rec_ack.file);
        recorder_copy_str(state->last_ack_error, sizeof(state->last_ack_error),
                          event->rx.data.rec_ack.error);
        if (event->rx.data.rec_ack.ok) {
            recorder_copy_str(state->status_text, sizeof(state->status_text), "Saved on phone");
        } else {
            recorder_copy_str(state->status_text, sizeof(state->status_text),
                              event->rx.data.rec_ack.error[0] != '\0'
                                  ? event->rx.data.rec_ack.error
                                  : "Save error");
        }
        break;

    case RECORDER_EVENT_RX_TIME_SYNC:
        if (!state->ble_secure ||
            event->connection_generation != state->connection_generation ||
            event->rx.type != RECORDER_RX_TIME_SYNC) {
            break;
        }
        state->time_synced = true;
        state->synced_epoch = event->rx.data.time_sync.epoch;
        state->synced_tz_offset = event->rx.data.time_sync.tz_offset;
        state->time_sync_mono_ms = now_ms;
        recorder_rollover_muyu_day(state, now_ms);
        if (state->muyu_unsynced_delta > 0U && out_action != NULL) {
            out_action->type = RECORDER_ACTION_MUYU_SYNC;
            out_action->muyu_delta = state->muyu_unsynced_delta;
            out_action->muyu_today = state->merit_count;
            out_action->connection_generation = state->connection_generation;
        }
        break;

    case RECORDER_EVENT_RX_CHEER: {
        uint32_t dur_ms;
        if (!state->ble_secure ||
            event->connection_generation != state->connection_generation ||
            event->rx.type != RECORDER_RX_CHEER) {
            break;
        }
        dur_ms = event->rx.data.cheer.duration_ms;
        if (dur_ms < 1000U || dur_ms > 15000U) {
            dur_ms = 5000U;
        }
        state->cheer_visible = true;
        state->cheer_until_ms = now_ms + (uint64_t)dur_ms;
        state->muyu_visible = false;
        state->weekly_visible = false;
        if (out_action != NULL) {
            out_action->type = RECORDER_ACTION_CHEER;
        }
        break;
    }

    case RECORDER_EVENT_RX_MUYU_WEEKLY: {
        uint32_t dur_ms;
        if (!state->ble_secure ||
            event->connection_generation != state->connection_generation ||
            event->rx.type != RECORDER_RX_MUYU_WEEKLY) {
            break;
        }
        dur_ms = event->rx.data.muyu_weekly.duration_ms;
        if (dur_ms < 2000U || dur_ms > 20000U) {
            dur_ms = 8000U;
        }
        state->weekly_visible = true;
        state->weekly_until_ms = now_ms + (uint64_t)dur_ms;
        state->weekly_total = event->rx.data.muyu_weekly.total;
        state->weekly_peak = event->rx.data.muyu_weekly.peak;
        recorder_copy_str(state->weekly_peak_day, sizeof(state->weekly_peak_day),
                          event->rx.data.muyu_weekly.peak_day);
        state->muyu_visible = false;
        state->cheer_visible = false;
        if (out_action != NULL) {
            out_action->type = RECORDER_ACTION_MUYU_WEEKLY;
        }
        break;
    }

    case RECORDER_EVENT_RX_NOTE_ACK: {
        uint32_t dur_ms;
        if (!state->ble_secure ||
            event->connection_generation != state->connection_generation ||
            event->rx.type != RECORDER_RX_NOTE_ACK) {
            break;
        }
        dur_ms = event->rx.data.note_ack.duration_ms;
        if (dur_ms < 1500U || dur_ms > 15000U) {
            dur_ms = 5000U;
        }
        state->note_visible = true;
        state->note_until_ms = now_ms + (uint64_t)dur_ms;
        state->note_ok = event->rx.data.note_ack.ok;
        recorder_copy_str(state->note_title, sizeof(state->note_title),
                          event->rx.data.note_ack.title[0] != '\0'
                              ? event->rx.data.note_ack.title
                              : (state->note_ok ? "SENT OK!" : "SEND FAILED"));
        recorder_copy_str(state->note_body, sizeof(state->note_body),
                          event->rx.data.note_ack.body);
        state->muyu_visible = false;
        state->cheer_visible = false;
        state->weekly_visible = false;
        if (out_action != NULL) {
            out_action->type = RECORDER_ACTION_NOTE_ACK;
        }
        break;
    }

    case RECORDER_EVENT_OVERFLOW:
        if (state->mode == RECORDER_MODE_RECORDING || state->mode == RECORDER_MODE_PAUSED) {
            if (out_action != NULL) {
                recorder_set_stop_action(state, now_ms, RECORDER_ACTION_STOP_RECORDING,
                                         RECORDER_STOP_OVERFLOW, out_action);
            }
            state->elapsed_ms = recorder_compute_elapsed_ms(state, now_ms);
            state->mode = RECORDER_MODE_ERROR;
            state->audio_level = 0U;
            recorder_copy_str(state->status_text, sizeof(state->status_text), "Buffer overflow");
        }
        break;

    case RECORDER_EVENT_AUDIO_ERROR:
        if (state->mode == RECORDER_MODE_RECORDING || state->mode == RECORDER_MODE_PAUSED) {
            if (out_action != NULL) {
                recorder_set_stop_action(state, now_ms, RECORDER_ACTION_STOP_RECORDING,
                                         RECORDER_STOP_ERROR, out_action);
            }
            state->elapsed_ms = recorder_compute_elapsed_ms(state, now_ms);
        }
        state->mode = RECORDER_MODE_ERROR;
        state->audio_level = 0U;
        recorder_copy_str(state->status_text, sizeof(state->status_text), "Audio error");
        break;

    case RECORDER_EVENT_KEY_DOUBLE:
        state->screen_until_ms = now_ms + RECORDER_SCREEN_IDLE_TIMEOUT_MS;
        if (state->passkey_visible || state->unpair_confirm_open) {
            break;
        }
        if (event->key == RECORDER_KEY_UP &&
            state->mode == RECORDER_MODE_READY &&
            state->ble_secure) {
            state->muyu_visible = false;
            state->cheer_visible = false;
            state->weekly_visible = false;
            state->note_visible = true;
            state->note_until_ms = now_ms + 12000ULL;
            state->note_ok = true;
            recorder_copy_str(state->note_title, sizeof(state->note_title), "BOOKING F18");
            recorder_copy_str(state->note_body, sizeof(state->note_body), "Finding free room...");
            if (out_action != NULL) {
                out_action->type = RECORDER_ACTION_WORKFLOW_BOOK_ROOM;
                out_action->connection_generation = state->connection_generation;
            }
        }
        break;

    case RECORDER_EVENT_KEY_LONG:
        state->screen_until_ms = now_ms + RECORDER_SCREEN_IDLE_TIMEOUT_MS;
        if (state->passkey_visible) {
            break;
        }
        if (event->key == RECORDER_KEY_UP &&
            state->mode != RECORDER_MODE_RECORDING &&
            state->mode != RECORDER_MODE_PAUSED) {
            state->unpair_confirm_open = !state->unpair_confirm_open;
            recorder_copy_str(state->status_text, sizeof(state->status_text),
                              state->unpair_confirm_open ? "Confirm unpair?" : "Cancelled");
        } else if (event->key == RECORDER_KEY_OK &&
                   state->mode == RECORDER_MODE_READY &&
                   state->ble_secure) {
            state->rec_mode = RECORDER_REC_MODE_MEETING;
            state->session_id = recorder_next_session_id(state->session_id);
            state->current_seq = 0U;
            state->total_frames = 0U;
            state->dropped_frames = 0U;
            state->bookmark_count = 0U;
            state->elapsed_accum_ms = 0U;
            state->elapsed_ms = 0U;
            state->rec_segment_start_ms = now_ms;
            state->mode = RECORDER_MODE_RECORDING;
            recorder_copy_str(state->status_text, sizeof(state->status_text), "Recording");
            if (out_action != NULL) {
                out_action->type = RECORDER_ACTION_START_RECORDING;
                out_action->rec_mode = RECORDER_REC_MODE_MEETING;
                out_action->session_id = state->session_id;
                out_action->connection_generation = state->connection_generation;
            }
        } else if (event->key == RECORDER_KEY_DOWN &&
                   state->mode == RECORDER_MODE_READY &&
                   state->ble_secure) {
            state->rec_mode = RECORDER_REC_MODE_TASK;
            state->session_id = recorder_next_session_id(state->session_id);
            state->current_seq = 0U;
            state->total_frames = 0U;
            state->dropped_frames = 0U;
            state->bookmark_count = 0U;
            state->elapsed_accum_ms = 0U;
            state->elapsed_ms = 0U;
            state->rec_segment_start_ms = now_ms;
            state->mode = RECORDER_MODE_RECORDING;
            recorder_copy_str(state->status_text, sizeof(state->status_text), "Voice Task");
            if (out_action != NULL) {
                out_action->type = RECORDER_ACTION_START_RECORDING;
                out_action->rec_mode = RECORDER_REC_MODE_TASK;
                out_action->session_id = state->session_id;
                out_action->connection_generation = state->connection_generation;
            }
        }
        break;

    case RECORDER_EVENT_KEY_CLICK:
        state->screen_until_ms = now_ms + RECORDER_SCREEN_IDLE_TIMEOUT_MS;
        if (state->passkey_visible) {
            break;
        }
        if (state->unpair_confirm_open) {
            state->unpair_confirm_open = false;
            if (event->key == RECORDER_KEY_OK) {
                if (out_action != NULL) {
                    out_action->type = RECORDER_ACTION_UNPAIR;
                }
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Unpairing...");
            } else {
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Unpair cancelled");
            }
            break;
        }

        if (event->key == RECORDER_KEY_OK) {
            if (state->mode == RECORDER_MODE_RECORDING ||
                state->mode == RECORDER_MODE_PAUSED) {
                uint32_t final_elapsed = recorder_compute_elapsed_ms(state, now_ms);
                if (out_action != NULL) {
                    recorder_set_stop_action(state, now_ms, RECORDER_ACTION_STOP_RECORDING,
                                             RECORDER_STOP_USER, out_action);
                }
                state->elapsed_ms = final_elapsed;
                state->elapsed_accum_ms = final_elapsed;
                state->mode = state->ble_secure ? RECORDER_MODE_READY : RECORDER_MODE_OFFLINE;
                state->audio_level = 0U;
                state->info_expanded = false;
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Stopped");
            } else if (state->mode == RECORDER_MODE_ERROR) {
                state->mode = state->ble_secure ? RECORDER_MODE_READY
                                                : (state->ble_connected ? RECORDER_MODE_PAIRING
                                                                        : RECORDER_MODE_OFFLINE);
                state->info_expanded = false;
                recorder_copy_str(state->status_text, sizeof(state->status_text),
                                  state->mode == RECORDER_MODE_READY ? "Ready to record"
                                                                     : "Waiting for BLE");
            } else {
                state->info_expanded = false;
            }
        } else if (event->key == RECORDER_KEY_UP) {
            if (state->mode == RECORDER_MODE_RECORDING) {
                state->elapsed_ms = recorder_compute_elapsed_ms(state, now_ms);
                state->elapsed_accum_ms = state->elapsed_ms;
                state->mode = RECORDER_MODE_PAUSED;
                state->audio_level = 0U;
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Paused");
                if (out_action != NULL) {
                    out_action->type = RECORDER_ACTION_PAUSE_RECORDING;
                    out_action->session_id = state->session_id;
                    out_action->connection_generation = state->connection_generation;
                }
            } else if (state->mode == RECORDER_MODE_PAUSED) {
                state->rec_segment_start_ms = now_ms;
                state->mode = RECORDER_MODE_RECORDING;
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Recording");
                if (out_action != NULL) {
                    out_action->type = RECORDER_ACTION_RESUME_RECORDING;
                    out_action->session_id = state->session_id;
                    out_action->connection_generation = state->connection_generation;
                }
            } else {
                recorder_rollover_muyu_day(state, now_ms);
                if (state->merit_count < UINT32_MAX) {
                    ++state->merit_count;
                }
                ++state->muyu_tap_seq;
                if (state->muyu_unsynced_delta < UINT32_MAX) {
                    ++state->muyu_unsynced_delta;
                }
                state->muyu_visible = true;
                state->muyu_until_ms = now_ms + 2500ULL;
                if (out_action != NULL) {
                    out_action->type = RECORDER_ACTION_MUYU_TAP;
                    out_action->muyu_delta = state->muyu_unsynced_delta;
                    out_action->muyu_today = state->merit_count;
                    out_action->connection_generation = state->connection_generation;
                }
            }
        } else if (event->key == RECORDER_KEY_DOWN) {
            if ((state->mode == RECORDER_MODE_RECORDING ||
                 state->mode == RECORDER_MODE_PAUSED) &&
                state->rec_mode == RECORDER_REC_MODE_TASK) {
                uint32_t final_elapsed = recorder_compute_elapsed_ms(state, now_ms);
                if (out_action != NULL) {
                    recorder_set_stop_action(state, now_ms, RECORDER_ACTION_STOP_RECORDING,
                                             RECORDER_STOP_USER, out_action);
                }
                state->elapsed_ms = final_elapsed;
                state->elapsed_accum_ms = final_elapsed;
                state->mode = state->ble_secure ? RECORDER_MODE_READY : RECORDER_MODE_OFFLINE;
                state->audio_level = 0U;
                state->info_expanded = false;
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Creating task");
            } else if (state->mode == RECORDER_MODE_RECORDING) {
                uint32_t elapsed = recorder_compute_elapsed_ms(state, now_ms);
                state->elapsed_ms = elapsed;
                if (state->bookmark_count < UINT32_MAX) {
                    ++state->bookmark_count;
                }
                (void)snprintf(state->status_text, sizeof(state->status_text),
                               "Bookmark #%lu", (unsigned long)state->bookmark_count);
                if (out_action != NULL) {
                    out_action->type = RECORDER_ACTION_MARK;
                    out_action->session_id = state->session_id;
                    out_action->seq = state->current_seq;
                    out_action->elapsed_ms = elapsed;
                    out_action->connection_generation = state->connection_generation;
                }
            } else {
                state->info_expanded = !state->info_expanded;
            }
        }
        break;
    }

    recorder_refresh_screen_awake(state, now_ms);
}

void recorder_state_snapshot(const recorder_state_t *state,
                             recorder_ui_snapshot_t *out_snapshot)
{
    if (state == NULL || out_snapshot == NULL) {
        return;
    }
    memset(out_snapshot, 0, sizeof(*out_snapshot));
    out_snapshot->mode = state->mode;
    out_snapshot->rec_mode = state->rec_mode;
    out_snapshot->ble_connected = state->ble_connected;
    out_snapshot->ble_secure = state->ble_secure;
    out_snapshot->audio_subscribed = state->audio_subscribed;
    out_snapshot->passkey_visible = state->passkey_visible;
    out_snapshot->passkey = state->passkey;
    out_snapshot->unpair_confirm_open = state->unpair_confirm_open;
    out_snapshot->info_expanded = state->info_expanded;
    out_snapshot->session_id = state->session_id;
    out_snapshot->total_frames = state->total_frames;
    out_snapshot->dropped_frames = state->dropped_frames;
    out_snapshot->bookmark_count = state->bookmark_count;
    out_snapshot->elapsed_ms = state->elapsed_ms;
    out_snapshot->audio_level = state->audio_level;
    out_snapshot->buf_pct = state->buf_pct;
    out_snapshot->battery_available = state->battery_available;
    out_snapshot->battery_percent = state->battery_percent;
    out_snapshot->battery_mv = state->battery_mv;
    out_snapshot->has_ack = state->has_ack;
    out_snapshot->last_ack_ok = state->last_ack_ok;
    out_snapshot->merit_count = state->merit_count;
    out_snapshot->muyu_tap_seq = state->muyu_tap_seq;
    out_snapshot->muyu_visible = state->muyu_visible;
    out_snapshot->cheer_visible = state->cheer_visible;
    out_snapshot->weekly_visible = state->weekly_visible;
    out_snapshot->weekly_total = state->weekly_total;
    out_snapshot->weekly_peak = state->weekly_peak;
    recorder_copy_str(out_snapshot->weekly_peak_day, sizeof(out_snapshot->weekly_peak_day),
                      state->weekly_peak_day);
    out_snapshot->note_visible = state->note_visible;
    out_snapshot->note_ok = state->note_ok;
    out_snapshot->screen_awake = state->screen_awake;
    recorder_copy_str(out_snapshot->note_title, sizeof(out_snapshot->note_title),
                      state->note_title);
    recorder_copy_str(out_snapshot->note_body, sizeof(out_snapshot->note_body),
                      state->note_body);
    recorder_copy_str(out_snapshot->last_ack_file, sizeof(out_snapshot->last_ack_file),
                      state->last_ack_file);
    recorder_copy_str(out_snapshot->last_ack_error, sizeof(out_snapshot->last_ack_error),
                      state->last_ack_error);
    recorder_copy_str(out_snapshot->status_text, sizeof(out_snapshot->status_text),
                      state->status_text);
}
