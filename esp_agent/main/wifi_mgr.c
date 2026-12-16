#include "wifi_mgr.h"
#include "board_hw.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_random.h"
#include "esp_sntp.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs.h"

static const char *TAG = "wifi_mgr";

#define NVS_NS "touchlink"

#define DEFAULT_SRV_URL    "ws://192.168.1.100:8000/ws/v1/device"
#define DEFAULT_SRV_DEVID  "touchlink-esp-01"
#define DEFAULT_SRV_TOKEN  "devtok_esp_local_dev_token"

static SemaphoreHandle_t s_lock = NULL;

static inline void lock_state(void)
{
    if (s_lock) xSemaphoreTake(s_lock, portMAX_DELAY);
}

static inline void unlock_state(void)
{
    if (s_lock) xSemaphoreGive(s_lock);
}

static wifi_mgr_status_t s_status = {
    .state = WIFI_MGR_DISCONNECTED,
    .ssid = "",
    .ip = "",
    .rssi = 0,
    .ntp_synced = false,
    .scanning = false,
};

static char s_saved_ssid[33] = "";
static char s_saved_pass[65] = "";
static touchlink_server_cfg_t s_srv_cfg = {
    .ws_url = DEFAULT_SRV_URL,
    .device_id = DEFAULT_SRV_DEVID,
    .token = DEFAULT_SRV_TOKEN,
};

static wifi_mgr_ap_t s_scan_aps[WIFI_MGR_MAX_SCAN_APS];
static size_t s_scan_count = 0;
static uint32_t s_scan_seq = 0;
static bool s_auto_reconnect = false;
static bool s_sntp_started = false;
static bool s_wifi_started = false;
static TaskHandle_t s_reconnect_task = NULL;

static void load_nvs_config(void)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READONLY, &h) != ESP_OK) {
        return;
    }
    size_t len = sizeof(s_saved_ssid);
    if (nvs_get_str(h, "wifi_ssid", s_saved_ssid, &len) != ESP_OK) {
        s_saved_ssid[0] = '\0';
    }
    len = sizeof(s_saved_pass);
    if (nvs_get_str(h, "wifi_pass", s_saved_pass, &len) != ESP_OK) {
        s_saved_pass[0] = '\0';
    }
    len = sizeof(s_srv_cfg.ws_url);
    if (nvs_get_str(h, "srv_url", s_srv_cfg.ws_url, &len) != ESP_OK || s_srv_cfg.ws_url[0] == '\0') {
        snprintf(s_srv_cfg.ws_url, sizeof(s_srv_cfg.ws_url), "%s", DEFAULT_SRV_URL);
    }
    len = sizeof(s_srv_cfg.device_id);
    if (nvs_get_str(h, "srv_devid", s_srv_cfg.device_id, &len) != ESP_OK || s_srv_cfg.device_id[0] == '\0') {
        snprintf(s_srv_cfg.device_id, sizeof(s_srv_cfg.device_id), "%s", DEFAULT_SRV_DEVID);
    }
    len = sizeof(s_srv_cfg.token);
    if (nvs_get_str(h, "srv_token", s_srv_cfg.token, &len) != ESP_OK || s_srv_cfg.token[0] == '\0') {
        snprintf(s_srv_cfg.token, sizeof(s_srv_cfg.token), "%s", DEFAULT_SRV_TOKEN);
    }
    nvs_close(h);
}

static void save_wifi_nvs(const char *ssid, const char *pass)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) != ESP_OK) {
        return;
    }
    nvs_set_str(h, "wifi_ssid", ssid ? ssid : "");
    nvs_set_str(h, "wifi_pass", pass ? pass : "");
    nvs_commit(h);
    nvs_close(h);
}

static void on_sntp_sync(struct timeval *tv)
{
    if (!tv || tv->tv_sec < 1700000000LL) return;
    /* Sync SNTP UTC time into onboard PCF85063 RTC with UTC+8 default offset */
    board_rtc_set_unix((int64_t)tv->tv_sec, 28800);
    lock_state();
    s_status.ntp_synced = true;
    unlock_state();
    ESP_LOGI(TAG, "SNTP synced -> PCF85063 RTC updated (ts=%lld)", (long long)tv->tv_sec);
}

static void start_sntp_once(void)
{
    if (s_sntp_started) return;
    s_sntp_started = true;
    esp_sntp_setoperatingmode(ESP_SNTP_OPMODE_POLL);
    esp_sntp_setservername(0, "ntp.aliyun.com");
    esp_sntp_setservername(1, "pool.ntp.org");
    sntp_set_time_sync_notification_cb(on_sntp_sync);
    esp_sntp_init();
}

static void apply_sta_config_and_connect(const char *ssid, const char *pass)
{
    wifi_config_t cfg = {0};
    snprintf((char *)cfg.sta.ssid, sizeof(cfg.sta.ssid), "%s", ssid);
    snprintf((char *)cfg.sta.password, sizeof(cfg.sta.password), "%s", pass ? pass : "");
    cfg.sta.threshold.authmode = (pass && pass[0] != '\0') ? WIFI_AUTH_WPA_PSK : WIFI_AUTH_OPEN;
    cfg.sta.pmf_cfg.capable = true;
    cfg.sta.pmf_cfg.required = false;

    esp_wifi_disconnect();
    ESP_ERROR_CHECK_WITHOUT_ABORT(esp_wifi_set_config(WIFI_IF_STA, &cfg));
    lock_state();
    s_status.state = WIFI_MGR_CONNECTING;
    snprintf(s_status.ssid, sizeof(s_status.ssid), "%s", ssid);
    s_status.ip[0] = '\0';
    unlock_state();

    esp_err_t rc = esp_wifi_connect();
    if (rc != ESP_OK) {
        ESP_LOGW(TAG, "esp_wifi_connect rc=%s", esp_err_to_name(rc));
    }
}

static void wifi_reconnect_worker(void *arg)
{
    (void)arg;
    uint32_t backoff_ms = 4000;
    while (1) {
        uint32_t jitter_ms = esp_random() % 1200U;
        vTaskDelay(pdMS_TO_TICKS(backoff_ms + jitter_ms));
        bool need_retry = false;
        bool is_connected = false;
        char ssid_copy[33] = "";
        char pass_copy[65] = "";

        lock_state();
        if (s_auto_reconnect && !s_status.scanning && s_status.state == WIFI_MGR_DISCONNECTED && s_saved_ssid[0] != '\0') {
            need_retry = true;
            snprintf(ssid_copy, sizeof(ssid_copy), "%s", s_saved_ssid);
            snprintf(pass_copy, sizeof(pass_copy), "%s", s_saved_pass);
        } else if (s_status.state == WIFI_MGR_CONNECTED) {
            is_connected = true;
        }
        unlock_state();

        if (is_connected) {
            backoff_ms = 4000; /* Reset backoff once connected */
            wifi_ap_record_t ap = {0};
            if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) {
                lock_state();
                s_status.rssi = ap.rssi;
                unlock_state();
            }
        } else if (need_retry && s_wifi_started) {
            ESP_LOGI(TAG, "Auto-reconnecting Wi-Fi: %s (backoff=%ums)", ssid_copy, (unsigned)backoff_ms);
            apply_sta_config_and_connect(ssid_copy, pass_copy);
            backoff_ms = backoff_ms < 32000 ? backoff_ms * 2 : 32000;
        }
    }
}

static void wifi_event_handler(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    (void)arg;
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        s_wifi_started = true;
        if (s_saved_ssid[0] != '\0') {
            s_auto_reconnect = true;
            apply_sta_config_and_connect(s_saved_ssid, s_saved_pass);
        }
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        wifi_event_sta_disconnected_t *ev = (wifi_event_sta_disconnected_t *)data;
        ESP_LOGW(TAG, "Wi-Fi disconnected (reason=%d)", ev ? ev->reason : -1);
        lock_state();
        s_status.state = WIFI_MGR_DISCONNECTED;
        s_status.ip[0] = '\0';
        s_status.rssi = 0;
        unlock_state();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_SCAN_DONE) {
        uint16_t ap_num = 0;
        esp_wifi_scan_get_ap_num(&ap_num);
        if (ap_num > 24) ap_num = 24;
        wifi_ap_record_t *recs = NULL;
        if (ap_num > 0) {
            recs = calloc(ap_num, sizeof(wifi_ap_record_t));
        }
        wifi_mgr_ap_t parsed[WIFI_MGR_MAX_SCAN_APS];
        size_t parsed_cnt = 0;
        if (recs && esp_wifi_scan_get_ap_records(&ap_num, recs) == ESP_OK) {
            for (uint16_t i = 0; i < ap_num && parsed_cnt < WIFI_MGR_MAX_SCAN_APS; i++) {
                const char *ssid = (const char *)recs[i].ssid;
                if (!ssid[0]) continue;
                bool dup = false;
                for (size_t j = 0; j < parsed_cnt; j++) {
                    if (strcmp(parsed[j].ssid, ssid) == 0) {
                        if (recs[i].rssi > parsed[j].rssi) {
                            parsed[j].rssi = recs[i].rssi;
                        }
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    snprintf(parsed[parsed_cnt].ssid, sizeof(parsed[parsed_cnt].ssid), "%s", ssid);
                    parsed[parsed_cnt].rssi = recs[i].rssi;
                    parsed[parsed_cnt].encrypted = (recs[i].authmode != WIFI_AUTH_OPEN);
                    parsed_cnt++;
                }
            }
        }
        free(recs);

        lock_state();
        memcpy(s_scan_aps, parsed, parsed_cnt * sizeof(wifi_mgr_ap_t));
        s_scan_count = parsed_cnt;
        s_scan_seq++;
        s_status.scanning = false;
        unlock_state();
        ESP_LOGI(TAG, "Wi-Fi scan complete: %u unique SSIDs", (unsigned)parsed_cnt);
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *ev = (ip_event_got_ip_t *)data;
        wifi_ap_record_t ap = {0};
        int8_t rssi = 0;
        if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) {
            rssi = ap.rssi;
        }
        lock_state();
        s_status.state = WIFI_MGR_CONNECTED;
        snprintf(s_status.ip, sizeof(s_status.ip), IPSTR, IP2STR(&ev->ip_info.ip));
        s_status.rssi = rssi;
        unlock_state();
        ESP_LOGI(TAG, "Wi-Fi connected: SSID=%s IP=%s RSSI=%d", s_status.ssid, s_status.ip, rssi);
        start_sntp_once();
    }
}

esp_err_t wifi_mgr_init(void)
{
    if (!s_lock) {
        s_lock = xSemaphoreCreateMutex();
        if (!s_lock) return ESP_ERR_NO_MEM;
    }
    load_nvs_config();

    ESP_ERROR_CHECK(esp_netif_init());
    esp_err_t loop_rc = esp_event_loop_create_default();
    if (loop_rc != ESP_OK && loop_rc != ESP_ERR_INVALID_STATE) {
        return loop_rc;
    }
    esp_netif_create_default_wifi_sta();

    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&cfg));

    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, &wifi_event_handler, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, &wifi_event_handler, NULL));

    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    ESP_ERROR_CHECK(esp_wifi_start());
    /* Modem sleep is mandatory for stable Wi-Fi + NimBLE coexistence */
    esp_wifi_set_ps(WIFI_PS_MIN_MODEM);

    if (!s_reconnect_task) {
        xTaskCreate(wifi_reconnect_worker, "wifi_reconn", 3072, NULL, 3, &s_reconnect_task);
    }

    ESP_LOGI(TAG, "Wi-Fi manager ready (saved_ssid='%s', server='%s')", s_saved_ssid, s_srv_cfg.ws_url);
    return ESP_OK;
}

esp_err_t wifi_mgr_start_scan(void)
{
    if (!s_wifi_started) return ESP_ERR_INVALID_STATE;
    lock_state();
    if (s_status.scanning) {
        unlock_state();
        return ESP_OK;
    }
    s_status.scanning = true;
    unlock_state();

    wifi_scan_config_t sc = {
        .ssid = NULL,
        .bssid = NULL,
        .channel = 0,
        .show_hidden = false,
        .scan_type = WIFI_SCAN_TYPE_ACTIVE,
        .scan_time.active.min = 60,
        .scan_time.active.max = 120,
    };
    esp_err_t rc = esp_wifi_scan_start(&sc, false);
    if (rc != ESP_OK) {
        lock_state();
        s_status.scanning = false;
        unlock_state();
        ESP_LOGW(TAG, "esp_wifi_scan_start failed: %s", esp_err_to_name(rc));
    }
    return rc;
}

size_t wifi_mgr_get_scan_results(wifi_mgr_ap_t *out_aps, size_t max_count, uint32_t *out_seq)
{
    lock_state();
    size_t n = s_scan_count < max_count ? s_scan_count : max_count;
    if (out_aps && n > 0) {
        memcpy(out_aps, s_scan_aps, n * sizeof(wifi_mgr_ap_t));
    }
    if (out_seq) *out_seq = s_scan_seq;
    unlock_state();
    return n;
}

esp_err_t wifi_mgr_connect(const char *ssid, const char *password)
{
    if (!ssid || !ssid[0]) return ESP_ERR_INVALID_ARG;
    lock_state();
    snprintf(s_saved_ssid, sizeof(s_saved_ssid), "%s", ssid);
    snprintf(s_saved_pass, sizeof(s_saved_pass), "%s", password ? password : "");
    s_auto_reconnect = true;
    unlock_state();

    save_wifi_nvs(s_saved_ssid, s_saved_pass);
    if (s_wifi_started) {
        apply_sta_config_and_connect(s_saved_ssid, s_saved_pass);
    }
    return ESP_OK;
}

esp_err_t wifi_mgr_forget(void)
{
    lock_state();
    s_saved_ssid[0] = '\0';
    s_saved_pass[0] = '\0';
    s_auto_reconnect = false;
    s_status.state = WIFI_MGR_DISCONNECTED;
    s_status.ssid[0] = '\0';
    s_status.ip[0] = '\0';
    s_status.rssi = 0;
    unlock_state();

    save_wifi_nvs("", "");
    if (s_wifi_started) {
        esp_wifi_disconnect();
    }
    return ESP_OK;
}

wifi_mgr_status_t wifi_mgr_get_status(void)
{
    wifi_mgr_status_t copy;
    lock_state();
    copy = s_status;
    unlock_state();
    return copy;
}

bool wifi_mgr_is_connected(void)
{
    return wifi_mgr_get_status().state == WIFI_MGR_CONNECTED;
}

touchlink_server_cfg_t wifi_mgr_get_server_cfg(void)
{
    touchlink_server_cfg_t copy;
    lock_state();
    copy = s_srv_cfg;
    unlock_state();
    return copy;
}

esp_err_t wifi_mgr_set_server_cfg(const char *ws_url, const char *device_id, const char *token)
{
    lock_state();
    if (ws_url && ws_url[0]) {
        snprintf(s_srv_cfg.ws_url, sizeof(s_srv_cfg.ws_url), "%s", ws_url);
    }
    if (device_id && device_id[0]) {
        snprintf(s_srv_cfg.device_id, sizeof(s_srv_cfg.device_id), "%s", device_id);
    }
    if (token && token[0]) {
        snprintf(s_srv_cfg.token, sizeof(s_srv_cfg.token), "%s", token);
    }
    touchlink_server_cfg_t copy = s_srv_cfg;
    unlock_state();

    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_str(h, "srv_url", copy.ws_url);
        nvs_set_str(h, "srv_devid", copy.device_id);
        nvs_set_str(h, "srv_token", copy.token);
        nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "Server config updated: url=%s id=%s", copy.ws_url, copy.device_id);
    return ESP_OK;
}
