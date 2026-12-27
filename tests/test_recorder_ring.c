#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "recorder_ring.h"

static void make_tagged_frame(uint8_t out[RECORDER_AUDIO_FRAME_BYTES], uint16_t seq)
{
    memset(out, (int)(seq & 0xFFU), RECORDER_AUDIO_FRAME_BYTES);
    out[0] = (uint8_t)(seq & 0xFFU);
    out[1] = (uint8_t)((seq >> 8) & 0xFFU);
}

static void test_empty_and_null(void)
{
    recorder_ring_t ring;
    uint8_t frame[RECORDER_AUDIO_FRAME_BYTES];

    recorder_ring_init(&ring);
    assert(recorder_ring_capacity() == RECORDER_RING_CAPACITY);
    assert(recorder_ring_count(&ring) == 0U);
    assert(recorder_ring_fill_percent(&ring) == 0U);
    assert(recorder_ring_dropped_count(&ring) == 0U);
    assert(recorder_ring_high_water(&ring) == 0U);
    assert(!recorder_ring_pop(&ring, frame));
    assert(!recorder_ring_peek(&ring, frame));
    assert(!recorder_ring_discard(&ring));
    assert(!recorder_ring_push(NULL, frame));
    assert(!recorder_ring_push(&ring, NULL));
}

static void test_fifo_and_wraparound(void)
{
    recorder_ring_t ring;
    uint8_t in[RECORDER_AUDIO_FRAME_BYTES];
    uint8_t out[RECORDER_AUDIO_FRAME_BYTES];
    uint16_t seq;

    recorder_ring_init(&ring);
    for (seq = 0U; seq < RECORDER_RING_CAPACITY * 3U; ++seq) {
        make_tagged_frame(in, seq);
        assert(recorder_ring_push(&ring, in));
        assert(recorder_ring_count(&ring) == 1U);
        assert(recorder_ring_peek(&ring, out));
        assert(memcmp(in, out, sizeof(in)) == 0);
        assert(recorder_ring_discard(&ring));
        assert(recorder_ring_count(&ring) == 0U);
    }
    assert(recorder_ring_high_water(&ring) == 1U);
    assert(recorder_ring_dropped_count(&ring) == 0U);
}

static void test_overflow_and_reset(void)
{
    recorder_ring_t ring;
    uint8_t in[RECORDER_AUDIO_FRAME_BYTES];
    uint8_t out[RECORDER_AUDIO_FRAME_BYTES];
    uint16_t i;

    recorder_ring_init(&ring);
    for (i = 0U; i < RECORDER_RING_CAPACITY; ++i) {
        make_tagged_frame(in, i);
        assert(recorder_ring_push(&ring, in));
    }
    assert(recorder_ring_count(&ring) == RECORDER_RING_CAPACITY);
    assert(recorder_ring_fill_percent(&ring) == 100U);
    assert(recorder_ring_high_water(&ring) == RECORDER_RING_CAPACITY);

    /* Overflow drops new frame and preserves oldest unread frame. */
    make_tagged_frame(in, 999U);
    assert(!recorder_ring_push(&ring, in));
    assert(!recorder_ring_push(&ring, in));
    assert(recorder_ring_dropped_count(&ring) == 2U);

    assert(recorder_ring_pop(&ring, out));
    assert(out[0] == 0U && out[1] == 0U);
    assert(recorder_ring_count(&ring) == RECORDER_RING_CAPACITY - 1U);

    recorder_ring_reset(&ring);
    assert(recorder_ring_count(&ring) == 0U);
    assert(recorder_ring_dropped_count(&ring) == 0U);
    assert(recorder_ring_high_water(&ring) == 0U);
}

int main(void)
{
    test_empty_and_null();
    test_fifo_and_wraparound();
    test_overflow_and_reset();
    printf("test_recorder_ring: PASS\n");
    return 0;
}
