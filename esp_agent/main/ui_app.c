#include "ui_app.h"
#include "board_hw.h"
#include "cmd_engine.h"

#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "bsp/display.h"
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

/* LVGL widget handles */
static lv_obj_t *s_tileview = NULL;
static lv_obj_t *s_badge_pill = NULL;
static lv_obj_t *s_badge_lbl = NULL;
static lv_obj_t *s_log_lbl = NULL;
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

/* ---------- Helper: Page indicator dots ---------- */

static void add_page_dots(lv_obj_t *parent, int active_idx)
{
    lv_obj_t *row = lv_obj_create(parent);
    lv_obj_remove_style_all(row);
    lv_obj_set_size(row, LV_SIZE_CONTENT, 10);
    lv_obj_set_flex_flow(row, LV_FLEX_FLOW_ROW);
    lv_obj_set_style_pad_column(row, 8, 0);
    lv_obj_set_flex_align(row, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    for (int i = 0; i < 3; i++) {
        lv_obj_t *dot = lv_obj_create(row);
        lv_obj_remove_style_all(dot);
        lv_obj_set_size(dot, i == active_idx ? 16 : 6, 6);
        lv_obj_set_style_radius(dot, 3, 0);
        lv_obj_set_style_bg_opa(dot, LV_OPA_COVER, 0);
        lv_obj_set_style_bg_color(dot, lv_color_hex(i == active_idx ? 0x38BDF8 : 0x334155), 0);
    }
}

/* ---------- Page 1: Phone Agent Control + Mini Touchpad ---------- */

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
        if (s_tileview) {
            lv_obj_remove_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
        }
        if (s_pad) {
            lv_obj_set_style_border_color(s_pad, lv_color_hex(0x38BDF8), 0);
        }
        if (indev) {
            lv_indev_get_point(indev, &s_pad_last);
        }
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
        /* Coalesce and emit every ~12ms to match 15ms BLE interval without flooding */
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
        if (s_tileview) {
            lv_obj_add_flag(s_tileview, LV_OBJ_FLAG_SCROLLABLE);
        }
        int64_t held_ms = (esp_timer_get_time() - s_pad_press_us) / 1000;
        if (s_pad_active && code == LV_EVENT_RELEASED && s_pad_travel < 12 && held_ms < 350) {
            if (s_pad) {
                lv_obj_set_style_border_color(s_pad, lv_color_hex(0x10B981), 0);
            }
            /* Instant mouse press + queued release via cmd_engine */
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

    /* Top header row: Title + BLE Status Pill */
    lv_obj_t *hdr = lv_obj_create(tile);
    lv_obj_remove_style_all(hdr);
    lv_obj_set_size(hdr, LV_PCT(100), 28);
    lv_obj_set_flex_flow(hdr, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(hdr, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *title = lv_label_create(hdr);
    lv_label_set_text(title, "TouchLink");
    lv_obj_set_style_text_font(title, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(title, lv_color_hex(0xF8FAFC), 0);

    s_badge_pill = lv_obj_create(hdr);
    lv_obj_remove_style_all(s_badge_pill);
    lv_obj_set_size(s_badge_pill, LV_SIZE_CONTENT, 22);
    lv_obj_set_style_pad_hor(s_badge_pill, 10, 0);
    lv_obj_set_style_radius(s_badge_pill, 11, 0);
    lv_obj_set_style_bg_opa(s_badge_pill, LV_OPA_COVER, 0);
    lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0xD97706), 0);

    s_badge_lbl = lv_label_create(s_badge_pill);
    lv_label_set_text(s_badge_lbl, "ADV");
    lv_obj_set_style_text_font(s_badge_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_badge_lbl, lv_color_hex(0xFFFFFF), 0);
    lv_obj_center(s_badge_lbl);

    /* Mini Touchpad area (drag = move mouse, tap = click) */
    s_pad = lv_obj_create(tile);
    lv_obj_t *pad = s_pad;
    lv_obj_set_size(pad, 212, 132);
    lv_obj_set_style_radius(pad, 16, 0);
    lv_obj_set_style_bg_color(pad, lv_color_hex(0x162033), 0);
    lv_obj_set_style_border_color(pad, lv_color_hex(0x334155), 0);
    lv_obj_set_style_border_width(pad, 2, 0);
    lv_obj_remove_flag(pad, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_add_flag(pad, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_add_event_cb(pad, touchpad_event_cb, LV_EVENT_ALL, NULL);

    lv_obj_t *pad_hint = lv_label_create(pad);
    lv_label_set_text(pad_hint, "TOUCHPAD\nDrag: Move  |  Tap: Click");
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

/* ---------- Page 2: Clock / Alarm (Phase 2) + Settings ---------- */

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
    if (mode == 1) {
        a.hour = (uint8_t)((a.hour + 1) % 24);
    } else if (mode == 2) {
        a.minute = (uint8_t)((a.minute + 1) % 60);
    } else if (mode == 3) {
        board_alarm_play_test_chime();
        return;
    }
    board_alarm_set(true, a.hour, a.minute);
    if (s_alm_sw) {
        lv_obj_add_state(s_alm_sw, LV_STATE_CHECKED);
    }
    refresh_alarm_label();
}

static void alm_dismiss_cb(lv_event_t *e)
{
    (void)e;
    board_alarm_dismiss();
    if (s_alm_modal) {
        lv_obj_add_flag(s_alm_modal, LV_OBJ_FLAG_HIDDEN);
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

static void build_page_clock(lv_obj_t *tile)
{
    lv_obj_set_style_bg_color(tile, lv_color_hex(0x0B1120), 0);
    lv_obj_set_style_bg_opa(tile, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(tile, 12, 0);
    lv_obj_set_flex_flow(tile, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(tile, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    /* Top bar: Date + Battery */
    lv_obj_t *top = lv_obj_create(tile);
    lv_obj_remove_style_all(top);
    lv_obj_set_size(top, LV_PCT(100), 20);
    lv_obj_set_flex_flow(top, LV_FLEX_FLOW_ROW);
    lv_obj_set_flex_align(top, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    s_date_lbl = lv_label_create(top);
    lv_label_set_text(s_date_lbl, "Sync via BLE");
    lv_obj_set_style_text_font(s_date_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_date_lbl, lv_color_hex(0x94A3B8), 0);

    s_bat_lbl = lv_label_create(top);
    lv_label_set_text(s_bat_lbl, "BAT --%");
    lv_obj_set_style_text_font(s_bat_lbl, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(s_bat_lbl, lv_color_hex(0x34D399), 0);

    /* Big Clock */
    s_clock_lbl = lv_label_create(tile);
    lv_label_set_text(s_clock_lbl, "--:--");
    lv_obj_set_style_text_font(s_clock_lbl, &lv_font_montserrat_48, 0);
    lv_obj_set_style_text_color(s_clock_lbl, lv_color_hex(0xF8FAFC), 0);

    /* Alarm Card */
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
    if (board_alarm_get().enabled) {
        lv_obj_add_state(s_alm_sw, LV_STATE_CHECKED);
    }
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

    /* Brightness + Reset BLE compact row */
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

    add_page_dots(tile, 1);
}

/* ---------- Page 3: AI Mini-Bot Face (Phase 3 preview) ---------- */

static void build_page_bot(lv_obj_t *tile)
{
    lv_obj_set_style_bg_color(tile, lv_color_hex(0x050814), 0);
    lv_obj_set_style_bg_opa(tile, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(tile, 16, 0);
    lv_obj_set_flex_flow(tile, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(tile, LV_FLEX_ALIGN_SPACE_BETWEEN, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);

    lv_obj_t *hdr = lv_label_create(tile);
    lv_label_set_text(hdr, "AI Mini-Bot");
    lv_obj_set_style_text_font(hdr, &lv_font_montserrat_16, 0);
    lv_obj_set_style_text_color(hdr, lv_color_hex(0x38BDF8), 0);

    /* Robot eyes container */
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

    lv_obj_t *sub = lv_label_create(tile);
    lv_label_set_text(sub, "Phase 3: Wi-Fi + Voice AI\n(Dual Mic ES7210 + ES8311)");
    lv_obj_set_style_text_align(sub, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_style_text_font(sub, &lv_font_montserrat_12, 0);
    lv_obj_set_style_text_color(sub, lv_color_hex(0x64748B), 0);

    add_page_dots(tile, 2);
}

/* ---------- Periodic UI refresh & robot blink timer ---------- */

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

    if (ble_dirty && s_badge_pill && s_badge_lbl) {
        switch (st) {
        case BLE_AGENT_STATE_HID_READY:
            lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0x10B981), 0);
            lv_label_set_text(s_badge_lbl, "HID OK");
            break;
        case BLE_AGENT_STATE_CONNECTED:
            lv_obj_set_style_bg_color(s_badge_pill, lv_color_hex(0x2563EB), 0);
            lv_label_set_text(s_badge_lbl, "PAIRED");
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

    /* Update real RTC clock, battery, and alarm ringing state */
    if (tick_100ms % 5 == 0) {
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
    lv_obj_t *t2 = lv_tileview_add_tile(s_tileview, 2, 0, LV_DIR_LEFT);

    build_page_agent(t0);
    build_page_clock(t1);
    build_page_bot(t2);

    /* Fullscreen Alarm Ringing Modal Overlay (hidden by default) */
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

    lv_timer_create(ui_refresh_timer_cb, 100, NULL);
}
