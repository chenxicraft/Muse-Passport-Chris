/* Modified for Muse Passport community integration, 2026-10-04. */
/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include "muse_input.h"

#include <stdint.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "esp_attr.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/task.h"
#include "sdkconfig.h"
#if CONFIG_PM_ENABLE
#include "esp_pm.h"
#endif

#include "muse_battery.h"
#include "muse_ble.h"
#include "muse_board.h"
#include "muse_chat.h"
#include "muse_console.h"
#include "muse_link.h"
#include "muse_mem.h"
#include "muse_menu.h"
#include "muse_passport_reader.h"
#include "muse_settings.h"
#include "muse_state.h"
#include "muse_locale.h"
#include "muse_ui.h"
#include "muse_voice.h"
#include "muse_speech.h"
#include "muse_wifi.h"
#if CONFIG_MUSE_BOARD_FOLOTOY_PASSPORT
#include "passport_battery_usage.h"
#endif
#if CONFIG_MUSE_WATCHER_CAMERA
#include "boards/watcher_camera.h"
#endif

static const char *TAG = "muse_input";

#define POLL_MS 10
#define REST_POLL_MS 50        /* screen off and paused: still quick to wake */
#define REST_WAIT_MS 1000      /* paused, buttons that interrupt: the rest waits this long */
#define NAP_WAIT_MS 10000      /* ... and Wi-Fi napping */
#define POWER_MS 2000          /* refresh battery */
#define REST_POWER_MS 10000    /* ... while paused */
#define WIFI_NAP_MS (2 * 60 * 1000)   /* low power this long: Wi-Fi off until it ends */
#define DOUBLE_TICKS 35        /* 350 ms: a second aux press within this toggles phone setup */

#define GOODBYE_MS 1500        /* let the goodbye animation play */
#define HINT_TICKS 60          /* 0.6 s: warn that holding powers off */
#define LONG_TICKS 150         /* 1.5 s: power off */
#define SLEEP_CHECK_MS 100

#define SERIAL_RX 1024         /* the driver drops what doesn't fit, so a console line must */
#define SERIAL_LINE 1024
#define CHAT_MAX (192 * 1024)  /* a typed message, assembled from "chat+=" lines */

static QueueHandle_t s_queue;
static TaskHandle_t s_input;
static bool s_talk_down;
static bool s_cpu_low;      /* display stopped and the CPU allowed to sleep */
static volatile bool s_power_off_requested;
static volatile bool s_nap_now;   /* ">nap": asleep, as if on battery, nap without waiting WIFI_NAP_MS */

static void post(muse_ptt_t type, bool wake)
{
    muse_input_event_t ev = { .type = type, .wake = wake };
    ESP_LOGI(TAG, "PTT %s%s", type == MUSE_PTT_DOWN ? "down" : type == MUSE_PTT_DISCARD ? "discard" : "up",
             wake ? " (waking)" : "");
    xQueueSend(s_queue, &ev, 0);
}

static bool update_power(void);

static void power_off(void)
{
    ESP_LOGI(TAG, "shutting down");
    muse_state_set_asleep(false);
    update_power();
    muse_state_set_progress(0);
    muse_state_set_level(0);
    muse_state_set_mode(MUSE_MODE_OFF);
    muse_state_set_caption(MUSE_UI_TEXT("GOODBYE!", "再见"));
    vTaskDelay(pdMS_TO_TICKS(GOODBYE_MS));
    esp_err_t err = muse_board->power_off();
    /* Only reached if the board couldn't power off. */
    vTaskDelay(pdMS_TO_TICKS(500));
    ESP_LOGE(TAG, "power-off failed (%s)", esp_err_to_name(err));
    muse_state_set_mode(MUSE_MODE_IDLE);
    muse_state_set_caption(MUSE_UI_TEXT("COULDN'T POWER OFF", "此设备暂不支持关机"));
}

static void set_asleep(bool asleep, const char *why)
{
    if (asleep != muse_state_asleep()) {
        ESP_LOGI(TAG, "%s (%s)", asleep ? "sleeping" : "waking", why);
        muse_state_set_asleep(asleep);
        if (s_input) {
            xTaskNotifyGive(s_input);   /* out of wait_buttons() */
        }
        if (!asleep && !muse_wifi_connected()) {
            muse_wifi_apply();   /* the screen says reconnecting: don't sit out the backoff */
        }
    }
}

static void toggle_phone_setup(void)
{
    bool on = !muse_settings_ble_on();
    ESP_LOGI(TAG, "phone setup %s", on ? "on" : "off");
    muse_settings_set_ble_on(on);
    muse_ble_status_t b;
    muse_ble_status(&b);
    if (on && b.name[0]) {
        muse_state_set_caption("PHONE SETUP: %s", b.name);
    } else {
        muse_state_set_caption("PHONE SETUP %s", on ? "ON" : "OFF");
    }
}

/*
 * Aux button: short press sleeps, a 1.5 s hold powers off, any press wakes.
 * Two quick presses toggle BLE phone setup, so the sleep waits a moment to
 * see whether a second press follows.
 */
static void aux_button(bool pressed, bool edge)
{
    static int held;
    static bool swallow;
    static bool hinted;
    static int sleep_in;    /* ticks until a pending single press sleeps */
    static char saved_caption[64];

    if (sleep_in && --sleep_in == 0) {
        set_asleep(true, muse_board->aux_button);
    }
    if (edge && pressed) {
        held = 0;
        hinted = false;
        swallow = muse_state_asleep();
        if (swallow) {
            set_asleep(false, muse_board->aux_button);
        } else if (sleep_in) {
            sleep_in = 0;
            swallow = true;
            toggle_phone_setup();
        }
        return;
    }
    if (pressed && !swallow) {
        held++;
        if (held == HINT_TICKS) {
            uint32_t v = UINT32_MAX;
            muse_state_caption(saved_caption, sizeof(saved_caption), &v);
            muse_state_set_caption(MUSE_UI_TEXT("HOLD TO POWER OFF", "继续按住以关机"));
            hinted = true;
        } else if (held == LONG_TICKS) {
            swallow = true;
            power_off();
        }
        return;
    }
    if (edge && !pressed && !swallow) {
        if (hinted) {
            muse_state_set_caption("%s", saved_caption);   /* let go early: cancel */
        } else {
            sleep_in = DOUBLE_TICKS;
        }
    }
}

/* No touch: the aux button opens the menu and steps down it; any press wakes. */
static void menu_button(bool pressed, bool edge)
{
#if CONFIG_MUSE_PHONE_BRIDGE
    static bool scrolling, swallowed;
    static TickType_t pressed_at, repeated_at;
    if (edge && pressed) {
        bool asleep = muse_state_asleep();
        swallowed = s_talk_down || (asleep && !muse_passport_reader_at_home());
        scrolling = !swallowed && !muse_menu_is_open()
                 && (muse_passport_reader_page(NULL) || muse_passport_reader_at_home());
        pressed_at = repeated_at = xTaskGetTickCount();
        if (asleep) set_asleep(false, muse_board->aux_button);
        if (!swallowed && muse_menu_is_open()) { muse_menu_key(MUSE_MENU_DOWN); swallowed = true; }
        if (scrolling) { muse_passport_reader_step(1); muse_state_poke(); }
    }
    if (scrolling && pressed && !swallowed && !s_talk_down) {
        TickType_t now = xTaskGetTickCount();
        if (now - pressed_at >= pdMS_TO_TICKS(400)
            && now - repeated_at >= pdMS_TO_TICKS(220)) {
            muse_passport_reader_step(1);
            repeated_at = now;
        }
    }
    if (edge && !pressed) scrolling = swallowed = false;
#else
    if (edge && pressed) {
        if (muse_state_asleep()) set_asleep(false, muse_board->aux_button);
        else if (!s_talk_down) { muse_state_poke(); muse_menu_key(MUSE_MENU_DOWN); }
    }
#endif
}

static void aux_key(bool pressed, bool edge)
{
    if (muse_board->touch) {
        aux_button(pressed, edge);
    } else {
        menu_button(pressed, edge);
    }
}

/* Talk button: push-to-talk, or Select while the menu is open. Asleep, the
 * press wakes and is posted as a waking one: muse_voice records only if it's
 * still held once awake. */
#if CONFIG_MUSE_PHONE_BRIDGE
static bool s_settings_requested, s_middle_waiting, s_middle_swallow;
static bool s_middle_reader, s_middle_wake, s_middle_return_home;
static atomic_bool s_middle_recording;
static TickType_t s_middle_pressed_at, s_middle_tapped_at;

bool muse_input_ptt_active(void)
{
    return atomic_load_explicit(&s_middle_recording, memory_order_relaxed);
}

static void middle_tap(TickType_t now)
{
    s_middle_tapped_at = s_middle_wake ? 0 : now;
    s_middle_return_home = s_middle_reader && !s_middle_wake;
}

static void middle_navigation(void)
{
    if (s_talk_down) return;
    if (s_settings_requested && muse_state_mode(NULL) != MUSE_MODE_LISTENING) {
        muse_menu_key(MUSE_MENU_DOWN);
        s_settings_requested = false;
    }
    if (s_middle_return_home && xTaskGetTickCount() - s_middle_tapped_at >= pdMS_TO_TICKS(350)) {
        s_middle_return_home = false;
        s_middle_tapped_at = 0;
        muse_passport_reader_home();
    }
}

static void talk_button(unsigned ev)
{
    TickType_t now = xTaskGetTickCount();
    if ((ev & MUSE_BTN_TALK_RELEASE) && s_talk_down) {
        if (s_middle_recording) {
            post(now - s_middle_pressed_at < pdMS_TO_TICKS(1000) ? MUSE_PTT_DISCARD : MUSE_PTT_UP, false);
        }
        else if (s_middle_waiting && !s_middle_swallow) middle_tap(now);
        s_middle_waiting = s_middle_recording = s_middle_swallow = false;
        s_talk_down = false;
    }
    if ((ev & MUSE_BTN_TALK_PRESS) && !s_talk_down) {
        s_talk_down = true;
        s_middle_pressed_at = now;
        s_middle_wake = muse_state_asleep();
        s_middle_reader = muse_passport_reader_page(NULL);
        if (muse_link_talk_press()) {
            s_middle_swallow = true;
            s_middle_tapped_at = 0;
            s_middle_return_home = false;
        } else if (muse_menu_is_open()) {
            muse_menu_key(MUSE_MENU_SELECT);
            s_middle_swallow = true;
            s_middle_tapped_at = 0;
            s_middle_return_home = false;
        } else if (!s_middle_wake && s_middle_tapped_at
                   && now - s_middle_tapped_at <= pdMS_TO_TICKS(350)) {
            s_settings_requested = true;
            s_middle_return_home = false;
            s_middle_swallow = true;
            s_middle_tapped_at = 0;
        } else {
            if (s_middle_wake) set_asleep(false, muse_board->talk_button);
            s_middle_waiting = true;
        }
        muse_state_poke();
        // A press and release can be latched in the same hardware poll.
        if (ev & MUSE_BTN_TALK_RELEASE) {
            if (s_middle_waiting && !s_middle_swallow) middle_tap(now);
            s_middle_waiting = s_middle_recording = s_middle_swallow = false;
            s_talk_down = false;
        }
    }
    if (s_middle_waiting && s_talk_down
        && now - s_middle_pressed_at >= pdMS_TO_TICKS(180)) {
        s_middle_waiting = false;
        s_middle_recording = true;
        s_middle_return_home = false;
        s_middle_tapped_at = 0;
        post(MUSE_PTT_DOWN, s_middle_wake);
    }
}
#else
static void talk_button(unsigned ev)
{
    bool talk_down = s_talk_down;
    static bool swallow;
#if CONFIG_MUSE_PHONE_BRIDGE
    static TickType_t tap_started, tap_released;
    static bool tap_eligible;
    TickType_t now = xTaskGetTickCount();
    if ((ev & MUSE_BTN_TALK_PRESS) && !talk_down && !swallow
        && !muse_menu_is_open() && !muse_state_asleep() && tap_released
        && now - tap_released <= pdMS_TO_TICKS(350)) {
        tap_released = 0;
        s_settings_requested = true;
        s_settings_requested_at = now;
        swallow = !(ev & MUSE_BTN_TALK_RELEASE);
        s_talk_down = false;
        muse_state_poke();
        return;
    }
    if ((ev & MUSE_BTN_TALK_PRESS) && !talk_down && !swallow) {
        tap_started = now;
        tap_eligible = !muse_state_asleep() && !muse_menu_is_open();
    }
    if ((ev & MUSE_BTN_TALK_RELEASE) && talk_down) {
        tap_released = tap_eligible && now - tap_started < pdMS_TO_TICKS(180) ? now : 0;
    }
    static bool speech_press;
    static TickType_t speech_pressed_at;
    if (speech_press) {
        if (ev & MUSE_BTN_TALK_RELEASE) { speech_press=false; return; }
        if (xTaskGetTickCount()-speech_pressed_at >= pdMS_TO_TICKS(350)) {
            speech_press=false;
            post(MUSE_PTT_DOWN,false); s_talk_down=true;
        }
        return;
    }
    if ((ev & MUSE_BTN_TALK_PRESS) && !muse_menu_is_open() && muse_speech_busy()) {
        muse_speech_stop();
        if (muse_state_asleep()) set_asleep(false,muse_board->talk_button);
        speech_pressed_at=xTaskGetTickCount();
        speech_press=!(ev & MUSE_BTN_TALK_RELEASE);
        return;
    }
#endif
#if CONFIG_MUSE_WATCHER_CAMERA
    static TickType_t last_release;
    if ((ev & MUSE_BTN_TALK_PRESS) && !muse_state_asleep()
        && !muse_menu_is_open() && last_release
        && xTaskGetTickCount() - last_release <= pdMS_TO_TICKS(350)) {
        ESP_LOGI(TAG, "wheel double-click: camera preview/shutter");
        last_release = 0;
        watcher_camera_preview_toggle();
        swallow = true;
        return;
    }
#endif

    /* A quick tap can latch press and release in the same poll, and a release
     * can land just before the next press; keep them ordered. */
    bool released = ev & MUSE_BTN_TALK_RELEASE;
#if CONFIG_MUSE_WATCHER_CAMERA
    bool saw_release = released;
#endif
    if ((talk_down || swallow) && released) {
        if (talk_down) {
            post(MUSE_PTT_UP, false);
        }
        talk_down = swallow = false;
        released = false;
    }
    if (!talk_down && !swallow && (ev & MUSE_BTN_TALK_PRESS)) {
        if (muse_link_talk_press()) {
            /* Confirmed a Muse app pairing (Link's setup button). */
            muse_state_poke();
            swallow = true;
        } else if (muse_state_asleep()) {
            set_asleep(false, muse_board->talk_button);
            post(MUSE_PTT_DOWN, true);
            talk_down = true;
        } else if (muse_menu_is_open()) {
            muse_state_poke();
            muse_menu_key(MUSE_MENU_SELECT);
            swallow = true;
        } else {
            post(MUSE_PTT_DOWN, false);
            talk_down = true;
        }
    }
    if ((talk_down || swallow) && released) {
        if (talk_down) {
            post(MUSE_PTT_UP, false);
        }
        talk_down = swallow = false;
    }
#if CONFIG_MUSE_WATCHER_CAMERA
    if (saw_release && !swallow) {
        last_release = xTaskGetTickCount();
    }
#endif
    s_talk_down = talk_down;
}

#endif

#if !CONFIG_MUSE_PHONE_BRIDGE
bool muse_input_ptt_active(void) { return false; }
#endif

/* A pairing prompt wakes the screen and keeps it on; otherwise idle sleeps. */
static void check_sleep(void)
{
    muse_ble_status_t ble;
    muse_ble_status(&ble);
    bool prompt = ble.passkey || muse_link_state() == MUSE_LINK_CONFIRM;
    if (prompt) {
        set_asleep(false, "pairing");
        return;
    }
    int after = muse_settings_sleep_s();
    float mode_t;
    muse_mode_t mode = muse_state_mode(&mode_t);
    bool idle = mode == MUSE_MODE_IDLE;
#if CONFIG_MUSE_PHONE_BRIDGE
    idle = idle || (mode == MUSE_MODE_SPEAKING && !muse_speech_busy());
#endif
    if (after && !muse_state_asleep() && idle
        && muse_state_idle_secs() > after) {
        set_asleep(true, "auto-sleep");
    }
}

static void set_cpu_low(bool low)
{
#if CONFIG_PM_ENABLE
    esp_pm_config_t pm = {
        .max_freq_mhz = CONFIG_ESP_DEFAULT_CPU_FREQ_MHZ,
        .min_freq_mhz = low ? CONFIG_XTAL_FREQ : CONFIG_ESP_DEFAULT_CPU_FREQ_MHZ,
        .light_sleep_enable = low,
    };
    esp_err_t err = esp_pm_configure(&pm);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "power management: %s", esp_err_to_name(err));
    }
#else
    (void)low;
#endif
}

/*
 * On battery with the screen dark and voice resting: stop the display and let
 * the CPU drop to the crystal clock and light-sleep between polls, or until a
 * button interrupts (wait_buttons). Returns true while the display is stopped.
 * With a USB host attached (">nap" on the bench) the CPU stays at full speed:
 * at the crystal clock a long line of serial output can stall the USB console
 * until the host reopens the port.
 */
static bool update_power(void)
{
    static bool paused;
    bool pause = muse_board->display_pause && muse_state_on_battery() && muse_state_asleep()
                 && muse_ui_dark() && muse_voice_resting();
    bool want_low = pause && !muse_console_host();
    if (pause == paused && want_low == s_cpu_low) {
        return paused;
    }
    if (pause && !paused) {
        muse_board->display_pause(true);
    }
    if (want_low != s_cpu_low) {
        set_cpu_low(want_low);
    }
    if (!pause && paused) {
        muse_board->display_pause(false);
    }
    paused = pause;
    s_cpu_low = want_low;
    ESP_LOGI(TAG, "%s", s_cpu_low ? "low power: display paused"
                        : paused  ? "display paused (USB host: CPU at full speed)"
                                  : "full power");
    return paused;
}

/*
 * Low power for WIFI_NAP_MS: Wi-Fi off, since keeping it associated costs
 * more than the rest of the chip. It rejoins when the screen wakes or USB
 * power arrives; meanwhile nothing reaches the device over the network.
 * Not while a voice note recorded offline waits to go (for a while). Returns
 * true while napping.
 */
static bool update_wifi_nap(TickType_t now, bool paused)
{
    static TickType_t low_since;
    static bool napping;
    if (!s_cpu_low) {
        low_since = now;
    }
    if (!muse_state_asleep() && s_nap_now) {
        s_nap_now = false;
        muse_state_set_as_if_battery(false);
    }
    bool nap = paused && !muse_voice_notes_waiting()
               && (s_nap_now || (s_cpu_low && now - low_since >= pdMS_TO_TICKS(WIFI_NAP_MS)));
    if (nap != napping) {
        napping = nap;
        ESP_LOGI(TAG, "Wi-Fi %s", nap ? "napping" : "waking");
        muse_wifi_nap(nap);
    }
    return napping;
}

/* UP: release scrolls; a deliberate hold returns home without a page jump. */
static void previous_key(bool pressed, bool edge)
{
    static bool reading, swallowed;
    static TickType_t pressed_at;
    if (edge && pressed) {
        bool asleep = muse_state_asleep();
        bool reopening = muse_passport_reader_at_home();
        swallowed = s_talk_down || (asleep && !reopening);
        reading = !swallowed && !muse_menu_is_open()
               && (muse_passport_reader_page(NULL) || reopening);
        pressed_at = xTaskGetTickCount();
        if (asleep) set_asleep(false, "UP");
        if (!swallowed && muse_menu_is_open()) {
            muse_menu_key(MUSE_MENU_UP);
            swallowed = true;
        }
        if (reading && reopening) {
            muse_passport_reader_step(-1);
            reading = false;
        }
    }
    if (pressed && reading && !swallowed && !s_talk_down
        && xTaskGetTickCount() - pressed_at >= pdMS_TO_TICKS(700)) {
        muse_passport_reader_home();
        swallowed = true;
    }
    if (edge && !pressed) {
        if (reading && !swallowed && !s_talk_down) muse_passport_reader_step(-1);
        reading = swallowed = false;
    }
}

static void input_task(void *arg)
{
    (void)arg;
    bool aux_down = false;
    bool up_down = false;
    bool paused = false;
    TickType_t checked = xTaskGetTickCount() - pdMS_TO_TICKS(SLEEP_CHECK_MS);
    TickType_t powered = xTaskGetTickCount() - pdMS_TO_TICKS(POWER_MS);

    for (;;) {
        unsigned ev = muse_board->poll_buttons();
        bool up_press = ev & MUSE_BTN_PREV_PRESS;
        bool up_release = ev & MUSE_BTN_PREV_RELEASE;
        bool up_edge = false;
        if (up_down && up_release) {
            up_down = false;
            up_release = false;
            up_edge = true;
            previous_key(false, true);
        }
        if (!up_down && up_press) {
            up_down = up_edge = true;
            previous_key(true, true);
            if (up_release) {
                up_down = false;
                previous_key(false, true);
            }
        }
        if (!up_edge) previous_key(up_down, false);
        if (ev & (MUSE_BTN_TALK_PRESS | MUSE_BTN_TALK_RELEASE)) {
            ESP_LOGI(TAG, "talk key:%s%s", ev & MUSE_BTN_TALK_PRESS ? " press" : "",
                     ev & MUSE_BTN_TALK_RELEASE ? " release" : "");
            talk_button(ev);
        }
#if CONFIG_MUSE_PHONE_BRIDGE
        if (!(ev & (MUSE_BTN_TALK_PRESS | MUSE_BTN_TALK_RELEASE)) && s_middle_waiting)
            talk_button(0);
#endif
        /* A latched key (the 1.75's PMU) can report press and release in the
         * same poll, and a release can land just before the next press; keep
         * them ordered, as talk_button does. */
        bool aux_press = ev & MUSE_BTN_AUX_PRESS;
        bool aux_release = ev & MUSE_BTN_AUX_RELEASE;
        bool aux_edge = false;
        if (aux_down && aux_release) {
            aux_down = false;
            aux_release = false;
            aux_edge = true;
            aux_key(false, true);
        }
        if (!aux_down && aux_press) {
            aux_down = aux_edge = true;
            aux_key(true, true);
            if (aux_release) {
                aux_down = false;
                aux_key(false, true);
            }
        }
        if (!aux_edge) {
            aux_key(aux_down, false);
        }

#if CONFIG_MUSE_PHONE_BRIDGE
        middle_navigation();
#endif

        if (s_power_off_requested) {
            s_power_off_requested = false;
            power_off();
        }

        TickType_t now = xTaskGetTickCount();
        if (now - checked >= pdMS_TO_TICKS(SLEEP_CHECK_MS)) {
            checked = now;
            check_sleep();
        }

        if (now - powered >= pdMS_TO_TICKS(paused ? REST_POWER_MS : POWER_MS)) {
            powered = now;
            muse_power_t p = { .battery_pct = -1 };
            bool measured = muse_board->read_power && muse_board->read_power(&p) == ESP_OK;
            bool external = false;
#if CONFIG_MUSE_BOARD_FOLOTOY_PASSPORT
            external = passport_battery_usage_sample(measured ? p.battery_pct : -1, muse_console_host());
#endif
            if (measured) {
                muse_state_set_power(&p);
                muse_battery_note_power(&p, muse_state_on_battery() && (!external || s_nap_now));
            }
        }

        paused = update_power();
        bool napping = update_wifi_nap(now, paused);
        muse_battery_note_state(muse_state_asleep(), s_cpu_low);
        /* Paused, anything but a button (a pairing prompt, an image) is
         * noticed within REST_WAIT_MS. Napping, nothing comes over the
         * network; USB power arriving is noticed within NAP_WAIT_MS. */
        if (paused && muse_board->wait_buttons) {
            muse_board->wait_buttons(napping ? NAP_WAIT_MS : REST_WAIT_MS);
        } else {
            vTaskDelay(pdMS_TO_TICKS(paused ? REST_POLL_MS : POLL_MS));
        }
    }
}

/* Reads the rest of a line into buf; false if it was too long (the rest is dropped). */
static bool read_line(char *buf, size_t cap)
{
    size_t len = 0;
    bool whole = true;
    uint8_t c;
    while (muse_console_getc(&c) && c != '\n') {
        if (c == '\r') {
            continue;
        }
        if (len < cap - 1) {
            buf[len++] = (char)c;
        } else {
            whole = false;
        }
    }
    buf[len] = '\0';
    return whole;
}

#if CONFIG_MUSE_HATCH
#define CHAT_OVER_SERIAL "true"

/*
 * "chat+=TEXT" adds a piece of a message and "chat=TEXT" adds the last piece
 * and sends it (TEXT escaped: \n \r \t \\). Every line is acknowledged, and the
 * host waits for that before the next: the driver drops what it has no room for.
 */
static char *s_chat;        /* the message so far */
static size_t s_chat_len;

static void chat_line(char *piece, bool last, bool whole)
{
    size_t n = muse_hatch_unescape(piece);
    if (!s_chat) {
        s_chat = heap_caps_malloc(CHAT_MAX, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
        s_chat_len = 0;
    }
    const char *err = !whole ? "LINE TOO LONG" : !s_chat ? MUSE_UI_TEXT("OUT OF MEMORY", "内存不足，请重试") : s_chat_len + n >= CHAT_MAX ? "TOO LONG" : NULL;
    if (err) {
        free(s_chat);
        s_chat = NULL;
        muse_hatch_console("error", err, NULL);
        return;
    }
    memcpy(s_chat + s_chat_len, piece, n);
    s_chat_len += n;
    s_chat[s_chat_len] = '\0';
    muse_hatch_console("ack", NULL, "\"bytes\":%u", (unsigned)s_chat_len);
    if (last) {
        muse_hatch_text_turn(s_chat);   /* frees it */
        s_chat = NULL;
    }
}

/* Drops a half-sent message and ends a typed turn. */
static void chat_cancel(void)
{
    free(s_chat);
    s_chat = NULL;
    muse_hatch_text_cancel();
}
#else
#define CHAT_OVER_SERIAL "false"   /* no PSRAM: replies come over Link, and only short ones */
#endif

/*
 * Bench: puts the face in a mode ("face=thinking") until the voice path or
 * another "face=" moves it on. "face=happy" goes back to idle with the happy
 * hop, as a finished turn does.
 */
static void set_face(const char *name)
{
    static const char *const modes[MUSE_MODE_COUNT] = {
        [MUSE_MODE_BOOT] = "boot",
        [MUSE_MODE_IDLE] = "idle",
        [MUSE_MODE_LISTENING] = "listening",
        [MUSE_MODE_THINKING] = "thinking",
        [MUSE_MODE_SPEAKING] = "speaking",
        [MUSE_MODE_ERROR] = "error",
        [MUSE_MODE_OFF] = "off",
    };
    muse_state_poke();
    bool happy = !strcmp(name, "happy");
    if (happy) {
        name = "idle";   /* where a finished turn hops to */
    }
    for (int m = 0; m < MUSE_MODE_COUNT; m++) {
        if (!strcmp(name, modes[m])) {
            muse_state_set_mode(MUSE_MODE_IDLE);   /* only idle leaves "off" */
            muse_state_set_mode((muse_mode_t)m);
            if (happy) {
                muse_state_make_happy();
            }
            return;
        }
    }
    printf("@face.error unknown face \"%s\": boot idle listening thinking speaking error off happy\n", name);
    fflush(stdout);
}

/*
 * Console-only commands; false for setup commands. Their buffers are taken
 * per command: without PSRAM, static ones would hold internal RAM for good.
 */
static bool console_command(char *line, bool whole)
{
#if CONFIG_MUSE_PHONE_BRIDGE
    if (!strcmp(line, "reader.next") || !strcmp(line, "reader.prev")) {
        muse_passport_reader_step(!strcmp(line, "reader.next") ? 1 : -1);
        return true;
    }
    if (!strcmp(line, "menu.status")) {
        printf("@menu {\"open\":%s}\n", muse_menu_is_open() ? "true" : "false");
        fflush(stdout);
        return true;
    }
    if (!strcmp(line, "clock.status")) {
        printf("@clock {\"minute\":%d}\n", muse_state_clock_minute());
        fflush(stdout);
        return true;
    }
    if (!strcmp(line, "reader.status")) {
        muse_passport_page_t page = {0};
        bool available = muse_passport_reader_page(&page);
        printf("@reader {\"available\":%s,\"page\":%d,\"pages\":%d,\"role\":\"%s\",\"role_page\":%d,\"role_pages\":%d,\"bytes\":%u}\n",
               available ? "true" : "false", page.page, page.pages, page.assistant ? "assistant" : "user",
               page.role_page, page.role_pages, (unsigned)strlen(page.text));
        fflush(stdout);
        return true;
    }
#endif
    if (!strcmp(line,"alert.test")) {
        muse_voice_request_notice();
        printf("@alert {\"requested\":true,\"volume\":%d}\n",muse_settings_volume());
        fflush(stdout);
        return true;
    }
    if (!strcmp(line, "status")) {
        size_t cap = 1024;   /* long SSID, host and VM names escaped: past 512 */
        char *json = heap_caps_malloc(cap, MUSE_BIG_CAPS);
        if (json) {
            muse_ble_status_json(json, cap);
            printf("@status {\"board\":\"%s\",\"chat\":%s,\"device\":%s}\n", muse_board->name,
                   CHAT_OVER_SERIAL, json);
            fflush(stdout);
            free(json);
        }
        return true;
    }
    bool reset = !strcmp(line, "power.reset");
    if (reset || !strcmp(line, "power")) {
        if (reset) {
            muse_battery_reset();
        }
        const char *saved = muse_battery_saved_json();
        if (saved) {
            printf("@power.saved %s\n", saved);
        }
        size_t cap = 2048;   /* two dozen power locks */
        char *json = heap_caps_malloc(cap, MUSE_BIG_CAPS);
        if (json) {
            muse_battery_json(json, cap);
            printf("@power %s\n", json);
            free(json);
        }
        fflush(stdout);
        return true;
    }
    if (!strcmp(line, "nap")) {
        muse_state_set_as_if_battery(true);
        set_asleep(true, "serial");
        s_nap_now = true;
        return true;
    }
    if (!strncmp(line, "face=", 5)) {
        set_face(line + 5);
        return true;
    }
    if (strncmp(line, "chat", 4) != 0) {
        return false;
    }
#if CONFIG_MUSE_HATCH
    if (!strcmp(line, "chat.cancel")) {
        chat_cancel();
        return true;
    }
    bool last = !strncmp(line, "chat=", 5);
    if (last || !strncmp(line, "chat+=", 6)) {
        chat_line(line + (last ? 5 : 6), last, whole);
        return true;
    }
    return false;
#else
    (void)whole;
    muse_hatch_console("error", "THIS BOARD CAN'T CHAT OVER SERIAL", NULL);
    return true;
#endif
}

/*
 * Bench testing over the USB cable: 'd' / 'u' act as the talk button going
 * down / up, so the voice path can be driven without a finger on the button;
 * 'm' plays a built-in MP3 through the reply decoder; 'a' / 's' press the
 * menu's Down / Select; 'p' sends a screenshot; 'z' / 'w' sleep and wake.
 * A line starting with '>' is a setup command, the same "key=value" text as
 * the BLE CMD characteristic, or one of the console's own: "status" prints
 * the device's state, "power" the battery meter (muse_battery.h) and
 * "power.reset" starts it over, "nap" sleeps and leaves Wi-Fi at once (as
 * two minutes asleep on battery would; 'w' rejoins), "face=" shows a face
 * (see set_face), and "chat=" sends a typed message to Hatch (see chat_line
 * and tools/muse/chat.py).
 */
static void serial_task(void *arg)
{
    if (muse_console_install(SERIAL_RX) != ESP_OK) {
        vTaskDelete(NULL);
    }
    for (;;) {
        uint8_t c;
        if (!muse_console_getc(&c)) {
            continue;
        }
        if (c == 'm') {
            muse_voice_request_mp3test();
        } else if (c == 'a' || c == 's') {
            muse_state_poke();
            muse_menu_key(c == 'a' ? MUSE_MENU_DOWN : MUSE_MENU_SELECT);
        } else if (c == 'p') {
            muse_ui_request_snapshot();
        } else if (c == 'z' || c == 'w') {
            set_asleep(c == 'z', "serial");
        } else if (c == '>') {
            char *line = heap_caps_malloc(SERIAL_LINE, MUSE_BIG_CAPS);
            char none[1];   /* no room: the line is read and dropped */
            bool whole = read_line(line ? line : none, line ? SERIAL_LINE : sizeof(none));
            if (line && !console_command(line, whole)) {
                muse_ble_command(line);
            }
            free(line);
        } else if (c == 'd' || c == 'u') {
            muse_state_poke();
            post(c == 'd' ? MUSE_PTT_DOWN : MUSE_PTT_UP, false);
        }
    }
}

esp_err_t muse_input_start(QueueHandle_t queue)
{
    s_queue = queue;
    if (xTaskCreate(input_task, "muse_input", 4096, NULL, 6, &s_input) != pdPASS) {
        return ESP_FAIL;
    }
    /* Bench-test and setup console; the input still works if it can't start. */
    xTaskCreate(serial_task, "muse_serial", 3584, NULL, 5, NULL);
    return ESP_OK;
}

void muse_input_request_power_off(void)
{
    s_power_off_requested = true;
}
