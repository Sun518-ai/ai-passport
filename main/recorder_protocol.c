#include "recorder_protocol.h"

#include <ctype.h>
#include <inttypes.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

#include "cJSON.h"
#include "recorder_adpcm.h"

static bool recorder_finish_format(int written, char *out, size_t out_size, size_t *out_len)
{
    if (written < 0 || (size_t)written >= out_size) {
        if (out != NULL && out_size > 0U) {
            out[0] = '\0';
        }
        return false;
    }
    if (out_len != NULL) {
        *out_len = (size_t)written;
    }
    return true;
}

static bool recorder_state_string_valid(const char *state)
{
    if (state == NULL || state[0] == '\0') {
        return false;
    }
    while (*state != '\0') {
        unsigned char c = (unsigned char)*state;
        if (!((c >= 'a' && c <= 'z') || c == '_')) {
            return false;
        }
        ++state;
    }
    return true;
}

static void recorder_copy_sanitized_text(char *dst, size_t dst_size, const char *src)
{
    size_t i = 0U;

    if (dst == NULL || dst_size == 0U) {
        return;
    }
    if (src != NULL) {
        while (i + 1U < dst_size && src[i] != '\0') {
            unsigned char c = (unsigned char)src[i];
            dst[i] = (c >= 0x20U && c < 0x7FU) ? (char)c : '?';
            ++i;
        }
    }
    dst[i] = '\0';
}

static bool recorder_json_read_integer(const cJSON *item, int64_t min_val, int64_t max_val,
                                       int64_t *out_value)
{
    double raw;
    double truncated;
    int64_t value;

    if (item == NULL || !cJSON_IsNumber(item) || out_value == NULL) {
        return false;
    }
    raw = item->valuedouble;
    if (!isfinite(raw)) {
        return false;
    }
    truncated = trunc(raw);
    if (truncated != raw) {
        return false;
    }
    if (raw < (double)min_val || raw > (double)max_val) {
        return false;
    }
    value = (int64_t)raw;
    if (value < min_val || value > max_val) {
        return false;
    }
    *out_value = value;
    return true;
}

const char *recorder_stop_reason_to_string(recorder_stop_reason_t reason)
{
    switch (reason) {
    case RECORDER_STOP_USER:
        return "user";
    case RECORDER_STOP_OVERFLOW:
        return "overflow";
    case RECORDER_STOP_DISCONNECT:
        return "disconnect";
    case RECORDER_STOP_ERROR:
        return "error";
    default:
        return NULL;
    }
}

bool recorder_protocol_format_start(char *out, size_t out_size, size_t *out_len,
                                    uint16_t session_id)
{
    int written;

    if (out == NULL || out_size == 0U) {
        return false;
    }
    written = snprintf(
        out, out_size,
        "{\"cmd\":\"rec/start\",\"session_id\":%u,\"sample_rate\":%u,"
        "\"channels\":%u,\"codec\":\"ima_adpcm\",\"frame_ms\":%u,\"frame_samples\":%u}\n",
        (unsigned)session_id, (unsigned)RECORDER_AUDIO_SAMPLE_RATE,
        (unsigned)RECORDER_AUDIO_CHANNELS, (unsigned)RECORDER_AUDIO_FRAME_MS,
        (unsigned)RECORDER_AUDIO_FRAME_SAMPLES);
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_start_mode(char *out, size_t out_size, size_t *out_len,
                                         uint16_t session_id, recorder_rec_mode_t mode)
{
    int written;
    const char *mode_str = (mode == RECORDER_REC_MODE_TASK) ? "task" : "meeting";

    if (out == NULL || out_size == 0U) {
        return false;
    }
    written = snprintf(
        out, out_size,
        "{\"cmd\":\"rec/start\",\"session_id\":%u,\"mode\":\"%s\",\"sample_rate\":%u,"
        "\"channels\":%u,\"codec\":\"ima_adpcm\",\"frame_ms\":%u,\"frame_samples\":%u}\n",
        (unsigned)session_id, mode_str, (unsigned)RECORDER_AUDIO_SAMPLE_RATE,
        (unsigned)RECORDER_AUDIO_CHANNELS, (unsigned)RECORDER_AUDIO_FRAME_MS,
        (unsigned)RECORDER_AUDIO_FRAME_SAMPLES);
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_pause(char *out, size_t out_size, size_t *out_len,
                                    uint16_t session_id)
{
    int written;

    if (out == NULL || out_size == 0U) {
        return false;
    }
    written = snprintf(out, out_size, "{\"cmd\":\"rec/pause\",\"session_id\":%u}\n",
                       (unsigned)session_id);
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_resume(char *out, size_t out_size, size_t *out_len,
                                     uint16_t session_id)
{
    int written;

    if (out == NULL || out_size == 0U) {
        return false;
    }
    written = snprintf(out, out_size, "{\"cmd\":\"rec/resume\",\"session_id\":%u}\n",
                       (unsigned)session_id);
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_mark(char *out, size_t out_size, size_t *out_len,
                                   uint16_t session_id, uint16_t seq,
                                   uint32_t elapsed_ms)
{
    int written;

    if (out == NULL || out_size == 0U) {
        return false;
    }
    written = snprintf(out, out_size,
                       "{\"cmd\":\"rec/mark\",\"session_id\":%u,\"seq\":%u,"
                       "\"elapsed_ms\":%" PRIu32 "}\n",
                       (unsigned)session_id, (unsigned)seq, elapsed_ms);
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_stop(char *out, size_t out_size, size_t *out_len,
                                   uint16_t session_id, uint32_t total_frames,
                                   uint32_t dropped_frames,
                                   recorder_stop_reason_t reason)
{
    const char *reason_str = recorder_stop_reason_to_string(reason);
    int written;

    if (out == NULL || out_size == 0U || reason_str == NULL) {
        return false;
    }
    written = snprintf(out, out_size,
                       "{\"cmd\":\"rec/stop\",\"session_id\":%u,\"total_frames\":%" PRIu32
                       ",\"dropped_frames\":%" PRIu32 ",\"reason\":\"%s\"}\n",
                       (unsigned)session_id, total_frames, dropped_frames, reason_str);
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_status(char *out, size_t out_size, size_t *out_len,
                                     const recorder_status_msg_t *status)
{
    char battery[5] = "null";
    char voltage[6] = "null";
    uint8_t buf_pct;
    int written;

    if (out == NULL || out_size == 0U || status == NULL ||
        !recorder_state_string_valid(status->state)) {
        return false;
    }
    if (status->battery_available && status->battery <= 100U) {
        (void)snprintf(battery, sizeof(battery), "%u", (unsigned)status->battery);
    }
    if (status->battery_mv) {
        (void)snprintf(voltage, sizeof(voltage), "%u", (unsigned)status->battery_mv);
    }
    buf_pct = status->buf_pct > 100U ? 100U : status->buf_pct;
    written = snprintf(
        out, out_size,
        "{\"cmd\":\"device/status\",\"battery\":%s,\"battery_mv\":%s,\"buf_pct\":%u,"
        "\"state\":\"%s\",\"session_id\":%u,\"elapsed_ms\":%" PRIu32
        ",\"dropped\":%" PRIu32 ",\"voice_enabled\":%s}\n",
        battery, voltage, (unsigned)buf_pct,
        status->state, (unsigned)status->session_id, status->elapsed_ms, status->dropped,
        status->voice_enabled ? "true" : "false");
    return recorder_finish_format(written, out, out_size, out_len);
}

bool recorder_protocol_format_muyu_tap(char *out, size_t out_size, size_t *out_len,
                                       uint32_t delta, uint32_t today_count)
{
    int written;

    if (out == NULL || out_size == 0U || delta == 0U) {
        return false;
    }
    written = snprintf(out, out_size,
                       "{\"cmd\":\"muyu/tap\",\"delta\":%" PRIu32 ",\"today\":%" PRIu32 "}\n",
                       delta, today_count);
    return recorder_finish_format(written, out, out_size, out_len);
}

static bool recorder_workflow_name_valid(const char *name)
{
    size_t len = 0U;

    if (name == NULL || name[0] == '\0') {
        return false;
    }
    while (name[len] != '\0') {
        unsigned char c = (unsigned char)name[len];
        if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) {
            return false;
        }
        ++len;
        if (len >= RECORDER_KEYMAP_PARAM_MAX) {
            return false;
        }
    }
    return true;
}

static bool recorder_parse_slot_name(const char *name, recorder_keymap_slot_t *out_slot)
{
    static const char *const k_slot_names[RECORDER_KEYMAP_SLOT_COUNT] = {
        "up_click",   "up_double",   "up_long",
        "down_click", "down_double", "down_long",
        "ok_click",   "ok_double",   "ok_long",
    };

    if (name == NULL || out_slot == NULL) {
        return false;
    }
    for (size_t i = 0U; i < RECORDER_KEYMAP_SLOT_COUNT; ++i) {
        if (strcmp(name, k_slot_names[i]) == 0) {
            *out_slot = (recorder_keymap_slot_t)i;
            return true;
        }
    }
    return false;
}

bool recorder_protocol_format_workflow(char *out, size_t out_size, size_t *out_len,
                                       const char *name)
{
    int written;

    if (out == NULL || out_size == 0U || !recorder_workflow_name_valid(name)) {
        return false;
    }
    written = snprintf(out, out_size, "{\"cmd\":\"workflow/trigger\",\"name\":\"%s\"}\n", name);
    return recorder_finish_format(written, out, out_size, out_len);
}

/* Bound cJSON recursion and reject escapes that could truncate keys or commands. */
static bool recorder_json_input_valid(const char *line, size_t length)
{
    bool quoted = false;
    unsigned depth = 0U;

    for (size_t i = 0; i < length; ++i) {
        unsigned char c = (unsigned char)line[i];
        if (c < 0x20U && (quoted || (c != '\t' && c != '\r' && c != '\n'))) {
            return false;
        }
        if (quoted && c == '\\') {
            if (++i >= length || (unsigned char)line[i] < 0x20U) {
                return false;
            }
            if (line[i] == 'u') {
                if (length - i < 5U || memcmp(line + i + 1U, "0000", 4U) == 0) {
                    return false;
                }
                for (size_t j = 1U; j <= 4U; ++j) {
                    if (!isxdigit((unsigned char)line[i + j])) {
                        return false;
                    }
                }
                i += 4U;
            }
        } else if (c == '"') {
            quoted = !quoted;
        } else if (!quoted && (c == '{' || c == '[')) {
            if (++depth > 8U) {
                return false;
            }
        } else if (!quoted && (c == '}' || c == ']')) {
            if (depth == 0U) {
                return false;
            }
            --depth;
        }
    }
    return !quoted && depth == 0U;
}

bool recorder_protocol_parse_line(const char *line, size_t length,
                                  recorder_rx_message_t *out_msg)
{
    cJSON *root = NULL;
    const char *end = NULL;
    const cJSON *cmd_item;
    bool ok = false;

    if (out_msg == NULL) {
        return false;
    }
    memset(out_msg, 0, sizeof(*out_msg));
    if (line == NULL || length == 0U || length > RECORDER_JSON_LINE_MAX ||
        !recorder_json_input_valid(line, length)) {
        return false;
    }

    while (length > 0U && isspace((unsigned char)line[length - 1U])) {
        --length;
    }
    root = cJSON_ParseWithLengthOpts(line, length, &end, 0);
    if (root == NULL || end != line + length || !cJSON_IsObject(root)) {
        cJSON_Delete(root);
        return false;
    }

    cmd_item = cJSON_GetObjectItemCaseSensitive(root, "cmd");
    if (!cJSON_IsString(cmd_item) || cmd_item->valuestring == NULL) {
        cJSON_Delete(root);
        return false;
    }
    /* A duplicate cmd must not dispatch another command before voice/set. */
    for (const cJSON *item = cmd_item->next; item != NULL; item = item->next) {
        if (strcmp(item->string, "cmd") == 0) {
            cJSON_Delete(root);
            return false;
        }
    }

    if (strcmp(cmd_item->valuestring, "voice/set") == 0) {
        const cJSON *enabled = cJSON_GetObjectItemCaseSensitive(root, "enabled");

        /* Exactly cmd + enabled, no duplicates or extension fields. */
        if (cJSON_GetArraySize(root) == 2 && cJSON_IsBool(enabled)) {
            out_msg->type = RECORDER_RX_VOICE_SET;
            out_msg->data.voice_set.enabled = cJSON_IsTrue(enabled);
            ok = true;
        }
    } else if (strcmp(cmd_item->valuestring, "rec/ack") == 0) {
        const cJSON *session_item = cJSON_GetObjectItemCaseSensitive(root, "session_id");
        const cJSON *ok_item = cJSON_GetObjectItemCaseSensitive(root, "ok");
        const cJSON *rx_frames_item = cJSON_GetObjectItemCaseSensitive(root, "rx_frames");
        const cJSON *file_item = cJSON_GetObjectItemCaseSensitive(root, "file");
        const cJSON *error_item = cJSON_GetObjectItemCaseSensitive(root, "error");
        int64_t session_val = 0;
        int64_t rx_frames_val = 0;

        if (!recorder_json_read_integer(session_item, 0, 65535, &session_val) ||
            !cJSON_IsBool(ok_item)) {
            cJSON_Delete(root);
            return false;
        }
        if (rx_frames_item != NULL &&
            !recorder_json_read_integer(rx_frames_item, 0, UINT32_MAX, &rx_frames_val)) {
            cJSON_Delete(root);
            return false;
        }
        if (file_item != NULL && !cJSON_IsString(file_item)) {
            cJSON_Delete(root);
            return false;
        }
        if (error_item != NULL && !cJSON_IsString(error_item)) {
            cJSON_Delete(root);
            return false;
        }

        out_msg->type = RECORDER_RX_REC_ACK;
        out_msg->data.rec_ack.session_id = (uint16_t)session_val;
        out_msg->data.rec_ack.ok = cJSON_IsTrue(ok_item);
        out_msg->data.rec_ack.rx_frames = (uint32_t)rx_frames_val;
        if (file_item != NULL && file_item->valuestring != NULL) {
            recorder_copy_sanitized_text(out_msg->data.rec_ack.file,
                                         sizeof(out_msg->data.rec_ack.file),
                                         file_item->valuestring);
        }
        if (error_item != NULL && error_item->valuestring != NULL) {
            recorder_copy_sanitized_text(out_msg->data.rec_ack.error,
                                         sizeof(out_msg->data.rec_ack.error),
                                         error_item->valuestring);
        }
        ok = true;
    } else if (strcmp(cmd_item->valuestring, "time/sync") == 0) {
        const cJSON *epoch_item = cJSON_GetObjectItemCaseSensitive(root, "epoch");
        const cJSON *tz_item = cJSON_GetObjectItemCaseSensitive(root, "tz_offset");
        int64_t epoch_val = 0;
        int64_t tz_val = 0;

        if (!recorder_json_read_integer(epoch_item, 0, 4102444800LL, &epoch_val)) {
            cJSON_Delete(root);
            return false;
        }
        if (tz_item != NULL &&
            !recorder_json_read_integer(tz_item, -50400, 50400, &tz_val)) {
            cJSON_Delete(root);
            return false;
        }

        out_msg->type = RECORDER_RX_TIME_SYNC;
        out_msg->data.time_sync.epoch = epoch_val;
        out_msg->data.time_sync.tz_offset = (int32_t)tz_val;
        ok = true;
    } else if (strcmp(cmd_item->valuestring, "cheer/trigger") == 0) {
        const cJSON *dur_item = cJSON_GetObjectItemCaseSensitive(root, "duration_ms");
        int64_t dur_val = 5000;

        if (dur_item != NULL &&
            !recorder_json_read_integer(dur_item, 1000, 15000, &dur_val)) {
            cJSON_Delete(root);
            return false;
        }
        out_msg->type = RECORDER_RX_CHEER;
        out_msg->data.cheer.duration_ms = (uint32_t)dur_val;
        ok = true;
    } else if (strcmp(cmd_item->valuestring, "muyu/weekly") == 0) {
        const cJSON *total_item = cJSON_GetObjectItemCaseSensitive(root, "total");
        const cJSON *peak_item = cJSON_GetObjectItemCaseSensitive(root, "peak");
        const cJSON *peak_day_item = cJSON_GetObjectItemCaseSensitive(root, "peak_day");
        const cJSON *dur_item = cJSON_GetObjectItemCaseSensitive(root, "duration_ms");
        int64_t total_val = 0;
        int64_t peak_val = 0;
        int64_t dur_val = 8000;

        if (!recorder_json_read_integer(total_item, 0, UINT32_MAX, &total_val)) {
            cJSON_Delete(root);
            return false;
        }
        if (peak_item != NULL &&
            !recorder_json_read_integer(peak_item, 0, UINT32_MAX, &peak_val)) {
            cJSON_Delete(root);
            return false;
        }
        if (dur_item != NULL &&
            !recorder_json_read_integer(dur_item, 2000, 20000, &dur_val)) {
            cJSON_Delete(root);
            return false;
        }
        out_msg->type = RECORDER_RX_MUYU_WEEKLY;
        out_msg->data.muyu_weekly.total = (uint32_t)total_val;
        out_msg->data.muyu_weekly.peak = (uint32_t)peak_val;
        out_msg->data.muyu_weekly.duration_ms = (uint32_t)dur_val;
        if (peak_day_item != NULL && cJSON_IsString(peak_day_item) &&
            peak_day_item->valuestring != NULL) {
            recorder_copy_sanitized_text(out_msg->data.muyu_weekly.peak_day,
                                         sizeof(out_msg->data.muyu_weekly.peak_day),
                                         peak_day_item->valuestring);
        }
        ok = true;
    } else if (strcmp(cmd_item->valuestring, "note/ack") == 0) {
        const cJSON *ok_item = cJSON_GetObjectItemCaseSensitive(root, "ok");
        const cJSON *title_item = cJSON_GetObjectItemCaseSensitive(root, "title");
        const cJSON *body_item = cJSON_GetObjectItemCaseSensitive(root, "body");
        const cJSON *dur_item = cJSON_GetObjectItemCaseSensitive(root, "duration_ms");
        int64_t dur_val = 5000;

        if (!cJSON_IsBool(ok_item)) {
            cJSON_Delete(root);
            return false;
        }
        if (dur_item != NULL &&
            !recorder_json_read_integer(dur_item, 1500, 15000, &dur_val)) {
            cJSON_Delete(root);
            return false;
        }
        out_msg->type = RECORDER_RX_NOTE_ACK;
        out_msg->data.note_ack.ok = cJSON_IsTrue(ok_item);
        out_msg->data.note_ack.duration_ms = (uint32_t)dur_val;
        if (title_item != NULL && cJSON_IsString(title_item) &&
            title_item->valuestring != NULL) {
            recorder_copy_sanitized_text(out_msg->data.note_ack.title,
                                         sizeof(out_msg->data.note_ack.title),
                                         title_item->valuestring);
        }
        if (body_item != NULL && cJSON_IsString(body_item) &&
            body_item->valuestring != NULL) {
            recorder_copy_sanitized_text(out_msg->data.note_ack.body,
                                         sizeof(out_msg->data.note_ack.body),
                                         body_item->valuestring);
        }
        ok = true;
    } else if (strcmp(cmd_item->valuestring, "config/keymap") == 0) {
        const cJSON *reset_item = cJSON_GetObjectItemCaseSensitive(root, "reset");

        if (reset_item != NULL && cJSON_IsTrue(reset_item)) {
            out_msg->type = RECORDER_RX_KEYMAP_SET;
            out_msg->data.keymap_set.reset = true;
            ok = true;
        } else {
            const cJSON *slot_item = cJSON_GetObjectItemCaseSensitive(root, "slot");
            const cJSON *kind_item = cJSON_GetObjectItemCaseSensitive(root, "kind");
            const cJSON *param_item = cJSON_GetObjectItemCaseSensitive(root, "param");
            const cJSON *label_item = cJSON_GetObjectItemCaseSensitive(root, "label");
            recorder_keymap_slot_t slot = RECORDER_SLOT_UP_CLICK;
            const char *param_str = "";

            if (!cJSON_IsString(slot_item) || !cJSON_IsString(kind_item) ||
                slot_item->valuestring == NULL || kind_item->valuestring == NULL ||
                !recorder_parse_slot_name(slot_item->valuestring, &slot)) {
                cJSON_Delete(root);
                return false;
            }
            if (param_item != NULL) {
                if (!cJSON_IsString(param_item) || param_item->valuestring == NULL) {
                    cJSON_Delete(root);
                    return false;
                }
                param_str = param_item->valuestring;
            }

            out_msg->type = RECORDER_RX_KEYMAP_SET;
            out_msg->data.keymap_set.reset = false;
            out_msg->data.keymap_set.slot = slot;
            if (strcmp(kind_item->valuestring, "none") == 0) {
                out_msg->data.keymap_set.binding.kind = RECORDER_BIND_NONE;
                ok = true;
            } else if (strcmp(kind_item->valuestring, "local") == 0) {
                if (strcmp(param_str, "muyu") == 0 ||
                    strcmp(param_str, "toggle_info") == 0 ||
                    strcmp(param_str, "home") == 0 ||
                    strcmp(param_str, "unpair") == 0) {
                    out_msg->data.keymap_set.binding.kind = RECORDER_BIND_LOCAL;
                    recorder_copy_sanitized_text(out_msg->data.keymap_set.binding.param,
                                                 sizeof(out_msg->data.keymap_set.binding.param),
                                                 param_str);
                    ok = true;
                }
            } else if (strcmp(kind_item->valuestring, "voice") == 0) {
                if (strcmp(param_str, "meeting") == 0 || strcmp(param_str, "task") == 0) {
                    out_msg->data.keymap_set.binding.kind = RECORDER_BIND_VOICE;
                    recorder_copy_sanitized_text(out_msg->data.keymap_set.binding.param,
                                                 sizeof(out_msg->data.keymap_set.binding.param),
                                                 param_str);
                    ok = true;
                }
            } else if (strcmp(kind_item->valuestring, "workflow") == 0) {
                if (recorder_workflow_name_valid(param_str)) {
                    out_msg->data.keymap_set.binding.kind = RECORDER_BIND_WORKFLOW;
                    recorder_copy_sanitized_text(out_msg->data.keymap_set.binding.param,
                                                 sizeof(out_msg->data.keymap_set.binding.param),
                                                 param_str);
                    ok = true;
                }
            }
            if (ok && label_item != NULL && cJSON_IsString(label_item) &&
                label_item->valuestring != NULL) {
                recorder_copy_sanitized_text(out_msg->data.keymap_set.binding.label,
                                             sizeof(out_msg->data.keymap_set.binding.label),
                                             label_item->valuestring);
            }
        }
    }

    cJSON_Delete(root);
    return ok;
}
