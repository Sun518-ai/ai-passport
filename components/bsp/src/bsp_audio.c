// components/bsp/src/bsp_audio.c
// Adapted from FoloToy/ai-passport b2c65ce, reversible ES8311 power management.
/*
MIT License

Copyright (c) 2026 FoloToy

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
*/
// 移植自 trae_card/components/platform/platform_esp32/src/audio_es8311.c
#include "bsp_audio.h"
#include "bsp_i2c.h"
#include "bsp_pins.h"
#include "esp_codec_dev.h"
#include "esp_codec_dev_defaults.h"
#include "es8311_codec.h"
#include "driver/gpio.h"
#include "driver/i2s_std.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "bsp_audio";

static esp_codec_dev_handle_t s_dev;
static i2s_chan_handle_t      s_tx, s_rx;
static const audio_codec_ctrl_if_t *s_ctrl;
static const audio_codec_data_if_t *s_data;
static const audio_codec_if_t      *s_codec;
static const audio_codec_gpio_if_t *s_gpio;
// 记录当前已打开的格式,用于判断"要不要 close 重开"(见头文件里的坑说明)。
static uint32_t s_hz;
static uint8_t  s_bits, s_ch;
static bool     s_opened;
static bool     s_sleeping;
static bool     s_initialized;
static esp_err_t s_sleep_result;
static bool     s_codec_release_failed;
static uint8_t  s_volume;
static int      s_io_error;
// esp_codec_dev_close() 正常会关掉两路。只在未打开过或关闭失败时显式兜底，
// 避免对 READY 通道重复调用 disable，产生错误日志。
static bool     s_i2s_stopped = true;

// esp_codec_dev 1.6.2 discards some control/data interface errors. Remember the
// first one at the public interface boundary. Do not inspect private state.
static int audio_track_error(int result) {
    if (result != ESP_CODEC_DEV_OK && s_io_error == ESP_CODEC_DEV_OK) {
        s_io_error = result;
    }
    return result;
}

static bool audio_ctrl_is_open(const audio_codec_ctrl_if_t *ctrl) {
    (void)ctrl;
    return s_ctrl && s_ctrl->is_open(s_ctrl);
}

static int audio_ctrl_read(const audio_codec_ctrl_if_t *ctrl, int reg,
                           int reg_len, void *data, int data_len) {
    (void)ctrl;
    return audio_track_error(s_ctrl->read_reg(s_ctrl, reg, reg_len, data, data_len));
}

static int audio_ctrl_write(const audio_codec_ctrl_if_t *ctrl, int reg,
                            int reg_len, void *data, int data_len) {
    (void)ctrl;
    return audio_track_error(s_ctrl->write_reg(s_ctrl, reg, reg_len, data, data_len));
}

static int audio_ctrl_info(const audio_codec_ctrl_if_t *ctrl,
                           audio_codec_ctrl_info_t *info) {
    (void)ctrl;
    return audio_track_error(s_ctrl->get_info(s_ctrl, info));
}

static const audio_codec_ctrl_if_t s_checked_ctrl = {
    .is_open = audio_ctrl_is_open, .read_reg = audio_ctrl_read,
    .write_reg = audio_ctrl_write, .get_info = audio_ctrl_info,
};

static bool audio_data_is_open(const audio_codec_data_if_t *data) {
    (void)data;
    return s_data && s_data->is_open(s_data);
}

static int audio_data_enable(const audio_codec_data_if_t *data,
                             esp_codec_dev_type_t type, bool enable) {
    (void)data;
    // IN_OUT overwrites a failed TX result with the RX result in 1.6.2.
    // Enable TX first (master clock), disable RX first (no deferred TX stop).
    esp_codec_dev_type_t first = enable ? ESP_CODEC_DEV_TYPE_OUT : ESP_CODEC_DEV_TYPE_IN;
    esp_codec_dev_type_t last = enable ? ESP_CODEC_DEV_TYPE_IN : ESP_CODEC_DEV_TYPE_OUT;
    int result = ESP_CODEC_DEV_OK;
    if (type & first) result = audio_track_error(s_data->enable(s_data, first, enable));
    if (type & last) {
        int next = audio_track_error(s_data->enable(s_data, last, enable));
        if (result == ESP_CODEC_DEV_OK) result = next;
    }
    if (type == ESP_CODEC_DEV_TYPE_IN_OUT) {
        s_i2s_stopped = !enable && result == ESP_CODEC_DEV_OK;
    }
    return result;
}

static int audio_data_set_fmt(const audio_codec_data_if_t *data,
                              esp_codec_dev_type_t type,
                              esp_codec_dev_sample_info_t *fs) {
    (void)data;
    if (type != ESP_CODEC_DEV_TYPE_IN_OUT) return ESP_CODEC_DEV_NOT_SUPPORT;
    // Configure directions separately so a failed TX configuration cannot be
    // hidden by a successful RX configuration. Keep TX enabled while configuring
    // RX: the dependency otherwise reconfigures/restarts TX a second time.
    int result = audio_track_error(s_data->set_fmt(s_data, ESP_CODEC_DEV_TYPE_OUT, fs));
    if (result != ESP_CODEC_DEV_OK) return result;
    result = audio_track_error(s_data->enable(s_data, ESP_CODEC_DEV_TYPE_OUT, true));
    if (result == ESP_CODEC_DEV_OK) {
        result = audio_track_error(s_data->set_fmt(s_data, ESP_CODEC_DEV_TYPE_IN, fs));
    }
    int stopped = audio_track_error(s_data->enable(s_data, ESP_CODEC_DEV_TYPE_OUT, false));
    return result == ESP_CODEC_DEV_OK ? stopped : result;
}

static int audio_data_read(const audio_codec_data_if_t *data, uint8_t *pcm, int size) {
    (void)data;
    return s_data->read(s_data, pcm, size);
}

static int audio_data_write(const audio_codec_data_if_t *data, uint8_t *pcm, int size) {
    (void)data;
    return s_data->write(s_data, pcm, size);
}

static const audio_codec_data_if_t s_checked_data = {
    .is_open = audio_data_is_open, .enable = audio_data_enable,
    .set_fmt = audio_data_set_fmt, .read = audio_data_read, .write = audio_data_write,
};

#define AUDIO_DEFAULT_HZ   16000
#define AUDIO_DEFAULT_BITS 16
#define AUDIO_DEFAULT_CH   1
#define ES8311_SLEEP_ATTEMPTS 2
#define ES8311_SLEEP_RETRY_MS 5

// 不能只依赖 codec-dev 的 opened 标志。REG45=0x01 额外关闭
// BCLK/LRCK 内部上拉；驱动默认 suspend 会把它写回 0x00。
static const struct {
    uint8_t reg;
    uint8_t value;
} s_sleep_sequence[] = {
    {0x32, 0x00}, {0x17, 0x00}, {0x0E, 0xFF}, {0x12, 0x02},
    {0x14, 0x00}, {0x0D, 0xFA}, {0x15, 0x00}, {0x02, 0x10},
    {0x00, 0x00}, {0x00, 0x1F}, {0x01, 0x30}, {0x01, 0x00},
    {0x45, 0x01}, {0x0D, 0xFC}, {0x02, 0x00},
};

// REG0E bit7 是保留位，部分板卡写入 0xFF 读回 0x7F。
static const struct {
    uint8_t reg;
    uint8_t value;
    uint8_t mask;
} s_sleep_checks[] = {
    {0x00, 0x1F, 0xFF}, {0x01, 0x00, 0xFF}, {0x0D, 0xFC, 0xFF},
    {0x0E, 0x7F, 0x7F}, {0x12, 0x02, 0xFF}, {0x45, 0x01, 0xFF},
};

static esp_err_t es8311_force_sleep(void) {
    for (unsigned attempt = 0; attempt < ES8311_SLEEP_ATTEMPTS; attempt++) {
        if (attempt) vTaskDelay(pdMS_TO_TICKS(ES8311_SLEEP_RETRY_MS));
        bool valid = true;
        for (size_t i = 0; i < sizeof(s_sleep_sequence) / sizeof(s_sleep_sequence[0]); i++) {
            uint8_t value = s_sleep_sequence[i].value;
            if (s_ctrl->write_reg(s_ctrl, s_sleep_sequence[i].reg, 1, &value, 1) != ESP_CODEC_DEV_OK) {
                ESP_LOGE(TAG, "ES8311 suspend write failed REG%02X", s_sleep_sequence[i].reg);
                valid = false;
                break;
            }
        }
        if (!valid) continue;
        for (size_t i = 0; i < sizeof(s_sleep_checks) / sizeof(s_sleep_checks[0]); i++) {
            uint8_t actual = 0;
            int r = s_ctrl->read_reg(s_ctrl, s_sleep_checks[i].reg, 1, &actual, 1);
            if (r != ESP_CODEC_DEV_OK || (actual & s_sleep_checks[i].mask) != s_sleep_checks[i].value) {
                ESP_LOGE(TAG, "ES8311 suspend mismatch REG%02X value=0x%02X error=%d",
                         s_sleep_checks[i].reg, actual, r);
                valid = false;
                break;
            }
        }
        if (valid) return ESP_OK;
    }
    return ESP_FAIL;
}

static esp_err_t audio_disable_i2s_channels(void) {
    if (s_i2s_stopped) return ESP_OK;
    esp_err_t rx = s_rx ? i2s_channel_disable(s_rx) : ESP_OK;
    esp_err_t tx = s_tx ? i2s_channel_disable(s_tx) : ESP_OK;
    // READY 通道已经释放了 ESP_PM_APB_FREQ_MAX 锁。
    if (rx != ESP_OK && rx != ESP_ERR_INVALID_STATE) return rx;
    if (tx != ESP_OK && tx != ESP_ERR_INVALID_STATE) return tx;
    s_i2s_stopped = true;
    return ESP_OK;
}

// esp_codec_dev_open() 会先 disable 再重配 I2S；close 后通道处于 READY，
// 先 enable 一次可让下一次 open 的内部 disable 合法。
static esp_err_t audio_prepare_i2s_reopen(void) {
    if (!s_i2s_stopped) return ESP_OK;
    esp_err_t e = i2s_channel_enable(s_tx);
    if (e != ESP_OK) {
        ESP_LOGE(TAG, "I2S TX 恢复失败: %s", esp_err_to_name(e));
        return e;
    }
    s_i2s_stopped = false;
    e = i2s_channel_enable(s_rx);
    if (e != ESP_OK) {
        ESP_LOGE(TAG, "I2S RX 恢复失败: %s", esp_err_to_name(e));
        s_i2s_stopped = i2s_channel_disable(s_tx) == ESP_OK;
    }
    return e;
}

// esp_codec_dev 不拥有传入的接口和 I2S channel；失败回滚必须按依赖逆序逐一释放。
static void audio_delete_codec(void) {
    if (s_dev) {
        esp_codec_dev_delete(s_dev);
        s_dev = NULL;
    }
    if (s_codec) {
        // The dependency frees the interface even when close() fails (for
        // example, a reference-manager lock timeout). Its shared reference may
        // then survive: rebuilding could silently skip hardware initialization.
        // Such an unrecoverable release error needs a reboot, never a false OK.
        int result = audio_codec_delete_codec_if(s_codec);
        if (result != ESP_CODEC_DEV_OK) {
            s_codec_release_failed = true;
            audio_track_error(result);
            ESP_LOGE(TAG, "ES8311 codec 释放失败，需重启恢复: %d", result);
        }
        s_codec = NULL;
    }
    s_opened = false;
}

static void audio_cleanup(void) {
    audio_delete_codec();
    if (s_gpio) {
        audio_codec_delete_gpio_if(s_gpio);
        s_gpio = NULL;
    }
    if (s_data) {
        audio_codec_delete_data_if(s_data);
        s_data = NULL;
    }
    (void)audio_disable_i2s_channels();
    if (s_rx) {
        esp_err_t e = i2s_del_channel(s_rx);
        if (e == ESP_OK) s_rx = NULL;
        else ESP_LOGE(TAG, "I2S RX 回滚失败: %s", esp_err_to_name(e));
    }
    if (s_tx) {
        esp_err_t e = i2s_del_channel(s_tx);
        if (e == ESP_OK) s_tx = NULL;
        else ESP_LOGE(TAG, "I2S TX 回滚失败: %s", esp_err_to_name(e));
    }
    if (s_ctrl) {
        audio_codec_delete_ctrl_if(s_ctrl);
        s_ctrl = NULL;
    }
    s_opened = false;
    s_sleeping = false;
    s_initialized = false;
    s_sleep_result = ESP_OK;
    s_volume = 0;
    s_hz = 0;
    s_bits = 0;
    s_ch = 0;
}

static esp_err_t i2s_full_duplex_init(void) {
    i2s_chan_config_t chan = {
        .id = BSP_I2S_PORT,
        .role = I2S_ROLE_MASTER,
        .dma_desc_num = 6,
        .dma_frame_num = 240,
        .auto_clear_after_cb = true,
        .auto_clear_before_cb = false,
        .intr_priority = 0,
    };
    esp_err_t e = i2s_new_channel(&chan, &s_tx, &s_rx);
    if (e != ESP_OK) { ESP_LOGE(TAG, "i2s_new_channel 失败: %s", esp_err_to_name(e)); return e; }

    // 这里的采样率只用于建通道;实际速率由 esp_codec_dev_open() 按需重配。
    i2s_std_config_t std = {
        .clk_cfg = {
            .sample_rate_hz = 16000,
            .clk_src = I2S_CLK_SRC_DEFAULT,
            .ext_clk_freq_hz = 0,
            .mclk_multiple = I2S_MCLK_MULTIPLE_256,
        },
        .slot_cfg = {
            .data_bit_width = I2S_DATA_BIT_WIDTH_16BIT,
            .slot_bit_width = I2S_SLOT_BIT_WIDTH_AUTO,
            .slot_mode = I2S_SLOT_MODE_STEREO,
            .slot_mask = I2S_STD_SLOT_BOTH,
            .ws_width = I2S_DATA_BIT_WIDTH_16BIT,
            .ws_pol = false,
            .bit_shift = true,
            .left_align = true,
            .big_endian = false,
            .bit_order_lsb = false,
        },
        .gpio_cfg = {
            .mclk = BSP_I2S_MCLK, .bclk = BSP_I2S_BCLK, .ws = BSP_I2S_WS,
            .dout = BSP_I2S_DOUT, .din = BSP_I2S_DIN,
            .invert_flags = { .mclk_inv = false, .bclk_inv = false, .ws_inv = false },
        },
    };
    if ((e = i2s_channel_init_std_mode(s_tx, &std)) != ESP_OK) {
        ESP_LOGE(TAG, "i2s tx 初始化失败: %s", esp_err_to_name(e)); return e;
    }
    if ((e = i2s_channel_init_std_mode(s_rx, &std)) != ESP_OK) {
        ESP_LOGE(TAG, "i2s rx 初始化失败: %s", esp_err_to_name(e)); return e;
    }
    return audio_prepare_i2s_reopen();
}

static esp_err_t audio_create_codec(void) {
    if (s_codec_release_failed) return ESP_ERR_INVALID_STATE;
    s_io_error = ESP_CODEC_DEV_OK;
    s_codec = es8311_codec_new(&(es8311_codec_cfg_t){
        .ctrl_if = &s_checked_ctrl,
        .gpio_if = s_gpio,
        .codec_mode = ESP_CODEC_DEV_WORK_MODE_BOTH,
        .pa_pin = BSP_I2S_PA_CTRL,
        .pa_reverted = false,
        .master_mode = false,          // MCU I2S 为 master,codec 为 slave
        .use_mclk = true,
        .hw_gain = { .pa_voltage = 5.0f, .codec_dac_voltage = 3.3f },
        // ⚠ 单声道纯麦克风录音必须为 true。false 会让驱动写 REG44=0x58 进入
        //   ADCL+DACR 参考模式,单声道读到的那一路是 DAC 参考 → 【录音恒为 0】。
        .no_dac_ref = true,
    });
    if (!s_codec || s_io_error != ESP_CODEC_DEV_OK) {
        ESP_LOGE(TAG, "es8311_codec_new 失败: %d", s_io_error);
        audio_delete_codec();
        return ESP_FAIL;
    }
    s_dev = esp_codec_dev_new(&(esp_codec_dev_cfg_t){
        .dev_type = ESP_CODEC_DEV_TYPE_IN_OUT,
        .codec_if = s_codec,
        .data_if = &s_checked_data,
    });
    if (!s_dev) {
        audio_delete_codec();
        return ESP_ERR_NO_MEM;
    }
    return ESP_OK;
}

esp_err_t bsp_audio_init(void) {
    if (s_codec_release_failed) return ESP_ERR_INVALID_STATE;
    if (s_initialized) return ESP_OK;
    if (s_tx || s_rx || s_ctrl || s_data || s_codec || s_gpio) {
        ESP_LOGE(TAG, "上次音频初始化回滚不完整，拒绝覆盖仍存活的资源句柄");
        return ESP_ERR_INVALID_STATE;
    }

    esp_err_t e = bsp_i2c_init();
    if (e != ESP_OK) return e;

    s_ctrl = audio_codec_new_i2c_ctrl(&(audio_codec_i2c_cfg_t){
        .port = BSP_I2C_PORT,
        .addr = BSP_I2C_ES8311_ADDR << 1,   // 该接口要 8 位地址形式
        .bus_handle = bsp_i2c_bus(),
    });
    if (!s_ctrl) {
        ESP_LOGE(TAG, "ES8311 控制口创建失败 —— 用 bsp_i2c_scan() 确认 0x%02X 是否应答;"
                      "检查 SDA=GPIO%d / SCL=GPIO%d 接线与 codec 供电",
                 BSP_I2C_ES8311_ADDR, BSP_I2C_SDA, BSP_I2C_SCL);
        return ESP_FAIL;
    }

    if ((e = i2s_full_duplex_init()) != ESP_OK) goto fail;

    s_data = audio_codec_new_i2s_data(&(audio_codec_i2s_cfg_t){
        .port = BSP_I2S_PORT, .tx_handle = s_tx, .rx_handle = s_rx,
    });
    if (!s_data) { ESP_LOGE(TAG, "I2S 数据口创建失败"); e = ESP_ERR_NO_MEM; goto fail; }

    s_gpio = audio_codec_new_gpio();
    if (!s_gpio) { ESP_LOGE(TAG, "codec GPIO 接口创建失败"); e = ESP_ERR_NO_MEM; goto fail; }

    if ((e = audio_create_codec()) != ESP_OK) goto fail;

    s_initialized = true;
    ESP_LOGI(TAG, "ES8311 就绪");
    return ESP_OK;

fail:
    audio_delete_codec();
    if (s_ctrl) (void)es8311_force_sleep();
    audio_cleanup();
    return e;
}

esp_err_t bsp_audio_set_format(uint32_t hz, uint8_t bits, uint8_t ch) {
    if (!s_initialized) return ESP_ERR_INVALID_STATE;
    if (s_sleeping) return ESP_ERR_INVALID_STATE;
    if (s_opened && s_hz == hz && s_bits == bits && s_ch == ch) return ESP_OK;   // 同格式复用

    esp_err_t e = ESP_FAIL;
    s_io_error = ESP_CODEC_DEV_OK;
    if (s_opened) audio_delete_codec();
    if (s_io_error != ESP_CODEC_DEV_OK) goto fail;
    // 初次打开时两路已由初始化启动。唤醒、切换格式和失败重试时，
    // 先确认两路已停止，再重建 codec，防止复用只启动了一路的状态。
    if (!s_dev) {
        e = audio_disable_i2s_channels();
        if (e != ESP_OK) goto fail;
        e = audio_prepare_i2s_reopen();
        if (e != ESP_OK) goto fail;
        e = audio_create_codec();
        if (e != ESP_OK) goto fail;
    }
    s_io_error = ESP_CODEC_DEV_OK;

    esp_codec_dev_sample_info_t fs = {
        .bits_per_sample = bits,
        .channel = ch,
        .channel_mask = ESP_CODEC_DEV_MAKE_CHANNEL_MASK(0),
        .sample_rate = hz,
        .mclk_multiple = 0,          // 0 → 驱动按默认 256xfs 取 MCLK
    };
    int r = esp_codec_dev_open(s_dev, &fs);
    if (r != ESP_CODEC_DEV_OK || s_io_error != ESP_CODEC_DEV_OK) {
        ESP_LOGE(TAG, "esp_codec_dev_open 失败: %d interface=%d", r, s_io_error);
        e = ESP_FAIL;
        goto fail;
    }

    // ⚠ open 之后【不要】手动覆写 ES8311 的时钟分频寄存器(REG01~06):
    //   驱动已按采样率与 MCLK 精确算好,覆写会导致 ADC/DAC 时序错乱、录音回放全是杂音。
    //   这里只恢复麦克风模拟 PGA 增益和播放音量。
    r = esp_codec_dev_set_in_gain(s_dev, 30.0f);
    if (r == ESP_CODEC_DEV_OK) r = esp_codec_dev_set_out_vol(s_dev, s_volume);
    if (r != ESP_CODEC_DEV_OK || s_io_error != ESP_CODEC_DEV_OK) {
        e = ESP_FAIL;
        goto fail;
    }

    s_opened = true; s_hz = hz; s_bits = bits; s_ch = ch;
    ESP_LOGI(TAG, "codec 打开 %luHz/%ubit/%uch", (unsigned long)hz, bits, ch);
    return ESP_OK;

fail:
    // A failed open can already have set codec-dev's opened flags and the
    // ES8311 enabled/reference state. Recreate through public APIs next time.
    audio_delete_codec();
    (void)es8311_force_sleep();
    (void)audio_disable_i2s_channels();
    return e == ESP_OK ? ESP_FAIL : e;
}

esp_err_t bsp_audio_sleep(void) {
    if (!s_initialized) return ESP_OK;
    if (s_sleeping) return s_sleep_result;

    esp_err_t first_error = ESP_OK;
    // Drop stale enabled/opened state, even if suspend fails. Deletion may write
    // the dependency's weaker suspend sequence, so force-sleep MUST run last.
    // Only codec objects are released: I2C bus and I2S channels remain owned.
    s_io_error = ESP_CODEC_DEV_OK;
    audio_delete_codec();
    if (s_io_error != ESP_CODEC_DEV_OK) first_error = ESP_FAIL;

    esp_err_t e = es8311_force_sleep();
    if (e != ESP_OK && first_error == ESP_OK) first_error = e;

    e = audio_disable_i2s_channels();
    if (e != ESP_OK && first_error == ESP_OK) first_error = e;
    s_sleeping = true;
    s_sleep_result = first_error;
    return first_error;
}

esp_err_t bsp_audio_wake(void) {
    if (!s_initialized) return ESP_ERR_INVALID_STATE;
    if (!s_sleeping) return s_opened ? ESP_OK : ESP_ERR_INVALID_STATE;

    // 允许内部格式设置重新 open codec；失败时再次 close，避免留下半唤醒状态。
    s_sleeping = false;
    esp_err_t e = bsp_audio_set_format(s_hz ? s_hz : AUDIO_DEFAULT_HZ,
                             s_bits ? s_bits : AUDIO_DEFAULT_BITS,
                             s_ch ? s_ch : AUDIO_DEFAULT_CH);
    if (e != ESP_OK) {
        s_opened = false;
        s_sleeping = true;
        s_sleep_result = e;
        ESP_LOGE(TAG, "ES8311 唤醒失败: %s", esp_err_to_name(e));
        return e;
    }

    s_sleep_result = ESP_OK;
    return ESP_OK;
}

esp_err_t bsp_audio_write(const void *pcm, size_t bytes) {
    if (!s_dev || !s_opened || s_sleeping) return ESP_ERR_INVALID_STATE;
    return esp_codec_dev_write(s_dev, (void *)pcm, bytes) == 0 ? ESP_OK : ESP_FAIL;
}

esp_err_t bsp_audio_read(void *pcm, size_t bytes) {
    if (!s_dev || !s_opened || s_sleeping) return ESP_ERR_INVALID_STATE;
    return esp_codec_dev_read(s_dev, pcm, bytes) == 0 ? ESP_OK : ESP_FAIL;
}

void bsp_audio_set_volume(uint8_t percent) {
    s_volume = percent > 100 ? 100 : percent;
    if (s_dev && s_opened && !s_sleeping) esp_codec_dev_set_out_vol(s_dev, s_volume);
}
