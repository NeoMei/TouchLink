#pragma once

#include <stdbool.h>
#include <stdint.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    bool active;
    uint32_t flushes_copied;
    uint32_t stripes_sent;
    uint32_t wire_bytes;
    uint32_t usb_stalls;
    uint32_t copy_max_us;
    uint32_t unchanged_rows;
} screen_mirror_stats_t;

/**
 * Initialize non-blocking USB-Serial/JTAG transport and idle mirror worker.
 * Allocates zero framebuffers and hooks zero LVGL callbacks until a host viewer
 * activates a 5-second lease via `screen_mirror_enable(true)`.
 */
esp_err_t screen_mirror_init(void);

/** Renew 5s viewer lease (`on=true`) or release mirror buffers (`on=false`) */
void screen_mirror_enable(bool on);

/** Request full cached screen resend on next 40ms worker pass */
void screen_mirror_request_keyframe(void);

/** Snapshot current mirror telemetry */
void screen_mirror_get_stats(screen_mirror_stats_t *out);
void screen_mirror_log_status(void);

/**
 * Capture one atomic lossless RGB565 frame into temporary PSRAM and emit
 * base64 lines (`LVGL_BEGIN <w> <h>` ... `LVGL_END`) over stdout/USB.
 */
esp_err_t screen_mirror_capture_screenshot(void);

#ifdef __cplusplus
}
#endif
