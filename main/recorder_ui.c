#include "recorder_ui.h"

#include <stdio.h>
#include <string.h>

#include "badge_image.h"
#include "cheer_image.h"
#include "lvgl.h"

#define REC_UI_W 240
#define REC_UI_H 320

#define REC_COL_BG lv_color_hex(0x0B0E14)
#define REC_COL_CARD lv_color_hex(0x161B24)
#define REC_COL_BORDER lv_color_hex(0x283142)
#define REC_COL_TEXT lv_color_hex(0xF3F6FA)
#define REC_COL_DIM lv_color_hex(0x8A94A6)
#define REC_COL_RED lv_color_hex(0xEF4444)
#define REC_COL_AMBER lv_color_hex(0xF59E0B)
#define REC_COL_GREEN lv_color_hex(0x22C55E)
#define REC_COL_BLUE lv_color_hex(0x38BDF8)

static lv_obj_t *s_screen;
static lv_obj_t *s_ble_label;
static lv_obj_t *s_bat_label;
static lv_obj_t *s_mode_pill;
static lv_obj_t *s_mode_label;
static lv_obj_t *s_timer_label;
static lv_obj_t *s_session_label;
static lv_obj_t *s_level_label;
static lv_obj_t *s_level_bar;
static lv_obj_t *s_buf_label;
static lv_obj_t *s_buf_bar;
static lv_obj_t *s_info_label;
static lv_obj_t *s_hint_label;

static lv_obj_t *s_badge_overlay;
static lv_obj_t *s_badge_ble_dot;
static lv_obj_t *s_badge_bat_label;
static lv_obj_t *s_cheer_overlay;
static lv_obj_t *s_weekly_overlay;
static lv_obj_t *s_weekly_total_label;
static lv_obj_t *s_weekly_peak_label;
static lv_obj_t *s_note_overlay;
static lv_obj_t *s_note_title_label;
static lv_obj_t *s_note_body_label;
static lv_obj_t *s_muyu_toast;
static lv_obj_t *s_muyu_ripple;
static lv_obj_t *s_muyu_body;
static lv_obj_t *s_muyu_mallet;
static lv_obj_t *s_muyu_plus_one;
static lv_obj_t *s_muyu_label;
static uint32_t s_prev_muyu_tap_seq;
static lv_obj_t *s_passkey_overlay;
static lv_obj_t *s_passkey_code_label;
static lv_obj_t *s_unpair_overlay;

static bool s_initialized;
static recorder_ui_snapshot_t s_prev;
static bool s_have_prev;

static void muyu_anim_set_y(void *obj, int32_t v)
{
    lv_obj_set_y((lv_obj_t *)obj, v);
}

static void muyu_anim_set_text_opa(void *obj, int32_t v)
{
    lv_obj_set_style_text_opa((lv_obj_t *)obj, (lv_opa_t)v, LV_PART_MAIN);
}

static void muyu_anim_set_border_opa(void *obj, int32_t v)
{
    lv_obj_set_style_border_opa((lv_obj_t *)obj, (lv_opa_t)v, LV_PART_MAIN);
}

static void muyu_anim_set_ripple_scale(void *obj, int32_t v)
{
    lv_obj_t *ring = (lv_obj_t *)obj;
    int32_t w = 64 + v;
    int32_t h = 44 + (v * 2) / 3;
    lv_obj_set_size(ring, w, h);
    lv_obj_set_pos(ring, (192 - w) / 2, 92 - h / 2);
}

static void muyu_play_tap_animation(void)
{
    lv_anim_t a;

    /* 1. Floating "+1" rising and fading */
    lv_anim_delete(s_muyu_plus_one, NULL);
    lv_obj_set_y(s_muyu_plus_one, 44);
    lv_obj_set_style_text_opa(s_muyu_plus_one, LV_OPA_COVER, LV_PART_MAIN);

    lv_anim_init(&a);
    lv_anim_set_var(&a, s_muyu_plus_one);
    lv_anim_set_values(&a, 44, 4);
    lv_anim_set_duration(&a, 550);
    lv_anim_set_path_cb(&a, lv_anim_path_ease_out);
    lv_anim_set_exec_cb(&a, muyu_anim_set_y);
    lv_anim_start(&a);

    lv_anim_init(&a);
    lv_anim_set_var(&a, s_muyu_plus_one);
    lv_anim_set_values(&a, LV_OPA_COVER, LV_OPA_TRANSP);
    lv_anim_set_delay(&a, 180);
    lv_anim_set_duration(&a, 370);
    lv_anim_set_exec_cb(&a, muyu_anim_set_text_opa);
    lv_anim_start(&a);

    /* 2. Wooden fish bounce down & spring back */
    lv_anim_delete(s_muyu_body, NULL);
    lv_anim_init(&a);
    lv_anim_set_var(&a, s_muyu_body);
    lv_anim_set_values(&a, 62, 69);
    lv_anim_set_duration(&a, 75);
    lv_anim_set_reverse_duration(&a, 130);
    lv_anim_set_path_cb(&a, lv_anim_path_ease_out);
    lv_anim_set_exec_cb(&a, muyu_anim_set_y);
    lv_anim_start(&a);

    /* 3. Wooden mallet strike down & rebound */
    lv_anim_delete(s_muyu_mallet, NULL);
    lv_anim_init(&a);
    lv_anim_set_var(&a, s_muyu_mallet);
    lv_anim_set_values(&a, 36, 54);
    lv_anim_set_duration(&a, 65);
    lv_anim_set_reverse_duration(&a, 150);
    lv_anim_set_path_cb(&a, lv_anim_path_ease_out);
    lv_anim_set_exec_cb(&a, muyu_anim_set_y);
    lv_anim_start(&a);

    /* 4. Golden impact ripple expanding & fading */
    lv_anim_delete(s_muyu_ripple, NULL);
    lv_anim_init(&a);
    lv_anim_set_var(&a, s_muyu_ripple);
    lv_anim_set_values(&a, 0, 62);
    lv_anim_set_duration(&a, 380);
    lv_anim_set_path_cb(&a, lv_anim_path_ease_out);
    lv_anim_set_exec_cb(&a, muyu_anim_set_ripple_scale);
    lv_anim_start(&a);

    lv_anim_init(&a);
    lv_anim_set_var(&a, s_muyu_ripple);
    lv_anim_set_values(&a, 220, 0);
    lv_anim_set_duration(&a, 380);
    lv_anim_set_exec_cb(&a, muyu_anim_set_border_opa);
    lv_anim_start(&a);
}

static lv_obj_t *recorder_make_card(lv_obj_t *parent, int x, int y, int w, int h)
{
    lv_obj_t *obj = lv_obj_create(parent);
    lv_obj_set_pos(obj, x, y);
    lv_obj_set_size(obj, w, h);
    lv_obj_set_style_bg_color(obj, REC_COL_CARD, LV_PART_MAIN);
    lv_obj_set_style_bg_opa(obj, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_border_color(obj, REC_COL_BORDER, LV_PART_MAIN);
    lv_obj_set_style_border_width(obj, 1, LV_PART_MAIN);
    lv_obj_set_style_radius(obj, 8, LV_PART_MAIN);
    lv_obj_set_style_pad_all(obj, 6, LV_PART_MAIN);
    lv_obj_set_scrollable(obj, false);
    return obj;
}

void recorder_ui_init(void)
{
    lv_obj_t *level_card;
    lv_obj_t *telem_card;
    lv_obj_t *passkey_title;
    lv_obj_t *passkey_hint;
    lv_obj_t *unpair_title;
    lv_obj_t *unpair_hint;

    if (s_initialized) {
        return;
    }

    s_screen = lv_obj_create(NULL);
    lv_obj_set_size(s_screen, REC_UI_W, REC_UI_H);
    lv_obj_set_style_bg_color(s_screen, REC_COL_BG, LV_PART_MAIN);
    lv_obj_set_style_bg_opa(s_screen, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_screen, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_screen, false);

    /* Top status bar */
    s_ble_label = lv_label_create(s_screen);
    lv_obj_set_pos(s_ble_label, 10, 8);
    lv_obj_set_style_text_font(s_ble_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_ble_label, REC_COL_DIM, LV_PART_MAIN);
    lv_label_set_text(s_ble_label, "BLE:OFFLINE");

    s_bat_label = lv_label_create(s_screen);
    lv_obj_set_pos(s_bat_label, 150, 8);
    lv_obj_set_width(s_bat_label, 80);
    lv_obj_set_style_text_font(s_bat_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_bat_label, REC_COL_DIM, LV_PART_MAIN);
    lv_obj_set_style_text_align(s_bat_label, LV_TEXT_ALIGN_RIGHT, LV_PART_MAIN);
    lv_label_set_text(s_bat_label, "BAT --%");

    /* Mode pill */
    s_mode_pill = lv_obj_create(s_screen);
    lv_obj_set_pos(s_mode_pill, 20, 36);
    lv_obj_set_size(s_mode_pill, 200, 36);
    lv_obj_set_style_bg_color(s_mode_pill, REC_COL_CARD, LV_PART_MAIN);
    lv_obj_set_style_bg_opa(s_mode_pill, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_mode_pill, 1, LV_PART_MAIN);
    lv_obj_set_style_border_color(s_mode_pill, REC_COL_BORDER, LV_PART_MAIN);
    lv_obj_set_style_radius(s_mode_pill, 18, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_mode_pill, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_mode_pill, false);

    s_mode_label = lv_label_create(s_mode_pill);
    lv_obj_center(s_mode_label);
    lv_obj_set_style_text_font(s_mode_label, &lv_font_montserrat_20, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_mode_label, REC_COL_TEXT, LV_PART_MAIN);
    lv_label_set_text(s_mode_label, "OFFLINE");

    /* Large elapsed timer MM:SS */
    s_timer_label = lv_label_create(s_screen);
    lv_obj_set_pos(s_timer_label, 10, 82);
    lv_obj_set_width(s_timer_label, 220);
    lv_obj_set_style_text_font(s_timer_label, &lv_font_unscii_16, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_timer_label, REC_COL_TEXT, LV_PART_MAIN);
    lv_obj_set_style_text_align(s_timer_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(s_timer_label, "00:00");

    s_session_label = lv_label_create(s_screen);
    lv_obj_set_pos(s_session_label, 10, 106);
    lv_obj_set_width(s_session_label, 220);
    lv_obj_set_style_text_font(s_session_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_session_label, REC_COL_DIM, LV_PART_MAIN);
    lv_obj_set_style_text_align(s_session_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(s_session_label, "SES #0  MARKS: 0");

    /* Audio level meter card */
    level_card = recorder_make_card(s_screen, 10, 130, 220, 50);
    s_level_label = lv_label_create(level_card);
    lv_obj_set_pos(s_level_label, 2, 0);
    lv_obj_set_style_text_font(s_level_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_level_label, REC_COL_TEXT, LV_PART_MAIN);
    lv_label_set_text(s_level_label, "MIC LEVEL: 0%");

    s_level_bar = lv_bar_create(level_card);
    lv_obj_set_pos(s_level_bar, 2, 22);
    lv_obj_set_size(s_level_bar, 202, 12);
    lv_bar_set_range(s_level_bar, 0, 100);
    lv_bar_set_value(s_level_bar, 0, LV_ANIM_OFF);
    lv_obj_set_style_bg_color(s_level_bar, REC_COL_BG, LV_PART_MAIN);
    lv_obj_set_style_bg_color(s_level_bar, REC_COL_GREEN, LV_PART_INDICATOR);
    lv_obj_set_style_radius(s_level_bar, 4, LV_PART_MAIN);
    lv_obj_set_style_radius(s_level_bar, 4, LV_PART_INDICATOR);

    /* Buffer & ACK telemetry card */
    telem_card = recorder_make_card(s_screen, 10, 188, 220, 96);
    s_buf_label = lv_label_create(telem_card);
    lv_obj_set_pos(s_buf_label, 2, 0);
    lv_obj_set_style_text_font(s_buf_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_buf_label, REC_COL_TEXT, LV_PART_MAIN);
    lv_label_set_text(s_buf_label, "BUF: 0%  DROP: 0");

    s_buf_bar = lv_bar_create(telem_card);
    lv_obj_set_pos(s_buf_bar, 2, 20);
    lv_obj_set_size(s_buf_bar, 202, 10);
    lv_bar_set_range(s_buf_bar, 0, 100);
    lv_bar_set_value(s_buf_bar, 0, LV_ANIM_OFF);
    lv_obj_set_style_bg_color(s_buf_bar, REC_COL_BG, LV_PART_MAIN);
    lv_obj_set_style_bg_color(s_buf_bar, REC_COL_BLUE, LV_PART_INDICATOR);
    lv_obj_set_style_radius(s_buf_bar, 4, LV_PART_MAIN);
    lv_obj_set_style_radius(s_buf_bar, 4, LV_PART_INDICATOR);

    s_info_label = lv_label_create(telem_card);
    lv_obj_set_pos(s_info_label, 2, 36);
    lv_obj_set_width(s_info_label, 202);
    lv_label_set_long_mode(s_info_label, LV_LABEL_LONG_DOT);
    lv_obj_set_style_text_font(s_info_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_info_label, REC_COL_DIM, LV_PART_MAIN);
    lv_label_set_text(s_info_label, "Waiting for BLE");

    /* Bottom button hints */
    s_hint_label = lv_label_create(s_screen);
    lv_obj_set_pos(s_hint_label, 4, 294);
    lv_obj_set_width(s_hint_label, 232);
    lv_obj_set_style_text_font(s_hint_label, &lv_font_unscii_8, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_hint_label, REC_COL_DIM, LV_PART_MAIN);
    lv_obj_set_style_text_align(s_hint_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(s_hint_label, "OK:REC  UP:PAUSE  DN:MARK");

    /* Badge standby overlay (240x320 ByteDance e-badge + translucent BLE/battery pill) */
    s_badge_overlay = lv_obj_create(s_screen);
    lv_obj_set_pos(s_badge_overlay, 0, 0);
    lv_obj_set_size(s_badge_overlay, REC_UI_W, REC_UI_H);
    lv_obj_set_style_bg_opa(s_badge_overlay, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_badge_overlay, 0, LV_PART_MAIN);
    lv_obj_set_style_radius(s_badge_overlay, 0, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_badge_overlay, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_badge_overlay, false);

    {
        lv_obj_t *badge_img = lv_image_create(s_badge_overlay);
        lv_image_set_src(badge_img, &g_badge_image);
        lv_obj_set_pos(badge_img, 0, 0);

        lv_obj_t *pill = lv_obj_create(s_badge_overlay);
        lv_obj_set_pos(pill, 136, 6);
        lv_obj_set_size(pill, 98, 24);
        lv_obj_set_style_bg_color(pill, REC_COL_BG, LV_PART_MAIN);
        lv_obj_set_style_bg_opa(pill, LV_OPA_80, LV_PART_MAIN);
        lv_obj_set_style_border_color(pill, REC_COL_BORDER, LV_PART_MAIN);
        lv_obj_set_style_border_width(pill, 1, LV_PART_MAIN);
        lv_obj_set_style_radius(pill, 12, LV_PART_MAIN);
        lv_obj_set_style_pad_all(pill, 0, LV_PART_MAIN);
        lv_obj_set_scrollable(pill, false);

        s_badge_ble_dot = lv_obj_create(pill);
        lv_obj_set_pos(s_badge_ble_dot, 8, 7);
        lv_obj_set_size(s_badge_ble_dot, 8, 8);
        lv_obj_set_style_bg_color(s_badge_ble_dot, REC_COL_DIM, LV_PART_MAIN);
        lv_obj_set_style_bg_opa(s_badge_ble_dot, LV_OPA_COVER, LV_PART_MAIN);
        lv_obj_set_style_border_width(s_badge_ble_dot, 0, LV_PART_MAIN);
        lv_obj_set_style_radius(s_badge_ble_dot, 4, LV_PART_MAIN);

        s_badge_bat_label = lv_label_create(pill);
        lv_obj_set_pos(s_badge_bat_label, 20, 3);
        lv_obj_set_width(s_badge_bat_label, 70);
        lv_obj_set_style_text_font(s_badge_bat_label, &lv_font_montserrat_14, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_badge_bat_label, REC_COL_TEXT, LV_PART_MAIN);
        lv_obj_set_style_text_align(s_badge_bat_label, LV_TEXT_ALIGN_RIGHT, LV_PART_MAIN);
        lv_label_set_text(s_badge_bat_label, "BAT--%");
    }

    /* Cheer wallpaper overlay (240x320 smiling child on swing, shown 5s on coast Wi-Fi) */
    s_cheer_overlay = lv_obj_create(s_screen);
    lv_obj_set_pos(s_cheer_overlay, 0, 0);
    lv_obj_set_size(s_cheer_overlay, REC_UI_W, REC_UI_H);
    lv_obj_set_style_bg_opa(s_cheer_overlay, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_cheer_overlay, 0, LV_PART_MAIN);
    lv_obj_set_style_radius(s_cheer_overlay, 0, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_cheer_overlay, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_cheer_overlay, false);
    {
        lv_obj_t *cheer_img = lv_image_create(s_cheer_overlay);
        lv_image_set_src(cheer_img, &g_cheer_image);
        lv_obj_set_pos(cheer_img, 0, 0);
    }
    lv_obj_set_hidden(s_cheer_overlay, true);

    /* Monday 10:00 weekly wooden-fish easter-egg overlay */
    s_weekly_overlay = lv_obj_create(s_screen);
    lv_obj_set_pos(s_weekly_overlay, 14, 52);
    lv_obj_set_size(s_weekly_overlay, 212, 216);
    lv_obj_set_style_bg_color(s_weekly_overlay, REC_COL_BG, LV_PART_MAIN);
    lv_obj_set_style_bg_opa(s_weekly_overlay, LV_OPA_90, LV_PART_MAIN);
    lv_obj_set_style_border_color(s_weekly_overlay, REC_COL_AMBER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_weekly_overlay, 2, LV_PART_MAIN);
    lv_obj_set_style_radius(s_weekly_overlay, 18, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_weekly_overlay, 12, LV_PART_MAIN);
    lv_obj_set_scrollable(s_weekly_overlay, false);
    {
        lv_obj_t *title = lv_label_create(s_weekly_overlay);
        lv_obj_set_pos(title, 0, 4);
        lv_obj_set_width(title, 184);
        lv_obj_set_style_text_font(title, &lv_font_montserrat_20, LV_PART_MAIN);
        lv_obj_set_style_text_color(title, REC_COL_AMBER, LV_PART_MAIN);
        lv_obj_set_style_text_align(title, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
        lv_label_set_text(title, "WEEKLY MUYU");

        s_weekly_total_label = lv_label_create(s_weekly_overlay);
        lv_obj_set_pos(s_weekly_total_label, 0, 46);
        lv_obj_set_width(s_weekly_total_label, 184);
        lv_obj_set_style_text_font(s_weekly_total_label, &lv_font_montserrat_20, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_weekly_total_label, REC_COL_TEXT, LV_PART_MAIN);
        lv_obj_set_style_text_align(s_weekly_total_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
        lv_label_set_text(s_weekly_total_label, "LAST WK: 0");

        s_weekly_peak_label = lv_label_create(s_weekly_overlay);
        lv_obj_set_pos(s_weekly_peak_label, 0, 84);
        lv_obj_set_width(s_weekly_peak_label, 184);
        lv_obj_set_style_text_font(s_weekly_peak_label, &lv_font_montserrat_14, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_weekly_peak_label, REC_COL_GREEN, LV_PART_MAIN);
        lv_obj_set_style_text_align(s_weekly_peak_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
        lv_label_set_text(s_weekly_peak_label, "PEAK: --");

        lv_obj_t *msg = lv_label_create(s_weekly_overlay);
        lv_obj_set_pos(msg, 0, 128);
        lv_obj_set_width(msg, 184);
        lv_obj_set_style_text_font(msg, &lv_font_montserrat_14, LV_PART_MAIN);
        lv_obj_set_style_text_color(msg, REC_COL_TEXT, LV_PART_MAIN);
        lv_obj_set_style_text_align(msg, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
        lv_label_set_text(msg, "NEW WEEK!\nLESS ANXIETY :)");
    }
    lv_obj_set_hidden(s_weekly_overlay, true);

    /* Group message result overlay (shown 5s when phone sends note/ack) */
    s_note_overlay = lv_obj_create(s_screen);
    lv_obj_set_pos(s_note_overlay, 16, 86);
    lv_obj_set_size(s_note_overlay, 208, 148);
    lv_obj_set_style_bg_color(s_note_overlay, REC_COL_BG, LV_PART_MAIN);
    lv_obj_set_style_bg_opa(s_note_overlay, LV_OPA_90, LV_PART_MAIN);
    lv_obj_set_style_border_color(s_note_overlay, REC_COL_GREEN, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_note_overlay, 2, LV_PART_MAIN);
    lv_obj_set_style_radius(s_note_overlay, 16, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_note_overlay, 12, LV_PART_MAIN);
    lv_obj_set_scrollable(s_note_overlay, false);
    {
        s_note_title_label = lv_label_create(s_note_overlay);
        lv_obj_set_pos(s_note_title_label, 0, 8);
        lv_obj_set_width(s_note_title_label, 180);
        lv_obj_set_style_text_font(s_note_title_label, &lv_font_montserrat_20, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_note_title_label, REC_COL_GREEN, LV_PART_MAIN);
        lv_obj_set_style_text_align(s_note_title_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
        lv_label_set_text(s_note_title_label, "SENT OK!");

        s_note_body_label = lv_label_create(s_note_overlay);
        lv_obj_set_pos(s_note_body_label, 0, 48);
        lv_obj_set_width(s_note_body_label, 180);
        lv_label_set_long_mode(s_note_body_label, LV_LABEL_LONG_WRAP);
        lv_obj_set_style_text_font(s_note_body_label, &lv_font_montserrat_14, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_note_body_label, REC_COL_TEXT, LV_PART_MAIN);
        lv_obj_set_style_text_align(s_note_body_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
        lv_label_set_text(s_note_body_label, "Feishu group updated");
    }
    lv_obj_set_hidden(s_note_overlay, true);

    /* Wooden-fish (Muyu) animated overlay with knock + floating "+1" */
    s_muyu_toast = lv_obj_create(s_screen);
    lv_obj_set_pos(s_muyu_toast, 24, 132);
    lv_obj_set_size(s_muyu_toast, 192, 174);
    lv_obj_set_style_bg_color(s_muyu_toast, REC_COL_BG, LV_PART_MAIN);
    lv_obj_set_style_bg_opa(s_muyu_toast, LV_OPA_80, LV_PART_MAIN);
    lv_obj_set_style_border_color(s_muyu_toast, REC_COL_AMBER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_muyu_toast, 2, LV_PART_MAIN);
    lv_obj_set_style_radius(s_muyu_toast, 18, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_muyu_toast, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_muyu_toast, false);

    /* Golden ripple ring behind wooden fish */
    s_muyu_ripple = lv_obj_create(s_muyu_toast);
    lv_obj_set_pos(s_muyu_ripple, 64, 70);
    lv_obj_set_size(s_muyu_ripple, 64, 44);
    lv_obj_set_style_bg_opa(s_muyu_ripple, LV_OPA_TRANSP, LV_PART_MAIN);
    lv_obj_set_style_border_color(s_muyu_ripple, REC_COL_AMBER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_muyu_ripple, 2, LV_PART_MAIN);
    lv_obj_set_style_border_opa(s_muyu_ripple, LV_OPA_TRANSP, LV_PART_MAIN);
    lv_obj_set_style_radius(s_muyu_ripple, LV_RADIUS_CIRCLE, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_muyu_ripple, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_muyu_ripple, false);

    /* Wooden fish body */
    s_muyu_body = lv_obj_create(s_muyu_toast);
    lv_obj_set_pos(s_muyu_body, 50, 62);
    lv_obj_set_size(s_muyu_body, 92, 62);
    lv_obj_set_style_bg_color(s_muyu_body, lv_color_hex(0x9A541C), LV_PART_MAIN);
    lv_obj_set_style_bg_opa(s_muyu_body, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_border_color(s_muyu_body, lv_color_hex(0xEAB308), LV_PART_MAIN);
    lv_obj_set_style_border_width(s_muyu_body, 2, LV_PART_MAIN);
    lv_obj_set_style_radius(s_muyu_body, 30, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_muyu_body, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_muyu_body, false);
    {
        /* Sound slit + carved eye hole on wooden fish */
        lv_obj_t *slit = lv_obj_create(s_muyu_body);
        lv_obj_set_pos(slit, 10, 32);
        lv_obj_set_size(slit, 48, 8);
        lv_obj_set_style_bg_color(slit, lv_color_hex(0x3B1D08), LV_PART_MAIN);
        lv_obj_set_style_bg_opa(slit, LV_OPA_COVER, LV_PART_MAIN);
        lv_obj_set_style_border_width(slit, 0, LV_PART_MAIN);
        lv_obj_set_style_radius(slit, 4, LV_PART_MAIN);

        lv_obj_t *eye = lv_obj_create(s_muyu_body);
        lv_obj_set_pos(eye, 56, 28);
        lv_obj_set_size(eye, 14, 14);
        lv_obj_set_style_bg_color(eye, lv_color_hex(0x3B1D08), LV_PART_MAIN);
        lv_obj_set_style_bg_opa(eye, LV_OPA_COVER, LV_PART_MAIN);
        lv_obj_set_style_border_color(eye, lv_color_hex(0xF59E0B), LV_PART_MAIN);
        lv_obj_set_style_border_width(eye, 1, LV_PART_MAIN);
        lv_obj_set_style_radius(eye, 7, LV_PART_MAIN);
    }

    /* Wooden mallet (stick + head) */
    s_muyu_mallet = lv_obj_create(s_muyu_toast);
    lv_obj_set_pos(s_muyu_mallet, 114, 36);
    lv_obj_set_size(s_muyu_mallet, 62, 20);
    lv_obj_set_style_bg_opa(s_muyu_mallet, LV_OPA_TRANSP, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_muyu_mallet, 0, LV_PART_MAIN);
    lv_obj_set_style_pad_all(s_muyu_mallet, 0, LV_PART_MAIN);
    lv_obj_set_scrollable(s_muyu_mallet, false);
    {
        lv_obj_t *stick = lv_obj_create(s_muyu_mallet);
        lv_obj_set_pos(stick, 14, 7);
        lv_obj_set_size(stick, 46, 6);
        lv_obj_set_style_bg_color(stick, lv_color_hex(0xC86D2F), LV_PART_MAIN);
        lv_obj_set_style_bg_opa(stick, LV_OPA_COVER, LV_PART_MAIN);
        lv_obj_set_style_border_width(stick, 0, LV_PART_MAIN);
        lv_obj_set_style_radius(stick, 3, LV_PART_MAIN);

        lv_obj_t *head = lv_obj_create(s_muyu_mallet);
        lv_obj_set_pos(head, 0, 1);
        lv_obj_set_size(head, 18, 18);
        lv_obj_set_style_bg_color(head, lv_color_hex(0xFDE68A), LV_PART_MAIN);
        lv_obj_set_style_bg_opa(head, LV_OPA_COVER, LV_PART_MAIN);
        lv_obj_set_style_border_color(head, lv_color_hex(0xD97706), LV_PART_MAIN);
        lv_obj_set_style_border_width(head, 2, LV_PART_MAIN);
        lv_obj_set_style_radius(head, 9, LV_PART_MAIN);
    }

    /* Floating "+1" merit text */
    s_muyu_plus_one = lv_label_create(s_muyu_toast);
    lv_obj_set_pos(s_muyu_plus_one, 0, 44);
    lv_obj_set_width(s_muyu_plus_one, 192);
    lv_obj_set_style_text_font(s_muyu_plus_one, &lv_font_montserrat_20, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_muyu_plus_one, lv_color_hex(0xFBBF24), LV_PART_MAIN);
    lv_obj_set_style_text_align(s_muyu_plus_one, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(s_muyu_plus_one, "+1");

    /* Bottom total counter */
    s_muyu_label = lv_label_create(s_muyu_toast);
    lv_obj_set_pos(s_muyu_label, 0, 140);
    lv_obj_set_width(s_muyu_label, 192);
    lv_obj_set_style_text_font(s_muyu_label, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_muyu_label, REC_COL_AMBER, LV_PART_MAIN);
    lv_obj_set_style_text_align(s_muyu_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(s_muyu_label, "MERIT: 0");
    lv_obj_set_hidden(s_muyu_toast, true);

    /* Passkey overlay */
    s_passkey_overlay = recorder_make_card(s_screen, 16, 72, 208, 150);
    lv_obj_set_style_border_color(s_passkey_overlay, REC_COL_BLUE, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_passkey_overlay, 2, LV_PART_MAIN);

    passkey_title = lv_label_create(s_passkey_overlay);
    lv_obj_set_pos(passkey_title, 0, 14);
    lv_obj_set_width(passkey_title, 192);
    lv_obj_set_style_text_font(passkey_title, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(passkey_title, REC_COL_BLUE, LV_PART_MAIN);
    lv_obj_set_style_text_align(passkey_title, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(passkey_title, "PAIRING PASSKEY");

    s_passkey_code_label = lv_label_create(s_passkey_overlay);
    lv_obj_set_pos(s_passkey_code_label, 0, 56);
    lv_obj_set_width(s_passkey_code_label, 192);
    lv_obj_set_style_text_font(s_passkey_code_label, &lv_font_unscii_16, LV_PART_MAIN);
    lv_obj_set_style_text_color(s_passkey_code_label, REC_COL_TEXT, LV_PART_MAIN);
    lv_obj_set_style_text_align(s_passkey_code_label, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(s_passkey_code_label, "000 000");

    passkey_hint = lv_label_create(s_passkey_overlay);
    lv_obj_set_pos(passkey_hint, 0, 102);
    lv_obj_set_width(passkey_hint, 192);
    lv_obj_set_style_text_font(passkey_hint, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(passkey_hint, REC_COL_DIM, LV_PART_MAIN);
    lv_obj_set_style_text_align(passkey_hint, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(passkey_hint, "Enter on phone");
    lv_obj_set_hidden(s_passkey_overlay, true);

    /* Unpair confirmation overlay */
    s_unpair_overlay = recorder_make_card(s_screen, 16, 86, 208, 128);
    lv_obj_set_style_border_color(s_unpair_overlay, REC_COL_AMBER, LV_PART_MAIN);
    lv_obj_set_style_border_width(s_unpair_overlay, 2, LV_PART_MAIN);

    unpair_title = lv_label_create(s_unpair_overlay);
    lv_obj_set_pos(unpair_title, 0, 18);
    lv_obj_set_width(unpair_title, 192);
    lv_obj_set_style_text_font(unpair_title, &lv_font_montserrat_20, LV_PART_MAIN);
    lv_obj_set_style_text_color(unpair_title, REC_COL_AMBER, LV_PART_MAIN);
    lv_obj_set_style_text_align(unpair_title, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(unpair_title, "UNPAIR BLE?");

    unpair_hint = lv_label_create(s_unpair_overlay);
    lv_obj_set_pos(unpair_hint, 0, 62);
    lv_obj_set_width(unpair_hint, 192);
    lv_obj_set_style_text_font(unpair_hint, &lv_font_montserrat_14, LV_PART_MAIN);
    lv_obj_set_style_text_color(unpair_hint, REC_COL_TEXT, LV_PART_MAIN);
    lv_obj_set_style_text_align(unpair_hint, LV_TEXT_ALIGN_CENTER, LV_PART_MAIN);
    lv_label_set_text(unpair_hint, "OK: Clear Bonds\nUP/DN: Cancel");
    lv_obj_set_hidden(s_unpair_overlay, true);

    lv_screen_load(s_screen);
    s_initialized = true;
    s_have_prev = false;
}

void recorder_ui_render(const recorder_ui_snapshot_t *snapshot)
{
    char buf[160];
    uint32_t total_sec;
    uint32_t mins;
    uint32_t secs;

    if (!s_initialized) {
        recorder_ui_init();
    }
    if (snapshot == NULL) {
        return;
    }
    if (s_have_prev && memcmp(&s_prev, snapshot, sizeof(*snapshot)) == 0) {
        return;
    }

    /* BLE badge */
    if (!snapshot->ble_connected) {
        lv_label_set_text(s_ble_label, "BLE:OFFLINE");
        lv_obj_set_style_text_color(s_ble_label, REC_COL_DIM, LV_PART_MAIN);
    } else if (!snapshot->ble_secure) {
        lv_label_set_text(s_ble_label, "BLE:PAIRING");
        lv_obj_set_style_text_color(s_ble_label, REC_COL_AMBER, LV_PART_MAIN);
    } else if (snapshot->audio_subscribed) {
        lv_label_set_text(s_ble_label, "BLE:SEC+AUD");
        lv_obj_set_style_text_color(s_ble_label, REC_COL_GREEN, LV_PART_MAIN);
    } else {
        lv_label_set_text(s_ble_label, "BLE:SEC");
        lv_obj_set_style_text_color(s_ble_label, REC_COL_BLUE, LV_PART_MAIN);
    }

    /* Battery */
    if (snapshot->battery_available) {
        (void)snprintf(buf, sizeof(buf), "BAT %u%%", (unsigned)snapshot->battery_percent);
        lv_label_set_text(s_bat_label, buf);
        lv_obj_set_style_text_color(
            s_bat_label,
            snapshot->battery_percent <= 20U ? REC_COL_RED : REC_COL_TEXT,
            LV_PART_MAIN);
    } else {
        lv_label_set_text(s_bat_label, "BAT --%");
        lv_obj_set_style_text_color(s_bat_label, REC_COL_DIM, LV_PART_MAIN);
    }

    /* Mode pill */
    switch (snapshot->mode) {
    case RECORDER_MODE_RECORDING:
        if (snapshot->rec_mode == RECORDER_REC_MODE_TASK) {
            lv_label_set_text(s_mode_label, "VOICE TASK");
            lv_obj_set_style_bg_color(s_mode_pill, REC_COL_BLUE, LV_PART_MAIN);
            lv_obj_set_style_border_color(s_mode_pill, REC_COL_BLUE, LV_PART_MAIN);
            lv_obj_set_style_text_color(s_mode_label, REC_COL_BG, LV_PART_MAIN);
        } else {
            lv_label_set_text(s_mode_label, "REC");
            lv_obj_set_style_bg_color(s_mode_pill, REC_COL_RED, LV_PART_MAIN);
            lv_obj_set_style_border_color(s_mode_pill, REC_COL_RED, LV_PART_MAIN);
            lv_obj_set_style_text_color(s_mode_label, REC_COL_TEXT, LV_PART_MAIN);
        }
        break;
    case RECORDER_MODE_PAUSED:
        lv_label_set_text(s_mode_label, "PAUSED");
        lv_obj_set_style_bg_color(s_mode_pill, REC_COL_AMBER, LV_PART_MAIN);
        lv_obj_set_style_border_color(s_mode_pill, REC_COL_AMBER, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_mode_label, REC_COL_BG, LV_PART_MAIN);
        break;
    case RECORDER_MODE_READY:
        lv_label_set_text(s_mode_label, "READY");
        lv_obj_set_style_bg_color(s_mode_pill, REC_COL_CARD, LV_PART_MAIN);
        lv_obj_set_style_border_color(s_mode_pill, REC_COL_GREEN, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_mode_label, REC_COL_GREEN, LV_PART_MAIN);
        break;
    case RECORDER_MODE_PAIRING:
        lv_label_set_text(s_mode_label, "PAIRING");
        lv_obj_set_style_bg_color(s_mode_pill, REC_COL_CARD, LV_PART_MAIN);
        lv_obj_set_style_border_color(s_mode_pill, REC_COL_AMBER, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_mode_label, REC_COL_AMBER, LV_PART_MAIN);
        break;
    case RECORDER_MODE_ERROR:
        lv_label_set_text(s_mode_label, "ERROR");
        lv_obj_set_style_bg_color(s_mode_pill, REC_COL_CARD, LV_PART_MAIN);
        lv_obj_set_style_border_color(s_mode_pill, REC_COL_RED, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_mode_label, REC_COL_RED, LV_PART_MAIN);
        break;
    case RECORDER_MODE_OFFLINE:
    default:
        lv_label_set_text(s_mode_label, "OFFLINE");
        lv_obj_set_style_bg_color(s_mode_pill, REC_COL_CARD, LV_PART_MAIN);
        lv_obj_set_style_border_color(s_mode_pill, REC_COL_BORDER, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_mode_label, REC_COL_DIM, LV_PART_MAIN);
        break;
    }

    /* Timer MM:SS */
    total_sec = snapshot->elapsed_ms / 1000U;
    mins = (total_sec / 60U) % 100U;
    secs = total_sec % 60U;
    (void)snprintf(buf, sizeof(buf), "%02lu:%02lu", (unsigned long)mins, (unsigned long)secs);
    lv_label_set_text(s_timer_label, buf);

    /* Session & bookmarks */
    (void)snprintf(buf, sizeof(buf), "SES #%u  MARKS: %lu",
                   (unsigned)snapshot->session_id,
                   (unsigned long)snapshot->bookmark_count);
    lv_label_set_text(s_session_label, buf);

    /* Audio level meter */
    (void)snprintf(buf, sizeof(buf), "MIC LEVEL: %u%%", (unsigned)snapshot->audio_level);
    lv_label_set_text(s_level_label, buf);
    lv_bar_set_value(s_level_bar, (int32_t)snapshot->audio_level, LV_ANIM_OFF);
    lv_obj_set_style_bg_color(
        s_level_bar,
        snapshot->audio_level > 85U
            ? REC_COL_RED
            : (snapshot->audio_level > 60U ? REC_COL_AMBER : REC_COL_GREEN),
        LV_PART_INDICATOR);

    /* Buffer & drops */
    (void)snprintf(buf, sizeof(buf), "BUF: %u%%  DROP: %lu",
                   (unsigned)snapshot->buf_pct,
                   (unsigned long)snapshot->dropped_frames);
    lv_label_set_text(s_buf_label, buf);
    lv_bar_set_value(s_buf_bar, (int32_t)snapshot->buf_pct, LV_ANIM_OFF);
    lv_obj_set_style_bg_color(
        s_buf_bar,
        snapshot->buf_pct > 75U
            ? REC_COL_RED
            : (snapshot->buf_pct > 40U ? REC_COL_AMBER : REC_COL_BLUE),
        LV_PART_INDICATOR);

    /* Last ACK / Status text */
    if (snapshot->has_ack && snapshot->mode != RECORDER_MODE_RECORDING &&
        snapshot->mode != RECORDER_MODE_ERROR) {
        if (snapshot->last_ack_ok) {
            (void)snprintf(buf, sizeof(buf), "ACK OK: %s\n%s",
                           snapshot->last_ack_file[0] != '\0' ? snapshot->last_ack_file : "saved",
                           snapshot->status_text);
            lv_obj_set_style_text_color(s_info_label, REC_COL_GREEN, LV_PART_MAIN);
        } else {
            (void)snprintf(buf, sizeof(buf), "ACK ERR: %s\n%s",
                           snapshot->last_ack_error[0] != '\0' ? snapshot->last_ack_error
                                                               : "failed",
                           snapshot->status_text);
            lv_obj_set_style_text_color(s_info_label, REC_COL_RED, LV_PART_MAIN);
        }
    } else {
        (void)snprintf(buf, sizeof(buf), "FRM: %lu\n%s",
                       (unsigned long)snapshot->total_frames, snapshot->status_text);
        lv_obj_set_style_text_color(s_info_label, REC_COL_DIM, LV_PART_MAIN);
    }
    lv_label_set_text(s_info_label, buf);

    /* Hints */
    if (snapshot->unpair_confirm_open) {
        lv_label_set_text(s_hint_label, "OK:UNPAIR  UP/DN:CANCEL");
    } else if (snapshot->mode == RECORDER_MODE_ERROR) {
        lv_label_set_text(s_hint_label, "OK:CLEAR  HOLD UP:UNPAIR");
    } else if (snapshot->mode == RECORDER_MODE_RECORDING ||
               snapshot->mode == RECORDER_MODE_PAUSED) {
        if (snapshot->rec_mode == RECORDER_REC_MODE_TASK) {
            lv_label_set_text(s_hint_label, "OK/DN:STOP & SEND");
        } else {
            lv_label_set_text(s_hint_label, "OK:STOP  UP:PAUSE  DN:MARK");
        }
    } else {
        lv_label_set_text(s_hint_label, "HOLD OK:REC UP:MUYU HOLD DN:AI");
    }

    /* Badge standby overlay: default idle view; hides during REC/PAUSE/PAIR/ERROR or DN toggle */
    {
        bool show_badge = !snapshot->info_expanded &&
                          snapshot->mode != RECORDER_MODE_RECORDING &&
                          snapshot->mode != RECORDER_MODE_PAUSED &&
                          snapshot->mode != RECORDER_MODE_ERROR &&
                          !snapshot->passkey_visible &&
                          !snapshot->unpair_confirm_open;
        if (show_badge) {
            lv_color_t dot_col = REC_COL_DIM;
            if (snapshot->ble_secure && snapshot->audio_subscribed) {
                dot_col = REC_COL_GREEN;
            } else if (snapshot->ble_connected) {
                dot_col = REC_COL_AMBER;
            }
            lv_obj_set_style_bg_color(s_badge_ble_dot, dot_col, LV_PART_MAIN);
            if (snapshot->battery_available) {
                (void)snprintf(buf, sizeof(buf), "BAT %u%%", (unsigned)snapshot->battery_percent);
                lv_label_set_text(s_badge_bat_label, buf);
                lv_obj_set_style_text_color(
                    s_badge_bat_label,
                    snapshot->battery_percent <= 20U ? REC_COL_RED : REC_COL_GREEN,
                    LV_PART_MAIN);
            } else {
                lv_label_set_text(s_badge_bat_label, "BAT--%");
                lv_obj_set_style_text_color(s_badge_bat_label, REC_COL_DIM, LV_PART_MAIN);
            }
            lv_obj_set_hidden(s_badge_overlay, false);
        } else {
            lv_obj_set_hidden(s_badge_overlay, true);
        }
    }

    /* Cheer wallpaper overlay */
    if (snapshot->cheer_visible && !snapshot->passkey_visible && !snapshot->unpair_confirm_open) {
        lv_obj_set_hidden(s_cheer_overlay, false);
    } else {
        lv_obj_set_hidden(s_cheer_overlay, true);
    }

    /* Weekly wooden-fish easter-egg overlay */
    if (snapshot->weekly_visible && !snapshot->passkey_visible && !snapshot->unpair_confirm_open) {
        (void)snprintf(buf, sizeof(buf), "LAST WK: %lu", (unsigned long)snapshot->weekly_total);
        lv_label_set_text(s_weekly_total_label, buf);
        if (snapshot->weekly_total > 0U && snapshot->weekly_peak_day[0] != '\0') {
            (void)snprintf(buf, sizeof(buf), "PEAK: %s (%lu)",
                           snapshot->weekly_peak_day, (unsigned long)snapshot->weekly_peak);
        } else {
            (void)snprintf(buf, sizeof(buf), "SUPER CALM WEEK!");
        }
        lv_label_set_text(s_weekly_peak_label, buf);
        lv_obj_set_hidden(s_weekly_overlay, false);
    } else {
        lv_obj_set_hidden(s_weekly_overlay, true);
    }

    /* Group message result overlay */
    if (snapshot->note_visible && !snapshot->passkey_visible && !snapshot->unpair_confirm_open) {
        lv_color_t accent = snapshot->note_ok ? REC_COL_GREEN : REC_COL_RED;
        lv_obj_set_style_border_color(s_note_overlay, accent, LV_PART_MAIN);
        lv_obj_set_style_text_color(s_note_title_label, accent, LV_PART_MAIN);
        lv_label_set_text(s_note_title_label,
                          snapshot->note_title[0] != '\0' ? snapshot->note_title : "SENT OK!");
        lv_label_set_text(s_note_body_label,
                          snapshot->note_body[0] != '\0' ? snapshot->note_body : "Feishu group");
        lv_obj_set_hidden(s_note_overlay, false);
    } else {
        lv_obj_set_hidden(s_note_overlay, true);
    }

    /* Wooden-fish animated overlay */
    if (snapshot->muyu_visible && !snapshot->passkey_visible && !snapshot->unpair_confirm_open) {
        (void)snprintf(buf, sizeof(buf), "TODAY  #%lu", (unsigned long)snapshot->merit_count);
        lv_label_set_text(s_muyu_label, buf);
        lv_obj_set_hidden(s_muyu_toast, false);
        if (snapshot->muyu_tap_seq != s_prev_muyu_tap_seq) {
            s_prev_muyu_tap_seq = snapshot->muyu_tap_seq;
            muyu_play_tap_animation();
        }
    } else {
        lv_obj_set_hidden(s_muyu_toast, true);
    }

    /* Overlays */
    if (snapshot->passkey_visible) {
        uint32_t hi = (snapshot->passkey / 1000U) % 1000U;
        uint32_t lo = snapshot->passkey % 1000U;
        (void)snprintf(buf, sizeof(buf), "%03lu %03lu", (unsigned long)hi, (unsigned long)lo);
        lv_label_set_text(s_passkey_code_label, buf);
        lv_obj_set_hidden(s_passkey_overlay, false);
    } else {
        lv_obj_set_hidden(s_passkey_overlay, true);
    }

    if (snapshot->unpair_confirm_open && !snapshot->passkey_visible) {
        lv_obj_set_hidden(s_unpair_overlay, false);
    } else {
        lv_obj_set_hidden(s_unpair_overlay, true);
    }

    s_prev = *snapshot;
    s_have_prev = true;
}
