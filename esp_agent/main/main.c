#include "ble_agent.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "ui_app.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "esp_log.h"
#include "nvs_flash.h"

static const char *TAG = "touchlink";

static void on_ble_rx(const char *data, size_t len)
{
    cmd_engine_enqueue(data, len);
}

static void on_ble_state(ble_agent_state_t state, const char *peer_addr)
{
    ui_app_post_ble_state(state, peer_addr);
    if (state == BLE_AGENT_STATE_HID_READY) {
        ui_app_post_cmd_log("HID + GATT ready!");
    } else if (state == BLE_AGENT_STATE_CONNECTED) {
        ui_app_post_cmd_log("Connected, pairing...");
    } else if (state == BLE_AGENT_STATE_ADVERTISING) {
        ui_app_post_cmd_log("Pair Bluetooth: TouchLink");
    }
}

static void on_cmd_log(const char *summary)
{
    ui_app_post_cmd_log(summary);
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

    ESP_ERROR_CHECK(board_hw_init());
    ESP_ERROR_CHECK(cmd_engine_init(on_cmd_log));
    ESP_ERROR_CHECK(ble_agent_init(on_ble_rx, on_ble_state));
    ESP_ERROR_CHECK(wifi_mgr_init());
    ESP_ERROR_CHECK(ws_direct_init());

    ESP_LOGI(TAG, "TouchLink initialized successfully.");
}
