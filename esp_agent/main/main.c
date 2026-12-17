#include "ble_agent.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "ui_app.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "cJSON.h"
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"

#include <stdio.h>
#include <string.h>

static const char *TAG = "touchlink";
static bool s_was_ble_connected = false;

static void on_ble_rx(const char *data, size_t len)
{
    cmd_engine_enqueue(data, len);
}

static void on_ble_state(ble_agent_state_t state, const char *peer_addr)
{
    ui_app_post_ble_state(state, peer_addr);
    if (state == BLE_AGENT_STATE_HID_READY) {
        s_was_ble_connected = true;
        ui_app_post_cmd_log("HID + GATT ready!");
    } else if (state == BLE_AGENT_STATE_CONNECTED) {
        s_was_ble_connected = true;
        ui_app_post_cmd_log("Connected, pairing...");
    } else if (state == BLE_AGENT_STATE_ADVERTISING) {
        if (s_was_ble_connected) {
            s_was_ble_connected = false;
            /* Prevent stuck fingers/keys or half-typed text resuming after BLE drop */
            cmd_engine_emergency_stop();
        }
        ui_app_post_cmd_log("Pair Bluetooth: TouchLink");
    }
}

static void on_cmd_log(const char *summary)
{
    ui_app_post_cmd_log(summary);
}

/* PWR key: short press toggles the screen, long press powers off */
static void on_power_key(board_pwr_key_event_t evt)
{
    switch (evt) {
    case BOARD_PWR_KEY_SHORT:
        ui_app_post_screen_toggle();
        break;
    case BOARD_PWR_KEY_LONG:
        ui_app_post_power_off(false);
        break;
    case BOARD_PWR_KEY_POWEROFF_FAILED:
        ui_app_post_power_off(true);
        break;
    }
}

static void handle_serial_json_line(const char *line)
{
    cJSON *root = cJSON_Parse(line);
    if (!root) return;
    const cJSON *jcmd = cJSON_GetObjectItemCaseSensitive(root, "cmd");
    if (!cJSON_IsString(jcmd) || !jcmd->valuestring) {
        cJSON_Delete(root);
        return;
    }
    const char *cmd = jcmd->valuestring;
    cJSON *resp = cJSON_CreateObject();
    cJSON_AddStringToObject(resp, "cmd", cmd);

    if (strcmp(cmd, "wifi_save") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        const cJSON *jpass = cJSON_GetObjectItemCaseSensitive(root, "pass");
        const cJSON *jconn = cJSON_GetObjectItemCaseSensitive(root, "connect");
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            const char *pw = cJSON_IsString(jpass) ? jpass->valuestring : "";
            esp_err_t rc = wifi_mgr_save_credential(jssid->valuestring, pw);
            if (rc == ESP_OK && cJSON_IsTrue(jconn)) {
                wifi_mgr_connect_saved(jssid->valuestring);
            }
            cJSON_AddBoolToObject(resp, "ok", rc == ESP_OK);
            cJSON_AddNumberToObject(resp, "saved_count", (int)wifi_mgr_get_status().saved_count);
        } else {
            cJSON_AddBoolToObject(resp, "ok", false);
            cJSON_AddStringToObject(resp, "err", "missing_ssid");
        }
    } else if (strcmp(cmd, "wifi_set") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        const cJSON *jpass = cJSON_GetObjectItemCaseSensitive(root, "pass");
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            esp_err_t rc = (!cJSON_IsString(jpass) && wifi_mgr_is_saved(jssid->valuestring))
                               ? wifi_mgr_connect_saved(jssid->valuestring)
                               : wifi_mgr_connect(jssid->valuestring, cJSON_IsString(jpass) ? jpass->valuestring : "");
            cJSON_AddBoolToObject(resp, "ok", rc == ESP_OK);
        } else {
            cJSON_AddBoolToObject(resp, "ok", false);
            cJSON_AddStringToObject(resp, "err", "missing_ssid");
        }
    } else if (strcmp(cmd, "wifi_saved_list") == 0) {
        wifi_mgr_saved_ap_t saved[WIFI_MGR_MAX_SAVED_APS];
        size_t cnt = wifi_mgr_get_saved_aps(saved, WIFI_MGR_MAX_SAVED_APS, NULL);
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddBoolToObject(resp, "auto_connect", wifi_mgr_get_auto_connect());
        cJSON *arr = cJSON_AddArrayToObject(resp, "ssids");
        for (size_t i = 0; i < cnt; i++) {
            cJSON_AddItemToArray(arr, cJSON_CreateString(saved[i].ssid));
        }
    } else if (strcmp(cmd, "wifi_scan_list") == 0) {
        const cJSON *jrescan = cJSON_GetObjectItemCaseSensitive(root, "rescan");
        if (cJSON_IsTrue(jrescan)) {
            wifi_mgr_start_scan();
        }
        wifi_mgr_ap_t aps[WIFI_MGR_MAX_SCAN_APS];
        size_t cnt = wifi_mgr_get_scan_results(aps, WIFI_MGR_MAX_SCAN_APS, NULL);
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON *arr = cJSON_AddArrayToObject(resp, "aps");
        for (size_t i = 0; i < cnt; i++) {
            cJSON *item = cJSON_CreateObject();
            cJSON_AddStringToObject(item, "ssid", aps[i].ssid);
            cJSON_AddNumberToObject(item, "rssi", (int)aps[i].rssi);
            cJSON_AddBoolToObject(item, "saved", aps[i].saved);
            cJSON_AddBoolToObject(item, "enc", aps[i].encrypted);
            cJSON_AddItemToArray(arr, item);
        }
    } else if (strcmp(cmd, "wifi_status") == 0) {
        wifi_mgr_status_t ws = wifi_mgr_get_status();
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddNumberToObject(resp, "state", (int)ws.state);
        cJSON_AddStringToObject(resp, "ssid", ws.ssid);
        cJSON_AddStringToObject(resp, "ip", ws.ip);
        cJSON_AddNumberToObject(resp, "rssi", (int)ws.rssi);
        cJSON_AddNumberToObject(resp, "saved_count", (int)ws.saved_count);
        cJSON_AddBoolToObject(resp, "auto_connect", ws.auto_connect);
    } else if (strcmp(cmd, "wifi_forget") == 0) {
        const cJSON *jssid = cJSON_GetObjectItemCaseSensitive(root, "ssid");
        if (cJSON_IsString(jssid) && jssid->valuestring && jssid->valuestring[0]) {
            esp_err_t rc = wifi_mgr_forget_ssid(jssid->valuestring);
            cJSON_AddBoolToObject(resp, "ok", rc == ESP_OK);
        } else {
            wifi_mgr_forget();
            cJSON_AddBoolToObject(resp, "ok", true);
        }
    } else {
        cJSON_AddBoolToObject(resp, "ok", false);
        cJSON_AddStringToObject(resp, "err", "unknown_cmd");
    }

    char *out = cJSON_PrintUnformatted(resp);
    if (out) {
        printf("SERIAL_JSON:%s\n", out);
        fflush(stdout);
        cJSON_free(out);
    }
    cJSON_Delete(resp);
    cJSON_Delete(root);
}

static void serial_cli_task(void *arg)
{
    (void)arg;
    char buf[256];
    size_t pos = 0;
    while (1) {
        int ch = fgetc(stdin);
        if (ch == EOF) {
            clearerr(stdin);
            vTaskDelay(pdMS_TO_TICKS(30));
            continue;
        }
        if (ch == '\r' || ch == '\n') {
            if (pos > 0) {
                buf[pos] = '\0';
                if (buf[0] == '{') {
                    handle_serial_json_line(buf);
                }
                pos = 0;
            }
        } else if (pos + 1 < sizeof(buf)) {
            buf[pos++] = (char)ch;
        }
    }
}

void app_main(void)
{
    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES || ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ret = nvs_flash_init();
    }
    ESP_ERROR_CHECK(ret);

    ESP_LOGI(TAG, "Starting TouchLink HID (NimBLE HID + GATT + LVGL 9)...");

    lv_display_t *disp = bsp_display_start();
    bsp_display_brightness_set(80);

    bsp_display_lock(0);
    /* Boost LVGL refresh to 100Hz (10ms) and touch polling to 125Hz (8ms) */
    if (disp) {
        lv_timer_t *refr_tmr = lv_display_get_refr_timer(disp);
        if (refr_tmr) {
            lv_timer_set_period(refr_tmr, 10);
        }
    }
    lv_indev_t *indev = bsp_display_get_input_dev();
    if (indev) {
        lv_timer_t *rd_tmr = lv_indev_get_read_timer(indev);
        if (rd_tmr) {
            lv_timer_set_period(rd_tmr, 8);
        }
    }
    ui_app_create();
    bsp_display_unlock();

    board_set_power_key_cb(on_power_key);
    ESP_ERROR_CHECK(board_hw_init());
    ESP_ERROR_CHECK(cmd_engine_init(on_cmd_log));
    ESP_ERROR_CHECK(ble_agent_init(on_ble_rx, on_ble_state));
    ESP_ERROR_CHECK(wifi_mgr_init());
    ESP_ERROR_CHECK(ws_direct_init());
    xTaskCreate(serial_cli_task, "serial_cli", 4096, NULL, 2, NULL);

    /* Confirm firmware health for OTA rollback safety */
    esp_ota_mark_app_valid_cancel_rollback();
    ESP_LOGI(TAG, "TouchLink initialized successfully.");
}
