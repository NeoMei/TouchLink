#include "test_stubs.h"

#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "ble_agent.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "ui_app.h"
#include "wifi_mgr.h"

static pthread_mutex_t s_mux = PTHREAD_MUTEX_INITIALIZER;
static bool s_wifi_connected = false;
static bool s_app_connected = false;
static touchlink_server_cfg_t s_cfg = {0};
static uint32_t s_abort_gen = 1;
static int s_emergency_stop_count = 0;
static int s_action_exec_count = 0;
static int s_cmd_delay_ms = 0;

void stub_reset(const char *ws_url, const char *device_id, const char *token)
{
    pthread_mutex_lock(&s_mux);
    s_wifi_connected = true;
    s_app_connected = false;
    memset(&s_cfg, 0, sizeof(s_cfg));
    if (ws_url) snprintf(s_cfg.ws_url, sizeof(s_cfg.ws_url), "%s", ws_url);
    if (device_id) snprintf(s_cfg.device_id, sizeof(s_cfg.device_id), "%s", device_id);
    if (token) snprintf(s_cfg.token, sizeof(s_cfg.token), "%s", token);
    s_abort_gen = 1;
    s_emergency_stop_count = 0;
    s_action_exec_count = 0;
    s_cmd_delay_ms = 0;
    pthread_mutex_unlock(&s_mux);
}

void stub_set_wifi_connected(bool connected)
{
    pthread_mutex_lock(&s_mux);
    s_wifi_connected = connected;
    pthread_mutex_unlock(&s_mux);
}

void stub_set_app_connected(bool connected)
{
    pthread_mutex_lock(&s_mux);
    s_app_connected = connected;
    pthread_mutex_unlock(&s_mux);
}

void stub_set_server_cfg(const char *ws_url, const char *device_id, const char *token)
{
    pthread_mutex_lock(&s_mux);
    if (ws_url) snprintf(s_cfg.ws_url, sizeof(s_cfg.ws_url), "%s", ws_url);
    if (device_id) snprintf(s_cfg.device_id, sizeof(s_cfg.device_id), "%s", device_id);
    if (token) snprintf(s_cfg.token, sizeof(s_cfg.token), "%s", token);
    pthread_mutex_unlock(&s_mux);
}

void stub_set_cmd_delay_ms(int delay_ms)
{
    pthread_mutex_lock(&s_mux);
    s_cmd_delay_ms = delay_ms;
    pthread_mutex_unlock(&s_mux);
}

int stub_get_emergency_stop_count(void)
{
    pthread_mutex_lock(&s_mux);
    int v = s_emergency_stop_count;
    pthread_mutex_unlock(&s_mux);
    return v;
}

int stub_get_action_exec_count(void)
{
    pthread_mutex_lock(&s_mux);
    int v = s_action_exec_count;
    pthread_mutex_unlock(&s_mux);
    return v;
}

void stub_reset_counters(void)
{
    pthread_mutex_lock(&s_mux);
    s_emergency_stop_count = 0;
    s_action_exec_count = 0;
    pthread_mutex_unlock(&s_mux);
}

/* ---- Firmware symbol implementations ---- */
bool ble_agent_is_app_connected(void)
{
    pthread_mutex_lock(&s_mux);
    bool v = s_app_connected;
    pthread_mutex_unlock(&s_mux);
    return v;
}

bool ble_agent_is_hid_ready(void) { return true; }
bool ble_agent_is_touch_ready(void) { return true; }

bool wifi_mgr_is_connected(void)
{
    pthread_mutex_lock(&s_mux);
    bool v = s_wifi_connected;
    pthread_mutex_unlock(&s_mux);
    return v;
}

touchlink_server_cfg_t wifi_mgr_get_server_cfg(void)
{
    pthread_mutex_lock(&s_mux);
    touchlink_server_cfg_t copy = s_cfg;
    pthread_mutex_unlock(&s_mux);
    return copy;
}

wifi_mgr_status_t wifi_mgr_get_status(void)
{
    wifi_mgr_status_t st = {0};
    pthread_mutex_lock(&s_mux);
    st.state = s_wifi_connected ? WIFI_MGR_CONNECTED : WIFI_MGR_DISCONNECTED;
    st.rssi = -55;
    pthread_mutex_unlock(&s_mux);
    return st;
}

board_battery_t board_get_battery(void)
{
    return (board_battery_t){ .present = true, .vbus_good = true, .charging = false, .percent = 88, .voltage_mv = 4050 };
}

void ui_app_post_cmd_log(const char *summary)
{
    (void)summary;
}

uint32_t cmd_engine_get_abort_gen(void)
{
    pthread_mutex_lock(&s_mux);
    uint32_t g = s_abort_gen;
    pthread_mutex_unlock(&s_mux);
    return g;
}

bool cmd_engine_is_busy(void)
{
    return false;
}

void cmd_engine_get_stats(cmd_engine_stats_t *out)
{
    if (!out) return;
    memset(out, 0, sizeof(*out));
    pthread_mutex_lock(&s_mux);
    out->executed_ok = (uint32_t)s_action_exec_count;
    out->aborted_count = (uint32_t)s_emergency_stop_count;
    pthread_mutex_unlock(&s_mux);
}

void cmd_engine_emergency_stop(void)
{
    pthread_mutex_lock(&s_mux);
    s_abort_gen++;
    s_emergency_stop_count++;
    pthread_mutex_unlock(&s_mux);
}

esp_err_t cmd_engine_exec_sync(const char *cmd_str, size_t len, uint32_t timeout_ms, cmd_exec_result_t *out_res)
{
    (void)cmd_str;
    (void)len;
    (void)timeout_ms;
    pthread_mutex_lock(&s_mux);
    uint32_t start_gen = s_abort_gen;
    int delay_ms = s_cmd_delay_ms;
    s_action_exec_count++;
    pthread_mutex_unlock(&s_mux);

    if (delay_ms > 0) {
        int elapsed = 0;
        while (elapsed < delay_ms) {
            usleep(10000);
            elapsed += 10;
            if (cmd_engine_get_abort_gen() != start_gen) {
                if (out_res) {
                    out_res->ok = false;
                    snprintf(out_res->err, sizeof(out_res->err), "aborted");
                }
                return ESP_OK;
            }
        }
    }
    if (out_res) {
        out_res->ok = true;
        out_res->err[0] = '\0';
    }
    return ESP_OK;
}
