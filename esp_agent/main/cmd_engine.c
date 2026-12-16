#include "cmd_engine.h"
#include "ble_agent.h"
#include "board_hw.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include <ctype.h>
#include <inttypes.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "cJSON.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_random.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"

static const char *TAG = "cmd_engine";

#define CMD_QUEUE_DEPTH 16
#define CMD_MAX_LEN     256

typedef struct {
    char payload[CMD_MAX_LEN];
} cmd_msg_t;

static QueueHandle_t s_cmd_queue = NULL;
static volatile bool s_abort = false;
static cmd_log_cb_t s_log_cb = NULL;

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

static bool sleep_abortable_ms(int ms)
{
    while (ms > 0) {
        if (s_abort) {
            return false;
        }
        int slice = ms > 15 ? 15 : ms;
        vTaskDelay(pdMS_TO_TICKS(slice));
        ms -= slice;
    }
    return !s_abort;
}

/* Smoothly move relative mouse by total (dx, dy) splitting into <=127 steps */
static void move_relative(uint8_t buttons, int dx, int dy, int step_delay_ms)
{
    while ((dx != 0 || dy != 0) && !s_abort) {
        int8_t sx = (dx > 120) ? 120 : (dx < -120 ? -120 : (int8_t)dx);
        int8_t sy = (dy > 120) ? 120 : (dy < -120 ? -120 : (int8_t)dy);
        ble_agent_send_mouse(buttons, sx, sy, 0);
        dx -= sx;
        dy -= sy;
        if (dx != 0 || dy != 0) {
            sleep_abortable_ms(step_delay_ms);
        }
    }
}

/* Reset cursor reliably to top-left (0, 0) on both iOS AssistiveTouch and Android */
static void reset_cursor_origin(void)
{
    for (int i = 0; i < 16 && !s_abort; i++) {
        ble_agent_send_mouse(0, -127, -127, 0);
        sleep_abortable_ms(8);
    }
}

/* Move to normalized coordinates (0..1000, 0..1000) via origin reset + calibrated delta */
static void move_to_normalized(int nx, int ny)
{
    if (nx < 0) nx = 0;
    if (nx > 1000) nx = 1000;
    if (ny < 0) ny = 0;
    if (ny > 1000) ny = 1000;

    reset_cursor_origin();
    if (s_abort) return;

    int target_x = (nx * s_cal_width) / 1000;
    int target_y = (ny * s_cal_height) / 1000;
    move_relative(0, target_x, target_y, 10);
}

static void do_click(uint8_t btn, bool dbl)
{
    uint8_t mask = (btn == 2) ? 0x02 : 0x01;
    int times = dbl ? 2 : 1;
    for (int i = 0; i < times && !s_abort; i++) {
        ble_agent_send_mouse(mask, 0, 0, 0);
        sleep_abortable_ms(16);
        ble_agent_send_mouse(0, 0, 0, 0);
        if (i + 1 < times) {
            sleep_abortable_ms(40);
        }
    }
}

static int rand_range_int(int min_v, int max_v)
{
    if (max_v <= min_v) return min_v;
    uint32_t span = (uint32_t)(max_v - min_v + 1);
    return min_v + (int)(esp_random() % span);
}

static uint16_t clamp_abs(int32_t v)
{
    if (v < 0) return 0;
    if (v > 32767) return 32767;
    return (uint16_t)v;
}

static uint16_t norm_to_abs(int n)
{
    if (n < 0) n = 0;
    if (n > 1000) n = 1000;
    return (uint16_t)((n * 32767) / 1000);
}

static void do_touch_tap(int nx, int ny)
{
    int32_t ax = (int32_t)norm_to_abs(nx);
    int32_t ay = (int32_t)norm_to_abs(ny);
    int hold_ms = rand_range_int(68, 132);
    int slip_x = rand_range_int(-42, 42);
    int slip_y = rand_range_int(-42, 42);

    ble_agent_send_touch(true, clamp_abs(ax), clamp_abs(ay));
    sleep_abortable_ms(hold_ms / 2);
    if (!s_abort) {
        ble_agent_send_touch(true, clamp_abs(ax + slip_x), clamp_abs(ay + slip_y));
        sleep_abortable_ms(hold_ms - (hold_ms / 2));
    }
    ble_agent_send_touch(false, clamp_abs(ax + slip_x), clamp_abs(ay + slip_y));
}

static void do_touch_long_press(int nx, int ny, int hold_ms)
{
    if (hold_ms < 250) hold_ms = 250;
    if (hold_ms > 2500) hold_ms = 2500;
    int32_t ax = (int32_t)norm_to_abs(nx);
    int32_t ay = (int32_t)norm_to_abs(ny);
    ble_agent_send_touch(true, clamp_abs(ax), clamp_abs(ay));
    sleep_abortable_ms(hold_ms);
    ble_agent_send_touch(false, clamp_abs(ax + rand_range_int(-25, 25)), clamp_abs(ay + rand_range_int(-25, 25)));
}

/* Humanized Bezier thumb-arc swipe with smoothstep S-curve ease-in-out velocity */
static void do_touch_swipe(int x1, int y1, int x2, int y2, int duration_ms)
{
    if (duration_ms < 120) duration_ms = 120;
    if (duration_ms > 2000) duration_ms = 2000;
    float ax1 = (float)norm_to_abs(x1), ay1 = (float)norm_to_abs(y1);
    float ax2 = (float)norm_to_abs(x2), ay2 = (float)norm_to_abs(y2);

    /* Perpendicular control point for natural thumb arc */
    float dx = ax2 - ax1;
    float dy = ay2 - ay1;
    float dist = sqrtf(dx * dx + dy * dy);
    if (dist < 1.0f) dist = 1.0f;
    float perp_x = -dy / dist;
    float perp_y = dx / dist;
    float arc_sign = (esp_random() & 1U) ? 1.0f : -1.0f;
    float arc_mag = (float)rand_range_int(600, 1750) * arc_sign;
    float ctrl_x = (ax1 + ax2) * 0.5f + perp_x * arc_mag;
    float ctrl_y = (ay1 + ay2) * 0.5f + perp_y * arc_mag;

    int steps = duration_ms / 15;
    if (steps < 8) steps = 8;
    if (steps > 80) steps = 80;

    ble_agent_send_touch(true, clamp_abs((int32_t)ax1), clamp_abs((int32_t)ay1));
    sleep_abortable_ms(rand_range_int(14, 22));
    for (int i = 1; i <= steps && !s_abort; i++) {
        float t = (float)i / (float)steps;
        /* Smoothstep S-curve: slow acceleration -> brisk mid-flick -> gentle deceleration */
        float u = t * t * (3.0f - 2.0f * t);
        float inv = 1.0f - u;
        float bx = inv * inv * ax1 + 2.0f * inv * u * ctrl_x + u * u * ax2;
        float by = inv * inv * ay1 + 2.0f * inv * u * ctrl_y + u * u * ay2;
        int32_t jitter_x = (i < steps) ? rand_range_int(-20, 20) : 0;
        int32_t jitter_y = (i < steps) ? rand_range_int(-20, 20) : 0;
        ble_agent_send_touch(true, clamp_abs((int32_t)bx + jitter_x), clamp_abs((int32_t)by + jitter_y));
        sleep_abortable_ms(rand_range_int(12, 18));
    }
    ble_agent_send_touch(false, clamp_abs((int32_t)ax2), clamp_abs((int32_t)ay2));
}

static void do_swipe(int x1, int y1, int x2, int y2, int duration_ms)
{
    if (duration_ms < 80) duration_ms = 80;
    if (duration_ms > 2000) duration_ms = 2000;

    move_to_normalized(x1, y1);
    if (s_abort) return;
    sleep_abortable_ms(20);

    /* Press & hold left button */
    ble_agent_send_mouse(0x01, 0, 0, 0);
    sleep_abortable_ms(25);

    int total_dx = ((x2 - x1) * s_cal_width) / 1000;
    int total_dy = ((y2 - y1) * s_cal_height) / 1000;
    int steps = duration_ms / 15;
    if (steps < 4) steps = 4;

    int acc_x = 0, acc_y = 0;
    for (int i = 1; i <= steps && !s_abort; i++) {
        int want_x = (total_dx * i) / steps;
        int want_y = (total_dy * i) / steps;
        int dx = want_x - acc_x;
        int dy = want_y - acc_y;
        acc_x = want_x;
        acc_y = want_y;
        move_relative(0x01, dx, dy, 8);
        sleep_abortable_ms(12);
    }
    ble_agent_send_mouse(0, 0, 0, 0);
}

/* Minimal ASCII -> USB HID Usage ID mapping (US keyboard layout) */
static bool ascii_to_hid(char c, uint8_t *mod, uint8_t *code)
{
    *mod = 0;
    if (c >= 'a' && c <= 'z') {
        *code = (uint8_t)(0x04 + (c - 'a'));
        return true;
    }
    if (c >= 'A' && c <= 'Z') {
        *mod = 0x02; // Left Shift
        *code = (uint8_t)(0x04 + (c - 'A'));
        return true;
    }
    if (c >= '1' && c <= '9') {
        *code = (uint8_t)(0x1E + (c - '1'));
        return true;
    }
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

static void do_key(uint8_t mod, uint8_t code)
{
    uint8_t keys[6] = { code, 0, 0, 0, 0, 0 };
    uint8_t zero[6] = { 0 };
    ble_agent_send_keyboard(mod, keys);
    sleep_abortable_ms(rand_range_int(26, 56));
    ble_agent_send_keyboard(0, zero);
    sleep_abortable_ms(rand_range_int(28, 74));
}

static void do_text(const char *s)
{
    for (size_t i = 0; s[i] != '\0' && !s_abort; i++) {
        uint8_t mod = 0, code = 0;
        if (ascii_to_hid(s[i], &mod, &code)) {
            do_key(mod, code);
            if (s[i] == ' ' || s[i] == '.' || s[i] == ',' || s[i] == '\n') {
                sleep_abortable_ms(rand_range_int(45, 115));
            }
        }
    }
}

static void do_media(const char *act)
{
    uint16_t usage = 0;
    if (strcmp(act, "home") == 0) {
        usage = 0x0223; // AC Home (Android + iOS)
    } else if (strcmp(act, "back") == 0) {
        usage = 0x0224; // AC Back
    } else if (strcmp(act, "play") == 0) {
        usage = 0x00CD; // Play/Pause
    } else if (strcmp(act, "vol_up") == 0) {
        usage = 0x00E9;
    } else if (strcmp(act, "vol_down") == 0) {
        usage = 0x00EA;
    } else if (strcmp(act, "next") == 0) {
        usage = 0x00B5;
    } else if (strcmp(act, "prev") == 0) {
        usage = 0x00B6;
    }
    if (usage != 0) {
        ble_agent_send_consumer(usage);
        sleep_abortable_ms(20);
        ble_agent_send_consumer(0);
    }
}

static void send_ping_reply(void)
{
    board_battery_t bat = board_get_battery();
    char reply[224];
    snprintf(reply, sizeof(reply),
             "{\"ok\":true,\"cmd\":\"ping\",\"hid\":%s,\"touch\":%s,\"bat\":%d,\"chg\":%s,\"sram_kb\":%u,\"psram_kb\":%u}",
             ble_agent_is_hid_ready() ? "true" : "false",
             ble_agent_is_touch_ready() ? "true" : "false",
             bat.percent,
             bat.charging ? "true" : "false",
             (unsigned)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024),
             (unsigned)(heap_caps_get_free_size(MALLOC_CAP_SPIRAM) / 1024));
    ble_agent_tx_notify(reply);
}

static void execute_json(cJSON *root)
{
    const cJSON *jcmd = cJSON_GetObjectItemCaseSensitive(root, "cmd");
    if (!cJSON_IsString(jcmd) || !jcmd->valuestring) {
        ble_agent_tx_notify("{\"ok\":false,\"err\":\"missing cmd\"}");
        return;
    }
    const char *cmd = jcmd->valuestring;

    if (strcmp(cmd, "ping") == 0) {
        emit_log("RX: ping");
        send_ping_reply();
        return;
    }
    if (strcmp(cmd, "wifi_set") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        const cJSON *jpass = cJSON_GetObjectItemCaseSensitive(root, "pass");
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            wifi_mgr_connect(jssid->valuestring, cJSON_IsString(jpass) ? jpass->valuestring : "");
            emit_log("WiFi: %.18s", jssid->valuestring);
            ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"wifi_set\"}");
        } else {
            ble_agent_tx_notify("{\"ok\":false,\"err\":\"missing ssid\"}");
        }
        return;
    }
    if (strcmp(cmd, "wifi_status") == 0) {
        wifi_mgr_status_t ws = wifi_mgr_get_status();
        char reply[192];
        snprintf(reply, sizeof(reply),
                 "{\"ok\":true,\"cmd\":\"wifi_status\",\"state\":%d,\"ssid\":\"%s\",\"ip\":\"%s\",\"rssi\":%d}",
                 (int)ws.state, ws.ssid, ws.ip, (int)ws.rssi);
        ble_agent_tx_notify(reply);
        return;
    }
    if (strcmp(cmd, "server_set") == 0) {
        const cJSON *jurl = cJSON_GetObjectItemCaseSensitive(root, "url");
        const cJSON *jid = cJSON_GetObjectItemCaseSensitive(root, "device_id");
        const cJSON *jtok = cJSON_GetObjectItemCaseSensitive(root, "token");
        wifi_mgr_set_server_cfg(
            cJSON_IsString(jurl) ? jurl->valuestring : NULL,
            cJSON_IsString(jid) ? jid->valuestring : NULL,
            cJSON_IsString(jtok) ? jtok->valuestring : NULL);
        ws_direct_notify_config_changed();
        emit_log("Server cfg saved");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"server_set\"}");
        return;
    }
    if (strcmp(cmd, "set_time") == 0) {
        const cJSON *jts = cJSON_GetObjectItemCaseSensitive(root, "ts");
        const cJSON *jtz = cJSON_GetObjectItemCaseSensitive(root, "tz");
        if (cJSON_IsNumber(jts)) {
            int64_t ts = (int64_t)jts->valuedouble;
            int tz = cJSON_IsNumber(jtz) ? jtz->valueint : 28800;
            board_rtc_set_unix(ts, tz);
            emit_log("RTC time synced");
            ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"set_time\"}");
        } else {
            ble_agent_tx_notify("{\"ok\":false,\"err\":\"missing ts\"}");
        }
        return;
    }
    if (strcmp(cmd, "double_tap") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(root, "x")) ? cJSON_GetObjectItem(root, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(root, "y")) ? cJSON_GetObjectItem(root, "y")->valueint : 500;
        if (ble_agent_is_touch_ready()) {
            do_touch_tap(x, y);
            sleep_abortable_ms(70);
            if (!s_abort) do_touch_tap(x, y);
        } else {
            move_to_normalized(x, y);
            if (!s_abort) do_click(1, true);
        }
        emit_log("DblTap (%d,%d)", x, y);
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"double_tap\"}");
        return;
    }
    if (strcmp(cmd, "long_press") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(root, "x")) ? cJSON_GetObjectItem(root, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(root, "y")) ? cJSON_GetObjectItem(root, "y")->valueint : 500;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(root, "ms")) ? cJSON_GetObjectItem(root, "ms")->valueint : 650;
        if (ble_agent_is_touch_ready()) {
            do_touch_long_press(x, y, ms);
        } else {
            move_to_normalized(x, y);
            if (!s_abort) {
                ble_agent_send_mouse(0x01, 0, 0, 0);
                sleep_abortable_ms(ms);
                ble_agent_send_mouse(0, 0, 0, 0);
            }
        }
        emit_log("Hold (%d,%d)", x, y);
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"long_press\"}");
        return;
    }
    if (strcmp(cmd, "cal") == 0) {
        const cJSON *sx = cJSON_GetObjectItemCaseSensitive(root, "sx");
        const cJSON *sy = cJSON_GetObjectItemCaseSensitive(root, "sy");
        if (cJSON_IsNumber(sx) && sx->valueint > 50) s_cal_width = sx->valueint;
        if (cJSON_IsNumber(sy) && sy->valueint > 50) s_cal_height = sy->valueint;
        emit_log("Cal: %d x %d", s_cal_width, s_cal_height);
        send_ping_reply();
        return;
    }
    if (strcmp(cmd, "move") == 0) {
        int dx = cJSON_IsNumber(cJSON_GetObjectItem(root, "dx")) ? cJSON_GetObjectItem(root, "dx")->valueint : 0;
        int dy = cJSON_IsNumber(cJSON_GetObjectItem(root, "dy")) ? cJSON_GetObjectItem(root, "dy")->valueint : 0;
        int wh = cJSON_IsNumber(cJSON_GetObjectItem(root, "wheel")) ? cJSON_GetObjectItem(root, "wheel")->valueint : 0;
        if (wh != 0) {
            ble_agent_send_mouse(0, 0, 0, (int8_t)wh);
        }
        if (dx != 0 || dy != 0) {
            move_relative(0, dx, dy, 8);
        }
        emit_log("Move (%d, %d)", dx, dy);
    } else if (strcmp(cmd, "click") == 0) {
        int btn = cJSON_IsNumber(cJSON_GetObjectItem(root, "btn")) ? cJSON_GetObjectItem(root, "btn")->valueint : 1;
        bool dbl = cJSON_IsTrue(cJSON_GetObjectItem(root, "dbl"));
        do_click((uint8_t)btn, dbl);
        emit_log(dbl ? "Double click" : "Click btn=%d", btn);
    } else if (strcmp(cmd, "tap_abs") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(root, "x")) ? cJSON_GetObjectItem(root, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(root, "y")) ? cJSON_GetObjectItem(root, "y")->valueint : 500;
        const cJSON *jmode = cJSON_GetObjectItemCaseSensitive(root, "mode");
        bool force_mouse = cJSON_IsString(jmode) && jmode->valuestring && strcmp(jmode->valuestring, "mouse") == 0;
        if (!force_mouse && ble_agent_is_touch_ready()) {
            do_touch_tap(x, y);
            emit_log("Touch (%d,%d)", x, y);
        } else {
            move_to_normalized(x, y);
            if (!s_abort) do_click(1, false);
            emit_log("TapM (%d,%d)", x, y);
        }
    } else if (strcmp(cmd, "swipe") == 0) {
        int x1 = cJSON_IsNumber(cJSON_GetObjectItem(root, "x1")) ? cJSON_GetObjectItem(root, "x1")->valueint : 500;
        int y1 = cJSON_IsNumber(cJSON_GetObjectItem(root, "y1")) ? cJSON_GetObjectItem(root, "y1")->valueint : 750;
        int x2 = cJSON_IsNumber(cJSON_GetObjectItem(root, "x2")) ? cJSON_GetObjectItem(root, "x2")->valueint : 500;
        int y2 = cJSON_IsNumber(cJSON_GetObjectItem(root, "y2")) ? cJSON_GetObjectItem(root, "y2")->valueint : 250;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(root, "ms")) ? cJSON_GetObjectItem(root, "ms")->valueint : 260;
        const cJSON *jmode = cJSON_GetObjectItemCaseSensitive(root, "mode");
        bool force_mouse = cJSON_IsString(jmode) && jmode->valuestring && strcmp(jmode->valuestring, "mouse") == 0;
        if (!force_mouse && ble_agent_is_touch_ready()) {
            do_touch_swipe(x1, y1, x2, y2, ms);
            emit_log("TSwipe %d,%d->%d,%d", x1, y1, x2, y2);
        } else {
            do_swipe(x1, y1, x2, y2, ms);
            emit_log("Swipe %d,%d->%d,%d", x1, y1, x2, y2);
        }
    } else if (strcmp(cmd, "scroll") == 0) {
        int v = cJSON_IsNumber(cJSON_GetObjectItem(root, "v")) ? cJSON_GetObjectItem(root, "v")->valueint : -3;
        int8_t step = v > 0 ? 1 : -1;
        int count = abs(v);
        if (count > 20) count = 20;
        for (int i = 0; i < count && !s_abort; i++) {
            ble_agent_send_mouse(0, 0, 0, step);
            sleep_abortable_ms(20);
        }
        emit_log("Scroll %d", v);
    } else if (strcmp(cmd, "key") == 0) {
        int mod = cJSON_IsNumber(cJSON_GetObjectItem(root, "mod")) ? cJSON_GetObjectItem(root, "mod")->valueint : 0;
        int code = cJSON_IsNumber(cJSON_GetObjectItem(root, "code")) ? cJSON_GetObjectItem(root, "code")->valueint : 0;
        do_key((uint8_t)mod, (uint8_t)code);
        emit_log("Key mod=%d code=%d", mod, code);
    } else if (strcmp(cmd, "text") == 0) {
        const cJSON *js = cJSON_GetObjectItemCaseSensitive(root, "s");
        if (cJSON_IsString(js) && js->valuestring) {
            do_text(js->valuestring);
            emit_log("Text: %.16s", js->valuestring);
        }
    } else if (strcmp(cmd, "media") == 0) {
        const cJSON *ja = cJSON_GetObjectItemCaseSensitive(root, "act");
        if (cJSON_IsString(ja) && ja->valuestring) {
            do_media(ja->valuestring);
            emit_log("Media: %s", ja->valuestring);
        }
    } else {
        ble_agent_tx_notify("{\"ok\":false,\"err\":\"unknown cmd\"}");
        emit_log("Unknown: %s", cmd);
        return;
    }

    char ack[96];
    snprintf(ack, sizeof(ack), "{\"ok\":true,\"cmd\":\"%s\"}", cmd);
    ble_agent_tx_notify(ack);
}

static void execute_shorthand(const char *s)
{
    while (*s && isspace((unsigned char)*s)) s++;
    if (strcmp(s, "ping") == 0) {
        emit_log("RX: ping");
        send_ping_reply();
    } else if (strcmp(s, "click") == 0) {
        do_click(1, false);
        emit_log("Click");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"click\"}");
    } else if (strcmp(s, "home") == 0) {
        do_media("home");
        emit_log("Home");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"home\"}");
    } else if (strcmp(s, "back") == 0) {
        do_media("back");
        emit_log("Back");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"back\"}");
    } else if (strcmp(s, "swipe_up") == 0) {
        if (ble_agent_is_touch_ready()) {
            do_touch_swipe(500, 750, 500, 250, 220);
        } else {
            do_swipe(500, 750, 500, 250, 240);
        }
        emit_log("Swipe UP");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"swipe_up\"}");
    } else if (strcmp(s, "swipe_down") == 0) {
        if (ble_agent_is_touch_ready()) {
            do_touch_swipe(500, 250, 500, 750, 220);
        } else {
            do_swipe(500, 250, 500, 750, 240);
        }
        emit_log("Swipe DOWN");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"swipe_down\"}");
    } else if (strcmp(s, "vol+") == 0) {
        do_media("vol_up");
        emit_log("Vol +");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"vol+\"}");
    } else if (strcmp(s, "vol-") == 0) {
        do_media("vol_down");
        emit_log("Vol -");
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"vol-\"}");
    } else if (strncmp(s, "move ", 5) == 0) {
        int dx = 0, dy = 0;
        if (sscanf(s + 5, "%d %d", &dx, &dy) == 2) {
            move_relative(0, dx, dy, 8);
            emit_log("Move (%d,%d)", dx, dy);
            ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"move\"}");
        }
    } else if (strncmp(s, "text ", 5) == 0) {
        do_text(s + 5);
        emit_log("Text: %.16s", s + 5);
        ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"text\"}");
    } else {
        emit_log("Err: %.18s", s);
        ble_agent_tx_notify("{\"ok\":false,\"err\":\"syntax\"}");
    }
}

static void cmd_worker_task(void *arg)
{
    (void)arg;
    cmd_msg_t msg;
    while (1) {
        if (xQueueReceive(s_cmd_queue, &msg, portMAX_DELAY) == pdTRUE) {
            s_abort = false;
            const char *p = msg.payload;
            while (*p && isspace((unsigned char)*p)) p++;
            if (*p == '{') {
                cJSON *root = cJSON_Parse(p);
                if (root) {
                    execute_json(root);
                    cJSON_Delete(root);
                } else {
                    emit_log("Invalid JSON");
                    ble_agent_tx_notify("{\"ok\":false,\"err\":\"bad json\"}");
                }
            } else {
                execute_shorthand(p);
            }
        }
    }
}

esp_err_t cmd_engine_init(cmd_log_cb_t log_cb)
{
    s_log_cb = log_cb;
    s_cmd_queue = xQueueCreate(CMD_QUEUE_DEPTH, sizeof(cmd_msg_t));
    if (!s_cmd_queue) {
        return ESP_ERR_NO_MEM;
    }
    BaseType_t ok = xTaskCreate(cmd_worker_task, "cmd_engine", 4096, NULL, 5, NULL);
    return ok == pdPASS ? ESP_OK : ESP_ERR_NO_MEM;
}

esp_err_t cmd_engine_enqueue(const char *cmd_str, size_t len)
{
    if (!s_cmd_queue || !cmd_str || len == 0) {
        return ESP_ERR_INVALID_ARG;
    }
    /* Fast-path emergency stop without waiting in queue */
    if ((len >= 4 && strncmp(cmd_str, "stop", 4) == 0) || strstr(cmd_str, "\"stop\"") != NULL) {
        cmd_engine_emergency_stop();
        return ESP_OK;
    }
    cmd_msg_t msg = {0};
    if (len >= CMD_MAX_LEN) {
        len = CMD_MAX_LEN - 1;
    }
    memcpy(msg.payload, cmd_str, len);
    msg.payload[len] = '\0';
    return xQueueSend(s_cmd_queue, &msg, 0) == pdTRUE ? ESP_OK : ESP_ERR_TIMEOUT;
}

void cmd_engine_emergency_stop(void)
{
    s_abort = true;
    if (s_cmd_queue) {
        xQueueReset(s_cmd_queue);
    }
    ble_agent_release_all();
    emit_log("STOPPED (released)");
    ble_agent_tx_notify("{\"ok\":true,\"cmd\":\"stop\"}");
}
