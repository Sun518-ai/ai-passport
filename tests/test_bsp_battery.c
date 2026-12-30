// Test the actual CW2017 driver with an in-memory I2C device.
#ifdef NDEBUG
#undef NDEBUG
#endif
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "bsp_i2c.h"
#include "esp_log.h"

// Only the I2C master calls and warning log are missing from audio_stubs.
#define ESP_ERR_NOT_FOUND 0x105
#define ESP_LOGW(tag, ...) do { ++s_warnings; ESP_LOGE(tag, __VA_ARGS__); } while (0)
#define I2C_ADDR_BIT_LEN_7 7
typedef uint8_t *i2c_master_dev_handle_t;
typedef struct {
    int dev_addr_length;
    uint16_t device_address;
    uint32_t scl_speed_hz;
} i2c_device_config_t;

static uint8_t s_registers[256];
static bool s_attached, s_fail_write;
static int s_fail_read = -1;
static esp_err_t s_bus_error, s_add_error;
static unsigned s_bus_inits, s_adds, s_removes, s_writes, s_reads, s_warnings;

esp_err_t bsp_i2c_init(void) {
    ++s_bus_inits;
    return s_bus_error;
}

void *bsp_i2c_bus(void) {
    return s_registers;
}

static esp_err_t i2c_master_bus_add_device(void *bus, const i2c_device_config_t *config,
                                           i2c_master_dev_handle_t *dev) {
    assert(bus == bsp_i2c_bus() && !s_attached);
    assert(config->dev_addr_length == I2C_ADDR_BIT_LEN_7);
    assert(config->device_address == 0x63 && config->scl_speed_hz == 100000);
    ++s_adds;
    if (s_add_error != ESP_OK) return s_add_error;
    *dev = s_registers;
    s_attached = true;
    return ESP_OK;
}

static esp_err_t i2c_master_bus_rm_device(i2c_master_dev_handle_t dev) {
    assert(dev == s_registers && s_attached);
    ++s_removes;
    s_attached = false;
    return ESP_OK;
}

static esp_err_t i2c_master_transmit_receive(i2c_master_dev_handle_t dev, const uint8_t *addr,
                                           size_t addr_len, uint8_t *out, size_t len, int timeout) {
    assert(dev == s_registers && s_attached && addr_len == 1 && timeout == 100);
    assert(*addr + len <= sizeof(s_registers));
    assert(len == ((*addr == 0x02 || *addr == 0x04) ? 2U : 1U));
    ++s_reads;
    if (*addr == s_fail_read) return ESP_FAIL;
    memcpy(out, &s_registers[*addr], len);
    return ESP_OK;
}

static esp_err_t i2c_master_transmit(i2c_master_dev_handle_t dev, const uint8_t *bytes,
                                    size_t len, int timeout) {
    assert(dev == s_registers && s_attached && timeout == 100);
    // Only an explicit wake is allowed. Never overwrite the profile or its flag.
    assert(len == 2 && bytes[0] == 0x08 && bytes[1] == 0);
    assert((s_registers[0x08] & 0xf0) != 0);
    ++s_writes;
    if (s_fail_write) return ESP_FAIL;
    s_registers[0x08] = bytes[1];
    return ESP_OK;
}

#include "../components/bsp/src/bsp_battery.c"

static void test_init_failures(void) {
    assert(bsp_battery_soc() == -1 && bsp_battery_mv() == -1 && s_reads == 0);
    s_bus_error = ESP_FAIL;
    assert(bsp_battery_init() == ESP_FAIL && s_adds == 0);
    s_bus_error = ESP_OK;
    s_add_error = ESP_ERR_NO_MEM;
    assert(bsp_battery_init() == ESP_ERR_NO_MEM && !s_attached && s_reads == 0);
    s_add_error = ESP_OK;

    s_fail_read = 0x00;
    assert(bsp_battery_init() == ESP_ERR_NOT_FOUND && s_removes == 1 && !s_dev);
    s_fail_read = 0x08;
    assert(bsp_battery_init() == ESP_FAIL && s_removes == 2 && !s_dev && s_writes == 0);
    s_fail_read = -1;
    s_registers[0x08] = 0xf0;
    s_fail_write = true;
    assert(bsp_battery_init() == ESP_FAIL && s_removes == 3 && !s_dev && s_writes == 1);
    assert(bsp_battery_soc() == -1 && bsp_battery_mv() == -1);
    s_fail_write = false;
}

static void test_modes(void) {
    const struct { uint8_t mode, alert; bool wake; } cases[] = {
        {0xf0, 0x80, true}, {0x30, 0x00, true}, {0x00, 0x80, false},
        {0x00, 0x00, false}, {0x03, 0x00, false},
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        unsigned writes = s_writes;
        s_registers[0x08] = cases[i].mode;
        s_registers[0x0b] = cases[i].alert;
        assert(bsp_battery_init() == ESP_OK);
        assert(s_writes == writes + (cases[i].wake ? 1U : 0U));
        assert(s_registers[0x08] == (cases[i].wake ? 0 : cases[i].mode));
        unsigned inits = s_bus_inits, reads = s_reads;
        assert(bsp_battery_init() == ESP_OK && s_bus_inits == inits && s_reads == reads);
        // Simulate a new boot between scenarios. The BSP owns a singleton handle.
        assert(i2c_master_bus_rm_device(s_dev) == ESP_OK);
        s_dev = NULL;
    }
    s_fail_read = 0x0b; // Diagnostic metadata is optional.
    s_registers[0x08] = 0;
    assert(bsp_battery_init() == ESP_OK && s_attached);
    s_fail_read = -1;
}

static void test_samples(void) {
    unsigned writes = s_writes;
    s_registers[0x05] = 0xff; // Fractional SOC must not round up.
    const uint8_t samples[] = {0, 37, 100, 101, 0xfe, 0xff};
    for (size_t i = 0; i < sizeof(samples); ++i) {
        s_registers[0x04] = samples[i];
        assert(bsp_battery_soc() == (samples[i] <= 100 ? samples[i] : -1));
    }
    unsigned warnings = s_warnings;
    assert(bsp_battery_soc() == -1 && s_warnings == warnings);
    s_fail_read = 0x04;
    assert(bsp_battery_soc() == -1 && s_warnings == warnings + 1);
    assert(bsp_battery_soc() == -1 && s_warnings == warnings + 1);
    s_fail_read = -1;
    s_registers[0x04] = 0;
    assert(bsp_battery_soc() == 0);

    // VCELL is big-endian, with 14 meaningful bits at 312.5 microvolts/LSB.
    const struct { uint16_t raw; int mv; } voltages[] = {
        {0, 0}, {3, 0}, {4, 1}, {11840, 3700}, {13440, 4200}, {0xffff, 5119},
    };
    for (size_t i = 0; i < sizeof(voltages) / sizeof(voltages[0]); ++i) {
        s_registers[0x02] = (uint8_t)(voltages[i].raw >> 8);
        s_registers[0x03] = (uint8_t)voltages[i].raw;
        assert(bsp_battery_mv() == voltages[i].mv);
    }
    s_fail_read = 0x02;
    assert(bsp_battery_mv() == -1 && bsp_battery_soc() == 0);
    s_fail_read = -1;
    assert(bsp_battery_mv() == 5119 && s_writes == writes);
}

int main(void) {
    test_init_failures();
    test_modes();
    test_samples();
    puts("CW2017 initialization, samples and I2C fault tests: PASS");
    return 0;
}
