#pragma once

#include <stdbool.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef enum {
    WS_DIRECT_OFFLINE = 0,       /* Wi-Fi not connected or stopped */
    WS_DIRECT_YIELDED_APP,       /* TouchLink mobile app connected via BLE -> app owns Server */
    WS_DIRECT_CONNECTING,        /* Standalone mode: connecting to TouchLink Server */
    WS_DIRECT_REGISTERED,        /* Standalone mode: registered & ready for Server RPC */
} ws_direct_mode_t;

esp_err_t ws_direct_init(void);
void ws_direct_stop(void);
void ws_direct_start(void);
ws_direct_mode_t ws_direct_get_mode(void);
void ws_direct_notify_config_changed(void);

#ifdef __cplusplus
}
#endif
