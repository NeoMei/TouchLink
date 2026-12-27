#include "cmd_engine.h"
#include "ble_agent.h"
#include "board_hw.h"
#include "tl_core.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include <ctype.h>
#include <inttypes.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "cJSON.h"
#include "esp_app_desc.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"

static const char *TAG = "cmd_engine";

#define CMD_QUEUE_DEPTH        16
#define CMD_MAX_LEN            384
#define CMD_RADIO_GUARD_US     400000LL /* 400ms post-gesture 2.4GHz scan suppression window */

typedef struct {
    char payload[CMD_MAX_LEN];
    SemaphoreHandle_t done_sem;  /* optional: for synchronous execution callers (ws_direct) */
    cmd_exec_result_t *out_res;  /* optional: populated before giving done_sem */
    bool send_ble_ack;
} cmd_msg_t;

static QueueHandle_t s_cmd_queue = NULL;
static volatile uint32_t s_abort_gen = 1;
static cmd_log_cb_t s_log_cb = NULL;
static portMUX_TYPE s_stats_mux = portMUX_INITIALIZER_UNLOCKED;
static cmd_engine_stats_t s_stats = {0};

/* Session-consistent handedness arc direction (+1 or -1) initialized once at boot */
static float s_session_arc_sign = 1.0f;

/* Active target OS HID profile (TL_OS_ANDROID default, switchable to TL_OS_IOS via set_os) */
static volatile tl_os_mode_t s_os_mode = TL_OS_ANDROID;

/* Calibrated total mouse units across phone screen (0..1000 normalized -> mouse delta) */
static int s_cal_width = 600;
static int s_cal_height = 1200;

static void emit_log(const char *fmt, ...)
{
    char buf[96];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    ESP_LOGI(TAG, "%s", buf);
    if (s_log_cb) {
        s_log_cb(buf);
    }
}

static inline bool is_aborted(uint32_t gen)
{
    return s_abort_gen != gen;
}

static bool sleep_abortable_ms(int ms, uint32_t gen)
{
    while (ms > 0) {
        if (is_aborted(gen)) {
            return false;
        }
        int slice = ms > 15 ? 15 : ms;
        vTaskDelay(pdMS_TO_TICKS(slice));
        ms -= slice;
    }
    return !is_aborted(gen);
}

/* High-precision microsecond deadline sleep (eliminates vTaskDelay jitter drift in touch_stream/swipe) */
static bool wait_until_us(int64_t target_us, uint32_t gen)
{
    while (true) {
        if (is_aborted(gen)) return false;
        int64_t rem_us = target_us - esp_timer_get_time();
        if (rem_us <= 0) return true;
        if (rem_us > 15000) {
            vTaskDelay(pdMS_TO_TICKS(10));
        } else if (rem_us > 1500) {
            vTaskDelay(1);
        } else {
            esp_rom_delay_us((uint32_t)rem_us);
            return !is_aborted(gen);
        }
    }
}

static inline int clamp_int(int v, int lo, int hi)
{
    return tl_clamp_int(v, lo, hi);
}

/* Smoothly move relative mouse by total (dx, dy) splitting into <=120 steps */
static esp_err_t move_relative(uint8_t buttons, int dx, int dy, int step_delay_ms, uint32_t gen)
{
    dx = clamp_int(dx, -4000, 4000);
    dy = clamp_int(dy, -4000, 4000);
    esp_err_t last_rc = ESP_OK;
    while ((dx != 0 || dy != 0) && !is_aborted(gen)) {
        int8_t sx = (dx > 120) ? 120 : (dx < -120 ? -120 : (int8_t)dx);
        int8_t sy = (dy > 120) ? 120 : (dy < -120 ? -120 : (int8_t)dy);
        last_rc = ble_agent_send_mouse(buttons, sx, sy, 0);
        if (last_rc == ESP_ERR_INVALID_STATE) return last_rc;
        dx -= sx;
        dy -= sy;
        if (dx != 0 || dy != 0) {
            sleep_abortable_ms(step_delay_ms, gen);
        }
    }
    return is_aborted(gen) ? ESP_ERR_INVALID_STATE : last_rc;
}

static esp_err_t reset_cursor_origin(uint32_t gen)
{
    esp_err_t rc = ESP_OK;
    for (int i = 0; i < 16 && !is_aborted(gen); i++) {
        rc = ble_agent_send_mouse(0, -127, -127, 0);
        if (rc == ESP_ERR_INVALID_STATE) return rc;
        sleep_abortable_ms(8, gen);
    }
    return rc;
}

static esp_err_t move_to_normalized(int nx, int ny, uint32_t gen)
{
    nx = clamp_int(nx, 0, 1000);
    ny = clamp_int(ny, 0, 1000);

    esp_err_t rc = reset_cursor_origin(gen);
    if (rc != ESP_OK || is_aborted(gen)) return rc;

    int target_x = (int)(((int64_t)nx * s_cal_width) / 1000);
    int target_y = (int)(((int64_t)ny * s_cal_height) / 1000);
    return move_relative(0, target_x, target_y, 10, gen);
}

static esp_err_t do_click(uint8_t btn, bool dbl, uint32_t gen)
{
    uint8_t mask = (btn == 2) ? 0x02 : 0x01;
    int times = dbl ? 2 : 1;
    esp_err_t rc = ESP_OK;
    for (int i = 0; i < times && !is_aborted(gen); i++) {
        rc = ble_agent_send_mouse(mask, 0, 0, 0);
        if (rc != ESP_OK) return rc;
        sleep_abortable_ms(16, gen);
        ble_agent_send_mouse(0, 0, 0, 0);
        if (i + 1 < times) {
            sleep_abortable_ms(40, gen);
        }
    }
    return rc;
}

static int rand_range_int(int min_v, int max_v)
{
    if (max_v <= min_v) return min_v;
    uint32_t span = (uint32_t)(max_v - min_v + 1);
    return min_v + (int)(esp_random() % span);
}

static inline uint16_t clamp_abs(int32_t v)
{
    return tl_clamp_abs(v);
}

static inline uint16_t norm_to_abs(int n)
{
    return tl_norm_to_abs(n);
}

static inline float minimum_jerk(float u)
{
    return tl_minimum_jerk(u);
}

static esp_err_t do_touch_tap(int nx, int ny, uint32_t gen)
{
    int32_t ax = (int32_t)norm_to_abs(nx);
    int32_t ay = (int32_t)norm_to_abs(ny);
    int hold_ms = rand_range_int(68, 132);
    int slip_x = rand_range_int(-42, 42);
    int slip_y = rand_range_int(-42, 42);

    esp_err_t rc = ble_agent_send_touch(true, clamp_abs(ax), clamp_abs(ay));
    if (rc != ESP_OK) return rc;
    sleep_abortable_ms(hold_ms / 2, gen);
    if (!is_aborted(gen)) {
        ble_agent_send_touch(true, clamp_abs(ax + slip_x), clamp_abs(ay + slip_y));
        sleep_abortable_ms(hold_ms - (hold_ms / 2), gen);
    }
    ble_agent_send_touch(false, clamp_abs(ax + slip_x), clamp_abs(ay + slip_y));
    return ESP_OK;
}

static esp_err_t do_touch_long_press(int nx, int ny, int hold_ms, uint32_t gen)
{
    hold_ms = clamp_int(hold_ms, 250, 3000);
    int32_t ax = (int32_t)norm_to_abs(nx);
    int32_t ay = (int32_t)norm_to_abs(ny);
    esp_err_t rc = ble_agent_send_touch(true, clamp_abs(ax), clamp_abs(ay));
    if (rc != ESP_OK) return rc;
    sleep_abortable_ms(hold_ms, gen);
    ble_agent_send_touch(false, clamp_abs(ax + rand_range_int(-25, 25)), clamp_abs(ay + rand_range_int(-25, 25)));
    return ESP_OK;
}

/* Minimum-jerk Bezier thumb-arc swipe with smooth AR(1) correlated tremor, optional zero-fling braking dwell, and esp_timer pacing */
static esp_err_t do_touch_swipe_ex(int x1, int y1, int x2, int y2, int duration_ms, int brake_hold_ms, uint32_t gen)
{
    duration_ms = clamp_int(duration_ms, 100, 2500);
    float ax1 = (float)norm_to_abs(x1), ay1 = (float)norm_to_abs(y1);
    float ax2 = (float)norm_to_abs(x2), ay2 = (float)norm_to_abs(y2);

    float dx = ax2 - ax1;
    float dy = ay2 - ay1;
    float dist = sqrtf(dx * dx + dy * dy);
    if (dist < 1.0f) dist = 1.0f;
    float perp_x = -dy / dist;
    float perp_y = dx / dist;
    float arc_mag = (float)rand_range_int(600, 1650) * s_session_arc_sign;
    float ctrl_x = (ax1 + ax2) * 0.5f + perp_x * arc_mag;
    float ctrl_y = (ay1 + ay2) * 0.5f + perp_y * arc_mag;

    int steps = duration_ms / 12;
    steps = clamp_int(steps, 8, 96);

    esp_err_t rc = ble_agent_send_touch(true, clamp_abs((int32_t)ax1), clamp_abs((int32_t)ay1));
    if (rc != ESP_OK) return rc;

    int64_t t_start_us = esp_timer_get_time();
    float tremor_x = 0.0f, tremor_y = 0.0f;

    for (int i = 1; i <= steps && !is_aborted(gen); i++) {
        float u = (float)i / (float)steps;
        int64_t target_us = t_start_us + (int64_t)((float)duration_ms * 1000.0f * u);
        if (!wait_until_us(target_us, gen)) break;

        float s = minimum_jerk(u);
        float inv = 1.0f - s;
        float bx = inv * inv * ax1 + 2.0f * inv * s * ctrl_x + s * s * ax2;
        float by = inv * inv * ay1 + 2.0f * inv * s * ctrl_y + s * s * ay2;

        if (i < steps) {
            float env = 4.0f * u * (1.0f - u);
            tremor_x = 0.65f * tremor_x + (float)rand_range_int(-28, 28);
            tremor_y = 0.65f * tremor_y + (float)rand_range_int(-28, 28);
            bx += tremor_x * env;
            by += tremor_y * env;
        }
        ble_agent_send_touch(true, clamp_abs((int32_t)bx), clamp_abs((int32_t)by));
    }
    if (brake_hold_ms > 0 && !is_aborted(gen)) {
        ble_agent_send_touch(true, clamp_abs((int32_t)ax2), clamp_abs((int32_t)ay2));
        sleep_abortable_ms(brake_hold_ms, gen);
    }
    ble_agent_send_touch(false, clamp_abs((int32_t)ax2), clamp_abs((int32_t)ay2));
    return ESP_OK;
}

static esp_err_t do_touch_swipe(int x1, int y1, int x2, int y2, int duration_ms, uint32_t gen)
{
    return do_touch_swipe_ex(x1, y1, x2, y2, duration_ms, 0, gen);
}

/* Low-level composable touch_stream:
 * Supports BOTH:
 *  - 4-elem single-finger points: [dt_ms, x, y, down]
 *  - 5-elem dual-finger points:   [dt_ms, finger_id(0|1), x, y, down]
 * Paced by esp_timer_get_time() with guaranteed all-fingers-up release on completion or abort.
 */
static esp_err_t do_touch_stream(const cJSON *pts, uint32_t gen)
{
    if (!cJSON_IsArray(pts)) return ESP_ERR_INVALID_ARG;
    int count = cJSON_GetArraySize(pts);
    if (count <= 0 || count > 32) return ESP_ERR_INVALID_ARG;
    if (!ble_agent_is_touch_ready()) return ESP_ERR_INVALID_STATE;

    int64_t cursor_us = esp_timer_get_time();
    ble_touch_contact_t slots[2] = {
        { .down = false, .id = 0, .x = 16384, .y = 16384 },
        { .down = false, .id = 1, .x = 16384, .y = 16384 },
    };
    bool slot_used[2] = { false, false };

    for (int i = 0; i < count && !is_aborted(gen); i++) {
        const cJSON *pt = cJSON_GetArrayItem(pts, i);
        if (!cJSON_IsArray(pt)) continue;
        int sz = cJSON_GetArraySize(pt);
        if (sz < 4) continue;

        int dt_ms = clamp_int(cJSON_GetArrayItem(pt, 0)->valueint, 0, 1500);
        int fid = 0, nx = 500, ny = 500;
        bool down = false;
        if (sz >= 5) {
            fid = clamp_int(cJSON_GetArrayItem(pt, 1)->valueint, 0, 1);
            nx = clamp_int(cJSON_GetArrayItem(pt, 2)->valueint, 0, 1000);
            ny = clamp_int(cJSON_GetArrayItem(pt, 3)->valueint, 0, 1000);
            down = cJSON_GetArrayItem(pt, 4)->valueint != 0;
        } else {
            nx = clamp_int(cJSON_GetArrayItem(pt, 1)->valueint, 0, 1000);
            ny = clamp_int(cJSON_GetArrayItem(pt, 2)->valueint, 0, 1000);
            down = cJSON_GetArrayItem(pt, 3)->valueint != 0;
        }

        cursor_us += (int64_t)dt_ms * 1000LL;
        if (dt_ms > 0 && !wait_until_us(cursor_us, gen)) {
            break;
        }

        slots[fid].down = down;
        slots[fid].id = (uint8_t)fid;
        slots[fid].x = norm_to_abs(nx);
        slots[fid].y = norm_to_abs(ny);
        slot_used[fid] = true;

        ble_touch_contact_t frame[2];
        uint8_t n_send = 0;
        if (slot_used[0] && slot_used[1]) {
            frame[0] = slots[0];
            frame[1] = slots[1];
            n_send = 2;
        } else {
            frame[0] = slots[fid];
            n_send = 1;
        }
        esp_err_t rc = ble_agent_send_multitouch(frame, n_send);
        if (rc != ESP_OK && down) {
            slots[0].down = false;
            slots[1].down = false;
            ble_agent_send_multitouch(slots, (slot_used[0] && slot_used[1]) ? 2 : 1);
            return rc;
        }
    }

    /* Safety guarantee: NEVER leave any finger pressed after touch_stream ends or aborts */
    if (slots[0].down || slots[1].down) {
        slots[0].down = false;
        slots[1].down = false;
        ble_agent_send_multitouch(slots, (slot_used[0] && slot_used[1]) ? 2 : 1);
    }
    return is_aborted(gen) ? ESP_ERR_INVALID_STATE : ESP_OK;
}

/* Hardware 2-finger pinch (zoom in/out) with Minimum-Jerk velocity and esp_timer pacing */
static esp_err_t do_touch_pinch(int cx, int cy, bool zoom_in, int r_near, int r_far,
                                int duration_ms, int angle_deg, uint32_t gen)
{
    if (!ble_agent_is_touch_ready()) return ESP_ERR_INVALID_STATE;
    cx = clamp_int(cx, 150, 850);
    cy = clamp_int(cy, 150, 850);
    r_near = clamp_int(r_near, 30, 350);
    r_far = clamp_int(r_far, r_near + 20, 440);
    duration_ms = clamp_int(duration_ms, 150, 2000);

    float rad = (float)angle_deg * 0.0174532925f;
    float ux = cosf(rad);
    float uy = sinf(rad);
    float r_start = zoom_in ? (float)r_near : (float)r_far;
    float r_end = zoom_in ? (float)r_far : (float)r_near;

    int steps = clamp_int(duration_ms / 12, 10, 80);
    ble_touch_contact_t c[2] = {
        { .down = true, .id = 0, .x = norm_to_abs((int)(cx - ux * r_start)), .y = norm_to_abs((int)(cy - uy * r_start)) },
        { .down = true, .id = 1, .x = norm_to_abs((int)(cx + ux * r_start)), .y = norm_to_abs((int)(cy + uy * r_start)) },
    };

    esp_err_t rc = ble_agent_send_multitouch(c, 2);
    if (rc != ESP_OK) return rc;

    int64_t t_start_us = esp_timer_get_time();
    for (int i = 1; i <= steps && !is_aborted(gen); i++) {
        float u = (float)i / (float)steps;
        int64_t target_us = t_start_us + (int64_t)((float)duration_ms * 1000.0f * u);
        if (!wait_until_us(target_us, gen)) break;

        float s = minimum_jerk(u);
        float r = r_start + (r_end - r_start) * s;
        float j0 = (i < steps) ? (float)rand_range_int(-3, 3) : 0.0f;
        float j1 = (i < steps) ? (float)rand_range_int(-3, 3) : 0.0f;
        c[0].x = norm_to_abs((int)(cx - ux * r + j0));
        c[0].y = norm_to_abs((int)(cy - uy * r + j1));
        c[1].x = norm_to_abs((int)(cx + ux * r - j1));
        c[1].y = norm_to_abs((int)(cy + uy * r + j0));
        ble_agent_send_multitouch(c, 2);
    }

    c[0].down = false;
    c[1].down = false;
    ble_agent_send_multitouch(c, 2);
    return is_aborted(gen) ? ESP_ERR_INVALID_STATE : ESP_OK;
}

/* Hardware 2-finger smooth rotation around (cx, cy) by deg degrees */
static esp_err_t do_touch_rotate(int cx, int cy, int radius, int deg, int duration_ms, uint32_t gen)
{
    if (!ble_agent_is_touch_ready()) return ESP_ERR_INVALID_STATE;
    cx = clamp_int(cx, 180, 820);
    cy = clamp_int(cy, 180, 820);
    radius = clamp_int(radius, 60, 340);
    deg = clamp_int(deg, -360, 360);
    duration_ms = clamp_int(duration_ms, 180, 2000);

    float start_rad = 0.0f;
    float delta_rad = (float)deg * 0.0174532925f;
    int steps = clamp_int(duration_ms / 12, 12, 80);

    ble_touch_contact_t c[2] = {
        { .down = true, .id = 0, .x = norm_to_abs(cx - radius), .y = norm_to_abs(cy) },
        { .down = true, .id = 1, .x = norm_to_abs(cx + radius), .y = norm_to_abs(cy) },
    };
    esp_err_t rc = ble_agent_send_multitouch(c, 2);
    if (rc != ESP_OK) return rc;

    int64_t t_start_us = esp_timer_get_time();
    for (int i = 1; i <= steps && !is_aborted(gen); i++) {
        float u = (float)i / (float)steps;
        int64_t target_us = t_start_us + (int64_t)((float)duration_ms * 1000.0f * u);
        if (!wait_until_us(target_us, gen)) break;

        float a = start_rad + delta_rad * minimum_jerk(u);
        float dx = cosf(a) * (float)radius;
        float dy = sinf(a) * (float)radius;
        c[0].x = norm_to_abs((int)(cx - dx));
        c[0].y = norm_to_abs((int)(cy - dy));
        c[1].x = norm_to_abs((int)(cx + dx));
        c[1].y = norm_to_abs((int)(cy + dy));
        ble_agent_send_multitouch(c, 2);
    }

    c[0].down = false;
    c[1].down = false;
    ble_agent_send_multitouch(c, 2);
    return is_aborted(gen) ? ESP_ERR_INVALID_STATE : ESP_OK;
}

static esp_err_t do_swipe(int x1, int y1, int x2, int y2, int duration_ms, uint32_t gen)
{
    duration_ms = clamp_int(duration_ms, 80, 2000);
    esp_err_t rc = move_to_normalized(x1, y1, gen);
    if (rc != ESP_OK || is_aborted(gen)) return rc;
    sleep_abortable_ms(20, gen);

    rc = ble_agent_send_mouse(0x01, 0, 0, 0);
    if (rc != ESP_OK) return rc;
    sleep_abortable_ms(25, gen);

    int total_dx = (int)(((int64_t)(x2 - x1) * s_cal_width) / 1000);
    int total_dy = (int)(((int64_t)(y2 - y1) * s_cal_height) / 1000);
    int steps = clamp_int(duration_ms / 15, 4, 80);

    int acc_x = 0, acc_y = 0;
    for (int i = 1; i <= steps && !is_aborted(gen); i++) {
        int want_x = (total_dx * i) / steps;
        int want_y = (total_dy * i) / steps;
        int dx = want_x - acc_x;
        int dy = want_y - acc_y;
        acc_x = want_x;
        acc_y = want_y;
        move_relative(0x01, dx, dy, 8, gen);
        sleep_abortable_ms(12, gen);
    }
    ble_agent_send_mouse(0, 0, 0, 0);
    return ESP_OK;
}

/* Minimal ASCII -> USB HID Usage ID mapping (US keyboard layout) */
static bool ascii_to_hid(char c, uint8_t *mod, uint8_t *code)
{
    *mod = 0;
    if (c >= 'a' && c <= 'z') { *code = (uint8_t)(0x04 + (c - 'a')); return true; }
    if (c >= 'A' && c <= 'Z') { *mod = 0x02; *code = (uint8_t)(0x04 + (c - 'A')); return true; }
    if (c >= '1' && c <= '9') { *code = (uint8_t)(0x1E + (c - '1')); return true; }
    switch (c) {
    case '0': *code = 0x27; return true;
    case '\n': case '\r': *code = 0x28; return true;
    case '\b': *code = 0x2A; return true;
    case '\t': *code = 0x2B; return true;
    case ' ':  *code = 0x2C; return true;
    case '-':  *code = 0x2D; return true;
    case '_':  *mod = 0x02; *code = 0x2D; return true;
    case '=':  *code = 0x2E; return true;
    case '+':  *mod = 0x02; *code = 0x2E; return true;
    case '.':  *code = 0x37; return true;
    case ',':  *code = 0x36; return true;
    case '/':  *code = 0x38; return true;
    case '?':  *mod = 0x02; *code = 0x38; return true;
    case ':':  *mod = 0x02; *code = 0x33; return true;
    case ';':  *code = 0x33; return true;
    case '!':  *mod = 0x02; *code = 0x1E; return true;
    case '@':  *mod = 0x02; *code = 0x1F; return true;
    default: return false;
    }
}

static esp_err_t do_key(uint8_t mod, uint8_t code, uint32_t gen)
{
    uint8_t keys[6] = { code, 0, 0, 0, 0, 0 };
    uint8_t zero[6] = { 0 };
    esp_err_t rc = ble_agent_send_keyboard(mod, keys);
    if (rc != ESP_OK) return rc;
    sleep_abortable_ms(rand_range_int(26, 54), gen);
    ble_agent_send_keyboard(0, zero);
    sleep_abortable_ms(rand_range_int(28, 70), gen);
    return ESP_OK;
}

static esp_err_t do_text(const char *s, uint32_t gen)
{
    size_t max_chars = 128;
    for (size_t i = 0; s[i] != '\0' && i < max_chars && !is_aborted(gen); i++) {
        uint8_t mod = 0, code = 0;
        if (ascii_to_hid(s[i], &mod, &code)) {
            esp_err_t rc = do_key(mod, code, gen);
            if (rc != ESP_OK) return rc;
            if (s[i] == ' ' || s[i] == '.' || s[i] == ',' || s[i] == '\n') {
                sleep_abortable_ms(rand_range_int(45, 110), gen);
            }
        }
    }
    return is_aborted(gen) ? ESP_ERR_INVALID_STATE : ESP_OK;
}

static esp_err_t do_media_for_os(const char *act, tl_os_mode_t os_mode, uint32_t gen)
{
    uint16_t usage = tl_consumer_usage_for_action(act, os_mode);
    if (usage == 0) {
        uint8_t mod = 0, code = 0;
        if (tl_hid_shortcut_for_action(act, os_mode, &mod, &code)) {
            return do_key(mod, code, gen);
        }
        return ESP_ERR_INVALID_ARG;
    }
    esp_err_t rc = ble_agent_send_consumer(usage);
    if (rc != ESP_OK) return rc;
    sleep_abortable_ms(20, gen);
    ble_agent_send_consumer(0);
    return ESP_OK;
}

static esp_err_t do_media(const char *act, uint32_t gen)
{
    return do_media_for_os(act, s_os_mode, gen);
}

static void attach_id_if_present(cJSON *reply, const cJSON *jid)
{
    if (!reply || !jid) return;
    if (cJSON_IsNumber(jid)) {
        cJSON_AddNumberToObject(reply, "id", jid->valuedouble);
    } else if (cJSON_IsString(jid) && jid->valuestring) {
        cJSON_AddStringToObject(reply, "id", jid->valuestring);
    }
}

static void send_json_reply(cJSON *reply, bool send_ble_ack)
{
    if (!reply) return;
    if (send_ble_ack) {
        char *s = cJSON_PrintUnformatted(reply);
        if (s) {
            ble_agent_tx_notify(s);
            free(s);
        }
    }
    cJSON_Delete(reply);
}

static void send_simple_ack(const cJSON *jid, const char *cmd, bool ok, const char *err, bool send_ble_ack)
{
    cJSON *r = cJSON_CreateObject();
    cJSON_AddBoolToObject(r, "ok", ok);
    attach_id_if_present(r, jid);
    if (cmd) cJSON_AddStringToObject(r, "cmd", cmd);
    if (err && err[0]) cJSON_AddStringToObject(r, "err", err);
    send_json_reply(r, send_ble_ack);
}

static void send_ping_reply(const cJSON *jid, bool send_ble_ack)
{
    board_battery_t bat = board_get_battery();
    const esp_app_desc_t *app = esp_app_get_description();
    cJSON *r = cJSON_CreateObject();
    cJSON_AddBoolToObject(r, "ok", true);
    attach_id_if_present(r, jid);
    cJSON_AddStringToObject(r, "cmd", "ping");
    cJSON_AddBoolToObject(r, "hid", ble_agent_is_hid_ready());
    cJSON_AddBoolToObject(r, "touch", ble_agent_is_touch_ready());
    cJSON_AddBoolToObject(r, "mt", ble_agent_is_touch_ready());
    cJSON_AddNumberToObject(r, "bat", bat.percent);
    cJSON_AddBoolToObject(r, "chg", bat.charging);
    cJSON_AddStringToObject(r, "os", tl_os_mode_name(s_os_mode));
    cJSON_AddStringToObject(r, "fw", app ? app->version : "0.6.17");
    cJSON_AddNumberToObject(r, "up_s", (double)(esp_timer_get_time() / 1000000LL));
    cJSON_AddNumberToObject(r, "rst", (int)esp_reset_reason());
    cJSON_AddNumberToObject(r, "sram_kb", (double)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024));
    cJSON_AddNumberToObject(r, "min_kb", (double)(heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL) / 1024));
    send_json_reply(r, send_ble_ack);
}

static void execute_json(cJSON *root, uint32_t gen, bool send_ble_ack, cmd_exec_result_t *out_res)
{
    const cJSON *raw_id = cJSON_GetObjectItemCaseSensitive(root, "id");
    const cJSON *jid = tl_json_unique_field(root, "id");
    if (raw_id != NULL && jid == NULL) {
        if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "dup_id"); }
        send_simple_ack(NULL, NULL, false, "dup_id", send_ble_ack);
        return;
    }
    const char *cmd = tl_json_unique_string(root, "cmd");
    if (!cmd) {
        if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "missing_cmd"); }
        send_simple_ack(jid, NULL, false, "missing_cmd", send_ble_ack);
        return;
    }
    esp_err_t rc = ESP_OK;

    if (strcmp(cmd, "ping") == 0) {
        emit_log("RX: ping");
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_ping_reply(jid, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "set_os") == 0) {
        const cJSON *jos = cJSON_GetObjectItemCaseSensitive(root, "os");
        if (cJSON_IsString(jos) && jos->valuestring && jos->valuestring[0]) {
            s_os_mode = tl_parse_os_mode(jos->valuestring, s_os_mode);
            emit_log("OS mode: %s", tl_os_mode_name(s_os_mode));
        }
        cJSON *r = cJSON_CreateObject();
        cJSON_AddBoolToObject(r, "ok", true);
        attach_id_if_present(r, jid);
        cJSON_AddStringToObject(r, "cmd", "set_os");
        cJSON_AddStringToObject(r, "os", tl_os_mode_name(s_os_mode));
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_json_reply(r, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "wifi_set") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        const cJSON *jpass = cJSON_GetObjectItemCaseSensitive(root, "pass");
        const cJSON *jurl = cJSON_GetObjectItemCaseSensitive(root, "server_url");
        if (cJSON_IsString(jurl) && jurl->valuestring && jurl->valuestring[0]) {
            wifi_mgr_set_server_cfg(jurl->valuestring, NULL, NULL);
            ws_direct_notify_config_changed();
        }
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            if (!cJSON_IsString(jpass) && wifi_mgr_is_saved(jssid->valuestring)) {
                wifi_mgr_connect_saved(jssid->valuestring);
            } else {
                wifi_mgr_connect(jssid->valuestring, cJSON_IsString(jpass) ? jpass->valuestring : "");
            }
            emit_log("WiFi: %.18s", jssid->valuestring);
            if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
            send_simple_ack(jid, cmd, true, NULL, send_ble_ack);
        } else {
            if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "missing_ssid"); }
            send_simple_ack(jid, cmd, false, "missing_ssid", send_ble_ack);
        }
        return;
    }
    if (strcmp(cmd, "wifi_scan") == 0) {
        esp_err_t src = wifi_mgr_start_scan();
        bool ok = (src == ESP_OK || src == ESP_ERR_INVALID_STATE);
        emit_log("BLE WiFi scan");
        if (out_res) { out_res->ok = ok; snprintf(out_res->err, sizeof(out_res->err), "%s", ok ? "" : "scan_failed"); }
        send_simple_ack(jid, cmd, ok, ok ? NULL : "scan_failed", send_ble_ack);
        return;
    }
    if (strcmp(cmd, "wifi_scan_results") == 0) {
        wifi_mgr_ap_t aps[WIFI_MGR_MAX_SCAN_APS];
        wifi_mgr_status_t ws = wifi_mgr_get_status();
        size_t cnt = wifi_mgr_get_scan_results(aps, WIFI_MGR_MAX_SCAN_APS, NULL);
        cJSON *r = cJSON_CreateObject();
        cJSON_AddBoolToObject(r, "ok", true);
        attach_id_if_present(r, jid);
        cJSON_AddStringToObject(r, "cmd", "wifi_scan_results");
        cJSON_AddBoolToObject(r, "scanning", ws.scanning);
        cJSON *arr = cJSON_AddArrayToObject(r, "aps");
        size_t max_emit = cnt > 6 ? 6 : cnt;
        for (size_t i = 0; i < max_emit; i++) {
            cJSON *item = cJSON_CreateObject();
            cJSON_AddStringToObject(item, "s", aps[i].ssid);
            cJSON_AddNumberToObject(item, "r", (int)aps[i].rssi);
            cJSON_AddNumberToObject(item, "e", aps[i].encrypted ? 1 : 0);
            cJSON_AddNumberToObject(item, "sv", aps[i].saved ? 1 : 0);
            cJSON_AddItemToArray(arr, item);
        }
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_json_reply(r, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "wifi_save") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        const cJSON *jpass = cJSON_GetObjectItemCaseSensitive(root, "pass");
        const cJSON *jconn = cJSON_GetObjectItemCaseSensitive(root, "connect");
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            const char *pw = cJSON_IsString(jpass) ? jpass->valuestring : "";
            wifi_mgr_save_credential(jssid->valuestring, pw);
            if (cJSON_IsTrue(jconn)) {
                wifi_mgr_connect_saved(jssid->valuestring);
            }
            emit_log("Saved: %.18s", jssid->valuestring);
            if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
            send_simple_ack(jid, cmd, true, NULL, send_ble_ack);
        } else {
            if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "missing_ssid"); }
            send_simple_ack(jid, cmd, false, "missing_ssid", send_ble_ack);
        }
        return;
    }
    if (strcmp(cmd, "wifi_saved_list") == 0) {
        wifi_mgr_saved_ap_t saved[WIFI_MGR_MAX_SAVED_APS];
        size_t cnt = wifi_mgr_get_saved_aps(saved, WIFI_MGR_MAX_SAVED_APS, NULL);
        cJSON *r = cJSON_CreateObject();
        cJSON_AddBoolToObject(r, "ok", true);
        attach_id_if_present(r, jid);
        cJSON_AddStringToObject(r, "cmd", "wifi_saved_list");
        cJSON_AddBoolToObject(r, "auto_connect", wifi_mgr_get_auto_connect());
        cJSON *arr = cJSON_AddArrayToObject(r, "ssids");
        for (size_t i = 0; i < cnt; i++) {
            cJSON_AddItemToArray(arr, cJSON_CreateString(saved[i].ssid));
        }
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_json_reply(r, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "wifi_forget") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            esp_err_t frc = wifi_mgr_forget_ssid(jssid->valuestring);
            bool ok = (frc == ESP_OK);
            emit_log("Forget %.18s", jssid->valuestring);
            if (out_res) {
                out_res->ok = ok;
                snprintf(out_res->err, sizeof(out_res->err), "%s", ok ? "" : "not_found");
            }
            send_simple_ack(jid, cmd, ok, ok ? NULL : "not_found", send_ble_ack);
        } else {
            wifi_mgr_forget();
            emit_log("WiFi all cleared");
            if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
            send_simple_ack(jid, cmd, true, NULL, send_ble_ack);
        }
        return;
    }
    if (strcmp(cmd, "wifi_auto_connect") == 0) {
        const cJSON *jen = cJSON_GetObjectItemCaseSensitive(root, "enabled");
        if (cJSON_IsBool(jen)) {
            wifi_mgr_set_auto_connect(cJSON_IsTrue(jen));
            emit_log("AutoWiFi: %s", cJSON_IsTrue(jen) ? "ON" : "OFF");
        }
        cJSON *r = cJSON_CreateObject();
        cJSON_AddBoolToObject(r, "ok", true);
        attach_id_if_present(r, jid);
        cJSON_AddStringToObject(r, "cmd", "wifi_auto_connect");
        cJSON_AddBoolToObject(r, "enabled", wifi_mgr_get_auto_connect());
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_json_reply(r, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "wifi_status") == 0) {
        wifi_mgr_status_t ws = wifi_mgr_get_status();
        cJSON *r = cJSON_CreateObject();
        cJSON_AddBoolToObject(r, "ok", true);
        attach_id_if_present(r, jid);
        cJSON_AddStringToObject(r, "cmd", "wifi_status");
        cJSON_AddNumberToObject(r, "state", (int)ws.state);
        cJSON_AddStringToObject(r, "ssid", ws.ssid);
        cJSON_AddStringToObject(r, "ip", ws.ip);
        cJSON_AddNumberToObject(r, "rssi", (int)ws.rssi);
        cJSON_AddNumberToObject(r, "saved_count", (int)ws.saved_count);
        cJSON_AddBoolToObject(r, "auto_connect", ws.auto_connect);
        cJSON_AddBoolToObject(r, "auth_failed", ws.auth_failed);
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_json_reply(r, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "server_set") == 0) {
        const cJSON *jurl = cJSON_GetObjectItemCaseSensitive(root, "url");
        const cJSON *jid_s = cJSON_GetObjectItemCaseSensitive(root, "device_id");
        const cJSON *jtok = cJSON_GetObjectItemCaseSensitive(root, "token");
        wifi_mgr_set_server_cfg(
            cJSON_IsString(jurl) ? jurl->valuestring : NULL,
            cJSON_IsString(jid_s) ? jid_s->valuestring : NULL,
            cJSON_IsString(jtok) ? jtok->valuestring : NULL);
        ws_direct_notify_config_changed();
        emit_log("Server cfg saved");
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_simple_ack(jid, cmd, true, NULL, send_ble_ack);
        return;
    }
    if (strcmp(cmd, "set_time") == 0) {
        const cJSON *jts = cJSON_GetObjectItemCaseSensitive(root, "ts");
        const cJSON *jtz = cJSON_GetObjectItemCaseSensitive(root, "tz");
        if (cJSON_IsNumber(jts)) {
            int64_t ts = (int64_t)jts->valuedouble;
            int tz = cJSON_IsNumber(jtz) ? clamp_int(jtz->valueint, -43200, 50400) : 28800;
            board_rtc_set_unix(ts, tz);
            emit_log("RTC time synced");
            if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
            send_simple_ack(jid, cmd, true, NULL, send_ble_ack);
        } else {
            if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "missing_ts"); }
            send_simple_ack(jid, cmd, false, "missing_ts", send_ble_ack);
        }
        return;
    }
    if (strcmp(cmd, "cal") == 0) {
        const cJSON *sx = cJSON_GetObjectItemCaseSensitive(root, "sx");
        const cJSON *sy = cJSON_GetObjectItemCaseSensitive(root, "sy");
        if (cJSON_IsNumber(sx)) s_cal_width = clamp_int(sx->valueint, 100, 8000);
        if (cJSON_IsNumber(sy)) s_cal_height = clamp_int(sy->valueint, 100, 8000);
        emit_log("Cal: %d x %d", s_cal_width, s_cal_height);
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_ping_reply(jid, send_ble_ack);
        return;
    }

    if (strcmp(cmd, "touch_stream") == 0) {
        const cJSON *jpts = cJSON_GetObjectItemCaseSensitive(root, "pts");
        rc = do_touch_stream(jpts, gen);
        emit_log("TStream (%d pts) rc=%d", cJSON_IsArray(jpts) ? cJSON_GetArraySize(jpts) : 0, (int)rc);
    } else if (strcmp(cmd, "pinch") == 0) {
        int cx = cJSON_IsNumber(cJSON_GetObjectItem(root, "cx")) ? cJSON_GetObjectItem(root, "cx")->valueint : 500;
        int cy = cJSON_IsNumber(cJSON_GetObjectItem(root, "cy")) ? cJSON_GetObjectItem(root, "cy")->valueint : 500;
        const cJSON *jdir = cJSON_GetObjectItemCaseSensitive(root, "dir");
        bool zoom_in = !(cJSON_IsString(jdir) && jdir->valuestring && strcmp(jdir->valuestring, "out") == 0);
        int r1 = cJSON_IsNumber(cJSON_GetObjectItem(root, "r1")) ? cJSON_GetObjectItem(root, "r1")->valueint : 80;
        int r2 = cJSON_IsNumber(cJSON_GetObjectItem(root, "r2")) ? cJSON_GetObjectItem(root, "r2")->valueint : 280;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(root, "ms")) ? cJSON_GetObjectItem(root, "ms")->valueint : 400;
        int angle = cJSON_IsNumber(cJSON_GetObjectItem(root, "angle")) ? cJSON_GetObjectItem(root, "angle")->valueint : 45;
        rc = do_touch_pinch(cx, cy, zoom_in, r1, r2, ms, angle, gen);
        emit_log("Pinch %s (%d,%d)", zoom_in ? "IN" : "OUT", cx, cy);
    } else if (strcmp(cmd, "rotate") == 0) {
        int cx = cJSON_IsNumber(cJSON_GetObjectItem(root, "cx")) ? cJSON_GetObjectItem(root, "cx")->valueint : 500;
        int cy = cJSON_IsNumber(cJSON_GetObjectItem(root, "cy")) ? cJSON_GetObjectItem(root, "cy")->valueint : 500;
        int r = cJSON_IsNumber(cJSON_GetObjectItem(root, "r")) ? cJSON_GetObjectItem(root, "r")->valueint : 180;
        int deg = cJSON_IsNumber(cJSON_GetObjectItem(root, "deg")) ? cJSON_GetObjectItem(root, "deg")->valueint : 90;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(root, "ms")) ? cJSON_GetObjectItem(root, "ms")->valueint : 450;
        rc = do_touch_rotate(cx, cy, r, deg, ms, gen);
        emit_log("Rotate %ddeg (%d,%d)", deg, cx, cy);
    } else if (strcmp(cmd, "double_tap") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(root, "x")) ? cJSON_GetObjectItem(root, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(root, "y")) ? cJSON_GetObjectItem(root, "y")->valueint : 500;
        if (ble_agent_is_touch_ready()) {
            rc = do_touch_tap(x, y, gen);
            if (rc == ESP_OK && sleep_abortable_ms(75, gen)) {
                rc = do_touch_tap(x, y, gen);
            }
        } else {
            rc = move_to_normalized(x, y, gen);
            if (rc == ESP_OK && !is_aborted(gen)) rc = do_click(1, true, gen);
        }
        emit_log("DblTap (%d,%d)", x, y);
    } else if (strcmp(cmd, "long_press") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(root, "x")) ? cJSON_GetObjectItem(root, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(root, "y")) ? cJSON_GetObjectItem(root, "y")->valueint : 500;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(root, "ms")) ? cJSON_GetObjectItem(root, "ms")->valueint : 650;
        ms = clamp_int(ms, 250, 3000);
        if (ble_agent_is_touch_ready()) {
            rc = do_touch_long_press(x, y, ms, gen);
        } else {
            rc = move_to_normalized(x, y, gen);
            if (rc == ESP_OK && !is_aborted(gen)) {
                rc = ble_agent_send_mouse(0x01, 0, 0, 0);
                if (rc == ESP_OK) {
                    sleep_abortable_ms(ms, gen);
                    ble_agent_send_mouse(0, 0, 0, 0);
                }
            }
        }
        emit_log("Hold (%d,%d)", x, y);
    } else if (strcmp(cmd, "move") == 0) {
        int dx = cJSON_IsNumber(cJSON_GetObjectItem(root, "dx")) ? cJSON_GetObjectItem(root, "dx")->valueint : 0;
        int dy = cJSON_IsNumber(cJSON_GetObjectItem(root, "dy")) ? cJSON_GetObjectItem(root, "dy")->valueint : 0;
        int wh = cJSON_IsNumber(cJSON_GetObjectItem(root, "wheel")) ? clamp_int(cJSON_GetObjectItem(root, "wheel")->valueint, -20, 20) : 0;
        if (wh != 0) rc = ble_agent_send_mouse(0, 0, 0, (int8_t)wh);
        if (rc == ESP_OK && (dx != 0 || dy != 0)) rc = move_relative(0, dx, dy, 8, gen);
        emit_log("Move (%d, %d)", clamp_int(dx, -4000, 4000), clamp_int(dy, -4000, 4000));
    } else if (strcmp(cmd, "click") == 0) {
        int btn = cJSON_IsNumber(cJSON_GetObjectItem(root, "btn")) ? cJSON_GetObjectItem(root, "btn")->valueint : 1;
        bool dbl = cJSON_IsTrue(cJSON_GetObjectItem(root, "dbl"));
        rc = do_click((uint8_t)btn, dbl, gen);
        emit_log(dbl ? "Double click" : "Click btn=%d", btn);
    } else if (strcmp(cmd, "tap_abs") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(root, "x")) ? cJSON_GetObjectItem(root, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(root, "y")) ? cJSON_GetObjectItem(root, "y")->valueint : 500;
        const cJSON *jmode = cJSON_GetObjectItemCaseSensitive(root, "mode");
        bool force_mouse = cJSON_IsString(jmode) && jmode->valuestring && strcmp(jmode->valuestring, "mouse") == 0;
        if (!force_mouse && ble_agent_is_touch_ready()) {
            rc = do_touch_tap(x, y, gen);
            emit_log("Touch (%d,%d)", x, y);
        } else {
            rc = move_to_normalized(x, y, gen);
            if (rc == ESP_OK && !is_aborted(gen)) rc = do_click(1, false, gen);
            emit_log("TapM (%d,%d)", x, y);
        }
    } else if (strcmp(cmd, "swipe") == 0) {
        int x1 = cJSON_IsNumber(cJSON_GetObjectItem(root, "x1")) ? cJSON_GetObjectItem(root, "x1")->valueint : 500;
        int y1 = cJSON_IsNumber(cJSON_GetObjectItem(root, "y1")) ? cJSON_GetObjectItem(root, "y1")->valueint : 750;
        int x2 = cJSON_IsNumber(cJSON_GetObjectItem(root, "x2")) ? cJSON_GetObjectItem(root, "x2")->valueint : 500;
        int y2 = cJSON_IsNumber(cJSON_GetObjectItem(root, "y2")) ? cJSON_GetObjectItem(root, "y2")->valueint : 250;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(root, "ms")) ? cJSON_GetObjectItem(root, "ms")->valueint : 260;
        bool precise = cJSON_IsTrue(cJSON_GetObjectItemCaseSensitive(root, "precise"));
        int hold_end_ms = cJSON_IsNumber(cJSON_GetObjectItemCaseSensitive(root, "hold_end_ms"))
            ? cJSON_GetObjectItemCaseSensitive(root, "hold_end_ms")->valueint
            : 0;
        int brake_ms = tl_swipe_brake_hold_ms(precise, hold_end_ms);
        const cJSON *jmode = cJSON_GetObjectItemCaseSensitive(root, "mode");
        bool force_mouse = cJSON_IsString(jmode) && jmode->valuestring && strcmp(jmode->valuestring, "mouse") == 0;
        if (!force_mouse && ble_agent_is_touch_ready()) {
            rc = do_touch_swipe_ex(x1, y1, x2, y2, ms, brake_ms, gen);
            emit_log("TSwipe %d,%d->%d,%d (b=%d)", x1, y1, x2, y2, brake_ms);
        } else {
            rc = do_swipe(x1, y1, x2, y2, ms, gen);
            emit_log("Swipe %d,%d->%d,%d", x1, y1, x2, y2);
        }
    } else if (strcmp(cmd, "scroll") == 0) {
        int v = cJSON_IsNumber(cJSON_GetObjectItem(root, "v")) ? cJSON_GetObjectItem(root, "v")->valueint : -3;
        int8_t step = v > 0 ? 1 : -1;
        int count = clamp_int(abs(v), 1, 20);
        for (int i = 0; i < count && !is_aborted(gen); i++) {
            rc = ble_agent_send_mouse(0, 0, 0, step);
            if (rc != ESP_OK) break;
            sleep_abortable_ms(20, gen);
        }
        emit_log("Scroll %d", v);
    } else if (strcmp(cmd, "key") == 0) {
        int mod = cJSON_IsNumber(cJSON_GetObjectItem(root, "mod")) ? clamp_int(cJSON_GetObjectItem(root, "mod")->valueint, 0, 255) : 0;
        int code = cJSON_IsNumber(cJSON_GetObjectItem(root, "code")) ? clamp_int(cJSON_GetObjectItem(root, "code")->valueint, 0, 255) : 0;
        rc = do_key((uint8_t)mod, (uint8_t)code, gen);
        emit_log("Key mod=%d code=%d", mod, code);
    } else if (strcmp(cmd, "text") == 0) {
        const cJSON *js = cJSON_GetObjectItemCaseSensitive(root, "s");
        if (cJSON_IsString(js) && js->valuestring) {
            rc = do_text(js->valuestring, gen);
            emit_log("Text (%u chars)", (unsigned)strlen(js->valuestring));
        } else {
            rc = ESP_ERR_INVALID_ARG;
        }
    } else if (strcmp(cmd, "media") == 0) {
        const cJSON *ja = cJSON_GetObjectItemCaseSensitive(root, "act");
        const cJSON *jos = cJSON_GetObjectItemCaseSensitive(root, "os");
        tl_os_mode_t target_os = (cJSON_IsString(jos) && jos->valuestring)
            ? tl_parse_os_mode(jos->valuestring, s_os_mode)
            : s_os_mode;
        if (cJSON_IsString(ja) && ja->valuestring) {
            rc = do_media_for_os(ja->valuestring, target_os, gen);
            emit_log("Media(%s): %.16s", tl_os_mode_name(target_os), ja->valuestring);
        } else {
            rc = ESP_ERR_INVALID_ARG;
        }
    } else if (strcmp(cmd, "shortcut") == 0) {
        const cJSON *ja = cJSON_GetObjectItemCaseSensitive(root, "act");
        const cJSON *jos = cJSON_GetObjectItemCaseSensitive(root, "os");
        tl_os_mode_t target_os = (cJSON_IsString(jos) && jos->valuestring)
            ? tl_parse_os_mode(jos->valuestring, s_os_mode)
            : s_os_mode;
        uint8_t mod = 0, code = 0;
        if (cJSON_IsString(ja) && ja->valuestring &&
            tl_hid_shortcut_for_action(ja->valuestring, target_os, &mod, &code)) {
            rc = do_key(mod, code, gen);
            emit_log("Shortcut(%s): %.16s", tl_os_mode_name(target_os), ja->valuestring);
        } else {
            rc = ESP_ERR_INVALID_ARG;
        }
    } else {
        emit_log("Unknown: %.16s", cmd);
        if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "unknown_cmd"); }
        send_simple_ack(jid, cmd, false, "unknown_cmd", send_ble_ack);
        return;
    }

    bool ok = (rc == ESP_OK && !is_aborted(gen));
    const char *err_str = NULL;
    if (!ok) {
        if (is_aborted(gen)) err_str = "aborted";
        else if (rc == ESP_ERR_INVALID_STATE) err_str = "hid_not_ready";
        else if (rc == ESP_ERR_INVALID_ARG) err_str = "invalid_arg";
        else err_str = "hid_send_failed";
    }
    if (out_res) {
        out_res->ok = ok;
        snprintf(out_res->err, sizeof(out_res->err), "%s", err_str ? err_str : "");
    }
    send_simple_ack(jid, cmd, ok, err_str, send_ble_ack);
}

static void execute_shorthand(const char *s, uint32_t gen, bool send_ble_ack, cmd_exec_result_t *out_res)
{
    while (*s && isspace((unsigned char)*s)) s++;
    esp_err_t rc = ESP_OK;
    const char *cmd_name = "shorthand";

    if (strcmp(s, "ping") == 0) {
        emit_log("RX: ping");
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        send_ping_reply(NULL, send_ble_ack);
        return;
    } else if (strcmp(s, "click") == 0) {
        cmd_name = "click"; rc = do_click(1, false, gen); emit_log("Click");
    } else if (strcmp(s, "home") == 0) {
        cmd_name = "home"; rc = do_media("home", gen); emit_log("Home");
    } else if (strcmp(s, "back") == 0) {
        cmd_name = "back"; rc = do_media("back", gen); emit_log("Back");
    } else if (strcmp(s, "swipe_up") == 0) {
        cmd_name = "swipe_up";
        rc = ble_agent_is_touch_ready() ? do_touch_swipe(500, 750, 500, 250, 240, gen)
                                        : do_swipe(500, 750, 500, 250, 240, gen);
        emit_log("Swipe UP");
    } else if (strcmp(s, "swipe_down") == 0) {
        cmd_name = "swipe_down";
        rc = ble_agent_is_touch_ready() ? do_touch_swipe(500, 250, 500, 750, 240, gen)
                                        : do_swipe(500, 250, 500, 750, 240, gen);
        emit_log("Swipe DOWN");
    } else if (strcmp(s, "vol+") == 0) {
        cmd_name = "vol+"; rc = do_media("vol_up", gen); emit_log("Vol +");
    } else if (strcmp(s, "vol-") == 0) {
        cmd_name = "vol-"; rc = do_media("vol_down", gen); emit_log("Vol -");
    } else if (strncmp(s, "move ", 5) == 0) {
        cmd_name = "move";
        int dx = 0, dy = 0;
        if (sscanf(s + 5, "%d %d", &dx, &dy) == 2) {
            rc = move_relative(0, dx, dy, 8, gen);
            emit_log("Move (%d,%d)", dx, dy);
        } else {
            rc = ESP_ERR_INVALID_ARG;
        }
    } else if (strncmp(s, "text ", 5) == 0) {
        cmd_name = "text";
        rc = do_text(s + 5, gen);
        emit_log("Text (%u chars)", (unsigned)strlen(s + 5));
    } else if (s[0] == '\0') {
        if (out_res) { out_res->ok = true; out_res->err[0] = '\0'; }
        return;
    } else {
        emit_log("Cmd Err: %.16s", s);
        if (out_res) { out_res->ok = false; snprintf(out_res->err, sizeof(out_res->err), "syntax"); }
        send_simple_ack(NULL, NULL, false, "syntax", send_ble_ack);
        return;
    }

    bool ok = (rc == ESP_OK && !is_aborted(gen));
    const char *err = ok ? NULL : (is_aborted(gen) ? "aborted" : "hid_not_ready");
    if (out_res) {
        out_res->ok = ok;
        snprintf(out_res->err, sizeof(out_res->err), "%s", err ? err : "");
    }
    send_simple_ack(NULL, cmd_name, ok, err, send_ble_ack);
}

static bool is_stop_command_str(const char *s, size_t len)
{
    return tl_is_stop_command(s, len);
}

static void cmd_worker_task(void *arg)
{
    (void)arg;
    cmd_msg_t msg;
    while (1) {
        if (xQueueReceive(s_cmd_queue, &msg, portMAX_DELAY) == pdTRUE) {
            uint32_t my_gen = s_abort_gen;
            int64_t t0_us = esp_timer_get_time();
            cmd_exec_result_t tracked_res = { .ok = false, .err = "" };
            cmd_exec_result_t *res_ptr = msg.out_res ? msg.out_res : &tracked_res;

            portENTER_CRITICAL(&s_stats_mux);
            s_stats.active = true;
            s_stats.last_active_us = t0_us;
            portEXIT_CRITICAL(&s_stats_mux);

            const char *p = msg.payload;
            while (*p && isspace((unsigned char)*p)) p++;
            if (*p == '{') {
                cJSON *root = NULL;
                tl_json_err_t jerr = tl_json_parse_bounded(p, strlen(p), CMD_MAX_LEN, &root);
                if (jerr == TL_JSON_OK && root) {
                    execute_json(root, my_gen, msg.send_ble_ack, res_ptr);
                    cJSON_Delete(root);
                } else {
                    emit_log("Invalid JSON");
                    res_ptr->ok = false;
                    snprintf(res_ptr->err, sizeof(res_ptr->err), "bad_json");
                    send_simple_ack(NULL, NULL, false, "bad_json", msg.send_ble_ack);
                }
            } else {
                execute_shorthand(p, my_gen, msg.send_ble_ack, res_ptr);
            }

            int64_t t1_us = esp_timer_get_time();
            uint32_t dur_us = (t1_us > t0_us) ? (uint32_t)(t1_us - t0_us) : 0U;
            bool was_aborted = is_aborted(my_gen);
            portENTER_CRITICAL(&s_stats_mux);
            s_stats.active = false;
            s_stats.last_active_us = t1_us;
            if (dur_us > s_stats.max_exec_us) {
                s_stats.max_exec_us = dur_us;
            }
            if (was_aborted) {
                s_stats.aborted_count++;
            } else if (res_ptr->ok) {
                s_stats.executed_ok++;
            } else {
                s_stats.executed_err++;
            }
            portEXIT_CRITICAL(&s_stats_mux);

            if (msg.done_sem) {
                xSemaphoreGive(msg.done_sem);
            }
        }
    }
}

esp_err_t cmd_engine_init(cmd_log_cb_t log_cb)
{
    s_log_cb = log_cb;
    s_session_arc_sign = (esp_random() % 100U < 78U) ? 1.0f : -1.0f;
    s_cmd_queue = xQueueCreate(CMD_QUEUE_DEPTH, sizeof(cmd_msg_t));
    if (!s_cmd_queue) {
        return ESP_ERR_NO_MEM;
    }
    /* Bumped stack to 6144 bytes for cJSON + touch_stream headroom */
    BaseType_t ok = xTaskCreate(cmd_worker_task, "cmd_engine", 6144, NULL, 5, NULL);
    return ok == pdPASS ? ESP_OK : ESP_ERR_NO_MEM;
}

esp_err_t cmd_engine_enqueue(const char *cmd_str, size_t len)
{
    if (!s_cmd_queue || !cmd_str || len == 0) {
        return ESP_ERR_INVALID_ARG;
    }
    if (is_stop_command_str(cmd_str, len)) {
        cmd_engine_emergency_stop();
        return ESP_OK;
    }
    bool is_noise = false;
    const char *clean = tl_cmd_sanitize_payload(cmd_str, len, &is_noise);
    if (!clean || is_noise) {
        return ESP_OK;
    }
    size_t clean_len = len - (size_t)(clean - cmd_str);
    if (clean_len >= CMD_MAX_LEN) {
        ble_agent_tx_notify("{\"ok\":false,\"err\":\"cmd_too_long\"}");
        return ESP_ERR_INVALID_SIZE;
    }
    cmd_msg_t msg = {0};
    memcpy(msg.payload, clean, clean_len);
    msg.payload[clean_len] = '\0';
    msg.send_ble_ack = true;
    if (xQueueSend(s_cmd_queue, &msg, 0) != pdTRUE) {
        ble_agent_tx_notify("{\"ok\":false,\"err\":\"queue_full\"}");
        return ESP_ERR_TIMEOUT;
    }
    return ESP_OK;
}

esp_err_t cmd_engine_exec_sync(const char *cmd_str, size_t len, uint32_t timeout_ms, cmd_exec_result_t *out_res)
{
    if (out_res) {
        out_res->ok = false;
        out_res->err[0] = '\0';
    }
    if (!s_cmd_queue || !cmd_str || len == 0) {
        if (out_res) snprintf(out_res->err, sizeof(out_res->err), "invalid_arg");
        return ESP_ERR_INVALID_ARG;
    }
    if (is_stop_command_str(cmd_str, len)) {
        cmd_engine_emergency_stop();
        if (out_res) out_res->ok = true;
        return ESP_OK;
    }
    if (len >= CMD_MAX_LEN) {
        if (out_res) snprintf(out_res->err, sizeof(out_res->err), "cmd_too_long");
        return ESP_ERR_INVALID_SIZE;
    }

    SemaphoreHandle_t sem = xSemaphoreCreateBinary();
    if (!sem) {
        if (out_res) snprintf(out_res->err, sizeof(out_res->err), "no_mem");
        return ESP_ERR_NO_MEM;
    }

    cmd_exec_result_t local_res = { .ok = false, .err = "" };
    cmd_msg_t msg = {0};
    memcpy(msg.payload, cmd_str, len);
    msg.payload[len] = '\0';
    msg.done_sem = sem;
    msg.out_res = &local_res;
    msg.send_ble_ack = false;

    if (xQueueSend(s_cmd_queue, &msg, pdMS_TO_TICKS(100)) != pdTRUE) {
        vSemaphoreDelete(sem);
        if (out_res) snprintf(out_res->err, sizeof(out_res->err), "queue_full");
        return ESP_ERR_TIMEOUT;
    }

    bool completed = (xSemaphoreTake(sem, pdMS_TO_TICKS(timeout_ms)) == pdTRUE);
    if (!completed) {
        /* If timed out while worker still holds pointer to local_res/sem, abort worker and wait briefly */
        cmd_engine_emergency_stop();
        xSemaphoreTake(sem, pdMS_TO_TICKS(500));
        if (out_res) {
            out_res->ok = false;
            snprintf(out_res->err, sizeof(out_res->err), "exec_timeout");
        }
        vSemaphoreDelete(sem);
        return ESP_ERR_TIMEOUT;
    }

    vSemaphoreDelete(sem);
    if (out_res) {
        *out_res = local_res;
    }
    return local_res.ok ? ESP_OK : ESP_FAIL;
}

uint32_t cmd_engine_get_abort_gen(void)
{
    return s_abort_gen;
}

bool cmd_engine_is_busy(void)
{
    if (s_cmd_queue && uxQueueMessagesWaiting(s_cmd_queue) > 0) {
        return true;
    }
    int64_t now_us = esp_timer_get_time();
    bool active;
    int64_t last_us;
    portENTER_CRITICAL(&s_stats_mux);
    active = s_stats.active;
    last_us = s_stats.last_active_us;
    portEXIT_CRITICAL(&s_stats_mux);

    if (active) return true;
    return (last_us > 0 && (now_us - last_us) >= 0 && (now_us - last_us) < CMD_RADIO_GUARD_US);
}

void cmd_engine_get_stats(cmd_engine_stats_t *out)
{
    if (!out) return;
    portENTER_CRITICAL(&s_stats_mux);
    *out = s_stats;
    portEXIT_CRITICAL(&s_stats_mux);
}

void cmd_engine_emergency_stop(void)
{
    s_abort_gen++;
    if (s_cmd_queue) {
        /* Drain queued commands cleanly and release any synchronous waiters */
        cmd_msg_t dropped;
        while (xQueueReceive(s_cmd_queue, &dropped, 0) == pdTRUE) {
            if (dropped.out_res) {
                dropped.out_res->ok = false;
                snprintf(dropped.out_res->err, sizeof(dropped.out_res->err), "aborted");
            }
            if (dropped.done_sem) {
                xSemaphoreGive(dropped.done_sem);
            }
        }
    }
    ble_agent_release_all();
    emit_log("STOPPED (released)");
    ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"stop\"}");
}
