#pragma once

#include <stdbool.h>
#include <stdint.h>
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

typedef struct {
    uint32_t rx_frames;
    uint32_t rx_parse_errors;
    uint32_t rx_oversize_drops;
    uint32_t tx_frames;
    uint32_t disconnects;
} ws_direct_stats_t;

esp_err_t ws_direct_init(void);
void ws_direct_stop(void);
void ws_direct_start(void);
ws_direct_mode_t ws_direct_get_mode(void);
void ws_direct_notify_config_changed(void);
void ws_direct_get_stats(ws_direct_stats_t *out);

#ifdef __cplusplus
}
#endif
