#include "ws_direct.h"
#include "ble_agent.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "ui_app.h"
#include "wifi_mgr.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "cJSON.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_websocket_client.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"

static const char *TAG = "ws_direct";

#define WS_RX_BUF_SIZE 4096
#define WS_RPC_QUEUE_DEPTH 4

typedef struct {
    char *json_text;
} ws_rpc_msg_t;

static volatile ws_direct_mode_t s_mode = WS_DIRECT_OFFLINE;
static volatile bool s_cfg_dirty = false;
static volatile bool s_ws_connected = false;
static volatile bool s_registered = false;

static esp_websocket_client_handle_t s_client = NULL;
static QueueHandle_t s_rpc_queue = NULL;
static char s_rx_buf[WS_RX_BUF_SIZE];
static size_t s_rx_len = 0;
static char s_reg_req_id[24] = "reg_esp_01";
static int64_t s_last_hb_us = 0;

static void ws_send_str(const char *str)
{
    if (!s_client || !str || !esp_websocket_client_is_connected(s_client)) {
        return;
    }
    esp_websocket_client_send_text(s_client, str, (int)strlen(str), pdMS_TO_TICKS(2000));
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

static void send_device_register(void)
{
    touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
    board_battery_t bat = board_get_battery();
    bool touch_ok = ble_agent_is_touch_ready();
    bool hid_ok = ble_agent_is_hid_ready();

    cJSON *root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "jsonrpc", "2.0");
    cJSON_AddStringToObject(root, "id", s_reg_req_id);
    cJSON_AddStringToObject(root, "method", "device.register");

    cJSON *params = cJSON_AddObjectToObject(root, "params");
    cJSON_AddStringToObject(params, "device_id", cfg.device_id);
    cJSON_AddStringToObject(params, "pool_name", "clean_hw");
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
    }

    cJSON_AddArrayToObject(params, "installed_packages");
    cJSON_AddBoolToObject(params, "esp32_ready", hid_ok);
    cJSON_AddBoolToObject(params, "esp32_touch_ready", touch_ok);
    cJSON_AddNumberToObject(params, "esp32_battery", bat.percent);
    cJSON_AddNumberToObject(params, "phone_battery", -1);
    cJSON_AddStringToObject(params, "app_version", "0.2.0-esp");

    ws_send_json(root);
    cJSON_Delete(root);
}

static void send_device_heartbeat(void)
{
    board_battery_t bat = board_get_battery();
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
    }

    cJSON_AddBoolToObject(params, "esp32_ready", hid_ok);
    cJSON_AddBoolToObject(params, "esp32_touch_ready", touch_ok);
    cJSON_AddNumberToObject(params, "esp32_battery", bat.percent);
    cJSON_AddNumberToObject(params, "phone_battery", -1);
    cJSON_AddBoolToObject(params, "screen_on", true);

    ws_send_json(root);
    cJSON_Delete(root);
}

/* Map a TouchLink Server action object to local ESP32 HID cmd_engine execution */
static bool execute_server_action(const cJSON *action)
{
    if (!cJSON_IsObject(action)) return false;
    const cJSON *jtype = cJSON_GetObjectItemCaseSensitive(action, "type");
    if (!cJSON_IsString(jtype) || !jtype->valuestring) return false;
    const char *type = jtype->valuestring;

    if (strcmp(type, "wait") == 0) {
        int ms = 800;
        const cJSON *jms = cJSON_GetObjectItemCaseSensitive(action, "ms");
        if (cJSON_IsNumber(jms)) ms = jms->valueint;
        if (ms < 50) ms = 50;
        if (ms > 10000) ms = 10000;
        vTaskDelay(pdMS_TO_TICKS(ms));
        return true;
    }

    char cmd_buf[224];
    int wait_ms = 120;

    if (strcmp(type, "esp_tap") == 0 || strcmp(type, "tap_coord") == 0 || strcmp(type, "click_node") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"tap_abs\",\"x\":%d,\"y\":%d}", x, y);
        wait_ms = 120;
    } else if (strcmp(type, "esp_double_tap") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"double_tap\",\"x\":%d,\"y\":%d}", x, y);
        wait_ms = 220;
    } else if (strcmp(type, "esp_long_press") == 0 || strcmp(type, "long_click_node") == 0) {
        int x = cJSON_IsNumber(cJSON_GetObjectItem(action, "x")) ? cJSON_GetObjectItem(action, "x")->valueint : 500;
        int y = cJSON_IsNumber(cJSON_GetObjectItem(action, "y")) ? cJSON_GetObjectItem(action, "y")->valueint : 500;
        int ms = cJSON_IsNumber(cJSON_GetObjectItem(action, "ms")) ? cJSON_GetObjectItem(action, "ms")->valueint : 650;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"long_press\",\"x\":%d,\"y\":%d,\"ms\":%d}", x, y, ms);
        wait_ms = ms + 120;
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
        wait_ms = ms + 120;
    } else if (strcmp(type, "esp_scroll") == 0) {
        int v = cJSON_IsNumber(cJSON_GetObjectItem(action, "v")) ? cJSON_GetObjectItem(action, "v")->valueint : -3;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"scroll\",\"v\":%d}", v);
        wait_ms = 200;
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
        esp_err_t rc = cmd_engine_enqueue(tmp, strlen(tmp));
        free(tmp);
        vTaskDelay(pdMS_TO_TICKS(150 + (int)strlen(s) * 45));
        return rc == ESP_OK;
    } else if (strcmp(type, "esp_key") == 0) {
        int mod = cJSON_IsNumber(cJSON_GetObjectItem(action, "mod")) ? cJSON_GetObjectItem(action, "mod")->valueint : 0;
        int code = cJSON_IsNumber(cJSON_GetObjectItem(action, "code")) ? cJSON_GetObjectItem(action, "code")->valueint : 0;
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"key\",\"mod\":%d,\"code\":%d}", mod, code);
        wait_ms = 120;
    } else if (strcmp(type, "esp_media") == 0 || strcmp(type, "global_action") == 0) {
        const cJSON *ja = cJSON_GetObjectItemCaseSensitive(action, "act");
        const char *act = (cJSON_IsString(ja) && ja->valuestring) ? ja->valuestring : "back";
        snprintf(cmd_buf, sizeof(cmd_buf), "{\"cmd\":\"media\",\"act\":\"%.16s\"}", act);
        wait_ms = 120;
    } else {
        ESP_LOGW(TAG, "Standalone ESP32 cannot execute software-only action: %s", type);
        return false;
    }

    esp_err_t rc = cmd_engine_enqueue(cmd_buf, strlen(cmd_buf));
    if (rc == ESP_OK) {
        vTaskDelay(pdMS_TO_TICKS(wait_ms));
        return true;
    }
    return false;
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

static void handle_rpc_frame(const char *json_str)
{
    cJSON *root = cJSON_Parse(json_str);
    if (!root) return;

    const cJSON *jid = cJSON_GetObjectItemCaseSensitive(root, "id");
    const cJSON *jmethod = cJSON_GetObjectItemCaseSensitive(root, "method");
    const char *id_str = (cJSON_IsString(jid) && jid->valuestring) ? jid->valuestring : NULL;

    /* Registration response from Server */
    if (!cJSON_IsString(jmethod)) {
        if (id_str && strcmp(id_str, s_reg_req_id) == 0) {
            if (!cJSON_GetObjectItemCaseSensitive(root, "error")) {
                s_registered = true;
                s_mode = WS_DIRECT_REGISTERED;
                s_last_hb_us = esp_timer_get_time();
                ui_app_post_cmd_log("Direct Server: ONLINE");
                ESP_LOGI(TAG, "Direct WS registered with TouchLink Server!");
            } else {
                ui_app_post_cmd_log("Server auth failed");
                ESP_LOGE(TAG, "Direct WS register rejected");
            }
        }
        cJSON_Delete(root);
        return;
    }

    const char *method = jmethod->valuestring;
    const cJSON *params = cJSON_GetObjectItemCaseSensitive(root, "params");
    int64_t t0_ms = esp_timer_get_time() / 1000LL;

    cJSON *reply = cJSON_CreateObject();
    cJSON_AddStringToObject(reply, "jsonrpc", "2.0");
    if (id_str) cJSON_AddStringToObject(reply, "id", id_str);
    cJSON *result = cJSON_AddObjectToObject(reply, "result");

    if (strcmp(method, "task.cancel") == 0 || strcmp(method, "emergency.stop") == 0) {
        cmd_engine_emergency_stop();
        cJSON_AddBoolToObject(result, "ok", true);
        ui_app_post_cmd_log("Server STOP received");
    } else if (strcmp(method, "env.reset") == 0) {
        cmd_engine_emergency_stop();
        const cJSON *jhome = params ? cJSON_GetObjectItemCaseSensitive(params, "go_home") : NULL;
        if (!jhome || cJSON_IsTrue(jhome)) {
            cmd_engine_enqueue("home", 4);
            vTaskDelay(pdMS_TO_TICKS(150));
        }
        cJSON_AddBoolToObject(result, "ok", true);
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
        bool ok = execute_server_action(act);
        cJSON_AddBoolToObject(result, "ok", ok);
        cJSON_AddStringToObject(result, "executor_actual", "esp32");
        cJSON_AddNumberToObject(result, "latency_ms", (double)((esp_timer_get_time() / 1000LL) - t0_ms));
        cJSON_AddItemToObject(result, "observation", build_minimal_obs());
    } else if (strcmp(method, "action.batch") == 0) {
        const cJSON *steps = params ? cJSON_GetObjectItemCaseSensitive(params, "steps") : NULL;
        bool all_ok = true;
        int executed = 0;
        if (cJSON_IsArray(steps)) {
            const cJSON *step = NULL;
            cJSON_ArrayForEach(step, steps) {
                const cJSON *act = cJSON_GetObjectItemCaseSensitive(step, "action");
                if (!act) act = step;
                bool ok = execute_server_action(act);
                executed++;
                if (!ok) {
                    all_ok = false;
                }
                const cJSON *jw = cJSON_GetObjectItemCaseSensitive(step, "wait_after_ms");
                if (cJSON_IsNumber(jw) && jw->valueint > 0) {
                    int w = jw->valueint > 5000 ? 5000 : jw->valueint;
                    vTaskDelay(pdMS_TO_TICKS(w));
                }
            }
        }
        cJSON_AddBoolToObject(result, "ok", all_ok);
        cJSON_AddNumberToObject(result, "executed_steps", executed);
        cJSON_AddStringToObject(result, "executor_actual", "esp32");
        cJSON_AddNumberToObject(result, "latency_ms", (double)((esp_timer_get_time() / 1000LL) - t0_ms));
        cJSON_AddItemToObject(result, "observation", build_minimal_obs());
    } else {
        cJSON_DeleteItemFromObject(reply, "result");
        cJSON *err = cJSON_AddObjectToObject(reply, "error");
        cJSON_AddNumberToObject(err, "code", -32601);
        cJSON_AddStringToObject(err, "message", "Method not supported on standalone ESP32");
    }

    if (id_str) {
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
                handle_rpc_frame(msg.json_text);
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

    switch (event_id) {
    case WEBSOCKET_EVENT_CONNECTED:
        s_ws_connected = true;
        s_registered = false;
        s_rx_len = 0;
        s_mode = WS_DIRECT_CONNECTING;
        ESP_LOGI(TAG, "Direct WS connected, sending device.register...");
        send_device_register();
        break;

    case WEBSOCKET_EVENT_DISCONNECTED:
    case WEBSOCKET_EVENT_CLOSED:
        s_ws_connected = false;
        s_registered = false;
        s_rx_len = 0;
        if (s_mode != WS_DIRECT_YIELDED_APP) {
            s_mode = wifi_mgr_is_connected() ? WS_DIRECT_CONNECTING : WS_DIRECT_OFFLINE;
        }
        break;

    case WEBSOCKET_EVENT_DATA:
        if (!data || data->op_code != 0x01 || data->data_len <= 0) break;
        if (data->payload_offset == 0) {
            s_rx_len = 0;
        }
        if (s_rx_len + (size_t)data->data_len < WS_RX_BUF_SIZE - 1) {
            memcpy(s_rx_buf + s_rx_len, data->data_ptr, (size_t)data->data_len);
            s_rx_len += (size_t)data->data_len;
            s_rx_buf[s_rx_len] = '\0';
        }
        if (data->payload_offset + data->data_len >= data->payload_len && s_rx_len > 0) {
            char *copy = strdup(s_rx_buf);
            s_rx_len = 0;
            if (copy) {
                ws_rpc_msg_t msg = {.json_text = copy};
                if (xQueueSend(s_rpc_queue, &msg, 0) != pdTRUE) {
                    free(copy);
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
    if (s_client) {
        esp_websocket_client_stop(s_client);
        esp_websocket_client_destroy(s_client);
        s_client = NULL;
    }
    s_ws_connected = false;
    s_registered = false;
}

static void start_ws_client(void)
{
    touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
    if (cfg.ws_url[0] == '\0' || cfg.device_id[0] == '\0') {
        return;
    }

    char full_uri[200];
    const char *sep = strchr(cfg.ws_url, '?') ? "&" : "?";
    snprintf(full_uri, sizeof(full_uri), "%s%sdevice_id=%s", cfg.ws_url, sep, cfg.device_id);

    char headers[160];
    snprintf(headers, sizeof(headers), "Authorization: Bearer %s\r\nX-Protocol-Version: 1.0\r\n", cfg.token);

    esp_websocket_client_config_t ws_cfg = {
        .uri = full_uri,
        .headers = headers,
        .reconnect_timeout_ms = 5000,
        .network_timeout_ms = 8000,
        .ping_interval_sec = 20,
        .buffer_size = 2048,
    };

    s_client = esp_websocket_client_init(&ws_cfg);
    if (!s_client) {
        ESP_LOGE(TAG, "esp_websocket_client_init failed");
        return;
    }
    esp_websocket_register_events(s_client, WEBSOCKET_EVENT_ANY, ws_event_handler, NULL);
    esp_websocket_client_start(s_client);
    ESP_LOGI(TAG, "Starting direct WS -> %s", full_uri);
}

/**
 * Dual-mode supervisor ("有 App 用 App，没 App 连 Server"):
 *  - Whenever TouchLink Android App is subscribed over BLE NUS -> stop direct WS (yield to App).
 *  - Whenever NO App is connected and Wi-Fi is up -> connect directly to TouchLink Server!
 */
static void ws_supervisor_task(void *arg)
{
    (void)arg;
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(500));

        bool app_on = ble_agent_is_app_connected();
        bool wifi_on = wifi_mgr_is_connected();

        if (app_on) {
            if (s_client) {
                ESP_LOGI(TAG, "Mobile App connected -> yielding direct Server WS to App");
                ui_app_post_cmd_log("Mode: App Bridge");
                stop_ws_client();
            }
            s_mode = WS_DIRECT_YIELDED_APP;
            continue;
        }

        if (!wifi_on) {
            if (s_client) {
                stop_ws_client();
            }
            s_mode = WS_DIRECT_OFFLINE;
            continue;
        }

        /* Standalone mode: Wi-Fi connected & no Mobile App -> direct Server WS! */
        if (s_cfg_dirty && s_client) {
            s_cfg_dirty = false;
            stop_ws_client();
        }

        if (!s_client) {
            s_mode = WS_DIRECT_CONNECTING;
            start_ws_client();
        } else if (s_registered) {
            s_mode = WS_DIRECT_REGISTERED;
            int64_t now_us = esp_timer_get_time();
            if (now_us - s_last_hb_us >= 15000000LL) {
                s_last_hb_us = now_us;
                send_device_heartbeat();
            }
        }
    }
}

esp_err_t ws_direct_init(void)
{
    s_rpc_queue = xQueueCreate(WS_RPC_QUEUE_DEPTH, sizeof(ws_rpc_msg_t));
    if (!s_rpc_queue) return ESP_ERR_NO_MEM;

    xTaskCreate(ws_rpc_worker_task, "ws_rpc_work", 6144, NULL, 4, NULL);
    xTaskCreate(ws_supervisor_task, "ws_super", 4096, NULL, 3, NULL);
    return ESP_OK;
}

ws_direct_mode_t ws_direct_get_mode(void)
{
    return s_mode;
}

void ws_direct_notify_config_changed(void)
{
    s_cfg_dirty = true;
}
