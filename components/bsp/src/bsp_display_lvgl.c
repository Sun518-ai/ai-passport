// components/bsp/src/bsp_display_lvgl.c
// LVGL 接入单独成文件:不用 LVGL 的开发者删掉本文件 + idf_component.yml 里的两条依赖即可。
#include "bsp_display.h"
#include "bsp_pins.h"
#include "esp_lvgl_port.h"
#include "esp_lcd_panel_ops.h"
#include "esp_timer.h"
#include "esp_log.h"

static const char *TAG = "bsp_lvgl";

static lv_display_t *s_disp;

static uint32_t lvgl_now_ms(void) {
    return (uint32_t)(esp_timer_get_time() / 1000);
}

lv_display_t *bsp_lvgl_init(void) {
    if (s_disp) return s_disp;
    if (!bsp_display_panel()) {
        ESP_LOGE(TAG, "请先成功调用 bsp_display_init()");
        return NULL;
    }

    lvgl_port_cfg_t pc = ESP_LVGL_PORT_INIT_CONFIG();
    // LVGL 9 直接读单调时钟，不再依赖 5 ms 周期回调。
    pc.timer_period_ms = 1000;
    if (lvgl_port_init(&pc) != ESP_OK) {
        ESP_LOGE(TAG, "lvgl_port_init 失败");
        return NULL;
    }

    const lvgl_port_display_cfg_t dc = {
        .panel_handle = bsp_display_panel(),
        .io_handle    = bsp_display_io(),
        // ⚠ C3 无 PSRAM,DMA 只能用内部 RAM(总共约 150KB)。
        // 20 行单缓冲 ≈ 9.6KB;若改成 40 行双缓冲(≈37.5KB)会把 I2S 等外设的
        // DMA 描述符挤到 NO_MEM。刷新略慢但稳。
        .buffer_size   = (uint32_t)BSP_LCD_W * 20,
        .double_buffer = false,
        .hres = BSP_LCD_W, .vres = BSP_LCD_H,
        // 旋转/镜像必须在这里配:esp_lvgl_port 注册显示时会重新下发 MADCTL,
        // 覆盖 bsp_display.c 里 esp_lcd_panel_mirror() 的设置。
        .rotation = { .swap_xy = false, .mirror_x = false, .mirror_y = false },
        // swap_bytes:LVGL 输出小端 RGB565,ST7789 走 SPI 要大端 → 需交换高低字节。
        .flags = { .buff_dma = true, .swap_bytes = true },
    };
    s_disp = lvgl_port_add_disp(&dc);
    if (!s_disp) { ESP_LOGE(TAG, "lvgl_port_add_disp 失败"); return NULL; }

    lvgl_port_lock(0);
    lv_tick_set_cb(lvgl_now_ms);
    lvgl_port_unlock();
    ESP_LOGI(TAG, "LVGL 就绪");
    return s_disp;
}

esp_err_t bsp_display_set_visible(bool visible) {
    if (!s_disp) return ESP_ERR_INVALID_STATE;
    if (!visible) bsp_display_backlight(0);
    esp_err_t err = esp_lcd_panel_disp_on_off(bsp_display_panel(), visible);
    if (err != ESP_OK) return err;
    lv_timer_t *refresh = lv_display_get_refr_timer(s_disp);
    if (visible) {
        if (refresh) lv_timer_resume(refresh);
        lvgl_port_task_wake(LVGL_PORT_EVENT_DISPLAY, NULL);
    } else if (refresh) {
        // lvgl_port_stop() 会使本版 lv_timer_handler() 每 1 ms 返回。
        lv_timer_pause(refresh);
    }
    return ESP_OK;
}

bool bsp_lvgl_lock(int timeout_ms) { return lvgl_port_lock(timeout_ms); }
void bsp_lvgl_unlock(void)         { lvgl_port_unlock(); }
