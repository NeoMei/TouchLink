#pragma once

#include <stddef.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*cmd_log_cb_t)(const char *summary);

/** Start FreeRTOS worker task that processes BLE/UI HID commands asynchronously */
esp_err_t cmd_engine_init(cmd_log_cb_t log_cb);

/** Enqueue a JSON or shorthand text command (safe from BLE or LVGL tasks) */
esp_err_t cmd_engine_enqueue(const char *cmd_str, size_t len);

/** Immediate emergency stop: abort running macro, flush queue, release all HID inputs */
void cmd_engine_emergency_stop(void);

#ifdef __cplusplus
}
#endif
