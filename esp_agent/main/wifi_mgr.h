#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

#define WIFI_MGR_MAX_SCAN_APS  16
#define WIFI_MGR_MAX_SAVED_APS 12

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
    bool auto_connect;
    uint8_t saved_count;
    bool auth_failed;
    char last_fail_ssid[33];
    uint8_t last_fail_reason;
    uint8_t channel;
    bool dhcp_waiting;
    uint32_t disconnect_count;
} wifi_mgr_status_t;

typedef struct {
    char ssid[33];
    int8_t rssi;
    bool encrypted;
    bool saved;
} wifi_mgr_ap_t;

typedef struct {
    char ssid[33];
    uint32_t last_used;
} wifi_mgr_saved_ap_t;

typedef struct {
    char ws_url[128];
    char device_id[48];
    char token[64];
} touchlink_server_cfg_t;

/** Initialize Wi-Fi STA + NVS config + auto-scan/connect to available saved Wi-Fi + SNTP */
esp_err_t wifi_mgr_init(void);

/** Trigger asynchronous Wi-Fi scan (safe from LVGL/BLE tasks) */
esp_err_t wifi_mgr_start_scan(void);

/** Copy latest scan results into out_aps (saved APs prioritized); returns number of entries */
size_t wifi_mgr_get_scan_results(wifi_mgr_ap_t *out_aps, size_t max_count, uint32_t *out_seq);

/** Copy saved Wi-Fi SSIDs (most recently used first) into out_saved; returns count */
size_t wifi_mgr_get_saved_aps(wifi_mgr_saved_ap_t *out_saved, size_t max_count, uint32_t *out_seq);

/** Check whether an SSID has saved credentials */
bool wifi_mgr_is_saved(const char *ssid);

/** Connect to target SSID with password; saved into NVS multi-Wi-Fi history on successful login */
esp_err_t wifi_mgr_connect(const char *ssid, const char *password);

/** Save (or update) Wi-Fi credentials directly in NVS without requiring immediate connection */
esp_err_t wifi_mgr_save_credential(const char *ssid, const char *password);

/** Reconnect to a previously saved SSID using stored credentials (no password needed) */
esp_err_t wifi_mgr_connect_saved(const char *ssid);

/** Cool down the current/pending AP for 30s and trigger auto-selection of the next best saved AP */
esp_err_t wifi_mgr_cycle_next(void);

/** Remove a single SSID from saved history (disconnects if it is the active Wi-Fi) */
esp_err_t wifi_mgr_forget_ssid(const char *ssid);

/** Clear all saved Wi-Fi credentials from NVS and disconnect */
esp_err_t wifi_mgr_forget(void);

/** Enable or disable automatic scan & connection to available saved Wi-Fi */
bool wifi_mgr_get_auto_connect(void);
esp_err_t wifi_mgr_set_auto_connect(bool enabled);

wifi_mgr_status_t wifi_mgr_get_status(void);
bool wifi_mgr_is_connected(void);

/** Get / update TouchLink Server direct-WS settings (persisted in NVS) */
touchlink_server_cfg_t wifi_mgr_get_server_cfg(void);
esp_err_t wifi_mgr_set_server_cfg(const char *ws_url, const char *device_id, const char *token);

#ifdef __cplusplus
}
#endif
