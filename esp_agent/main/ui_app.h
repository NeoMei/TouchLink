#pragma once

#include "ble_agent.h"

#ifdef __cplusplus
extern "C" {
#endif

/** Build the 3-page swipeable LVGL 9 launcher (must be called under bsp_display_lock) */
void ui_app_create(void);

/** Thread-safe updates callable from NimBLE or cmd_engine tasks (never blocks on LVGL lock) */
void ui_app_post_ble_state(ble_agent_state_t state, const char *peer_addr);
void ui_app_post_cmd_log(const char *summary);

/** Thread-safe screen / power requests (applied on the next LVGL refresh tick) */
void ui_app_post_screen_toggle(void);
void ui_app_post_power_off(bool failed);

/** True while the backlight is on and touch input is accepted */
bool ui_app_is_screen_on(void);

#ifdef __cplusplus
}
#endif
