/* Generic placeholder badge image.
 * Place your personal 240x320 RGB565 `badge_image.c` in gitignored
 * `main/local_assets/badge_image.c` to override this placeholder at build time.
 */
#include "badge_image.h"

static const uint8_t s_badge_placeholder_map[2] = {0x00, 0x00};

const lv_image_dsc_t g_badge_image = {
    .header = {
        .magic = LV_IMAGE_HEADER_MAGIC,
        .cf = LV_COLOR_FORMAT_RGB565,
        .flags = 0,
        .w = 1,
        .h = 1,
        .stride = 2,
    },
    .data_size = sizeof(s_badge_placeholder_map),
    .data = s_badge_placeholder_map,
};
