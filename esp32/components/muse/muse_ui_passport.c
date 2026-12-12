/* SPDX-License-Identifier: Apache-2.0 */
/* A small portrait UI for the Passport. No full-screen image or canvas
 * allocation: the vendor display port uses a single partial DMA buffer. */
#include "muse_ui.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "bsp_display.h"
#include "esp_log.h"
#include "esp_heap_caps.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_timer.h"
#include "lvgl.h"
#include "src/misc/lv_text_private.h"
#include "muse_ble.h"
#include "muse_board.h"
#include "muse_input.h"
#include "muse_link.h"
#include "muse_menu.h"
#include "muse_passport_reader.h"
#include "muse_settings.h"
#include "muse_state.h"
#include "muse_locale.h"
#include "muse_speech.h"
#include "passport_avatar.h"

enum {
    CHAT_TOP = 42,
    CHAT_BOTTOM_INSET = 4,
    CHAT_PREFERRED_BOTTOM_INSET = 12,
    CHAT_SCROLL_BOTTOM_INSET = 20,
    CHAT_AVATAR_X = 8,
    CHAT_REPLY_X = 43,
    CHAT_BUBBLE_WIDTH = 188,
    CHAT_PAD_X = 8,
    CHAT_PAD_Y = 5,
    CHAT_BUBBLE_GAP = 4,
    CHAT_LINE_SPACE = 2,
    CHAT_TEXT_WIDTH = CHAT_BUBBLE_WIDTH - CHAT_PAD_X * 2,
    CHAT_USER_BACKGROUND = 0x294863,
    CHAT_USER_TEXT = 0xffffff,
    CHAT_MUSE_BACKGROUND = 0x202023,
    THINKING_BUBBLE_WIDTH = 38,
};

static const char *TAG = "passport_ui";
static lv_obj_t *s_body;
static float s_caption_updated_at;
static char s_displayed[MUSE_PASSPORT_PAGE_CAPACITY];
static int s_last_page = -1;
static bool s_last_assistant;
static lv_obj_t *s_face, *s_face_circle, *s_reply, *s_power, *s_name, *s_clock;
static lv_obj_t *s_question, *s_thinking, *s_thinking_dots[3];
static lv_obj_t *s_scroll_track, *s_scroll_thumb;
static lv_obj_t *s_pair, *s_pair_title, *s_pair_detail;
static uint32_t s_caption_version;
static volatile bool s_dark;
static int s_preview = -1;
static int s_brightness = -1;
static bool s_ready;
static bool s_reader_visible;
static int s_reader_text_offset;
LV_FONT_DECLARE(passport_font_16);
LV_FONT_DECLARE(passport_header_14);
LV_FONT_DECLARE(passport_title_22);

static lv_obj_t *label(lv_obj_t *parent, const lv_font_t *font,
                       int x, int y, int width, int height)
{
    lv_obj_t *obj = lv_label_create(parent);
    lv_obj_set_style_text_font(obj, font, 0);
    lv_obj_set_style_text_color(obj, lv_color_hex(0xf5f2ee), 0);
    lv_obj_set_style_text_line_space(obj, CHAT_LINE_SPACE, 0);
    lv_obj_set_style_text_align(obj, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_set_size(obj, width, height);
    lv_obj_set_pos(obj, x, y);
    lv_label_set_long_mode(obj, LV_LABEL_LONG_MODE_WRAP);
    lv_label_set_text(obj, "");
    return obj;
}

static void set_text(lv_obj_t *obj, const char *text)
{
    if (strcmp(lv_label_get_text(obj), text)) lv_label_set_text(obj, text);
}

/* Older bridges may include blank lines at the end of a completed message. */
static void trim_bubble_end(char *text)
{
    size_t end = strlen(text);
    while (end && strchr(" \t\r\n", text[end - 1])) --end;
    text[end] = '\0';
}

/* Slide overlapping line windows inside a clipped viewport. */
static void scroll_y(void *obj, int32_t y)
{
    lv_obj_set_y(obj, s_reader_text_offset + y);
}

static void scroll_done(lv_anim_t *anim)
{
    (void)anim;
    set_text(s_reply, s_displayed);
    scroll_y(s_reply, 0);
}
static void show_caption(const char *text, bool reading, bool can_scroll, const muse_passport_page_t *page)
{
    int direction = can_scroll && s_last_page >= 0 && page->assistant == s_last_assistant
                  ? page->page - s_last_page : 0;
    char slide[MUSE_PASSPORT_PAGE_CAPACITY + 64];
    int line_h = lv_font_get_line_height(&passport_font_16) + CHAT_LINE_SPACE;
    lv_anim_delete(s_reply, scroll_y);
    scroll_y(s_reply, 0);
    bool animate = false;
    if (direction == 1) {
        const char *nl = strchr(s_displayed, '\n');
        // Only slide when the visible lines truly overlap (stream edits don't).
        if (nl && !strncmp(nl + 1, text, strlen(nl + 1))) {
            snprintf(slide, sizeof(slide), "%.*s\n%s", (int)(nl - s_displayed) < 63 ? (int)(nl - s_displayed) : 63, s_displayed, text);
            animate = true;
        }
    } else if (direction == -1) {
        const char *nl = strchr(text, '\n');
        if (nl && !strncmp(nl + 1, s_displayed, strlen(nl + 1))) {
            snprintf(slide, sizeof(slide), "%.*s\n%s", (int)(nl - text) < 63 ? (int)(nl - text) : 63, text, s_displayed);
            animate = true;
        }
    }
    snprintf(s_displayed, sizeof(s_displayed), "%s", text);
    s_last_page = reading ? page->page : -1;
    s_last_assistant = page->assistant;
    set_text(s_reply, animate ? slide : text);
    if (animate) {
        lv_anim_t anim;
        lv_anim_init(&anim);
        lv_anim_set_var(&anim, s_reply);
        lv_anim_set_exec_cb(&anim, scroll_y);
        lv_anim_set_values(&anim, direction > 0 ? 0 : -line_h, direction > 0 ? -line_h : 0);
        lv_anim_set_duration(&anim, 180);
        lv_anim_set_path_cb(&anim, lv_anim_path_ease_in_out);
        lv_anim_set_completed_cb(&anim, scroll_done);
        lv_anim_start(&anim);
    }
}

static void brightness(void)
{
    int pct = s_dark ? 0 : s_preview >= 0 ? s_preview : muse_settings_brightness();
    if (pct != s_brightness) {
        muse_board->set_brightness(pct);
        s_brightness = pct;
    }
}

static const char greeting_online[] = "有什么可以帮你";
static const char greeting_offline[] = "当前未连接";

static void show_thinking(bool visible, int y, int height, unsigned elapsed_ms)
{
    lv_obj_set_flag(s_thinking, LV_OBJ_FLAG_HIDDEN, !visible);
    if (!visible) return;
    lv_obj_set_pos(s_thinking, CHAT_REPLY_X, y);
    int dot_y = (height - 5) / 2;
    for (int i = 0; i < 3; ++i) {
        unsigned phase = (elapsed_ms + 900 - (unsigned)i * 125) % 900;
        unsigned lift = phase < 240 ? 4 * (120 - abs((int)phase - 120)) / 120 : 0;
        lv_obj_set_y(s_thinking_dots[i], dot_y - (int)lift);
        lv_obj_set_style_bg_opa(s_thinking_dots[i], LV_OPA_50 + lift * 25, 0);
    }
}

static void frame(lv_timer_t *timer)
{
    (void)timer;
    static bool home_started;
    static bool reader_was_on_screen;
    static bool pairing_was_on_screen;
    static bool was_recording;
    static bool was_connected;
    static int64_t home_since;
    static int64_t recording_since;
    static int64_t connected_since;
    bool asleep = muse_state_asleep();
    if (asleep != s_dark) {
        if (asleep) {
            muse_board->set_brightness(0);
            s_brightness = 0;
        }
        if (muse_board->panel_sleep) muse_board->panel_sleep(asleep);
        s_dark = asleep;
    }
    brightness();
    if (s_dark) {
        reader_was_on_screen = false;
        return;
    }
    float mode_secs;
    muse_mode_t mode = muse_state_mode(&mode_secs);
    bool home = muse_passport_reader_at_home();
    bool feedback_expired = mode == MUSE_MODE_ERROR && mode_secs >= 3.f;
    if (feedback_expired) mode = MUSE_MODE_IDLE;
    if (home && mode == MUSE_MODE_SPEAKING) mode = MUSE_MODE_IDLE;
    int64_t now_us = esp_timer_get_time();
    float now = (float)now_us / 1e6f;
    bool recording = muse_input_ptt_active() || mode == MUSE_MODE_LISTENING;
    if (recording && !was_recording) recording_since = now_us;
    was_recording = recording;
    if (recording) muse_menu_close();
    /* Keep the pairing overlay current even while settings are open. */
    bool menu = muse_menu_tick(now);
    static bool previous_menu;
    static int menu_probe;
    bool menu_changed = menu != previous_menu;
    if (menu && !previous_menu) menu_probe = 10;
    if (menu_probe && --menu_probe == 0) {
        ESP_LOGI(TAG, "menu stack free=%u heap=%u largest=%u",
                 (unsigned)uxTaskGetStackHighWaterMark(NULL),
                 (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL),
                 (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL));
    }
    previous_menu = menu;

    muse_link_state_t link = muse_link_state();
    bool connected = link == MUSE_LINK_ONLINE;
    if (connected && !was_connected) connected_since = now_us;
    was_connected = connected;
    const char *greeting = connected ? greeting_online : greeting_offline;
    muse_ble_status_t ble;
    muse_ble_status(&ble);
    bool confirm = link == MUSE_LINK_CONFIRM;
    bool pairing = confirm || ble.passkey;
    static int shown_minute = -2;
    int minute = muse_state_clock_minute();
    if (minute != shown_minute) {
        char clock[8] = "--:--";
        if ((unsigned)minute < 1440) snprintf(clock, sizeof(clock), "%02u:%02u",
                                             (unsigned)minute / 60, (unsigned)minute % 60);
        set_text(s_clock, clock);
        shown_minute = minute;
    }
    char status_caption[MUSE_CAPTION_MAX] = {0};
    muse_passport_page_t page = {0};
    bool reading = !recording && mode != MUSE_MODE_OFF
                && muse_passport_reader_page(&page);
    if (reading) {
        trim_bubble_end(page.text);
        trim_bubble_end(page.question);
    }
    const char *caption = reading ? page.text : status_caption;
    bool reader_on_screen = reading && !menu && !pairing;
    bool reader_changed = reader_on_screen != reader_was_on_screen;
    bool can_scroll = reader_on_screen && reader_was_on_screen;
    reader_was_on_screen = reader_on_screen;
    bool pairing_on_screen = pairing && !menu;
    if (menu_changed || reader_changed || pairing_on_screen != pairing_was_on_screen) {
        bsp_lvgl_hide_next_refresh();
    }
    pairing_was_on_screen = pairing_on_screen;
    bool show_question = reading && page.assistant && page.question[0];
    int question_width = 0;
    int question_height = 0;
    if (show_question) {
        lv_point_t size;
        lv_text_get_size(&size, page.question, &passport_font_16, 0, CHAT_LINE_SPACE,
                         CHAT_TEXT_WIDTH, LV_TEXT_FLAG_NONE);
        question_width = LV_CLAMP(44, size.x + 2 * CHAT_PAD_X, CHAT_BUBBLE_WIDTH);
        question_height = size.y + 2 * CHAT_PAD_Y;
    }
    bool home_visible = !reading && !menu && !pairing;
    if (home_visible && !recording && !home_started) {
        home_started = true;
        home_since = now_us;
    }
    bool changed;
    if (reading) {
        changed = strcmp(s_displayed, caption) != 0 || s_last_page != page.page
               || s_last_assistant != page.assistant;
    } else {
        if (s_reader_visible) s_caption_version = UINT32_MAX;
        changed = muse_state_caption(status_caption, sizeof(status_caption), &s_caption_version);
        if (changed) s_caption_updated_at = now;
        if (!changed) strlcpy(status_caption, s_displayed, sizeof(status_caption));
        if ((home && mode != MUSE_MODE_LISTENING && mode != MUSE_MODE_THINKING && mode != MUSE_MODE_ERROR) || feedback_expired
            || (mode == MUSE_MODE_THINKING && now - s_caption_updated_at >= 3.f)) {
            status_caption[0] = 0;
            changed = s_displayed[0] != 0;
        }
    }
    if (recording) {
        caption = "松手发送";
        changed = strcmp(s_displayed, caption) != 0;
    } else if (!reading && mode == MUSE_MODE_IDLE
        && (!caption[0] || home || feedback_expired || now - s_caption_updated_at >= 3.f
            || !strcmp(caption, greeting_online) || !strcmp(caption, greeting_offline))) {
        caption = greeting;
        changed = strcmp(s_displayed, caption) != 0;
    }
    if (s_reader_visible != reading) {
        lv_anim_delete(s_reply, scroll_y);
        s_reader_text_offset = reading ? CHAT_PAD_Y : 0;
        scroll_y(s_reply, 0);
        lv_obj_set_x(s_reply, reading ? CHAT_PAD_X : 0);
        lv_obj_set_width(s_reply, reading ? CHAT_TEXT_WIDTH : 200);
        lv_obj_set_style_text_align(s_reply, reading ? LV_TEXT_ALIGN_LEFT : LV_TEXT_ALIGN_CENTER, 0);
        lv_obj_set_style_text_color(s_reply, lv_color_hex(reading && !page.assistant ? CHAT_USER_TEXT : 0xf5f2ee), 0);
        lv_obj_set_style_bg_opa(s_body, reading ? LV_OPA_COVER : LV_OPA_TRANSP, 0);
        s_reader_visible = reading;
    }
    bool large_feedback = !reading && !recording && caption[0]
                       && strcmp(caption, greeting);
    bool waiting = mode == MUSE_MODE_THINKING && !recording && !menu && !pairing
                   && !(reading && page.assistant) && muse_passport_reader_waiting();
    int line_height = lv_font_get_line_height(&passport_font_16);
    int thinking_height = line_height + 2 * CHAT_PAD_Y;
    int thinking_y = muse_board->height - CHAT_PREFERRED_BOTTOM_INSET - thinking_height;
    int question_y = CHAT_TOP;
    int bubble_y = show_question ? question_y + question_height + CHAT_BUBBLE_GAP : CHAT_TOP;
    if (reading) {
        static bool previous_assistant;
        static int text_height, bubble_width;
        if (changed || !text_height) {
            lv_point_t text_size;
            lv_text_get_size(&text_size, caption, &passport_font_16, 0, CHAT_LINE_SPACE,
                             CHAT_TEXT_WIDTH, LV_TEXT_FLAG_NONE);
            text_height = text_size.y + 2 * CHAT_PAD_Y;
            bubble_width = LV_CLAMP(44, text_size.x + 2 * CHAT_PAD_X, CHAT_BUBBLE_WIDTH);
        }
        if (previous_assistant != page.assistant) {
            lv_obj_set_style_bg_color(s_body,
                lv_color_hex(page.assistant ? CHAT_MUSE_BACKGROUND : CHAT_USER_BACKGROUND), 0);
            lv_obj_set_style_text_color(s_reply, lv_color_hex(page.assistant ? 0xf5f2ee : CHAT_USER_TEXT), 0);
            previous_assistant = page.assistant;
        }
        int waiting_room = waiting ? CHAT_BUBBLE_GAP + thinking_height : 0;
        int available = muse_board->height - CHAT_BOTTOM_INSET - bubble_y - waiting_room;
        int bubble_height = LV_MIN(text_height, available);
        if (waiting && bubble_height < text_height) {
            // Leave the pending reply its own row; clip the question preview on a line boundary.
            int line_step = line_height + CHAT_LINE_SPACE;
            int lines = (available - 2 * CHAT_PAD_Y + CHAT_LINE_SPACE) / line_step;
            bubble_height = lines * line_step - CHAT_LINE_SPACE + 2 * CHAT_PAD_Y;
        }
        // Keep the latest row at the bottom of each window, with older text above it.
        int slack = muse_board->height - CHAT_PREFERRED_BOTTOM_INSET - bubble_y - bubble_height - waiting_room;
        question_y += LV_MAX(0, slack);
        bubble_y += LV_MAX(0, slack);
        lv_obj_set_pos(s_body, page.assistant ? CHAT_REPLY_X : 226 - bubble_width, bubble_y);
        lv_obj_set_size(s_body, bubble_width, bubble_height);
        if (waiting) thinking_y = bubble_y + bubble_height + CHAT_BUBBLE_GAP;
    } else {
        lv_obj_set_pos(s_body, 20, large_feedback ? 270 : 274);
        lv_obj_set_size(s_body, 200, large_feedback ? 48 : 34);
    }
    if (show_question) {
        lv_obj_set_pos(s_question, 226 - question_width, question_y);
        lv_obj_set_size(s_question, question_width, question_height);
        set_text(s_question, page.question);
    }
    lv_obj_set_flag(s_question, LV_OBJ_FLAG_HIDDEN, !show_question || menu || pairing);
    bool chat_avatar = reading || waiting;
    bool show_avatar = waiting || !reading || page.assistant;
    int reply_y = waiting ? thinking_y : bubble_y;
    lv_obj_set_flag(s_face, LV_OBJ_FLAG_HIDDEN, !show_avatar);
    lv_obj_set_flag(s_face_circle, LV_OBJ_FLAG_HIDDEN, !show_avatar);
    static const char *shown_avatar;
    static bool shown_recording;
    if (show_avatar && !menu && !pairing) {
        muse_mode_t avatar_mode = recording ? MUSE_MODE_LISTENING : muse_speech_started() ? MUSE_MODE_SPEAKING : mode;
        unsigned tick = recording ? (unsigned)((now_us - recording_since) * 12 / 1000000)
                                   : home_visible && !chat_avatar ? (unsigned)((now_us - home_since) * 9 / 1000000)
                                                  : (unsigned)(mode_secs * 9.f);
        unsigned scale_step = connected ? (unsigned)LV_MIN(PASSPORT_AVATAR_SCALE_STEPS, (now_us - connected_since) / 95000) : 0;
        const char *avatar = passport_avatar_frame(avatar_mode, chat_avatar, tick, !connected, scale_step);
        if (shown_avatar != avatar) { lv_image_set_src(s_face, avatar); shown_avatar = avatar; }
        int size = passport_avatar_side(chat_avatar, scale_step);
        int x = chat_avatar ? CHAT_AVATAR_X : (muse_board->width - size) / 2;
        int y = chat_avatar ? reply_y : 39 + PASSPORT_AVATAR_FULL_SIDE - size;
        int outline = recording ? 3 : 1;
        lv_obj_set_pos(s_face, x, y);
        lv_obj_set_pos(s_face_circle, x - outline, y - outline);
        lv_obj_set_size(s_face_circle, size + 2 * outline, size + 2 * outline);
        if (shown_recording != recording) {
            lv_obj_set_style_border_width(s_face_circle, outline, 0);
            lv_obj_set_style_border_color(s_face_circle, lv_color_hex(recording ? 0x5dae7a : 0x393939), 0);
            shown_recording = recording;
        }
    }
    lv_obj_set_flag(s_body, LV_OBJ_FLAG_HIDDEN, waiting && !reading);
    lv_obj_set_flag(s_name, LV_OBJ_FLAG_HIDDEN, chat_avatar);
    show_thinking(waiting, reply_y, thinking_height, (unsigned)(mode_secs * 1000.f));
    bool show_scroll = reading && page.ready && page.role_pages > 1 && !menu;
    lv_obj_set_flag(s_scroll_track, LV_OBJ_FLAG_HIDDEN, !show_scroll);
    if (show_scroll) {
        int cols, lines;
        muse_state_page(&cols, &lines);
        (void)cols;
        int count = page.role_pages > 0 ? page.role_pages : 1;
        int track = muse_board->height - CHAT_SCROLL_BOTTOM_INSET - CHAT_TOP;
        int height = LV_CLAMP(14, track * lines / (count + lines - 1), track);
        int at = page.role_page > 0 ? page.role_page - 1 : 0;
        if (at >= count) at = count - 1;
        int y = count > 1 ? (track - height) * at / (count - 1) : 0;
        lv_obj_set_height(s_scroll_track, track);
        lv_obj_set_height(s_scroll_thumb, height);
        lv_obj_set_y(s_scroll_thumb, y);
    }
    if (changed || reader_changed) {
        uint32_t at = 0;
        while (caption[at]) {
            uint32_t cp = lv_text_encoded_next(caption, &at);
            lv_font_glyph_dsc_t dsc;
            if (cp >= 0x80 && !lv_font_get_glyph_dsc(&passport_font_16, &dsc, cp, 0)) {
                ESP_LOGW(TAG, "caption missing glyph U+%04lx", (unsigned long)cp);
            }
        }
        show_caption(caption, reading, can_scroll, &page);
    }
    char ip_name[64];
    muse_state_ip_name(ip_name, sizeof(ip_name));
    set_text(s_name, ip_name);
    muse_power_t power = muse_state_power();
    char battery[16];
    if (power.battery_pct >= 0) snprintf(battery, sizeof(battery), "%d%%", power.battery_pct);
    else snprintf(battery, sizeof(battery), "--");
    set_text(s_power, battery);

    lv_obj_set_flag(s_pair, LV_OBJ_FLAG_HIDDEN, !pairing);
    if (pairing) {
        set_text(s_pair_title, confirm ? MUSE_UI_TEXT("Muse app pairing", "Muse 账号配对") : MUSE_UI_TEXT("Pairing code", "蓝牙配对码"));
        char detail[96];
        if (confirm) snprintf(detail, sizeof(detail), MUSE_UI_TEXT("Awaiting confirmation", "等待确认"));
        else snprintf(detail, sizeof(detail), "%06u", (unsigned)ble.passkey);
        set_text(s_pair_detail, detail);
    }
    if (pairing) lv_obj_add_flag(s_scroll_track, LV_OBJ_FLAG_HIDDEN);
}

esp_err_t muse_ui_start(void)
{
    lv_indev_t *touch = NULL;
    if (!muse_board->display_start(&touch)) return ESP_FAIL;
    if (!muse_board->display_lock(-1)) return ESP_FAIL;
    lv_obj_t *screen = lv_screen_active();
    lv_obj_remove_flag(screen, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_style_bg_color(screen, lv_color_black(), 0);
    lv_obj_set_style_bg_opa(screen, LV_OPA_COVER, 0);
    const int header_inset = 15;
    const int battery_width = 45;
    s_clock = label(screen, &passport_header_14, header_inset, 10, 48, 20);
    lv_obj_set_style_text_align(s_clock, LV_TEXT_ALIGN_LEFT, 0);
    lv_obj_set_style_text_color(s_clock, lv_color_hex(0xa5a1a1), 0);
    s_power = label(screen, &passport_header_14, muse_board->width - header_inset - battery_width,
                    10, battery_width, 20);
    lv_obj_set_style_text_align(s_power, LV_TEXT_ALIGN_RIGHT, 0);
    lv_obj_set_style_text_color(s_power, lv_color_hex(0xa5a1a1), 0);
    /* Place the nameplate behind the lower edge of the portrait. */
    const int nameplate_width = 108;
    s_name = label(screen, &passport_title_22, (muse_board->width - nameplate_width) / 2,
                   224, nameplate_width, 40);
    lv_obj_set_style_radius(s_name, LV_RADIUS_CIRCLE, 0);
    lv_obj_set_style_bg_color(s_name, lv_color_white(), 0);
    lv_obj_set_style_text_color(s_name, lv_color_black(), 0);
    lv_obj_set_style_bg_opa(s_name, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(s_name, 6, 0);
    lv_obj_set_style_pad_top(s_name, 8, 0);
    lv_label_set_long_mode(s_name, LV_LABEL_LONG_MODE_DOTS);
    s_face_circle = lv_obj_create(screen);
    lv_obj_remove_style_all(s_face_circle);
    lv_obj_remove_flag(s_face_circle, LV_OBJ_FLAG_SCROLLABLE | LV_OBJ_FLAG_CLICKABLE);
    lv_obj_set_style_radius(s_face_circle, LV_RADIUS_CIRCLE, 0);
    lv_obj_set_style_bg_color(s_face_circle, lv_color_hex(0x101010), 0);
    lv_obj_set_style_bg_opa(s_face_circle, LV_OPA_COVER, 0);
    lv_obj_set_style_border_color(s_face_circle, lv_color_hex(0x393939), 0);
    lv_obj_set_style_border_width(s_face_circle, 1, 0);
    passport_avatar_init();
    s_face = lv_image_create(screen);
    s_question = label(screen, &passport_font_16, 60, CHAT_TOP, 166, 35);
    lv_obj_set_style_text_color(s_question, lv_color_hex(CHAT_USER_TEXT), 0);
    lv_obj_set_style_text_align(s_question, LV_TEXT_ALIGN_LEFT, 0);
    lv_obj_set_style_radius(s_question, 12, 0);
    lv_obj_set_style_bg_color(s_question, lv_color_hex(CHAT_USER_BACKGROUND), 0);
    lv_obj_set_style_bg_opa(s_question, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(s_question, CHAT_PAD_X, 0);
    lv_obj_set_style_pad_ver(s_question, CHAT_PAD_Y, 0);
    lv_obj_add_flag(s_question, LV_OBJ_FLAG_HIDDEN);
    s_body = lv_obj_create(screen);
    lv_obj_remove_style_all(s_body);
    lv_obj_remove_flag(s_body, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_style_radius(s_body, 12, 0);
    lv_obj_set_style_bg_color(s_body, lv_color_hex(CHAT_USER_BACKGROUND), 0);
    lv_obj_set_style_clip_corner(s_body, true, 0);
    lv_obj_set_pos(s_body, 20, 274);
    lv_obj_set_size(s_body, 200, 34);
    s_reply = label(s_body, &passport_font_16, 0, 0, 200, LV_SIZE_CONTENT);
    s_thinking = lv_obj_create(screen);
    lv_obj_remove_style_all(s_thinking);
    lv_obj_remove_flag(s_thinking, LV_OBJ_FLAG_SCROLLABLE | LV_OBJ_FLAG_CLICKABLE);
    lv_obj_set_size(s_thinking, THINKING_BUBBLE_WIDTH,
                    lv_font_get_line_height(&passport_font_16) + 2 * CHAT_PAD_Y);
    lv_obj_set_style_radius(s_thinking, LV_RADIUS_CIRCLE, 0);
    lv_obj_set_style_bg_color(s_thinking, lv_color_hex(CHAT_MUSE_BACKGROUND), 0);
    lv_obj_set_style_bg_opa(s_thinking, LV_OPA_COVER, 0);
    lv_obj_add_flag(s_thinking, LV_OBJ_FLAG_HIDDEN);
    for (int i = 0; i < 3; ++i) {
        lv_obj_t *dot = s_thinking_dots[i] = lv_obj_create(s_thinking);
        lv_obj_remove_style_all(dot);
        lv_obj_remove_flag(dot, LV_OBJ_FLAG_SCROLLABLE | LV_OBJ_FLAG_CLICKABLE);
        lv_obj_set_pos(dot, 7 + i * 9, 10);
        lv_obj_set_size(dot, 5, 5);
        lv_obj_set_style_radius(dot, LV_RADIUS_CIRCLE, 0);
        lv_obj_set_style_bg_color(dot, lv_color_hex(0xe1dfdc), 0);
    }
    /* Keep the small sender avatar above its neighboring bubble. */
    lv_obj_move_foreground(s_face_circle);
    lv_obj_move_foreground(s_face);
    /* The first window can contain both speakers. Budget the two bubbles and
     * their gap, with no trailing line spacing at the end of each bubble. */
    int text_height = muse_board->height - CHAT_BOTTOM_INSET - CHAT_TOP
                      - 4 * CHAT_PAD_Y - CHAT_BUBBLE_GAP + 2 * CHAT_LINE_SPACE;
    int lines = LV_MIN(MUSE_PASSPORT_PAGE_LINES_MAX,
                       text_height / (lv_font_get_line_height(&passport_font_16) + CHAT_LINE_SPACE));
    muse_state_set_page(MUSE_PASSPORT_PAGE_COLUMNS, lines);
    s_scroll_track = lv_obj_create(screen);
    lv_obj_remove_style_all(s_scroll_track);
    lv_obj_remove_flag(s_scroll_track, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_pos(s_scroll_track, 232, CHAT_TOP);
    lv_obj_set_size(s_scroll_track, 3, muse_board->height - CHAT_SCROLL_BOTTOM_INSET - CHAT_TOP);
    lv_obj_set_style_radius(s_scroll_track, 2, 0);
    lv_obj_set_style_bg_color(s_scroll_track, lv_color_hex(0x161616), 0);
    lv_obj_set_style_bg_opa(s_scroll_track, LV_OPA_COVER, 0);
    s_scroll_thumb = lv_obj_create(s_scroll_track);
    lv_obj_remove_style_all(s_scroll_thumb);
    lv_obj_set_size(s_scroll_thumb, 3, 14);
    lv_obj_set_style_radius(s_scroll_thumb, 2, 0);
    lv_obj_set_style_bg_color(s_scroll_thumb, lv_color_hex(0x515151), 0);
    lv_obj_set_style_bg_opa(s_scroll_thumb, LV_OPA_COVER, 0);
    lv_obj_add_flag(s_scroll_track, LV_OBJ_FLAG_HIDDEN);

    muse_menu_build(screen, muse_board->width, muse_board->height);
    s_pair = lv_obj_create(screen);
    lv_obj_remove_flag(s_pair, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_size(s_pair, 210, 140);
    lv_obj_center(s_pair);
    lv_obj_set_style_bg_color(s_pair, lv_color_hex(0x242124), 0);
    lv_obj_set_style_border_color(s_pair, lv_color_hex(0x403740), 0);
    lv_obj_set_style_bg_opa(s_pair, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_all(s_pair, 0, 0);
    s_pair_title = label(s_pair, &passport_font_16, 12, 15, 185, 30);
    s_pair_detail = label(s_pair, &passport_font_16, 12, 58, 185, 70);
    lv_obj_add_flag(s_pair, LV_OBJ_FLAG_HIDDEN);
    if (!lv_timer_create(frame, 50, NULL)) {
        muse_board->display_unlock();
        return ESP_ERR_NO_MEM;
    }
    s_ready = true;
    muse_board->display_unlock();
    ESP_LOGI(TAG, "dark Passport UI ready; %d reader lines and animated alpha sprites", lines);
    return ESP_OK;
}

bool muse_ui_dark(void) { return s_dark; }
void muse_ui_show_face(void) { if (s_ready) muse_menu_close(); }
void muse_ui_set_swipe_enabled(bool enabled) { (void)enabled; }
void muse_ui_preview_brightness(int pct) { s_preview = pct; brightness(); }
bool muse_ui_image_size(int *w, int *h) { (void)w; (void)h; return false; }
bool muse_ui_image_draw(int x, int y, int w, int h, const uint16_t *pixels)
{
    (void)x; (void)y; (void)w; (void)h; (void)pixels;
    return false;
}
void muse_ui_image_hide(void) {}
void muse_ui_camera_hint(bool visible) { (void)visible; }
void muse_ui_request_snapshot(void)
{
    ESP_LOGW(TAG, "snapshots unavailable on Passport: no full-screen buffer");
}
