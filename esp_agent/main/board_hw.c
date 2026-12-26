#include "board_hw.h"
#include "ble_agent.h"

#include <math.h>
#include <stdio.h>
#include <string.h>
#include <sys/time.h>

#include "bsp/esp-bsp.h"
#include "driver/i2c_master.h"
#include "driver/i2s_std.h"
#include "esp_app_desc.h"
#include "esp_codec_dev.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/portmacro.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs.h"

static const char *TAG = "board_hw";

#define AXP2101_ADDR  0x34
#define PCF85063_ADDR 0x51

#define AXP_REG_STATUS1      0x00
#define AXP_REG_STATUS2      0x01
#define AXP_REG_CHIP_ID      0x03
#define AXP_REG_ADC_CTRL     0x30
#define AXP_REG_VBAT_H       0x34
#define AXP_REG_VBAT_L       0x35
#define AXP_REG_BAT_PERCENT  0xA4
#define AXP_REG_COMMON_CFG   0x10  // bit0: software power-off
#define AXP_REG_PWROFF_EN    0x22  // bit1: PWRON > OFFLEVEL powers off, bit0: restart instead of off
#define AXP_REG_PWRKEY_LEVEL 0x27  // [5:4] IRQ (long press) time, [3:2] OFF time, [1:0] ON time
#define AXP_REG_INTEN2       0x41
#define AXP_REG_INTSTS2      0x49  // write-1-to-clear

#define AXP_PKEY_POS_EDGE    (1 << 0)  // key released
#define AXP_PKEY_NEG_EDGE    (1 << 1)  // key pressed
#define AXP_PKEY_LONG        (1 << 2)  // held >= IRQ level time
#define AXP_PKEY_SHORT       (1 << 3)  // released before IRQ level time
#define AXP_PKEY_ALL         (AXP_PKEY_POS_EDGE | AXP_PKEY_NEG_EDGE | AXP_PKEY_LONG | AXP_PKEY_SHORT)

#define AXP_IRQ_TIME_2S      0x2   // long-press threshold -> software shutdown
#define AXP_OFF_TIME_6S      0x1   // hardware forced power-off fallback

#define PWR_KEY_POLL_MS          40
#define PWR_OFF_MIN_NOTICE_MS    900   // keep the "Powering off" screen visible at least this long
#define PWR_OFF_RELEASE_WAIT_MS  3000  // wait for key release (hardware cuts at 6s anyway)

#define PCF_REG_SECONDS      0x04
#define BOARD_AUDIO_SR_HZ    24000
#define BOARD_AUDIO_CHUNK    480 /* 20ms @ 24kHz */

static i2c_master_dev_handle_t s_axp_dev = NULL;
static i2c_master_dev_handle_t s_rtc_dev = NULL;
static esp_codec_dev_handle_t s_spk_dev = NULL;
static esp_codec_dev_handle_t s_mic_dev = NULL;
static bool s_audio_bus_inited = false;
static SemaphoreHandle_t s_audio_mux = NULL;

static portMUX_TYPE s_hw_mux = portMUX_INITIALIZER_UNLOCKED;
static board_battery_t s_bat = { .percent = -1 };
static board_alarm_t s_alarm = { .enabled = false, .hour = 7, .minute = 30, .ringing = false };
static bool s_rtc_valid = false;
static struct tm s_cached_tm = {0};
static int s_last_triggered_min = -1;
static volatile bool s_test_chime_req = false;
static volatile board_pwr_key_cb_t s_pwr_key_cb = NULL;

static uint8_t bcd2dec(uint8_t v) { return (uint8_t)(((v >> 4) * 10) + (v & 0x0F)); }
static uint8_t dec2bcd(uint8_t v) { return (uint8_t)(((v / 10) << 4) | (v % 10)); }

static esp_err_t i2c_read_regs(i2c_master_dev_handle_t dev, uint8_t reg, uint8_t *buf, size_t len)
{
    if (!dev) return ESP_ERR_INVALID_STATE;
    return i2c_master_transmit_receive(dev, &reg, 1, buf, len, 100);
}

static esp_err_t i2c_write_reg(i2c_master_dev_handle_t dev, uint8_t reg, uint8_t val)
{
    if (!dev) return ESP_ERR_INVALID_STATE;
    uint8_t data[2] = { reg, val };
    return i2c_master_transmit(dev, data, sizeof(data), 100);
}

/* ---------- AXP2101 Battery ---------- */

static void axp2101_poll(void)
{
    if (!s_axp_dev) return;
    uint8_t st1 = 0, st2 = 0, soc = 0, vh = 0, vl = 0;
    if (i2c_read_regs(s_axp_dev, AXP_REG_STATUS1, &st1, 1) != ESP_OK) return;
    i2c_read_regs(s_axp_dev, AXP_REG_STATUS2, &st2, 1);
    i2c_read_regs(s_axp_dev, AXP_REG_BAT_PERCENT, &soc, 1);
    i2c_read_regs(s_axp_dev, AXP_REG_VBAT_H, &vh, 1);
    i2c_read_regs(s_axp_dev, AXP_REG_VBAT_L, &vl, 1);

    board_battery_t b = {
        .present = (st1 & (1 << 3)) != 0,
        .vbus_good = (st1 & (1 << 5)) != 0,
        .charging = ((st2 >> 5) & 0x03) == 1,
        .percent = (st1 & (1 << 3)) ? (soc <= 100 ? (int)soc : 100) : -1,
        .voltage_mv = (((int)(vh & 0x3F)) << 8) | (int)vl,
    };

    portENTER_CRITICAL(&s_hw_mux);
    s_bat = b;
    portEXIT_CRITICAL(&s_hw_mux);

    if (b.percent >= 0) {
        ble_agent_set_battery_level((uint8_t)b.percent);
    }
}

/* ---------- PCF85063 RTC ---------- */

static void rtc_poll(void)
{
    if (!s_rtc_dev) return;
    uint8_t raw[7] = {0};
    if (i2c_read_regs(s_rtc_dev, PCF_REG_SECONDS, raw, sizeof(raw)) != ESP_OK) return;

    struct tm t = {0};
    t.tm_sec  = bcd2dec(raw[0] & 0x7F);
    t.tm_min  = bcd2dec(raw[1] & 0x7F);
    t.tm_hour = bcd2dec(raw[2] & 0x3F);
    t.tm_mday = bcd2dec(raw[3] & 0x3F);
    t.tm_wday = raw[4] & 0x07;
    t.tm_mon  = bcd2dec(raw[5] & 0x1F) - 1;
    t.tm_year = 100 + bcd2dec(raw[6]); // 2000 + YY -> tm_year since 1900

    bool valid = (t.tm_year >= 124 && t.tm_mon >= 0 && t.tm_mon <= 11 &&
                  t.tm_mday >= 1 && t.tm_mday <= 31 && t.tm_hour <= 23 && t.tm_min <= 59);

    portENTER_CRITICAL(&s_hw_mux);
    s_cached_tm = t;
    s_rtc_valid = valid;
    portEXIT_CRITICAL(&s_hw_mux);
}

/* Convert broken-down UTC calendar fields (tm_year since 1900, tm_mon 0..11) to Unix epoch seconds */
static int64_t tm_to_utc_epoch(const struct tm *t)
{
    if (!t) return 0;
    int y = t->tm_year + 1900;
    int m = t->tm_mon + 1; /* 1..12 */
    int d = t->tm_mday;
    /* Howard Hinnant civil-from-days algorithm (exact, locale/TZ independent) */
    y -= (m <= 2) ? 1 : 0;
    int era = (y >= 0 ? y : y - 399) / 400;
    unsigned yoe = (unsigned)(y - era * 400);
    unsigned doy = (153U * (unsigned)(m + (m > 2 ? -3 : 9)) + 2U) / 5U + (unsigned)d - 1U;
    unsigned doe = yoe * 365U + yoe / 4U - yoe / 100U + doy;
    int64_t days = (int64_t)era * 146097LL + (int64_t)doe - 719468LL;
    return days * 86400LL + (int64_t)t->tm_hour * 3600LL + (int64_t)t->tm_min * 60LL + (int64_t)t->tm_sec;
}

static int64_t parse_firmware_build_epoch(void)
{
    const esp_app_desc_t *desc = esp_app_get_description();
    if (!desc) return 0;
    static const char *const k_months[12] = {
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    };
    char mon_str[8] = "";
    int day = 0, year = 0, hh = 0, mm = 0, ss = 0;
    if (sscanf(desc->date, "%3s %d %d", mon_str, &day, &year) != 3) return 0;
    if (sscanf(desc->time, "%d:%d:%d", &hh, &mm, &ss) != 3) return 0;
    int mon_idx = -1;
    for (int i = 0; i < 12; i++) {
        if (strcmp(mon_str, k_months[i]) == 0) {
            mon_idx = i;
            break;
        }
    }
    if (mon_idx < 0 || year < 2024 || day < 1 || day > 31) return 0;
    struct tm bt = {
        .tm_sec = ss,
        .tm_min = mm,
        .tm_hour = hh,
        .tm_mday = day,
        .tm_mon = mon_idx,
        .tm_year = year - 1900,
    };
    /* Subtract 14h max timezone offset so local compiler wall-clock never overshoots UTC */
    int64_t approx_utc = tm_to_utc_epoch(&bt) - (14LL * 3600LL);
    return approx_utc > 1700000000LL ? approx_utc : 0;
}

/**
 * Seed POSIX system clock conservatively at cold boot so wss:// X.509 certificate
 * verification succeeds immediately before SNTP completes (or when UDP 123 is blocked).
 */
static void seed_system_clock_for_tls(void)
{
    int64_t floor_epoch = parse_firmware_build_epoch();
    struct tm rtc_tm = {0};
    if (board_rtc_get_time(&rtc_tm)) {
        /* PCF85063 stores local wall-clock (default UTC+8 = +28800s) */
        int64_t rtc_utc = tm_to_utc_epoch(&rtc_tm) - 28800LL;
        if (rtc_utc > floor_epoch) {
            floor_epoch = rtc_utc;
        }
    }
    time_t cur = time(NULL);
    if (floor_epoch > 1700000000LL && (int64_t)cur < floor_epoch) {
        struct timeval tv = {
            .tv_sec = (time_t)floor_epoch,
            .tv_usec = 0,
        };
        settimeofday(&tv, NULL);
        ESP_LOGI(TAG, "Seeded system clock for TLS (epoch=%lld)", (long long)floor_epoch);
    }
}

esp_err_t board_rtc_set_unix(int64_t epoch_sec, int tz_offset_sec)
{
    if (epoch_sec > 1700000000LL && (int64_t)time(NULL) < 1700000000LL) {
        struct timeval tv = { .tv_sec = (time_t)epoch_sec, .tv_usec = 0 };
        settimeofday(&tv, NULL);
    }
    if (!s_rtc_dev) return ESP_ERR_INVALID_STATE;
    time_t local_ts = (time_t)(epoch_sec + tz_offset_sec);
    struct tm t = {0};
    gmtime_r(&local_ts, &t);

    int yr = t.tm_year - 100;
    if (yr < 0) yr = 0;
    if (yr > 99) yr = 99;

    uint8_t buf[8] = {
        PCF_REG_SECONDS,
        dec2bcd((uint8_t)t.tm_sec) & 0x7F, // clear OS flag
        dec2bcd((uint8_t)t.tm_min),
        dec2bcd((uint8_t)t.tm_hour),
        dec2bcd((uint8_t)t.tm_mday),
        (uint8_t)(t.tm_wday & 0x07),
        dec2bcd((uint8_t)(t.tm_mon + 1)),
        dec2bcd((uint8_t)yr),
    };
    esp_err_t err = i2c_master_transmit(s_rtc_dev, buf, sizeof(buf), 100);
    if (err == ESP_OK) {
        rtc_poll();
        ESP_LOGI(TAG, "RTC synced: %04d-%02d-%02d %02d:%02d:%02d",
                 t.tm_year + 1900, t.tm_mon + 1, t.tm_mday,
                 t.tm_hour, t.tm_min, t.tm_sec);
    } else {
        ESP_LOGE(TAG, "RTC write failed: %s", esp_err_to_name(err));
    }
    return err;
}

bool board_rtc_get_time(struct tm *out_tm)
{
    bool valid;
    portENTER_CRITICAL(&s_hw_mux);
    if (out_tm) *out_tm = s_cached_tm;
    valid = s_rtc_valid;
    portEXIT_CRITICAL(&s_hw_mux);
    return valid;
}

/* ---------- NVS Alarm Persistence ---------- */

static void alarm_load_nvs(void)
{
    nvs_handle_t h;
    if (nvs_open("touchlink", NVS_READONLY, &h) == ESP_OK) {
        uint8_t en = 0, hr = 7, mn = 30;
        nvs_get_u8(h, "alm_en", &en);
        nvs_get_u8(h, "alm_hr", &hr);
        nvs_get_u8(h, "alm_mn", &mn);
        nvs_close(h);
        if (hr < 24 && mn < 60) {
            portENTER_CRITICAL(&s_hw_mux);
            s_alarm.enabled = (en != 0);
            s_alarm.hour = hr;
            s_alarm.minute = mn;
            portEXIT_CRITICAL(&s_hw_mux);
        }
    }
}

static void alarm_save_nvs(bool en, uint8_t hr, uint8_t mn)
{
    nvs_handle_t h;
    if (nvs_open("touchlink", NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u8(h, "alm_en", en ? 1 : 0);
        nvs_set_u8(h, "alm_hr", hr);
        nvs_set_u8(h, "alm_mn", mn);
        nvs_commit(h);
        nvs_close(h);
    }
}

/* ---------- 24kHz Full-Duplex ES8311 Speaker + ES7210 Dual-Mic Audio ---------- */

static bool ensure_audio_bus_locked(bool need_mic)
{
    if (!s_audio_bus_inited) {
        i2s_std_config_t i2s_24k_stereo = {
            .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(BOARD_AUDIO_SR_HZ),
            .slot_cfg = I2S_STD_PHILIP_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_STEREO),
            .gpio_cfg = {
                .mclk = BSP_I2S_MCLK,
                .bclk = BSP_I2S_SCLK,
                .ws = BSP_I2S_LCLK,
                .dout = BSP_I2S_DOUT,
                .din = BSP_I2S_DSIN,
                .invert_flags = {
                    .mclk_inv = false,
                    .bclk_inv = false,
                    .ws_inv = false,
                },
            },
        };
        if (bsp_audio_init(&i2s_24k_stereo) == ESP_OK) {
            s_audio_bus_inited = true;
        } else {
            ESP_LOGW(TAG, "bsp_audio_init(24kHz stereo) failed");
            return false;
        }
    }
    if (!s_spk_dev) {
        s_spk_dev = bsp_audio_codec_speaker_init();
    }
    if (need_mic && !s_mic_dev) {
        s_mic_dev = bsp_audio_codec_microphone_init();
    }
    return s_spk_dev != NULL && (!need_mic || s_mic_dev != NULL);
}

static void play_tone_locked(float freq_hz, int duration_ms)
{
    if (!s_spk_dev) return;

    const int sr = BOARD_AUDIO_SR_HZ;
    const int total_samples = (sr * duration_ms) / 1000;
    int16_t buf[256 * 2]; /* 256 stereo frames */
    int idx = 0;

    while (idx < total_samples) {
        int chunk = total_samples - idx;
        if (chunk > 256) chunk = 256;
        for (int i = 0; i < chunk; i++) {
            int n = idx + i;
            float env = 1.0f;
            if (n < 240) env = (float)n / 240.0f;
            else if (n > total_samples - 480) env = (float)(total_samples - n) / 480.0f;
            if (env < 0.0f) env = 0.0f;
            float s = sinf(2.0f * 3.14159265f * freq_hz * ((float)n / (float)sr));
            int16_t sample = (int16_t)(s * env * 12000.0f);
            buf[i * 2] = sample;
            buf[i * 2 + 1] = sample;
        }
        esp_codec_dev_write(s_spk_dev, buf, chunk * 2 * sizeof(int16_t));
        idx += chunk;
    }
}

static void play_chime_phrase(void)
{
    if (!s_audio_mux) return;
    if (xSemaphoreTake(s_audio_mux, pdMS_TO_TICKS(1000)) != pdTRUE) return;
    if (ensure_audio_bus_locked(false)) {
        esp_codec_dev_sample_info_t fs = {
            .bits_per_sample = 16,
            .channel = 2,
            .sample_rate = BOARD_AUDIO_SR_HZ,
        };
        if (esp_codec_dev_open(s_spk_dev, &fs) == ESP_CODEC_DEV_OK) {
            esp_codec_dev_set_out_vol(s_spk_dev, 75);
            play_tone_locked(523.25f, 120); /* C5 */
            play_tone_locked(659.25f, 120); /* E5 */
            play_tone_locked(783.99f, 140); /* G5 */
            play_tone_locked(1046.5f, 220); /* C6 */
            esp_codec_dev_close(s_spk_dev); /* Close cleanly so zero idle audio power runs */
        }
    }
    xSemaphoreGive(s_audio_mux);
}

esp_err_t board_audio_run_diagnostic(board_audio_diag_t *out_diag)
{
    board_audio_diag_t diag = {
        .speaker_ok = false,
        .mic_ok = false,
        .sample_rate_hz = BOARD_AUDIO_SR_HZ,
        .frames_transferred = 0,
        .mic1_peak = 0,
        .mic2_peak = 0,
        .mic_rms = 0,
        .elapsed_ms = 0,
    };
    if (out_diag) *out_diag = diag;
    if (!s_audio_mux) return ESP_ERR_INVALID_STATE;
    if (xSemaphoreTake(s_audio_mux, pdMS_TO_TICKS(2000)) != pdTRUE) {
        return ESP_ERR_TIMEOUT;
    }

    int64_t t0_us = esp_timer_get_time();
    if (!ensure_audio_bus_locked(true)) {
        xSemaphoreGive(s_audio_mux);
        return ESP_FAIL;
    }

    esp_codec_dev_sample_info_t fs = {
        .bits_per_sample = 16,
        .channel = 2,
        .sample_rate = BOARD_AUDIO_SR_HZ,
    };
    bool spk_open = (esp_codec_dev_open(s_spk_dev, &fs) == ESP_CODEC_DEV_OK);
    bool mic_open = spk_open && (esp_codec_dev_open(s_mic_dev, &fs) == ESP_CODEC_DEV_OK);
    if (!spk_open || !mic_open) {
        if (mic_open) esp_codec_dev_close(s_mic_dev);
        if (spk_open) esp_codec_dev_close(s_spk_dev);
        xSemaphoreGive(s_audio_mux);
        return ESP_FAIL;
    }

    esp_codec_dev_set_out_vol(s_spk_dev, 78);
    esp_codec_dev_set_in_gain(s_mic_dev, 24.0f);

    /* 60 x 20ms frames (1.2s, 28,800 stereo samples) full-duplex loopback/level check */
    int16_t tx_buf[BOARD_AUDIO_CHUNK * 2];
    int16_t rx_buf[BOARD_AUDIO_CHUNK * 2];
    const size_t frame_bytes = sizeof(tx_buf);
    const int total_chunks = 60;
    uint64_t sum_sq = 0;
    uint32_t total_samples = 0;
    bool io_ok = true;

    for (int c = 0; c < total_chunks; c++) {
        float freq = (c < 30) ? 659.25f : 880.0f;
        for (int i = 0; i < BOARD_AUDIO_CHUNK; i++) {
            int sample_idx = c * BOARD_AUDIO_CHUNK + i;
            float env = 1.0f;
            if (i < 48) env = (float)i / 48.0f;
            else if (i > BOARD_AUDIO_CHUNK - 48) env = (float)(BOARD_AUDIO_CHUNK - i) / 48.0f;
            float s = sinf(2.0f * 3.14159265f * freq * ((float)sample_idx / (float)BOARD_AUDIO_SR_HZ));
            int16_t v = (int16_t)(s * env * 9000.0f);
            tx_buf[i * 2] = v;
            tx_buf[i * 2 + 1] = v;
        }
        if (esp_codec_dev_write(s_spk_dev, tx_buf, (int)frame_bytes) != ESP_CODEC_DEV_OK) {
            io_ok = false;
            break;
        }
        memset(rx_buf, 0, frame_bytes);
        if (esp_codec_dev_read(s_mic_dev, rx_buf, (int)frame_bytes) != ESP_CODEC_DEV_OK) {
            io_ok = false;
            break;
        }
        for (int i = 0; i < BOARD_AUDIO_CHUNK; i++) {
            int32_t m1 = rx_buf[i * 2];
            int32_t m2 = rx_buf[i * 2 + 1];
            int32_t a1 = m1 < 0 ? -m1 : m1;
            int32_t a2 = m2 < 0 ? -m2 : m2;
            if (a1 > diag.mic1_peak) diag.mic1_peak = (int16_t)(a1 > 32767 ? 32767 : a1);
            if (a2 > diag.mic2_peak) diag.mic2_peak = (int16_t)(a2 > 32767 ? 32767 : a2);
            sum_sq += (uint64_t)(m1 * m1);
            total_samples++;
        }
        diag.frames_transferred += BOARD_AUDIO_CHUNK;
    }

    esp_codec_dev_close(s_mic_dev);
    esp_codec_dev_close(s_spk_dev);
    xSemaphoreGive(s_audio_mux);

    diag.speaker_ok = io_ok;
    diag.mic_ok = io_ok && (total_samples > 0);
    if (total_samples > 0) {
        diag.mic_rms = (uint16_t)sqrtf((float)sum_sq / (float)total_samples);
    }
    diag.elapsed_ms = (uint32_t)((esp_timer_get_time() - t0_us) / 1000LL);
    if (out_diag) *out_diag = diag;

    ESP_LOGI(TAG, "Audio 24kHz duplex diag: ok=%d samples=%lu mic1_peak=%d mic2_peak=%d rms=%u (%lums)",
             io_ok ? 1 : 0, (unsigned long)diag.frames_transferred,
             (int)diag.mic1_peak, (int)diag.mic2_peak, (unsigned)diag.mic_rms,
             (unsigned long)diag.elapsed_ms);
    return io_ok ? ESP_OK : ESP_FAIL;
}

static void board_hw_task(void *arg)
{
    (void)arg;
    int poll_sec = 0;
    int ring_elapsed_sec = 0;

    while (1) {
        rtc_poll();
        if (poll_sec % 5 == 0) {
            axp2101_poll();
        }
        poll_sec++;

        if (s_test_chime_req) {
            s_test_chime_req = false;
            play_chime_phrase();
        }

        /* Check alarm trigger */
        struct tm now = {0};
        bool valid = board_rtc_get_time(&now);
        board_alarm_t alm = board_alarm_get();
        if (valid && alm.enabled && !alm.ringing) {
            int cur_min_key = now.tm_hour * 60 + now.tm_min;
            if (now.tm_hour == alm.hour && now.tm_min == alm.minute &&
                now.tm_sec <= 2 && s_last_triggered_min != cur_min_key) {
                s_last_triggered_min = cur_min_key;
                ring_elapsed_sec = 0;
                portENTER_CRITICAL(&s_hw_mux);
                s_alarm.ringing = true;
                portEXIT_CRITICAL(&s_hw_mux);
                ESP_LOGI(TAG, "ALARM RINGING! (%02d:%02d)", alm.hour, alm.minute);
            }
        }

        alm = board_alarm_get();
        if (alm.ringing) {
            play_chime_phrase();
            ring_elapsed_sec += 2;
            if (ring_elapsed_sec >= 60) {
                board_alarm_dismiss();
            }
            vTaskDelay(pdMS_TO_TICKS(600));
        } else {
            vTaskDelay(pdMS_TO_TICKS(1000));
        }
    }
}

/* ---------- AXP2101 PWR key ---------- */

static void pwr_key_emit(board_pwr_key_event_t evt)
{
    board_pwr_key_cb_t cb = s_pwr_key_cb;
    if (cb) cb(evt);
}

/* Read and clear (W1C) only the power-key bits of INTSTS2. Returns 0 on I2C error. */
static uint8_t pwr_key_fetch(void)
{
    uint8_t st = 0;
    if (i2c_read_regs(s_axp_dev, AXP_REG_INTSTS2, &st, 1) != ESP_OK) return 0;
    uint8_t pk = st & AXP_PKEY_ALL;
    if (pk) i2c_write_reg(s_axp_dev, AXP_REG_INTSTS2, pk);
    return pk;
}

static void pwr_key_setup(void)
{
    uint8_t v = 0;
    /* Long-press IRQ at 2s (software shutdown), hardware forced off at 6s, keep ON time */
    if (i2c_read_regs(s_axp_dev, AXP_REG_PWRKEY_LEVEL, &v, 1) == ESP_OK) {
        v = (uint8_t)((v & 0xC3) | (AXP_IRQ_TIME_2S << 4) | (AXP_OFF_TIME_6S << 2));
        i2c_write_reg(s_axp_dev, AXP_REG_PWRKEY_LEVEL, v);
    }
    /* Hardware long-press = power off (not restart) as a failsafe if firmware hangs */
    if (i2c_read_regs(s_axp_dev, AXP_REG_PWROFF_EN, &v, 1) == ESP_OK) {
        v = (uint8_t)((v | 0x02) & ~0x01);
        i2c_write_reg(s_axp_dev, AXP_REG_PWROFF_EN, v);
    }
    /* Enable key IRQs so the status bits latch */
    if (i2c_read_regs(s_axp_dev, AXP_REG_INTEN2, &v, 1) == ESP_OK) {
        i2c_write_reg(s_axp_dev, AXP_REG_INTEN2, v | AXP_PKEY_ALL);
    }
    /* Drop stale events (e.g. the press that powered the board on) */
    i2c_write_reg(s_axp_dev, AXP_REG_INTSTS2, AXP_PKEY_ALL);
}

static void pwr_key_shutdown_sequence(bool already_released)
{
    ESP_LOGW(TAG, "PWR key long press -> shutting down");
    pwr_key_emit(BOARD_PWR_KEY_LONG);

    /* Wait until the key is released so the PMIC won't immediately power back on */
    int waited = 0;
    while (!already_released && waited < PWR_OFF_RELEASE_WAIT_MS) {
        vTaskDelay(pdMS_TO_TICKS(PWR_KEY_POLL_MS));
        waited += PWR_KEY_POLL_MS;
        if (pwr_key_fetch() & AXP_PKEY_POS_EDGE) already_released = true;
    }
    if (waited < PWR_OFF_MIN_NOTICE_MS) {
        vTaskDelay(pdMS_TO_TICKS(PWR_OFF_MIN_NOTICE_MS - waited));
    }

    board_power_off();

    /* Still alive: PMIC refused the command */
    vTaskDelay(pdMS_TO_TICKS(1500));
    ESP_LOGE(TAG, "AXP2101 power-off did not take effect");
    pwr_key_fetch();
    pwr_key_emit(BOARD_PWR_KEY_POWEROFF_FAILED);
}

static void pwr_key_task(void *arg)
{
    (void)arg;
    while (1) {
        uint8_t pk = pwr_key_fetch();
        if (pk & AXP_PKEY_LONG) {
            pwr_key_shutdown_sequence((pk & AXP_PKEY_POS_EDGE) != 0);
        } else if (pk & AXP_PKEY_SHORT) {
            ESP_LOGI(TAG, "PWR key short press");
            pwr_key_emit(BOARD_PWR_KEY_SHORT);
        }
        vTaskDelay(pdMS_TO_TICKS(PWR_KEY_POLL_MS));
    }
}

/* ---------- Public API ---------- */

esp_err_t board_hw_init(void)
{
    if (!s_audio_mux) {
        s_audio_mux = xSemaphoreCreateMutex();
        if (!s_audio_mux) return ESP_ERR_NO_MEM;
    }
    i2c_master_bus_handle_t bus = bsp_i2c_get_handle();
    if (!bus) {
        ESP_LOGE(TAG, "Failed to get BSP I2C handle");
        return ESP_FAIL;
    }

    i2c_device_config_t axp_cfg = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = AXP2101_ADDR,
        .scl_speed_hz = 400000,
    };
    if (i2c_master_bus_add_device(bus, &axp_cfg, &s_axp_dev) == ESP_OK) {
        uint8_t chip_id = 0;
        if (i2c_read_regs(s_axp_dev, AXP_REG_CHIP_ID, &chip_id, 1) == ESP_OK) {
            /* Enable battery voltage ADC (bit 0) */
            uint8_t adc = 0;
            if (i2c_read_regs(s_axp_dev, AXP_REG_ADC_CTRL, &adc, 1) == ESP_OK) {
                i2c_write_reg(s_axp_dev, AXP_REG_ADC_CTRL, adc | 0x01);
            }
            axp2101_poll();
            board_battery_t b = board_get_battery();
            ESP_LOGI(TAG, "AXP2101 ready (id=0x%02x) | bat=%d%% %dmV chg=%d usb=%d",
                     chip_id, b.percent, b.voltage_mv, b.charging, b.vbus_good);

            pwr_key_setup();
            xTaskCreate(pwr_key_task, "pwr_key", 3072, NULL, 5, NULL);
        }
    }

    i2c_device_config_t rtc_cfg = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = PCF85063_ADDR,
        .scl_speed_hz = 400000,
    };
    if (i2c_master_bus_add_device(bus, &rtc_cfg, &s_rtc_dev) == ESP_OK) {
        rtc_poll();
        struct tm t = {0};
        if (board_rtc_get_time(&t)) {
            ESP_LOGI(TAG, "PCF85063 RTC valid: %04d-%02d-%02d %02d:%02d:%02d",
                     t.tm_year + 1900, t.tm_mon + 1, t.tm_mday,
                     t.tm_hour, t.tm_min, t.tm_sec);
        } else {
            ESP_LOGI(TAG, "PCF85063 RTC detected (waiting for BLE time sync)");
        }
    }

    alarm_load_nvs();
    seed_system_clock_for_tls();
    xTaskCreate(board_hw_task, "board_hw", 4096, NULL, 3, NULL);
    return ESP_OK;
}

board_battery_t board_get_battery(void)
{
    board_battery_t out;
    portENTER_CRITICAL(&s_hw_mux);
    out = s_bat;
    portEXIT_CRITICAL(&s_hw_mux);
    return out;
}

board_alarm_t board_alarm_get(void)
{
    board_alarm_t out;
    portENTER_CRITICAL(&s_hw_mux);
    out = s_alarm;
    portEXIT_CRITICAL(&s_hw_mux);
    return out;
}

void board_alarm_set(bool enabled, uint8_t hour, uint8_t minute)
{
    hour %= 24;
    minute %= 60;
    portENTER_CRITICAL(&s_hw_mux);
    s_alarm.enabled = enabled;
    s_alarm.hour = hour;
    s_alarm.minute = minute;
    if (!enabled) s_alarm.ringing = false;
    s_last_triggered_min = -1;
    portEXIT_CRITICAL(&s_hw_mux);
    alarm_save_nvs(enabled, hour, minute);
    ESP_LOGI(TAG, "Alarm set: %02u:%02u (%s)", hour, minute, enabled ? "ON" : "OFF");
}

void board_alarm_dismiss(void)
{
    portENTER_CRITICAL(&s_hw_mux);
    s_alarm.ringing = false;
    portEXIT_CRITICAL(&s_hw_mux);
    ESP_LOGI(TAG, "Alarm dismissed");
}

void board_alarm_play_test_chime(void)
{
    s_test_chime_req = true;
}

void board_set_power_key_cb(board_pwr_key_cb_t cb)
{
    s_pwr_key_cb = cb;
}

void board_power_off(void)
{
    if (!s_axp_dev) {
        ESP_LOGE(TAG, "Power off requested but AXP2101 not available");
        return;
    }
    ESP_LOGW(TAG, "AXP2101 software power off");
    bsp_display_brightness_set(0);
    vTaskDelay(pdMS_TO_TICKS(50)); // let the log flush

    uint8_t v = 0;
    i2c_read_regs(s_axp_dev, AXP_REG_COMMON_CFG, &v, 1);
    i2c_write_reg(s_axp_dev, AXP_REG_COMMON_CFG, v | 0x01);
}
