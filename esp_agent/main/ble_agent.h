#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef enum {
    BLE_AGENT_STATE_INIT = 0,
    BLE_AGENT_STATE_ADVERTISING,
    BLE_AGENT_STATE_CONNECTED,
    BLE_AGENT_STATE_HID_READY,
} ble_agent_state_t;

typedef void (*ble_agent_rx_cb_t)(const char *data, size_t len);
typedef void (*ble_agent_state_cb_t)(ble_agent_state_t state, const char *peer_addr);

/**
 * Initialize NimBLE composite peripheral:
 *  - BLE HID (Keyboard + Relative Mouse + Consumer Control)
 *  - Device Info Service + Battery Service
 *  - Custom Nordic UART GATT Command Service (RX write, TX notify)
 */
esp_err_t ble_agent_init(ble_agent_rx_cb_t rx_cb, ble_agent_state_cb_t state_cb);

ble_agent_state_t ble_agent_get_state(void);
bool ble_agent_is_connected(void);
bool ble_agent_is_hid_ready(void);
bool ble_agent_is_touch_ready(void);
/** True when the TouchLink mobile app is actively subscribed to NUS GATT */
bool ble_agent_is_app_connected(void);

/** Single contact slot for multi-touch digitizer reports */
typedef struct {
    bool down;
    uint8_t id;   /* contact identifier (0 or 1) */
    uint16_t x;   /* 0..32767 */
    uint16_t y;   /* 0..32767 */
} ble_touch_contact_t;

/** Low-level BLE HID report senders */
esp_err_t ble_agent_send_mouse(uint8_t buttons, int8_t dx, int8_t dy, int8_t wheel);
esp_err_t ble_agent_send_keyboard(uint8_t modifier, const uint8_t keys[6]);
esp_err_t ble_agent_send_consumer(uint16_t usage);
/** Single-finger absolute touchscreen digitizer report: x, y in 0..32767 */
esp_err_t ble_agent_send_touch(bool down, uint16_t x, uint16_t y);
/** Multi-touch (up to 2 concurrent contacts) absolute digitizer report with Scan Time */
esp_err_t ble_agent_send_multitouch(const ble_touch_contact_t *contacts, uint8_t count);
void ble_agent_release_all(void);

/** Send UTF-8/JSON response over custom GATT TX characteristic */
esp_err_t ble_agent_tx_notify(const char *msg);

/** Update reported BLE Battery Service percentage (0..100) */
void ble_agent_set_battery_level(uint8_t level);

/** Disconnect active peer (if any), clear all stored bonds, and restart advertising */
esp_err_t ble_agent_clear_bonds(void);

/** Format this device's Bluetooth MAC address as "XX:XX:XX:XX:XX:XX" */
void ble_agent_get_mac_str(char *out, size_t len);

#ifdef __cplusplus
}
#endif
