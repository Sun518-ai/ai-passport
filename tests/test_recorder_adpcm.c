#include <assert.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "recorder_adpcm.h"

static void test_silence_roundtrip(void)
{
    recorder_adpcm_state_t enc;
    int16_t pcm_in[RECORDER_AUDIO_FRAME_SAMPLES];
    int16_t pcm_out[RECORDER_AUDIO_FRAME_SAMPLES];
    uint8_t frame[RECORDER_AUDIO_FRAME_BYTES];
    recorder_audio_frame_header_t hdr;
    size_t i;

    memset(pcm_in, 0, sizeof(pcm_in));
    recorder_adpcm_init(&enc);
    assert(recorder_adpcm_encode_frame(&enc, 0U, 1U, RECORDER_FRAME_FLAG_FIRST, pcm_in, frame));
    assert(recorder_adpcm_decode_frame(frame, &hdr, pcm_out));
    assert(hdr.seq == 0U);
    assert(hdr.session_id == 1U);
    assert(hdr.predictor == 0);
    assert(hdr.step_index == 0U);
    assert(hdr.flags == RECORDER_FRAME_FLAG_FIRST);
    for (i = 0; i < RECORDER_AUDIO_FRAME_SAMPLES; ++i) {
        assert(abs((int)pcm_out[i]) <= 8);
    }
}

static void test_sine_roundtrip_and_header_layout(void)
{
    recorder_adpcm_state_t enc;
    int16_t pcm_in[RECORDER_AUDIO_FRAME_SAMPLES];
    int16_t pcm_out[RECORDER_AUDIO_FRAME_SAMPLES];
    uint8_t frame0[RECORDER_AUDIO_FRAME_BYTES];
    uint8_t frame1[RECORDER_AUDIO_FRAME_BYTES];
    recorder_audio_frame_header_t hdr1;
    double signal_energy = 0.0;
    double noise_energy = 0.0;
    size_t i;

    recorder_adpcm_init(&enc);

    /* Frame 0: warm up predictor/step_index. */
    for (i = 0; i < RECORDER_AUDIO_FRAME_SAMPLES; ++i) {
        double phase = 2.0 * 3.14159265358979323846 * 1000.0 * (double)i / 16000.0;
        pcm_in[i] = (int16_t)(12000.0 * sin(phase));
    }
    assert(recorder_adpcm_encode_frame(&enc, 0x0102U, 0x0304U,
                                       RECORDER_FRAME_FLAG_FIRST | RECORDER_FRAME_FLAG_BOOKMARK,
                                       pcm_in, frame0));

    /* Verify exact little-endian header layout on frame 0. */
    assert(frame0[0] == 0x02U && frame0[1] == 0x01U);
    assert(frame0[2] == 0x04U && frame0[3] == 0x03U);
    assert(frame0[4] == 0x00U && frame0[5] == 0x00U);
    assert(frame0[6] == 0x00U);
    assert(frame0[7] == (RECORDER_FRAME_FLAG_FIRST | RECORDER_FRAME_FLAG_BOOKMARK));

    /* Frame 1: independent decode without decoding frame 0 (packet loss resilience). */
    int16_t expected_pred = enc.predictor;
    uint8_t expected_idx = enc.step_index;
    for (i = 0; i < RECORDER_AUDIO_FRAME_SAMPLES; ++i) {
        double phase = 2.0 * 3.14159265358979323846 * 1000.0 *
                       (double)(RECORDER_AUDIO_FRAME_SAMPLES + i) / 16000.0;
        pcm_in[i] = (int16_t)(12000.0 * sin(phase));
    }
    assert(recorder_adpcm_encode_frame(&enc, 0x0103U, 0x0304U, RECORDER_FRAME_FLAG_RESUMED,
                                       pcm_in, frame1));
    assert(recorder_adpcm_decode_frame(frame1, &hdr1, pcm_out));
    assert(hdr1.seq == 0x0103U);
    assert(hdr1.session_id == 0x0304U);
    assert(hdr1.predictor == expected_pred);
    assert(hdr1.step_index == expected_idx);
    assert(hdr1.flags == RECORDER_FRAME_FLAG_RESUMED);

    for (i = 0; i < RECORDER_AUDIO_FRAME_SAMPLES; ++i) {
        double err = (double)pcm_in[i] - (double)pcm_out[i];
        signal_energy += (double)pcm_in[i] * (double)pcm_in[i];
        noise_energy += err * err;
    }
    /* Standard 4-bit IMA-ADPCM achieves >20 dB SNR on a 1kHz sine at 16kHz. */
    assert(noise_energy > 0.0);
    assert(10.0 * log10(signal_energy / noise_energy) > 20.0);
}

static void test_fail_closed_invalid_inputs(void)
{
    recorder_adpcm_state_t enc;
    int16_t pcm[RECORDER_AUDIO_FRAME_SAMPLES];
    uint8_t frame[RECORDER_AUDIO_FRAME_BYTES];
    recorder_audio_frame_header_t hdr;

    memset(pcm, 0, sizeof(pcm));
    memset(frame, 0, sizeof(frame));
    recorder_adpcm_init(&enc);

    assert(!recorder_adpcm_encode_frame(NULL, 0U, 1U, 0U, pcm, frame));
    assert(!recorder_adpcm_encode_frame(&enc, 0U, 1U, 0U, NULL, frame));
    assert(!recorder_adpcm_encode_frame(&enc, 0U, 1U, 0U, pcm, NULL));

    enc.step_index = 89U;
    assert(!recorder_adpcm_encode_frame(&enc, 0U, 1U, 0U, pcm, frame));

    frame[6] = 89U;
    assert(!recorder_adpcm_unpack_header(frame, &hdr));
    assert(!recorder_adpcm_decode_frame(frame, &hdr, pcm));
    assert(!recorder_adpcm_decode_frame(NULL, &hdr, pcm));
    assert(!recorder_adpcm_decode_frame(frame, &hdr, NULL));
}

static void test_rms_level(void)
{
    int16_t quiet[RECORDER_AUDIO_FRAME_SAMPLES];
    int16_t mid[RECORDER_AUDIO_FRAME_SAMPLES];
    int16_t loud[RECORDER_AUDIO_FRAME_SAMPLES];
    size_t i;

    memset(quiet, 0, sizeof(quiet));
    for (i = 0; i < RECORDER_AUDIO_FRAME_SAMPLES; ++i) {
        mid[i] = (i % 2U == 0U) ? 4096 : -4096;
        loud[i] = (i % 2U == 0U) ? 30000 : -30000;
    }

    assert(recorder_pcm_rms_level(NULL, 10U) == 0U);
    assert(recorder_pcm_rms_level(quiet, 0U) == 0U);
    assert(recorder_pcm_rms_level(quiet, RECORDER_AUDIO_FRAME_SAMPLES) == 0U);
    assert(recorder_pcm_rms_level(mid, RECORDER_AUDIO_FRAME_SAMPLES) == 25U);
    assert(recorder_pcm_rms_level(loud, RECORDER_AUDIO_FRAME_SAMPLES) == 100U);
}

int main(void)
{
    test_silence_roundtrip();
    test_sine_roundtrip_and_header_layout();
    test_fail_closed_invalid_inputs();
    test_rms_level();
    printf("test_recorder_adpcm: PASS\n");
    return 0;
}
