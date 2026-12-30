#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "recorder_state.h"

static void assert_brightness(const recorder_state_t *state, uint8_t expected)
{
    recorder_ui_snapshot_t snap;

    recorder_state_snapshot(state, &snap);
    assert(state->screen_brightness_pct == expected);
    assert(state->screen_awake == (expected > 0U));
    assert(snap.screen_brightness_pct == expected);
    assert(snap.screen_awake == state->screen_awake);
}

static void bring_to_ready(recorder_state_t *state, uint32_t gen)
{
    recorder_event_t ev = {0};
    recorder_action_t act = {0};

    ev.type = RECORDER_EVENT_BLE_CONNECTED;
    ev.connection_generation = gen;
    recorder_state_reduce(state, &ev, 1000ULL, &act);
    assert(state->mode == RECORDER_MODE_PAIRING);

    ev.type = RECORDER_EVENT_BLE_PASSKEY;
    ev.passkey = 123456U;
    recorder_state_reduce(state, &ev, 1050ULL, &act);
    assert(state->passkey_visible);
    assert(state->passkey == 123456U);

    /* Buttons must be ignored while passkey is visible. */
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(state, &ev, 1100ULL, &act);
    assert(act.type == RECORDER_ACTION_NONE);

    ev.type = RECORDER_EVENT_BLE_ENCRYPTION;
    ev.connection_generation = gen;
    ev.secure = true;
    recorder_state_reduce(state, &ev, 1200ULL, &act);
    assert(state->mode == RECORDER_MODE_READY);
    assert(state->ble_secure);
    assert(!state->passkey_visible);
}

static void test_recording_lifecycle(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;

    recorder_state_init(&state);
    assert(state.mode == RECORDER_MODE_OFFLINE);
    assert(strcmp(recorder_mode_to_string(state.mode), "offline") == 0);

    bring_to_ready(&state, 1U);

    /* Long-press OK starts recording session #1. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_LONG;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(&state, &ev, 2000ULL, &act);
    assert(state.mode == RECORDER_MODE_RECORDING);
    assert(act.type == RECORDER_ACTION_START_RECORDING);
    assert(act.session_id == 1U);

    /* Tick advances elapsed_ms. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 3500ULL, &act);
    assert(state.elapsed_ms == 1500U);

    /* DOWN adds bookmark. */
    recorder_state_update_telemetry(&state, 55U, 10U, 60U, 60U, 0U, true);
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_DOWN;
    recorder_state_reduce(&state, &ev, 4000ULL, &act);
    assert(act.type == RECORDER_ACTION_MARK);
    assert(act.session_id == 1U);
    assert(act.seq == 60U);
    assert(act.elapsed_ms == 2000U);
    assert(state.bookmark_count == 1U);

    /* UP pauses recording and freezes elapsed_ms. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 5000ULL, &act);
    assert(state.mode == RECORDER_MODE_PAUSED);
    assert(act.type == RECORDER_ACTION_PAUSE_RECORDING);
    assert(state.elapsed_ms == 3000U);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 9000ULL, &act);
    assert(state.elapsed_ms == 3000U);

    /* UP resumes recording. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 10000ULL, &act);
    assert(state.mode == RECORDER_MODE_RECORDING);
    assert(act.type == RECORDER_ACTION_RESUME_RECORDING);

    /* OK stops recording with reason=user. */
    recorder_state_update_telemetry(&state, 40U, 5U, 160U, 160U, 2U, true);
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(&state, &ev, 11000ULL, &act);
    assert(state.mode == RECORDER_MODE_READY);
    assert(act.type == RECORDER_ACTION_STOP_RECORDING);
    assert(act.stop_reason == RECORDER_STOP_USER);
    assert(act.elapsed_ms == 4000U);
    assert(act.total_frames == 160U);
    assert(act.dropped_frames == 2U);
}

static void test_disconnect_overflow_and_unpair(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;
    recorder_ui_snapshot_t snap;

    recorder_state_init(&state);
    bring_to_ready(&state, 2U);

    /* Start recording (long-press OK), then overflow. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_LONG;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(&state, &ev, 2000ULL, &act);
    assert(state.mode == RECORDER_MODE_RECORDING);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_OVERFLOW;
    recorder_state_reduce(&state, &ev, 2500ULL, &act);
    assert(state.mode == RECORDER_MODE_ERROR);
    assert(act.type == RECORDER_ACTION_STOP_RECORDING);
    assert(act.stop_reason == RECORDER_STOP_OVERFLOW);

    /* OK clears error back to READY. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(&state, &ev, 3000ULL, &act);
    assert(state.mode == RECORDER_MODE_READY);

    /* Start again (long-press OK), then disconnect -> aborts recording fail-closed. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_LONG;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(&state, &ev, 3100ULL, &act);
    assert(state.mode == RECORDER_MODE_RECORDING);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_BLE_DISCONNECTED;
    ev.connection_generation = 3U;
    recorder_state_reduce(&state, &ev, 3200ULL, &act);
    assert(state.mode == RECORDER_MODE_OFFLINE);
    assert(act.type == RECORDER_ACTION_ABORT_RECORDING);
    assert(act.stop_reason == RECORDER_STOP_DISCONNECT);

    /* UP long press opens unpair confirmation; OK confirms. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_LONG;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 4000ULL, &act);
    assert(state.unpair_confirm_open);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_OK;
    recorder_state_reduce(&state, &ev, 4100ULL, &act);
    assert(!state.unpair_confirm_open);
    assert(act.type == RECORDER_ACTION_UNPAIR);

    recorder_state_snapshot(&state, &snap);
    assert(snap.mode == RECORDER_MODE_OFFLINE);
}

static void test_rx_ack_generation_gating(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;

    recorder_state_init(&state);
    bring_to_ready(&state, 5U);

    /* Stale generation ACK must be ignored. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_RX_ACK;
    ev.connection_generation = 4U;
    ev.rx.type = RECORDER_RX_REC_ACK;
    ev.rx.data.rec_ack.session_id = 1U;
    ev.rx.data.rec_ack.ok = true;
    strcpy(ev.rx.data.rec_ack.file, "stale.wav");
    recorder_state_reduce(&state, &ev, 5000ULL, &act);
    assert(!state.has_ack);

    /* Matching generation ACK updates state. */
    ev.connection_generation = 5U;
    strcpy(ev.rx.data.rec_ack.file, "20261222_161000.wav");
    recorder_state_reduce(&state, &ev, 5100ULL, &act);
    assert(state.has_ack);
    assert(state.last_ack_ok);
    assert(strcmp(state.last_ack_file, "20261222_161000.wav") == 0);
}

static void test_muyu_up_key_trigger_and_timeout(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;

    recorder_state_init(&state);

    /* Pressing UP while offline/idle triggers wooden-fish merit +1 */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 1000ULL, &act);
    assert(act.type == RECORDER_ACTION_MUYU_TAP);
    assert(state.merit_count == 1U);
    assert(state.muyu_visible);

    recorder_state_reduce(&state, &ev, 1500ULL, &act);
    assert(act.type == RECORDER_ACTION_MUYU_TAP);
    assert(state.merit_count == 2U);

    /* Still visible before timeout, hides after 2500ms */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 3900ULL, &act);
    assert(state.muyu_visible);
    recorder_state_reduce(&state, &ev, 4000ULL, &act);
    assert(!state.muyu_visible);
}

static void set_voice(recorder_state_t *state, uint32_t generation, bool enabled, uint64_t now_ms)
{
    recorder_event_t ev = {
        .type = RECORDER_EVENT_RX_VOICE_SET,
        .connection_generation = generation,
    };
    recorder_action_t act;
    const char *json = enabled ? "{\"cmd\":\"voice/set\",\"enabled\":true}"
                               : "{\"cmd\":\"voice/set\",\"enabled\":false}";

    assert(recorder_protocol_parse_line(json, strlen(json), &ev.rx));
    recorder_state_reduce(state, &ev, now_ms, &act);
    assert(act.type == RECORDER_ACTION_NONE);
}

static void test_voice_requires_current_secure_connection(void)
{
    recorder_state_t state;
    recorder_event_t ev = {.type = RECORDER_EVENT_BLE_CONNECTED, .connection_generation = 4U};
    recorder_action_t act;

    recorder_state_init(&state);
    assert(!state.voice_enabled);
    set_voice(&state, 0U, true, 100ULL);
    assert(!state.voice_enabled);
    recorder_state_reduce(&state, &ev, 200ULL, &act);
    set_voice(&state, 4U, true, 300ULL);
    assert(!state.voice_enabled);

    ev.type = RECORDER_EVENT_BLE_ENCRYPTION;
    ev.secure = true;
    recorder_state_reduce(&state, &ev, 400ULL, &act);
    assert(!state.voice_enabled);
    set_voice(&state, 3U, true, 500ULL);
    assert(!state.voice_enabled);
    set_voice(&state, 4U, true, 16000ULL);
    assert(state.voice_enabled);
    assert_brightness(&state, 0U);
    set_voice(&state, 3U, false, 16100ULL);
    assert(state.voice_enabled);
    ev.secure = false;
    recorder_state_reduce(&state, &ev, 16200ULL, &act);
    assert(!state.voice_enabled);
    ev.secure = true;
    recorder_state_reduce(&state, &ev, 16300ULL, &act);
    assert(!state.voice_enabled);
    set_voice(&state, 4U, true, 16400ULL);
    assert(state.voice_enabled);

    ev.type = RECORDER_EVENT_BLE_CONNECTED;
    ev.connection_generation = 5U;
    recorder_state_reduce(&state, &ev, 16500ULL, &act);
    assert(!state.voice_enabled);
    ev.type = RECORDER_EVENT_BLE_ENCRYPTION;
    recorder_state_reduce(&state, &ev, 16600ULL, &act);
    set_voice(&state, 4U, true, 16700ULL);
    assert(!state.voice_enabled);
    set_voice(&state, 5U, true, 16800ULL);
    assert(state.voice_enabled);
    ev.type = RECORDER_EVENT_BLE_DISCONNECTED;
    ev.connection_generation = 6U;
    recorder_state_reduce(&state, &ev, 16900ULL, &act);
    assert(!state.voice_enabled);
}

static void test_cheer_trigger_and_5s_restore(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;

    recorder_state_init(&state);
    bring_to_ready(&state, 7U);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_RX_CHEER;
    ev.connection_generation = 7U;
    ev.rx.type = RECORDER_RX_CHEER;
    ev.rx.data.cheer.duration_ms = 5000U;
    recorder_state_reduce(&state, &ev, 2000ULL, &act);
    assert(act.type == RECORDER_ACTION_NONE);
    assert(state.cheer_visible);
    set_voice(&state, 7U, true, 9000ULL);
    recorder_state_reduce(&state, &ev, 10000ULL, &act);
    assert(act.type == RECORDER_ACTION_CHEER);
    assert(state.cheer_visible);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 14900ULL, &act);
    assert(state.cheer_visible);
    recorder_state_reduce(&state, &ev, 15000ULL, &act);
    assert(!state.cheer_visible);
}

static void test_down_key_toggles_view_and_weekly_muyu_overlay(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;
    recorder_rx_message_t parsed;
    const char *line =
        "{\"cmd\":\"muyu/weekly\",\"total\":128,\"peak_day\":\"WED\",\"peak\":42,\"duration_ms\":8000}";

    recorder_state_init(&state);
    bring_to_ready(&state, 9U);

    /* DOWN click in READY toggles badge/info view */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_DOWN;
    recorder_state_reduce(&state, &ev, 20000ULL, &act);
    assert(act.type == RECORDER_ACTION_NONE);
    assert(state.info_expanded);

    /* DOWN long press in READY starts VOICE TASK recording; DOWN click stops it */
    ev.type = RECORDER_EVENT_KEY_LONG;
    ev.key = RECORDER_KEY_DOWN;
    recorder_state_reduce(&state, &ev, 21000ULL, &act);
    assert(act.type == RECORDER_ACTION_START_RECORDING);
    assert(act.rec_mode == RECORDER_REC_MODE_TASK);
    assert(state.mode == RECORDER_MODE_RECORDING);

    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_DOWN;
    recorder_state_reduce(&state, &ev, 24000ULL, &act);
    assert(act.type == RECORDER_ACTION_STOP_RECORDING);
    assert(state.mode == RECORDER_MODE_READY);

    /* Weekly muyu push triggers overlay + audio action and hides after 8s */
    assert(recorder_protocol_parse_line(line, strlen(line), &parsed));
    assert(parsed.type == RECORDER_RX_MUYU_WEEKLY);
    assert(parsed.data.muyu_weekly.total == 128U);
    assert(parsed.data.muyu_weekly.peak == 42U);
    assert(strcmp(parsed.data.muyu_weekly.peak_day, "WED") == 0);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_RX_MUYU_WEEKLY;
    ev.connection_generation = 9U;
    ev.rx = parsed;
    recorder_state_reduce(&state, &ev, 25000ULL, &act);
    assert(act.type == RECORDER_ACTION_NONE);
    assert(state.weekly_visible);
    set_voice(&state, 9U, true, 26000ULL);
    recorder_state_reduce(&state, &ev, 30000ULL, &act);
    assert(act.type == RECORDER_ACTION_MUYU_WEEKLY);
    assert(state.weekly_visible);
    assert(state.weekly_total == 128U);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 37900ULL, &act);
    assert(state.weekly_visible);
    recorder_state_reduce(&state, &ev, 38000ULL, &act);
    assert(!state.weekly_visible);
}

static void test_muyu_daily_rollover_and_sync(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;
    char json[RECORDER_JSON_LINE_MAX];
    size_t len = 0U;

    recorder_state_init(&state);
    /* Offline taps accumulate unsynced delta */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 1000ULL, &act);
    recorder_state_reduce(&state, &ev, 1200ULL, &act);
    assert(state.merit_count == 2U);
    assert(state.muyu_unsynced_delta == 2U);

    /* Connect and receive time/sync -> emits MUYU_SYNC for offline taps */
    bring_to_ready(&state, 11U);
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_RX_TIME_SYNC;
    ev.connection_generation = 11U;
    ev.rx.type = RECORDER_RX_TIME_SYNC;
    ev.rx.data.time_sync.epoch = 1798214400LL; /* Day D */
    ev.rx.data.time_sync.tz_offset = 28800;
    recorder_state_reduce(&state, &ev, 2000ULL, &act);
    assert(act.type == RECORDER_ACTION_MUYU_SYNC);
    assert(act.muyu_delta == 2U);
    assert(act.muyu_today == 2U);
    assert(recorder_protocol_format_muyu_tap(json, sizeof(json), &len,
                                             act.muyu_delta, act.muyu_today));
    assert(strstr(json, "\"cmd\":\"muyu/tap\"") != NULL);
    assert(strstr(json, "\"delta\":2") != NULL);
    assert(strstr(json, "\"today\":2") != NULL);

    /* Simulate next day time/sync -> today's merit_count resets to 0 */
    state.muyu_unsynced_delta = 0U;
    ev.rx.data.time_sync.epoch = 1798214400LL + 86400LL; /* Day D+1 */
    recorder_state_reduce(&state, &ev, 3000ULL, &act);
    assert(state.merit_count == 0U);
    assert(act.type == RECORDER_ACTION_NONE);

    /* Tap on new day starts at 1 */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 4000ULL, &act);
    assert(state.merit_count == 1U);
    assert(state.muyu_tap_seq == 3U);
    assert(act.type == RECORDER_ACTION_MUYU_TAP);
    assert(act.muyu_today == 1U);
}

static void test_screen_auto_sleep_and_wake(void)
{
    recorder_state_t state;
    recorder_event_t ev = {.type = RECORDER_EVENT_TICK};
    recorder_action_t act;

    recorder_state_init(&state);
    assert_brightness(&state, 60U);
    recorder_state_reduce(&state, &ev, 9999ULL, &act);
    assert_brightness(&state, 60U);
    recorder_state_reduce(&state, &ev, 10000ULL, &act);
    assert_brightness(&state, 25U);
    recorder_state_reduce(&state, &ev, 14999ULL, &act);
    assert_brightness(&state, 25U);
    recorder_state_reduce(&state, &ev, 15000ULL, &act);
    assert_brightness(&state, 0U);

    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 20000ULL, &act);
    assert(act.type == RECORDER_ACTION_MUYU_TAP);
    assert_brightness(&state, 60U);

    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 30000ULL, &act);
    assert_brightness(&state, 25U);
    recorder_state_reduce(&state, &ev, 35000ULL, &act);
    assert_brightness(&state, 0U);
}

static void test_recording_indicator_and_pause_sleep(void)
{
    recorder_state_t state;
    recorder_action_t act;
    recorder_event_t ev = {.type = RECORDER_EVENT_KEY_LONG, .key = RECORDER_KEY_OK};

    recorder_state_init(&state);
    bring_to_ready(&state, 40U);
    recorder_state_reduce(&state, &ev, 20000ULL, &act);
    assert(act.type == RECORDER_ACTION_START_RECORDING);
    assert_brightness(&state, 60U);
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 30000ULL, &act);
    assert_brightness(&state, 25U);
    recorder_state_reduce(&state, &ev, 35000ULL, &act);
    assert_brightness(&state, 12U);
    assert(state.elapsed_ms == 15000U);

    ev.type = RECORDER_EVENT_KEY_CLICK;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 36000ULL, &act);
    assert(act.type == RECORDER_ACTION_PAUSE_RECORDING);
    assert_brightness(&state, 60U);
    ev.type = RECORDER_EVENT_TICK;
    recorder_state_reduce(&state, &ev, 51000ULL, &act);
    assert_brightness(&state, 0U);
    assert(state.elapsed_ms == 16000U);

    ev.type = RECORDER_EVENT_KEY_CLICK;
    recorder_state_reduce(&state, &ev, 52000ULL, &act);
    assert(act.type == RECORDER_ACTION_RESUME_RECORDING);
    assert_brightness(&state, 60U);
    ev.type = RECORDER_EVENT_AUDIO_ERROR;
    recorder_state_reduce(&state, &ev, 70000ULL, &act);
    assert(act.type == RECORDER_ACTION_STOP_RECORDING);
    assert_brightness(&state, 60U);
}

static void test_unpair_deadline(void)
{
    recorder_state_t state;
    recorder_action_t act;
    const recorder_event_t open = {.type = RECORDER_EVENT_KEY_LONG, .key = RECORDER_KEY_UP};
    const recorder_event_t tick = {.type = RECORDER_EVENT_TICK};
    recorder_event_t ok = {.type = RECORDER_EVENT_KEY_DOUBLE, .key = RECORDER_KEY_OK};

    recorder_state_init(&state);
    bring_to_ready(&state, 41U);
    recorder_state_reduce(&state, &open, 20000ULL, &act);
    assert(state.unpair_confirm_open);
    recorder_state_reduce(&state, &ok, 34999ULL, &act);
    assert(act.type == RECORDER_ACTION_NONE);
    assert_brightness(&state, 60U);
    recorder_state_reduce(&state, &tick, 35000ULL, &act);
    assert(!state.unpair_confirm_open);
    assert(act.type == RECORDER_ACTION_NONE);
    assert_brightness(&state, 0U);

    /* A late OK must be rejected even when no timer tick ran first. */
    recorder_state_reduce(&state, &open, 40000ULL, &act);
    ok.type = RECORDER_EVENT_KEY_CLICK;
    recorder_state_reduce(&state, &ok, 55000ULL, &act);
    assert(!state.unpair_confirm_open);
    assert(act.type == RECORDER_ACTION_NONE);
    assert_brightness(&state, 60U);

    /* Long OK must not trigger the normal recording shortcut behind a prompt. */
    recorder_state_reduce(&state, &open, 60000ULL, &act);
    ok.type = RECORDER_EVENT_KEY_LONG;
    recorder_state_reduce(&state, &ok, 61000ULL, &act);
    assert(!state.unpair_confirm_open);
    assert(act.type == RECORDER_ACTION_NONE);
    assert(state.mode == RECORDER_MODE_READY);
}

static void test_pairing_and_timed_overlay_wake(void)
{
    recorder_state_t state;
    recorder_action_t act;
    recorder_event_t ev = {.type = RECORDER_EVENT_BLE_CONNECTED, .connection_generation = 42U};

    recorder_state_init(&state);
    recorder_state_reduce(&state, &ev, 20000ULL, &act);
    assert_brightness(&state, 0U);
    ev.type = RECORDER_EVENT_BLE_PASSKEY;
    ev.passkey = 123456U;
    recorder_state_reduce(&state, &ev, 21000ULL, &act);
    assert_brightness(&state, 60U);
    ev.type = RECORDER_EVENT_BLE_ENCRYPTION;
    ev.secure = true;
    recorder_state_reduce(&state, &ev, 22000ULL, &act);
    assert_brightness(&state, 0U);

    ev.type = RECORDER_EVENT_RX_NOTE_ACK;
    ev.rx.type = RECORDER_RX_NOTE_ACK;
    ev.rx.data.note_ack.duration_ms = 5000U;
    recorder_state_reduce(&state, &ev, 23000ULL, &act);
    assert(state.note_visible && act.type == RECORDER_ACTION_NONE);
    assert_brightness(&state, 60U);
    set_voice(&state, 42U, true, 24000ULL);
    recorder_state_reduce(&state, &ev, 25000ULL, &act);
    assert(state.note_visible && act.type == RECORDER_ACTION_NOTE_ACK);
    set_voice(&state, 42U, false, 26000ULL);
    assert(!state.voice_enabled && state.note_visible);
    recorder_state_reduce(&state, &ev, 27000ULL, &act);
    assert(state.note_visible && act.type == RECORDER_ACTION_NONE);
    ev.type = RECORDER_EVENT_RX_TIME_SYNC;
    ev.rx.type = RECORDER_RX_TIME_SYNC;
    recorder_state_reduce(&state, &ev, 32000ULL, &act);
    assert(!state.note_visible);
    assert_brightness(&state, 0U);
}

static void test_up_double_click_triggers_book_room_workflow(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;
    char json[RECORDER_JSON_LINE_MAX];
    size_t len = 0U;

    recorder_state_init(&state);
    bring_to_ready(&state, 15U);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_DOUBLE;
    ev.key = RECORDER_KEY_UP;
    recorder_state_reduce(&state, &ev, 30000ULL, &act);
    assert(act.type == RECORDER_ACTION_WORKFLOW_TRIGGER);
    assert(strcmp(act.workflow_name, "book_room") == 0);
    assert(act.connection_generation == 15U);
    assert(state.note_visible);
    assert(state.screen_awake);
    assert(recorder_protocol_format_workflow(json, sizeof(json), &len, act.workflow_name));
    assert(strstr(json, "\"cmd\":\"workflow/trigger\"") != NULL);
    assert(strstr(json, "\"name\":\"book_room\"") != NULL);
}

static void test_declarative_keymap_remap_and_reset(void)
{
    recorder_state_t state;
    recorder_event_t ev;
    recorder_action_t act;

    recorder_state_init(&state);
    bring_to_ready(&state, 20U);

    /* Stale generation keymap update must be ignored. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_RX_KEYMAP_SET;
    ev.connection_generation = 19U;
    ev.rx.type = RECORDER_RX_KEYMAP_SET;
    ev.rx.data.keymap_set.slot = RECORDER_SLOT_DOWN_DOUBLE;
    ev.rx.data.keymap_set.binding.kind = RECORDER_BIND_WORKFLOW;
    strcpy(ev.rx.data.keymap_set.binding.param, "daily_brief");
    strcpy(ev.rx.data.keymap_set.binding.label, "BRIEF");
    recorder_state_reduce(&state, &ev, 31000ULL, &act);
    assert(act.type == RECORDER_ACTION_NONE);

    /* Matching generation remaps DOWN double click to daily_brief and requests NVS save. */
    ev.connection_generation = 20U;
    recorder_state_reduce(&state, &ev, 31100ULL, &act);
    assert(act.type == RECORDER_ACTION_KEYMAP_SAVE);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_DOUBLE;
    ev.key = RECORDER_KEY_DOWN;
    recorder_state_reduce(&state, &ev, 31200ULL, &act);
    assert(act.type == RECORDER_ACTION_WORKFLOW_TRIGGER);
    assert(strcmp(act.workflow_name, "daily_brief") == 0);
    assert(strcmp(state.note_title, "BRIEF") == 0);

    /* Reset restores default down_double -> today_agenda. */
    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_RX_KEYMAP_SET;
    ev.connection_generation = 20U;
    ev.rx.type = RECORDER_RX_KEYMAP_SET;
    ev.rx.data.keymap_set.reset = true;
    recorder_state_reduce(&state, &ev, 31300ULL, &act);
    assert(act.type == RECORDER_ACTION_KEYMAP_SAVE);

    memset(&ev, 0, sizeof(ev));
    ev.type = RECORDER_EVENT_KEY_DOUBLE;
    ev.key = RECORDER_KEY_DOWN;
    recorder_state_reduce(&state, &ev, 31400ULL, &act);
    assert(act.type == RECORDER_ACTION_WORKFLOW_TRIGGER);
    assert(strcmp(act.workflow_name, "today_agenda") == 0);
}

int main(void)
{
    test_recording_lifecycle();
    test_disconnect_overflow_and_unpair();
    test_rx_ack_generation_gating();
    test_muyu_up_key_trigger_and_timeout();
    test_voice_requires_current_secure_connection();
    test_cheer_trigger_and_5s_restore();
    test_down_key_toggles_view_and_weekly_muyu_overlay();
    test_muyu_daily_rollover_and_sync();
    test_screen_auto_sleep_and_wake();
    test_recording_indicator_and_pause_sleep();
    test_unpair_deadline();
    test_pairing_and_timed_overlay_wake();
    test_up_double_click_triggers_book_room_workflow();
    test_declarative_keymap_remap_and_reset();
    printf("test_recorder_state: PASS\n");
    return 0;
}
