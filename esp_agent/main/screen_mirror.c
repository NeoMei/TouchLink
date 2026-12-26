#include "screen_mirror.h"
#include "tl_core.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "driver/usb_serial_jtag.h"
#include "driver/usb_serial_jtag_vfs.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "lvgl.h"
#include "mbedtls/base64.h"

static const char *TAG = "screen_mirror";

#define MIRROR_WIDTH       ((uint16_t)BSP_LCD_H_RES) /* 240 */
#define MIRROR_HEIGHT      ((uint16_t)BSP_LCD_V_RES) /* 284 */
#define MIRROR_ROWS        TL_MIRROR_ROWS_PER_STRIPE /* 16 */
#define MIRROR_STRIPES     ((MIRROR_HEIGHT + MIRROR_ROWS - 1U) / MIRROR_ROWS) /* 18 (last=12 rows) */
#define MIRROR_MAX_STRIPE  ((size_t)MIRROR_WIDTH * (size_t)MIRROR_ROWS * 2U)
#define MIRROR_LEASE_MS    5000U

static portMUX_TYPE s_mirror_mux = portMUX_INITIALIZER_UNLOCKED;
static volatile bool s_wanted = false;
static volatile bool s_force_key = false;
static volatile bool s_running = false;
static volatile uint32_t s_heartbeat_ms = 0;

static uint32_t s_copied = 0;
static uint32_t s_sent = 0;
static uint32_t s_wire_bytes = 0;
static uint32_t s_stalled = 0;
static uint32_t s_copy_max_us = 0;
static uint32_t s_unchanged_rows = 0;

static uint8_t *s_shadow = NULL;
static uint8_t *s_stripe_buf = NULL;
static uint8_t *s_rle_buf = NULL;
static bool s_dirty[MIRROR_STRIPES] = {0};
static bool s_capturing = false;
static lv_display_t *s_disp = NULL;
static uint32_t s_seq = 0;
static size_t s_burst_bytes = 0;
static uint32_t s_last_yield_ms = 0;
static SemaphoreHandle_t s_snap_mux = NULL;

static inline uint32_t now_ms(void)
{
    return (uint32_t)(esp_timer_get_time() / 1000LL);
}

static bool is_leased(void)
{
    return s_wanted && ((uint32_t)(now_ms() - s_heartbeat_ms) < MIRROR_LEASE_MS);
}

static uint16_t stripe_row_count(unsigned stripe_idx)
{
    uint16_t y = (uint16_t)(stripe_idx * MIRROR_ROWS);
    if (y >= MIRROR_HEIGHT) return 0;
    uint16_t rem = (uint16_t)(MIRROR_HEIGHT - y);
    return rem < MIRROR_ROWS ? rem : MIRROR_ROWS;
}

static void on_lvgl_flush_start(lv_event_t *e)
{
    if (!s_capturing || !s_shadow || !s_disp) return;
    int64_t t0_us = esp_timer_get_time();

    lv_area_t *param_area = (lv_area_t *)lv_event_get_param(e);
    if (!param_area) return;
    lv_area_t area = *param_area;
    area.x1 -= lv_display_get_offset_x(s_disp);
    area.x2 -= lv_display_get_offset_x(s_disp);
    area.y1 -= lv_display_get_offset_y(s_disp);
    area.y2 -= lv_display_get_offset_y(s_disp);

    const lv_draw_buf_t *buf = lv_display_get_buf_active(s_disp);
    int32_t w = lv_area_get_width(&area);
    int32_t h = lv_area_get_height(&area);

    /* LV_EVENT_FLUSH_START runs right before esp_lvgl_port swaps RGB565 bytes for ST7789,
     * so buf->data contains clean little-endian RGB565 pixels with zero extra render work. */
    if (!buf || buf->header.cf != LV_COLOR_FORMAT_RGB565 ||
        area.x1 < 0 || area.y1 < 0 ||
        area.x2 >= (int32_t)MIRROR_WIDTH || area.y2 >= (int32_t)MIRROR_HEIGHT ||
        w <= 0 || h <= 0 ||
        (int32_t)buf->header.w != w || (int32_t)buf->header.h != h) {
        return;
    }

    uint32_t local_unchanged = 0;
    for (int32_t row = 0; row < h; row++) {
        uint8_t *dst = s_shadow + (((size_t)(area.y1 + row) * MIRROR_WIDTH + (size_t)area.x1) * 2U);
        const uint8_t *src = buf->data + ((size_t)row * buf->header.stride);
        size_t row_bytes = (size_t)w * 2U;
        if (memcmp(dst, src, row_bytes) == 0) {
            local_unchanged++;
            continue;
        }
        memcpy(dst, src, row_bytes);
        s_dirty[(area.y1 + row) / (int32_t)MIRROR_ROWS] = true;
    }

    uint32_t elapsed_us = (uint32_t)(esp_timer_get_time() - t0_us);
    portENTER_CRITICAL(&s_mirror_mux);
    s_copied++;
    s_unchanged_rows += local_unchanged;
    if (elapsed_us > s_copy_max_us) s_copy_max_us = elapsed_us;
    portEXIT_CRITICAL(&s_mirror_mux);
}

static bool mirror_begin(void)
{
    size_t frame_bytes = (size_t)MIRROR_WIDTH * (size_t)MIRROR_HEIGHT * 2U;
    s_shadow = (uint8_t *)heap_caps_calloc(1, frame_bytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    s_stripe_buf = (uint8_t *)heap_caps_malloc(MIRROR_MAX_STRIPE, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    s_rle_buf = (uint8_t *)heap_caps_malloc(MIRROR_MAX_STRIPE, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!s_shadow || !s_stripe_buf || !s_rle_buf) {
        return false;
    }

    if (!bsp_display_lock(50)) {
        return false;
    }
    s_disp = lv_display_get_default();
    bool ok = (s_disp != NULL &&
               lv_display_get_horizontal_resolution(s_disp) == MIRROR_WIDTH &&
               lv_display_get_vertical_resolution(s_disp) == MIRROR_HEIGHT &&
               lv_display_get_color_format(s_disp) == LV_COLOR_FORMAT_RGB565);
    if (ok) {
        memset(s_dirty, 0, sizeof(s_dirty));
        s_force_key = true;
        uint32_t before = lv_display_get_event_count(s_disp);
        lv_display_add_event_cb(s_disp, on_lvgl_flush_start, LV_EVENT_FLUSH_START, NULL);
        s_capturing = (lv_display_get_event_count(s_disp) == before + 1U);
        if (s_capturing) {
            lv_obj_invalidate(lv_display_get_screen_active(s_disp));
        }
    }
    bsp_display_unlock();

    s_running = s_capturing;
    return s_capturing;
}

static void mirror_end(void)
{
    while (!bsp_display_lock(50)) {
        vTaskDelay(1);
    }
    if (s_capturing && s_disp) {
        lv_display_remove_event_cb_with_user_data(s_disp, on_lvgl_flush_start, NULL);
    }
    s_capturing = false;
    bsp_display_unlock();

    if (s_shadow) { heap_caps_free(s_shadow); s_shadow = NULL; }
    if (s_stripe_buf) { heap_caps_free(s_stripe_buf); s_stripe_buf = NULL; }
    if (s_rle_buf) { heap_caps_free(s_rle_buf); s_rle_buf = NULL; }
    s_running = false;
}

static bool send_stripe(unsigned stripe_idx)
{
    uint16_t rows = stripe_row_count(stripe_idx);
    if (rows == 0) return true;
    size_t raw_bytes = (size_t)MIRROR_WIDTH * (size_t)rows * 2U;
    size_t packed = tl_mirror_rle_rgb565(s_stripe_buf, raw_bytes, s_rle_buf, MIRROR_MAX_STRIPE);
    const uint8_t *payload = packed > 0 ? s_rle_buf : s_stripe_buf;
    size_t total_size = packed > 0 ? packed : raw_bytes;
    uint32_t seq_id = ++s_seq;

    uint8_t wire[TL_MIRROR_HEADER_BYTES + TL_MIRROR_CHUNK_BYTES + 16U];

    for (size_t offset = 0; offset < total_size;) {
        if (!is_leased()) return false;
        size_t chunk_len = total_size - offset;
        if (chunk_len > TL_MIRROR_CHUNK_BYTES) chunk_len = TL_MIRROR_CHUNK_BYTES;

        size_t wire_len = tl_mirror_frame_chunk(
            seq_id,
            MIRROR_WIDTH,
            MIRROR_HEIGHT,
            (uint16_t)(stripe_idx * MIRROR_ROWS),
            rows,
            packed > 0,
            (uint16_t)total_size,
            (uint16_t)offset,
            payload + offset,
            (uint16_t)chunk_len,
            wire,
            sizeof(wire));
        if (wire_len == 0) return false;

        uint32_t started = now_ms();
        while (usb_serial_jtag_write_bytes(wire, wire_len, 0) != (int)wire_len) {
            if (!is_leased() || (uint32_t)(now_ms() - started) >= 20U) {
                portENTER_CRITICAL(&s_mirror_mux);
                s_stalled++;
                portEXIT_CRITICAL(&s_mirror_mux);
                return false;
            }
            vTaskDelay(1);
        }

        s_burst_bytes += wire_len;
        if (s_burst_bytes >= 3U * TL_MIRROR_CHUNK_BYTES ||
            (uint32_t)(now_ms() - s_last_yield_ms) >= 5U) {
            vTaskDelay(1);
            s_burst_bytes = 0;
            s_last_yield_ms = now_ms();
        }
        portENTER_CRITICAL(&s_mirror_mux);
        s_wire_bytes += (uint32_t)wire_len;
        portEXIT_CRITICAL(&s_mirror_mux);
        offset += chunk_len;
    }

    portENTER_CRITICAL(&s_mirror_mux);
    s_sent++;
    portEXIT_CRITICAL(&s_mirror_mux);
    return true;
}

static void screen_mirror_worker(void *arg)
{
    (void)arg;
    while (1) {
        if (!is_leased()) {
            if (s_running) {
                if (s_snap_mux) xSemaphoreTake(s_snap_mux, portMAX_DELAY);
                mirror_end();
                if (s_snap_mux) xSemaphoreGive(s_snap_mux);
                ESP_LOGI(TAG, "Viewer lease expired -> PSRAM mirror buffers released");
            }
            vTaskDelay(pdMS_TO_TICKS(100));
            continue;
        }

        if (!s_running) {
            bool started = false;
            if (s_snap_mux) xSemaphoreTake(s_snap_mux, portMAX_DELAY);
            started = mirror_begin();
            if (!started) {
                mirror_end();
                s_wanted = false;
            }
            if (s_snap_mux) xSemaphoreGive(s_snap_mux);
            if (!started) {
                ESP_LOGW(TAG, "Screen mirror unavailable (display format or PSRAM)");
                vTaskDelay(pdMS_TO_TICKS(200));
                continue;
            }
            ESP_LOGI(TAG, "Screen mirror active (%ux%u, %u stripes)",
                     (unsigned)MIRROR_WIDTH, (unsigned)MIRROR_HEIGHT, (unsigned)MIRROR_STRIPES);
        }

        uint32_t pass_t0 = now_ms();
        if (s_force_key) {
            if (bsp_display_lock(10)) {
                memset(s_dirty, 1, sizeof(s_dirty));
                s_force_key = false;
                bsp_display_unlock();
            }
        }

        for (unsigned i = 0; i < MIRROR_STRIPES && is_leased(); i++) {
            bool ready = false;
            uint16_t rows = stripe_row_count(i);
            size_t row_bytes = (size_t)MIRROR_WIDTH * (size_t)rows * 2U;

            if (bsp_display_lock(2)) {
                ready = s_dirty[i] && s_shadow && s_stripe_buf;
                if (ready) {
                    memcpy(s_stripe_buf, s_shadow + ((size_t)i * MIRROR_MAX_STRIPE), row_bytes);
                    s_dirty[i] = false;
                }
                bsp_display_unlock();
            }
            if (ready && !send_stripe(i)) {
                if (bsp_display_lock(10)) {
                    s_dirty[i] = true;
                    bsp_display_unlock();
                } else {
                    s_force_key = true;
                }
                break;
            }
        }

        uint32_t elapsed = now_ms() - pass_t0;
        TickType_t sleep_ticks = pdMS_TO_TICKS(elapsed < 40U ? (40U - elapsed) : 1U);
        vTaskDelay(sleep_ticks > 0 ? sleep_ticks : 1);
    }
}

esp_err_t screen_mirror_init(void)
{
    if (!s_snap_mux) {
        s_snap_mux = xSemaphoreCreateMutex();
        if (!s_snap_mux) return ESP_ERR_NO_MEM;
    }
    usb_serial_jtag_driver_config_t cfg = {
        .tx_buffer_size = 4096,
        .rx_buffer_size = 512,
    };
    if (!usb_serial_jtag_is_driver_installed()) {
        esp_err_t rc = usb_serial_jtag_driver_install(&cfg);
        if (rc != ESP_OK) {
            ESP_LOGW(TAG, "usb_serial_jtag_driver_install failed: %s", esp_err_to_name(rc));
            return rc;
        }
    }
    usb_serial_jtag_vfs_use_driver();
    fcntl(STDIN_FILENO, F_SETFL, O_NONBLOCK);

    BaseType_t ok = xTaskCreatePinnedToCoreWithCaps(
        screen_mirror_worker, "tl_mirror", 6144, NULL, 1, NULL, 1,
        MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    return ok == pdPASS ? ESP_OK : ESP_ERR_NO_MEM;
}

void screen_mirror_enable(bool on)
{
    s_heartbeat_ms = now_ms();
    s_wanted = on;
}

void screen_mirror_request_keyframe(void)
{
    s_force_key = true;
}

void screen_mirror_get_stats(screen_mirror_stats_t *out)
{
    if (!out) return;
    portENTER_CRITICAL(&s_mirror_mux);
    out->active = s_running;
    out->flushes_copied = s_copied;
    out->stripes_sent = s_sent;
    out->wire_bytes = s_wire_bytes;
    out->usb_stalls = s_stalled;
    out->copy_max_us = s_copy_max_us;
    out->unchanged_rows = s_unchanged_rows;
    portEXIT_CRITICAL(&s_mirror_mux);
}

void screen_mirror_log_status(void)
{
    screen_mirror_stats_t st = {0};
    screen_mirror_get_stats(&st);
    ESP_LOGI(TAG,
             "active=%d flushes=%lu stripes=%lu bytes=%lu stalls=%lu copy_max_us=%lu unchanged_rows=%lu",
             st.active ? 1 : 0,
             (unsigned long)st.flushes_copied,
             (unsigned long)st.stripes_sent,
             (unsigned long)st.wire_bytes,
             (unsigned long)st.usb_stalls,
             (unsigned long)st.copy_max_us,
             (unsigned long)st.unchanged_rows);
}

esp_err_t screen_mirror_capture_screenshot(void)
{
    if (!s_snap_mux) return ESP_ERR_INVALID_STATE;
    if (xSemaphoreTake(s_snap_mux, pdMS_TO_TICKS(1500)) != pdTRUE) {
        return ESP_ERR_TIMEOUT;
    }

    const size_t frame_bytes = (size_t)MIRROR_WIDTH * (size_t)MIRROR_HEIGHT * 2U;
    uint8_t *copy = (uint8_t *)heap_caps_malloc(frame_bytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!copy) {
        xSemaphoreGive(s_snap_mux);
        return ESP_ERR_NO_MEM;
    }

    bool temp_started = false;
    if (!s_running) {
        if (!mirror_begin()) {
            mirror_end();
            heap_caps_free(copy);
            xSemaphoreGive(s_snap_mux);
            return ESP_FAIL;
        }
        temp_started = true;
        /* Allow LVGL task on Core 1 to complete the invalidated full-screen flush */
        vTaskDelay(pdMS_TO_TICKS(60));
    }

    bool ok = false;
    if (bsp_display_lock(100)) {
        if (s_shadow) {
            memcpy(copy, s_shadow, frame_bytes);
            ok = true;
        }
        bsp_display_unlock();
    }

    if (temp_started) {
        mirror_end();
    }
    xSemaphoreGive(s_snap_mux);

    if (!ok) {
        heap_caps_free(copy);
        return ESP_FAIL;
    }

    printf("\nLVGL_BEGIN %u %u\n", (unsigned)MIRROR_WIDTH, (unsigned)MIRROR_HEIGHT);
    uint8_t b64[196];
    for (size_t off = 0; off < frame_bytes; off += 96) {
        size_t chunk = (frame_bytes - off) < 96 ? (frame_bytes - off) : 96;
        size_t out_len = 0;
        if (mbedtls_base64_encode(b64, sizeof(b64) - 1, &out_len, copy + off, chunk) == 0) {
            b64[out_len] = '\0';
            printf("LVGL_DATA %s\n", (const char *)b64);
        }
        if ((off % 1920U) == 0) {
            fflush(stdout);
            vTaskDelay(1);
        }
    }
    printf("LVGL_END\n");
    fflush(stdout);
    heap_caps_free(copy);
    return ESP_OK;
}
