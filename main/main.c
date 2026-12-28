#include <math.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"

#include "esp_log.h"
#include "esp_timer.h"
#include "nvs.h"
#include "nvs_flash.h"

#include "bsp_audio.h"
#include "bsp_battery.h"
#include "bsp_button.h"
#include "bsp_display.h"
#include "bsp_i2c.h"
#include "bsp_pins.h"
#include "buddy_ble.h"
#include "cheer_audio.h"
#include "recorder_adpcm.h"
#include "recorder_protocol.h"
#include "recorder_ring.h"
#include "recorder_state.h"
#include "recorder_ui.h"

#define RECORDER_CTRL_QUEUE_DEPTH 16U
#define RECORDER_RX_QUEUE_DEPTH 4U
#define RECORDER_APP_STACK_SIZE 8192U
#define RECORDER_CAPTURE_STACK_SIZE 4096U
#define RECORDER_TX_STACK_SIZE 4096U
#define RECORDER_APP_PRIORITY 4U
#define RECORDER_TX_PRIORITY 5U
#define RECORDER_CAPTURE_PRIORITY 6U
#define RECORDER_APP_TICK_MS 100U
#define RECORDER_BATTERY_SAMPLE_MS 10000ULL
#define RECORDER_STATUS_REPORT_MS 1000ULL
#define RECORDER_OVERFLOW_CONSECUTIVE_LIMIT 40U
#define RECORDER_STOP_DRAIN_MS 150U

typedef struct {
    char data[RECORDER_JSON_LINE_MAX + 1U];
    size_t length;
    uint32_t connection_generation;
} recorder_rx_item_t;

static const char *const TAG = "recorder_app";

static QueueHandle_t s_event_queue;
static QueueHandle_t s_rx_queue;
static TaskHandle_t s_app_task_handle;
static TaskHandle_t s_capture_task_handle;
static TaskHandle_t s_tx_task_handle;
static TaskHandle_t s_muyu_audio_task_handle;

#define MUYU_TONE_SAMPLES 2880U /* 180 ms @ 16 kHz */
#define AUDIO_NOTIFY_MUYU_BIT (1UL << 0)
#define AUDIO_NOTIFY_CHEER_BIT (1UL << 1)
#define AUDIO_NOTIFY_WEEKLY_BIT (1UL << 2)
#define AUDIO_NOTIFY_SPK_BIT (1UL << 3)
#define SPK_RING_CAPACITY 32U
#define SPK_PREBUFFER_FRAMES 6U
#define SPK_PREBUFFER_MAX_WAIT_MS 180U
#define SPK_UNDERRUN_WAIT_MS 160U
static int16_t s_muyu_tone[MUYU_TONE_SAMPLES];
static int16_t s_cheer_pcm[RECORDER_AUDIO_FRAME_SAMPLES];
static uint8_t s_spk_ring[SPK_RING_CAPACITY][RECORDER_AUDIO_FRAME_BYTES];
static uint8_t s_spk_frame_tmp[RECORDER_AUDIO_FRAME_BYTES];
static size_t s_spk_head;
static size_t s_spk_tail;
static size_t s_spk_count;
static portMUX_TYPE s_spk_lock = portMUX_INITIALIZER_UNLOCKED;

/* Static audio pipeline buffers (zero heap fragmentation). */
static recorder_ring_t s_audio_ring;
static portMUX_TYPE s_ring_lock = portMUX_INITIALIZER_UNLOCKED;
static int16_t s_capture_pcm[RECORDER_AUDIO_FRAME_SAMPLES];
static uint8_t s_capture_frame[RECORDER_AUDIO_FRAME_BYTES];
static uint8_t s_tx_frame[RECORDER_AUDIO_FRAME_BYTES];
static recorder_adpcm_state_t s_adpcm_state;

static atomic_bool s_audio_ready;
static atomic_bool s_spk_playing;
static atomic_bool s_battery_ready;
static atomic_bool s_capture_active;
static atomic_bool s_capture_first_frame;
static atomic_bool s_capture_resumed_flag;
static atomic_bool s_capture_bookmark_flag;
static atomic_uint s_capture_session_id;
static atomic_uint s_capture_generation;
static atomic_uint s_capture_seq;
static atomic_uint s_capture_total_frames;
static atomic_uint s_capture_audio_level;

static uint64_t recorder_now_ms(void)
{
    return (uint64_t)esp_timer_get_time() / 1000ULL;
}

static void recorder_post_event(const recorder_event_t *event)
{
    if (s_event_queue == NULL || event == NULL) {
        return;
    }
    if (xQueueSend(s_event_queue, event, 0) != pdTRUE) {
        ESP_LOGW(TAG, "Event queue full, dropping event type %d", (int)event->type);
    }
}

static void on_key(bsp_btn_t button, bsp_btn_ev_t ev, void *context)
{
    recorder_event_t event = {0};

    (void)context;
    if (ev == BSP_BTN_CLICK) {
        event.type = RECORDER_EVENT_KEY_CLICK;
    } else if (ev == BSP_BTN_DOUBLE) {
        event.type = RECORDER_EVENT_KEY_DOUBLE;
    } else if (ev == BSP_BTN_LONG) {
        event.type = RECORDER_EVENT_KEY_LONG;
    } else {
        return;
    }

    switch (button) {
    case BSP_BTN_UP:
        event.key = RECORDER_KEY_UP;
        break;
    case BSP_BTN_DOWN:
        event.key = RECORDER_KEY_DOWN;
        break;
    case BSP_BTN_OK:
        event.key = RECORDER_KEY_OK;
        break;
    default:
        return;
    }
    recorder_post_event(&event);
}

static void on_ble_event(const buddy_ble_event_t *ble_event, void *context)
{
    recorder_event_t event = {0};

    (void)context;
    if (ble_event == NULL) {
        return;
    }

    switch (ble_event->type) {
    case BUDDY_BLE_EVENT_CONNECTED:
        event.type = RECORDER_EVENT_BLE_CONNECTED;
        event.connection_generation = ble_event->data.connected.connection_generation;
        recorder_post_event(&event);
        break;

    case BUDDY_BLE_EVENT_DISCONNECTED:
        atomic_store_explicit(&s_capture_active, false, memory_order_release);
        event.type = RECORDER_EVENT_BLE_DISCONNECTED;
        event.status = ble_event->data.disconnected.reason;
        event.connection_generation = ble_event->data.disconnected.connection_generation;
        recorder_post_event(&event);
        break;

    case BUDDY_BLE_EVENT_PASSKEY:
        event.type = RECORDER_EVENT_BLE_PASSKEY;
        event.passkey = ble_event->data.passkey.value;
        event.connection_generation = ble_event->data.passkey.connection_generation;
        recorder_post_event(&event);
        break;

    case BUDDY_BLE_EVENT_ENCRYPTION:
        event.type = RECORDER_EVENT_BLE_ENCRYPTION;
        event.status = ble_event->data.encryption.status;
        event.connection_generation = ble_event->data.encryption.connection_generation;
        event.secure = ble_event->data.encryption.status == 0 &&
                       ble_event->data.encryption.encrypted &&
                       ble_event->data.encryption.authenticated &&
                       ble_event->data.encryption.bonded;
        recorder_post_event(&event);
        break;

    case BUDDY_BLE_EVENT_BOND_DELETE_RESULT:
        event.type = RECORDER_EVENT_BOND_DELETE_RESULT;
        event.status = ble_event->data.bond_delete_result.status;
        event.success = ble_event->data.bond_delete_result.success;
        recorder_post_event(&event);
        break;

    case BUDDY_BLE_EVENT_RX_LINE:
        if (s_rx_queue != NULL && ble_event->data.rx_line.data != NULL &&
            ble_event->data.rx_line.length > 0U &&
            ble_event->data.rx_line.length <= RECORDER_JSON_LINE_MAX) {
            recorder_rx_item_t item = {0};
            memcpy(item.data, ble_event->data.rx_line.data, ble_event->data.rx_line.length);
            item.data[ble_event->data.rx_line.length] = '\0';
            item.length = ble_event->data.rx_line.length;
            item.connection_generation = ble_event->data.rx_line.connection_generation;
            if (xQueueSend(s_rx_queue, &item, 0) != pdTRUE) {
                ESP_LOGW(TAG, "RX queue full, dropping control line");
            }
        }
        break;

    case BUDDY_BLE_EVENT_AUDIO_RX:
        if (ble_event->data.audio_rx.data != NULL &&
            ble_event->data.audio_rx.length == RECORDER_AUDIO_FRAME_BYTES) {
            bool pushed = false;
            taskENTER_CRITICAL(&s_spk_lock);
            if (s_spk_count < SPK_RING_CAPACITY) {
                memcpy(s_spk_ring[s_spk_head], ble_event->data.audio_rx.data,
                       RECORDER_AUDIO_FRAME_BYTES);
                s_spk_head = (s_spk_head + 1U) % SPK_RING_CAPACITY;
                ++s_spk_count;
                pushed = true;
            }
            taskEXIT_CRITICAL(&s_spk_lock);
            if (pushed && s_muyu_audio_task_handle != NULL) {
                (void)xTaskNotify(s_muyu_audio_task_handle, AUDIO_NOTIFY_SPK_BIT, eSetBits);
            }
        }
        break;
    }
}

static void recorder_ring_locked_reset(void)
{
    taskENTER_CRITICAL(&s_ring_lock);
    recorder_ring_reset(&s_audio_ring);
    taskEXIT_CRITICAL(&s_ring_lock);
}

static void recorder_ring_locked_stats(uint8_t *out_fill_pct, uint32_t *out_dropped,
                                       size_t *out_count)
{
    taskENTER_CRITICAL(&s_ring_lock);
    if (out_fill_pct != NULL) {
        *out_fill_pct = recorder_ring_fill_percent(&s_audio_ring);
    }
    if (out_dropped != NULL) {
        *out_dropped = recorder_ring_dropped_count(&s_audio_ring);
    }
    if (out_count != NULL) {
        *out_count = recorder_ring_count(&s_audio_ring);
    }
    taskEXIT_CRITICAL(&s_ring_lock);
}

static void recorder_capture_task(void *context)
{
    uint32_t consecutive_drops = 0U;

    (void)context;
    for (;;) {
        if (!atomic_load_explicit(&s_capture_active, memory_order_acquire)) {
            consecutive_drops = 0U;
            atomic_store_explicit(&s_capture_audio_level, 0U, memory_order_relaxed);
            (void)ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(50));
            continue;
        }

        if (bsp_audio_read(s_capture_pcm, sizeof(s_capture_pcm)) != ESP_OK) {
            recorder_event_t err_event = {.type = RECORDER_EVENT_AUDIO_ERROR};
            atomic_store_explicit(&s_capture_active, false, memory_order_release);
            recorder_post_event(&err_event);
            continue;
        }

        if (!atomic_load_explicit(&s_capture_active, memory_order_acquire)) {
            continue;
        }

        uint8_t level = recorder_pcm_rms_level(s_capture_pcm, RECORDER_AUDIO_FRAME_SAMPLES);
        uint8_t flags = 0U;
        uint16_t seq = (uint16_t)atomic_load_explicit(&s_capture_seq, memory_order_relaxed);
        uint16_t session_id =
            (uint16_t)atomic_load_explicit(&s_capture_session_id, memory_order_relaxed);
        bool pushed;

        atomic_store_explicit(&s_capture_audio_level, level, memory_order_relaxed);

        if (atomic_exchange_explicit(&s_capture_first_frame, false, memory_order_acq_rel)) {
            recorder_adpcm_init(&s_adpcm_state);
            flags |= RECORDER_FRAME_FLAG_FIRST;
        }
        if (atomic_exchange_explicit(&s_capture_resumed_flag, false, memory_order_acq_rel)) {
            flags |= RECORDER_FRAME_FLAG_RESUMED;
        }
        if (atomic_exchange_explicit(&s_capture_bookmark_flag, false, memory_order_acq_rel)) {
            flags |= RECORDER_FRAME_FLAG_BOOKMARK;
        }

        if (!recorder_adpcm_encode_frame(&s_adpcm_state, seq, session_id, flags,
                                         s_capture_pcm, s_capture_frame)) {
            recorder_event_t err_event = {.type = RECORDER_EVENT_AUDIO_ERROR};
            atomic_store_explicit(&s_capture_active, false, memory_order_release);
            recorder_post_event(&err_event);
            continue;
        }

        atomic_store_explicit(&s_capture_seq, (uint16_t)(seq + 1U), memory_order_relaxed);
        (void)atomic_fetch_add_explicit(&s_capture_total_frames, 1U, memory_order_relaxed);

        taskENTER_CRITICAL(&s_ring_lock);
        pushed = recorder_ring_push(&s_audio_ring, s_capture_frame);
        taskEXIT_CRITICAL(&s_ring_lock);

        if (pushed) {
            consecutive_drops = 0U;
            if (s_tx_task_handle != NULL) {
                xTaskNotifyGive(s_tx_task_handle);
            }
        } else {
            ++consecutive_drops;
            if (consecutive_drops >= RECORDER_OVERFLOW_CONSECUTIVE_LIMIT) {
                recorder_event_t ovf_event = {.type = RECORDER_EVENT_OVERFLOW};
                atomic_store_explicit(&s_capture_active, false, memory_order_release);
                recorder_post_event(&ovf_event);
            }
        }
    }
}

static void recorder_tx_task(void *context)
{
    (void)context;
    for (;;) {
        bool have_frame;
        uint32_t generation;
        esp_err_t err;

        taskENTER_CRITICAL(&s_ring_lock);
        have_frame = recorder_ring_peek(&s_audio_ring, s_tx_frame);
        taskEXIT_CRITICAL(&s_ring_lock);

        if (!have_frame) {
            (void)ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(20));
            continue;
        }

        generation = atomic_load_explicit(&s_capture_generation, memory_order_acquire);
        err = buddy_ble_send_audio_for_generation(s_tx_frame, RECORDER_AUDIO_FRAME_BYTES,
                                                  generation);
        if (err == ESP_OK) {
            taskENTER_CRITICAL(&s_ring_lock);
            (void)recorder_ring_discard(&s_audio_ring);
            taskEXIT_CRITICAL(&s_ring_lock);
        } else if (err == ESP_ERR_NO_MEM) {
            vTaskDelay(pdMS_TO_TICKS(5));
        } else {
            /* Link not subscribed or disconnected; avoid spinning. */
            if (!atomic_load_explicit(&s_capture_active, memory_order_acquire)) {
                recorder_ring_locked_reset();
            } else {
                vTaskDelay(pdMS_TO_TICKS(15));
            }
        }
    }
}

static bool recorder_send_control_json(const char *json, size_t len, uint32_t generation)
{
    esp_err_t err = buddy_ble_send_for_generation(json, len, generation);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "Control TX failed: %s", esp_err_to_name(err));
        return false;
    }
    return true;
}

static void muyu_nvs_load(recorder_state_t *state)
{
    nvs_handle_t handle;
    int32_t day_id = 0;
    uint32_t today = 0U;
    uint32_t unsynced = 0U;

    if (nvs_open("muyu", NVS_READONLY, &handle) != ESP_OK) {
        return;
    }
    (void)nvs_get_i32(handle, "day", &day_id);
    (void)nvs_get_u32(handle, "today", &today);
    (void)nvs_get_u32(handle, "delta", &unsynced);
    nvs_close(handle);
    recorder_state_restore_muyu(state, day_id, today, unsynced);
}

static void keymap_nvs_load(recorder_state_t *state)
{
    nvs_handle_t handle;
    recorder_slot_binding_t stored[RECORDER_KEYMAP_SLOT_COUNT];
    size_t blob_len = sizeof(stored);

    if (state == NULL || nvs_open("keymap", NVS_READONLY, &handle) != ESP_OK) {
        return;
    }
    if (nvs_get_blob(handle, "slots_v1", stored, &blob_len) == ESP_OK &&
        blob_len == sizeof(stored)) {
        recorder_state_restore_keymap(state, stored);
    }
    nvs_close(handle);
}

static void keymap_nvs_save(const recorder_state_t *state)
{
    nvs_handle_t handle;

    if (state == NULL || nvs_open("keymap", NVS_READWRITE, &handle) != ESP_OK) {
        return;
    }
    (void)nvs_set_blob(handle, "slots_v1", state->keymap, sizeof(state->keymap));
    (void)nvs_commit(handle);
    nvs_close(handle);
}

static void muyu_nvs_save(const recorder_state_t *state)
{
    nvs_handle_t handle;

    if (state == NULL || nvs_open("muyu", NVS_READWRITE, &handle) != ESP_OK) {
        return;
    }
    (void)nvs_set_i32(handle, "day", state->muyu_day_id);
    (void)nvs_set_u32(handle, "today", state->merit_count);
    (void)nvs_set_u32(handle, "delta", state->muyu_unsynced_delta);
    (void)nvs_commit(handle);
    nvs_close(handle);
}

static void recorder_execute_action(recorder_state_t *state, const recorder_action_t *action)
{
    char json[RECORDER_JSON_LINE_MAX];
    size_t len = 0U;

    if (action == NULL || action->type == RECORDER_ACTION_NONE) {
        return;
    }

    switch (action->type) {
    case RECORDER_ACTION_START_RECORDING:
        if (!atomic_load_explicit(&s_audio_ready, memory_order_acquire)) {
            recorder_event_t err_event = {.type = RECORDER_EVENT_AUDIO_ERROR};
            recorder_post_event(&err_event);
            break;
        }
        recorder_ring_locked_reset();
        atomic_store_explicit(&s_capture_session_id, action->session_id, memory_order_relaxed);
        atomic_store_explicit(&s_capture_generation, action->connection_generation,
                              memory_order_release);
        atomic_store_explicit(&s_capture_seq, 0U, memory_order_relaxed);
        atomic_store_explicit(&s_capture_total_frames, 0U, memory_order_relaxed);
        atomic_store_explicit(&s_capture_first_frame, true, memory_order_release);
        atomic_store_explicit(&s_capture_resumed_flag, false, memory_order_release);
        atomic_store_explicit(&s_capture_bookmark_flag, false, memory_order_release);
        if (recorder_protocol_format_start_mode(json, sizeof(json), &len, action->session_id,
                                                action->rec_mode)) {
            recorder_send_control_json(json, len, action->connection_generation);
        }
        atomic_store_explicit(&s_capture_active, true, memory_order_release);
        if (s_capture_task_handle != NULL) {
            xTaskNotifyGive(s_capture_task_handle);
        }
        break;

    case RECORDER_ACTION_PAUSE_RECORDING:
        atomic_store_explicit(&s_capture_active, false, memory_order_release);
        if (recorder_protocol_format_pause(json, sizeof(json), &len, action->session_id)) {
            recorder_send_control_json(json, len, action->connection_generation);
        }
        break;

    case RECORDER_ACTION_RESUME_RECORDING:
        atomic_store_explicit(&s_capture_resumed_flag, true, memory_order_release);
        if (recorder_protocol_format_resume(json, sizeof(json), &len, action->session_id)) {
            recorder_send_control_json(json, len, action->connection_generation);
        }
        atomic_store_explicit(&s_capture_active, true, memory_order_release);
        if (s_capture_task_handle != NULL) {
            xTaskNotifyGive(s_capture_task_handle);
        }
        break;

    case RECORDER_ACTION_MARK:
        atomic_store_explicit(&s_capture_bookmark_flag, true, memory_order_release);
        if (recorder_protocol_format_mark(json, sizeof(json), &len, action->session_id,
                                          action->seq, action->elapsed_ms)) {
            recorder_send_control_json(json, len, action->connection_generation);
        }
        break;

    case RECORDER_ACTION_STOP_RECORDING: {
        uint64_t deadline = recorder_now_ms() + RECORDER_STOP_DRAIN_MS;
        uint32_t dropped = 0U;
        uint32_t total_frames;

        atomic_store_explicit(&s_capture_active, false, memory_order_release);
        while (recorder_now_ms() < deadline) {
            size_t pending = 0U;
            recorder_ring_locked_stats(NULL, &dropped, &pending);
            if (pending == 0U ||
                !buddy_ble_is_audio_subscribed(action->connection_generation)) {
                break;
            }
            vTaskDelay(pdMS_TO_TICKS(10));
        }
        recorder_ring_locked_stats(NULL, &dropped, NULL);
        total_frames = atomic_load_explicit(&s_capture_total_frames, memory_order_relaxed);
        state->total_frames = total_frames;
        state->dropped_frames = dropped;
        if (recorder_protocol_format_stop(json, sizeof(json), &len, action->session_id,
                                          total_frames, dropped, action->stop_reason)) {
            recorder_send_control_json(json, len, action->connection_generation);
        }
        recorder_ring_locked_reset();
        break;
    }

    case RECORDER_ACTION_ABORT_RECORDING:
        atomic_store_explicit(&s_capture_active, false, memory_order_release);
        recorder_ring_locked_reset();
        break;

    case RECORDER_ACTION_UNPAIR:
        atomic_store_explicit(&s_capture_active, false, memory_order_release);
        recorder_ring_locked_reset();
        if (buddy_ble_delete_bonds() != ESP_OK) {
            recorder_event_t res = {
                .type = RECORDER_EVENT_BOND_DELETE_RESULT,
                .success = false,
            };
            recorder_post_event(&res);
        }
        break;

    case RECORDER_ACTION_MUYU_TAP:
        if (s_muyu_audio_task_handle != NULL) {
            (void)xTaskNotify(s_muyu_audio_task_handle, AUDIO_NOTIFY_MUYU_BIT, eSetBits);
        }
        if (state->ble_secure && action->muyu_delta > 0U &&
            recorder_protocol_format_muyu_tap(json, sizeof(json), &len,
                                              action->muyu_delta, action->muyu_today)) {
            if (recorder_send_control_json(json, len, action->connection_generation)) {
                state->muyu_unsynced_delta = 0U;
            }
        }
        muyu_nvs_save(state);
        break;

    case RECORDER_ACTION_MUYU_SYNC:
        if (state->ble_secure && action->muyu_delta > 0U &&
            recorder_protocol_format_muyu_tap(json, sizeof(json), &len,
                                              action->muyu_delta, action->muyu_today)) {
            if (recorder_send_control_json(json, len, action->connection_generation)) {
                state->muyu_unsynced_delta = 0U;
            }
        }
        muyu_nvs_save(state);
        break;

    case RECORDER_ACTION_MUYU_WEEKLY:
        bsp_display_backlight(100);
        if (s_muyu_audio_task_handle != NULL) {
            (void)xTaskNotify(s_muyu_audio_task_handle, AUDIO_NOTIFY_WEEKLY_BIT, eSetBits);
        }
        break;

    case RECORDER_ACTION_NOTE_ACK:
        bsp_display_backlight(100);
        if (s_muyu_audio_task_handle != NULL) {
            (void)xTaskNotify(s_muyu_audio_task_handle, AUDIO_NOTIFY_MUYU_BIT, eSetBits);
        }
        break;

    case RECORDER_ACTION_WORKFLOW_TRIGGER:
        bsp_display_backlight(100);
        if (state->ble_secure && action->workflow_name[0] != '\0' &&
            recorder_protocol_format_workflow(json, sizeof(json), &len, action->workflow_name)) {
            (void)recorder_send_control_json(json, len, action->connection_generation);
        }
        break;

    case RECORDER_ACTION_KEYMAP_SAVE:
        keymap_nvs_save(state);
        break;

    case RECORDER_ACTION_CHEER:
        bsp_display_backlight(100);
        if (s_muyu_audio_task_handle != NULL) {
            (void)xTaskNotify(s_muyu_audio_task_handle, AUDIO_NOTIFY_CHEER_BIT, eSetBits);
        }
        break;

    case RECORDER_ACTION_NONE:
        break;
    }
}

static void muyu_tone_generate(void)
{
    uint32_t noise_state = 0x4D595955U;

    for (size_t i = 0U; i < MUYU_TONE_SAMPLES; ++i) {
        float t = (float)i / (float)RECORDER_AUDIO_SAMPLE_RATE;
        float envelope = expf(-27.0f * t);
        float body = 0.68f * sinf(6.28318530718f * 720.0f * t) +
                     0.32f * sinf(6.28318530718f * 1170.0f * t) +
                     0.16f * sinf(6.28318530718f * 1890.0f * t);
        float attack = 0.0f;

        if (i < (RECORDER_AUDIO_SAMPLE_RATE / 100U)) {
            noise_state = noise_state * 1664525U + 1013904223U;
            float noise = (float)((int32_t)(noise_state >> 16) - 32768) / 32768.0f;
            attack = noise * 0.24f *
                     (1.0f - (float)i / (float)(RECORDER_AUDIO_SAMPLE_RATE / 100U));
        }

        float sample = envelope * body + attack;
        if (sample > 1.0f) {
            sample = 1.0f;
        }
        if (sample < -1.0f) {
            sample = -1.0f;
        }
        s_muyu_tone[i] = (int16_t)(sample * 11000.0f);
    }
}

static void muyu_audio_task(void *arg)
{
    uint32_t bits = 0;

    (void)arg;
    for (;;) {
        if (xTaskNotifyWait(0U, UINT32_MAX, &bits, portMAX_DELAY) != pdTRUE) {
            continue;
        }
        if (!atomic_load_explicit(&s_audio_ready, memory_order_acquire)) {
            continue;
        }
        if ((bits & AUDIO_NOTIFY_SPK_BIT) != 0U) {
            uint64_t wait_start = recorder_now_ms();
            atomic_store_explicit(&s_spk_playing, true, memory_order_release);
            /* Prebuffer a few frames before starting I2S playback to prevent BLE jitter clicks. */
            while (recorder_now_ms() - wait_start < SPK_PREBUFFER_MAX_WAIT_MS) {
                size_t cur_count;
                taskENTER_CRITICAL(&s_spk_lock);
                cur_count = s_spk_count;
                taskEXIT_CRITICAL(&s_spk_lock);
                if (cur_count >= SPK_PREBUFFER_FRAMES) {
                    break;
                }
                vTaskDelay(pdMS_TO_TICKS(10));
            }

            bsp_audio_set_volume(78U);
            for (;;) {
                bool have_frame = false;
                taskENTER_CRITICAL(&s_spk_lock);
                if (s_spk_count > 0U) {
                    memcpy(s_spk_frame_tmp, s_spk_ring[s_spk_tail], RECORDER_AUDIO_FRAME_BYTES);
                    s_spk_tail = (s_spk_tail + 1U) % SPK_RING_CAPACITY;
                    --s_spk_count;
                    have_frame = true;
                }
                taskEXIT_CRITICAL(&s_spk_lock);

                if (!have_frame) {
                    uint32_t more_bits = 0U;
                    if (xTaskNotifyWait(0U, AUDIO_NOTIFY_SPK_BIT, &more_bits,
                                        pdMS_TO_TICKS(SPK_UNDERRUN_WAIT_MS)) == pdTRUE &&
                        (more_bits & AUDIO_NOTIFY_SPK_BIT) != 0U) {
                        continue;
                    }
                    break;
                }

                {
                    recorder_audio_frame_header_t hdr;
                    if (recorder_adpcm_decode_frame(s_spk_frame_tmp, &hdr, s_cheer_pcm)) {
                        (void)bsp_audio_write(s_cheer_pcm, sizeof(s_cheer_pcm));
                    }
                }
            }
            /* Flush 2 silent frames so I2S DMA stops cleanly without a pop. */
            memset(s_cheer_pcm, 0, sizeof(s_cheer_pcm));
            (void)bsp_audio_write(s_cheer_pcm, sizeof(s_cheer_pcm));
            (void)bsp_audio_write(s_cheer_pcm, sizeof(s_cheer_pcm));
            bsp_audio_set_volume(75U);
            atomic_store_explicit(&s_spk_playing, false, memory_order_release);
        }
        if ((bits & AUDIO_NOTIFY_CHEER_BIT) != 0U) {
            bsp_audio_set_volume(92U);
            for (size_t i = 0U; i < CHEER_AUDIO_FRAME_COUNT; ++i) {
                recorder_audio_frame_header_t hdr;
                if (recorder_adpcm_decode_frame(g_cheer_audio_frames[i], &hdr, s_cheer_pcm)) {
                    (void)bsp_audio_write(s_cheer_pcm, sizeof(s_cheer_pcm));
                }
            }
            bsp_audio_set_volume(75U);
        } else if ((bits & AUDIO_NOTIFY_WEEKLY_BIT) != 0U) {
            for (int i = 0; i < 3; ++i) {
                (void)bsp_audio_write(s_muyu_tone, sizeof(s_muyu_tone));
                vTaskDelay(pdMS_TO_TICKS(110));
            }
        } else if ((bits & AUDIO_NOTIFY_MUYU_BIT) != 0U) {
            (void)bsp_audio_write(s_muyu_tone, sizeof(s_muyu_tone));
        }
    }
}

static uint8_t recorder_battery_mv_to_pct(int mv)
{
    if (mv <= 3300) {
        return 0U;
    }
    if (mv >= 4180) {
        return 100U;
    }
    return (uint8_t)(((mv - 3300) * 100) / (4180 - 3300));
}

static void recorder_sample_battery(recorder_state_t *state)
{
    static bool s_logged_once = false;
    int soc;
    int mv;

    if (!atomic_load_explicit(&s_battery_ready, memory_order_acquire)) {
        recorder_state_update_battery(state, false, 0U, 0U);
        return;
    }
    soc = bsp_battery_soc();
    mv = bsp_battery_mv();
    if (!s_logged_once) {
        ESP_LOGI(TAG, "CW2017 sample: soc=%d%% mv=%dmV", soc, mv);
        s_logged_once = true;
    }
    if (mv < 0 || mv > UINT16_MAX) {
        mv = 0;
    }
    if (soc < 0 || soc > 100) {
        if (mv >= 2500) {
            soc = (int)recorder_battery_mv_to_pct(mv);
        } else {
            recorder_state_update_battery(state, false, 0U, 0U);
            return;
        }
    }
    recorder_state_update_battery(state, true, (uint8_t)soc, (uint16_t)mv);
}

static void recorder_app_task(void *context)
{
    static recorder_state_t state;
    static recorder_ui_snapshot_t snapshot;
    recorder_event_t event;
    recorder_action_t action;
    recorder_rx_item_t rx_item;
    uint64_t last_battery_ms = 0ULL;
    uint64_t last_status_ms = 0ULL;
    bool last_screen_on = true;

    (void)context;
    recorder_state_init(&state);
    muyu_nvs_load(&state);
    keymap_nvs_load(&state);
    recorder_sample_battery(&state);

    for (;;) {
        uint64_t now_ms;
        bool handled = false;
        uint8_t fill_pct = 0U;
        uint32_t dropped = 0U;
        uint8_t level;
        uint16_t seq;
        uint32_t total_frames;
        bool audio_sub;

        if (xQueueReceive(s_event_queue, &event, pdMS_TO_TICKS(RECORDER_APP_TICK_MS)) == pdTRUE) {
            now_ms = recorder_now_ms();
            recorder_state_reduce(&state, &event, now_ms, &action);
            recorder_execute_action(&state, &action);
            handled = true;
        }

        while (xQueueReceive(s_rx_queue, &rx_item, 0) == pdTRUE) {
            recorder_rx_message_t parsed;
            if (recorder_protocol_parse_line(rx_item.data, rx_item.length, &parsed)) {
                memset(&event, 0, sizeof(event));
                event.connection_generation = rx_item.connection_generation;
                event.rx = parsed;
                event.type = parsed.type == RECORDER_RX_REC_ACK
                                 ? RECORDER_EVENT_RX_ACK
                                 : (parsed.type == RECORDER_RX_CHEER
                                        ? RECORDER_EVENT_RX_CHEER
                                        : (parsed.type == RECORDER_RX_MUYU_WEEKLY
                                               ? RECORDER_EVENT_RX_MUYU_WEEKLY
                                               : (parsed.type == RECORDER_RX_NOTE_ACK
                                                      ? RECORDER_EVENT_RX_NOTE_ACK
                                                      : (parsed.type == RECORDER_RX_KEYMAP_SET
                                                             ? RECORDER_EVENT_RX_KEYMAP_SET
                                                             : RECORDER_EVENT_RX_TIME_SYNC))));
                now_ms = recorder_now_ms();
                recorder_state_reduce(&state, &event, now_ms, &action);
                recorder_execute_action(&state, &action);
                handled = true;
            }
        }

        now_ms = recorder_now_ms();
        if (!handled) {
            memset(&event, 0, sizeof(event));
            event.type = RECORDER_EVENT_TICK;
            recorder_state_reduce(&state, &event, now_ms, &action);
        }

        recorder_ring_locked_stats(&fill_pct, &dropped, NULL);
        level = (uint8_t)atomic_load_explicit(&s_capture_audio_level, memory_order_relaxed);
        seq = (uint16_t)atomic_load_explicit(&s_capture_seq, memory_order_relaxed);
        total_frames = atomic_load_explicit(&s_capture_total_frames, memory_order_relaxed);
        audio_sub = state.ble_secure &&
                    buddy_ble_is_audio_subscribed(state.connection_generation);
        recorder_state_update_telemetry(&state, level, fill_pct, seq, total_frames, dropped,
                                        audio_sub);

        if (now_ms - last_battery_ms >= RECORDER_BATTERY_SAMPLE_MS) {
            recorder_sample_battery(&state);
            last_battery_ms = now_ms;
        }

        if (state.ble_secure && now_ms - last_status_ms >= RECORDER_STATUS_REPORT_MS) {
            char json[RECORDER_JSON_LINE_MAX];
            size_t len = 0U;
            const recorder_status_msg_t status_msg = {
                .battery = state.battery_available ? state.battery_percent : 0U,
                .battery_mv = state.battery_available ? state.battery_mv : 0U,
                .buf_pct = state.buf_pct,
                .state = recorder_mode_to_string(state.mode),
                .session_id = state.session_id,
                .elapsed_ms = state.elapsed_ms,
                .dropped = state.dropped_frames,
            };
            if (recorder_protocol_format_status(json, sizeof(json), &len, &status_msg)) {
                recorder_send_control_json(json, len, state.connection_generation);
            }
            last_status_ms = now_ms;
        }

        recorder_state_snapshot(&state, &snapshot);
        {
            bool want_screen_on =
                snapshot.screen_awake || atomic_load_explicit(&s_spk_playing, memory_order_acquire);
            if (want_screen_on != last_screen_on) {
                bsp_display_backlight(want_screen_on ? 100 : 0);
                last_screen_on = want_screen_on;
            }
            if (want_screen_on && bsp_lvgl_lock(200)) {
                recorder_ui_render(&snapshot);
                bsp_lvgl_unlock();
            }
        }
    }
}

static esp_err_t recorder_nvs_init(void)
{
    esp_err_t err = nvs_flash_init();

    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        err = nvs_flash_erase();
        if (err == ESP_OK) {
            err = nvs_flash_init();
        }
    }
    return err;
}

void app_main(void)
{
    const buddy_ble_config_t ble_config = {
        .event_cb = on_ble_event,
        .event_context = NULL,
    };
    esp_err_t err;

    ESP_LOGI(TAG, "AI Passport BLE Voice Recorder starting");
    if (recorder_nvs_init() != ESP_OK) {
        ESP_LOGE(TAG, "NVS initialization failed");
        return;
    }

    err = bsp_i2c_init();
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "I2C initialization failed: %s", esp_err_to_name(err));
    }

    if (bsp_display_init() != ESP_OK || bsp_lvgl_init() == NULL) {
        ESP_LOGE(TAG, "Display/LVGL initialization failed");
        return;
    }
    bsp_display_backlight(100);

    if (bsp_lvgl_lock(1000)) {
        recorder_ui_init();
        bsp_lvgl_unlock();
    }

    atomic_store_explicit(&s_battery_ready, bsp_battery_init() == ESP_OK, memory_order_release);

    err = bsp_audio_init();
    if (err == ESP_OK) {
        err = bsp_audio_set_format(RECORDER_AUDIO_SAMPLE_RATE, 16, RECORDER_AUDIO_CHANNELS);
    }
    if (err == ESP_OK) {
        bsp_audio_set_volume(75U);
        muyu_tone_generate();
        atomic_store_explicit(&s_audio_ready, true, memory_order_release);
        ESP_LOGI(TAG, "ES8311 audio ready at 16kHz/16-bit/mono");
    } else {
        atomic_store_explicit(&s_audio_ready, false, memory_order_release);
        ESP_LOGE(TAG, "Audio initialization failed: %s", esp_err_to_name(err));
    }

    recorder_ring_init(&s_audio_ring);
    recorder_adpcm_init(&s_adpcm_state);

    s_event_queue = xQueueCreate(RECORDER_CTRL_QUEUE_DEPTH, sizeof(recorder_event_t));
    s_rx_queue = xQueueCreate(RECORDER_RX_QUEUE_DEPTH, sizeof(recorder_rx_item_t));
    if (s_event_queue == NULL || s_rx_queue == NULL ||
        xTaskCreate(recorder_capture_task, "rec_cap", RECORDER_CAPTURE_STACK_SIZE, NULL,
                    RECORDER_CAPTURE_PRIORITY, &s_capture_task_handle) != pdPASS ||
        xTaskCreate(recorder_tx_task, "rec_tx", RECORDER_TX_STACK_SIZE, NULL,
                    RECORDER_TX_PRIORITY, &s_tx_task_handle) != pdPASS ||
        xTaskCreate(recorder_app_task, "rec_app", RECORDER_APP_STACK_SIZE, NULL,
                    RECORDER_APP_PRIORITY, &s_app_task_handle) != pdPASS) {
        ESP_LOGE(TAG, "Task/queue creation failed");
        return;
    }

    if (xTaskCreate(muyu_audio_task, "muyu_audio", 2560U, NULL, RECORDER_CAPTURE_PRIORITY,
                    &s_muyu_audio_task_handle) != pdPASS) {
        ESP_LOGW(TAG, "Muyu audio task creation failed");
        s_muyu_audio_task_handle = NULL;
    }

    if (bsp_button_init(on_key, NULL) != ESP_OK) {
        ESP_LOGW(TAG, "Button initialization failed");
    }

    err = buddy_ble_init(&ble_config);
    if (err == ESP_OK) {
        err = buddy_ble_start();
    }
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "BLE initialization failed: %s", esp_err_to_name(err));
    }
}
