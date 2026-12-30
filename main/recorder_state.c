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

static void recorder_expire_overlays(recorder_state_t *state, uint64_t now_ms)
{
    if (now_ms >= state->muyu_until_ms) {
        state->muyu_visible = false;
    }
    if (now_ms >= state->cheer_until_ms) {
        state->cheer_visible = false;
    }
    if (now_ms >= state->weekly_until_ms) {
        state->weekly_visible = false;
    }
    if (now_ms >= state->note_until_ms) {
        state->note_visible = false;
    }
}

static void recorder_refresh_screen(recorder_state_t *state, uint64_t now_ms)
{
    uint64_t remaining_ms = state->screen_until_ms > now_ms ? state->screen_until_ms - now_ms : 0ULL;

    if (state->passkey_visible || state->unpair_confirm_open || state->muyu_visible ||
        state->cheer_visible || state->weekly_visible || state->note_visible ||
        remaining_ms > RECORDER_SCREEN_IDLE_TIMEOUT_MS - RECORDER_SCREEN_DIM_AFTER_MS) {
        state->screen_brightness_pct = RECORDER_SCREEN_BRIGHT_PCT;
    } else if (remaining_ms > 0U) {
        state->screen_brightness_pct = RECORDER_SCREEN_DIM_PCT;
    } else if (state->mode == RECORDER_MODE_RECORDING) {
        /* Keep a visible recording indicator until capture stops or pauses. */
        state->screen_brightness_pct = RECORDER_SCREEN_RECORDING_PCT;
    } else {
        state->screen_brightness_pct = 0U;
    }
    state->screen_awake = state->screen_brightness_pct > 0U;
}

static void recorder_set_binding(recorder_slot_binding_t *slot, recorder_bind_kind_t kind,
                                 const char *param, const char *label)
{
    if (slot == NULL) {
        return;
    }
    memset(slot, 0, sizeof(*slot));
    slot->kind = kind;
    if (param != NULL) {
        recorder_copy_str(slot->param, sizeof(slot->param), param);
    }
    if (label != NULL) {
        recorder_copy_str(slot->label, sizeof(slot->label), label);
    }
}

void recorder_keymap_init_defaults(recorder_slot_binding_t keymap[RECORDER_KEYMAP_SLOT_COUNT])
{
    if (keymap == NULL) {
        return;
    }
    recorder_set_binding(&keymap[RECORDER_SLOT_UP_CLICK], RECORDER_BIND_LOCAL, "muyu", "MUYU");
    recorder_set_binding(&keymap[RECORDER_SLOT_UP_DOUBLE], RECORDER_BIND_WORKFLOW, "book_room",
                         "BOOKING ROOM");
    recorder_set_binding(&keymap[RECORDER_SLOT_UP_LONG], RECORDER_BIND_LOCAL, "unpair", "UNPAIR");
    recorder_set_binding(&keymap[RECORDER_SLOT_DOWN_CLICK], RECORDER_BIND_LOCAL, "toggle_info",
                         "INFO");
    recorder_set_binding(&keymap[RECORDER_SLOT_DOWN_DOUBLE], RECORDER_BIND_WORKFLOW,
                         "today_agenda", "AGENDA");
    recorder_set_binding(&keymap[RECORDER_SLOT_DOWN_LONG], RECORDER_BIND_VOICE, "task",
                         "VOICE TASK");
    recorder_set_binding(&keymap[RECORDER_SLOT_OK_CLICK], RECORDER_BIND_LOCAL, "home", "HOME");
    recorder_set_binding(&keymap[RECORDER_SLOT_OK_DOUBLE], RECORDER_BIND_WORKFLOW, "my_tasks",
                         "MY TASKS");
    recorder_set_binding(&keymap[RECORDER_SLOT_OK_LONG], RECORDER_BIND_VOICE, "meeting",
                         "MEETING REC");
}

void recorder_state_restore_keymap(
    recorder_state_t *state, const recorder_slot_binding_t keymap[RECORDER_KEYMAP_SLOT_COUNT])
{
    if (state == NULL || keymap == NULL) {
        return;
    }
    for (size_t i = 0U; i < RECORDER_KEYMAP_SLOT_COUNT; ++i) {
        if (keymap[i].kind <= RECORDER_BIND_WORKFLOW) {
            state->keymap[i] = keymap[i];
            state->keymap[i].param[RECORDER_KEYMAP_PARAM_MAX - 1U] = '\0';
            state->keymap[i].label[RECORDER_KEYMAP_LABEL_MAX - 1U] = '\0';
        }
    }
}

static recorder_keymap_slot_t recorder_slot_from_key_event(recorder_key_t key,
                                                           recorder_event_type_t ev_type)
{
    size_t base = (key == RECORDER_KEY_UP) ? 0U : (key == RECORDER_KEY_DOWN ? 3U : 6U);
    size_t offset = (ev_type == RECORDER_EVENT_KEY_CLICK)
                        ? 0U
                        : (ev_type == RECORDER_EVENT_KEY_DOUBLE ? 1U : 2U);
    return (recorder_keymap_slot_t)(base + offset);
}

static void recorder_dispatch_slot_binding(recorder_state_t *state,
                                           const recorder_slot_binding_t *binding,
                                           uint64_t now_ms, recorder_action_t *out_action)
{
    if (state == NULL || binding == NULL) {
        return;
    }

    switch (binding->kind) {
    case RECORDER_BIND_LOCAL:
        if (strcmp(binding->param, "muyu") == 0) {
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
        } else if (strcmp(binding->param, "toggle_info") == 0) {
            state->info_expanded = !state->info_expanded;
        } else if (strcmp(binding->param, "home") == 0) {
            state->info_expanded = false;
        } else if (strcmp(binding->param, "unpair") == 0) {
            if (state->mode != RECORDER_MODE_RECORDING && state->mode != RECORDER_MODE_PAUSED) {
                state->unpair_confirm_open = true;
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Confirm unpair?");
            }
        }
        break;

    case RECORDER_BIND_VOICE:
        if (state->mode == RECORDER_MODE_READY && state->ble_secure) {
            recorder_rec_mode_t rec_mode =
                (strcmp(binding->param, "task") == 0) ? RECORDER_REC_MODE_TASK
                                                      : RECORDER_REC_MODE_MEETING;
            state->rec_mode = rec_mode;
            state->session_id = recorder_next_session_id(state->session_id);
            state->current_seq = 0U;
            state->total_frames = 0U;
            state->dropped_frames = 0U;
            state->bookmark_count = 0U;
            state->elapsed_accum_ms = 0U;
            state->elapsed_ms = 0U;
            state->rec_segment_start_ms = now_ms;
            state->mode = RECORDER_MODE_RECORDING;
            recorder_copy_str(state->status_text, sizeof(state->status_text),
                              rec_mode == RECORDER_REC_MODE_TASK ? "Voice Task" : "Recording");
            if (out_action != NULL) {
                out_action->type = RECORDER_ACTION_START_RECORDING;
                out_action->rec_mode = rec_mode;
                out_action->session_id = state->session_id;
                out_action->connection_generation = state->connection_generation;
            }
        }
        break;

    case RECORDER_BIND_WORKFLOW:
        if (state->mode == RECORDER_MODE_READY && state->ble_secure &&
            binding->param[0] != '\0') {
            state->muyu_visible = false;
            state->cheer_visible = false;
            state->weekly_visible = false;
            state->note_visible = true;
            state->note_until_ms = now_ms + 12000ULL;
            state->note_ok = true;
            recorder_copy_str(state->note_title, sizeof(state->note_title),
                              binding->label[0] != '\0' ? binding->label : "WORKFLOW");
            recorder_copy_str(state->note_body, sizeof(state->note_body), "Running...");
            if (out_action != NULL) {
                out_action->type = RECORDER_ACTION_WORKFLOW_TRIGGER;
                out_action->connection_generation = state->connection_generation;
                recorder_copy_str(out_action->workflow_name, sizeof(out_action->workflow_name),
                                  binding->param);
            }
        }
        break;

    case RECORDER_BIND_NONE:
    default:
        break;
    }
}

void recorder_state_init(recorder_state_t *state)
{
    if (state == NULL) {
        return;
    }
    memset(state, 0, sizeof(*state));
    state->mode = RECORDER_MODE_OFFLINE;
    state->screen_until_ms = RECORDER_SCREEN_IDLE_TIMEOUT_MS;
    recorder_refresh_screen(state, 0ULL);
    recorder_copy_str(state->status_text, sizeof(state->status_text), "Waiting for BLE");
    recorder_keymap_init_defaults(state->keymap);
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

    /* Check the original confirmation deadline before a key can refresh it. */
    bool unpair_expired = state->unpair_confirm_open && now_ms >= state->screen_until_ms;
    bool had_session = state->mode == RECORDER_MODE_RECORDING ||
                       state->mode == RECORDER_MODE_PAUSED;
    if (unpair_expired) {
        state->unpair_confirm_open = false;
        recorder_copy_str(state->status_text, sizeof(state->status_text), "Unpair cancelled");
    }
    recorder_expire_overlays(state, now_ms);

    switch (event->type) {
    case RECORDER_EVENT_TICK:
        if (state->mode == RECORDER_MODE_RECORDING) {
            state->elapsed_ms = recorder_compute_elapsed_ms(state, now_ms);
        }
        break;

    case RECORDER_EVENT_BLE_CONNECTED:
        state->ble_connected = true;
        state->ble_secure = false;
        state->voice_enabled = false;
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
        state->ble_secure = false;
        state->voice_enabled = false;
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
            state->voice_enabled = false;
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
        state->voice_enabled = false;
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

    case RECORDER_EVENT_RX_VOICE_SET:
        if (state->ble_connected && state->ble_secure &&
            event->connection_generation == state->connection_generation &&
            event->rx.type == RECORDER_RX_VOICE_SET) {
            state->voice_enabled = event->rx.data.voice_set.enabled;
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
        if (state->voice_enabled && out_action != NULL) {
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
        if (state->voice_enabled && out_action != NULL) {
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
        if (state->voice_enabled && out_action != NULL) {
            out_action->type = RECORDER_ACTION_NOTE_ACK;
        }
        break;
    }

    case RECORDER_EVENT_RX_KEYMAP_SET:
        if (event->connection_generation != state->connection_generation || !state->ble_secure) {
            break;
        }
        if (event->rx.data.keymap_set.reset) {
            recorder_keymap_init_defaults(state->keymap);
        } else if ((size_t)event->rx.data.keymap_set.slot < RECORDER_KEYMAP_SLOT_COUNT) {
            state->keymap[event->rx.data.keymap_set.slot] = event->rx.data.keymap_set.binding;
        } else {
            break;
        }
        if (out_action != NULL) {
            out_action->type = RECORDER_ACTION_KEYMAP_SAVE;
        }
        break;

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
    case RECORDER_EVENT_KEY_LONG:
    case RECORDER_EVENT_KEY_CLICK:
        if (state->unpair_confirm_open && event->type == RECORDER_EVENT_KEY_DOUBLE) {
            break;
        }
        state->screen_until_ms = now_ms + RECORDER_SCREEN_IDLE_TIMEOUT_MS;
        if (state->passkey_visible || unpair_expired) {
            break;
        }
        if (state->unpair_confirm_open) {
            state->unpair_confirm_open = false;
            if (event->type == RECORDER_EVENT_KEY_CLICK && event->key == RECORDER_KEY_OK) {
                state->voice_enabled = false;
                if (out_action != NULL) {
                    out_action->type = RECORDER_ACTION_UNPAIR;
                }
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Unpairing...");
            } else {
                recorder_copy_str(state->status_text, sizeof(state->status_text), "Unpair cancelled");
            }
            break;
        }

        if (had_session) {
            if (event->type != RECORDER_EVENT_KEY_CLICK) {
                break;
            }
            if (event->key == RECORDER_KEY_OK) {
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
                } else {
                    state->rec_segment_start_ms = now_ms;
                    state->mode = RECORDER_MODE_RECORDING;
                    recorder_copy_str(state->status_text, sizeof(state->status_text), "Recording");
                    if (out_action != NULL) {
                        out_action->type = RECORDER_ACTION_RESUME_RECORDING;
                        out_action->session_id = state->session_id;
                        out_action->connection_generation = state->connection_generation;
                    }
                }
            } else if (event->key == RECORDER_KEY_DOWN) {
                if (state->rec_mode == RECORDER_REC_MODE_TASK) {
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
                }
            }
            break;
        }

        if (event->type == RECORDER_EVENT_KEY_CLICK && event->key == RECORDER_KEY_OK &&
            state->mode == RECORDER_MODE_ERROR) {
            state->mode = state->ble_secure ? RECORDER_MODE_READY
                                            : (state->ble_connected ? RECORDER_MODE_PAIRING
                                                                    : RECORDER_MODE_OFFLINE);
            state->info_expanded = false;
            recorder_copy_str(state->status_text, sizeof(state->status_text),
                              state->mode == RECORDER_MODE_READY ? "Ready to record"
                                                                 : "Waiting for BLE");
            break;
        }

        recorder_dispatch_slot_binding(
            state, &state->keymap[recorder_slot_from_key_event(event->key, event->type)],
            now_ms, out_action);
        break;
    }

    /* Surface failures and disconnects even after a long pause. */
    if (had_session && state->mode != RECORDER_MODE_RECORDING &&
        state->mode != RECORDER_MODE_PAUSED) {
        state->screen_until_ms = now_ms + RECORDER_SCREEN_IDLE_TIMEOUT_MS;
    }
    recorder_refresh_screen(state, now_ms);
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
    out_snapshot->screen_brightness_pct = state->screen_brightness_pct;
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
