#include "ui_app.h"
#include "board_hw.h"
#include "cmd_engine.h"
#include "wifi_mgr.h"
#include "ws_direct.h"

#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "esp_heap_caps.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/portmacro.h"
#include "lvgl.h"

/* Thread-safe mailbox between BLE/cmd tasks and LVGL timer */
static portMUX_TYPE s_ui_mux = portMUX_INITIALIZER_UNLOCKED;
static ble_agent_state_t s_pending_ble_state = BLE_AGENT_STATE_INIT;
static char s_pending_peer[20] = "";
static char s_pending_log[64] = "Pair Bluetooth: TouchLink";
static bool s_ble_dirty = true;
static bool s_log_dirty = true;

/* Screen power state (owned by LVGL task; requests posted from other tasks) */
static volatile bool s_req_screen_toggle = false;
static volatile bool s_req_power_off = false;
static volatile bool s_req_power_off_failed = false;
static volatile bool s_screen_on = true;
static int s_brightness = 80;
static lv_obj_t *s_off_modal = NULL;

/* LVGL widget handles */
static lv_obj_t *s_tileview = NULL;
static lv_obj_t *s_badge_pill = NULL;
static lv_obj_t *s_badge_lbl = NULL;
static lv_obj_t *s_net_pill = NULL;
static lv_obj_t *s_net_lbl = NULL;
static lv_obj_t *s_log_lbl = NULL;

/* Wi-Fi & Server settings widgets (Tile 1) */
static lv_obj_t *s_wifi_status_lbl = NULL;
static lv_obj_t *s_wifi_ip_lbl = NULL;
static lv_obj_t *s_srv_status_lbl = NULL;
static lv_obj_t *s_ap_list = NULL;
static lv_obj_t *s_scan_btn_lbl = NULL;
static uint32_t s_last_scan_seq = 0;

/* Keyboard modal (shared for Wi-Fi password & Server URL) */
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

/* Clock / Alarm / Bot widgets */
static lv_obj_t *s_clock_lbl = NULL;
static lv_obj_t *s_date_lbl = NULL;
static lv_obj_t *s_bat_lbl = NULL;
static lv_obj_t *s_alm_lbl = NULL;
static lv_obj_t *s_alm_sw = NULL;
static lv_obj_t *s_alm_modal = NULL;
static lv_obj_t *s_alm_modal_time = NULL;
static lv_obj_t *s_bright_lbl = NULL;
static lv_obj_t *s_eye_l = NULL;
static lv_obj_t *s_eye_r = NULL;
static lv_obj_t *s_bot_sub = NULL;

/* Touchpad tracking state */
static lv_obj_t *s_pad = NULL;
static bool s_pad_active = false;
static lv_point_t s_pad_last = {0, 0};
static int32_t s_pad_travel = 0;
static int64_t s_pad_press_us = 0;
static int64_t s_pad_last_send_us = 0;
static int32_t s_pad_acc_dx = 0;
static int32_t s_pad_acc_dy = 0;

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

/* Must run in LVGL context. Screen off = backlight off + touch ignored (no ghost taps). */
static void apply_screen_on(bool on)
{
    if (on == s_screen_on) return;
    lv_indev_t *indev = bsp_display_get_input_dev();

    if (on) {
        if (indev) {
            lv_indev_reset(indev, NULL);
            lv_indev_enable(indev, true);
        }
        lv_obj_invalidate(lv_screen_active());
        lv_refr_now(NULL);
        bsp_display_brightness_set(s_brightness);
    } else {
        bsp_display_brightness_set(0);
        if (indev) {
            lv_indev_reset(indev, NULL);
            lv_indev_enable(indev, false);
        }
        /* Abort any half-finished touchpad drag / slider grab */
        s_pad_active = false;
        if (s_tileview) lv_obj_add_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
    }
    s_screen_on = on;
}

/* ---------- Helper: Page indicator dots (4 pages) ---------- */

static void add_page_dots(lv_obj_t *parent, int active_idx)
{
    lv_obj_t *row = lv_obj_create(parent);
    lv_obj_remove_style_all(row);
    lv_obj_set_size(row, LV_SIZE_CONTENT, 10);
    lv_obj_set_flex_flow(row, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(row, 8, 0);
    lv_obj_set_flex_align(row, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    for (int i = 0; i < 4; i++) {
        lv_obj_t *dot = lv_obj_create(row);
        lv_obj_remove_style_all(dot);
        lv_obj_set_size(dot, i == active_idx ? 16 : 6, 6);
        lv_obj_set_style_radius(dot, 3, 0);
        lv_obj_set_style_bg_opa(dot, LV_OPA_COVER, 0);
        lv_obj_set_style_bg_color(dot, lv_color_hex(i == active_idx ? 0x38BDF8 : 0x334155), 0);
    }
}

static lv_obj_t *make_mini_btn(lv_obj_t *parent, const char *txt, int w, uint32_t bg, lv_event_cb_t cb, void *ud)
{
    lv_obj_t *b = lv_button_create(parent);
    lv_obj_set_size(b, w, 28);
    lv_obj_set_style_radius(b, 8, 0);
    lv_obj_set_style_bg_color(b, lv_color_hex(bg), 0);
    lv_obj_set_style_pad_all(b, 0, 0);
    lv_obj_add_event_cb(b, cb, LV_EVENT_CLICKED, ud);
    lv_obj_t *l = lv_label_create(b);
    lv_label_set_text(l, txt);
    lv_obj_set_style_text_font(l, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(l, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(l);
    return b;
}

/* ---------- Page 0: TouchLink Control + Mini Touchpad ---------- */

static int32_t accel_delta(int32_t d)
{
    int32_t ad = abs((int)d);
    int32_t mul = (ad <= 2) ? 2 : (ad <= 6 ? 3 : (ad <= 12 ? 4 : 5));
    int32_t out = d * mul;
    if (out > 120) out = 120;
    if (out < -120) out = -120;
    return out;
}

static void touchpad_event_cb(lv_event_t *e)
{
    lv_event_code_t code = lv_event_get_code(e);
    lv_indev_t *indev = lv_indev_active();

    if (code == LV_EVENT_PRESSED) {
        if (s_tileview) lv_obj_remove_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
        if (s_pad) lv_obj_set_style_border_color(s_pad, lv_color_hex(0x38BDF8), 0);
        if (indev) lv_indev_get_point(indev, &s_pad_last);
        s_pad_active = true;
        s_pad_travel = 0;
        s_pad_acc_dx = 0;
        s_pad_acc_dy = 0;
        s_pad_press_us = esp_timer_get_time();
        s_pad_last_send_us = 0;
    } else if (code == LV_EVENT_PRESSING && s_pad_active && indev) {
        lv_point_t cur;
        lv_indev_get_point(indev, &cur);
        int32_t dx = cur.x - s_pad_last.x;
        int32_t dy = cur.y - s_pad_last.y;
        if (dx != 0 || dy != 0) {
            s_pad_last = cur;
            s_pad_travel += abs((int)dx) + abs((int)dy);
            s_pad_acc_dx += dx;
            s_pad_acc_dy += dy;
        }
        int64_t now = esp_timer_get_time();
        if ((s_pad_acc_dx != 0 || s_pad_acc_dy != 0) && (now - s_pad_last_send_us >= 12000)) {
            int32_t mx = accel_delta(s_pad_acc_dx);
            int32_t my = accel_delta(s_pad_acc_dy);
            s_pad_acc_dx = 0;
            s_pad_acc_dy = 0;
            s_pad_last_send_us = now;
            ble_agent_send_mouse(0, (int8_t)mx, (int8_t)my, 0);
        }
    } else if (code == LV_EVENT_RELEASED || code == LV_EVENT_PRESS_LOST) {
        if (s_tileview) lv_obj_add_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
        int64_t held_ms = (esp_timer_get_time() - s_pad_press_us) / 1000;
        if (s_pad_active && code == LV_EVENT_RELEASED && s_pad_travel < 12 && held_ms < 350) {
            if (s_pad) lv_obj_set_style_border_color(s_pad, lv_color_hex(0x10B981), 0);
            cmd_engine_enqueue("click", 5);
        } else if (s_pad) {
            lv_obj_set_style_border_color(s_pad, lv_color_hex(0x334155), 0);
        }
        s_pad_active = false;
    }
}

static void quick_btn_cb(lv_event_t *e)
{
    const char *cmd = (const char *)lv_event_get_user_data(e);
    if (!cmd) return;
    if (strcmp(cmd, "stop") == 0) {
        cmd_engine_emergency_stop();
    } else {
        cmd_engine_enqueue(cmd, strlen(cmd));
    }
}

static lv_obj_t *make_action_btn(lv_obj_t *parent, const char *label, uint32_t bg_hex, const char *cmd)
{
    lv_obj_t *btn = lv_button_create(parent);
    lv_obj_set_size(btn, 48, 38);
    lv_obj_set_style_radius(btn, 10, 0);
    lv_obj_set_style_bg_color(btn, lv_color_hex(bg_hex), 0);
    lv_obj_set_style_pad_all(btn, 0, 0);
    lv_obj_add_event_cb(btn, quick_btn_cb, LV_EVENT_PRESSED, (void *)cmd);

    lv_obj_t *lbl = lv_label_create(btn);
    lv_label_set_text(lbl, label);
    lv_obj_set_style_text_font(lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(lbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(lbl);
    return btn;
}

static void build_page_agent(lv_obj_t *tile)
{
    lv_obj_set_style_bg_color(tile, lv_color_hex(0x0B1120), 0);
    lv_obj_set_style_bg_opa(tile, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(tile, 12, 0);
    lv_obj_set_flex_flow(tile, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(tile, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    /* Top header row: Title + Dual Pills (Mode/Net + BLE) */
    lv_obj_t *hdr = lv_obj_create(tile);
    lv_obj_remove_style_all(hdr);
    lv_obj_set_size(hdr, LV_PCT(100), 28);
    lv_obj_set_flex_flow(hdr, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(hdr, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *title = lv_label_create(hdr);
    lv_label_set_text(title, "TouchLink");
    lv_obj_set_style_text_font(title, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(title, lv_color_hex(0xF8FAFC), 0);

    lv_obj_t *pills = lv_obj_create(hdr);
    lv_obj_remove_style_all(pills);
    lv_obj_set_size(pills, LV_SIZE_CONTENT, 24);
    lv_obj_set_flex_flow(pills, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(pills, 4, 0);
    lv_obj_set_flex_align(pills, LV_FLEX_ALIGN_END, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_net_pill = lv_obj_create(pills);
    lv_obj_remove_style_all(s_net_pill);
    lv_obj_set_size(s_net_pill, LV_SIZE_CONTENT, 22);
    lv_obj_set_style_pad_hor(s_net_pill, 7, 0);
    lv_obj_set_style_radius(s_net_pill, 11, 0);
    lv_obj_set_style_bg_opa(s_net_pill, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_net_pill, lv_color_hex(0x334155), 0);

    s_net_lbl = lv_label_create(s_net_pill);
    lv_label_set_text(s_net_lbl, "OFF");
    lv_obj_set_style_text_font(s_net_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_net_lbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(s_net_lbl);

    s_badge_pill = lv_obj_create(pills);
    lv_obj_remove_style_all(s_badge_pill);
    lv_obj_set_size(s_badge_pill, LV_SIZE_CONTENT, 22);
    lv_obj_set_style_pad_hor(s_badge_pill, 7, 0);
    lv_obj_set_style_radius(s_badge_pill, 11, 0);
    lv_obj_set_style_bg_opa(s_badge_pill, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0xD97706), 0);

    s_badge_lbl = lv_label_create(s_badge_pill);
    lv_label_set_text(s_badge_lbl, "ADV");
    lv_obj_set_style_text_font(s_badge_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_badge_lbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(s_badge_lbl);

    /* Mini Touchpad area */
    s_pad = lv_obj_create(tile);
    lv_obj_set_size(s_pad, 212, 132);
    lv_obj_set_style_radius(s_pad, 16, 0);
    lv_obj_set_style_bg_color(s_pad, lv_color_hex(0x162033), 0);
    lv_obj_set_style_border_color(s_pad, lv_color_hex(0x334155), 0);
    lv_obj_set_style_border_width(s_pad, 2, 0);
    lv_obj_remove_flag(s_pad, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(s_pad, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_event_cb(s_pad, touchpad_event_cb, LV_EVENT_ALL, NULL);

    lv_obj_t *pad_hint = lv_label_create(s_pad);
    lv_label_set_text(pad_hint, "TOUCHPAD\nSwipe -> for Wi-Fi Setup");
    lv_obj_set_style_text_align(pad_hint, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(pad_hint, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(pad_hint, lv_color_hex(0x64748B), 0);
    lv_obj_center(pad_hint);

    /* Last command readout */
    s_log_lbl = lv_label_create(tile);
    lv_label_set_long_mode(s_log_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_log_lbl, LV_PCT(100));
    lv_obj_set_style_text_align(s_log_lbl, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(s_log_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_log_lbl, lv_color_hex(0x38BDF8), 0);
    lv_label_set_text(s_log_lbl, "Pair Bluetooth: TouchLink");

    /* Quick action button row */
    lv_obj_t *btn_row = lv_obj_create(tile);
    lv_obj_remove_style_all(btn_row);
    lv_obj_set_size(btn_row, LV_PCT(100), 40);
    lv_obj_set_flex_flow(btn_row, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(btn_row, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    make_action_btn(btn_row, "Home", 0x1E293B, "home");
    make_action_btn(btn_row, "Back", 0x1E293B, "back");
    make_action_btn(btn_row, "Up",   0x2563EB, "swipe_up");
    make_action_btn(btn_row, "STOP", 0xDC2626, "stop");

    add_page_dots(tile, 0);
}

/* ---------- Fullscreen Touch Keyboard Modal ---------- */

static void close_kb_modal(void)
{
    s_kb_mode = KB_MODE_NONE;
    if (s_kb_modal) lv_obj_add_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);
    if (s_tileview) lv_obj_add_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
}

static void open_kb_modal(kb_modal_mode_t mode, const char *title, const char *initial_text)
{
    if (!s_kb_modal || !s_kb_ta || !s_kb_title) return;
    s_kb_mode = mode;
    lv_label_set_text(s_kb_title, title);
    lv_textarea_set_text(s_kb_ta, initial_text ? initial_text : "");
    if (s_kb) lv_keyboard_set_mode(s_kb, LV_KEYBOARD_MODE_TEXT_LOWER);
    lv_obj_remove_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);
    if (s_tileview) lv_obj_remove_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
}

static void kb_sym_toggle_cb(lv_event_t *e)
{
    (void)e;
    if (!s_kb) return;
    lv_keyboard_mode_t cur = lv_keyboard_get_mode(s_kb);
    if (cur == LV_KEYBOARD_MODE_USER_1) {
        lv_keyboard_set_mode(s_kb, LV_KEYBOARD_MODE_TEXT_LOWER);
    } else {
        lv_keyboard_set_mode(s_kb, LV_KEYBOARD_MODE_USER_1);
    }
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
    if (code == LV_EVENT_READY) {
        kb_confirm_input();
    } else if (code == LV_EVENT_CANCEL) {
        close_kb_modal();
    }
}

static void build_kb_modal(lv_obj_t *scr)
{
    s_kb_modal = lv_obj_create(scr);
    lv_obj_set_size(s_kb_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_kb_modal, lv_color_hex(0x0B1120), 0);
    lv_obj_set_style_bg_opa(s_kb_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_kb_modal, 0, 0);
    lv_obj_set_style_radius(s_kb_modal, 0, 0);
    lv_obj_set_style_pad_all(s_kb_modal, 6, 0);
    lv_obj_set_style_pad_row(s_kb_modal, 6, 0);
    lv_obj_set_flex_flow(s_kb_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_kb_modal, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_remove_flag(s_kb_modal, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(s_kb_modal, LV_OBJ_FLAG_HIDDEN);

    /* Top bar: Title + Cancel */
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
    lv_obj_set_style_text_color(s_kb_title, lv_color_hex(0x38BDF8), 0);

    lv_obj_t *rbtns = lv_obj_create(bar);
    lv_obj_remove_style_all(rbtns);
    lv_obj_set_size(rbtns, LV_SIZE_CONTENT, 28);
    lv_obj_set_flex_flow(rbtns, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(rbtns, 4, 0);

    make_mini_btn(rbtns, "Sym+", 48, 0x2563EB, kb_sym_toggle_cb, NULL);
    make_mini_btn(rbtns, "X", 30, 0x475569, kb_cancel_cb, NULL);

    /* Textarea (visible text so passwords are easy to verify on 1.83" screen) */
    s_kb_ta = lv_textarea_create(s_kb_modal);
    lv_obj_set_size(s_kb_ta, LV_PCT(100), 42);
    lv_textarea_set_one_line(s_kb_ta, true);
    lv_textarea_set_placeholder_text(s_kb_ta, "Type here...");
    lv_obj_set_style_bg_color(s_kb_ta, lv_color_hex(0x162033), 0);
    lv_obj_set_style_text_color(s_kb_ta, lv_color_hex(0xF8FAFC), 0);
    lv_obj_set_style_border_color(s_kb_ta, lv_color_hex(0x38BDF8), 0);
    lv_obj_set_style_border_width(s_kb_ta, 1, 0);
    lv_obj_set_style_text_font(s_kb_ta, &lv_font_montserrat_14, 0);

    /* Built-in LVGL 9 Touch Keyboard + full ASCII symbols page (USER_1) */
    s_kb = lv_keyboard_create(s_kb_modal);
    lv_obj_set_size(s_kb, LV_PCT(100), 184);
    lv_keyboard_set_map(s_kb, LV_KEYBOARD_MODE_USER_1, s_full_sym_map, s_full_sym_ctrl);
    lv_keyboard_set_textarea(s_kb, s_kb_ta);
    lv_obj_set_style_bg_color(s_kb, lv_color_hex(0x0F172A), 0);
    lv_obj_set_style_bg_color(s_kb, lv_color_hex(0x1E293B), LV_PART_ITEMS);
    lv_obj_set_style_text_color(s_kb, lv_color_hex(0xF8FAFC), LV_PART_ITEMS);
    lv_obj_set_style_text_font(s_kb, &lv_font_montserrat_12, LV_PART_ITEMS);
    lv_obj_add_event_cb(s_kb, kb_event_cb, LV_EVENT_ALL, NULL);
}

/* ---------- Page 1: Wi-Fi & Direct Server Settings ---------- */

static void wifi_scan_btn_cb(lv_event_t *e)
{
    (void)e;
    wifi_mgr_start_scan();
    if (s_scan_btn_lbl) lv_label_set_text(s_scan_btn_lbl, "...");
}

static void wifi_forget_btn_cb(lv_event_t *e)
{
    (void)e;
    wifi_mgr_forget();
    ui_app_post_cmd_log("Wi-Fi cleared");
}

static void srv_edit_btn_cb(lv_event_t *e)
{
    (void)e;
    touchlink_server_cfg_t cfg = wifi_mgr_get_server_cfg();
    open_kb_modal(KB_MODE_SERVER_URL, "Server WS URL", cfg.ws_url);
}

static void ap_item_clicked_cb(lv_event_t *e)
{
    const char *ssid = (const char *)lv_event_get_user_data(e);
    if (!ssid || !ssid[0]) return;
    snprintf(s_kb_target_ssid, sizeof(s_kb_target_ssid), "%s", ssid);
    char title[48];
    snprintf(title, sizeof(title), "WiFi: %.24s", s_kb_target_ssid);
    open_kb_modal(KB_MODE_WIFI_PASS, title, "");
}

static char s_ap_ssid_pool[WIFI_MGR_MAX_SCAN_APS][33];

static void rebuild_ap_list_ui(void)
{
    if (!s_ap_list) return;
    wifi_mgr_ap_t aps[WIFI_MGR_MAX_SCAN_APS];
    uint32_t seq = 0;
    size_t n = wifi_mgr_get_scan_results(aps, WIFI_MGR_MAX_SCAN_APS, &seq);
    if (seq == s_last_scan_seq) return;
    s_last_scan_seq = seq;

    lv_obj_clean(s_ap_list);
    if (n == 0) {
        lv_obj_t *empty = lv_label_create(s_ap_list);
        lv_label_set_text(empty, "Tap Scan to find Wi-Fi");
        lv_obj_set_style_text_font(empty, &lv_font_montserrat_12, 0);
        lv_obj_set_style_text_color(empty, lv_color_hex(0x64748B), 0);
        return;
    }

    for (size_t i = 0; i < n; i++) {
        snprintf(s_ap_ssid_pool[i], sizeof(s_ap_ssid_pool[i]), "%s", aps[i].ssid);

        lv_obj_t *btn = lv_button_create(s_ap_list);
        lv_obj_set_size(btn, LV_PCT(100), 30);
        lv_obj_set_style_radius(btn, 8, 0);
        lv_obj_set_style_bg_color(btn, lv_color_hex(0x1E293B), 0);
        lv_obj_set_style_pad_hor(btn, 8, 0);
        lv_obj_set_style_pad_ver(btn, 0, 0);
        lv_obj_set_flex_flow(btn, LV_FLEX_FLOW_ROW);
        lv_obj_set_flex_align(btn, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
        lv_obj_add_event_cb(btn, ap_item_clicked_cb, LV_EVENT_CLICKED, s_ap_ssid_pool[i]);

        lv_obj_t *lbl_ssid = lv_label_create(btn);
        lv_label_set_text(lbl_ssid, s_ap_ssid_pool[i]);
        lv_label_set_long_mode(lbl_ssid, LV_LABEL_LONG_CLIP);
        lv_obj_set_width(lbl_ssid, 132);
        lv_obj_set_style_text_font(lbl_ssid, &lv_font_montserrat_12, 0);
        lv_obj_set_style_text_color(lbl_ssid, lv_color_hex(0xF8FAFC), 0);

        lv_obj_t *lbl_rssi = lv_label_create(btn);
        lv_label_set_text_fmt(lbl_rssi, "%ddB%s", (int)aps[i].rssi, aps[i].encrypted ? "*" : "");
        lv_obj_set_style_text_font(lbl_rssi, &lv_font_montserrat_12, 0);
        uint32_t col = aps[i].rssi > -60 ? 0x34D399 : (aps[i].rssi > -75 ? 0xFBBF24 : 0x94A3B8);
        lv_obj_set_style_text_color(lbl_rssi, lv_color_hex(col), 0);
    }
}

static void build_page_wifi(lv_obj_t *tile)
{
    lv_obj_set_style_bg_color(tile, lv_color_hex(0x0B1120), 0);
    lv_obj_set_style_bg_opa(tile, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(tile, 10, 0);
    lv_obj_set_style_pad_row(tile, 6, 0);
    lv_obj_set_flex_flow(tile, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(tile, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    /* Header */
    lv_obj_t *hdr = lv_obj_create(tile);
    lv_obj_remove_style_all(hdr);
    lv_obj_set_size(hdr, LV_PCT(100), 22);
    lv_obj_set_flex_flow(hdr, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(hdr, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *title = lv_label_create(hdr);
    lv_label_set_text(title, "Wi-Fi & Server");
    lv_obj_set_style_text_font(title, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(title, lv_color_hex(0xF8FAFC), 0);

    s_wifi_status_lbl = lv_label_create(hdr);
    lv_label_set_text(s_wifi_status_lbl, "Offline");
    lv_obj_set_style_text_font(s_wifi_status_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_wifi_status_lbl, lv_color_hex(0x94A3B8), 0);

    /* Status Card: IP + Direct Server Mode */
    lv_obj_t *scard = lv_obj_create(tile);
    lv_obj_set_size(scard, LV_PCT(100), LV_SIZE_CONTENT);
    lv_obj_set_style_bg_color(scard, lv_color_hex(0x162033), 0);
    lv_obj_set_style_border_width(scard, 0, 0);
    lv_obj_set_style_radius(scard, 10, 0);
    lv_obj_set_style_pad_all(scard, 7, 0);
    lv_obj_set_style_pad_row(scard, 3, 0);
    lv_obj_set_flex_flow(scard, LV_FLEX_FLOW_COLUMN);

    s_wifi_ip_lbl = lv_label_create(scard);
    lv_label_set_text(s_wifi_ip_lbl, "SSID: -- | IP: --");
    lv_label_set_long_mode(s_wifi_ip_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_wifi_ip_lbl, LV_PCT(100));
    lv_obj_set_style_text_font(s_wifi_ip_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_wifi_ip_lbl, lv_color_hex(0xCBD5E1), 0);

    s_srv_status_lbl = lv_label_create(scard);
    lv_label_set_text(s_srv_status_lbl, "Mode: Standby");
    lv_label_set_long_mode(s_srv_status_lbl, LV_LABEL_LONG_CLIP);
    lv_obj_set_width(s_srv_status_lbl, LV_PCT(100));
    lv_obj_set_style_text_font(s_srv_status_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_srv_status_lbl, lv_color_hex(0xA78BFA), 0);

    /* Action Row: Scan / Server / Forget */
    lv_obj_t *brow = lv_obj_create(tile);
    lv_obj_remove_style_all(brow);
    lv_obj_set_size(brow, LV_PCT(100), 30);
    lv_obj_set_flex_flow(brow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(brow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *scan_btn = make_mini_btn(brow, "Scan", 68, 0x2563EB, wifi_scan_btn_cb, NULL);
    s_scan_btn_lbl = lv_obj_get_child(scan_btn, 0);
    make_mini_btn(brow, "Server", 72, 0x7C3AED, srv_edit_btn_cb, NULL);
    make_mini_btn(brow, "Forget", 68, 0x475569, wifi_forget_btn_cb, NULL);

    /* Scrollable AP List */
    s_ap_list = lv_obj_create(tile);
    lv_obj_set_size(s_ap_list, LV_PCT(100), 118);
    lv_obj_set_style_bg_color(s_ap_list, lv_color_hex(0x0F172A), 0);
    lv_obj_set_style_border_color(s_ap_list, lv_color_hex(0x1E293B), 0);
    lv_obj_set_style_border_width(s_ap_list, 1, 0);
    lv_obj_set_style_radius(s_ap_list, 10, 0);
    lv_obj_set_style_pad_all(s_ap_list, 5, 0);
    lv_obj_set_style_pad_row(s_ap_list, 4, 0);
    lv_obj_set_flex_flow(s_ap_list, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_scroll_dir(s_ap_list, LV_DIR_VER);

    lv_obj_t *hint = lv_label_create(s_ap_list);
    lv_label_set_text(hint, "Tap Scan to pick 2.4GHz Wi-Fi");
    lv_obj_set_style_text_font(hint, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(hint, lv_color_hex(0x64748B), 0);

    add_page_dots(tile, 1);
}

/* ---------- Page 2: Clock / Alarm / Brightness / Reset BLE ---------- */

static void slider_event_cb(lv_event_t *e)
{
    lv_event_code_t code = lv_event_get_code(e);
    if (code == LV_EVENT_PRESSED && s_tileview) {
        lv_obj_remove_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
    } else if ((code == LV_EVENT_RELEASED || code == LV_EVENT_PRESS_LOST) && s_tileview) {
        lv_obj_add_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
    } else if (code == LV_EVENT_VALUE_CHANGED) {
        lv_obj_t *slider = lv_event_get_target(e);
        int32_t v = lv_slider_get_value(slider);
        s_brightness = (int)v;
        bsp_display_brightness_set((int)v);
        lv_label_set_text_fmt(s_bright_lbl, "Light %" PRId32 "%%", v);
    }
}

static void clear_bonds_btn_cb(lv_event_t *e)
{
    (void)e;
    ble_agent_clear_bonds();
    ui_app_post_cmd_log("BLE bonds cleared");
}

static void refresh_alarm_label(void)
{
    if (!s_alm_lbl) return;
    board_alarm_t a = board_alarm_get();
    lv_label_set_text_fmt(s_alm_lbl, "%02u:%02u", a.hour, a.minute);
    lv_obj_set_style_text_color(s_alm_lbl, lv_color_hex(a.enabled ? 0x38BDF8 : 0x64748B), 0);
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

static void build_page_clock(lv_obj_t *tile)
{
    lv_obj_set_style_bg_color(tile, lv_color_hex(0x0B1120), 0);
    lv_obj_set_style_bg_opa(tile, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(tile, 12, 0);
    lv_obj_set_flex_flow(tile, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(tile, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *top = lv_obj_create(tile);
    lv_obj_remove_style_all(top);
    lv_obj_set_size(top, LV_PCT(100), 20);
    lv_obj_set_flex_flow(top, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(top, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_date_lbl = lv_label_create(top);
    lv_label_set_text(s_date_lbl, "NTP / BLE Sync");
    lv_obj_set_style_text_font(s_date_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_date_lbl, lv_color_hex(0x94A3B8), 0);

    s_bat_lbl = lv_label_create(top);
    lv_label_set_text(s_bat_lbl, "BAT --%");
    lv_obj_set_style_text_font(s_bat_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bat_lbl, lv_color_hex(0x34D399), 0);

    s_clock_lbl = lv_label_create(tile);
    lv_label_set_text(s_clock_lbl, "--:--");
    lv_obj_set_style_text_font(s_clock_lbl, &lv_font_montserrat_48, 0);
    lv_obj_set_style_text_color(s_clock_lbl, lv_color_hex(0xF8FAFC), 0);

    lv_obj_t *acard = lv_obj_create(tile);
    lv_obj_set_size(acard, LV_PCT(100), LV_SIZE_CONTENT);
    lv_obj_set_style_bg_color(acard, lv_color_hex(0x162033), 0);
    lv_obj_set_style_border_width(acard, 0, 0);
    lv_obj_set_style_radius(acard, 12, 0);
    lv_obj_set_style_pad_all(acard, 8, 0);
    lv_obj_set_style_pad_row(acard, 6, 0);
    lv_obj_set_flex_flow(acard, LV_FLEX_FLOW_COLUMN);

    lv_obj_t *arow1 = lv_obj_create(acard);
    lv_obj_remove_style_all(arow1);
    lv_obj_set_size(arow1, LV_PCT(100), 26);
    lv_obj_set_flex_flow(arow1, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(arow1, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *atitle = lv_label_create(arow1);
    lv_label_set_text(atitle, "Alarm");
    lv_obj_set_style_text_font(atitle, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(atitle, lv_color_hex(0xCBD5E1), 0);

    s_alm_lbl = lv_label_create(arow1);
    lv_obj_set_style_text_font(s_alm_lbl, &lv_font_montserrat_20, 0);

    s_alm_sw = lv_switch_create(arow1);
    lv_obj_set_size(s_alm_sw, 42, 22);
    if (board_alarm_get().enabled) lv_obj_add_state(s_alm_sw, LV_STATE_CHECKED);
    lv_obj_add_event_cb(s_alm_sw, alm_switch_cb, LV_EVENT_VALUE_CHANGED, NULL);
    refresh_alarm_label();

    lv_obj_t *arow2 = lv_obj_create(acard);
    lv_obj_remove_style_all(arow2);
    lv_obj_set_size(arow2, LV_PCT(100), 30);
    lv_obj_set_flex_flow(arow2, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(arow2, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    make_mini_btn(arow2, "+Hour", 62, 0x334155, alm_adj_cb, (void *)1);
    make_mini_btn(arow2, "+Min",  62, 0x334155, alm_adj_cb, (void *)2);
    make_mini_btn(arow2, "Ring",  58, 0x2563EB, alm_adj_cb, (void *)3);

    lv_obj_t *card = lv_obj_create(tile);
    lv_obj_set_size(card, LV_PCT(100), LV_SIZE_CONTENT);
    lv_obj_set_style_bg_color(card, lv_color_hex(0x162033), 0);
    lv_obj_set_style_border_width(card, 0, 0);
    lv_obj_set_style_radius(card, 12, 0);
    lv_obj_set_style_pad_all(card, 8, 0);
    lv_obj_set_style_pad_row(card, 6, 0);
    lv_obj_set_flex_flow(card, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(card, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *brow = lv_obj_create(card);
    lv_obj_remove_style_all(brow);
    lv_obj_set_size(brow, LV_PCT(100), 22);
    lv_obj_set_flex_flow(brow, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(brow, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_bright_lbl = lv_label_create(brow);
    lv_label_set_text(s_bright_lbl, "Light 80%");
    lv_obj_set_style_text_font(s_bright_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bright_lbl, lv_color_hex(0xE2E8F0), 0);

    make_mini_btn(brow, "Reset BLE", 78, 0x475569, clear_bonds_btn_cb, NULL);

    lv_obj_t *slider = lv_slider_create(card);
    lv_obj_set_width(slider, LV_PCT(92));
    lv_slider_set_range(slider, 10, 100);
    lv_slider_set_value(slider, 80, LV_ANIM_OFF);
    lv_obj_set_style_bg_color(slider, lv_color_hex(0x334155), LV_PART_MAIN);
    lv_obj_set_style_bg_color(slider, lv_color_hex(0x38BDF8), LV_PART_INDICATOR);
    lv_obj_set_style_bg_color(slider, lv_color_hex(0xF8FAFC), LV_PART_KNOB);
    lv_obj_add_event_cb(slider, slider_event_cb, LV_EVENT_ALL, NULL);

    add_page_dots(tile, 2);
}

/* ---------- Page 3: TouchLink Bot Face ---------- */

static void build_page_bot(lv_obj_t *tile)
{
    lv_obj_set_style_bg_color(tile, lv_color_hex(0x050814), 0);
    lv_obj_set_style_bg_opa(tile, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(tile, 16, 0);
    lv_obj_set_flex_flow(tile, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(tile, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *hdr = lv_label_create(tile);
    lv_label_set_text(hdr, "TouchLink Bot");
    lv_obj_set_style_text_font(hdr, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(hdr, lv_color_hex(0x38BDF8), 0);

    lv_obj_t *face = lv_obj_create(tile);
    lv_obj_remove_style_all(face);
    lv_obj_set_size(face, 190, 96);
    lv_obj_set_flex_flow(face, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(face, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_eye_l = lv_obj_create(face);
    lv_obj_remove_style_all(s_eye_l);
    lv_obj_set_size(s_eye_l, 52, 68);
    lv_obj_set_style_radius(s_eye_l, 22, 0);
    lv_obj_set_style_bg_opa(s_eye_l, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_eye_l, lv_color_hex(0x38BDF8), 0);

    s_eye_r = lv_obj_create(face);
    lv_obj_remove_style_all(s_eye_r);
    lv_obj_set_size(s_eye_r, 52, 68);
    lv_obj_set_style_radius(s_eye_r, 22, 0);
    lv_obj_set_style_bg_opa(s_eye_r, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_eye_r, lv_color_hex(0x38BDF8), 0);

    s_bot_sub = lv_label_create(tile);
    lv_label_set_text(s_bot_sub, "Dual-Mode: App / Direct Server");
    lv_obj_set_style_text_align(s_bot_sub, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(s_bot_sub, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bot_sub, lv_color_hex(0x64748B), 0);

    add_page_dots(tile, 3);
}

/* ---------- Periodic UI refresh timer ---------- */

static void ui_refresh_timer_cb(lv_timer_t *timer)
{
    (void)timer;
    static uint32_t tick_100ms = 0;
    tick_100ms++;

    bool ble_dirty = false;
    bool log_dirty = false;
    ble_agent_state_t st = BLE_AGENT_STATE_INIT;
    char log_copy[64] = {0};

    portENTER_CRITICAL(&s_ui_mux);
    if (s_ble_dirty) {
        st = s_pending_ble_state;
        s_ble_dirty = false;
        ble_dirty = true;
    }
    if (s_log_dirty) {
        memcpy(log_copy, s_pending_log, sizeof(log_copy));
        s_log_dirty = false;
        log_dirty = true;
    }
    portEXIT_CRITICAL(&s_ui_mux);

    /* Power key requests */
    if (s_req_power_off) {
        s_req_power_off = false;
        s_req_screen_toggle = false;
        if (s_off_modal) {
            lv_obj_remove_flag(s_off_modal, LV_OBJ_FLAG_HIDDEN);
            lv_obj_move_foreground(s_off_modal);
        }
        if (s_screen_on) {
            lv_refr_now(NULL);
        } else {
            apply_screen_on(true);
        }
        lv_indev_t *indev = bsp_display_get_input_dev();
        if (indev) lv_indev_enable(indev, false);
    }
    if (s_req_power_off_failed) {
        s_req_power_off_failed = false;
        if (s_off_modal) lv_obj_add_flag(s_off_modal, LV_OBJ_FLAG_HIDDEN);
        lv_indev_t *indev = bsp_display_get_input_dev();
        if (indev && s_screen_on) lv_indev_enable(indev, true);
        log_dirty = true;
        snprintf(log_copy, sizeof(log_copy), "Power off failed");
    }
    if (s_req_screen_toggle) {
        s_req_screen_toggle = false;
        apply_screen_on(!s_screen_on);
    }

    if (ble_dirty && s_badge_pill && s_badge_lbl) {
        switch (st) {
        case BLE_AGENT_STATE_HID_READY:
            lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0x10B981), 0);
            lv_label_set_text(s_badge_lbl, "HID");
            break;
        case BLE_AGENT_STATE_CONNECTED:
            lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0x2563EB), 0);
            lv_label_set_text(s_badge_lbl, "BLE");
            break;
        case BLE_AGENT_STATE_ADVERTISING:
        default:
            lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0xD97706), 0);
            lv_label_set_text(s_badge_lbl, "ADV");
            break;
        }
    }

    if (log_dirty && s_log_lbl) {
        lv_label_set_text(s_log_lbl, log_copy);
    }
    if (!s_pad_active && s_pad && (tick_100ms % 3 == 0)) {
        lv_obj_set_style_border_color(s_pad, lv_color_hex(0x334155), 0);
    }

    /* Update Wi-Fi / Direct Server status, scan results, RTC, battery every 500ms */
    if (tick_100ms % 5 == 0) {
        wifi_mgr_status_t ws = wifi_mgr_get_status();
        ws_direct_mode_t dm = ws_direct_get_mode();

        /* Top-bar dual-mode status pill */
        if (s_net_pill && s_net_lbl) {
            if (dm == WS_DIRECT_YIELDED_APP) {
                lv_obj_set_style_bg_color(s_net_pill, lv_color_hex(0x059669), 0);
                lv_label_set_text(s_net_lbl, "APP");
            } else if (dm == WS_DIRECT_REGISTERED) {
                lv_obj_set_style_bg_color(s_net_pill, lv_color_hex(0x7C3AED), 0);
                lv_label_set_text(s_net_lbl, "SRV");
            } else if (ws.state == WIFI_MGR_CONNECTED) {
                lv_obj_set_style_bg_color(s_net_pill, lv_color_hex(0x0284C7), 0);
                lv_label_set_text(s_net_lbl, "WiFi");
            } else if (ws.state == WIFI_MGR_CONNECTING) {
                lv_obj_set_style_bg_color(s_net_pill, lv_color_hex(0xD97706), 0);
                lv_label_set_text(s_net_lbl, "...");
            } else {
                lv_obj_set_style_bg_color(s_net_pill, lv_color_hex(0x334155), 0);
                lv_label_set_text(s_net_lbl, "OFF");
            }
        }

        /* Wi-Fi page labels */
        if (s_wifi_status_lbl) {
            if (ws.state == WIFI_MGR_CONNECTED) {
                lv_label_set_text(s_wifi_status_lbl, ws.ntp_synced ? "Online+NTP" : "Online");
                lv_obj_set_style_text_color(s_wifi_status_lbl, lv_color_hex(0x34D399), 0);
            } else if (ws.state == WIFI_MGR_CONNECTING) {
                lv_label_set_text(s_wifi_status_lbl, "Connecting");
                lv_obj_set_style_text_color(s_wifi_status_lbl, lv_color_hex(0xFBBF24), 0);
            } else {
                lv_label_set_text(s_wifi_status_lbl, "Offline");
                lv_obj_set_style_text_color(s_wifi_status_lbl, lv_color_hex(0x94A3B8), 0);
            }
        }
        if (s_wifi_ip_lbl) {
            if (ws.state == WIFI_MGR_CONNECTED) {
                lv_label_set_text_fmt(s_wifi_ip_lbl, "%s | %s (%d)", ws.ssid, ws.ip, (int)ws.rssi);
            } else if (ws.ssid[0]) {
                lv_label_set_text_fmt(s_wifi_ip_lbl, "SSID: %s (wait IP)", ws.ssid);
            } else {
                lv_label_set_text(s_wifi_ip_lbl, "No Wi-Fi configured");
            }
        }
        if (s_srv_status_lbl) {
            touchlink_server_cfg_t scfg = wifi_mgr_get_server_cfg();
            const char *host = strstr(scfg.ws_url, "://");
            host = host ? host + 3 : scfg.ws_url;
            if (dm == WS_DIRECT_YIELDED_APP) {
                lv_label_set_text(s_srv_status_lbl, "Mode: App Bridge (App active)");
                lv_obj_set_style_text_color(s_srv_status_lbl, lv_color_hex(0x34D399), 0);
            } else if (dm == WS_DIRECT_REGISTERED) {
                lv_label_set_text_fmt(s_srv_status_lbl, "Direct SRV OK: %.22s", host);
                lv_obj_set_style_text_color(s_srv_status_lbl, lv_color_hex(0xC084FC), 0);
            } else if (dm == WS_DIRECT_CONNECTING) {
                lv_label_set_text_fmt(s_srv_status_lbl, "Connecting SRV: %.20s", host);
                lv_obj_set_style_text_color(s_srv_status_lbl, lv_color_hex(0xFBBF24), 0);
            } else {
                lv_label_set_text_fmt(s_srv_status_lbl, "SRV: %.26s", host);
                lv_obj_set_style_text_color(s_srv_status_lbl, lv_color_hex(0x94A3B8), 0);
            }
        }
        if (s_scan_btn_lbl && !ws.scanning) {
            lv_label_set_text(s_scan_btn_lbl, "Scan");
        }
        rebuild_ap_list_ui();

        if (s_bot_sub) {
            if (ws.state == WIFI_MGR_CONNECTED) {
                lv_label_set_text_fmt(s_bot_sub, "%s\nIP: %s",
                                      dm == WS_DIRECT_YIELDED_APP ? "App Bridge Active" :
                                      (dm == WS_DIRECT_REGISTERED ? "Direct Server Online" : "Wi-Fi Ready"),
                                      ws.ip);
            } else {
                lv_label_set_text(s_bot_sub, "BLE HID Ready\nSwipe to Wi-Fi to connect");
            }
        }

        /* Real RTC clock + battery + alarm */
        struct tm now = {0};
        if (board_rtc_get_time(&now)) {
            if (s_clock_lbl) {
                lv_label_set_text_fmt(s_clock_lbl, "%02d:%02d", now.tm_hour, now.tm_min);
            }
            if (s_date_lbl) {
                lv_label_set_text_fmt(s_date_lbl, "%04d-%02d-%02d :%02d",
                                      now.tm_year + 1900, now.tm_mon + 1, now.tm_mday, now.tm_sec);
            }
        } else if (s_clock_lbl) {
            int64_t sec = esp_timer_get_time() / 1000000LL;
            lv_label_set_text_fmt(s_clock_lbl, "%02d:%02d", (int)((sec / 60) % 60), (int)(sec % 60));
        }

        board_battery_t bat = board_get_battery();
        if (s_bat_lbl) {
            if (bat.percent >= 0) {
                lv_label_set_text_fmt(s_bat_lbl, "%s%d%%", bat.charging ? "CHG " : "BAT ", bat.percent);
                uint32_t col = bat.charging ? 0x38BDF8 : (bat.percent <= 20 ? 0xEF4444 : 0x34D399);
                lv_obj_set_style_text_color(s_bat_lbl, lv_color_hex(col), 0);
            } else {
                lv_label_set_text(s_bat_lbl, bat.vbus_good ? "USB" : "BAT --");
            }
        }

        board_alarm_t alm = board_alarm_get();
        if (alm.ringing && !s_screen_on) {
            apply_screen_on(true); /* wake the display so the alarm can be dismissed */
        }
        if (s_alm_modal) {
            if (alm.ringing) {
                lv_obj_remove_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);
                if (s_alm_modal_time) {
                    lv_label_set_text_fmt(s_alm_modal_time, "%02u:%02u", alm.hour, alm.minute);
                }
            } else {
                lv_obj_add_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);
            }
        }
    }

    /* Cute robot blink every 3.4s */
    if (s_eye_l && s_eye_r) {
        uint32_t phase = tick_100ms % 34;
        if (phase == 31) {
            lv_obj_set_height(s_eye_l, 8);
            lv_obj_set_height(s_eye_r, 8);
        } else if (phase == 33) {
            lv_obj_set_height(s_eye_l, 68);
            lv_obj_set_height(s_eye_r, 68);
        }
    }
}

void ui_app_create(void)
{
    lv_obj_t *scr = lv_screen_active();
    lv_obj_set_style_bg_color(scr, lv_color_hex(0x0B1120), 0);

    s_tileview = lv_tileview_create(scr);
    lv_obj_set_size(s_tileview, LV_PCT(100), LV_PCT(100));
    lv_obj_set_scrollbar_mode(s_tileview, LV_SCROLLBAR_MODE_OFF);

    lv_obj_t *t0 = lv_tileview_add_tile(s_tileview, 0, 0, LV_DIR_RIGHT);
    lv_obj_t *t1 = lv_tileview_add_tile(s_tileview, 1, 0, LV_DIR_LEFT | LV_DIR_RIGHT);
    lv_obj_t *t2 = lv_tileview_add_tile(s_tileview, 2, 0, LV_DIR_LEFT | LV_DIR_RIGHT);
    lv_obj_t *t3 = lv_tileview_add_tile(s_tileview, 3, 0, LV_DIR_LEFT);

    build_page_agent(t0);
    build_page_wifi(t1);
    build_page_clock(t2);
    build_page_bot(t3);

    /* Fullscreen Touch Keyboard Modal */
    build_kb_modal(scr);

    /* Fullscreen Alarm Ringing Modal Overlay */
    s_alm_modal = lv_obj_create(scr);
    lv_obj_set_size(s_alm_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_alm_modal, lv_color_hex(0x7C2D12), 0);
    lv_obj_set_style_bg_opa(s_alm_modal, LV_OPA_COVER, 0);
    lv_obj_set_style_border_width(s_alm_modal, 0, 0);
    lv_obj_set_style_radius(s_alm_modal, 0, 0);
    lv_obj_set_flex_flow(s_alm_modal, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(s_alm_modal, LV_FLEX_ALIGN_SPACE_EVENLY, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_add_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);

    lv_obj_t *mtitle = lv_label_create(s_alm_modal);
    lv_label_set_text(mtitle, "ALARM!");
    lv_obj_set_style_text_font(mtitle, &lv_font_montserrat_24, 0);
    lv_obj_set_style_text_color(mtitle, lv_color_hex(0xFDE68A), 0);

    s_alm_modal_time = lv_label_create(s_alm_modal);
    lv_label_set_text(s_alm_modal_time, "07:30");
    lv_obj_set_style_text_font(s_alm_modal_time, &lv_font_montserrat_48, 0);
    lv_obj_set_style_text_color(s_alm_modal_time, lv_color_hex(0xFFFFFF), 0);

    lv_obj_t *mbtn = lv_button_create(s_alm_modal);
    lv_obj_set_size(mbtn, 180, 56);
    lv_obj_set_style_radius(mbtn, 16, 0);
    lv_obj_set_style_bg_color(mbtn, lv_color_hex(0xEF4444), 0);
    lv_obj_add_event_cb(mbtn, alm_dismiss_cb, LV_EVENT_PRESSED, NULL);
    lv_obj_t *mlbl = lv_label_create(mbtn);
    lv_label_set_text(mlbl, "DISMISS");
    lv_obj_set_style_text_font(mlbl, &lv_font_montserrat_20, 0);
    lv_obj_set_style_text_color(mlbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(mlbl);

    /* Fullscreen "Powering off" overlay (shown on PWR key long press) */
    s_off_modal = lv_obj_create(scr);
    lv_obj_set_size(s_off_modal, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(s_off_modal, lv_color_hex(0x020617), 0);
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
