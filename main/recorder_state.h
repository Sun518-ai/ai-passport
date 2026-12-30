#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "recorder_protocol.h"

#define RECORDER_STATUS_TEXT_MAX 64U
#define RECORDER_SCREEN_BRIGHT_PCT 60U
#define RECORDER_SCREEN_DIM_PCT 25U
#define RECORDER_SCREEN_RECORDING_PCT 12U
#define RECORDER_SCREEN_DIM_AFTER_MS 10000ULL
#define RECORDER_SCREEN_IDLE_TIMEOUT_MS 15000ULL

typedef enum {
    RECORDER_MODE_OFFLINE = 0,
    RECORDER_MODE_PAIRING,
    RECORDER_MODE_READY,
    RECORDER_MODE_RECORDING,
    RECORDER_MODE_PAUSED,
    RECORDER_MODE_ERROR,
} recorder_mode_t;

typedef enum {
    RECORDER_KEY_UP = 0,
    RECORDER_KEY_DOWN,
    RECORDER_KEY_OK,
} recorder_key_t;

typedef enum {
    RECORDER_EVENT_TICK = 0,
    RECORDER_EVENT_KEY_CLICK,
    RECORDER_EVENT_KEY_DOUBLE,
    RECORDER_EVENT_KEY_LONG,
    RECORDER_EVENT_BLE_CONNECTED,
    RECORDER_EVENT_BLE_DISCONNECTED,
    RECORDER_EVENT_BLE_PASSKEY,
    RECORDER_EVENT_BLE_ENCRYPTION,
    RECORDER_EVENT_BOND_DELETE_RESULT,
    RECORDER_EVENT_RX_ACK,
    RECORDER_EVENT_RX_TIME_SYNC,
    RECORDER_EVENT_RX_CHEER,
    RECORDER_EVENT_RX_MUYU_WEEKLY,
    RECORDER_EVENT_RX_NOTE_ACK,
    RECORDER_EVENT_RX_KEYMAP_SET,
    RECORDER_EVENT_RX_VOICE_SET,
    RECORDER_EVENT_OVERFLOW,
    RECORDER_EVENT_AUDIO_ERROR,
} recorder_event_type_t;

typedef struct {
    recorder_event_type_t type;
    recorder_key_t key;
    uint32_t connection_generation;
    uint32_t passkey;
    bool secure;
    bool success;
    int status;
    recorder_rx_message_t rx;
} recorder_event_t;

typedef enum {
    RECORDER_ACTION_NONE = 0,
    RECORDER_ACTION_START_RECORDING,
    RECORDER_ACTION_PAUSE_RECORDING,
    RECORDER_ACTION_RESUME_RECORDING,
    RECORDER_ACTION_MARK,
    RECORDER_ACTION_STOP_RECORDING,
    RECORDER_ACTION_ABORT_RECORDING,
    RECORDER_ACTION_UNPAIR,
    RECORDER_ACTION_MUYU_TAP,
    RECORDER_ACTION_MUYU_SYNC,
    RECORDER_ACTION_MUYU_WEEKLY,
    RECORDER_ACTION_NOTE_ACK,
    RECORDER_ACTION_WORKFLOW_TRIGGER,
    RECORDER_ACTION_KEYMAP_SAVE,
    RECORDER_ACTION_CHEER,
} recorder_action_type_t;

typedef struct {
    recorder_action_type_t type;
    recorder_rec_mode_t rec_mode;
    uint16_t session_id;
    uint16_t seq;
    uint32_t elapsed_ms;
    uint32_t total_frames;
    uint32_t dropped_frames;
    uint32_t connection_generation;
    uint32_t muyu_delta;
    uint32_t muyu_today;
    recorder_stop_reason_t stop_reason;
    char workflow_name[RECORDER_KEYMAP_PARAM_MAX];
} recorder_action_t;

typedef struct {
    recorder_mode_t mode;
    recorder_rec_mode_t rec_mode;
    bool ble_connected;
    bool ble_secure;
    bool voice_enabled;  /* Playback opt-in for this secure connection only. */
    bool audio_subscribed;
    bool passkey_visible;
    uint32_t passkey;
    bool unpair_confirm_open;
    bool info_expanded;
    uint32_t connection_generation;
    uint16_t session_id;
    uint16_t current_seq;
    uint32_t total_frames;
    uint32_t dropped_frames;
    uint32_t bookmark_count;
    uint64_t rec_segment_start_ms;
    uint32_t elapsed_accum_ms;
    uint32_t elapsed_ms;
    uint8_t audio_level;
    uint8_t buf_pct;
    bool battery_available;
    uint8_t battery_percent;
    uint16_t battery_mv;
    bool time_synced;
    int64_t synced_epoch;
    int32_t synced_tz_offset;
    uint64_t time_sync_mono_ms;
    bool has_ack;
    bool last_ack_ok;
    int32_t muyu_day_id;
    uint32_t merit_count;
    uint32_t muyu_tap_seq;
    uint32_t muyu_unsynced_delta;
    bool muyu_visible;
    uint64_t muyu_until_ms;
    bool cheer_visible;
    uint64_t cheer_until_ms;
    bool weekly_visible;
    uint64_t weekly_until_ms;
    uint32_t weekly_total;
    uint32_t weekly_peak;
    char weekly_peak_day[8];
    bool note_visible;
    uint64_t note_until_ms;
    bool note_ok;
    char note_title[32];
    char note_body[64];
    bool screen_awake;
    uint8_t screen_brightness_pct;
    uint64_t screen_until_ms;
    uint16_t last_ack_session_id;
    uint32_t last_ack_rx_frames;
    char last_ack_file[RECORDER_ACK_FILE_MAX];
    char last_ack_error[RECORDER_ACK_ERROR_MAX];
    char status_text[RECORDER_STATUS_TEXT_MAX];
    recorder_slot_binding_t keymap[RECORDER_KEYMAP_SLOT_COUNT];
} recorder_state_t;

typedef struct {
    recorder_mode_t mode;
    recorder_rec_mode_t rec_mode;
    bool ble_connected;
    bool ble_secure;
    bool audio_subscribed;
    bool passkey_visible;
    uint32_t passkey;
    bool unpair_confirm_open;
    bool info_expanded;
    uint16_t session_id;
    uint32_t total_frames;
    uint32_t dropped_frames;
    uint32_t bookmark_count;
    uint32_t elapsed_ms;
    uint8_t audio_level;
    uint8_t buf_pct;
    bool battery_available;
    uint8_t battery_percent;
    uint16_t battery_mv;
    bool has_ack;
    bool last_ack_ok;
    uint32_t merit_count;
    uint32_t muyu_tap_seq;
    bool muyu_visible;
    bool cheer_visible;
    bool weekly_visible;
    uint32_t weekly_total;
    uint32_t weekly_peak;
    char weekly_peak_day[8];
    bool note_visible;
    bool note_ok;
    bool screen_awake;
    uint8_t screen_brightness_pct;
    char note_title[32];
    char note_body[64];
    char last_ack_file[RECORDER_ACK_FILE_MAX];
    char last_ack_error[RECORDER_ACK_ERROR_MAX];
    char status_text[RECORDER_STATUS_TEXT_MAX];
} recorder_ui_snapshot_t;

const char *recorder_mode_to_string(recorder_mode_t mode);
void recorder_state_init(recorder_state_t *state);
void recorder_keymap_init_defaults(recorder_slot_binding_t keymap[RECORDER_KEYMAP_SLOT_COUNT]);
void recorder_state_restore_keymap(
    recorder_state_t *state, const recorder_slot_binding_t keymap[RECORDER_KEYMAP_SLOT_COUNT]);
void recorder_state_restore_muyu(recorder_state_t *state, int32_t day_id,
                                 uint32_t today_count, uint32_t unsynced_delta);
void recorder_state_update_telemetry(recorder_state_t *state, uint8_t audio_level,
                                     uint8_t buf_pct, uint16_t current_seq,
                                     uint32_t total_frames, uint32_t dropped_frames,
                                     bool audio_subscribed);
void recorder_state_update_battery(recorder_state_t *state, bool available,
                                   uint8_t percent, uint16_t millivolts);
void recorder_state_reduce(recorder_state_t *state, const recorder_event_t *event,
                           uint64_t now_ms, recorder_action_t *out_action);
void recorder_state_snapshot(const recorder_state_t *state,
                             recorder_ui_snapshot_t *out_snapshot);
