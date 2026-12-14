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

#ifdef __cplusplus
}
#endif
