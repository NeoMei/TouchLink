#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*cmd_log_cb_t)(const char *summary);

typedef struct {
    bool ok;
    char err[32];
} cmd_exec_result_t;

typedef struct {
    bool active;
    uint32_t executed_ok;
    uint32_t executed_err;
    uint32_t aborted_count;
    uint32_t max_exec_us;
    int64_t last_active_us;
} cmd_engine_stats_t;

/** Start FreeRTOS worker task that processes BLE/UI/WS HID commands asynchronously */
esp_err_t cmd_engine_init(cmd_log_cb_t log_cb);

/** Enqueue a JSON or shorthand text command (safe from BLE or LVGL tasks) */
esp_err_t cmd_engine_enqueue(const char *cmd_str, size_t len);

/** Enqueue a command and wait for REAL completion status (used by ws_direct for truthful RPC replies) */
esp_err_t cmd_engine_exec_sync(const char *cmd_str, size_t len, uint32_t timeout_ms, cmd_exec_result_t *out_res);

/** True while an HID gesture/command is executing or within the 2.4GHz radio post-gesture guard window */
bool cmd_engine_is_busy(void);

/** Snapshot runtime execution counters and peak latency */
void cmd_engine_get_stats(cmd_engine_stats_t *out);

/** Monotonic abort generation counter (incremented on every emergency stop) */
uint32_t cmd_engine_get_abort_gen(void);

/** Immediate emergency stop: increment abort gen, flush queue, release all HID inputs */
void cmd_engine_emergency_stop(void);

#ifdef __cplusplus
}
#endif
