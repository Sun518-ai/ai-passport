#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "recorder_adpcm.h"

/* 96 frames * 208 bytes = 19,968 bytes (~2.4 seconds @ 40 fps). */
#define RECORDER_RING_CAPACITY 96U

typedef struct {
    uint8_t slots[RECORDER_RING_CAPACITY][RECORDER_AUDIO_FRAME_BYTES];
    size_t head;
    size_t tail;
    size_t count;
    size_t high_water;
    uint32_t dropped;
} recorder_ring_t;

void recorder_ring_init(recorder_ring_t *ring);
void recorder_ring_reset(recorder_ring_t *ring);
bool recorder_ring_push(recorder_ring_t *ring,
                        const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES]);
bool recorder_ring_peek(const recorder_ring_t *ring,
                        uint8_t out_frame[RECORDER_AUDIO_FRAME_BYTES]);
bool recorder_ring_discard(recorder_ring_t *ring);
bool recorder_ring_pop(recorder_ring_t *ring,
                       uint8_t out_frame[RECORDER_AUDIO_FRAME_BYTES]);
size_t recorder_ring_count(const recorder_ring_t *ring);
size_t recorder_ring_capacity(void);
uint8_t recorder_ring_fill_percent(const recorder_ring_t *ring);
uint32_t recorder_ring_dropped_count(const recorder_ring_t *ring);
size_t recorder_ring_high_water(const recorder_ring_t *ring);
