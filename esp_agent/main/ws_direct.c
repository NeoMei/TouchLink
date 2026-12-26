#include "ws_direct.h"
#include "ble_agent.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "tl_core.h"
#include "ui_app.h"
#include "wifi_mgr.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "cJSON.h"
#include "esp_app_desc.h"
#include "esp_crt_bundle.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_websocket_client.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"

static const char *TAG = "ws_direct";

#define WS_MAX_FRAME_BYTES TL_MAX_JSON_BYTES
#define WS_RPC_QUEUE_DEPTH 8

typedef struct {
    char *json_text;
    size_t json_len;
    uint32_t session_gen;
} ws_rpc_msg_t;

static volatile ws_direct_mode_t s_mode = WS_DIRECT_OFFLINE;
static volatile bool s_cfg_dirty = false;
static volatile bool s_stopped = false;
static volatile bool s_ws_connected = false;
static volatile bool s_registered = false;
static volatile bool s_client_closed = false;
static volatile uint32_t s_session_gen = 0;
static volatile uint32_t s_reg_seq = 0;

static SemaphoreHandle_t s_ws_mux = NULL;
static esp_websocket_client_handle_t s_client = NULL;
static QueueHandle_t s_rpc_queue = NULL;
static char *s_rx_dyn_buf = NULL;
static size_t s_rx_expected_len = 0;
static size_t s_rx_len = 0;
static bool s_rx_oversize = false;
static char s_rx_oversize_id[48] = "";
static volatile uint32_t s_stat_rx_frames = 0;
static volatile uint32_t s_stat_rx_parse_errors = 0;
static volatile uint32_t s_stat_rx_oversize_drops = 0;
static volatile uint32_t s_stat_tx_frames = 0;
static volatile uint32_t s_stat_disconnects = 0;
static char s_reg_req_id[24] = "reg_esp_01";
static int64_t s_last_hb_us = 0;
static int64_t s_reg_ok_us = 0;
static int64_t s_next_reconnect_us = 0;
static uint8_t s_close_streak = 0;

static void reset_rx_assembly(void)
{
    if (s_rx_dyn_buf) {
        free(s_rx_dyn_buf);
        s_rx_dyn_buf = NULL;
    }
    s_rx_expected_len = 0;
    s_rx_len = 0;
    s_rx_oversize = false;
    s_rx_oversize_id[0] = '\0';
}

static void extract_best_effort_id(const char *chunk, size_t len, char *out_id, size_t out_cap)
{
    if (!out_id || out_cap == 0) return;
    out_id[0] = '\0';
    if (!chunk || len < 8) return;
    char tmp[192];
    size_t n = len < sizeof(tmp) - 1 ? len : sizeof(tmp) - 1;
    memcpy(tmp, chunk, n);
    tmp[n] = '\0';
    const char *p = strstr(tmp, "\"id\"");
    if (!p) return;
    p += 4;
    while (*p && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) p++;
    if (*p != ':') return;
    p++;
    while (*p && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) p++;
    if (*p != '"') return;
    p++;
    size_t w = 0;
    while (*p && *p != '"' && *p != '\\' && (unsigned char)*p >= 0x20U && w + 1 < out_cap) {
        out_id[w++] = *p++;
    }
    if (*p == '"') {
        out_id[w] = '\0';
    } else {
        out_id[0] = '\0';
    }
}

static const int s_close_backoff_ms[] = { 2000, 4000, 8000, 15000, 30000 };

static void reset_close_backoff(void)
{
    s_close_streak = 0;
    s_next_reconnect_us = 0;
}

static void schedule_close_backoff(void)
{
    size_t max_idx = (sizeof(s_close_backoff_ms) / sizeof(s_close_backoff_ms[0])) - 1;
    size_t idx = s_close_streak <= max_idx ? s_close_streak : max_idx;
    int delay_ms = s_close_backoff_ms[idx];
    if (s_close_streak < max_idx) {
        s_close_streak++;
    }
    s_next_reconnect_us = esp_timer_get_time() + (int64_t)delay_ms * 1000LL;
}

static void ws_send_str(const char *str)
{
    if (!str || !s_ws_mux) return;
    if (xSemaphoreTake(s_ws_mux, pdMS_TO_TICKS(1500)) == pdTRUE) {
        if (s_client && esp_websocket_client_is_connected(s_client)) {
            if (esp_websocket_client_send_text(s_client, str, (int)strlen(str), pdMS_TO_TICKS(2000)) >= 0) {
                s_stat_tx_frames++;
            }
        }
        xSemaphoreGive(s_ws_mux);
    }
}

static void ws_send_rpc_error(const char *id_str, int code, const char *message)
{
    cJSON *reply = cJSON_CreateObject();
    if (!reply) return;
    cJSON_AddStringToObject(reply, "jsonrpc", "2.0");
    if (id_str && id_str[0]) {
        cJSON_AddStringToObject(reply, "id", id_str);
    } else {
        cJSON_AddNullToObject(reply, "id");
    }
    cJSON *err = cJSON_AddObjectToObject(reply, "error");
    cJSON_AddNumberToObject(err, "code", code);
    cJSON_AddStringToObject(err, "message", message ? message : "RPC error");
    char *s = cJSON_PrintUnformatted(reply);
    if (s) {
        ws_send_str(s);
        free(s);
    }
    cJSON_Delete(reply);
}

static void ws_send_json(cJSON *obj)
{
    if (!obj) return;
    char *s = cJSON_PrintUnformatted(obj);
    if (s) {
        ws_send_str(s);
        free(s);
    }
}

static bool sleep_abortable_gen(int ms, uint32_t gen)
{
    while (ms > 0) {
        if (cmd_engine_get_abort_gen() != gen) return false;
        int slice = ms > 15 ? 15 : ms;
        vTaskDelay(pdMS_TO_TICKS(slice));
        ms -= slice;
    }
    return cmd_engine_get_abort_gen() == gen;
}

static const char *reset_reason_name(esp_reset_reason_t r)
{
    switch (r) {
    case ESP_RST_POWERON: return "poweron";
    case ESP_RST_SW:      return "sw";
    case ESP_RST_PANIC:   return "panic";
    case ESP_RST_INT_WDT: return "int_wdt";
    case ESP_RST_TASK_WDT:return "task_wdt";
    case ESP_RST_BROWNOUT:return "brownout";
    default:              return "other";
    }
}

static void add_supported_methods_array(cJSON *params)
{
    static const char *const k_methods[] = {
        "action.exec",
        "action.batch",
        "observe.snapshot",
        "device.capabilities",
        "env.reset",
        "task.cancel",
        "emergency.stop",
    };
    cJSON *arr = cJSON_AddArrayToObject(params, "supported_methods");
    if (!arr) return;
    for (size_t i = 0; i < sizeof(k_methods) / sizeof(k_methods[0]); i++) {
        cJSON_AddItemToArray(arr, cJSON_CreateString(k_methods[i]));
    }
}

static void add_hw_health_fields(cJSON *params, const wifi_mgr_status_t *wst)
{
    cmd_engine_stats_t cs = {0};
    cmd_engine_get_stats(&cs);
    cJSON_AddNumberToObject(params, "min_free_heap",
                            (double)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL));
    cJSON_AddNumberToObject(params, "largest_dma_block",
                            (double)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA));
    cJSON_AddNumberToObject(params, "psram_free",
                            (double)heap_caps_get_free_size(MALLOC_CAP_SPIRAM));
    if (wst) {
        cJSON_AddNumberToObject(params, "wifi_channel", (int)wst->channel);
        cJSON_AddNumberToObject(params, "wifi_disconnects", (double)wst->disconnect_count);
    }
    cJSON_AddNumberToObject(params, "cmd_executed", (double)cs.executed_ok);
    cJSON_AddNumberToObject(params, "cmd_errors", (double)cs.executed_err);
    cJSON_AddNumberToObject(params, "cmd_max_us", (double)cs.max_exec_us);
}

static void send_device_register(void)
{
    uint32_t seq = ++s_reg_seq;
    snprintf(s_reg_req_id, sizeof(s_reg_req_id), "reg_esp_%lu", (unsigned long)seq);

    touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
    wifi_mgr_status_t wst = wifi_mgr_get_status();
    board_battery_t bat = board_get_battery();
    const esp_app_desc_t *app = esp_app_get_description();
    bool touch_ok = ble_agent_is_touch_ready();
    bool hid_ok = ble_agent_is_hid_ready();

    cJSON *root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "jsonrpc", "2.0");
    cJSON_AddStringToObject(root, "id", s_reg_req_id);
    cJSON_AddStringToObject(root, "method", "device.register");

    cJSON *params = cJSON_AddObjectToObject(root, "params");
    cJSON_AddStringToObject(params, "device_id", cfg.device_id);
    cJSON_AddStringToObject(params, "pool_name", "clean_hw");
    cJSON_AddStringToObject(params, "device_type", "esp32");
    cJSON_AddStringToObject(params, "model", "TouchLink-ESP32S3");
    cJSON_AddNumberToObject(params, "android_api", 0);
    cJSON_AddNumberToObject(params, "screen_w", 1000);
    cJSON_AddNumberToObject(params, "screen_h", 1000);

    cJSON *caps = cJSON_AddArrayToObject(params, "capabilities");
    cJSON_AddItemToArray(caps, cJSON_CreateString("clean_os"));
    cJSON_AddItemToArray(caps, cJSON_CreateString("standalone_hw"));
    cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_hid"));
    if (touch_ok) {
        cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_touch"));
        cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_multitouch"));
    }

    cJSON_AddArrayToObject(params, "installed_packages");
    cJSON_AddBoolToObject(params, "esp32_ready", hid_ok);
    cJSON_AddBoolToObject(params, "esp32_touch_ready", touch_ok);
    cJSON_AddNumberToObject(params, "esp32_battery", bat.percent);
    cJSON_AddNumberToObject(params, "phone_battery", -1);
    cJSON_AddStringToObject(params, "app_version", app ? app->version : "0.5.6");
    cJSON_AddStringToObject(params, "protocol_version", "1.1");
    add_supported_methods_array(params);
    cJSON_AddStringToObject(params, "firmware_version", app ? app->version : "0.5.6");
    cJSON_AddStringToObject(params, "reset_reason", reset_reason_name(esp_reset_reason()));
    add_hw_health_fields(params, &wst);

    ws_send_json(root);
    cJSON_Delete(root);
}

static void send_device_heartbeat(void)
{
    board_battery_t bat = board_get_battery();
    wifi_mgr_status_t wst = wifi_mgr_get_status();
    const esp_app_desc_t *app = esp_app_get_description();
    bool touch_ok = ble_agent_is_touch_ready();
    bool hid_ok = ble_agent_is_hid_ready();

    cJSON *root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "jsonrpc", "2.0");
    cJSON_AddStringToObject(root, "method", "device.heartbeat");

    cJSON *params = cJSON_AddObjectToObject(root, "params");
    cJSON_AddStringToObject(params, "foreground_pkg", "");
    cJSON_AddBoolToObject(params, "a11y_enabled", false);

    cJSON *caps = cJSON_AddArrayToObject(params, "capabilities");
    cJSON_AddItemToArray(caps, cJSON_CreateString("clean_os"));
    cJSON_AddItemToArray(caps, cJSON_CreateString("standalone_hw"));
    cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_hid"));
    if (touch_ok) {
        cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_touch"));
        cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_multitouch"));
    }

    cJSON_AddBoolToObject(params, "esp32_ready", hid_ok);
    cJSON_AddBoolToObject(params, "esp32_touch_ready", touch_ok);
    cJSON_AddNumberToObject(params, "esp32_battery", bat.percent);
    cJSON_AddNumberToObject(params, "phone_battery", -1);
    cJSON_AddBoolToObject(params, "screen_on", true);
    cJSON_AddNumberToObject(params, "uptime_s", (double)(esp_timer_get_time() / 1000000LL));
    cJSON_AddNumberToObject(params, "rssi", (int)wst.rssi);
    cJSON_AddStringToObject(params, "firmware_version", app ? app->version : "0.5.6");
    add_hw_health_fields(params, &wst);

    ws_send_json(root);
    cJSON_Delete(root);
}

/* Synchronously execute a TouchLink Server action through cmd_engine and return REAL completion status */
static bool execute_server_action(const cJSON *action, uint32_t gen, char *err_buf, size_t err_sz)
{
    if (err_buf && err_sz > 0) err_buf[0] = '\0';
    if (!cJSON_IsObject(action)) {
        if (err_buf) snprintf(err_buf, err_sz, "invalid_action");
        return false;
    }
    const cJSON *jtype = cJSON_GetObjectItemCaseSensitive(action, "type");
    if (!cJSON_IsString(jtype) || !jtype->valuestring) {
        if (err_buf) snprintf(err_buf, err_sz, "missing_type");
        return false;
    }
    const char *type = jtype->valuestring;

    if (strcmp(type, "wait") == 0) {
        int ms = 800;
        const cJSON *jms = cJSON_GetObjectItemCaseSensitive(action, "ms");
        if (cJSON_IsNumber(jms)) ms = jms->valueint;
        if (ms < 50) ms = 50;
        if (ms > 10000) ms = 10000;
        bool ok = sleep_abortable_gen(ms, gen);
        if (!ok && err_buf) snprintf(err_buf, err_sz, "aborted");
        return ok;
    }

    char cmd_buf[360];
    uint32_t timeout_ms = 4000;

    if (strcmp(type, "esp_tap") == 0 || strcmp(type, "tap_coord") == 0 || strcmp(type, "click_node") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"tap_abs\",\"x\":%d,\"y\":%d}", x, y);
    } else if (strcmp(type, "esp_double_tap") == 0 || strcmp(type, "double_tap") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"double_tap\",\"x\":%d,\"y\":%d}", x, y);
    } else if (strcmp(type, "esp_long_press") == 0 || strcmp(type, "long_click_node") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(action, "ms")) ? cJSON_GetObjectItem(action, "ms")->valueint : 650;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"long_press\",\"x\":%d,\"y\":%d,\"ms\":%d}", x, y, ms);
        timeout_ms = (uint32_t)(ms + 2500);
    } else if (strcmp(type, "esp_swipe") == 0 || strcmp(type, "swipe_coord") == 0 || strcmp(type, "scroll_node") == 0) {
        int x1 = 500, y1 = 760, x2 = 500, y2 = 260, ms = 280;
        if (strcmp(type, "scroll_node") == 0) {
            const cJSON *jdir = cJSON_GetObjectItemCaseSensitive(action, "direction");
            const char *dir = (cJSON_IsString(jdir) && jdir->valuestring) ? jdir->valuestring : "down";
            if (strcmp(dir, "up") == 0) { y1 = 300; y2 = 760; }
            else if (strcmp(dir, "left") == 0) { x1 = 820; y1 = 500; x2 = 180; y2 = 500; }
            else if (strcmp(dir, "right") == 0) { x1 = 180; y1 = 500; x2 = 820; y2 = 500; }
        } else {
            if (cJSON_IsNumber(cJSON_GetObjectItem(action, "x1"))) x1 = cJSON_GetObjectItem(action, "x1")->valueint;
            if (cJSON_IsNumber(cJSON_GetObjectItem(action, "y1"))) y1 = cJSON_GetObjectItem(action, "y1")->valueint;
            if (cJSON_IsNumber(cJSON_GetObjectItem(action, "x2"))) x2 = cJSON_GetObjectItem(action, "x2")->valueint;
            if (cJSON_IsNumber(cJSON_GetObjectItem(action, "y2"))) y2 = cJSON_GetObjectItem(action, "y2")->valueint;
            if (cJSON_IsNumber(cJSON_GetObjectItem(action, "ms"))) ms = cJSON_GetObjectItem(action, "ms")->valueint;
        }
        snprintf(cmd_buf, sizeof(cmd_buf),
                 "{\"cmd\":\"swipe\",\"x1\":%d,\"y1\":%d,\"x2\":%d,\"y2\":%d,\"ms\":%d}",
                 x1, y1, x2, y2, ms);
        timeout_ms = (uint32_t)(ms + 2500);
    } else if (strcmp(type, "esp_scroll") == 0) {
        int v = cJSON_IsNumber(cJSON_GetObjectItem(action, "v")) ? cJSON_GetObjectItem(action, "v")->valueint : -3;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"scroll\",\"v\":%d}", v);
    } else if (strcmp(type, "esp_pinch") == 0 || strcmp(type, "pinch") == 0) {
        int cx = cJSON_IsNumber(cJSON_GetObjectItem(action, "cx")) ? cJSON_GetObjectItem(action, "cx")->valueint
                 : (cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500);
        int cy = cJSON_IsNumber(cJSON_GetObjectItem(action, "cy")) ? cJSON_GetObjectItem(action, "cy")->valueint
                 : (cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500);
        const cJSON *jdir = cJSON_GetObjectItemCaseSensitive(action, "direction");
        if (!cJSON_IsString(jdir)) jdir = cJSON_GetObjectItemCaseSensitive(action, "dir");
        const char *dir = (cJSON_IsString(jdir) && jdir->valuestring && strcmp(jdir->valuestring, "out") == 0) ? "out" : "in";
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(action, "ms")) ? cJSON_GetObjectItem(action, "ms")->valueint : 400;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"pinch\",\"cx\":%d,\"cy\":%d,\"dir\":\"%s\",\"ms\":%d}", cx, cy, dir, ms);
        timeout_ms = (uint32_t)(ms + 2500);
    } else if (strcmp(type, "esp_rotate") == 0 || strcmp(type, "rotate") == 0) {
        int cx = cJSON_IsNumber(cJSON_GetObjectItem(action, "cx")) ? cJSON_GetObjectItem(action, "cx")->valueint : 500;
        int cy = cJSON_IsNumber(cJSON_GetObjectItem(action, "cy")) ? cJSON_GetObjectItem(action, "cy")->valueint : 500;
        int r = cJSON_IsNumber(cJSON_GetObjectItem(action, "r")) ? cJSON_GetObjectItem(action, "r")->valueint : 180;
        int deg = cJSON_IsNumber(cJSON_GetObjectItem(action, "deg")) ? cJSON_GetObjectItem(action, "deg")->valueint : 90;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(action, "ms")) ? cJSON_GetObjectItem(action, "ms")->valueint : 450;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"rotate\",\"cx\":%d,\"cy\":%d,\"r\":%d,\"deg\":%d,\"ms\":%d}", cx, cy, r, deg, ms);
        timeout_ms = (uint32_t)(ms + 2500);
    } else if (strcmp(type, "esp_text") == 0) {
        const cJSON *jt = cJSON_GetObjectItemCaseSensitive(action, "text");
        if (!cJSON_IsString(jt)) jt = cJSON_GetObjectItemCaseSensitive(action, "s");
        const char *s = (cJSON_IsString(jt) && jt->valuestring) ? jt->valuestring : "";
        cJSON *c = cJSON_CreateObject();
        cJSON_AddStringToObject(c, "cmd", "text");
        cJSON_AddStringToObject(c, "s", s);
        char *tmp = cJSON_PrintUnformatted(c);
        cJSON_Delete(c);
        if (!tmp) return false;
        cmd_exec_result_t res = {0};
        uint32_t txt_timeout = 3000 + (uint32_t)strlen(s) * 160U;
        esp_err_t rc = cmd_engine_exec_sync(tmp, strlen(tmp), txt_timeout, &res);
        free(tmp);
        if (!res.ok && err_buf) snprintf(err_buf, err_sz, "%s", res.err);
        return rc == ESP_OK && res.ok;
    } else if (strcmp(type, "esp_key") == 0) {
        int mod = cJSON_IsNumber(cJSON_GetObjectItem(action, "mod")) ? cJSON_GetObjectItem(action, "mod")->valueint : 0;
        int code = cJSON_IsNumber(cJSON_GetObjectItem(action, "code")) ? cJSON_GetObjectItem(action, "code")->valueint : 0;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"key\",\"mod\":%d,\"code\":%d}", mod, code);
    } else if (strcmp(type, "esp_media") == 0 || strcmp(type, "global_action") == 0) {
        const cJSON *ja = cJSON_GetObjectItemCaseSensitive(action, "act");
        const char *act = (cJSON_IsString(ja) && ja->valuestring) ? ja->valuestring : "back";
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"media\",\"act\":\"%.16s\"}", act);
    } else {
        ESP_LOGW(TAG, "Standalone ESP32 cannot execute software-only action: %s", type);
        if (err_buf) snprintf(err_buf, err_sz, "unsupported_action");
        return false;
    }

    cmd_exec_result_t res = {0};
    esp_err_t rc = cmd_engine_exec_sync(cmd_buf, strlen(cmd_buf), timeout_ms, &res);
    if (!res.ok && err_buf) snprintf(err_buf, err_sz, "%s", res.err);
    return rc == ESP_OK && res.ok;
}

static cJSON *build_minimal_obs(void)
{
    cJSON *obs = cJSON_CreateObject();
    cJSON_AddNumberToObject(obs, "ts_ms", (double)(esp_timer_get_time() / 1000LL));
    cJSON_AddStringToObject(obs, "pkg", "");
    cJSON_AddStringToObject(obs, "activity", "");
    cJSON_AddNumberToObject(obs, "screen_w", 1000);
    cJSON_AddNumberToObject(obs, "screen_h", 1000);
    cJSON_AddStringToObject(obs, "tree_hash", "esp_hw");
    cJSON_AddNumberToObject(obs, "node_count", 0);
    cJSON_AddArrayToObject(obs, "nodes");
    cJSON_AddNullToObject(obs, "screenshot_b64");
    cJSON_AddStringToObject(obs, "screenshot_source", "none");
    cJSON_AddBoolToObject(obs, "screenshot_blocked", false);
    return obs;
}

static void handle_rpc_frame(const char *json_str, size_t json_len, uint32_t msg_gen)
{
    if (msg_gen != s_session_gen || s_stopped || !s_ws_connected) return;
    cJSON *root = NULL;
    tl_json_err_t jerr = tl_json_parse_bounded(json_str, json_len, WS_MAX_FRAME_BYTES, &root);
    if (jerr != TL_JSON_OK || !root) {
        s_stat_rx_parse_errors++;
        char err_id[48] = "";
        extract_best_effort_id(json_str, json_len, err_id, sizeof(err_id));
        if (msg_gen == s_session_gen && s_ws_connected && !s_stopped) {
            ws_send_rpc_error(err_id[0] ? err_id : NULL,
                              jerr == TL_JSON_ERR_LIMIT ? -32600 : -32700,
                              jerr == TL_JSON_ERR_LIMIT ? "JSON depth/size limit exceeded" : "Parse error");
        }
        return;
    }

    const cJSON *raw_id = cJSON_GetObjectItemCaseSensitive(root, "id");
    const cJSON *jid = tl_json_unique_field(root, "id");
    const cJSON *raw_method = cJSON_GetObjectItemCaseSensitive(root, "method");
    const char *method = tl_json_unique_string(root, "method");
    if ((raw_id && !jid) || (raw_method && !method)) {
        s_stat_rx_parse_errors++;
        if (msg_gen == s_session_gen && s_ws_connected && !s_stopped) {
            ws_send_rpc_error(NULL, -32600, "Invalid Request: ambiguous or non-string id/method");
        }
        cJSON_Delete(root);
        return;
    }
    const char *id_str = (cJSON_IsString(jid) && jid->valuestring) ? jid->valuestring : NULL;

    /* Registration response from Server */
    if (!method) {
        if (id_str && strcmp(id_str, s_reg_req_id) == 0) {
            if (!cJSON_GetObjectItemCaseSensitive(root, "error")) {
                if (msg_gen == s_session_gen && s_ws_connected && !s_stopped) {
                    s_registered = true;
                    s_mode = WS_DIRECT_REGISTERED;
                    s_reg_ok_us = esp_timer_get_time();
                    s_last_hb_us = s_reg_ok_us;
                    ui_app_post_cmd_log("Direct Server: ONLINE");
                    ESP_LOGI(TAG, "Direct WS registered with TouchLink Server!");
                }
            } else {
                ui_app_post_cmd_log("Server auth failed");
                ESP_LOGE(TAG, "Direct WS register rejected");
            }
        }
        cJSON_Delete(root);
        return;
    }

    const cJSON *params = tl_json_unique_field(root, "params");
    int64_t t0_ms = esp_timer_get_time() / 1000LL;
    uint32_t gen = cmd_engine_get_abort_gen();

    cJSON *reply = cJSON_CreateObject();
    cJSON_AddStringToObject(reply, "jsonrpc", "2.0");
    if (id_str) cJSON_AddStringToObject(reply, "id", id_str);
    cJSON *result = cJSON_AddObjectToObject(reply, "result");

    if (strcmp(method, "task.cancel") == 0 || strcmp(method, "emergency.stop") == 0) {
        cmd_engine_emergency_stop();
        cJSON_AddBoolToObject(result, "ok", true);
        ui_app_post_cmd_log("Server STOP received");
    } else if (strcmp(method, "server.draining") == 0) {
        ESP_LOGI(TAG, "Server draining notification received");
        cJSON_Delete(reply);
        cJSON_Delete(root);
        return;
    } else if (strcmp(method, "env.reset") == 0) {
        cmd_engine_emergency_stop();
        const cJSON *jhome = params ? cJSON_GetObjectItemCaseSensitive(params, "go_home") : NULL;
        bool ok = true;
        if (!jhome || cJSON_IsTrue(jhome)) {
            cmd_exec_result_t res = {0};
            cmd_engine_exec_sync("home", 4, 2000, &res);
            ok = res.ok;
        }
        cJSON_AddBoolToObject(result, "ok", ok);
    } else if (strcmp(method, "observe.snapshot") == 0) {
        cJSON_AddBoolToObject(result, "ok", true);
        cJSON_AddItemToObject(result, "observation", build_minimal_obs());
    } else if (strcmp(method, "device.capabilities") == 0) {
        cJSON *caps = cJSON_AddArrayToObject(result, "capabilities");
        cJSON_AddItemToArray(caps, cJSON_CreateString("clean_os"));
        cJSON_AddItemToArray(caps, cJSON_CreateString("standalone_hw"));
        cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_hid"));
        if (ble_agent_is_touch_ready()) cJSON_AddItemToArray(caps, cJSON_CreateString("esp32_touch"));
        cJSON_AddStringToObject(result, "model", "TouchLink-ESP32S3");
    } else if (strcmp(method, "action.exec") == 0) {
        const cJSON *act = params ? cJSON_GetObjectItemCaseSensitive(params, "action") : NULL;
        if (!act) act = params;
        char err_buf[32] = "";
        bool ok = execute_server_action(act, gen, err_buf, sizeof(err_buf));
        cJSON_AddBoolToObject(result, "ok", ok);
        cJSON_AddStringToObject(result, "executor_actual", "esp32");
        if (err_buf[0]) cJSON_AddStringToObject(result, "detail", err_buf);
        cJSON_AddNumberToObject(result, "latency_ms", (double)((esp_timer_get_time() / 1000LL) - t0_ms));
        cJSON_AddItemToObject(result, "observation", build_minimal_obs());
    } else if (strcmp(method, "action.batch") == 0) {
        const cJSON *steps = params ? cJSON_GetObjectItemCaseSensitive(params, "steps") : NULL;
        bool stop_on_error = true;
        const cJSON *jstop = params ? cJSON_GetObjectItemCaseSensitive(params, "stop_on_error") : NULL;
        if (cJSON_IsBool(jstop)) stop_on_error = cJSON_IsTrue(jstop);

        bool all_ok = true;
        int executed = 0;
        char last_err[32] = "";
        if (cJSON_IsArray(steps)) {
            const cJSON *step = NULL;
            cJSON_ArrayForEach(step, steps) {
                if (cmd_engine_get_abort_gen() != gen) {
                    all_ok = false;
                    snprintf(last_err, sizeof(last_err), "aborted");
                    break;
                }
                const cJSON *act = cJSON_GetObjectItemCaseSensitive(step, "action");
                if (!act) act = step;
                bool ok = execute_server_action(act, gen, last_err, sizeof(last_err));
                executed++;
                if (!ok) {
                    all_ok = false;
                    if (stop_on_error) break;
                }
                const cJSON *jw = cJSON_GetObjectItemCaseSensitive(step, "wait_after_ms");
                if (cJSON_IsNumber(jw) && jw->valueint > 0) {
                    int w = jw->valueint > 5000 ? 5000 : jw->valueint;
                    if (!sleep_abortable_gen(w, gen)) {
                        all_ok = false;
                        snprintf(last_err, sizeof(last_err), "aborted");
                        break;
                    }
                }
            }
        }
        cJSON_AddBoolToObject(result, "ok", all_ok);
        cJSON_AddNumberToObject(result, "executed_steps", executed);
        cJSON_AddStringToObject(result, "executor_actual", "esp32");
        if (last_err[0]) cJSON_AddStringToObject(result, "detail", last_err);
        cJSON_AddNumberToObject(result, "latency_ms", (double)((esp_timer_get_time() / 1000LL) - t0_ms));
        cJSON_AddItemToObject(result, "observation", build_minimal_obs());
    } else {
        cJSON_DeleteItemFromObject(reply, "result");
        cJSON *err = cJSON_AddObjectToObject(reply, "error");
        cJSON_AddNumberToObject(err, "code", -32601);
        cJSON_AddStringToObject(err, "message", "Method not supported on standalone ESP32");
    }

    if (id_str && msg_gen == s_session_gen && s_ws_connected && !s_stopped) {
        ws_send_json(reply);
    }
    cJSON_Delete(reply);
    cJSON_Delete(root);
}

static void ws_rpc_worker_task(void *arg)
{
    (void)arg;
    ws_rpc_msg_t msg;
    while (1) {
        if (xQueueReceive(s_rpc_queue, &msg, portMAX_DELAY) == pdTRUE) {
            if (msg.json_text) {
                if (msg.session_gen == s_session_gen && !s_stopped && s_ws_connected &&
                    !ble_agent_is_app_connected()) {
                    handle_rpc_frame(msg.json_text, msg.json_len, msg.session_gen);
                }
                free(msg.json_text);
            }
        }
    }
}

static void ws_event_handler(void *arg, esp_event_base_t base, int32_t event_id, void *event_data)
{
    (void)arg;
    (void)base;
    esp_websocket_event_data_t *data = (esp_websocket_event_data_t *)event_data;
    if (!data || !s_client || data->client != s_client) {
        return;
    }

    switch (event_id) {
    case WEBSOCKET_EVENT_CONNECTED:
        s_ws_connected = true;
        s_registered = false;
        s_client_closed = false;
        reset_rx_assembly();
        if (!s_stopped && s_mode != WS_DIRECT_YIELDED_APP) {
            s_mode = WS_DIRECT_CONNECTING;
        }
        ESP_LOGI(TAG, "Direct WS connected, sending device.register...");
        send_device_register();
        break;

    case WEBSOCKET_EVENT_DISCONNECTED:
    case WEBSOCKET_EVENT_CLOSED: {
        bool was_connected = s_ws_connected;
        s_ws_connected = false;
        s_registered = false;
        reset_rx_assembly();
        s_session_gen++;
        if (event_id == WEBSOCKET_EVENT_CLOSED) {
            s_client_closed = true;
        }
        /* Dead-man safety: abort any in-flight HID action only if an active WS session dropped */
        if (was_connected) {
            s_stat_disconnects++;
            cmd_engine_emergency_stop();
        }
        if (s_stopped) {
            s_mode = WS_DIRECT_OFFLINE;
        } else if (s_mode != WS_DIRECT_YIELDED_APP) {
            s_mode = wifi_mgr_is_connected() ? WS_DIRECT_CONNECTING : WS_DIRECT_OFFLINE;
        }
        break;
    }

    case WEBSOCKET_EVENT_DATA:
        if (!data || data->op_code != 0x01 || data->data_len <= 0 || data->payload_len <= 0) break;
        if (data->payload_offset == 0) {
            reset_rx_assembly();
            size_t total_len = (size_t)data->payload_len;
            s_rx_expected_len = total_len;
            if (total_len > WS_MAX_FRAME_BYTES) {
                s_rx_oversize = true;
                extract_best_effort_id(data->data_ptr, (size_t)data->data_len,
                                       s_rx_oversize_id, sizeof(s_rx_oversize_id));
                s_stat_rx_oversize_drops++;
                ESP_LOGW(TAG, "Rejecting oversized WS frame (%u bytes > %u)",
                         (unsigned)total_len, (unsigned)WS_MAX_FRAME_BYTES);
            } else {
                s_rx_dyn_buf = (char *)heap_caps_malloc_prefer(
                    total_len + 1U, 2, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT, MALLOC_CAP_8BIT);
                if (!s_rx_dyn_buf) {
                    s_rx_oversize = true;
                    extract_best_effort_id(data->data_ptr, (size_t)data->data_len,
                                           s_rx_oversize_id, sizeof(s_rx_oversize_id));
                }
            }
        }

        if (s_rx_oversize) {
            if ((size_t)data->payload_offset + (size_t)data->data_len >= s_rx_expected_len) {
                if (s_rx_oversize_id[0]) {
                    ws_send_rpc_error(s_rx_oversize_id, -32600, "Frame exceeds 16KB device limit");
                }
                reset_rx_assembly();
            }
            break;
        }

        if (s_rx_dyn_buf &&
            (size_t)data->payload_offset == s_rx_len &&
            s_rx_len + (size_t)data->data_len <= s_rx_expected_len) {
            memcpy(s_rx_dyn_buf + s_rx_len, data->data_ptr, (size_t)data->data_len);
            s_rx_len += (size_t)data->data_len;
            s_rx_dyn_buf[s_rx_len] = '\0';
        } else {
            reset_rx_assembly();
            break;
        }

        if (s_rx_len == s_rx_expected_len && s_rx_len > 0) {
            s_stat_rx_frames++;
            /* Zero-false-positive fast-path emergency stop (<5ms): never wait behind action.batch! */
            if (tl_is_stop_command(s_rx_dyn_buf, s_rx_len)) {
                cmd_engine_emergency_stop();
            }
            ws_rpc_msg_t msg = {
                .json_text = s_rx_dyn_buf,
                .json_len = s_rx_len,
                .session_gen = s_session_gen,
            };
            s_rx_dyn_buf = NULL;
            s_rx_len = 0;
            s_rx_expected_len = 0;
            if (xQueueSend(s_rpc_queue, &msg, 0) != pdTRUE) {
                ESP_LOGW(TAG, "WS RPC queue full, dropping frame");
                char err_id[48] = "";
                extract_best_effort_id(msg.json_text, msg.json_len, err_id, sizeof(err_id));
                free(msg.json_text);
                if (err_id[0]) {
                    ws_send_rpc_error(err_id, -32005, "Device RPC queue busy");
                }
            }
        }
        break;

    default:
        break;
    }
}

static void stop_ws_client(void)
{
    if (!s_ws_mux) return;
    esp_websocket_client_handle_t old = NULL;
    bool was_connected = false;
    bool was_closed = false;
    if (xSemaphoreTake(s_ws_mux, portMAX_DELAY) == pdTRUE) {
        old = s_client;
        was_connected = s_ws_connected;
        was_closed = s_client_closed;
        s_client = NULL;
        s_client_closed = false;
        s_ws_connected = false;
        s_registered = false;
        reset_rx_assembly();
        s_session_gen++;
        xSemaphoreGive(s_ws_mux);
    }
    if (old) {
        if (was_connected) {
            cmd_engine_emergency_stop();
        }
        if (!was_closed) {
            esp_websocket_client_stop(old);
        }
        esp_websocket_client_destroy(old);
    }
}

static void start_ws_client(void)
{
    if (s_stopped || ble_agent_is_app_connected() || !wifi_mgr_is_connected()) {
        return;
    }
    touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
    if (cfg.ws_url[0] == '\0' || cfg.device_id[0] == '\0') {
        return;
    }

    char full_uri[200];
    const char *sep = strchr(cfg.ws_url, '?') ? "&" : "?";
    snprintf(full_uri, sizeof(full_uri), "%s%sdevice_id=%s", cfg.ws_url, sep, cfg.device_id);

    char headers[160];
    snprintf(headers, sizeof(headers), "Authorization: Bearer %s\r\nX-Protocol-Version: 1.1\r\n", cfg.token);

    esp_websocket_client_config_t ws_cfg = {
        .uri = full_uri,
        .headers = headers,
        .reconnect_timeout_ms = 30000,
        .network_timeout_ms = 8000,
        .ping_interval_sec = 20,
        .buffer_size = 2048,
        .crt_bundle_attach = esp_crt_bundle_attach, /* Enables wss:// TLS out of the box */
    };

    esp_websocket_client_handle_t cli = esp_websocket_client_init(&ws_cfg);
    if (!cli) {
        ESP_LOGE(TAG, "esp_websocket_client_init failed");
        schedule_close_backoff();
        return;
    }
    bool armed = false;
    if (xSemaphoreTake(s_ws_mux, portMAX_DELAY) == pdTRUE) {
        if (!s_client && !s_stopped && !ble_agent_is_app_connected() && wifi_mgr_is_connected()) {
            s_client = cli;
            s_client_closed = false;
            s_ws_connected = false;
            s_registered = false;
            reset_rx_assembly();
            s_session_gen++;
            armed = true;
        }
        xSemaphoreGive(s_ws_mux);
    }
    if (!armed) {
        esp_websocket_client_destroy(cli);
        return;
    }
    esp_websocket_register_events(cli, WEBSOCKET_EVENT_ANY, ws_event_handler, NULL);
    esp_err_t rc = esp_websocket_client_start(cli);
    if (rc != ESP_OK) {
        ESP_LOGE(TAG, "esp_websocket_client_start failed (%d)", rc);
        if (xSemaphoreTake(s_ws_mux, portMAX_DELAY) == pdTRUE) {
            if (s_client == cli) {
                s_client = NULL;
                s_session_gen++;
            }
            xSemaphoreGive(s_ws_mux);
        }
        esp_websocket_client_destroy(cli);
        schedule_close_backoff();
        return;
    }
    ESP_LOGI(TAG, "Starting direct WS -> %s", full_uri);
}

/**
 * Dual-mode supervisor ("有 App 用 App，没 App 连 Server"):
 *  - Whenever TouchLink Android App is actively connected over BLE NUS -> stop direct WS (yield to App).
 *  - Whenever NO App is active and Wi-Fi is up -> connect directly to TouchLink Server!
 */
static void ws_supervisor_task(void *arg)
{
    (void)arg;
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(500));

        if (s_stopped) {
            if (s_client) {
                stop_ws_client();
            }
            s_cfg_dirty = false;
            reset_close_backoff();
            s_mode = WS_DIRECT_OFFLINE;
            continue;
        }

        bool app_on = ble_agent_is_app_connected();
        bool wifi_on = wifi_mgr_is_connected();

        if (app_on) {
            if (s_client) {
                ESP_LOGI(TAG, "Mobile App connected -> yielding direct Server WS to App");
                ui_app_post_cmd_log("Mode: App Bridge");
                stop_ws_client();
            }
            s_cfg_dirty = false;
            reset_close_backoff();
            s_mode = WS_DIRECT_YIELDED_APP;
            continue;
        }

        if (!wifi_on) {
            if (s_client) {
                stop_ws_client();
            }
            s_cfg_dirty = false;
            reset_close_backoff();
            s_mode = WS_DIRECT_OFFLINE;
            continue;
        }

        /* Standalone mode: Wi-Fi connected & no Mobile App -> direct Server WS! */
        if (s_cfg_dirty) {
            s_cfg_dirty = false;
            if (s_client) {
                stop_ws_client();
            }
            reset_close_backoff();
        }

        if (s_client && s_client_closed) {
            ESP_LOGI(TAG, "Direct WS closed by server, recycling handle for backoff reconnect");
            stop_ws_client();
            schedule_close_backoff();
        }

        if (!s_client) {
            touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
            if (cfg.ws_url[0] == '\0' || cfg.device_id[0] == '\0') {
                s_mode = WS_DIRECT_OFFLINE;
                continue;
            }
            s_mode = WS_DIRECT_CONNECTING;
            if (esp_timer_get_time() >= s_next_reconnect_us) {
                start_ws_client();
            }
        } else if (s_registered) {
            s_mode = WS_DIRECT_REGISTERED;
            int64_t now_us = esp_timer_get_time();
            if (s_close_streak > 0 && now_us - s_reg_ok_us >= 10000000LL) {
                s_close_streak = 0;
            }
            if (now_us - s_last_hb_us >= 15000000LL) {
                s_last_hb_us = now_us;
                send_device_heartbeat();
            }
        }
    }
}

esp_err_t ws_direct_init(void)
{
    s_stopped = false;
    reset_close_backoff();
    s_ws_mux = xSemaphoreCreateMutex();
    s_rpc_queue = xQueueCreate(WS_RPC_QUEUE_DEPTH, sizeof(ws_rpc_msg_t));
    if (!s_ws_mux || !s_rpc_queue) return ESP_ERR_NO_MEM;

    xTaskCreateWithCaps(ws_rpc_worker_task, "ws_rpc_work", 6144, NULL, 4, NULL, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    xTaskCreateWithCaps(ws_supervisor_task, "ws_super", 4096, NULL, 3, NULL, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    return ESP_OK;
}

void ws_direct_stop(void)
{
    s_stopped = true;
    reset_close_backoff();
    stop_ws_client();
    s_mode = WS_DIRECT_OFFLINE;
}

void ws_direct_start(void)
{
    reset_close_backoff();
    s_stopped = false;
}

ws_direct_mode_t ws_direct_get_mode(void)
{
    return s_mode;
}

void ws_direct_notify_config_changed(void)
{
    s_cfg_dirty = true;
}

void ws_direct_get_stats(ws_direct_stats_t *out)
{
    if (!out) return;
    out->rx_frames = s_stat_rx_frames;
    out->rx_parse_errors = s_stat_rx_parse_errors;
    out->rx_oversize_drops = s_stat_rx_oversize_drops;
    out->tx_frames = s_stat_tx_frames;
    out->disconnects = s_stat_disconnects;
}
