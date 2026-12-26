#pragma once

#include <stdbool.h>
#include <stdint.h>
#include <time.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    bool present;
    bool vbus_good;
    bool charging;
    int percent;   // 0..100, or -1 if unavailable
    int voltage_mv;
} board_battery_t;

typedef struct {
    bool enabled;
    uint8_t hour;   // 0..23
    uint8_t minute; // 0..59
    bool ringing;
} board_alarm_t;

typedef struct {
    bool speaker_ok;
    bool mic_ok;
    uint32_t sample_rate_hz;
    uint32_t frames_transferred;
    int16_t mic1_peak;
    int16_t mic2_peak;
    uint16_t mic_rms;
    uint32_t elapsed_ms;
} board_audio_diag_t;

/** AXP2101 PWR physical key events */
typedef enum {
    BOARD_PWR_KEY_SHORT = 0,       // short press (released before long-press threshold)
    BOARD_PWR_KEY_LONG,            // long press reached (~2s) -> shutdown sequence started
    BOARD_PWR_KEY_POWEROFF_FAILED, // PMIC shutdown command did not take effect
} board_pwr_key_event_t;

typedef void (*board_pwr_key_cb_t)(board_pwr_key_event_t evt);

/** Initialize shared I2C peripherals (PCF85063 RTC, AXP2101 PMIC), load alarm from NVS, start background monitor */
esp_err_t board_hw_init(void);

/** Read current local time from PCF85063 RTC (returns false if time not synced yet) */
bool board_rtc_get_time(struct tm *out_tm);

/** Set PCF85063 hardware RTC from Unix epoch seconds + timezone offset seconds (e.g. +28800 for UTC+8) */
esp_err_t board_rtc_set_unix(int64_t epoch_sec, int tz_offset_sec);

/** Get latest cached AXP2101 battery status */
board_battery_t board_get_battery(void);

/** Alarm controls (persisted in NVS) */
board_alarm_t board_alarm_get(void);
void board_alarm_set(bool enabled, uint8_t hour, uint8_t minute);
void board_alarm_dismiss(void);
void board_alarm_play_test_chime(void);

/**
 * Run a 1.5s offline 24kHz full-duplex audio diagnostic across onboard ES8311 speaker
 * and ES7210 dual microphones (no network/API required; closes codecs when done).
 */
esp_err_t board_audio_run_diagnostic(board_audio_diag_t *out_diag);

/**
 * Register PWR key handler (called from the power-key task, keep it short / non-blocking).
 * Short press -> BOARD_PWR_KEY_SHORT. Long press (~2s) -> BOARD_PWR_KEY_LONG, then the board
 * waits for key release and powers off through the AXP2101.
 */
void board_set_power_key_cb(board_pwr_key_cb_t cb);

/** Cut system power via AXP2101 software power-off (does not return on success) */
void board_power_off(void);

#ifdef __cplusplus
}
#endif
