#include "ble_agent.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "screen_mirror.h"
#include "tl_core.h"
#include "ui_app.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "cJSON.h"
#include "driver/spi_master.h"
#include "esp_heap_caps.h"
#include "esp_lcd_panel_io.h"
#include "esp_lcd_panel_ops.h"
#include "esp_lcd_panel_vendor.h"
#include "esp_lcd_touch.h"
#include "esp_log.h"
#include "esp_lvgl_port.h"
#include "bsp/touch.h"
#include "esp_ota_ops.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "lvgl.h"
#include "nvs_flash.h"

#include <stdio.h>
#include <string.h>

#if LV_USE_STDLIB_MALLOC == LV_STDLIB_CUSTOM
/* Route LVGL widgets, styles, and QR buffers into 8MB Octal PSRAM so multi-app UI
 * never competes with Wi-Fi / NimBLE / SPI DMA for precious internal DMA SRAM.
 * Display flush buffers are allocated separately via heap_caps_malloc(MALLOC_CAP_DMA). */
void lv_mem_init(void) {}
void lv_mem_deinit(void) {}
lv_mem_pool_t lv_mem_add_pool(void *mem, size_t bytes)
{
    LV_UNUSED(mem);
    LV_UNUSED(bytes);
    return NULL;
}
void lv_mem_remove_pool(lv_mem_pool_t pool)
{
    LV_UNUSED(pool);
}
void *lv_malloc_core(size_t size)
{
    return heap_caps_malloc_prefer(size, 2, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT, MALLOC_CAP_8BIT);
}
void *lv_realloc_core(void *p, size_t new_size)
{
    return heap_caps_realloc_prefer(p, new_size, 2, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT, MALLOC_CAP_8BIT);
}
void lv_free_core(void *p)
{
    heap_caps_free(p);
}
void lv_mem_monitor_core(lv_mem_monitor_t *mon_p)
{
    LV_UNUSED(mon_p);
}
lv_result_t lv_mem_test_core(void)
{
    return LV_RESULT_OK;
}
#endif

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

static void handle_serial_text_cmd(const char *raw_line)
{
    while (*raw_line == ' ' || *raw_line == '\t') raw_line++;
    const char *sub = NULL;
    if (strncmp(raw_line, "tl ", 3) == 0) {
        sub = raw_line + 3;
    } else if (strncmp(raw_line, "live ", 5) == 0) {
        sub = raw_line + 5;
    } else if (strcmp(raw_line, "stop") == 0) {
        sub = "stop";
    }
    if (!sub) return;
    while (*sub == ' ' || *sub == '\t') sub++;

    if (strcmp(sub, "mirror-on") == 0) {
        screen_mirror_enable(true);
    } else if (strcmp(sub, "mirror-off") == 0) {
        screen_mirror_enable(false);
    } else if (strcmp(sub, "mirror-key") == 0) {
        screen_mirror_request_keyframe();
    } else if (strcmp(sub, "mirror-status") == 0) {
        screen_mirror_log_status();
    } else if (strcmp(sub, "screenshot") == 0) {
        screen_mirror_capture_screenshot();
    } else if (strcmp(sub, "stop") == 0) {
        cmd_engine_emergency_stop();
    } else if (strcmp(sub, "wifi-next") == 0) {
        esp_err_t rc = wifi_mgr_cycle_next();
        ESP_LOGI(TAG, "wifi-next -> %s", esp_err_to_name(rc));
    } else if (strcmp(sub, "audio-test") == 0) {
        board_audio_diag_t diag = {0};
        esp_err_t rc = board_audio_run_diagnostic(&diag);
        printf("TL_AUDIO_DIAG:{\"ok\":%s,\"sr\":%lu,\"samples\":%lu,\"mic1_peak\":%d,\"mic2_peak\":%d,\"rms\":%u,\"ms\":%lu}\n",
               rc == ESP_OK ? "true" : "false",
               (unsigned long)diag.sample_rate_hz,
               (unsigned long)diag.frames_transferred,
               (int)diag.mic1_peak,
               (int)diag.mic2_peak,
               (unsigned)diag.mic_rms,
               (unsigned long)diag.elapsed_ms);
        fflush(stdout);
    } else if (strcmp(sub, "status") == 0 || strcmp(sub, "diagnostics") == 0) {
        wifi_mgr_status_t ws = wifi_mgr_get_status();
        board_battery_t bat = board_get_battery();
        cmd_engine_stats_t cs = {0};
        ws_direct_stats_t ds = {0};
        screen_mirror_stats_t ms = {0};
        cmd_engine_get_stats(&cs);
        ws_direct_get_stats(&ds);
        screen_mirror_get_stats(&ms);
        ESP_LOGI(TAG,
                 "ble=%d touch=%d ws_mode=%d wifi_st=%d ssid='%s' ip=%s ch=%u rssi=%d disc=%lu bat=%d%%(%dmV)",
                 (int)ble_agent_get_state(),
                 ble_agent_is_touch_ready() ? 1 : 0,
                 (int)ws_direct_get_mode(),
                 (int)ws.state,
                 ws.ssid,
                 ws.ip,
                 (unsigned)ws.channel,
                 (int)ws.rssi,
                 (unsigned long)ws.disconnect_count,
                 bat.percent,
                 bat.voltage_mv);
        ESP_LOGI(TAG,
                 "heap_dma=%uB(largest=%uB) min_int=%uB psram=%uKB | cmd_ok=%lu err=%lu abort=%lu max_us=%lu | ws_rx=%lu parse_err=%lu oversize=%lu | mirror=%d",
                 (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA),
                 (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA),
                 (unsigned)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL),
                 (unsigned)(heap_caps_get_free_size(MALLOC_CAP_SPIRAM) / 1024U),
                 (unsigned long)cs.executed_ok,
                 (unsigned long)cs.executed_err,
                 (unsigned long)cs.aborted_count,
                 (unsigned long)cs.max_exec_us,
                 (unsigned long)ds.rx_frames,
                 (unsigned long)ds.rx_parse_errors,
                 (unsigned long)ds.rx_oversize_drops,
                 ms.active ? 1 : 0);
    }
}

static void serial_cli_task(void *arg)
{
    (void)arg;
    char buf[256];
    size_t pos = 0;
    bool discard = false;
    while (1) {
        int ch = fgetc(stdin);
        if (ch == EOF) {
            clearerr(stdin);
            vTaskDelay(pdMS_TO_TICKS(30));
            continue;
        }
        if (ch == '\r' || ch == '\n') {
            if (!discard && pos > 0) {
                buf[pos] = '\0';
                if (buf[0] == '{') {
                    handle_serial_json_line(buf);
                } else {
                    handle_serial_text_cmd(buf);
                }
            }
            pos = 0;
            discard = false;
        } else if (!discard && pos + 1 < sizeof(buf)) {
            buf[pos++] = (char)ch;
        } else {
            discard = true;
        }
    }
}

/**
 * High-FPS display + touch init:
 *  - 40 MHz SPI (vs BSP's conservative 24 MHz -> 1.67x faster frame transfer)
 *  - True double-buffered internal DMA (240x40x2 x2 = 38.4 KB once at startup -> zero runtime DMA bounce mallocs,
 *    CPU renders next strip in parallel with SPI DMA sending previous strip)
 *  - LVGL pinned to Core 1 (isolated from Wi-Fi / NimBLE on Core 0) with sw_rotate disabled
 */
static lv_display_t *start_fast_display(lv_indev_t **out_indev)
{
    lvgl_port_cfg_t lvgl_cfg = ESP_LVGL_PORT_INIT_CONFIG();
    lvgl_cfg.task_priority = 5;
    lvgl_cfg.task_stack = 10240;
    lvgl_cfg.task_affinity = 1;
    lvgl_cfg.task_max_sleep_ms = 500;
    lvgl_cfg.timer_period_ms = 2;
    ESP_ERROR_CHECK(lvgl_port_init(&lvgl_cfg));

    const size_t buf_lines = 30;
    const size_t buf_pixels = BSP_LCD_H_RES * buf_lines;
    const size_t max_tx_bytes = buf_pixels * sizeof(uint16_t);

    const spi_bus_config_t buscfg = {
        .sclk_io_num = BSP_LCD_PCLK,
        .mosi_io_num = BSP_LCD_MOSI,
        .miso_io_num = GPIO_NUM_NC,
        .quadwp_io_num = GPIO_NUM_NC,
        .quadhd_io_num = GPIO_NUM_NC,
        .max_transfer_sz = (int)max_tx_bytes,
    };
    ESP_ERROR_CHECK(spi_bus_initialize(BSP_LCD_SPI_NUM, &buscfg, SPI_DMA_CH_AUTO));

    esp_lcd_panel_io_handle_t io_handle = NULL;
    const esp_lcd_panel_io_spi_config_t io_config = {
        .dc_gpio_num = BSP_LCD_DC,
        .cs_gpio_num = BSP_LCD_CS,
        .pclk_hz = 40 * 1000 * 1000,
        .lcd_cmd_bits = 8,
        .lcd_param_bits = 8,
        .spi_mode = 0,
        .trans_queue_depth = 10,
    };
    ESP_ERROR_CHECK(esp_lcd_new_panel_io_spi((esp_lcd_spi_bus_handle_t)BSP_LCD_SPI_NUM, &io_config, &io_handle));

    esp_lcd_panel_handle_t panel_handle = NULL;
    const esp_lcd_panel_dev_config_t panel_config = {
        .reset_gpio_num = BSP_LCD_RST,
        .rgb_ele_order = BSP_LCD_COLOR_SPACE,
        .bits_per_pixel = BSP_LCD_BITS_PER_PIXEL,
        .flags = { .reset_active_high = 0 },
    };
    ESP_ERROR_CHECK(esp_lcd_new_panel_st7789(io_handle, &panel_config, &panel_handle));
    ESP_ERROR_CHECK(esp_lcd_panel_reset(panel_handle));
    ESP_ERROR_CHECK(esp_lcd_panel_init(panel_handle));
    ESP_ERROR_CHECK(esp_lcd_panel_disp_on_off(panel_handle, true));
    ESP_ERROR_CHECK(esp_lcd_panel_invert_color(panel_handle, true));

    const lvgl_port_display_cfg_t disp_cfg = {
        .io_handle = io_handle,
        .panel_handle = panel_handle,
        .buffer_size = buf_pixels,
        .double_buffer = true,
        .monochrome = false,
        .hres = BSP_LCD_H_RES,
        .vres = BSP_LCD_V_RES,
        .color_format = LV_COLOR_FORMAT_RGB565,
        .rotation = {
            .swap_xy = false,
            .mirror_x = false,
            .mirror_y = false,
        },
        .flags = {
            .sw_rotate = false,
            .buff_dma = true,
            .buff_spiram = false,
            .full_refresh = 0,
            .direct_mode = 0,
            .swap_bytes = true,
        },
    };
    lv_display_t *disp = lvgl_port_add_disp(&disp_cfg);
    assert(disp != NULL);

    esp_lcd_touch_handle_t tp = NULL;
    ESP_ERROR_CHECK(bsp_touch_new(NULL, &tp));
    const lvgl_port_touch_cfg_t touch_cfg = {
        .disp = disp,
        .handle = tp,
    };
    lv_indev_t *indev = lvgl_port_add_touch(&touch_cfg);
    if (out_indev) *out_indev = indev;

    ESP_ERROR_CHECK(bsp_display_brightness_init());
    return disp;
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

    lv_indev_t *indev = NULL;
    lv_display_t *disp = start_fast_display(&indev);
    (void)disp;
    bsp_display_brightness_set(80);

    bsp_display_lock(0);
    ui_app_create(indev);
    bsp_display_unlock();

    board_set_power_key_cb(on_power_key);
    ESP_ERROR_CHECK(board_hw_init());
    ESP_ERROR_CHECK(cmd_engine_init(on_cmd_log));
    ESP_ERROR_CHECK(ble_agent_init(on_ble_rx, on_ble_state));
    ESP_ERROR_CHECK(wifi_mgr_init());
    ESP_ERROR_CHECK(ws_direct_init());
    screen_mirror_init();
    xTaskCreate(serial_cli_task, "serial_cli", 4096, NULL, 2, NULL);

    /* Confirm firmware health for OTA rollback safety */
    esp_ota_mark_app_valid_cancel_rollback();
    ESP_LOGI(TAG, "TouchLink initialized | Internal DMA free=%uB largest=%uB",
             (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA),
             (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA));
}
