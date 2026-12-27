#include "recorder_ring.h"

#include <string.h>

void recorder_ring_init(recorder_ring_t *ring)
{
    if (ring == NULL) {
        return;
    }
    memset(ring, 0, sizeof(*ring));
}

void recorder_ring_reset(recorder_ring_t *ring)
{
    if (ring == NULL) {
        return;
    }
    ring->head = 0U;
    ring->tail = 0U;
    ring->count = 0U;
    ring->high_water = 0U;
    ring->dropped = 0U;
}

bool recorder_ring_push(recorder_ring_t *ring,
                        const uint8_t frame[RECORDER_AUDIO_FRAME_BYTES])
{
    if (ring == NULL || frame == NULL) {
        return false;
    }
    if (ring->count >= RECORDER_RING_CAPACITY) {
        if (ring->dropped < UINT32_MAX) {
            ++ring->dropped;
        }
        return false;
    }

    memcpy(ring->slots[ring->tail], frame, RECORDER_AUDIO_FRAME_BYTES);
    ring->tail = (ring->tail + 1U) % RECORDER_RING_CAPACITY;
    ++ring->count;
    if (ring->count > ring->high_water) {
        ring->high_water = ring->count;
    }
    return true;
}

bool recorder_ring_peek(const recorder_ring_t *ring,
                        uint8_t out_frame[RECORDER_AUDIO_FRAME_BYTES])
{
    if (ring == NULL || out_frame == NULL || ring->count == 0U) {
        return false;
    }
    memcpy(out_frame, ring->slots[ring->head], RECORDER_AUDIO_FRAME_BYTES);
    return true;
}

bool recorder_ring_discard(recorder_ring_t *ring)
{
    if (ring == NULL || ring->count == 0U) {
        return false;
    }
    ring->head = (ring->head + 1U) % RECORDER_RING_CAPACITY;
    --ring->count;
    return true;
}

bool recorder_ring_pop(recorder_ring_t *ring,
                       uint8_t out_frame[RECORDER_AUDIO_FRAME_BYTES])
{
    if (!recorder_ring_peek(ring, out_frame)) {
        return false;
    }
    return recorder_ring_discard(ring);
}

size_t recorder_ring_count(const recorder_ring_t *ring)
{
    return ring != NULL ? ring->count : 0U;
}

size_t recorder_ring_capacity(void)
{
    return RECORDER_RING_CAPACITY;
}

uint8_t recorder_ring_fill_percent(const recorder_ring_t *ring)
{
    if (ring == NULL || ring->count == 0U) {
        return 0U;
    }
    return (uint8_t)((ring->count * 100U) / RECORDER_RING_CAPACITY);
}

uint32_t recorder_ring_dropped_count(const recorder_ring_t *ring)
{
    return ring != NULL ? ring->dropped : 0U;
}

size_t recorder_ring_high_water(const recorder_ring_t *ring)
{
    return ring != NULL ? ring->high_water : 0U;
}
