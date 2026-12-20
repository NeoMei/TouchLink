#pragma once

#include <stdbool.h>
#include <stdint.h>

void stub_reset(const char *ws_url, const char *device_id, const char *token);
void stub_set_wifi_connected(bool connected);
void stub_set_app_connected(bool connected);
void stub_set_server_cfg(const char *ws_url, const char *device_id, const char *token);
void stub_set_cmd_delay_ms(int delay_ms);

int stub_get_emergency_stop_count(void);
int stub_get_action_exec_count(void);
void stub_reset_counters(void);
