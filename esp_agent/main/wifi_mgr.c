#include "wifi_mgr.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "tl_core.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_random.h"
#include "esp_sntp.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs.h"

static const char *TAG = "wifi_mgr";

#define NVS_NS                  "touchlink"
#define NVS_KEY_SAVED_BLOB      "wifi_saved"
#define NVS_KEY_AUTO_CONN       "wifi_auto"

#define WIFI_SAVED_MAGIC        0x544C5746U /* "TLWF" */
#define WIFI_SAVED_VERSION      1U
#define WIFI_SCAN_RAW_MAX       32
#define CONNECT_TIMEOUT_US      (12LL * 1000000LL)
#define DHCP_GRACE_US           (18LL * 1000000LL)
#define AP_FAIL_COOLDOWN_US     (30LL * 1000000LL)
#define MANUAL_AUTH_PAUSE_US    (20LL * 1000000LL)

#define DEFAULT_SRV_URL         "wss://touchlink.quukk.com/ws/v1/device"
#define DEFAULT_SRV_DEVID       "touchlink-esp-01"
#define DEFAULT_SRV_TOKEN       "devtok_esp_local_dev_token"

typedef struct {
    char ssid[33];
    char pass[65];
    uint32_t last_used;
} wifi_saved_record_t;

typedef struct {
    uint32_t magic;
    uint16_t version;
    uint16_t count;
    uint32_t seq;
    wifi_saved_record_t entries[WIFI_MGR_MAX_SAVED_APS];
} wifi_saved_store_t;

typedef struct {
    char ssid[33];
    char pass[65];
    int8_t rssi;
    uint32_t last_used;
} auto_candidate_t;

static SemaphoreHandle_t s_lock = NULL;
static SemaphoreHandle_t s_nvs_lock = NULL;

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
    .auto_connect = true,
    .saved_count = 0,
    .auth_failed = false,
    .last_fail_ssid = "",
    .last_fail_reason = 0,
};

static wifi_saved_store_t s_saved_store = {
    .magic = WIFI_SAVED_MAGIC,
    .version = WIFI_SAVED_VERSION,
    .count = 0,
    .seq = 0,
};
static wifi_saved_store_t s_nvs_snapshot; /* Protected by s_nvs_lock */
static uint32_t s_saved_ui_seq = 1;

static touchlink_server_cfg_t s_srv_cfg = {
    .ws_url = DEFAULT_SRV_URL,
    .device_id = DEFAULT_SRV_DEVID,
    .token = DEFAULT_SRV_TOKEN,
};

static wifi_mgr_ap_t s_scan_aps[WIFI_MGR_MAX_SCAN_APS];
static size_t s_scan_count = 0;
static uint32_t s_scan_seq = 0;

/* Active connection attempt state */
static char s_pending_ssid[33] = "";
static char s_pending_pass[65] = "";
static bool s_pending_from_manual = false;
static uint8_t s_manual_retry_left = 0;
static int64_t s_connect_started_us = 0;
static int64_t s_associated_at_us = 0;
static int s_expect_disconnect_cnt = 0;

/* Smart auto-connect state */
static bool s_auto_connect = true;
static bool s_auto_scan_requested = false;
static bool s_auto_connect_after_scan = false;
static int64_t s_auto_pause_until_us = 0;
static int64_t s_retry_after_us[WIFI_MGR_MAX_SAVED_APS] = {0};
static auto_candidate_t s_auto_cands[WIFI_MGR_MAX_SAVED_APS];
static size_t s_auto_cand_count = 0;
static size_t s_auto_cand_idx = 0;
static uint8_t s_cur_cand_attempts = 0;
static char s_quick_retry_ssid[33] = "";
static uint8_t s_quick_retry_left = 0;

static bool s_sntp_started = false;
static bool s_wifi_started = false;
static TaskHandle_t s_reconnect_task = NULL;

static void notify_worker(void)
{
    if (s_reconnect_task) {
        xTaskNotifyGive(s_reconnect_task);
    }
}

static bool is_auth_fail_reason(uint8_t reason)
{
    switch (reason) {
    case WIFI_REASON_AUTH_FAIL:
    case WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_MIC_FAILURE:
    case WIFI_REASON_GROUP_KEY_UPDATE_TIMEOUT:
    case WIFI_REASON_IE_IN_4WAY_DIFFERS:
    case WIFI_REASON_PAIRWISE_CIPHER_INVALID:
    case WIFI_REASON_AKMP_INVALID:
    case WIFI_REASON_802_1X_AUTH_FAILED:
        return true;
    default:
        return false;
    }
}

/* ---------- Saved Wi-Fi Store Helpers (caller holds s_lock) ---------- */

static int find_saved_idx_locked(const char *ssid)
{
    if (!ssid || !ssid[0]) return -1;
    for (uint16_t i = 0; i < s_saved_store.count && i < WIFI_MGR_MAX_SAVED_APS; i++) {
        if (strcmp(s_saved_store.entries[i].ssid, ssid) == 0) {
            return (int)i;
        }
    }
    return -1;
}

static bool upsert_saved_locked(const char *ssid, const char *pass)
{
    if (!ssid || !ssid[0]) return false;
    const char *p = pass ? pass : "";
    s_saved_store.magic = WIFI_SAVED_MAGIC;
    s_saved_store.version = WIFI_SAVED_VERSION;
    s_saved_store.seq++;

    int idx = find_saved_idx_locked(ssid);
    if (idx >= 0) {
        snprintf(s_saved_store.entries[idx].pass, sizeof(s_saved_store.entries[idx].pass), "%s", p);
        s_saved_store.entries[idx].last_used = s_saved_store.seq;
        s_retry_after_us[idx] = 0;
    } else {
        uint16_t dst = s_saved_store.count;
        if (dst >= WIFI_MGR_MAX_SAVED_APS) {
            /* Evict least recently used entry */
            dst = 0;
            for (uint16_t i = 1; i < WIFI_MGR_MAX_SAVED_APS; i++) {
                if (s_saved_store.entries[i].last_used < s_saved_store.entries[dst].last_used) {
                    dst = i;
                }
            }
        } else {
            s_saved_store.count++;
        }
        snprintf(s_saved_store.entries[dst].ssid, sizeof(s_saved_store.entries[dst].ssid), "%s", ssid);
        snprintf(s_saved_store.entries[dst].pass, sizeof(s_saved_store.entries[dst].pass), "%s", p);
        s_saved_store.entries[dst].last_used = s_saved_store.seq;
        s_retry_after_us[dst] = 0;
    }

    s_status.saved_count = (uint8_t)s_saved_store.count;
    s_saved_ui_seq++;
    return true;
}

static bool remove_saved_locked(const char *ssid)
{
    int idx = find_saved_idx_locked(ssid);
    if (idx < 0) return false;
    for (uint16_t i = (uint16_t)idx; i + 1 < s_saved_store.count; i++) {
        s_saved_store.entries[i] = s_saved_store.entries[i + 1];
        s_retry_after_us[i] = s_retry_after_us[i + 1];
    }
    s_saved_store.count--;
    memset(&s_saved_store.entries[s_saved_store.count], 0, sizeof(wifi_saved_record_t));
    s_retry_after_us[s_saved_store.count] = 0;
    s_status.saved_count = (uint8_t)s_saved_store.count;
    s_saved_ui_seq++;
    return true;
}

static int cmp_scan_ap(const void *a, const void *b);

static void refresh_scan_saved_flags_locked(void)
{
    for (size_t i = 0; i < s_scan_count; i++) {
        s_scan_aps[i].saved = (find_saved_idx_locked(s_scan_aps[i].ssid) >= 0);
    }
    if (s_scan_count > 1) {
        qsort(s_scan_aps, s_scan_count, sizeof(wifi_mgr_ap_t), cmp_scan_ap);
    }
    s_scan_seq++;
}

static void persist_saved_store_now(void)
{
    if (s_nvs_lock) xSemaphoreTake(s_nvs_lock, portMAX_DELAY);

    lock_state();
    s_nvs_snapshot = s_saved_store;
    unlock_state();

    /* Find most recently used entry for legacy wifi_ssid/wifi_pass compatibility */
    const char *latest_ssid = "";
    const char *latest_pass = "";
    uint32_t best_used = 0;
    for (uint16_t i = 0; i < s_nvs_snapshot.count && i < WIFI_MGR_MAX_SAVED_APS; i++) {
        if (s_nvs_snapshot.entries[i].ssid[0] &&
            (latest_ssid[0] == '\0' || s_nvs_snapshot.entries[i].last_used >= best_used)) {
            best_used = s_nvs_snapshot.entries[i].last_used;
            latest_ssid = s_nvs_snapshot.entries[i].ssid;
            latest_pass = s_nvs_snapshot.entries[i].pass;
        }
    }

    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_blob(h, NVS_KEY_SAVED_BLOB, &s_nvs_snapshot, sizeof(s_nvs_snapshot));
        nvs_set_str(h, "wifi_ssid", latest_ssid);
        nvs_set_str(h, "wifi_pass", latest_pass);
        nvs_commit(h);
        nvs_close(h);
    }

    if (s_nvs_lock) xSemaphoreGive(s_nvs_lock);
}

static void persist_auto_connect_now(bool enabled)
{
    if (s_nvs_lock) xSemaphoreTake(s_nvs_lock, portMAX_DELAY);
    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, NVS_KEY_AUTO_CONN, enabled ? 1 : 0);
        nvs_commit(h);
        nvs_close(h);
    }
    if (s_nvs_lock) xSemaphoreGive(s_nvs_lock);
}

static void load_nvs_config(void)
{
    bool migrated = false;
    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READONLY, &h) != ESP_OK) {
        return;
    }

    /* 1. Load multi-Wi-Fi saved store blob */
    size_t blob_len = sizeof(s_nvs_snapshot);
    esp_err_t rc = nvs_get_blob(h, NVS_KEY_SAVED_BLOB, &s_nvs_snapshot, &blob_len);
    if (rc == ESP_OK && blob_len == sizeof(wifi_saved_store_t) &&
        s_nvs_snapshot.magic == WIFI_SAVED_MAGIC &&
        s_nvs_snapshot.version == WIFI_SAVED_VERSION &&
        s_nvs_snapshot.count <= WIFI_MGR_MAX_SAVED_APS) {
        s_saved_store = s_nvs_snapshot;
        /* Defensive null-termination */
        for (uint16_t i = 0; i < s_saved_store.count; i++) {
            s_saved_store.entries[i].ssid[32] = '\0';
            s_saved_store.entries[i].pass[64] = '\0';
        }
    } else {
        /* Migrate legacy single wifi_ssid / wifi_pass if present */
        char legacy_ssid[33] = "";
        char legacy_pass[65] = "";
        size_t slen = sizeof(legacy_ssid);
        size_t plen = sizeof(legacy_pass);
        if (nvs_get_str(h, "wifi_ssid", legacy_ssid, &slen) == ESP_OK && legacy_ssid[0] != '\0') {
            if (nvs_get_str(h, "wifi_pass", legacy_pass, &plen) != ESP_OK) {
                legacy_pass[0] = '\0';
            }
            memset(&s_saved_store, 0, sizeof(s_saved_store));
            s_saved_store.magic = WIFI_SAVED_MAGIC;
            s_saved_store.version = WIFI_SAVED_VERSION;
            upsert_saved_locked(legacy_ssid, legacy_pass);
            migrated = true;
            ESP_LOGI(TAG, "Migrated legacy Wi-Fi credential '%s' to multi-Wi-Fi store", legacy_ssid);
        }
    }

    /* 2. Auto-connect flag (default ON) */
    uint8_t auto_u8 = 1;
    if (nvs_get_u8(h, NVS_KEY_AUTO_CONN, &auto_u8) == ESP_OK) {
        s_auto_connect = (auto_u8 != 0);
    } else {
        s_auto_connect = true;
    }
    s_status.auto_connect = s_auto_connect;
    s_status.saved_count = (uint8_t)s_saved_store.count;

    /* 3. Server config */
    size_t len = sizeof(s_srv_cfg.ws_url);
    if (nvs_get_str(h, "srv_url", s_srv_cfg.ws_url, &len) != ESP_OK ||
        s_srv_cfg.ws_url[0] == '\0' ||
        strcmp(s_srv_cfg.ws_url, "ws://192.168.1.100:8000/ws/v1/device") == 0) {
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

    if (migrated) {
        persist_saved_store_now();
    }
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

static esp_err_t start_scan_internal(bool auto_connect_after, bool cancel_if_connecting)
{
    if (!s_wifi_started) return ESP_ERR_INVALID_STATE;

    bool need_disconnect = false;
    lock_state();
    if (s_status.scanning) {
        if (auto_connect_after) {
            s_auto_connect_after_scan = true;
        }
        unlock_state();
        return ESP_OK;
    }
    if (s_status.state == WIFI_MGR_CONNECTING) {
        if (!cancel_if_connecting) {
            unlock_state();
            return ESP_ERR_INVALID_STATE;
        }
        need_disconnect = true;
        s_expect_disconnect_cnt++;
        s_status.state = WIFI_MGR_DISCONNECTED;
        s_status.ip[0] = '\0';
        s_status.rssi = 0;
        s_connect_started_us = 0;
    }
    s_status.scanning = true;
    s_auto_connect_after_scan = auto_connect_after;
    unlock_state();

    if (need_disconnect) {
        esp_wifi_disconnect();
        vTaskDelay(pdMS_TO_TICKS(60));
    }

    wifi_scan_config_t sc = {
        .ssid = NULL,
        .bssid = NULL,
        .channel = 0,
        .show_hidden = false,
        .scan_type = WIFI_SCAN_TYPE_ACTIVE,
        /* Must use default (0, 0) active scan time when BLE coexistence is enabled */
        .scan_time.active.min = 0,
        .scan_time.active.max = 0,
    };
    esp_err_t rc = esp_wifi_scan_start(&sc, false);
    if (rc != ESP_OK) {
        lock_state();
        s_status.scanning = false;
        s_auto_connect_after_scan = false;
        unlock_state();
        ESP_LOGW(TAG, "esp_wifi_scan_start failed: %s", esp_err_to_name(rc));
    }
    return rc;
}

static void apply_sta_config_and_connect(const char *ssid, const char *pass)
{
    if (!ssid || !ssid[0] || !s_wifi_started) return;

    wifi_config_t cfg = {0};
    snprintf((char *)cfg.sta.ssid, sizeof(cfg.sta.ssid), "%s", ssid);
    snprintf((char *)cfg.sta.password, sizeof(cfg.sta.password), "%s", pass ? pass : "");
    cfg.sta.threshold.authmode = (pass && pass[0] != '\0') ? WIFI_AUTH_WPA_PSK : WIFI_AUTH_OPEN;
    cfg.sta.scan_method = WIFI_ALL_CHANNEL_SCAN;
    cfg.sta.sort_method = WIFI_CONNECT_AP_BY_SIGNAL;
    cfg.sta.pmf_cfg.capable = true;
    cfg.sta.pmf_cfg.required = false;

    bool was_scanning = false;
    bool was_active = false;
    lock_state();
    was_scanning = s_status.scanning;
    was_active = (s_status.state != WIFI_MGR_DISCONNECTED);
    if (was_scanning) {
        s_status.scanning = false;
        s_auto_connect_after_scan = false;
    }
    if (was_active) {
        s_expect_disconnect_cnt++;
    }
    snprintf(s_pending_ssid, sizeof(s_pending_ssid), "%s", ssid);
    snprintf(s_pending_pass, sizeof(s_pending_pass), "%s", pass ? pass : "");
    s_status.state = WIFI_MGR_CONNECTING;
    snprintf(s_status.ssid, sizeof(s_status.ssid), "%s", ssid);
    s_status.ip[0] = '\0';
    s_status.rssi = 0;
    s_status.channel = 0;
    s_status.dhcp_waiting = false;
    s_connect_started_us = esp_timer_get_time();
    s_associated_at_us = 0;
    unlock_state();

    if (was_scanning) {
        esp_wifi_scan_stop();
    }
    if (was_active) {
        esp_wifi_disconnect();
    }

    ESP_ERROR_CHECK_WITHOUT_ABORT(esp_wifi_set_config(WIFI_IF_STA, &cfg));
    esp_err_t rc = esp_wifi_connect();
    if (rc != ESP_OK) {
        ESP_LOGW(TAG, "esp_wifi_connect('%s') rc=%s", ssid, esp_err_to_name(rc));
        lock_state();
        if (s_status.state == WIFI_MGR_CONNECTING && strcmp(s_status.ssid, ssid) == 0) {
            s_status.state = WIFI_MGR_DISCONNECTED;
            s_connect_started_us = 0;
        }
        unlock_state();
    }
}

/* Sort scan APs for UI: saved first, then higher RSSI */
static int cmp_scan_ap(const void *a, const void *b)
{
    const wifi_mgr_ap_t *pa = (const wifi_mgr_ap_t *)a;
    const wifi_mgr_ap_t *pb = (const wifi_mgr_ap_t *)b;
    if (pa->saved != pb->saved) {
        return pa->saved ? -1 : 1;
    }
    if (pa->rssi != pb->rssi) {
        return (pb->rssi > pa->rssi) ? 1 : -1;
    }
    return strcmp(pa->ssid, pb->ssid);
}

static void wifi_reconnect_worker(void *arg)
{
    (void)arg;
    uint32_t scan_backoff_ms = 5000;
    int64_t next_scan_at_us = 0;

    while (1) {
        /* Compute dynamic sleep duration based on current state */
        uint32_t wait_ms = 2000;
        lock_state();
        if (s_status.state == WIFI_MGR_CONNECTED) {
            wait_ms = 4000;
        } else if (s_status.state == WIFI_MGR_CONNECTING) {
            wait_ms = 1000;
        } else if (s_auto_scan_requested ||
                   (s_auto_cand_idx < s_auto_cand_count) ||
                   s_quick_retry_left > 0 ||
                   (s_pending_from_manual && s_manual_retry_left > 0)) {
            wait_ms = 250;
        } else {
            wait_ms = 1500;
        }
        unlock_state();

        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(wait_ms));
        if (!s_wifi_started) continue;

        int64_t now = esp_timer_get_time();

        /* 1. Connected: keep RSSI fresh and reset scan backoff */
        bool is_connected = false;
        bool is_connecting = false;
        int64_t conn_elapsed_us = 0;
        lock_state();
        if (s_status.state == WIFI_MGR_CONNECTED) {
            is_connected = true;
        } else if (s_status.state == WIFI_MGR_CONNECTING) {
            is_connecting = true;
            if (s_connect_started_us > 0) {
                conn_elapsed_us = now - s_connect_started_us;
            }
        }
        unlock_state();

        if (is_connected) {
            scan_backoff_ms = 5000;
            next_scan_at_us = 0;
            wifi_ap_record_t ap = {0};
            if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) {
                lock_state();
                s_status.rssi = ap.rssi;
                s_status.channel = ap.primary;
                unlock_state();
            }
            continue;
        }

        /* 2. Connecting timeout guard with dedicated DHCP grace window after 802.11 association */
        if (is_connecting) {
            bool waiting_dhcp = false;
            int64_t assoc_us = 0;
            lock_state();
            assoc_us = s_associated_at_us;
            waiting_dhcp = tl_wifi_waiting_for_dhcp(now, assoc_us, DHCP_GRACE_US);
            unlock_state();

            bool assoc_timed_out = (assoc_us <= 0 && conn_elapsed_us > CONNECT_TIMEOUT_US);
            bool dhcp_timed_out = (assoc_us > 0 && !waiting_dhcp);
            if (assoc_timed_out || dhcp_timed_out) {
                ESP_LOGW(TAG, "Wi-Fi %s timeout for '%s', cooling down & switching...",
                         dhcp_timed_out ? "DHCP" : "connect", s_status.ssid);
                lock_state();
                s_expect_disconnect_cnt++;
                s_status.state = WIFI_MGR_DISCONNECTED;
                s_status.dhcp_waiting = false;
                s_connect_started_us = 0;
                s_associated_at_us = 0;
                int sidx = find_saved_idx_locked(s_pending_ssid);
                if (sidx >= 0 && !s_pending_from_manual) {
                    s_retry_after_us[sidx] = now + AP_FAIL_COOLDOWN_US;
                }
                if (s_pending_from_manual) {
                    s_pending_from_manual = false;
                    s_manual_retry_left = 0;
                } else if (s_auto_cand_idx < s_auto_cand_count) {
                    s_auto_cand_idx++;
                    s_cur_cand_attempts = 0;
                }
                unlock_state();
                esp_wifi_disconnect();
                vTaskDelay(pdMS_TO_TICKS(100));
            }
            continue;
        }

        /* 3. Disconnected state machine */
        char target_ssid[33] = "";
        char target_pass[65] = "";
        bool do_connect = false;
        bool do_auto_scan = false;

        lock_state();
        if (s_status.scanning) {
            /* Wait for active scan to complete */
        } else if (s_pending_from_manual && s_manual_retry_left > 0 && s_pending_ssid[0] != '\0') {
            /* Single transient retry for manual connect */
            s_manual_retry_left--;
            snprintf(target_ssid, sizeof(target_ssid), "%s", s_pending_ssid);
            snprintf(target_pass, sizeof(target_pass), "%s", s_pending_pass);
            do_connect = true;
        } else if (s_auto_connect && s_saved_store.count > 0 && now >= s_auto_pause_until_us) {
            if (s_quick_retry_left > 0 && s_quick_retry_ssid[0] != '\0') {
                int idx = find_saved_idx_locked(s_quick_retry_ssid);
                s_quick_retry_left--;
                if (idx >= 0) {
                    s_pending_from_manual = false;
                    snprintf(target_ssid, sizeof(target_ssid), "%s", s_saved_store.entries[idx].ssid);
                    snprintf(target_pass, sizeof(target_pass), "%s", s_saved_store.entries[idx].pass);
                    do_connect = true;
                } else {
                    s_quick_retry_ssid[0] = '\0';
                    s_auto_scan_requested = true;
                }
            } else if (s_auto_cand_idx < s_auto_cand_count) {
                /* Try next available saved AP found by scan */
                s_pending_from_manual = false;
                snprintf(target_ssid, sizeof(target_ssid), "%s", s_auto_cands[s_auto_cand_idx].ssid);
                snprintf(target_pass, sizeof(target_pass), "%s", s_auto_cands[s_auto_cand_idx].pass);
                s_cur_cand_attempts++;
                do_connect = true;
            } else if (s_auto_scan_requested) {
                s_auto_scan_requested = false;
                do_auto_scan = true;
            } else if (next_scan_at_us == 0 || now >= next_scan_at_us) {
                do_auto_scan = true;
            }
        }
        unlock_state();

        if (do_connect) {
            ESP_LOGI(TAG, "Connecting Wi-Fi: %s", target_ssid);
            apply_sta_config_and_connect(target_ssid, target_pass);
        } else if (do_auto_scan) {
            /* Protect single 2.4GHz antenna: never start an all-channel scan while BLE HID
             * gestures (touch_stream / swipe / pinch / text) are actively running! */
            if (cmd_engine_is_busy()) {
                next_scan_at_us = esp_timer_get_time() + 500000LL;
                continue;
            }
            ESP_LOGI(TAG, "Auto-scanning for %u saved Wi-Fi network(s)...", (unsigned)s_saved_store.count);
            esp_err_t rc = start_scan_internal(true, false);
            if (rc == ESP_OK) {
                uint32_t jitter_ms = esp_random() % 1200U;
                next_scan_at_us = esp_timer_get_time() + ((int64_t)(scan_backoff_ms + jitter_ms) * 1000LL);
                scan_backoff_ms = scan_backoff_ms < 30000 ? scan_backoff_ms * 2 : 30000;
            } else {
                next_scan_at_us = esp_timer_get_time() + (3LL * 1000000LL);
            }
        }
    }
}

static void wifi_event_handler(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    (void)arg;
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        s_wifi_started = true;
        lock_state();
        if (s_auto_connect && s_saved_store.count > 0) {
            s_auto_scan_requested = true;
        }
        unlock_state();
        notify_worker();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_CONNECTED) {
        lock_state();
        s_associated_at_us = esp_timer_get_time();
        s_status.dhcp_waiting = true;
        unlock_state();
        ESP_LOGI(TAG, "802.11 associated with '%s', awaiting DHCP...", s_pending_ssid);
    } else if (base == IP_EVENT && id == IP_EVENT_STA_LOST_IP) {
        bool wake = false;
        lock_state();
        s_associated_at_us = 0;
        s_status.dhcp_waiting = false;
        if (s_status.state == WIFI_MGR_CONNECTED) {
            s_status.state = WIFI_MGR_DISCONNECTED;
            s_status.ip[0] = '\0';
            s_status.disconnect_count++;
            if (s_auto_connect && s_saved_store.count > 0) {
                s_auto_scan_requested = true;
                wake = true;
            }
        }
        unlock_state();
        ESP_LOGW(TAG, "Wi-Fi lost DHCP IP lease");
        if (wake) notify_worker();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        wifi_event_sta_disconnected_t *ev = (wifi_event_sta_disconnected_t *)data;
        uint8_t reason = ev ? ev->reason : 0;
        char ev_ssid[33] = "";
        if (ev && ev->ssid_len > 0) {
            size_t copy_len = ev->ssid_len < 32 ? ev->ssid_len : 32;
            memcpy(ev_ssid, ev->ssid, copy_len);
            ev_ssid[copy_len] = '\0';
        }

        bool wake = false;
        lock_state();
        if (s_expect_disconnect_cnt > 0 && reason == WIFI_REASON_ASSOC_LEAVE) {
            s_expect_disconnect_cnt--;
            unlock_state();
            ESP_LOGD(TAG, "Ignored expected disconnect (ASSOC_LEAVE, ssid=%s)", ev_ssid);
            return;
        }
        if (s_status.state == WIFI_MGR_CONNECTING && ev_ssid[0] != '\0' &&
            s_pending_ssid[0] != '\0' && strcmp(ev_ssid, s_pending_ssid) != 0) {
            unlock_state();
            ESP_LOGD(TAG, "Ignored stale disconnect from '%s' while connecting '%s'", ev_ssid, s_pending_ssid);
            return;
        }

        bool was_connected = (s_status.state == WIFI_MGR_CONNECTED);
        bool auth_err = is_auth_fail_reason(reason);
        int64_t now_disc = esp_timer_get_time();
        s_status.state = WIFI_MGR_DISCONNECTED;
        s_status.ip[0] = '\0';
        s_status.rssi = 0;
        s_status.channel = 0;
        s_status.dhcp_waiting = false;
        s_status.disconnect_count++;
        s_connect_started_us = 0;
        s_associated_at_us = 0;

        if (auth_err && s_pending_ssid[0] != '\0') {
            s_status.auth_failed = true;
            snprintf(s_status.last_fail_ssid, sizeof(s_status.last_fail_ssid), "%s", s_pending_ssid);
            s_status.last_fail_reason = reason;
        }

        if (was_connected) {
            /* Unexpected drop from an active AP: quick-retry once, then scan for any saved AP */
            if (s_auto_connect && s_pending_ssid[0] != '\0' && find_saved_idx_locked(s_pending_ssid) >= 0) {
                snprintf(s_quick_retry_ssid, sizeof(s_quick_retry_ssid), "%s", s_pending_ssid);
                s_quick_retry_left = 1;
                s_auto_scan_requested = true;
                wake = true;
            }
        } else if (s_pending_from_manual) {
            if (auth_err) {
                /* Wrong password: stop retrying immediately and pause auto-switch briefly so user sees error */
                s_manual_retry_left = 0;
                s_pending_from_manual = false;
                s_auto_pause_until_us = now_disc + MANUAL_AUTH_PAUSE_US;
            } else if (s_manual_retry_left > 0) {
                wake = true;
            } else {
                s_pending_from_manual = false;
                if (s_auto_connect && s_saved_store.count > 0) {
                    s_auto_pause_until_us = now_disc + (8LL * 1000000LL);
                }
            }
        } else {
            /* Auto-connect candidate failure: cool down failed profile and advance to next saved AP */
            if (s_quick_retry_left == 0 && s_quick_retry_ssid[0] != '\0') {
                int sidx = find_saved_idx_locked(s_quick_retry_ssid);
                if (sidx >= 0) {
                    s_retry_after_us[sidx] = now_disc + AP_FAIL_COOLDOWN_US;
                }
                s_quick_retry_ssid[0] = '\0';
                s_auto_scan_requested = true;
                wake = true;
            } else if (s_auto_cand_idx < s_auto_cand_count) {
                if (auth_err || s_cur_cand_attempts >= 2) {
                    int sidx = find_saved_idx_locked(s_auto_cands[s_auto_cand_idx].ssid);
                    if (sidx >= 0) {
                        s_retry_after_us[sidx] = now_disc + AP_FAIL_COOLDOWN_US;
                    }
                    s_auto_cand_idx++;
                    s_cur_cand_attempts = 0;
                }
                if (s_auto_cand_idx < s_auto_cand_count) {
                    wake = true;
                }
            }
        }
        unlock_state();

        ESP_LOGW(TAG, "Wi-Fi disconnected (ssid=%s reason=%u auth_err=%d)",
                 ev_ssid[0] ? ev_ssid : s_pending_ssid, (unsigned)reason, auth_err ? 1 : 0);
        if (wake) notify_worker();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_SCAN_DONE) {
        uint16_t ap_num = 0;
        esp_wifi_scan_get_ap_num(&ap_num);
        if (ap_num > WIFI_SCAN_RAW_MAX) ap_num = WIFI_SCAN_RAW_MAX;

        wifi_ap_record_t *recs = NULL;
        wifi_mgr_ap_t *unique = NULL;
        size_t unique_cnt = 0;

        if (ap_num > 0) {
            recs = calloc(ap_num, sizeof(wifi_ap_record_t));
            unique = calloc(ap_num, sizeof(wifi_mgr_ap_t));
        }

        if (recs && unique && esp_wifi_scan_get_ap_records(&ap_num, recs) == ESP_OK) {
            for (uint16_t i = 0; i < ap_num; i++) {
                char ssid[33];
                size_t slen = strnlen((const char *)recs[i].ssid, 32);
                if (slen == 0) continue;
                memcpy(ssid, recs[i].ssid, slen);
                ssid[slen] = '\0';

                bool dup = false;
                for (size_t j = 0; j < unique_cnt; j++) {
                    if (strcmp(unique[j].ssid, ssid) == 0) {
                        if (recs[i].rssi > unique[j].rssi) {
                            unique[j].rssi = recs[i].rssi;
                            unique[j].encrypted = (recs[i].authmode != WIFI_AUTH_OPEN);
                        }
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    snprintf(unique[unique_cnt].ssid, sizeof(unique[unique_cnt].ssid), "%s", ssid);
                    unique[unique_cnt].rssi = recs[i].rssi;
                    unique[unique_cnt].encrypted = (recs[i].authmode != WIFI_AUTH_OPEN);
                    unique[unique_cnt].saved = false;
                    unique_cnt++;
                }
            }
        }
        free(recs);

        bool wake_for_auto = false;
        size_t found_cands = 0;
        lock_state();
        for (size_t i = 0; i < unique_cnt; i++) {
            unique[i].saved = (find_saved_idx_locked(unique[i].ssid) >= 0);
        }
        if (unique_cnt > 1) {
            qsort(unique, unique_cnt, sizeof(wifi_mgr_ap_t), cmp_scan_ap);
        }

        size_t copy_cnt = unique_cnt < WIFI_MGR_MAX_SCAN_APS ? unique_cnt : WIFI_MGR_MAX_SCAN_APS;
        if (unique && copy_cnt > 0) {
            memcpy(s_scan_aps, unique, copy_cnt * sizeof(wifi_mgr_ap_t));
        }
        s_scan_count = copy_cnt;
        s_scan_seq++;
        s_status.scanning = false;

        bool run_auto = s_auto_connect_after_scan;
        s_auto_connect_after_scan = false;

        int64_t now = esp_timer_get_time();
        if (run_auto && s_auto_connect && s_status.state == WIFI_MGR_DISCONNECTED &&
            s_saved_store.count > 0 && now >= s_auto_pause_until_us) {
            s_auto_cand_count = 0;
            s_auto_cand_idx = 0;
            s_cur_cand_attempts = 0;

            tl_wifi_candidate_t pool[WIFI_MGR_MAX_SAVED_APS];
            size_t pool_cnt = s_saved_store.count < WIFI_MGR_MAX_SAVED_APS ? s_saved_store.count : WIFI_MGR_MAX_SAVED_APS;
            for (size_t sidx = 0; sidx < pool_cnt; sidx++) {
                pool[sidx].rssi = -127;
                pool[sidx].last_used = s_saved_store.entries[sidx].last_used;
                pool[sidx].retry_after_us = s_retry_after_us[sidx];
                for (size_t u = 0; u < unique_cnt; u++) {
                    if (strcmp(unique[u].ssid, s_saved_store.entries[sidx].ssid) == 0) {
                        pool[sidx].rssi = unique[u].rssi;
                        break;
                    }
                }
            }

            /* Iteratively pick eligible saved candidates in priority order (skipping cooling-down APs) */
            for (size_t step = 0; step < pool_cnt; step++) {
                int best = tl_wifi_select_candidate(pool, pool_cnt, now);
                if (best < 0) break;
                auto_candidate_t *c = &s_auto_cands[s_auto_cand_count++];
                snprintf(c->ssid, sizeof(c->ssid), "%s", s_saved_store.entries[best].ssid);
                snprintf(c->pass, sizeof(c->pass), "%s", s_saved_store.entries[best].pass);
                c->rssi = pool[best].rssi;
                c->last_used = pool[best].last_used;
                pool[best].rssi = -127; /* mark consumed */
            }
            found_cands = s_auto_cand_count;
            if (s_auto_cand_count > 0) {
                wake_for_auto = true;
            }
        }
        unlock_state();
        free(unique);

        ESP_LOGI(TAG, "Wi-Fi scan complete: %u unique SSIDs (%u saved in range)",
                 (unsigned)unique_cnt, (unsigned)found_cands);
        if (wake_for_auto) {
            notify_worker();
        }
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *ev = (ip_event_got_ip_t *)data;
        wifi_ap_record_t ap = {0};
        int8_t rssi = 0;
        uint8_t channel = 0;
        if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) {
            rssi = ap.rssi;
            channel = ap.primary;
        }

        bool should_persist = false;
        lock_state();
        s_status.state = WIFI_MGR_CONNECTED;
        snprintf(s_status.ip, sizeof(s_status.ip), IPSTR, IP2STR(&ev->ip_info.ip));
        s_status.rssi = rssi;
        s_status.channel = channel;
        s_status.dhcp_waiting = false;
        s_status.auth_failed = false;
        s_status.last_fail_ssid[0] = '\0';
        s_status.last_fail_reason = 0;
        s_connect_started_us = 0;
        s_associated_at_us = 0;
        s_pending_from_manual = false;
        s_manual_retry_left = 0;
        s_quick_retry_left = 0;
        s_quick_retry_ssid[0] = '\0';
        s_auto_cand_count = 0;
        s_auto_cand_idx = 0;
        s_cur_cand_attempts = 0;
        s_auto_scan_requested = false;
        s_auto_pause_until_us = 0;
        s_expect_disconnect_cnt = 0;

        if (s_pending_ssid[0] != '\0') {
            snprintf(s_status.ssid, sizeof(s_status.ssid), "%s", s_pending_ssid);
            should_persist = upsert_saved_locked(s_pending_ssid, s_pending_pass);
            refresh_scan_saved_flags_locked();
        }
        unlock_state();

        if (should_persist) {
            persist_saved_store_now();
            ESP_LOGI(TAG, "Remembered Wi-Fi '%s' (total saved=%u)", s_pending_ssid, (unsigned)s_status.saved_count);
        }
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
    if (!s_nvs_lock) {
        s_nvs_lock = xSemaphoreCreateMutex();
        if (!s_nvs_lock) return ESP_ERR_NO_MEM;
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
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_LOST_IP, &wifi_event_handler, NULL));

    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));

    if (!s_reconnect_task) {
        xTaskCreate(wifi_reconnect_worker, "wifi_reconn", 4096, NULL, 3, &s_reconnect_task);
    }

    ESP_ERROR_CHECK(esp_wifi_start());
    /* Modem sleep is mandatory for stable Wi-Fi + NimBLE coexistence */
    esp_wifi_set_ps(WIFI_PS_MIN_MODEM);

    ESP_LOGI(TAG, "Wi-Fi manager ready (saved=%u, auto=%d, server='%s')",
             (unsigned)s_saved_store.count, s_auto_connect ? 1 : 0, s_srv_cfg.ws_url);
    return ESP_OK;
}

esp_err_t wifi_mgr_start_scan(void)
{
    /* Manual scan from UI: cancel in-progress connect so scan never fails with ESP_ERR_WIFI_STATE */
    return start_scan_internal(false, true);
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

static int cmp_saved_ap_desc(const void *a, const void *b)
{
    const wifi_mgr_saved_ap_t *sa = (const wifi_mgr_saved_ap_t *)a;
    const wifi_mgr_saved_ap_t *sb = (const wifi_mgr_saved_ap_t *)b;
    if (sa->last_used != sb->last_used) {
        return (sb->last_used > sa->last_used) ? 1 : -1;
    }
    return strcmp(sa->ssid, sb->ssid);
}

size_t wifi_mgr_get_saved_aps(wifi_mgr_saved_ap_t *out_saved, size_t max_count, uint32_t *out_seq)
{
    wifi_mgr_saved_ap_t tmp[WIFI_MGR_MAX_SAVED_APS];
    size_t cnt = 0;

    lock_state();
    for (uint16_t i = 0; i < s_saved_store.count && i < WIFI_MGR_MAX_SAVED_APS; i++) {
        snprintf(tmp[cnt].ssid, sizeof(tmp[cnt].ssid), "%s", s_saved_store.entries[i].ssid);
        tmp[cnt].last_used = s_saved_store.entries[i].last_used;
        cnt++;
    }
    if (out_seq) *out_seq = s_saved_ui_seq;
    unlock_state();

    if (cnt > 1) {
        qsort(tmp, cnt, sizeof(wifi_mgr_saved_ap_t), cmp_saved_ap_desc);
    }
    size_t n = cnt < max_count ? cnt : max_count;
    if (out_saved && n > 0) {
        memcpy(out_saved, tmp, n * sizeof(wifi_mgr_saved_ap_t));
    }
    return n;
}

bool wifi_mgr_is_saved(const char *ssid)
{
    lock_state();
    bool found = (find_saved_idx_locked(ssid) >= 0);
    unlock_state();
    return found;
}

esp_err_t wifi_mgr_connect(const char *ssid, const char *password)
{
    if (!ssid || !ssid[0]) return ESP_ERR_INVALID_ARG;

    char ssid_copy[33];
    char pass_copy[65];
    snprintf(ssid_copy, sizeof(ssid_copy), "%s", ssid);
    snprintf(pass_copy, sizeof(pass_copy), "%s", password ? password : "");

    lock_state();
    s_pending_from_manual = true;
    s_manual_retry_left = 1;
    s_quick_retry_left = 0;
    s_quick_retry_ssid[0] = '\0';
    s_auto_cand_count = 0;
    s_auto_cand_idx = 0;
    s_cur_cand_attempts = 0;
    s_auto_scan_requested = false;
    s_auto_pause_until_us = 0;
    s_status.auth_failed = false;
    s_status.last_fail_ssid[0] = '\0';
    s_status.last_fail_reason = 0;
    unlock_state();

    if (s_wifi_started) {
        apply_sta_config_and_connect(ssid_copy, pass_copy);
    }
    return ESP_OK;
}

esp_err_t wifi_mgr_save_credential(const char *ssid, const char *password)
{
    if (!ssid || !ssid[0]) return ESP_ERR_INVALID_ARG;

    bool wake = false;
    lock_state();
    upsert_saved_locked(ssid, password ? password : "");
    refresh_scan_saved_flags_locked();
    if (s_auto_connect && s_status.state == WIFI_MGR_DISCONNECTED) {
        s_auto_pause_until_us = 0;
        s_auto_scan_requested = true;
        wake = true;
    }
    uint8_t total = s_status.saved_count;
    unlock_state();

    persist_saved_store_now();
    ESP_LOGI(TAG, "Saved Wi-Fi credential '%s' directly to NVS (total saved=%u)", ssid, (unsigned)total);
    if (wake) notify_worker();
    return ESP_OK;
}

esp_err_t wifi_mgr_connect_saved(const char *ssid)
{
    if (!ssid || !ssid[0]) return ESP_ERR_INVALID_ARG;

    char ssid_copy[33] = "";
    char pass_copy[65] = "";
    lock_state();
    int idx = find_saved_idx_locked(ssid);
    if (idx < 0) {
        unlock_state();
        return ESP_ERR_NOT_FOUND;
    }
    snprintf(ssid_copy, sizeof(ssid_copy), "%s", s_saved_store.entries[idx].ssid);
    snprintf(pass_copy, sizeof(pass_copy), "%s", s_saved_store.entries[idx].pass);
    s_pending_from_manual = true;
    s_manual_retry_left = 1;
    s_quick_retry_left = 0;
    s_quick_retry_ssid[0] = '\0';
    s_auto_cand_count = 0;
    s_auto_cand_idx = 0;
    s_cur_cand_attempts = 0;
    s_auto_scan_requested = false;
    s_auto_pause_until_us = 0;
    s_status.auth_failed = false;
    s_status.last_fail_ssid[0] = '\0';
    s_status.last_fail_reason = 0;
    unlock_state();

    if (s_wifi_started) {
        apply_sta_config_and_connect(ssid_copy, pass_copy);
    }
    return ESP_OK;
}

esp_err_t wifi_mgr_cycle_next(void)
{
    if (!s_wifi_started) return ESP_ERR_INVALID_STATE;
    bool need_disc = false;
    lock_state();
    if (s_saved_store.count == 0) {
        unlock_state();
        return ESP_ERR_NOT_FOUND;
    }
    const char *cur = s_status.ssid[0] ? s_status.ssid : s_pending_ssid;
    int sidx = find_saved_idx_locked(cur);
    if (sidx >= 0 && s_saved_store.count > 1) {
        s_retry_after_us[sidx] = esp_timer_get_time() + AP_FAIL_COOLDOWN_US;
    }
    if (s_status.state != WIFI_MGR_DISCONNECTED) {
        need_disc = true;
        s_expect_disconnect_cnt++;
        s_status.state = WIFI_MGR_DISCONNECTED;
        s_status.ip[0] = '\0';
        s_status.rssi = 0;
        s_status.channel = 0;
        s_status.dhcp_waiting = false;
    }
    s_connect_started_us = 0;
    s_associated_at_us = 0;
    s_pending_from_manual = false;
    s_manual_retry_left = 0;
    s_quick_retry_left = 0;
    s_quick_retry_ssid[0] = '\0';
    s_auto_cand_count = 0;
    s_auto_cand_idx = 0;
    s_auto_pause_until_us = 0;
    s_auto_connect = true;
    s_status.auto_connect = true;
    s_auto_scan_requested = true;
    unlock_state();

    if (need_disc) {
        esp_wifi_disconnect();
        vTaskDelay(pdMS_TO_TICKS(80));
    }
    notify_worker();
    return ESP_OK;
}

esp_err_t wifi_mgr_forget_ssid(const char *ssid)
{
    if (!ssid || !ssid[0]) return ESP_ERR_INVALID_ARG;

    bool removed = false;
    bool need_disconnect = false;

    lock_state();
    removed = remove_saved_locked(ssid);
    if (removed) {
        refresh_scan_saved_flags_locked();
    }
    if (strcmp(s_status.ssid, ssid) == 0 || strcmp(s_pending_ssid, ssid) == 0) {
        if (s_status.state != WIFI_MGR_DISCONNECTED) {
            need_disconnect = true;
            s_expect_disconnect_cnt++;
        }
        s_status.state = WIFI_MGR_DISCONNECTED;
        s_status.ssid[0] = '\0';
        s_status.ip[0] = '\0';
        s_status.rssi = 0;
        s_pending_ssid[0] = '\0';
        s_pending_pass[0] = '\0';
        s_pending_from_manual = false;
        s_manual_retry_left = 0;
        s_quick_retry_left = 0;
        s_quick_retry_ssid[0] = '\0';
        s_auto_cand_count = 0;
        s_auto_cand_idx = 0;
        s_connect_started_us = 0;
        /* Brief pause so user sees it disconnected before auto-connect picks another AP */
        if (s_auto_connect && s_saved_store.count > 0) {
            s_auto_pause_until_us = esp_timer_get_time() + (5LL * 1000000LL);
        }
    }
    if (strcmp(s_status.last_fail_ssid, ssid) == 0) {
        s_status.auth_failed = false;
        s_status.last_fail_ssid[0] = '\0';
        s_status.last_fail_reason = 0;
    }
    unlock_state();

    if (removed) {
        persist_saved_store_now();
        ESP_LOGI(TAG, "Forgot saved Wi-Fi '%s' (remaining=%u)", ssid, (unsigned)s_status.saved_count);
    }
    if (need_disconnect && s_wifi_started) {
        esp_wifi_disconnect();
    }
    return removed ? ESP_OK : ESP_ERR_NOT_FOUND;
}

esp_err_t wifi_mgr_forget(void)
{
    bool need_disconnect = false;
    lock_state();
    memset(&s_saved_store, 0, sizeof(s_saved_store));
    memset(s_retry_after_us, 0, sizeof(s_retry_after_us));
    s_saved_store.magic = WIFI_SAVED_MAGIC;
    s_saved_store.version = WIFI_SAVED_VERSION;
    s_saved_ui_seq++;
    s_status.saved_count = 0;
    if (s_status.state != WIFI_MGR_DISCONNECTED) {
        need_disconnect = true;
        s_expect_disconnect_cnt++;
    }
    s_status.state = WIFI_MGR_DISCONNECTED;
    s_status.ssid[0] = '\0';
    s_status.ip[0] = '\0';
    s_status.rssi = 0;
    s_status.auth_failed = false;
    s_status.last_fail_ssid[0] = '\0';
    s_status.last_fail_reason = 0;
    s_pending_ssid[0] = '\0';
    s_pending_pass[0] = '\0';
    s_pending_from_manual = false;
    s_manual_retry_left = 0;
    s_quick_retry_left = 0;
    s_quick_retry_ssid[0] = '\0';
    s_auto_cand_count = 0;
    s_auto_cand_idx = 0;
    s_auto_scan_requested = false;
    s_connect_started_us = 0;
    refresh_scan_saved_flags_locked();
    unlock_state();

    persist_saved_store_now();
    if (need_disconnect && s_wifi_started) {
        esp_wifi_disconnect();
    }
    ESP_LOGI(TAG, "Cleared all saved Wi-Fi credentials");
    return ESP_OK;
}

bool wifi_mgr_get_auto_connect(void)
{
    lock_state();
    bool v = s_auto_connect;
    unlock_state();
    return v;
}

esp_err_t wifi_mgr_set_auto_connect(bool enabled)
{
    bool wake = false;
    lock_state();
    s_auto_connect = enabled;
    s_status.auto_connect = enabled;
    if (enabled) {
        s_auto_pause_until_us = 0;
        if (s_status.state == WIFI_MGR_DISCONNECTED && s_saved_store.count > 0) {
            s_auto_scan_requested = true;
            wake = true;
        }
    } else {
        s_auto_scan_requested = false;
        s_auto_connect_after_scan = false;
        s_auto_cand_count = 0;
        s_auto_cand_idx = 0;
        s_quick_retry_left = 0;
        s_quick_retry_ssid[0] = '\0';
    }
    unlock_state();

    persist_auto_connect_now(enabled);
    ESP_LOGI(TAG, "Wi-Fi auto-connect set to %s", enabled ? "ON" : "OFF");
    if (wake) notify_worker();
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

    if (s_nvs_lock) xSemaphoreTake(s_nvs_lock, portMAX_DELAY);
    nvs_handle_t h;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_str(h, "srv_url", copy.ws_url);
        nvs_set_str(h, "srv_devid", copy.device_id);
        nvs_set_str(h, "srv_token", copy.token);
        nvs_commit(h);
        nvs_close(h);
    }
    if (s_nvs_lock) xSemaphoreGive(s_nvs_lock);

    ESP_LOGI(TAG, "Server config updated: url=%s id=%s", copy.ws_url, copy.device_id);
    return ESP_OK;
}
