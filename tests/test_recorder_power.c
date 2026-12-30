#include "recorder_power.h"

#include <assert.h>
#include <stdio.h>

static void test_duplex_idle(void)
{
    recorder_audio_power_t audio = {0};
    assert(!recorder_audio_suspend_due(&audio, 100000U));
    recorder_audio_acquire(&audio);
    recorder_audio_acquire(&audio);
    recorder_audio_release(&audio, 100);
    assert(!recorder_audio_suspend_due(&audio, 9000));
    recorder_audio_release(&audio, 9100);
    assert(!recorder_audio_suspend_due(&audio, 12099));
    recorder_audio_acquire(&audio);
    assert(!recorder_audio_suspend_due(&audio, 12100));
    recorder_audio_release(&audio, 15000);
    assert(!recorder_audio_suspend_due(&audio, 17999));
    assert(recorder_audio_suspend_due(&audio, 18000));
    recorder_audio_acquire(&audio);
    assert(!recorder_audio_suspend_due(&audio, 18001));
}

static void test_status_cadence(void)
{
    recorder_state_t state = {.mode = RECORDER_MODE_READY, .connection_generation = 1};
    recorder_report_t report = {0};
    assert(!recorder_report_due(&report, &state, 1));
    state.ble_secure = true;
    assert(recorder_report_due(&report, &state, 2));
    recorder_report_result(&report, &state, 2, false);
    assert(!recorder_report_due(&report, &state, 1001));
    assert(recorder_report_due(&report, &state, 1002));
    recorder_report_result(&report, &state, 1002, true);
    assert(!recorder_report_due(&report, &state, 16001));
    assert(recorder_report_due(&report, &state, 16002));
    recorder_report_result(&report, &state, 16002, true);
    state.mode = RECORDER_MODE_RECORDING;
    assert(recorder_report_due(&report, &state, 16003));
    recorder_report_result(&report, &state, 16003, true);
    assert(!recorder_report_due(&report, &state, 17002));
    assert(recorder_report_due(&report, &state, 17003));
    state.mode = RECORDER_MODE_PAUSED;
    assert(recorder_report_due(&report, &state, 17004));
    recorder_report_result(&report, &state, 17004, true);
    assert(!recorder_report_due(&report, &state, 18004));
    state.ble_secure = false;
    assert(!recorder_report_due(&report, &state, 39000));
    ++state.connection_generation;
    state.ble_secure = true;
    assert(recorder_report_due(&report, &state, 18005));
}

static void test_ble_request_once_per_transition(void)
{
    recorder_link_power_t link = {0};
    recorder_state_t state = {.mode = RECORDER_MODE_READY, .connection_generation = 7};
    assert(!recorder_link_change_due(&link, &state, false, 0));
    state.ble_secure = true;
    assert(!recorder_link_change_due(&link, &state, false, 5));
    assert(!recorder_link_change_due(&link, &state, false, 20004));
    assert(recorder_link_change_due(&link, &state, false, 20005) && !link.streaming);
    assert(!recorder_link_change_due(&link, &state, false, 40010));
    assert(!recorder_link_change_due(&link, &state, true, 41000));
    assert(!recorder_link_change_due(&link, &state, true, 41499));
    assert(recorder_link_change_due(&link, &state, true, 41500) && link.streaming);
    state.mode = RECORDER_MODE_RECORDING;
    assert(!recorder_link_change_due(&link, &state, false, 43000));
    state.mode = RECORDER_MODE_PAUSED;
    assert(!recorder_link_change_due(&link, &state, false, 44000));
    ++state.connection_generation;
    assert(!recorder_link_change_due(&link, &state, false, 64000));
    state.ble_secure = false;
    assert(!recorder_link_change_due(&link, &state, true, 85000));
}

int main(void)
{
    test_duplex_idle();
    test_status_cadence();
    test_ble_request_once_per_transition();
    puts("test_recorder_power: PASS");
    return 0;
}
