#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define RECORDER_JSON_LINE_MAX 256U
#define RECORDER_ACK_FILE_MAX 64U
#define RECORDER_ACK_ERROR_MAX 64U
#define RECORDER_KEYMAP_SLOT_COUNT 9U
#define RECORDER_KEYMAP_PARAM_MAX 32U
#define RECORDER_KEYMAP_LABEL_MAX 24U

typedef enum {
    RECORDER_SLOT_UP_CLICK = 0,
    RECORDER_SLOT_UP_DOUBLE,
    RECORDER_SLOT_UP_LONG,
    RECORDER_SLOT_DOWN_CLICK,
    RECORDER_SLOT_DOWN_DOUBLE,
    RECORDER_SLOT_DOWN_LONG,
    RECORDER_SLOT_OK_CLICK,
    RECORDER_SLOT_OK_DOUBLE,
    RECORDER_SLOT_OK_LONG,
} recorder_keymap_slot_t;

typedef enum {
    RECORDER_BIND_NONE = 0,
    RECORDER_BIND_LOCAL,
    RECORDER_BIND_VOICE,
    RECORDER_BIND_WORKFLOW,
} recorder_bind_kind_t;

typedef struct {
    recorder_bind_kind_t kind;
    char param[RECORDER_KEYMAP_PARAM_MAX];
    char label[RECORDER_KEYMAP_LABEL_MAX];
} recorder_slot_binding_t;

typedef enum {
    RECORDER_STOP_USER = 0,
    RECORDER_STOP_OVERFLOW,
    RECORDER_STOP_DISCONNECT,
    RECORDER_STOP_ERROR,
} recorder_stop_reason_t;

typedef enum {
    RECORDER_REC_MODE_MEETING = 0,
    RECORDER_REC_MODE_TASK,
} recorder_rec_mode_t;

typedef enum {
    RECORDER_RX_NONE = 0,
    RECORDER_RX_REC_ACK,
    RECORDER_RX_TIME_SYNC,
    RECORDER_RX_CHEER,
    RECORDER_RX_MUYU_WEEKLY,
    RECORDER_RX_NOTE_ACK,
    RECORDER_RX_KEYMAP_SET,
    RECORDER_RX_VOICE_SET,
} recorder_rx_cmd_t;

typedef struct {
    bool battery_available;
    uint8_t battery;
    uint16_t battery_mv;
    uint8_t buf_pct;
    const char *state;
    uint16_t session_id;
    uint32_t elapsed_ms;
    uint32_t dropped;
    bool voice_enabled;
} recorder_status_msg_t;

typedef struct {
    recorder_rx_cmd_t type;
    union {
        struct {
            uint16_t session_id;
            bool ok;
            uint32_t rx_frames;
            char file[RECORDER_ACK_FILE_MAX];
            char error[RECORDER_ACK_ERROR_MAX];
        } rec_ack;
        struct {
            int64_t epoch;
            int32_t tz_offset;
        } time_sync;
        struct {
            uint32_t duration_ms;
        } cheer;
        struct {
            uint32_t total;
            uint32_t peak;
            uint32_t duration_ms;
            char peak_day[8];
        } muyu_weekly;
        struct {
            bool ok;
            uint32_t duration_ms;
            char title[32];
            char body[64];
        } note_ack;
        struct {
            bool reset;
            recorder_keymap_slot_t slot;
            recorder_slot_binding_t binding;
        } keymap_set;
        struct {
            bool enabled;
        } voice_set;
    } data;
} recorder_rx_message_t;

const char *recorder_stop_reason_to_string(recorder_stop_reason_t reason);

bool recorder_protocol_format_start(char *out, size_t out_size, size_t *out_len,
                                    uint16_t session_id);
bool recorder_protocol_format_start_mode(char *out, size_t out_size, size_t *out_len,
                                         uint16_t session_id, recorder_rec_mode_t mode);
bool recorder_protocol_format_pause(char *out, size_t out_size, size_t *out_len,
                                    uint16_t session_id);
bool recorder_protocol_format_resume(char *out, size_t out_size, size_t *out_len,
                                     uint16_t session_id);
bool recorder_protocol_format_mark(char *out, size_t out_size, size_t *out_len,
                                   uint16_t session_id, uint16_t seq,
                                   uint32_t elapsed_ms);
bool recorder_protocol_format_stop(char *out, size_t out_size, size_t *out_len,
                                   uint16_t session_id, uint32_t total_frames,
                                   uint32_t dropped_frames,
                                   recorder_stop_reason_t reason);
bool recorder_protocol_format_status(char *out, size_t out_size, size_t *out_len,
                                     const recorder_status_msg_t *status);
bool recorder_protocol_format_muyu_tap(char *out, size_t out_size, size_t *out_len,
                                       uint32_t delta, uint32_t today_count);
bool recorder_protocol_format_workflow(char *out, size_t out_size, size_t *out_len,
                                       const char *name);

bool recorder_protocol_parse_line(const char *line, size_t length,
                                  recorder_rx_message_t *out_msg);
