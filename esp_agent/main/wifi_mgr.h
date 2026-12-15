#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

#define WIFI_MGR_MAX_SCAN_APS 12

typedef enum {
    WIFI_MGR_DISCONNECTED = 0,
    WIFI_MGR_CONNECTING,
    WIFI_MGR_CONNECTED,
} wifi_mgr_state_t;

typedef struct {
    wifi_mgr_state_t state;
    char ssid[33];
    char ip[20];
    int8_t rssi;
    bool ntp_synced;
    bool scanning;
} wifi_mgr_status_t;

typedef struct {
    char ssid[33];
    int8_t rssi;
    bool encrypted;
} wifi_mgr_ap_t;

typedef struct {
    char ws_url[128];
    char device_id[48];
    char token[64];
} touchlink_server_cfg_t;

/** Initialize Wi-Fi STA + NVS config + auto-connect if SSID saved + SNTP */
esp_err_t wifi_mgr_init(void);

/** Trigger asynchronous Wi-Fi scan (safe from LVGL/BLE tasks) */
esp_err_t wifi_mgr_start_scan(void);

/** Copy latest scan results into out_aps; returns number of entries */
size_t wifi_mgr_get_scan_results(wifi_mgr_ap_t *out_aps, size_t max_count, uint32_t *out_seq);

/** Save credentials to NVS and connect to target SSID */
esp_err_t wifi_mgr_connect(const char *ssid, const char *password);

/** Clear saved Wi-Fi credentials from NVS and disconnect */
esp_err_t wifi_mgr_forget(void);

wifi_mgr_status_t wifi_mgr_get_status(void);
bool wifi_mgr_is_connected(void);

/** Get / update TouchLink Server direct-WS settings (persisted in NVS) */
touchlink_server_cfg_t wifi_mgr_get_server_cfg(void);
esp_err_t wifi_mgr_set_server_cfg(const char *ws_url, const char *device_id, const char *token);

#ifdef __cplusplus
}
#endif
