#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "recorder_protocol.h"

static void test_format_all_device_messages(void)
{
    char buf[RECORDER_JSON_LINE_MAX];
    size_t len = 0U;
    recorder_status_msg_t status = {
        .battery_available = true,
        .battery = 85U,
        .battery_mv = 4020U,
        .buf_pct = 12U,
        .state = "recording",
        .session_id = 1U,
        .elapsed_ms = 5000U,
        .dropped = 0U,
    };

    assert(recorder_protocol_format_start(buf, sizeof(buf), &len, 1U));
    assert(strcmp(buf,
                  "{\"cmd\":\"rec/start\",\"session_id\":1,\"sample_rate\":16000,"
                  "\"channels\":1,\"codec\":\"ima_adpcm\",\"frame_ms\":25,"
                  "\"frame_samples\":400}\n") == 0);
    assert(len == strlen(buf));

    assert(recorder_protocol_format_pause(buf, sizeof(buf), &len, 1U));
    assert(strcmp(buf, "{\"cmd\":\"rec/pause\",\"session_id\":1}\n") == 0);

    assert(recorder_protocol_format_resume(buf, sizeof(buf), &len, 1U));
    assert(strcmp(buf, "{\"cmd\":\"rec/resume\",\"session_id\":1}\n") == 0);

    assert(recorder_protocol_format_mark(buf, sizeof(buf), &len, 1U, 120U, 3000U));
    assert(strcmp(buf,
                  "{\"cmd\":\"rec/mark\",\"session_id\":1,\"seq\":120,\"elapsed_ms\":3000}\n") ==
           0);

    assert(recorder_protocol_format_stop(buf, sizeof(buf), &len, 1U, 400U, 0U,
                                         RECORDER_STOP_USER));
    assert(strcmp(buf,
                  "{\"cmd\":\"rec/stop\",\"session_id\":1,\"total_frames\":400,"
                  "\"dropped_frames\":0,\"reason\":\"user\"}\n") == 0);

    assert(recorder_protocol_format_stop(buf, sizeof(buf), &len, 2U, 100U, 12U,
                                         RECORDER_STOP_OVERFLOW));
    assert(strstr(buf, "\"reason\":\"overflow\"") != NULL);

    assert(recorder_protocol_format_stop(buf, sizeof(buf), &len, 2U, 100U, 0U,
                                         RECORDER_STOP_DISCONNECT));
    assert(strstr(buf, "\"reason\":\"disconnect\"") != NULL);

    assert(recorder_protocol_format_stop(buf, sizeof(buf), &len, 2U, 100U, 0U,
                                         RECORDER_STOP_ERROR));
    assert(strstr(buf, "\"reason\":\"error\"") != NULL);

    assert(recorder_protocol_format_status(buf, sizeof(buf), &len, &status));
    assert(strcmp(buf,
                  "{\"cmd\":\"device/status\",\"battery\":85,\"battery_mv\":4020,"
                  "\"buf_pct\":12,\"state\":\"recording\",\"session_id\":1,"
                  "\"elapsed_ms\":5000,\"dropped\":0,\"voice_enabled\":false}\n") == 0);
    assert(len == strlen(buf));

    status.voice_enabled = true;
    status.battery = 0U;
    status.battery_mv = 0U;
    assert(recorder_protocol_format_status(buf, sizeof(buf), &len, &status));
    assert(strstr(buf, "\"battery\":0,\"battery_mv\":null,"));
    assert(strstr(buf, "\"voice_enabled\":true}\n"));
    status.battery_available = false;
    assert(recorder_protocol_format_status(buf, sizeof(buf), &len, &status));
    assert(strstr(buf, "\"battery\":null,\"battery_mv\":null,"));
    assert(!recorder_protocol_format_status(buf, len, NULL, &status));
    assert(buf[0] == '\0');
    status.battery_mv = 3950U;
    assert(recorder_protocol_format_status(buf, sizeof(buf), &len, &status));
    assert(strstr(buf, "\"battery\":null,\"battery_mv\":3950,"));
}

static void test_format_bounds_and_fail_closed(void)
{
    char small[16];
    recorder_status_msg_t bad_status = {
        .state = "bad\"state",
    };

    assert(!recorder_protocol_format_start(small, sizeof(small), NULL, 1U));
    assert(!recorder_protocol_format_pause(NULL, 64U, NULL, 1U));
    assert(!recorder_protocol_format_status(small, sizeof(small), NULL, &bad_status));
}

static void test_parse_valid_messages(void)
{
    recorder_rx_message_t msg;
    const char *ack_ok =
        "{\"cmd\":\"rec/ack\",\"session_id\":1,\"ok\":true,\"rx_frames\":400,"
        "\"file\":\"20261222_161000.wav\",\"error\":\"\"}";
    const char *ack_err =
        "{\"cmd\":\"rec/ack\",\"session_id\":7,\"ok\":false,\"rx_frames\":12,"
        "\"file\":\"\",\"error\":\"disk full\"}";
    const char *time_sync =
        "{\"cmd\":\"time/sync\",\"epoch\":1797926800,\"tz_offset\":28800}";

    assert(recorder_protocol_parse_line(ack_ok, strlen(ack_ok), &msg));
    assert(msg.type == RECORDER_RX_REC_ACK);
    assert(msg.data.rec_ack.session_id == 1U);
    assert(msg.data.rec_ack.ok);
    assert(msg.data.rec_ack.rx_frames == 400U);
    assert(strcmp(msg.data.rec_ack.file, "20261222_161000.wav") == 0);
    assert(strcmp(msg.data.rec_ack.error, "") == 0);

    assert(recorder_protocol_parse_line(ack_err, strlen(ack_err), &msg));
    assert(msg.type == RECORDER_RX_REC_ACK);
    assert(msg.data.rec_ack.session_id == 7U);
    assert(!msg.data.rec_ack.ok);
    assert(msg.data.rec_ack.rx_frames == 12U);
    assert(strcmp(msg.data.rec_ack.error, "disk full") == 0);

    assert(recorder_protocol_parse_line(time_sync, strlen(time_sync), &msg));
    assert(msg.type == RECORDER_RX_TIME_SYNC);
    assert(msg.data.time_sync.epoch == 1797926800LL);
    assert(msg.data.time_sync.tz_offset == 28800);

    const char *km_wf =
        "{\"cmd\":\"config/keymap\",\"slot\":\"down_double\",\"kind\":\"workflow\","
        "\"param\":\"daily_brief\",\"label\":\"DAILY BRIEF\"}";
    assert(recorder_protocol_parse_line(km_wf, strlen(km_wf), &msg));
    assert(msg.type == RECORDER_RX_KEYMAP_SET);
    assert(!msg.data.keymap_set.reset);
    assert(msg.data.keymap_set.slot == RECORDER_SLOT_DOWN_DOUBLE);
    assert(msg.data.keymap_set.binding.kind == RECORDER_BIND_WORKFLOW);
    assert(strcmp(msg.data.keymap_set.binding.param, "daily_brief") == 0);
    assert(strcmp(msg.data.keymap_set.binding.label, "DAILY BRIEF") == 0);

    const char *km_reset = "{\"cmd\":\"config/keymap\",\"reset\":true}";
    assert(recorder_protocol_parse_line(km_reset, strlen(km_reset), &msg));
    assert(msg.type == RECORDER_RX_KEYMAP_SET);
    assert(msg.data.keymap_set.reset);
}

static void test_parse_malformed_and_invalid(void)
{
    recorder_rx_message_t msg;
    const char *cases[] = {
        "",
        "not json",
        "[]",
        "{}",
        "{\"cmd\":\"unknown\"}",
        "{\"cmd\":\"rec/ack\",\"session_id\":1}",
        "{\"cmd\":\"rec/ack\",\"session_id\":70000,\"ok\":true}",
        "{\"cmd\":\"rec/ack\",\"session_id\":1.5,\"ok\":true}",
        "{\"cmd\":\"rec/ack\",\"session_id\":1,\"ok\":\"yes\"}",
        "{\"cmd\":\"time/sync\",\"epoch\":-1}",
        "{\"cmd\":\"time/sync\",\"epoch\":1797926800,\"tz_offset\":99999}",
        "{\"cmd\":\"config/keymap\",\"slot\":\"bad_slot\",\"kind\":\"none\"}",
        "{\"cmd\":\"config/keymap\",\"slot\":\"up_double\",\"kind\":\"workflow\",\"param\":\"Bad Name!\"}",
        "{\"cmd\":\"config/keymap\",\"slot\":\"up_click\",\"kind\":\"local\",\"param\":\"unknown\"}",
        "{\"cmd\":\"config/keymap\",\"slot\":\"ok_long\",\"kind\":\"voice\",\"param\":\"other\"}",
    };
    size_t i;

    for (i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        assert(!recorder_protocol_parse_line(cases[i], strlen(cases[i]), &msg));
    }

    /* Embedded NUL must fail closed. */
    const char with_nul[] = "{\"cmd\":\"time/sync\",\"epoch\":1\0}";
    assert(!recorder_protocol_parse_line(with_nul, sizeof(with_nul) - 1U, &msg));
}

static void test_voice_control(void)
{
    recorder_rx_message_t msg;
    const char *on = "{\"cmd\":\"voice/set\",\"enabled\":true}";
    const char *off = " {\"enabled\": false, \"cmd\":\"voice\\/set\"} \r\n";
    const char *invalid[] = {
        "{\"cmd\":\"voice/set\"}",
        "{\"cmd\":\"voice/set\",\"enabled\":1}",
        "{\"cmd\":\"voice/set\",\"enabled\":\"true\"}",
        "{\"cmd\":\"voice/set\",\"enabled\":null}",
        "{\"cmd\":\"voice/set\",\"enabled\":[]}",
        "{\"cmd\":\"voice/set\",\"Enabled\":true}",
        "{\"cmd\":\"voice/set\",\"enabled\":true,\"extra\":false}",
        "{\"cmd\":\"voice/set\",\"enabled\":true,\"enabled\":false}",
        "{\"cmd\":\"voice/set\",\"enabled\":false,\"en\\u0061bled\":true}",
        "{\"cmd\":\"voice/set\",\"cmd\":\"voice/set\",\"enabled\":true}",
        "{\"cmd\":\"cheer/trigger\",\"cmd\":\"voice/set\",\"enabled\":true}",
        "{\"cmd\":\"voice/set\\u0000suffix\",\"enabled\":true}",
        "{\"cmd\":\"voice/set\",\"enabled\\u0000suffix\":true}",
        "{\"cmd\":\"voice/set\",\"enabled\\uZZZZ\":true}",
        "{\"cmd\":\"voice/set\",\"enabled\":true}{}",
        "{\"cmd\":\"voice/set\",\"enabled\":true}junk",
        "{\"cmd\":\"voice/set\",\"enabled\":true",
    };

    assert(recorder_protocol_parse_line(on, strlen(on), &msg));
    assert(msg.type == RECORDER_RX_VOICE_SET && msg.data.voice_set.enabled);
    assert(recorder_protocol_parse_line(off, strlen(off), &msg));
    assert(msg.type == RECORDER_RX_VOICE_SET && !msg.data.voice_set.enabled);
    for (size_t i = 0; i < sizeof(invalid) / sizeof(invalid[0]); ++i) {
        assert(!recorder_protocol_parse_line(invalid[i], strlen(invalid[i]), &msg));
        assert(msg.type == RECORDER_RX_NONE);
    }
}

int main(void)
{
    test_format_all_device_messages();
    test_format_bounds_and_fail_closed();
    test_parse_valid_messages();
    test_parse_malformed_and_invalid();
    test_voice_control();
    printf("test_recorder_protocol: PASS\n");
    return 0;
}
