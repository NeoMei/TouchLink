#include "ui_app.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "touchlink_logo_img.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include <inttypes.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "esp_app_desc.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/portmacro.h"
#include "lvgl.h"
#include "nvs.h"

static const char *TAG = "ui_app";

/* ---------- Porcelain Light + TouchLink Brand Palette ---------- */
#define TL_BG_CANVAS      0xF5F7FA
#define TL_BG_CARD        0xFFFFFF
#define TL_BG_SUBTLE      0xEEF2F6
#define TL_BORDER_LIGHT   0xE2E8F0
#define TL_INK_PRIMARY    0x0F172A
#define TL_INK_SECONDARY  0x475569
#define TL_INK_MUTED      0x94A3B8
#define TL_BRAND_MINT     0x10B981
#define TL_BRAND_TEAL     0x0D7A8A
#define TL_BRAND_CYAN     0x06B6D4
#define TL_BRAND_SKY      0x0EA5E9
#define TL_MINT_SOFT_BG   0xECFDF5
#define TL_MINT_SOFT_TXT  0x047857
#define TL_CYAN_SOFT_BG   0xECFEFF
#define TL_CYAN_SOFT_TXT  0x0E7490
#define TL_AMBER_SOLID    0xD97706
#define TL_AMBER_SOFT_BG  0xFFFBEB
#define TL_AMBER_SOFT_TXT 0xB45309
#define TL_ROSE_SOLID     0xE11D48
#define TL_ROSE_SOFT_BG   0xFFF1F2
#define TL_ROSE_SOFT_TXT  0xBE123C
#define TL_DARK_BG        0x09111E
#define TL_DARK_CARD      0x132035
#define TL_DARK_BORDER    0x1E293B

/* ---------- App Navigation State ---------- */
typedef enum {
    APP_HOME = -1,
    APP_STATUS = 0,
    APP_WIFI = 1,
    APP_CLOCK = 2,
    APP_BOT = 3,
    APP_COUNT = 4,
} ui_app_id_t;

static ui_app_id_t s_active_app = APP_HOME;
static lv_obj_t *s_home_root = NULL;
static lv_obj_t *s_app_roots[APP_COUNT] = {0};
static lv_obj_t *s_app_tvs[APP_COUNT] = {0};
static lv_obj_t *s_app_dots[APP_COUNT][2] = {{0}};
static lv_obj_t *s_app_tiles[APP_COUNT][2] = {{0}};

/* Thread-safe mailbox between BLE/cmd tasks and LVGL timer */
static portMUX_TYPE s_ui_mux = portMUX_INITIALIZER_UNLOCKED;
static ble_agent_state_t s_pending_ble_state = BLE_AGENT_STATE_INIT;
static ble_agent_state_t s_cur_ble_state = BLE_AGENT_STATE_INIT;
static char s_pending_peer[20] = "";
static char s_cur_peer[20] = "";
static char s_pending_log[64] = "Waiting for Bluetooth pair";
static char s_cur_log[64] = "Waiting for Bluetooth pair";
static uint32_t s_cmd_counter = 0;
static int64_t s_last_cmd_us = 0;
static bool s_ble_dirty = true;
static bool s_log_dirty = true;

/* Screen power state (owned by LVGL task; requests posted from other tasks) */
static lv_indev_t *s_indev = NULL;
static volatile bool s_req_screen_toggle = false;
static volatile bool s_req_power_off = false;
static volatile bool s_req_power_off_failed = false;
static volatile bool s_screen_on = true;
static int s_brightness = 80;
static uint16_t s_auto_off_sec = 60; /* 0 = disabled, default 60s inactivity */
static lv_obj_t *s_off_modal = NULL;

/* Home Launcher handles */
static lv_obj_t *s_home_time_lbl = NULL;
static lv_obj_t *s_home_bat_pill = NULL;
static lv_obj_t *s_home_bat_lbl = NULL;
static lv_obj_t *s_home_sub_status = NULL;
static lv_obj_t *s_home_sub_wifi = NULL;
static lv_obj_t *s_home_sub_clock = NULL;
static lv_obj_t *s_home_sub_bot = NULL;
static lv_obj_t *s_home_log_lbl = NULL;

/* App 0: TouchLink Status & Controls */
static lv_obj_t *s_status_arc = NULL;
static lv_obj_t *s_arc_badge_lbl = NULL;
static lv_obj_t *s_hero_title_lbl = NULL;
static lv_obj_t *s_hero_mode_pill = NULL;
static lv_obj_t *s_hero_mode_lbl = NULL;
static lv_obj_t *s_hero_peer_lbl = NULL;
static lv_obj_t *s_ble_val_lbl = NULL;
static lv_obj_t *s_wifi_val_lbl = NULL;
static lv_obj_t *s_cmd_val_lbl = NULL;
static lv_obj_t *s_up_val_lbl = NULL;
static lv_obj_t *s_log_lbl = NULL;
static lv_obj_t *s_devinfo_lbl = NULL;

/* App 1: Wi-Fi & QR/Server */
static lv_obj_t *s_wifi_status_lbl = NULL;
static lv_obj_t *s_wifi_ip_lbl = NULL;
static lv_obj_t *s_srv_status_lbl = NULL;
static lv_obj_t *s_ap_list = NULL;
static lv_obj_t *s_scan_btn_lbl = NULL;
static lv_obj_t *s_auto_btn = NULL;
static lv_obj_t *s_auto_btn_lbl = NULL;
static lv_obj_t *s_qr_status_lbl = NULL;
static lv_obj_t *s_qr_srv_lbl = NULL;
static uint32_t s_last_scan_seq = 0xFFFFFFFFU;
static uint32_t s_last_saved_seq = 0xFFFFFFFFU;
static wifi_mgr_state_t s_last_list_state = WIFI_MGR_DISCONNECTED;
static char s_last_list_ssid[33] = "";
static bool s_last_list_auth_fail = false;

/* Wi-Fi Modals */
static lv_obj_t *s_wifi_act_modal = NULL;
static lv_obj_t *s_wifi_act_title = NULL;
static lv_obj_t *s_wifi_act_sub = NULL;
static char s_wifi_act_ssid[33] = "";

static lv_obj_t *s_forget_modal = NULL;
static lv_obj_t *s_forget_cur_btn = NULL;
static lv_obj_t *s_forget_cur_lbl = NULL;
static lv_obj_t *s_forget_all_lbl = NULL;
static char s_forget_cur_ssid[33] = "";

typedef enum {
    KB_MODE_NONE = 0,
    KB_MODE_WIFI_PASS,
    KB_MODE_SERVER_URL,
} kb_modal_mode_t;

static kb_modal_mode_t s_kb_mode = KB_MODE_NONE;
static char s_kb_target_ssid[33] = "";
static lv_obj_t *s_kb_modal = NULL;
static lv_obj_t *s_kb_title = NULL;
static lv_obj_t *s_kb_ta = NULL;
static lv_obj_t *s_kb = NULL;

/* App 2: Clock, Alarm & Display Power */
static lv_obj_t *s_clock_lbl = NULL;
static lv_obj_t *s_date_lbl = NULL;
static lv_obj_t *s_bat_lbl = NULL;
static lv_obj_t *s_alm_lbl = NULL;
static lv_obj_t *s_alm_sw = NULL;
static lv_obj_t *s_alm_modal = NULL;
static lv_obj_t *s_alm_modal_time = NULL;
static lv_obj_t *s_bright_lbl = NULL;
static lv_obj_t *s_sleep_opt_btns[4] = {0};
static const uint16_t s_sleep_presets[4] = { 30, 60, 180, 0 };

/* App 3: Companion Face & Moods */
static lv_obj_t *s_eye_l = NULL;
static lv_obj_t *s_eye_r = NULL;
static lv_obj_t *s_bot_sub = NULL;
static lv_obj_t *s_bot_stats_lbl = NULL;
static lv_obj_t *s_mood_btns[4] = {0};
static int s_bot_mood = 0; /* 0=Auto, 1=Mint, 2=Ocean, 3=Sunset */
static uint8_t s_bot_tap_blink = 0;

/* ---------- Public Thread-Safe API ---------- */

void ui_app_post_ble_state(ble_agent_state_t state, const char *peer_addr)
{
    portENTER_CRITICAL(&s_ui_mux);
    s_pending_ble_state = state;
    if (peer_addr) {
        snprintf(s_pending_peer, sizeof(s_pending_peer), "%s", peer_addr);
    } else {
        s_pending_peer[0] = '\0';
    }
    s_ble_dirty = true;
    portEXIT_CRITICAL(&s_ui_mux);
}

void ui_app_post_cmd_log(const char *summary)
{
    if (!summary) return;
    portENTER_CRITICAL(&s_ui_mux);
    snprintf(s_pending_log, sizeof(s_pending_log), "%s", summary);
    s_cmd_counter++;
    s_last_cmd_us = esp_timer_get_time();
    s_log_dirty = true;
    portEXIT_CRITICAL(&s_ui_mux);
}

void ui_app_post_screen_toggle(void)
{
    s_req_screen_toggle = true;
}

void ui_app_post_power_off(bool failed)
{
    if (failed) {
        s_req_power_off_failed = true;
    } else {
        s_req_power_off = true;
    }
}

bool ui_app_is_screen_on(void)
{
    return s_screen_on;
}

/* ---------- Screen Power & NVS Helpers ---------- */

static lv_obj_t *get_active_tv(void)
{
    if (s_active_app >= 0 && s_active_app < APP_COUNT) {
        return s_app_tvs[s_active_app];
    }
    return NULL;
}

static void set_active_tv_scrollable(bool en)
{
    lv_obj_t *tv = get_active_tv();
    if (!tv) return;
    if (en) lv_obj_add_flag(tv, LV_OBJ_FLAG_SCROLLABLE);
    else lv_obj_remove_flag(tv, LV_OBJ_FLAG_SCROLLABLE);
}

static void apply_screen_on(bool on)
{
    if (on == s_screen_on) return;
    lv_indev_t *indev = s_indev;

    if (on) {
        if (indev) {
            lv_indev_reset(indev, NULL);
            lv_indev_enable(indev, true);
        }
        lv_display_trigger_activity(NULL);
        lv_obj_invalidate(lv_screen_active());
        lv_refr_now(NULL);
        bsp_display_brightness_set(s_brightness);
        ESP_LOGI(TAG, "Screen ON (brightness=%d%%)", s_brightness);
    } else {
        bsp_display_brightness_set(0);
        if (indev) {
            lv_indev_reset(indev, NULL);
            lv_indev_enable(indev, false);
        }
        set_active_tv_scrollable(true);
        ESP_LOGI(TAG, "Screen OFF");
    }
    s_screen_on = on;
}

static void auto_off_load_nvs(void)
{
    nvs_handle_t h;
    if (nvs_open("touchlink", NVS_READONLY, &h) == ESP_OK) {
        uint16_t sec = 60;
        if (nvs_get_u16(h, "scr_off_s", &sec) == ESP_OK) {
            if (sec == 0 || sec == 30 || sec == 60 || sec == 180) {
                s_auto_off_sec = sec;
            }
        }
        nvs_close(h);
    }
}

static void auto_off_save_nvs(uint16_t sec)
{
    nvs_handle_t h;
    if (nvs_open("touchlink", NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_u16(h, "scr_off_s", sec);
        nvs_commit(h);
        nvs_close(h);
    }
}

/* ---------- Lightweight Differential Label Helpers ---------- */

static void set_label_if_diff(lv_obj_t *lbl, const char *txt)
{
    if (!lbl || !txt) return;
    const char *cur = lv_label_get_text(lbl);
    if (!cur || strcmp(cur, txt) != 0) {
        lv_label_set_text(lbl, txt);
    }
}

static void set_label_fmt_if_diff(lv_obj_t *lbl, const char *fmt, ...)
{
    if (!lbl || !fmt) return;
    char buf[128];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    set_label_if_diff(lbl, buf);
}

/* ---------- Shared Visual Helpers ---------- */

static lv_obj_t *make_mini_btn(lv_obj_t *parent, const char *txt, int w, int h, uint32_t bg, lv_event_cb_t cb, void *ud)
{
    lv_obj_t *b = lv_button_create(parent);
    lv_obj_set_size(b, w, h);
    lv_obj_set_style_radius(b, 9, 0);
    lv_obj_set_style_bg_color(b, lv_color_hex(bg), 0);
    lv_obj_set_style_shadow_width(b, 0, 0);
    lv_obj_set_style_pad_all(b, 0, 0);
    if (cb) lv_obj_add_event_cb(b, cb, LV_EVENT_CLICKED, ud);
    lv_obj_t *l = lv_label_create(b);
    lv_label_set_text(l, txt);
    lv_obj_set_style_text_font(l, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(l, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(l);
    return b;
}

static lv_obj_t *make_card(lv_obj_t *parent, int w, int h, int radius, int pad, bool dark)
{
    lv_obj_t *c = lv_obj_create(parent);
    lv_obj_set_size(c, w, h);
    lv_obj_set_style_radius(c, radius, 0);
    lv_obj_set_style_bg_color(c, lv_color_hex(dark ? TL_DARK_CARD : TL_BG_CARD), 0);
    lv_obj_set_style_bg_opa(c, LV_OPA_COVER, 0);
    lv_obj_set_style_border_color(c, lv_color_hex(dark ? TL_DARK_BORDER : TL_BORDER_LIGHT), 0);
    lv_obj_set_style_border_width(c, 1, 0);
    lv_obj_set_style_shadow_width(c, 0, 0);
    lv_obj_set_style_pad_all(c, pad, 0);
    lv_obj_remove_flag(c, LV_OBJ_FLAG_SCROLLABLE);
    return c;
}

/* ---------- App Switching (Home <-> Independent Apps) ---------- */

static void update_app_dots(ui_app_id_t app_id, int page_idx, bool dark)
{
    if (app_id < 0 || app_id >= APP_COUNT) return;
    for (int i = 0; i < 2; i++) {
        lv_obj_t *dot = s_app_dots[app_id][i];
        if (!dot) continue;
        lv_obj_set_size(dot, i == page_idx ? 14 : 6, 5);
        uint32_t inactive = dark ? 0x334155 : 0xCBD5E1;
        lv_obj_set_style_bg_color(dot, lv_color_hex(i == page_idx ? TL_BRAND_MINT : inactive), 0);
    }
}

static void app_tv_changed_cb(lv_event_t *e)
{
    ui_app_id_t app_id = (ui_app_id_t)(intptr_t)lv_event_get_user_data(e);
    if (app_id < 0 || app_id >= APP_COUNT || !s_app_tvs[app_id]) return;
    lv_obj_t *act = lv_tileview_get_tile_active(s_app_tvs[app_id]);
    int idx = (act == s_app_tiles[app_id][1]) ? 1 : 0;
    update_app_dots(app_id, idx, app_id == APP_BOT);
}

static void close_all_submodals(void)
{
    s_kb_mode = KB_MODE_NONE;
    if (s_kb_modal) lv_obj_add_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);
    if (s_wifi_act_modal) lv_obj_add_flag(s_wifi_act_modal, LV_OBJ_FLAG_HIDDEN);
    if (s_forget_modal) lv_obj_add_flag(s_forget_modal, LV_OBJ_FLAG_HIDDEN);
}

static void open_app(ui_app_id_t app_id)
{
    close_all_submodals();
    if (app_id < 0 || app_id >= APP_COUNT) {
        /* Return to Home Desktop */
        for (int i = 0; i < APP_COUNT; i++) {
            if (s_app_roots[i]) lv_obj_add_flag(s_app_roots[i], LV_OBJ_FLAG_HIDDEN);
        }
        if (s_home_root) lv_obj_remove_flag(s_home_root, LV_OBJ_FLAG_HIDDEN);
        s_active_app = APP_HOME;
        lv_display_trigger_activity(NULL);
        return;
    }

    if (s_home_root) lv_obj_add_flag(s_home_root, LV_OBJ_FLAG_HIDDEN);
    for (int i = 0; i < APP_COUNT; i++) {
        if (!s_app_roots[i]) continue;
        if (i == app_id) {
            lv_obj_remove_flag(s_app_roots[i], LV_OBJ_FLAG_HIDDEN);
            if (s_app_tvs[i]) {
                lv_obj_add_flag(s_app_tvs[i], LV_OBJ_FLAG_SCROLLABLE);
                lv_tileview_set_tile_by_index(s_app_tvs[i], 0, 0, LV_ANIM_OFF);
                update_app_dots((ui_app_id_t)i, 0, i == APP_BOT);
            }
        } else {
            lv_obj_add_flag(s_app_roots[i], LV_OBJ_FLAG_HIDDEN);
        }
    }
    s_active_app = app_id;
    lv_display_trigger_activity(NULL);
}

static void app_exit_btn_cb(lv_event_t *e)
{
    (void)e;
    open_app(APP_HOME);
}

static void home_app_icon_cb(lv_event_t *e)
{
    ui_app_id_t app_id = (ui_app_id_t)(intptr_t)lv_event_get_user_data(e);
    open_app(app_id);
}

/* Create a full-screen independent App shell with Top Exit Bar + internal 2-page Tileview */
static void create_app_shell(lv_obj_t *scr, ui_app_id_t app_id, const char *title, bool dark)
{
    lv_obj_t *root = lv_obj_create(scr);
    lv_obj_remove_style_all(root);
    lv_obj_set_size(root, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(root, lv_color_hex(dark ? TL_DARK_BG : TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(root, LV_OPA_COVER, 0);
    lv_obj_set_flex_flow(root, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(root, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(root, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(root, LV_OBJ_FLAG_HIDDEN);
    s_app_roots[app_id] = root;

    /* Top App Bar (34px): Exit button + App Title + Page Dots */
    lv_obj_t *bar = lv_obj_create(root);
    lv_obj_remove_style_all(bar);
    lv_obj_set_size(bar, LV_PCT(100), 34);
    lv_obj_set_style_bg_color(bar, lv_color_hex(dark ? 0x0F172A : TL_BG_CARD), 0);
    lv_obj_set_style_bg_opa(bar, LV_OPA_COVER, 0);
    lv_obj_set_style_border_color(bar, lv_color_hex(dark ? TL_DARK_BORDER : TL_BORDER_LIGHT), 0);
    lv_obj_set_style_border_width(bar, 1, 0);
    lv_obj_set_style_border_side(bar, LV_BORDER_SIDE_BOTTOM, 0);
    lv_obj_set_style_pad_hor(bar, 8, 0);
    lv_obj_set_flex_flow(bar, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(bar, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(bar, LV_OBJ_FLAG_SCROLLABLE);

    /* Exit / Back to Desktop button */
    lv_obj_t *back_btn = lv_button_create(bar);
    lv_obj_set_size(back_btn, 58, 24);
    lv_obj_set_style_radius(back_btn, 12, 0);
    lv_obj_set_style_bg_color(back_btn, lv_color_hex(dark ? 0x1E293B : TL_BG_SUBTLE), 0);
    lv_obj_set_style_shadow_width(back_btn, 0, 0);
    lv_obj_set_style_pad_all(back_btn, 0, 0);
    lv_obj_add_event_cb(back_btn, app_exit_btn_cb, LV_EVENT_CLICKED, NULL);
    lv_obj_t *blbl = lv_label_create(back_btn);
    lv_label_set_text(blbl, LV_SYMBOL_LEFT " Exit");
    lv_obj_set_style_text_font(blbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(blbl, lv_color_hex(dark ? 0xE2E8F0 : TL_INK_PRIMARY), 0);
    lv_obj_center(blbl);

    lv_obj_t *tlbl = lv_label_create(bar);
    lv_label_set_text(tlbl, title);
    lv_obj_set_style_text_font(tlbl, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(tlbl, lv_color_hex(dark ? 0xF8FAFC : TL_INK_PRIMARY), 0);

    /* 2-page indicator dots for this app */
    lv_obj_t *drow = lv_obj_create(bar);
    lv_obj_remove_style_all(drow);
    lv_obj_set_size(drow, 34, 12);
    lv_obj_set_flex_flow(drow, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(drow, 5, 0);
    lv_obj_set_flex_align(drow, LV_FLEX_ALIGN_END, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    for (int i = 0; i < 2; i++) {
        lv_obj_t *dot = lv_obj_create(drow);
        lv_obj_remove_style_all(dot);
        lv_obj_set_size(dot, i == 0 ? 14 : 6, 5);
        lv_obj_set_style_radius(dot, 3, 0);
        lv_obj_set_style_bg_opa(dot, LV_OPA_COVER, 0);
        uint32_t inactive = dark ? 0x334155 : 0xCBD5E1;
        lv_obj_set_style_bg_color(dot, lv_color_hex(i == 0 ? TL_BRAND_MINT : inactive), 0);
        s_app_dots[app_id][i] = dot;
    }

    /* Independent 2-page swipeable Tileview belonging exclusively to this app */
    lv_obj_t *tv = lv_tileview_create(root);
    lv_obj_set_size(tv, LV_PCT(100), 250);
    lv_obj_set_style_bg_color(tv, lv_color_hex(dark ? TL_DARK_BG : TL_BG_CANVAS), 0);
    lv_obj_set_scrollbar_mode(tv, LV_SCROLLBAR_MODE_OFF);
    lv_obj_add_event_cb(tv, app_tv_changed_cb, LV_EVENT_VALUE_CHANGED, (void *)(intptr_t)app_id);
    s_app_tvs[app_id] = tv;

    s_app_tiles[app_id][0] = lv_tileview_add_tile(tv, 0, 0, LV_DIR_RIGHT);
    s_app_tiles[app_id][1] = lv_tileview_add_tile(tv, 1, 0, LV_DIR_LEFT);
}

/* ---------- Home Launcher (Desktop 2x2 App Grid) ---------- */

static void emergency_stop_btn_cb(lv_event_t *e)
{
    (void)e;
    cmd_engine_emergency_stop();
    ui_app_post_cmd_log("STOP: HID released");
}

static lv_obj_t *make_app_icon_card(lv_obj_t *parent, ui_app_id_t app_id, const char *name,
                                    const char *init_sub, uint32_t icon_bg, const char *symbol,
                                    bool twin_eyes_icon, lv_obj_t **out_sub_lbl)
{
    lv_obj_t *btn = lv_button_create(parent);
    lv_obj_set_size(btn, 105, 94);
    lv_obj_set_style_radius(btn, 18, 0);
    lv_obj_set_style_bg_color(btn, lv_color_hex(TL_BG_CARD), 0);
    lv_obj_set_style_bg_color(btn, lv_color_hex(TL_BG_SUBTLE), LV_STATE_PRESSED);
    lv_obj_set_style_border_color(btn, lv_color_hex(TL_BORDER_LIGHT), 0);
    lv_obj_set_style_border_width(btn, 1, 0);
    lv_obj_set_style_shadow_width(btn, 0, 0);
    lv_obj_set_style_pad_ver(btn, 8, 0);
    lv_obj_set_style_pad_hor(btn, 6, 0);
    lv_obj_set_flex_flow(btn, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(btn, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(btn, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_event_cb(btn, home_app_icon_cb, LV_EVENT_CLICKED, (void *)(intptr_t)app_id);

    /* Squircle App Icon Badge (40x40) */
    lv_obj_t *badge = lv_obj_create(btn);
    lv_obj_remove_style_all(badge);
    lv_obj_set_size(badge, 40, 40);
    lv_obj_set_style_radius(badge, 12, 0);
    lv_obj_set_style_bg_color(badge, lv_color_hex(icon_bg), 0);
    lv_obj_set_style_bg_opa(badge, LV_OPA_COVER, 0);
    lv_obj_remove_flag(badge, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_remove_flag(badge, LV_OBJ_FLAG_SCROLLABLE);

    if (twin_eyes_icon) {
        lv_obj_set_flex_flow(badge, LV_FLEX_FLOW_ROW);
        lv_obj_set_style_pad_column(badge, 6, 0);
        lv_obj_set_flex_align(badge, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
        lv_obj_t *el = lv_obj_create(badge);
        lv_obj_remove_style_all(el);
        lv_obj_set_size(el, 10, 14);
        lv_obj_set_style_radius(el, 5, 0);
        lv_obj_set_style_bg_opa(el, LV_OPA_COVER, 0);
        lv_obj_set_style_bg_color(el, lv_color_hex(0x1FD49B), 0);
        lv_obj_remove_flag(el, LV_OBJ_FLAG_CLICKABLE);

        lv_obj_t *er = lv_obj_create(badge);
        lv_obj_remove_style_all(er);
        lv_obj_set_size(er, 10, 14);
        lv_obj_set_style_radius(er, 5, 0);
        lv_obj_set_style_bg_opa(er, LV_OPA_COVER, 0);
        lv_obj_set_style_bg_color(er, lv_color_hex(0x14A8F0), 0);
        lv_obj_remove_flag(er, LV_OBJ_FLAG_CLICKABLE);
    } else {
        lv_obj_t *sym = lv_label_create(badge);
        lv_label_set_text(sym, symbol);
        lv_obj_set_style_text_font(sym, &lv_font_montserrat_20, 0);
        lv_obj_set_style_text_color(sym, lv_color_hex(0xFFFFFF), 0);
        lv_obj_center(sym);
    }

    lv_obj_t *nlbl = lv_label_create(btn);
    lv_label_set_text(nlbl, name);
    lv_obj_set_style_text_font(nlbl, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(nlbl, lv_color_hex(TL_INK_PRIMARY), 0);

    lv_obj_t *slbl = lv_label_create(btn);
    lv_label_set_text(slbl, init_sub);
    lv_label_set_long_mode(slbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(slbl, 92);
    lv_obj_set_style_text_align(slbl, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(slbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(slbl, lv_color_hex(TL_INK_MUTED), 0);
    if (out_sub_lbl) *out_sub_lbl = slbl;
    return btn;
}

static void build_home_launcher(lv_obj_t *scr)
{
    s_home_root = lv_obj_create(scr);
    lv_obj_remove_style_all(s_home_root);
    lv_obj_set_size(s_home_root, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_home_root, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(s_home_root, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(s_home_root, 10, 0);
    lv_obj_set_style_pad_ver(s_home_root, 8, 0);
    lv_obj_set_flex_flow(s_home_root, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_home_root, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(s_home_root, LV_OBJ_FLAG_SCROLLABLE);

    /* 1. Top Status Bar */
    lv_obj_t *hdr = lv_obj_create(s_home_root);
    lv_obj_remove_style_all(hdr);
    lv_obj_set_size(hdr, LV_PCT(100), 28);
    lv_obj_set_flex_flow(hdr, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(hdr, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *brand = lv_obj_create(hdr);
    lv_obj_remove_style_all(brand);
    lv_obj_set_size(brand, LV_SIZE_CONTENT, 28);
    lv_obj_set_flex_flow(brand, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(brand, 6, 0);
    lv_obj_set_flex_align(brand, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *logo_img = lv_image_create(brand);
    lv_image_set_src(logo_img, &s_touchlink_logo_28);

    lv_obj_t *title = lv_label_create(brand);
    lv_label_set_text(title, "TouchLink");
    lv_obj_set_style_text_font(title, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(title, lv_color_hex(TL_INK_PRIMARY), 0);

    lv_obj_t *hright = lv_obj_create(hdr);
    lv_obj_remove_style_all(hright);
    lv_obj_set_size(hright, LV_SIZE_CONTENT, 24);
    lv_obj_set_flex_flow(hright, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(hright, 5, 0);
    lv_obj_set_flex_align(hright, LV_FLEX_ALIGN_END, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_home_time_lbl = lv_label_create(hright);
    lv_label_set_text(s_home_time_lbl, "--:--");
    lv_obj_set_style_text_font(s_home_time_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_home_time_lbl, lv_color_hex(TL_INK_SECONDARY), 0);

    s_home_bat_pill = lv_obj_create(hright);
    lv_obj_remove_style_all(s_home_bat_pill);
    lv_obj_set_size(s_home_bat_pill, LV_SIZE_CONTENT, 20);
    lv_obj_set_style_pad_hor(s_home_bat_pill, 6, 0);
    lv_obj_set_style_radius(s_home_bat_pill, 10, 0);
    lv_obj_set_style_bg_opa(s_home_bat_pill, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_home_bat_pill, lv_color_hex(TL_MINT_SOFT_BG), 0);

    s_home_bat_lbl = lv_label_create(s_home_bat_pill);
    lv_label_set_text(s_home_bat_lbl, "--%");
    lv_obj_set_style_text_font(s_home_bat_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_home_bat_lbl, lv_color_hex(TL_MINT_SOFT_TXT), 0);
    lv_obj_center(s_home_bat_lbl);

    /* 2. Row 1: Status & Wi-Fi Apps */
    lv_obj_t *row1 = lv_obj_create(s_home_root);
    lv_obj_remove_style_all(row1);
    lv_obj_set_size(row1, LV_PCT(100), 94);
    lv_obj_set_flex_flow(row1, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(row1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    make_app_icon_card(row1, APP_STATUS, "Status", "Pairing", TL_BRAND_MINT, LV_SYMBOL_BLUETOOTH, false, &s_home_sub_status);
    make_app_icon_card(row1, APP_WIFI, "Wi-Fi", "Offline", TL_BRAND_SKY, LV_SYMBOL_WIFI, false, &s_home_sub_wifi);

    /* 3. Row 2: Clock & Companion Apps */
    lv_obj_t *row2 = lv_obj_create(s_home_root);
    lv_obj_remove_style_all(row2);
    lv_obj_set_size(row2, LV_PCT(100), 94);
    lv_obj_set_flex_flow(row2, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(row2, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    make_app_icon_card(row2, APP_CLOCK, "Clock", "--:--", TL_AMBER_SOLID, LV_SYMBOL_BELL, false, &s_home_sub_clock);
    make_app_icon_card(row2, APP_BOT, "Companion", "Standby", TL_INK_PRIMARY, "", true, &s_home_sub_bot);

    /* 4. Bottom Dock: Live Activity Ticker + Emergency STOP */
    lv_obj_t *dock = lv_obj_create(s_home_root);
    lv_obj_remove_style_all(dock);
    lv_obj_set_size(dock, LV_PCT(100), 32);
    lv_obj_set_flex_flow(dock, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(dock, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *lpill = make_card(dock, 152, 32, 12, 0, false);
    lv_obj_set_style_pad_hor(lpill, 8, 0);
    s_home_log_lbl = lv_label_create(lpill);
    lv_label_set_text(s_home_log_lbl, "Waiting for BLE");
    lv_label_set_long_mode(s_home_log_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_home_log_lbl, 136);
    lv_obj_set_style_text_font(s_home_log_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_home_log_lbl, lv_color_hex(TL_CYAN_SOFT_TXT), 0);
    lv_obj_center(s_home_log_lbl);

    lv_obj_t *stop_btn = lv_button_create(dock);
    lv_obj_set_size(stop_btn, 62, 32);
    lv_obj_set_style_radius(stop_btn, 12, 0);
    lv_obj_set_style_bg_color(stop_btn, lv_color_hex(TL_ROSE_SOLID), 0);
    lv_obj_set_style_shadow_width(stop_btn, 0, 0);
    lv_obj_set_style_pad_all(stop_btn, 0, 0);
    lv_obj_add_event_cb(stop_btn, emergency_stop_btn_cb, LV_EVENT_PRESSED, NULL);
    lv_obj_t *sl = lv_label_create(stop_btn);
    lv_label_set_text(sl, LV_SYMBOL_STOP " STOP");
    lv_obj_set_style_text_font(sl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(sl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(sl);
}

/* ---------- App 0: TouchLink Status (Page 0: Telemetry, Page 1: HID Controls & Info) ---------- */

static void quick_hid_btn_cb(lv_event_t *e)
{
    const char *cmd = (const char *)lv_event_get_user_data(e);
    if (!cmd) return;
    cmd_engine_enqueue(cmd, strlen(cmd));
}

static void clear_bonds_btn_cb(lv_event_t *e)
{
    (void)e;
    ble_agent_clear_bonds();
    ui_app_post_cmd_log("BLE bonds cleared");
}

static void build_app_status(void)
{
    /* Page 0: Hardware Telemetry Hub */
    lv_obj_t *t0 = s_app_tiles[APP_STATUS][0];
    lv_obj_set_style_bg_color(t0, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(t0, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t0, 10, 0);
    lv_obj_set_style_pad_ver(t0, 8, 0);
    lv_obj_set_flex_flow(t0, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t0, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    /* Hero Card */
    lv_obj_t *hero = make_card(t0, LV_PCT(100), 86, 16, 9, false);
    lv_obj_set_flex_flow(hero, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(hero, 12, 0);
    lv_obj_set_flex_align(hero, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_status_arc = lv_arc_create(hero);
    lv_obj_set_size(s_status_arc, 58, 58);
    lv_arc_set_rotation(s_status_arc, 270);
    lv_arc_set_bg_angles(s_status_arc, 0, 360);
    lv_arc_set_range(s_status_arc, 0, 100);
    lv_arc_set_value(s_status_arc, 40);
    lv_obj_remove_style(s_status_arc, NULL, LV_PART_KNOB);
    lv_obj_remove_flag(s_status_arc, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_set_style_arc_width(s_status_arc, 6, LV_PART_MAIN);
    lv_obj_set_style_arc_width(s_status_arc, 6, LV_PART_INDICATOR);
    lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_BG_SUBTLE), LV_PART_MAIN);
    lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_AMBER_SOLID), LV_PART_INDICATOR);

    s_arc_badge_lbl = lv_label_create(s_status_arc);
    lv_label_set_text(s_arc_badge_lbl, "ADV");
    lv_obj_set_style_text_font(s_arc_badge_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_arc_badge_lbl, lv_color_hex(TL_AMBER_SOFT_TXT), 0);
    lv_obj_center(s_arc_badge_lbl);

    lv_obj_t *hinfo = lv_obj_create(hero);
    lv_obj_remove_style_all(hinfo);
    lv_obj_set_size(hinfo, 126, LV_SIZE_CONTENT);
    lv_obj_set_flex_flow(hinfo, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_style_pad_row(hinfo, 4, 0);
    lv_obj_set_flex_align(hinfo, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    s_hero_title_lbl = lv_label_create(hinfo);
    lv_label_set_text(s_hero_title_lbl, "Pairing BLE");
    lv_obj_set_style_text_font(s_hero_title_lbl, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(s_hero_title_lbl, lv_color_hex(TL_INK_PRIMARY), 0);

    s_hero_mode_pill = lv_obj_create(hinfo);
    lv_obj_remove_style_all(s_hero_mode_pill);
    lv_obj_set_size(s_hero_mode_pill, LV_SIZE_CONTENT, 20);
    lv_obj_set_style_pad_hor(s_hero_mode_pill, 7, 0);
    lv_obj_set_style_radius(s_hero_mode_pill, 10, 0);
    lv_obj_set_style_bg_opa(s_hero_mode_pill, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_hero_mode_pill, lv_color_hex(TL_AMBER_SOFT_BG), 0);

    s_hero_mode_lbl = lv_label_create(s_hero_mode_pill);
    lv_label_set_text(s_hero_mode_lbl, "BLE Standby");
    lv_obj_set_style_text_font(s_hero_mode_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_hero_mode_lbl, lv_color_hex(TL_AMBER_SOFT_TXT), 0);
    lv_obj_center(s_hero_mode_lbl);

    s_hero_peer_lbl = lv_label_create(hinfo);
    lv_label_set_text(s_hero_peer_lbl, "Pair: TouchLink");
    lv_label_set_long_mode(s_hero_peer_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_hero_peer_lbl, 124);
    lv_obj_set_style_text_font(s_hero_peer_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_hero_peer_lbl, lv_color_hex(TL_INK_MUTED), 0);

    /* Dual Telemetry Cards */
    lv_obj_t *trow = lv_obj_create(t0);
    lv_obj_remove_style_all(trow);
    lv_obj_set_size(trow, LV_PCT(100), 52);
    lv_obj_set_flex_flow(trow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(trow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *c_left = make_card(trow, 106, 52, 14, 7, false);
    lv_obj_set_flex_flow(c_left, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(c_left, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    s_ble_val_lbl = lv_label_create(c_left);
    lv_label_set_text(s_ble_val_lbl, "BLE: ADV");
    lv_obj_set_style_text_font(s_ble_val_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_ble_val_lbl, lv_color_hex(TL_AMBER_SOFT_TXT), 0);

    s_wifi_val_lbl = lv_label_create(c_left);
    lv_label_set_text(s_wifi_val_lbl, "WiFi: OFF");
    lv_label_set_long_mode(s_wifi_val_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_wifi_val_lbl, 92);
    lv_obj_set_style_text_font(s_wifi_val_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_wifi_val_lbl, lv_color_hex(TL_INK_MUTED), 0);

    lv_obj_t *c_right = make_card(trow, 106, 52, 14, 7, false);
    lv_obj_set_flex_flow(c_right, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(c_right, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    s_cmd_val_lbl = lv_label_create(c_right);
    lv_label_set_text(s_cmd_val_lbl, "CMD: 0");
    lv_obj_set_style_text_font(s_cmd_val_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_cmd_val_lbl, lv_color_hex(TL_INK_PRIMARY), 0);

    s_up_val_lbl = lv_label_create(c_right);
    lv_label_set_text(s_up_val_lbl, "UP: 00:00");
    lv_obj_set_style_text_font(s_up_val_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_up_val_lbl, lv_color_hex(TL_INK_MUTED), 0);

    /* Live Ticker Pill */
    lv_obj_t *lpill = lv_obj_create(t0);
    lv_obj_set_size(lpill, LV_PCT(100), 28);
    lv_obj_set_style_radius(lpill, 12, 0);
    lv_obj_set_style_bg_color(lpill, lv_color_hex(TL_CYAN_SOFT_BG), 0);
    lv_obj_set_style_bg_opa(lpill, LV_OPA_COVER, 0);
    lv_obj_set_style_border_color(lpill, lv_color_hex(0xA5F3FC), 0);
    lv_obj_set_style_border_width(lpill, 1, 0);
    lv_obj_set_style_pad_hor(lpill, 8, 0);
    lv_obj_set_style_pad_ver(lpill, 0, 0);
    lv_obj_remove_flag(lpill, LV_OBJ_FLAG_SCROLLABLE);

    s_log_lbl = lv_label_create(lpill);
    lv_label_set_long_mode(s_log_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_log_lbl, LV_PCT(100));
    lv_obj_set_style_text_align(s_log_lbl, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(s_log_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_log_lbl, lv_color_hex(TL_CYAN_SOFT_TXT), 0);
    lv_label_set_text(s_log_lbl, "Waiting for Bluetooth pair");
    lv_obj_center(s_log_lbl);

    /* Emergency Stop */
    lv_obj_t *stop_btn = lv_button_create(t0);
    lv_obj_set_size(stop_btn, LV_PCT(100), 34);
    lv_obj_set_style_radius(stop_btn, 12, 0);
    lv_obj_set_style_bg_color(stop_btn, lv_color_hex(TL_ROSE_SOLID), 0);
    lv_obj_set_style_shadow_width(stop_btn, 0, 0);
    lv_obj_add_event_cb(stop_btn, emergency_stop_btn_cb, LV_EVENT_PRESSED, NULL);

    lv_obj_t *stop_lbl = lv_label_create(stop_btn);
    lv_label_set_text(stop_lbl, LV_SYMBOL_STOP "  STOP  |  Release HID");
    lv_obj_set_style_text_font(stop_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(stop_lbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(stop_lbl);

    /* Page 1: Quick HID Controls & Device Info */
    lv_obj_t *t1 = s_app_tiles[APP_STATUS][1];
    lv_obj_set_style_bg_color(t1, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(t1, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t1, 10, 0);
    lv_obj_set_style_pad_ver(t1, 8, 0);
    lv_obj_set_flex_flow(t1, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *qcard = make_card(t1, LV_PCT(100), 104, 14, 8, false);
    lv_obj_set_flex_flow(qcard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(qcard, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    lv_obj_t *qtitle = lv_label_create(qcard);
    lv_label_set_text(qtitle, "Quick Phone HID Keys");
    lv_obj_set_style_text_font(qtitle, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(qtitle, lv_color_hex(TL_INK_SECONDARY), 0);

    lv_obj_t *qr1 = lv_obj_create(qcard);
    lv_obj_remove_style_all(qr1);
    lv_obj_set_size(qr1, LV_PCT(100), 30);
    lv_obj_set_flex_flow(qr1, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(qr1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    make_mini_btn(qr1, LV_SYMBOL_HOME " Home", 96, 30, TL_BRAND_TEAL, quick_hid_btn_cb, (void *)"home");
    make_mini_btn(qr1, LV_SYMBOL_LEFT " Back", 96, 30, 0x475569, quick_hid_btn_cb, (void *)"back");

    lv_obj_t *qr2 = lv_obj_create(qcard);
    lv_obj_remove_style_all(qr2);
    lv_obj_set_size(qr2, LV_PCT(100), 30);
    lv_obj_set_flex_flow(qr2, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(qr2, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    make_mini_btn(qr2, LV_SYMBOL_VOLUME_MAX " Vol+", 96, 30, TL_BRAND_SKY, quick_hid_btn_cb, (void *)"vol+");
    make_mini_btn(qr2, LV_SYMBOL_VOLUME_MID " Vol-", 96, 30, 0x64748B, quick_hid_btn_cb, (void *)"vol-");

    lv_obj_t *icard = make_card(t1, LV_PCT(100), 82, 14, 9, false);
    lv_obj_set_flex_flow(icard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(icard, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    s_devinfo_lbl = lv_label_create(icard);
    lv_label_set_text(s_devinfo_lbl, "Device Info loading...");
    lv_obj_set_width(s_devinfo_lbl, LV_PCT(100));
    lv_obj_set_style_text_font(s_devinfo_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_devinfo_lbl, lv_color_hex(TL_INK_SECONDARY), 0);

    make_mini_btn(t1, LV_SYMBOL_REFRESH "  Reset BLE Bonds", 220, 32, 0x64748B, clear_bonds_btn_cb, NULL);
}

/* ---------- Fullscreen Touch Keyboard Modal ---------- */

static void close_kb_modal(void)
{
    s_kb_mode = KB_MODE_NONE;
    if (s_kb_modal) lv_obj_add_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);
    set_active_tv_scrollable(true);
}

static void open_kb_modal(kb_modal_mode_t mode, const char *title, const char *initial_text)
{
    if (!s_kb_modal || !s_kb_ta || !s_kb_title) return;
    s_kb_mode = mode;
    lv_label_set_text(s_kb_title, title);
    lv_textarea_set_text(s_kb_ta, initial_text ? initial_text : "");
    if (s_kb) lv_keyboard_set_mode(s_kb, LV_KEYBOARD_MODE_TEXT_LOWER);
    lv_obj_remove_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);
    lv_obj_move_foreground(s_kb_modal);
    set_active_tv_scrollable(false);
}

static void kb_sym_toggle_cb(lv_event_t *e)
{
    (void)e;
    if (!s_kb) return;
    lv_keyboard_mode_t cur = lv_keyboard_get_mode(s_kb);
    lv_keyboard_set_mode(s_kb, cur == LV_KEYBOARD_MODE_USER_1 ? LV_KEYBOARD_MODE_TEXT_LOWER : LV_KEYBOARD_MODE_USER_1);
}

static const char * const s_full_sym_map[] = {
    "~", "`", "!", "@", "#", "$", "%", "^", "&", "*", "\n",
    "(", ")", "-", "_", "=", "+", "[", "]", "{", "}", "\n",
    "\\", "|", ";", ":", "'", "\"", ",", ".", "/", "?", "\n",
    "<", ">", "abc", " ", LV_SYMBOL_BACKSPACE, LV_SYMBOL_OK, ""
};

static const lv_buttonmatrix_ctrl_t s_full_sym_ctrl[] = {
    1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
    1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
    1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
    1, 1, 2, 2, 2, 2
};

static void kb_cancel_cb(lv_event_t *e)
{
    (void)e;
    close_kb_modal();
}

static void kb_confirm_input(void)
{
    const char *txt = s_kb_ta ? lv_textarea_get_text(s_kb_ta) : "";
    if (s_kb_mode == KB_MODE_WIFI_PASS && s_kb_target_ssid[0] != '\0') {
        wifi_mgr_connect(s_kb_target_ssid, txt);
        ui_app_post_cmd_log("WiFi connecting...");
    } else if (s_kb_mode == KB_MODE_SERVER_URL && txt && txt[0] != '\0') {
        wifi_mgr_set_server_cfg(txt, NULL, NULL);
        ws_direct_notify_config_changed();
        ui_app_post_cmd_log("Server URL saved");
    }
    close_kb_modal();
}

static void kb_event_cb(lv_event_t *e)
{
    lv_event_code_t code = lv_event_get_code(e);
    if (code == LV_EVENT_READY) kb_confirm_input();
    else if (code == LV_EVENT_CANCEL) close_kb_modal();
}

static void build_kb_modal(lv_obj_t *scr)
{
    s_kb_modal = lv_obj_create(scr);
    lv_obj_set_size(s_kb_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_kb_modal, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(s_kb_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_kb_modal, 0, 0);
    lv_obj_set_style_radius(s_kb_modal, 0, 0);
    lv_obj_set_style_pad_all(s_kb_modal, 6, 0);
    lv_obj_set_style_pad_row(s_kb_modal, 6, 0);
    lv_obj_set_flex_flow(s_kb_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_kb_modal, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(s_kb_modal, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);

    lv_obj_t *bar = lv_obj_create(s_kb_modal);
    lv_obj_remove_style_all(bar);
    lv_obj_set_size(bar, LV_PCT(100), 28);
    lv_obj_set_flex_flow(bar, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(bar, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_kb_title = lv_label_create(bar);
    lv_label_set_text(s_kb_title, "Input");
    lv_label_set_long_mode(s_kb_title, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_kb_title, 126);
    lv_obj_set_style_text_font(s_kb_title, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_kb_title, lv_color_hex(TL_BRAND_TEAL), 0);

    lv_obj_t *rbtns = lv_obj_create(bar);
    lv_obj_remove_style_all(rbtns);
    lv_obj_set_size(rbtns, LV_SIZE_CONTENT, 28);
    lv_obj_set_flex_flow(rbtns, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(rbtns, 4, 0);

    make_mini_btn(rbtns, "Sym+", 48, 28, TL_BRAND_TEAL, kb_sym_toggle_cb, NULL);
    make_mini_btn(rbtns, "X", 30, 28, 0x64748B, kb_cancel_cb, NULL);

    s_kb_ta = lv_textarea_create(s_kb_modal);
    lv_obj_set_size(s_kb_ta, LV_PCT(100), 42);
    lv_textarea_set_one_line(s_kb_ta, true);
    lv_textarea_set_placeholder_text(s_kb_ta, "Type here...");
    lv_obj_set_style_bg_color(s_kb_ta, lv_color_hex(TL_BG_CARD), 0);
    lv_obj_set_style_text_color(s_kb_ta, lv_color_hex(TL_INK_PRIMARY), 0);
    lv_obj_set_style_border_color(s_kb_ta, lv_color_hex(TL_BRAND_MINT), 0);
    lv_obj_set_style_border_width(s_kb_ta, 1, 0);
    lv_obj_set_style_text_font(s_kb_ta, &lv_font_montserrat_14, 0);

    s_kb = lv_keyboard_create(s_kb_modal);
    lv_obj_set_size(s_kb, LV_PCT(100), 184);
    lv_keyboard_set_map(s_kb, LV_KEYBOARD_MODE_USER_1, s_full_sym_map, s_full_sym_ctrl);
    lv_keyboard_set_textarea(s_kb, s_kb_ta);
    lv_obj_set_style_bg_color(s_kb, lv_color_hex(TL_BG_SUBTLE), 0);
    lv_obj_set_style_bg_color(s_kb, lv_color_hex(TL_BG_CARD), LV_PART_ITEMS);
    lv_obj_set_style_text_color(s_kb, lv_color_hex(TL_INK_PRIMARY), LV_PART_ITEMS);
    lv_obj_set_style_text_font(s_kb, &lv_font_montserrat_12, LV_PART_ITEMS);
    lv_obj_add_event_cb(s_kb, kb_event_cb, LV_EVENT_ALL, NULL);
}

/* ---------- App 1: Wi-Fi (Page 0: Scanner/Saved, Page 1: QR Setup & Server URL) ---------- */

#define UI_WIFI_ROW_MAX (WIFI_MGR_MAX_SCAN_APS + WIFI_MGR_MAX_SAVED_APS)

typedef struct {
    char ssid[33];
    int8_t rssi;
    bool in_range;
    bool encrypted;
    bool saved;
} ui_wifi_row_t;

static ui_wifi_row_t s_ap_rows[UI_WIFI_ROW_MAX];

static void close_wifi_act_modal(void)
{
    if (s_wifi_act_modal) lv_obj_add_flag(s_wifi_act_modal, LV_OBJ_FLAG_HIDDEN);
    if (s_kb_mode == KB_MODE_NONE) set_active_tv_scrollable(true);
}

static void open_wifi_act_modal(const char *ssid, const char *sub_text)
{
    if (!s_wifi_act_modal || !ssid || !ssid[0]) return;
    snprintf(s_wifi_act_ssid, sizeof(s_wifi_act_ssid), "%s", ssid);
    if (s_wifi_act_title) lv_label_set_text(s_wifi_act_title, s_wifi_act_ssid);
    if (s_wifi_act_sub) lv_label_set_text(s_wifi_act_sub, sub_text ? sub_text : "Saved Wi-Fi");
    lv_obj_remove_flag(s_wifi_act_modal, LV_OBJ_FLAG_HIDDEN);
    lv_obj_move_foreground(s_wifi_act_modal);
    set_active_tv_scrollable(false);
}

static void wifi_act_connect_cb(lv_event_t *e)
{
    (void)e;
    if (s_wifi_act_ssid[0]) {
        wifi_mgr_connect_saved(s_wifi_act_ssid);
        char msg[64];
        snprintf(msg, sizeof(msg), "Joining %.22s", s_wifi_act_ssid);
        ui_app_post_cmd_log(msg);
    }
    close_wifi_act_modal();
}

static void wifi_act_edit_pass_cb(lv_event_t *e)
{
    (void)e;
    char ssid[33];
    snprintf(ssid, sizeof(ssid), "%s", s_wifi_act_ssid);
    close_wifi_act_modal();
    if (ssid[0]) {
        snprintf(s_kb_target_ssid, sizeof(s_kb_target_ssid), "%s", ssid);
        char title[48];
        snprintf(title, sizeof(title), "Pass: %.24s", s_kb_target_ssid);
        open_kb_modal(KB_MODE_WIFI_PASS, title, "");
    }
}

static void wifi_act_forget_cb(lv_event_t *e)
{
    (void)e;
    if (s_wifi_act_ssid[0]) {
        wifi_mgr_forget_ssid(s_wifi_act_ssid);
        char msg[64];
        snprintf(msg, sizeof(msg), "Forgot %.24s", s_wifi_act_ssid);
        ui_app_post_cmd_log(msg);
    }
    close_wifi_act_modal();
}

static void wifi_act_cancel_cb(lv_event_t *e)
{
    (void)e;
    close_wifi_act_modal();
}

static void build_wifi_act_modal(lv_obj_t *scr)
{
    s_wifi_act_modal = lv_obj_create(scr);
    lv_obj_set_size(s_wifi_act_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_wifi_act_modal, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(s_wifi_act_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_wifi_act_modal, 0, 0);
    lv_obj_set_style_radius(s_wifi_act_modal, 0, 0);
    lv_obj_set_style_pad_all(s_wifi_act_modal, 16, 0);
    lv_obj_set_style_pad_row(s_wifi_act_modal, 10, 0);
    lv_obj_set_flex_flow(s_wifi_act_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_wifi_act_modal, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(s_wifi_act_modal, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(s_wifi_act_modal, LV_OBJ_FLAG_HIDDEN);

    s_wifi_act_title = lv_label_create(s_wifi_act_modal);
    lv_label_set_text(s_wifi_act_title, "Wi-Fi");
    lv_label_set_long_mode(s_wifi_act_title, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_wifi_act_title, LV_PCT(100));
    lv_obj_set_style_text_align(s_wifi_act_title, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(s_wifi_act_title, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(s_wifi_act_title, lv_color_hex(TL_INK_PRIMARY), 0);

    s_wifi_act_sub = lv_label_create(s_wifi_act_modal);
    lv_label_set_text(s_wifi_act_sub, "Saved Wi-Fi");
    lv_obj_set_style_text_font(s_wifi_act_sub, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_wifi_act_sub, lv_color_hex(TL_INK_SECONDARY), 0);

    make_mini_btn(s_wifi_act_modal, LV_SYMBOL_WIFI "  Reconnect", 196, 36, TL_BRAND_MINT, wifi_act_connect_cb, NULL);
    make_mini_btn(s_wifi_act_modal, LV_SYMBOL_EDIT "  Edit Password", 196, 36, TL_BRAND_TEAL, wifi_act_edit_pass_cb, NULL);
    make_mini_btn(s_wifi_act_modal, LV_SYMBOL_TRASH "  Forget Wi-Fi", 196, 36, TL_ROSE_SOLID, wifi_act_forget_cb, NULL);
    make_mini_btn(s_wifi_act_modal, "Cancel", 196, 34, 0x64748B, wifi_act_cancel_cb, NULL);
}

static void close_forget_modal(void)
{
    if (s_forget_modal) lv_obj_add_flag(s_forget_modal, LV_OBJ_FLAG_HIDDEN);
    if (s_kb_mode == KB_MODE_NONE) set_active_tv_scrollable(true);
}

static void forget_cur_cb(lv_event_t *e)
{
    (void)e;
    if (s_forget_cur_ssid[0]) {
        wifi_mgr_forget_ssid(s_forget_cur_ssid);
        char msg[64];
        snprintf(msg, sizeof(msg), "Forgot %.24s", s_forget_cur_ssid);
        ui_app_post_cmd_log(msg);
    }
    close_forget_modal();
}

static void forget_all_cb(lv_event_t *e)
{
    (void)e;
    wifi_mgr_forget();
    ui_app_post_cmd_log("All saved Wi-Fi cleared");
    close_forget_modal();
}

static void forget_cancel_cb(lv_event_t *e)
{
    (void)e;
    close_forget_modal();
}

static void build_forget_modal(lv_obj_t *scr)
{
    s_forget_modal = lv_obj_create(scr);
    lv_obj_set_size(s_forget_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_forget_modal, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(s_forget_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_forget_modal, 0, 0);
    lv_obj_set_style_radius(s_forget_modal, 0, 0);
    lv_obj_set_style_pad_all(s_forget_modal, 16, 0);
    lv_obj_set_style_pad_row(s_forget_modal, 12, 0);
    lv_obj_set_flex_flow(s_forget_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_forget_modal, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(s_forget_modal, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(s_forget_modal, LV_OBJ_FLAG_HIDDEN);

    lv_obj_t *t = lv_label_create(s_forget_modal);
    lv_label_set_text(t, "Forget Saved Wi-Fi");
    lv_obj_set_style_text_font(t, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(t, lv_color_hex(TL_INK_PRIMARY), 0);

    lv_obj_t *hint = lv_label_create(s_forget_modal);
    lv_label_set_text(hint, "Tip: Long-press any saved\nWi-Fi in list to manage it");
    lv_obj_set_style_text_align(hint, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(hint, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(hint, lv_color_hex(TL_INK_SECONDARY), 0);

    s_forget_cur_btn = make_mini_btn(s_forget_modal, "Forget Current", 196, 38, TL_AMBER_SOLID, forget_cur_cb, NULL);
    s_forget_cur_lbl = lv_obj_get_child(s_forget_cur_btn, 0);

    lv_obj_t *ball = make_mini_btn(s_forget_modal, "Forget All Saved", 196, 38, TL_ROSE_SOLID, forget_all_cb, NULL);
    s_forget_all_lbl = lv_obj_get_child(ball, 0);

    make_mini_btn(s_forget_modal, "Cancel", 196, 36, 0x64748B, forget_cancel_cb, NULL);
}

static void refresh_auto_btn_style(bool auto_on)
{
    static int s_last_auto = -1;
    int cur = auto_on ? 1 : 0;
    if (cur == s_last_auto) return;
    s_last_auto = cur;
    if (s_auto_btn) {
        lv_obj_set_style_bg_color(s_auto_btn, lv_color_hex(auto_on ? TL_BRAND_MINT : 0x64748B), 0);
    }
    if (s_auto_btn_lbl) {
        lv_label_set_text(s_auto_btn_lbl, auto_on ? "Auto" : "Manual");
    }
}

static void wifi_scan_btn_cb(lv_event_t *e)
{
    (void)e;
    wifi_mgr_start_scan();
    if (s_scan_btn_lbl) lv_label_set_text(s_scan_btn_lbl, "...");
}

static void wifi_auto_btn_cb(lv_event_t *e)
{
    (void)e;
    bool next = !wifi_mgr_get_auto_connect();
    wifi_mgr_set_auto_connect(next);
    refresh_auto_btn_style(next);
    ui_app_post_cmd_log(next ? "Auto Wi-Fi: ON" : "Auto Wi-Fi: OFF");
}

static void wifi_forget_btn_cb(lv_event_t *e)
{
    (void)e;
    wifi_mgr_status_t ws = wifi_mgr_get_status();
    if (ws.saved_count == 0) {
        wifi_mgr_forget();
        ui_app_post_cmd_log("No saved Wi-Fi");
        return;
    }
    bool has_cur_saved = (ws.ssid[0] != '\0' && wifi_mgr_is_saved(ws.ssid));
    if (has_cur_saved) {
        snprintf(s_forget_cur_ssid, sizeof(s_forget_cur_ssid), "%s", ws.ssid);
        if (s_forget_cur_btn) lv_obj_remove_flag(s_forget_cur_btn, LV_OBJ_FLAG_HIDDEN);
        if (s_forget_cur_lbl) lv_label_set_text_fmt(s_forget_cur_lbl, "Forget %.14s", ws.ssid);
    } else {
        s_forget_cur_ssid[0] = '\0';
        if (s_forget_cur_btn) lv_obj_add_flag(s_forget_cur_btn, LV_OBJ_FLAG_HIDDEN);
    }
    if (s_forget_all_lbl) {
        lv_label_set_text_fmt(s_forget_all_lbl, "Forget All (%u)", (unsigned)ws.saved_count);
    }
    lv_obj_remove_flag(s_forget_modal, LV_OBJ_FLAG_HIDDEN);
    lv_obj_move_foreground(s_forget_modal);
    set_active_tv_scrollable(false);
}

static void srv_edit_btn_cb(lv_event_t *e)
{
    (void)e;
    touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
    open_kb_modal(KB_MODE_SERVER_URL, "Server WS URL", cfg.ws_url);
}

static void ap_item_event_cb(lv_event_t *e)
{
    lv_event_code_t code = lv_event_get_code(e);
    const ui_wifi_row_t *row = (const ui_wifi_row_t *)lv_event_get_user_data(e);
    if (!row || !row->ssid[0]) return;

    wifi_mgr_status_t ws = wifi_mgr_get_status();
    bool is_connected_cur = (ws.state == WIFI_MGR_CONNECTED && strcmp(ws.ssid, row->ssid) == 0);

    if (code == LV_EVENT_LONG_PRESSED) {
        if (row->saved) {
            const char *sub = is_connected_cur ? "Connected (Saved)" :
                              (row->in_range ? "In range (Saved)" : "Out of range (Saved)");
            open_wifi_act_modal(row->ssid, sub);
        }
        return;
    }

    if (code != LV_EVENT_SHORT_CLICKED) return;

    if (row->saved) {
        if (is_connected_cur) {
            open_wifi_act_modal(row->ssid, "Connected (Saved)");
        } else if (ws.auth_failed && strcmp(ws.last_fail_ssid, row->ssid) == 0) {
            snprintf(s_kb_target_ssid, sizeof(s_kb_target_ssid), "%s", row->ssid);
            char title[48];
            snprintf(title, sizeof(title), "New pass: %.20s", s_kb_target_ssid);
            open_kb_modal(KB_MODE_WIFI_PASS, title, "");
        } else {
            wifi_mgr_connect_saved(row->ssid);
            char msg[64];
            snprintf(msg, sizeof(msg), "Joining %.22s", row->ssid);
            ui_app_post_cmd_log(msg);
        }
    } else if (!row->encrypted) {
        wifi_mgr_connect(row->ssid, "");
        char msg[64];
        snprintf(msg, sizeof(msg), "Connecting %.24s", row->ssid);
        ui_app_post_cmd_log(msg);
    } else {
        snprintf(s_kb_target_ssid, sizeof(s_kb_target_ssid), "%s", row->ssid);
        char title[48];
        snprintf(title, sizeof(title), "WiFi: %.24s", s_kb_target_ssid);
        open_kb_modal(KB_MODE_WIFI_PASS, title, "");
    }
}

static void rebuild_ap_list_ui(const wifi_mgr_status_t *ws)
{
    if (!s_ap_list || !ws) return;

    wifi_mgr_ap_t aps[WIFI_MGR_MAX_SCAN_APS];
    wifi_mgr_saved_ap_t saved_aps[WIFI_MGR_MAX_SAVED_APS];
    uint32_t scan_seq = 0;
    uint32_t saved_seq = 0;
    size_t scan_n = wifi_mgr_get_scan_results(aps, WIFI_MGR_MAX_SCAN_APS, &scan_seq);
    size_t saved_n = wifi_mgr_get_saved_aps(saved_aps, WIFI_MGR_MAX_SAVED_APS, &saved_seq);

    bool changed = (scan_seq != s_last_scan_seq) ||
                   (saved_seq != s_last_saved_seq) ||
                   (ws->state != s_last_list_state) ||
                   (ws->auth_failed != s_last_list_auth_fail) ||
                   (strcmp(ws->ssid, s_last_list_ssid) != 0);
    if (!changed) return;

    s_last_scan_seq = scan_seq;
    s_last_saved_seq = saved_seq;
    s_last_list_state = ws->state;
    s_last_list_auth_fail = ws->auth_failed;
    snprintf(s_last_list_ssid, sizeof(s_last_list_ssid), "%s", ws->ssid);

    size_t row_cnt = 0;
    if (ws->state != WIFI_MGR_DISCONNECTED && ws->ssid[0] != '\0') {
        for (size_t i = 0; i < scan_n; i++) {
            if (strcmp(aps[i].ssid, ws->ssid) == 0 && row_cnt < UI_WIFI_ROW_MAX) {
                snprintf(s_ap_rows[row_cnt].ssid, sizeof(s_ap_rows[row_cnt].ssid), "%s", aps[i].ssid);
                s_ap_rows[row_cnt].rssi = aps[i].rssi;
                s_ap_rows[row_cnt].in_range = true;
                s_ap_rows[row_cnt].encrypted = aps[i].encrypted;
                s_ap_rows[row_cnt].saved = aps[i].saved;
                row_cnt++;
                break;
            }
        }
    }
    for (size_t i = 0; i < scan_n && row_cnt < UI_WIFI_ROW_MAX; i++) {
        if (row_cnt > 0 && strcmp(aps[i].ssid, s_ap_rows[0].ssid) == 0) continue;
        snprintf(s_ap_rows[row_cnt].ssid, sizeof(s_ap_rows[row_cnt].ssid), "%s", aps[i].ssid);
        s_ap_rows[row_cnt].rssi = aps[i].rssi;
        s_ap_rows[row_cnt].in_range = true;
        s_ap_rows[row_cnt].encrypted = aps[i].encrypted;
        s_ap_rows[row_cnt].saved = aps[i].saved;
        row_cnt++;
    }
    for (size_t i = 0; i < saved_n && row_cnt < UI_WIFI_ROW_MAX; i++) {
        bool already = false;
        for (size_t j = 0; j < row_cnt; j++) {
            if (strcmp(s_ap_rows[j].ssid, saved_aps[i].ssid) == 0) {
                already = true;
                break;
            }
        }
        if (already) continue;
        snprintf(s_ap_rows[row_cnt].ssid, sizeof(s_ap_rows[row_cnt].ssid), "%s", saved_aps[i].ssid);
        s_ap_rows[row_cnt].rssi = 0;
        s_ap_rows[row_cnt].in_range = false;
        s_ap_rows[row_cnt].encrypted = true;
        s_ap_rows[row_cnt].saved = true;
        row_cnt++;
    }

    lv_obj_clean(s_ap_list);
    if (row_cnt == 0) {
        lv_obj_t *empty = lv_label_create(s_ap_list);
        lv_label_set_text(empty, "Tap Scan or swipe -> for QR Setup");
        lv_obj_set_style_text_font(empty, &lv_font_montserrat_12, 0);
        lv_obj_set_style_text_color(empty, lv_color_hex(TL_INK_MUTED), 0);
        return;
    }

    for (size_t i = 0; i < row_cnt; i++) {
        ui_wifi_row_t *r = &s_ap_rows[i];
        bool is_conn = (ws->state == WIFI_MGR_CONNECTED && strcmp(ws->ssid, r->ssid) == 0);
        bool is_joining = (ws->state == WIFI_MGR_CONNECTING && strcmp(ws->ssid, r->ssid) == 0);
        bool is_auth_err = (ws->auth_failed && strcmp(ws->last_fail_ssid, r->ssid) == 0);

        lv_obj_t *btn = lv_button_create(s_ap_list);
        lv_obj_set_size(btn, LV_PCT(100), 32);
        lv_obj_set_style_radius(btn, 9, 0);
        lv_obj_set_style_shadow_width(btn, 0, 0);
        lv_obj_set_style_pad_hor(btn, 8, 0);
        lv_obj_set_style_pad_ver(btn, 0, 0);
        lv_obj_set_flex_flow(btn, LV_FLEX_FLOW_ROW);
        lv_obj_set_flex_align(btn, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

        if (is_conn) {
            lv_obj_set_style_bg_color(btn, lv_color_hex(TL_MINT_SOFT_BG), 0);
            lv_obj_set_style_border_color(btn, lv_color_hex(TL_BRAND_MINT), 0);
            lv_obj_set_style_border_width(btn, 1, 0);
        } else if (is_joining) {
            lv_obj_set_style_bg_color(btn, lv_color_hex(TL_AMBER_SOFT_BG), 0);
            lv_obj_set_style_border_color(btn, lv_color_hex(TL_AMBER_SOLID), 0);
            lv_obj_set_style_border_width(btn, 1, 0);
        } else if (is_auth_err) {
            lv_obj_set_style_bg_color(btn, lv_color_hex(TL_ROSE_SOFT_BG), 0);
            lv_obj_set_style_border_color(btn, lv_color_hex(TL_ROSE_SOLID), 0);
            lv_obj_set_style_border_width(btn, 1, 0);
        } else if (r->saved && r->in_range) {
            lv_obj_set_style_bg_color(btn, lv_color_hex(TL_CYAN_SOFT_BG), 0);
            lv_obj_set_style_border_color(btn, lv_color_hex(0xA5F3FC), 0);
            lv_obj_set_style_border_width(btn, 1, 0);
        } else {
            lv_obj_set_style_bg_color(btn, lv_color_hex(TL_BG_CANVAS), 0);
            lv_obj_set_style_border_color(btn, lv_color_hex(TL_BORDER_LIGHT), 0);
            lv_obj_set_style_border_width(btn, 1, 0);
        }

        lv_obj_add_event_cb(btn, ap_item_event_cb, LV_EVENT_SHORT_CLICKED, r);
        lv_obj_add_event_cb(btn, ap_item_event_cb, LV_EVENT_LONG_PRESSED, r);

        lv_obj_t *lbl_ssid = lv_label_create(btn);
        if (is_conn) lv_label_set_text_fmt(lbl_ssid, LV_SYMBOL_OK " %s", r->ssid);
        else if (is_joining) lv_label_set_text_fmt(lbl_ssid, LV_SYMBOL_REFRESH " %s", r->ssid);
        else if (r->saved) lv_label_set_text_fmt(lbl_ssid, LV_SYMBOL_WIFI " %s", r->ssid);
        else lv_label_set_text(lbl_ssid, r->ssid);
        lv_label_set_long_mode(lbl_ssid, LV_LABEL_LONG_CLIP);
        lv_obj_set_width(lbl_ssid, 132);
        lv_obj_set_style_text_font(lbl_ssid, &lv_font_montserrat_12, 0);
        uint32_t name_col = is_conn ? TL_MINT_SOFT_TXT :
                            (r->saved && !r->in_range && !is_joining ? TL_INK_MUTED : TL_INK_PRIMARY);
        lv_obj_set_style_text_color(lbl_ssid, lv_color_hex(name_col), 0);

        lv_obj_t *lbl_right = lv_label_create(btn);
        lv_obj_set_style_text_font(lbl_right, &lv_font_montserrat_12, 0);
        if (is_joining) {
            lv_label_set_text(lbl_right, "...");
            lv_obj_set_style_text_color(lbl_right, lv_color_hex(TL_AMBER_SOFT_TXT), 0);
        } else if (is_auth_err) {
            lv_label_set_text(lbl_right, "Pass!");
            lv_obj_set_style_text_color(lbl_right, lv_color_hex(TL_ROSE_SOFT_TXT), 0);
        } else if (r->in_range) {
            lv_label_set_text_fmt(lbl_right, "%ddB%s", (int)r->rssi, (!r->saved && r->encrypted) ? "*" : "");
            uint32_t col = r->rssi > -60 ? TL_MINT_SOFT_TXT : (r->rssi > -75 ? TL_AMBER_SOFT_TXT : TL_INK_MUTED);
            lv_obj_set_style_text_color(lbl_right, lv_color_hex(col), 0);
        } else {
            lv_label_set_text(lbl_right, "Saved");
            lv_obj_set_style_text_color(lbl_right, lv_color_hex(TL_INK_MUTED), 0);
        }
    }
}

static void build_app_wifi(void)
{
    /* Page 0: Wi-Fi Scanner & Saved AP List */
    lv_obj_t *t0 = s_app_tiles[APP_WIFI][0];
    lv_obj_set_style_bg_color(t0, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(t0, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t0, 10, 0);
    lv_obj_set_style_pad_ver(t0, 8, 0);
    lv_obj_set_flex_flow(t0, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t0, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *scard = make_card(t0, LV_PCT(100), 48, 12, 7, false);
    lv_obj_set_flex_flow(scard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(scard, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    lv_obj_t *srow = lv_obj_create(scard);
    lv_obj_remove_style_all(srow);
    lv_obj_set_size(srow, LV_PCT(100), 16);
    lv_obj_set_flex_flow(srow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(srow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_wifi_ip_lbl = lv_label_create(srow);
    lv_label_set_text(s_wifi_ip_lbl, "No Wi-Fi configured");
    lv_label_set_long_mode(s_wifi_ip_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_wifi_ip_lbl, 140);
    lv_obj_set_style_text_font(s_wifi_ip_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_wifi_ip_lbl, lv_color_hex(TL_INK_PRIMARY), 0);

    s_wifi_status_lbl = lv_label_create(srow);
    lv_label_set_text(s_wifi_status_lbl, "Offline");
    lv_obj_set_style_text_font(s_wifi_status_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_wifi_status_lbl, lv_color_hex(TL_INK_MUTED), 0);

    s_srv_status_lbl = lv_label_create(scard);
    lv_label_set_text(s_srv_status_lbl, "Mode: Standby");
    lv_label_set_long_mode(s_srv_status_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_srv_status_lbl, LV_PCT(100));
    lv_obj_set_style_text_font(s_srv_status_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_srv_status_lbl, lv_color_hex(TL_BRAND_TEAL), 0);

    lv_obj_t *brow = lv_obj_create(t0);
    lv_obj_remove_style_all(brow);
    lv_obj_set_size(brow, LV_PCT(100), 28);
    lv_obj_set_flex_flow(brow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(brow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *scan_btn = make_mini_btn(brow, LV_SYMBOL_REFRESH " Scan", 70, 28, TL_BRAND_TEAL, wifi_scan_btn_cb, NULL);
    s_scan_btn_lbl = lv_obj_get_child(scan_btn, 0);
    s_auto_btn = make_mini_btn(brow, "Auto", 66, 28, TL_BRAND_MINT, wifi_auto_btn_cb, NULL);
    s_auto_btn_lbl = lv_obj_get_child(s_auto_btn, 0);
    make_mini_btn(brow, "Forget", 70, 28, 0x64748B, wifi_forget_btn_cb, NULL);

    s_ap_list = lv_obj_create(t0);
    lv_obj_set_size(s_ap_list, LV_PCT(100), 144);
    lv_obj_set_style_bg_color(s_ap_list, lv_color_hex(TL_BG_CARD), 0);
    lv_obj_set_style_border_color(s_ap_list, lv_color_hex(TL_BORDER_LIGHT), 0);
    lv_obj_set_style_border_width(s_ap_list, 1, 0);
    lv_obj_set_style_radius(s_ap_list, 12, 0);
    lv_obj_set_style_pad_all(s_ap_list, 5, 0);
    lv_obj_set_style_pad_row(s_ap_list, 4, 0);
    lv_obj_set_flex_flow(s_ap_list, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_scroll_dir(s_ap_list, LV_DIR_VER);

    lv_obj_t *hint = lv_label_create(s_ap_list);
    lv_label_set_text(hint, "Tap Scan or swipe -> for QR Setup");
    lv_obj_set_style_text_font(hint, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(hint, lv_color_hex(TL_INK_MUTED), 0);

    /* Page 1: Dedicated Phone QR Setup & Server URL */
    lv_obj_t *t1 = s_app_tiles[APP_WIFI][1];
    lv_obj_set_style_bg_color(t1, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(t1, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t1, 10, 0);
    lv_obj_set_style_pad_ver(t1, 8, 0);
    lv_obj_set_flex_flow(t1, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *qcard = make_card(t1, 140, 140, 16, 8, false);
    lv_obj_set_flex_flow(qcard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(qcard, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    char mac[24] = "";
    char url[128] = "";
    ble_agent_get_mac_str(mac, sizeof(mac));
    snprintf(url, sizeof(url), "https://touchlink.quukk.com/setup?ble=TouchLink&mac=%s", mac);

    lv_obj_t *qr = lv_qrcode_create(qcard);
    lv_qrcode_set_size(qr, 122);
    lv_qrcode_set_dark_color(qr, lv_color_hex(TL_INK_PRIMARY));
    lv_qrcode_set_light_color(qr, lv_color_hex(0xFFFFFF));
    lv_qrcode_update(qr, url, strlen(url));
    lv_obj_center(qr);

    s_qr_status_lbl = lv_label_create(t1);
    lv_label_set_text(s_qr_status_lbl, "Scan QR in App for Phone Wi-Fi");
    lv_label_set_long_mode(s_qr_status_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_qr_status_lbl, LV_PCT(100));
    lv_obj_set_style_text_align(s_qr_status_lbl, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(s_qr_status_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_qr_status_lbl, lv_color_hex(TL_BRAND_TEAL), 0);

    lv_obj_t *srv_card = make_card(t1, LV_PCT(100), 48, 12, 7, false);
    lv_obj_set_flex_flow(srv_card, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(srv_card, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_qr_srv_lbl = lv_label_create(srv_card);
    lv_label_set_text(s_qr_srv_lbl, "touchlink.quukk.com");
    lv_label_set_long_mode(s_qr_srv_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_qr_srv_lbl, 146);
    lv_obj_set_style_text_font(s_qr_srv_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_qr_srv_lbl, lv_color_hex(TL_INK_SECONDARY), 0);

    make_mini_btn(srv_card, "Edit", 52, 28, TL_BRAND_SKY, srv_edit_btn_cb, NULL);
}

/* ---------- App 2: Clock (Page 0: Clock & Alarm, Page 1: Display & Power) ---------- */

static void slider_event_cb(lv_event_t *e)
{
    lv_event_code_t code = lv_event_get_code(e);
    if (code == LV_EVENT_PRESSED) {
        set_active_tv_scrollable(false);
    } else if (code == LV_EVENT_RELEASED || code == LV_EVENT_PRESS_LOST) {
        set_active_tv_scrollable(true);
    } else if (code == LV_EVENT_VALUE_CHANGED) {
        lv_obj_t *slider = lv_event_get_target(e);
        int32_t v = lv_slider_get_value(slider);
        s_brightness = (int)v;
        bsp_display_brightness_set((int)v);
        set_label_fmt_if_diff(s_bright_lbl, "%" PRId32 "%%", v);
    }
}

static void refresh_sleep_opt_styles(void)
{
    for (int i = 0; i < 4; i++) {
        if (!s_sleep_opt_btns[i]) continue;
        bool active = (s_auto_off_sec == s_sleep_presets[i]);
        lv_obj_set_style_bg_color(s_sleep_opt_btns[i], lv_color_hex(active ? TL_BRAND_MINT : TL_BG_SUBTLE), 0);
        lv_obj_t *lbl = lv_obj_get_child(s_sleep_opt_btns[i], 0);
        if (lbl) lv_obj_set_style_text_color(lbl, lv_color_hex(active ? 0xFFFFFF : TL_INK_SECONDARY), 0);
    }
}

static void sleep_opt_btn_cb(lv_event_t *e)
{
    int idx = (int)(intptr_t)lv_event_get_user_data(e);
    if (idx < 0 || idx >= 4) return;
    s_auto_off_sec = s_sleep_presets[idx];
    auto_off_save_nvs(s_auto_off_sec);
    refresh_sleep_opt_styles();
    lv_display_trigger_activity(NULL);
}

static void sleep_now_btn_cb(lv_event_t *e)
{
    (void)e;
    apply_screen_on(false);
}

static void power_off_btn_cb(lv_event_t *e)
{
    (void)e;
    ui_app_post_power_off(false);
    board_power_off();
}

static void refresh_alarm_label(void)
{
    if (!s_alm_lbl) return;
    board_alarm_t a = board_alarm_get();
    lv_label_set_text_fmt(s_alm_lbl, "%02u:%02u", a.hour, a.minute);
    lv_obj_set_style_text_color(s_alm_lbl, lv_color_hex(a.enabled ? TL_BRAND_TEAL : TL_INK_MUTED), 0);
}

static void alm_switch_cb(lv_event_t *e)
{
    lv_obj_t *sw = lv_event_get_target(e);
    bool on = lv_obj_has_state(sw, LV_STATE_CHECKED);
    board_alarm_t a = board_alarm_get();
    board_alarm_set(on, a.hour, a.minute);
    refresh_alarm_label();
}

static void alm_adj_cb(lv_event_t *e)
{
    intptr_t mode = (intptr_t)lv_event_get_user_data(e);
    board_alarm_t a = board_alarm_get();
    if (mode == 1) a.hour = (uint8_t)((a.hour + 1) % 24);
    else if (mode == 2) a.minute = (uint8_t)((a.minute + 1) % 60);
    else if (mode == 3) {
        board_alarm_play_test_chime();
        return;
    }
    board_alarm_set(true, a.hour, a.minute);
    if (s_alm_sw) lv_obj_add_state(s_alm_sw, LV_STATE_CHECKED);
    refresh_alarm_label();
}

static void alm_dismiss_cb(lv_event_t *e)
{
    (void)e;
    board_alarm_dismiss();
    if (s_alm_modal) lv_obj_add_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);
}

static void build_app_clock(void)
{
    /* Page 0: Big Clock & Alarm */
    lv_obj_t *t0 = s_app_tiles[APP_CLOCK][0];
    lv_obj_set_style_bg_color(t0, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(t0, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t0, 12, 0);
    lv_obj_set_style_pad_ver(t0, 10, 0);
    lv_obj_set_flex_flow(t0, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t0, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *top = lv_obj_create(t0);
    lv_obj_remove_style_all(top);
    lv_obj_set_size(top, LV_PCT(100), 20);
    lv_obj_set_flex_flow(top, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(top, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_date_lbl = lv_label_create(top);
    lv_label_set_text(s_date_lbl, "NTP / BLE Sync");
    lv_obj_set_style_text_font(s_date_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_date_lbl, lv_color_hex(TL_INK_SECONDARY), 0);

    s_bat_lbl = lv_label_create(top);
    lv_label_set_text(s_bat_lbl, "BAT --%");
    lv_obj_set_style_text_font(s_bat_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bat_lbl, lv_color_hex(TL_MINT_SOFT_TXT), 0);

    s_clock_lbl = lv_label_create(t0);
    lv_label_set_text(s_clock_lbl, "--:--");
    lv_obj_set_style_text_font(s_clock_lbl, &lv_font_montserrat_48, 0);
    lv_obj_set_style_text_color(s_clock_lbl, lv_color_hex(TL_INK_PRIMARY), 0);

    lv_obj_t *acard = make_card(t0, LV_PCT(100), 96, 16, 10, false);
    lv_obj_set_flex_flow(acard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(acard, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *arow1 = lv_obj_create(acard);
    lv_obj_remove_style_all(arow1);
    lv_obj_set_size(arow1, LV_PCT(100), 28);
    lv_obj_set_flex_flow(arow1, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(arow1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *atitle = lv_label_create(arow1);
    lv_label_set_text(atitle, "Alarm");
    lv_obj_set_style_text_font(atitle, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(atitle, lv_color_hex(TL_INK_SECONDARY), 0);

    s_alm_lbl = lv_label_create(arow1);
    lv_obj_set_style_text_font(s_alm_lbl, &lv_font_montserrat_20, 0);

    s_alm_sw = lv_switch_create(arow1);
    lv_obj_set_size(s_alm_sw, 44, 24);
    lv_obj_set_style_bg_color(s_alm_sw, lv_color_hex(TL_BRAND_MINT), LV_PART_INDICATOR | LV_STATE_CHECKED);
    if (board_alarm_get().enabled) lv_obj_add_state(s_alm_sw, LV_STATE_CHECKED);
    lv_obj_add_event_cb(s_alm_sw, alm_switch_cb, LV_EVENT_VALUE_CHANGED, NULL);
    refresh_alarm_label();

    lv_obj_t *arow2 = lv_obj_create(acard);
    lv_obj_remove_style_all(arow2);
    lv_obj_set_size(arow2, LV_PCT(100), 30);
    lv_obj_set_flex_flow(arow2, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(arow2, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    make_mini_btn(arow2, "+Hour", 62, 30, 0x475569, alm_adj_cb, (void *)1);
    make_mini_btn(arow2, "+Min",  62, 30, 0x475569, alm_adj_cb, (void *)2);
    make_mini_btn(arow2, "Ring",  60, 30, TL_BRAND_TEAL, alm_adj_cb, (void *)3);

    /* Page 1: Display Brightness, Auto Screen-Off & Power Controls */
    lv_obj_t *t1 = s_app_tiles[APP_CLOCK][1];
    lv_obj_set_style_bg_color(t1, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_set_style_bg_opa(t1, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t1, 10, 0);
    lv_obj_set_style_pad_ver(t1, 10, 0);
    lv_obj_set_flex_flow(t1, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *bcard = make_card(t1, LV_PCT(100), 76, 14, 10, false);
    lv_obj_set_flex_flow(bcard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(bcard, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *bhdr = lv_obj_create(bcard);
    lv_obj_remove_style_all(bhdr);
    lv_obj_set_size(bhdr, LV_PCT(100), 18);
    lv_obj_set_flex_flow(bhdr, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(bhdr, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *bt = lv_label_create(bhdr);
    lv_label_set_text(bt, "Screen Brightness");
    lv_obj_set_style_text_font(bt, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(bt, lv_color_hex(TL_INK_SECONDARY), 0);

    s_bright_lbl = lv_label_create(bhdr);
    lv_label_set_text(s_bright_lbl, "80%");
    lv_obj_set_style_text_font(s_bright_lbl, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(s_bright_lbl, lv_color_hex(TL_BRAND_TEAL), 0);

    lv_obj_t *slider = lv_slider_create(bcard);
    lv_obj_set_width(slider, LV_PCT(94));
    lv_slider_set_range(slider, 10, 100);
    lv_slider_set_value(slider, s_brightness, LV_ANIM_OFF);
    lv_obj_set_style_bg_color(slider, lv_color_hex(TL_BG_SUBTLE), LV_PART_MAIN);
    lv_obj_set_style_bg_color(slider, lv_color_hex(TL_BRAND_MINT), LV_PART_INDICATOR);
    lv_obj_set_style_bg_color(slider, lv_color_hex(TL_BRAND_TEAL), LV_PART_KNOB);
    lv_obj_add_event_cb(slider, slider_event_cb, LV_EVENT_ALL, NULL);

    lv_obj_t *scard = make_card(t1, LV_PCT(100), 76, 14, 10, false);
    lv_obj_set_flex_flow(scard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(scard, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    lv_obj_t *stitle = lv_label_create(scard);
    lv_label_set_text(stitle, "Auto Screen-Off");
    lv_obj_set_style_text_font(stitle, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(stitle, lv_color_hex(TL_INK_SECONDARY), 0);

    lv_obj_t *srow = lv_obj_create(scard);
    lv_obj_remove_style_all(srow);
    lv_obj_set_size(srow, LV_PCT(100), 30);
    lv_obj_set_flex_flow(srow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(srow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    static const char * const s_sleep_labels[4] = { "30s", "1m", "3m", "Never" };
    for (int i = 0; i < 4; i++) {
        s_sleep_opt_btns[i] = make_mini_btn(srow, s_sleep_labels[i], 46, 30, TL_BG_SUBTLE, sleep_opt_btn_cb, (void *)(intptr_t)i);
    }
    refresh_sleep_opt_styles();

    lv_obj_t *prow = lv_obj_create(t1);
    lv_obj_remove_style_all(prow);
    lv_obj_set_size(prow, LV_PCT(100), 36);
    lv_obj_set_flex_flow(prow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(prow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    make_mini_btn(prow, LV_SYMBOL_EYE_CLOSE " Sleep", 106, 36, TL_BRAND_TEAL, sleep_now_btn_cb, NULL);
    make_mini_btn(prow, LV_SYMBOL_POWER " Power Off", 106, 36, TL_ROSE_SOLID, power_off_btn_cb, NULL);
}

/* ---------- App 3: Companion (Page 0: Live Interactive Face, Page 1: Moods & Stats) ---------- */

static void refresh_mood_btn_styles(void)
{
    for (int i = 0; i < 4; i++) {
        if (!s_mood_btns[i]) continue;
        bool active = (s_bot_mood == i);
        lv_obj_set_style_bg_color(s_mood_btns[i], lv_color_hex(active ? TL_BRAND_MINT : 0x1E293B), 0);
    }
}

static void bot_face_tap_cb(lv_event_t *e)
{
    (void)e;
    s_bot_tap_blink = 3;
}

static void mood_btn_cb(lv_event_t *e)
{
    int idx = (int)(intptr_t)lv_event_get_user_data(e);
    if (idx < 0 || idx >= 4) return;
    s_bot_mood = idx;
    refresh_mood_btn_styles();
}

static void build_app_bot(void)
{
    /* Page 0: Interactive Live Companion Face */
    lv_obj_t *t0 = s_app_tiles[APP_BOT][0];
    lv_obj_set_style_bg_color(t0, lv_color_hex(TL_DARK_BG), 0);
    lv_obj_set_style_bg_opa(t0, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(t0, 14, 0);
    lv_obj_set_flex_flow(t0, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t0, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *face = lv_obj_create(t0);
    lv_obj_remove_style_all(face);
    lv_obj_set_size(face, 196, 108);
    lv_obj_set_flex_flow(face, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(face, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_add_flag(face, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_event_cb(face, bot_face_tap_cb, LV_EVENT_CLICKED, NULL);

    s_eye_l = lv_obj_create(face);
    lv_obj_remove_style_all(s_eye_l);
    lv_obj_set_size(s_eye_l, 54, 72);
    lv_obj_set_style_radius(s_eye_l, 24, 0);
    lv_obj_set_style_bg_opa(s_eye_l, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_eye_l, lv_color_hex(0x1FD49B), 0);
    lv_obj_remove_flag(s_eye_l, LV_OBJ_FLAG_CLICKABLE);

    s_eye_r = lv_obj_create(face);
    lv_obj_remove_style_all(s_eye_r);
    lv_obj_set_size(s_eye_r, 54, 72);
    lv_obj_set_style_radius(s_eye_r, 24, 0);
    lv_obj_set_style_bg_opa(s_eye_r, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_eye_r, lv_color_hex(0x14A8F0), 0);
    lv_obj_remove_flag(s_eye_r, LV_OBJ_FLAG_CLICKABLE);

    s_bot_sub = lv_label_create(t0);
    lv_label_set_text(s_bot_sub, "Hardware HID Node");
    lv_obj_set_style_text_align(s_bot_sub, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(s_bot_sub, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bot_sub, lv_color_hex(0x94A3B8), 0);

    /* Page 1: Mood Palette & Telemetry */
    lv_obj_t *t1 = s_app_tiles[APP_BOT][1];
    lv_obj_set_style_bg_color(t1, lv_color_hex(TL_DARK_BG), 0);
    lv_obj_set_style_bg_opa(t1, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(t1, 12, 0);
    lv_obj_set_style_pad_ver(t1, 12, 0);
    lv_obj_set_flex_flow(t1, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(t1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *mcard = make_card(t1, LV_PCT(100), 112, 16, 10, true);
    lv_obj_set_flex_flow(mcard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(mcard, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    lv_obj_t *mt = lv_label_create(mcard);
    lv_label_set_text(mt, "Eye Theme");
    lv_obj_set_style_text_font(mt, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(mt, lv_color_hex(0x94A3B8), 0);

    lv_obj_t *mr1 = lv_obj_create(mcard);
    lv_obj_remove_style_all(mr1);
    lv_obj_set_size(mr1, LV_PCT(100), 32);
    lv_obj_set_flex_flow(mr1, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(mr1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    s_mood_btns[0] = make_mini_btn(mr1, "Auto", 92, 32, TL_BRAND_MINT, mood_btn_cb, (void *)0);
    s_mood_btns[1] = make_mini_btn(mr1, "Mint", 92, 32, 0x1E293B, mood_btn_cb, (void *)1);

    lv_obj_t *mr2 = lv_obj_create(mcard);
    lv_obj_remove_style_all(mr2);
    lv_obj_set_size(mr2, LV_PCT(100), 32);
    lv_obj_set_flex_flow(mr2, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(mr2, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    s_mood_btns[2] = make_mini_btn(mr2, "Ocean", 92, 32, 0x1E293B, mood_btn_cb, (void *)2);
    s_mood_btns[3] = make_mini_btn(mr2, "Sunset", 92, 32, 0x1E293B, mood_btn_cb, (void *)3);

    lv_obj_t *scard = make_card(t1, LV_PCT(100), 96, 16, 10, true);
    lv_obj_set_flex_flow(scard, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(scard, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);

    s_bot_stats_lbl = lv_label_create(scard);
    lv_label_set_text(s_bot_stats_lbl, "TouchLink Node Stats");
    lv_obj_set_width(s_bot_stats_lbl, LV_PCT(100));
    lv_obj_set_style_text_font(s_bot_stats_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bot_stats_lbl, lv_color_hex(0xCBD5E1), 0);
}

/* ---------- Periodic UI Refresh Timer (Only updates ACTIVE view!) ---------- */

static void ui_refresh_timer_cb(lv_timer_t *timer)
{
    (void)timer;
    static uint32_t tick_100ms = 0;
    tick_100ms++;

    bool ble_dirty = false;
    bool log_dirty = false;
    ble_agent_state_t st = s_cur_ble_state;
    char peer_copy[20] = {0};
    char log_copy[64] = {0};
    uint32_t cmd_cnt = 0;
    int64_t last_cmd_us = 0;

    portENTER_CRITICAL(&s_ui_mux);
    if (s_ble_dirty) {
        st = s_pending_ble_state;
        s_cur_ble_state = st;
        memcpy(s_cur_peer, s_pending_peer, sizeof(s_cur_peer));
        s_ble_dirty = false;
        ble_dirty = true;
    }
    memcpy(peer_copy, s_cur_peer, sizeof(peer_copy));
    if (s_log_dirty) {
        memcpy(s_cur_log, s_pending_log, sizeof(s_cur_log));
        s_log_dirty = false;
        log_dirty = true;
    }
    memcpy(log_copy, s_cur_log, sizeof(log_copy));
    cmd_cnt = s_cmd_counter;
    last_cmd_us = s_last_cmd_us;
    portEXIT_CRITICAL(&s_ui_mux);

    /* 1. Power key & Auto Screen-Off (always highest priority) */
    if (s_req_power_off) {
        s_req_power_off = false;
        s_req_screen_toggle = false;
        if (s_off_modal) {
            lv_obj_remove_flag(s_off_modal, LV_OBJ_FLAG_HIDDEN);
            lv_obj_move_foreground(s_off_modal);
        }
        if (s_screen_on) lv_refr_now(NULL);
        else apply_screen_on(true);
        if (s_indev) lv_indev_enable(s_indev, false);
    }
    if (s_req_power_off_failed) {
        s_req_power_off_failed = false;
        if (s_off_modal) lv_obj_add_flag(s_off_modal, LV_OBJ_FLAG_HIDDEN);
        if (s_indev && s_screen_on) lv_indev_enable(s_indev, true);
        snprintf(log_copy, sizeof(log_copy), "Power off failed");
        log_dirty = true;
    }
    if (s_req_screen_toggle) {
        s_req_screen_toggle = false;
        apply_screen_on(!s_screen_on);
    }

    if (s_screen_on && s_auto_off_sec > 0 &&
        (!s_off_modal || lv_obj_has_flag(s_off_modal, LV_OBJ_FLAG_HIDDEN))) {
        uint32_t idle_ms = lv_display_get_inactive_time(NULL);
        if (idle_ms >= (uint32_t)s_auto_off_sec * 1000U && !board_alarm_get().ringing) {
            ESP_LOGI(TAG, "Auto screen-off after %us inactivity", (unsigned)s_auto_off_sec);
            apply_screen_on(false);
        }
    }

    if (!s_screen_on) {
        if (tick_100ms % 5 == 0 && board_alarm_get().ringing) {
            apply_screen_on(true);
        } else {
            return;
        }
    }

    /* Never trigger periodic dirty invalidations mid-swipe inside active app */
    lv_obj_t *act_tv = get_active_tv();
    if (act_tv && lv_obj_is_scrolling(act_tv)) {
        return;
    }

    int64_t now_us = esp_timer_get_time();
    bool active_exec = (last_cmd_us > 0) && ((now_us - last_cmd_us) < 2500000LL);

    /* Fast 100ms animations ONLY for active view */
    if (s_active_app == APP_STATUS && s_status_arc && active_exec) {
        lv_arc_set_rotation(s_status_arc, (uint16_t)((tick_100ms * 24) % 360));
    }
    if (s_active_app == APP_BOT && s_eye_l && s_eye_r &&
        lv_tileview_get_tile_active(s_app_tvs[APP_BOT]) == s_app_tiles[APP_BOT][0]) {
        if (s_bot_tap_blink > 0) {
            s_bot_tap_blink--;
            lv_obj_set_height(s_eye_l, s_bot_tap_blink > 0 ? 10 : 72);
            lv_obj_set_height(s_eye_r, s_bot_tap_blink > 0 ? 10 : 72);
        } else {
            uint32_t phase = tick_100ms % 34;
            if (phase == 31) {
                lv_obj_set_height(s_eye_l, 10);
                lv_obj_set_height(s_eye_r, 10);
            } else if (phase == 33) {
                lv_obj_set_height(s_eye_l, 72);
                lv_obj_set_height(s_eye_r, 72);
            }
        }
    }

    if (log_dirty) {
        if (s_active_app == APP_HOME) set_label_if_diff(s_home_log_lbl, log_copy);
        else if (s_active_app == APP_STATUS) set_label_if_diff(s_log_lbl, log_copy);
    }

    /* 500ms telemetry refresh (scoped ONLY to active view + alarm overlay) */
    if (!ble_dirty && (tick_100ms % 5 != 0)) {
        return;
    }

    board_alarm_t alm = board_alarm_get();
    if (s_alm_modal) {
        if (alm.ringing) {
            lv_obj_remove_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);
            lv_obj_move_foreground(s_alm_modal);
            set_label_fmt_if_diff(s_alm_modal_time, "%02u:%02u", alm.hour, alm.minute);
        } else {
            lv_obj_add_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);
        }
    }

    wifi_mgr_status_t ws = wifi_mgr_get_status();
    ws_direct_mode_t dm = ws_direct_get_mode();
    struct tm now_tm = {0};
    bool rtc_ok = board_rtc_get_time(&now_tm);
    board_battery_t bat = board_get_battery();

    /* --- View 1: Home Desktop Launcher --- */
    if (s_active_app == APP_HOME) {
        if (rtc_ok) {
            set_label_fmt_if_diff(s_home_time_lbl, "%02d:%02d", now_tm.tm_hour, now_tm.tm_min);
        } else {
            int64_t sec = now_us / 1000000LL;
            set_label_fmt_if_diff(s_home_time_lbl, "%02d:%02d", (int)((sec / 60) % 60), (int)(sec % 60));
        }

        static int s_prev_hbat = -1;
        int bc = (bat.percent >= 0) ? (bat.charging ? 1 : (bat.percent <= 20 ? 2 : 3)) : 0;
        if (bc != s_prev_hbat) {
            s_prev_hbat = bc;
            uint32_t bg = (bc == 1) ? TL_CYAN_SOFT_BG : (bc == 2 ? TL_ROSE_SOFT_BG : TL_MINT_SOFT_BG);
            uint32_t fg = (bc == 1) ? TL_CYAN_SOFT_TXT : (bc == 2 ? TL_ROSE_SOFT_TXT : TL_MINT_SOFT_TXT);
            if (s_home_bat_pill) lv_obj_set_style_bg_color(s_home_bat_pill, lv_color_hex(bg), 0);
            if (s_home_bat_lbl) lv_obj_set_style_text_color(s_home_bat_lbl, lv_color_hex(fg), 0);
        }
        if (bat.percent >= 0) set_label_fmt_if_diff(s_home_bat_lbl, "%s%d%%", bat.charging ? "+" : "", bat.percent);
        else set_label_if_diff(s_home_bat_lbl, bat.vbus_good ? "USB" : "--%");

        if (active_exec) set_label_if_diff(s_home_sub_status, "Executing");
        else if (st == BLE_AGENT_STATE_HID_READY) set_label_if_diff(s_home_sub_status, "HID Ready");
        else if (dm == WS_DIRECT_REGISTERED) set_label_if_diff(s_home_sub_status, "Direct SRV");
        else if (st == BLE_AGENT_STATE_CONNECTED) set_label_if_diff(s_home_sub_status, "BLE Linked");
        else set_label_if_diff(s_home_sub_status, "Pairing...");

        if (ws.state == WIFI_MGR_CONNECTED) set_label_if_diff(s_home_sub_wifi, ws.ssid);
        else if (ws.state == WIFI_MGR_CONNECTING) set_label_if_diff(s_home_sub_wifi, "Joining...");
        else if (ws.scanning) set_label_if_diff(s_home_sub_wifi, "Scanning");
        else set_label_if_diff(s_home_sub_wifi, "Offline");

        if (alm.enabled) set_label_fmt_if_diff(s_home_sub_clock, "Alm %02u:%02u", alm.hour, alm.minute);
        else if (rtc_ok) set_label_fmt_if_diff(s_home_sub_clock, "%02d:%02d", now_tm.tm_hour, now_tm.tm_min);
        else set_label_if_diff(s_home_sub_clock, "Settings");

        if (active_exec) set_label_if_diff(s_home_sub_bot, "Active");
        else if (st == BLE_AGENT_STATE_HID_READY || dm == WS_DIRECT_REGISTERED) set_label_if_diff(s_home_sub_bot, "Online");
        else set_label_if_diff(s_home_sub_bot, "Standby");

        set_label_if_diff(s_home_log_lbl, log_copy);
        return;
    }

    /* --- View 2: App 0 (TouchLink Status) --- */
    if (s_active_app == APP_STATUS) {
        static int s_prev_hero = -1;
        static int s_prev_mode = -1;
        static int s_prev_ble = -1;
        static int s_prev_wc = -1;

        int hs = active_exec ? 99 :
                 (st == BLE_AGENT_STATE_HID_READY) ? 1 :
                 (st == BLE_AGENT_STATE_CONNECTED) ? 2 :
                 (dm == WS_DIRECT_REGISTERED) ? 3 : 4;
        if (hs != s_prev_hero && s_status_arc && s_arc_badge_lbl && s_hero_title_lbl) {
            s_prev_hero = hs;
            if (hs == 99) {
                lv_arc_set_value(s_status_arc, 65);
                lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_BRAND_CYAN), LV_PART_INDICATOR);
                lv_label_set_text(s_arc_badge_lbl, "RUN");
                lv_obj_set_style_text_color(s_arc_badge_lbl, lv_color_hex(TL_CYAN_SOFT_TXT), 0);
                lv_label_set_text(s_hero_title_lbl, "Executing");
            } else {
                lv_arc_set_rotation(s_status_arc, 270);
                if (hs == 1) {
                    lv_arc_set_value(s_status_arc, 100);
                    lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_BRAND_MINT), LV_PART_INDICATOR);
                    lv_label_set_text(s_arc_badge_lbl, "HID");
                    lv_obj_set_style_text_color(s_arc_badge_lbl, lv_color_hex(TL_MINT_SOFT_TXT), 0);
                    lv_label_set_text(s_hero_title_lbl, "HID Ready");
                } else if (hs == 2) {
                    lv_arc_set_value(s_status_arc, 80);
                    lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_BRAND_CYAN), LV_PART_INDICATOR);
                    lv_label_set_text(s_arc_badge_lbl, "BLE");
                    lv_obj_set_style_text_color(s_arc_badge_lbl, lv_color_hex(TL_CYAN_SOFT_TXT), 0);
                    lv_label_set_text(s_hero_title_lbl, "BLE Linked");
                } else if (hs == 3) {
                    lv_arc_set_value(s_status_arc, 100);
                    lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_BRAND_TEAL), LV_PART_INDICATOR);
                    lv_label_set_text(s_arc_badge_lbl, "SRV");
                    lv_obj_set_style_text_color(s_arc_badge_lbl, lv_color_hex(TL_BRAND_TEAL), 0);
                    lv_label_set_text(s_hero_title_lbl, "Direct SRV");
                } else {
                    lv_arc_set_value(s_status_arc, 40);
                    lv_obj_set_style_arc_color(s_status_arc, lv_color_hex(TL_AMBER_SOLID), LV_PART_INDICATOR);
                    lv_label_set_text(s_arc_badge_lbl, "ADV");
                    lv_obj_set_style_text_color(s_arc_badge_lbl, lv_color_hex(TL_AMBER_SOFT_TXT), 0);
                    lv_label_set_text(s_hero_title_lbl, "Pairing BLE");
                }
            }
        }

        int ms = (dm == WS_DIRECT_YIELDED_APP) ? 1 :
                 (dm == WS_DIRECT_REGISTERED) ? 2 :
                 (ws.state == WIFI_MGR_CONNECTED) ? 3 : 4;
        if (ms != s_prev_mode && s_hero_mode_pill && s_hero_mode_lbl) {
            s_prev_mode = ms;
            if (ms == 1) {
                lv_obj_set_style_bg_color(s_hero_mode_pill, lv_color_hex(TL_MINT_SOFT_BG), 0);
                lv_obj_set_style_text_color(s_hero_mode_lbl, lv_color_hex(TL_MINT_SOFT_TXT), 0);
                lv_label_set_text(s_hero_mode_lbl, "App Bridge");
            } else if (ms == 2) {
                lv_obj_set_style_bg_color(s_hero_mode_pill, lv_color_hex(TL_CYAN_SOFT_BG), 0);
                lv_obj_set_style_text_color(s_hero_mode_lbl, lv_color_hex(TL_CYAN_SOFT_TXT), 0);
                lv_label_set_text(s_hero_mode_lbl, "Direct Server");
            } else if (ms == 3) {
                lv_obj_set_style_bg_color(s_hero_mode_pill, lv_color_hex(TL_CYAN_SOFT_BG), 0);
                lv_obj_set_style_text_color(s_hero_mode_lbl, lv_color_hex(TL_CYAN_SOFT_TXT), 0);
                lv_label_set_text(s_hero_mode_lbl, "Wi-Fi Ready");
            } else {
                lv_obj_set_style_bg_color(s_hero_mode_pill, lv_color_hex(TL_AMBER_SOFT_BG), 0);
                lv_obj_set_style_text_color(s_hero_mode_lbl, lv_color_hex(TL_AMBER_SOFT_TXT), 0);
                lv_label_set_text(s_hero_mode_lbl, "BLE Standby");
            }
        }

        if (peer_copy[0] != '\0') set_label_fmt_if_diff(s_hero_peer_lbl, "Host: %s", peer_copy);
        else if (ws.state == WIFI_MGR_CONNECTED && ws.ip[0]) set_label_fmt_if_diff(s_hero_peer_lbl, "IP: %s", ws.ip);
        else set_label_if_diff(s_hero_peer_lbl, "Pair: TouchLink");

        int bs = (st == BLE_AGENT_STATE_HID_READY) ? 1 : (st == BLE_AGENT_STATE_CONNECTED ? 2 : 3);
        if (bs != s_prev_ble && s_ble_val_lbl) {
            s_prev_ble = bs;
            lv_label_set_text(s_ble_val_lbl, bs == 1 ? "BLE: HID OK" : (bs == 2 ? "BLE: LINK" : "BLE: ADV"));
            lv_obj_set_style_text_color(s_ble_val_lbl, lv_color_hex(bs == 1 ? TL_MINT_SOFT_TXT : (bs == 2 ? TL_CYAN_SOFT_TXT : TL_AMBER_SOFT_TXT)), 0);
        }

        int wc = (ws.state == WIFI_MGR_CONNECTED) ? 1 : (ws.state == WIFI_MGR_CONNECTING ? 2 : 3);
        if (wc != s_prev_wc && s_wifi_val_lbl) {
            s_prev_wc = wc;
            lv_obj_set_style_text_color(s_wifi_val_lbl, lv_color_hex(wc == 1 ? TL_CYAN_SOFT_TXT : (wc == 2 ? TL_AMBER_SOFT_TXT : TL_INK_MUTED)), 0);
        }
        if (wc == 1) set_label_fmt_if_diff(s_wifi_val_lbl, "WiFi: %ddB", (int)ws.rssi);
        else set_label_if_diff(s_wifi_val_lbl, wc == 2 ? "WiFi: ..." : "WiFi: OFF");

        set_label_fmt_if_diff(s_cmd_val_lbl, "CMD: %" PRIu32, cmd_cnt);
        uint32_t up_min = (uint32_t)(now_us / 60000000LL);
        set_label_fmt_if_diff(s_up_val_lbl, "UP: %02" PRIu32 ":%02" PRIu32, (up_min / 60) % 100, up_min % 60);
        set_label_if_diff(s_log_lbl, log_copy);

        if (lv_tileview_get_tile_active(s_app_tvs[APP_STATUS]) == s_app_tiles[APP_STATUS][1]) {
            char mac[24] = "";
            ble_agent_get_mac_str(mac, sizeof(mac));
            touchlink_server_cfg_t scfg = wifi_mgr_get_server_cfg();
            const esp_app_desc_t *app = esp_app_get_description();
            size_t dma_kb = heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA) / 1024;
            set_label_fmt_if_diff(s_devinfo_lbl, "ID: %s\nMAC: %s\nFW: %s  DMA: %uKB",
                                  scfg.device_id, mac, app ? app->version : "0.5", (unsigned)dma_kb);
        }
        return;
    }

    /* --- View 3: App 1 (Wi-Fi & QR/Server) --- */
    if (s_active_app == APP_WIFI) {
        static int s_prev_wsc = -1;
        int wsc = (ws.state == WIFI_MGR_CONNECTED) ? 1 :
                  (ws.state == WIFI_MGR_CONNECTING) ? 2 :
                  (ws.scanning) ? 3 :
                  (ws.auth_failed) ? 4 : 5;
        if (wsc != s_prev_wsc && s_wifi_status_lbl) {
            s_prev_wsc = wsc;
            uint32_t col = (wsc == 1) ? TL_MINT_SOFT_TXT :
                           (wsc == 2) ? TL_AMBER_SOFT_TXT :
                           (wsc == 3) ? TL_CYAN_SOFT_TXT :
                           (wsc == 4) ? TL_ROSE_SOFT_TXT : TL_INK_MUTED;
            lv_obj_set_style_text_color(s_wifi_status_lbl, lv_color_hex(col), 0);
        }
        if (wsc == 1) set_label_if_diff(s_wifi_status_lbl, ws.ntp_synced ? "Online+NTP" : "Online");
        else if (wsc == 2) set_label_if_diff(s_wifi_status_lbl, "Joining");
        else if (wsc == 3) set_label_if_diff(s_wifi_status_lbl, "Scanning");
        else if (wsc == 4) set_label_if_diff(s_wifi_status_lbl, "Auth Fail");
        else set_label_if_diff(s_wifi_status_lbl, "Offline");

        if (ws.state == WIFI_MGR_CONNECTED) {
            set_label_fmt_if_diff(s_wifi_ip_lbl, "%s (%s)", ws.ssid, ws.ip);
        } else if (ws.state == WIFI_MGR_CONNECTING && ws.ssid[0]) {
            set_label_fmt_if_diff(s_wifi_ip_lbl, "Joining: %s", ws.ssid);
        } else if (ws.auth_failed && ws.last_fail_ssid[0]) {
            set_label_fmt_if_diff(s_wifi_ip_lbl, "Wrong pass: %s", ws.last_fail_ssid);
        } else if (ws.saved_count > 0) {
            set_label_fmt_if_diff(s_wifi_ip_lbl, "Saved: %u Wi-Fi", (unsigned)ws.saved_count);
        } else {
            set_label_if_diff(s_wifi_ip_lbl, "No Wi-Fi configured");
        }

        touchlink_server_cfg_t scfg = wifi_mgr_get_server_cfg();
        const char *host = strstr(scfg.ws_url, "://");
        host = host ? host + 3 : scfg.ws_url;
        if (dm == WS_DIRECT_YIELDED_APP) set_label_if_diff(s_srv_status_lbl, "Mode: App Bridge");
        else if (dm == WS_DIRECT_REGISTERED) set_label_fmt_if_diff(s_srv_status_lbl, "Direct SRV OK: %.22s", host);
        else if (dm == WS_DIRECT_CONNECTING) set_label_fmt_if_diff(s_srv_status_lbl, "Connecting: %.22s", host);
        else set_label_fmt_if_diff(s_srv_status_lbl, "SRV: %.26s", host);

        set_label_if_diff(s_scan_btn_lbl, ws.scanning ? "..." : LV_SYMBOL_REFRESH " Scan");
        refresh_auto_btn_style(ws.auto_connect);
        rebuild_ap_list_ui(&ws);

        /* Page 1: QR & Server URL */
        set_label_fmt_if_diff(s_qr_srv_lbl, "SRV:\n%.28s", host);
        if (ws.state == WIFI_MGR_CONNECTED) {
            set_label_fmt_if_diff(s_qr_status_lbl, LV_SYMBOL_OK " %s (%s)", ws.ssid, ws.ip);
        } else if (st == BLE_AGENT_STATE_CONNECTED || st == BLE_AGENT_STATE_HID_READY) {
            set_label_if_diff(s_qr_status_lbl, "BLE Connected · Send Wi-Fi on Phone");
        } else {
            set_label_if_diff(s_qr_status_lbl, "Scan QR in App for Phone Wi-Fi");
        }
        return;
    }

    /* --- View 4: App 2 (Clock & Display/Power) --- */
    if (s_active_app == APP_CLOCK) {
        if (rtc_ok) {
            set_label_fmt_if_diff(s_clock_lbl, "%02d:%02d", now_tm.tm_hour, now_tm.tm_min);
            set_label_fmt_if_diff(s_date_lbl, "%04d-%02d-%02d :%02d",
                                  now_tm.tm_year + 1900, now_tm.tm_mon + 1, now_tm.tm_mday, now_tm.tm_sec);
        } else {
            int64_t sec = now_us / 1000000LL;
            set_label_fmt_if_diff(s_clock_lbl, "%02d:%02d", (int)((sec / 60) % 60), (int)(sec % 60));
        }

        static int s_prev_cbat = -1;
        int bc = (bat.percent >= 0) ? (bat.charging ? 1 : (bat.percent <= 20 ? 2 : 3)) : 0;
        if (bc != s_prev_cbat && s_bat_lbl) {
            s_prev_cbat = bc;
            uint32_t fg = (bc == 1) ? TL_CYAN_SOFT_TXT : (bc == 2 ? TL_ROSE_SOFT_TXT : TL_MINT_SOFT_TXT);
            lv_obj_set_style_text_color(s_bat_lbl, lv_color_hex(fg), 0);
        }
        if (bat.percent >= 0) set_label_fmt_if_diff(s_bat_lbl, "%s%d%%", bat.charging ? "CHG " : "BAT ", bat.percent);
        else set_label_if_diff(s_bat_lbl, bat.vbus_good ? "USB" : "BAT --");
        return;
    }

    /* --- View 5: App 3 (Companion Face & Moods) --- */
    if (s_active_app == APP_BOT) {
        static int s_prev_eye = -1;
        int es = (s_bot_mood > 0) ? (10 + s_bot_mood) :
                 (active_exec ? 1 : (st == BLE_AGENT_STATE_HID_READY || dm == WS_DIRECT_REGISTERED ? 2 : 3));
        if (es != s_prev_eye && s_eye_l && s_eye_r) {
            s_prev_eye = es;
            uint32_t c_l = 0x1FD49B, c_r = 0x14A8F0;
            if (es == 1 || es == 12) { c_l = 0x14A8F0; c_r = 0x38BDF8; }
            else if (es == 3 || es == 13) { c_l = 0xF59E0B; c_r = 0xFB7185; }
            else if (es == 11) { c_l = 0x10B981; c_r = 0x34D399; }
            lv_obj_set_style_bg_color(s_eye_l, lv_color_hex(c_l), 0);
            lv_obj_set_style_bg_color(s_eye_r, lv_color_hex(c_r), 0);
        }

        if (active_exec) {
            set_label_fmt_if_diff(s_bot_sub, "Executing (%" PRIu32 " cmds)", cmd_cnt);
        } else if (st == BLE_AGENT_STATE_HID_READY) {
            set_label_fmt_if_diff(s_bot_sub, "HID Ready · %" PRIu32 " cmds\n%s",
                                  cmd_cnt, ws.state == WIFI_MGR_CONNECTED ? ws.ip : "App Bridge");
        } else if (dm == WS_DIRECT_REGISTERED) {
            set_label_fmt_if_diff(s_bot_sub, "Direct Server Online\n%s", ws.ip);
        } else if (ws.state == WIFI_MGR_CONNECTED) {
            set_label_fmt_if_diff(s_bot_sub, "Wi-Fi Ready · Tap eyes!\n%s", ws.ip);
        } else {
            set_label_if_diff(s_bot_sub, "Waiting for Bluetooth\nTap eyes to blink");
        }

        if (lv_tileview_get_tile_active(s_app_tvs[APP_BOT]) == s_app_tiles[APP_BOT][1]) {
            uint32_t up_min = (uint32_t)(now_us / 60000000LL);
            set_label_fmt_if_diff(s_bot_stats_lbl, "Uptime: %02" PRIu32 "h %02" PRIu32 "m\nCommands: %" PRIu32 "\nWi-Fi: %s\nServer: %s",
                                  (up_min / 60) % 100, up_min % 60, cmd_cnt,
                                  ws.state == WIFI_MGR_CONNECTED ? ws.ssid : "Offline",
                                  dm == WS_DIRECT_REGISTERED ? "Online" : (dm == WS_DIRECT_YIELDED_APP ? "App Bridge" : "Standby"));
        }
    }
}

/* ---------- Entry Point ---------- */

void ui_app_create(lv_indev_t *indev)
{
    s_indev = indev;
    if (s_indev) {
        lv_indev_set_scroll_limit(s_indev, 6);
        lv_indev_set_scroll_throw(s_indev, 18);
    }
    auto_off_load_nvs();

    lv_obj_t *scr = lv_screen_active();
    lv_obj_set_style_bg_color(scr, lv_color_hex(TL_BG_CANVAS), 0);
    lv_obj_remove_flag(scr, LV_OBJ_FLAG_SCROLLABLE);

    /* 1. Build Home Desktop Launcher (initial visible screen) */
    build_home_launcher(scr);

    /* 2. Build 4 Independent Multi-Page App Shells (initially hidden) */
    create_app_shell(scr, APP_STATUS, "TouchLink", false);
    create_app_shell(scr, APP_WIFI,   "Wi-Fi",     false);
    create_app_shell(scr, APP_CLOCK,  "Clock",     false);
    create_app_shell(scr, APP_BOT,    "Companion", true);

    build_app_status();
    build_app_wifi();
    build_app_clock();
    build_app_bot();

    /* 3. Global Overlays (Keyboard, Wi-Fi Modals, Alarm, Power-Off) */
    build_kb_modal(scr);
    build_wifi_act_modal(scr);
    build_forget_modal(scr);

    s_alm_modal = lv_obj_create(scr);
    lv_obj_set_size(s_alm_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_alm_modal, lv_color_hex(0xFFFBEB), 0);
    lv_obj_set_style_bg_opa(s_alm_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_alm_modal, 0, 0);
    lv_obj_set_style_radius(s_alm_modal, 0, 0);
    lv_obj_set_flex_flow(s_alm_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_alm_modal, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_add_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);

    lv_obj_t *mtitle = lv_label_create(s_alm_modal);
    lv_label_set_text(mtitle, "ALARM!");
    lv_obj_set_style_text_font(mtitle, &lv_font_montserrat_24, 0);
    lv_obj_set_style_text_color(mtitle, lv_color_hex(TL_AMBER_SOFT_TXT), 0);

    s_alm_modal_time = lv_label_create(s_alm_modal);
    lv_label_set_text(s_alm_modal_time, "07:30");
    lv_obj_set_style_text_font(s_alm_modal_time, &lv_font_montserrat_48, 0);
    lv_obj_set_style_text_color(s_alm_modal_time, lv_color_hex(TL_INK_PRIMARY), 0);

    lv_obj_t *mbtn = lv_button_create(s_alm_modal);
    lv_obj_set_size(mbtn, 180, 56);
    lv_obj_set_style_radius(mbtn, 16, 0);
    lv_obj_set_style_bg_color(mbtn, lv_color_hex(TL_ROSE_SOLID), 0);
    lv_obj_add_event_cb(mbtn, alm_dismiss_cb, LV_EVENT_PRESSED, NULL);
    lv_obj_t *mlbl = lv_label_create(mbtn);
    lv_label_set_text(mlbl, "DISMISS");
    lv_obj_set_style_text_font(mlbl, &lv_font_montserrat_20, 0);
    lv_obj_set_style_text_color(mlbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(mlbl);

    s_off_modal = lv_obj_create(scr);
    lv_obj_set_size(s_off_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_off_modal, lv_color_hex(TL_DARK_BG), 0);
    lv_obj_set_style_bg_opa(s_off_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_off_modal, 0, 0);
    lv_obj_set_style_radius(s_off_modal, 0, 0);
    lv_obj_set_flex_flow(s_off_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_off_modal, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_set_style_pad_row(s_off_modal, 10, 0);
    lv_obj_remove_flag(s_off_modal, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(s_off_modal, LV_OBJ_FLAG_HIDDEN);

    lv_obj_t *otitle = lv_label_create(s_off_modal);
    lv_label_set_text(otitle, LV_SYMBOL_POWER "  Powering off");
    lv_obj_set_style_text_font(otitle, &lv_font_montserrat_24, 0);
    lv_obj_set_style_text_color(otitle, lv_color_hex(0xF8FAFC), 0);

    lv_obj_t *osub = lv_label_create(s_off_modal);
    lv_label_set_text(osub, "Release the power key");
    lv_obj_set_style_text_font(osub, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(osub, lv_color_hex(0x94A3B8), 0);

    lv_timer_create(ui_refresh_timer_cb, 100, NULL);
}
