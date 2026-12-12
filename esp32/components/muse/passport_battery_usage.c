/* SPDX-License-Identifier: Apache-2.0 */
#include "passport_battery_usage.h"
#include <stddef.h>

#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "nvs.h"

#define STATS_SCHEMA 1
#define US_PER_SEC 1000000LL
#define SAVE_INTERVAL_US (120 * US_PER_SEC)

static const char *TAG = "passport_battery";
static const char *STATS_KEY = "usage";

typedef struct {
    int64_t battery_us, charge_us, last_charge_us, last_battery_us;
    uint32_t schema;
    int8_t battery_start_pct, charge_start_pct, last_charge_from, last_charge_to;
    uint8_t manual, external, session_marked, has_last_charge, has_last_battery;
} stored_usage_t;

static stored_usage_t s_usage = {
    .schema = STATS_SCHEMA,
    .battery_start_pct = -1, .charge_start_pct = -1,
    .last_charge_from = -1, .last_charge_to = -1,
};
static SemaphoreHandle_t s_lock;
static nvs_handle_t s_nvs;
static bool s_can_save, s_started, s_usb;
static int s_pct = -1;
static int64_t s_accounted_us, s_saved_us;

static void account_until(int64_t now)
{
    if (s_started) {
        int64_t elapsed = now - s_accounted_us;
        if (s_usage.external) s_usage.charge_us += elapsed;
        else s_usage.battery_us += elapsed;
    }
    s_accounted_us = now;
}

static void save(int64_t now)
{
    s_saved_us = now;
    if (!s_can_save) return;
    esp_err_t err = nvs_set_blob(s_nvs, STATS_KEY, &s_usage, sizeof(s_usage));
    if (err == ESP_OK) err = nvs_commit(s_nvs);
    if (err != ESP_OK) ESP_LOGW(TAG, "Save battery statistics: %s", esp_err_to_name(err));
}

/* A brief USB connection pauses the battery timer. A real top-up starts a
 * new battery run at the new level and leaves the previous charge visible. */
static bool update_source(void)
{
    bool external = s_usb || s_usage.manual;
    if (external == s_usage.external) return false;
    if (external) {
        s_usage.charge_us = 0;
        s_usage.charge_start_pct = s_pct;
        s_usage.session_marked = s_usage.manual;
    } else {
        bool topped_up = s_usage.charge_start_pct >= 0 && s_pct > s_usage.charge_start_pct;
        if (topped_up || s_usage.session_marked) {
            s_usage.has_last_charge = true;
            s_usage.last_charge_us = s_usage.charge_us;
            s_usage.last_charge_from = s_usage.charge_start_pct;
            s_usage.last_charge_to = s_pct;
        }
        if (topped_up) {
            s_usage.has_last_battery = s_usage.battery_start_pct >= 0 && s_usage.battery_us > 0;
            s_usage.last_battery_us = s_usage.battery_us;
            s_usage.battery_us = 0;
            s_usage.battery_start_pct = s_pct;
        }
        s_usage.charge_us = 0;
        s_usage.session_marked = false;
    }
    s_usage.external = external;
    return true;
}

void passport_battery_usage_init(void)
{
    s_lock = xSemaphoreCreateMutex();
    if (!s_lock) return;
    s_can_save = nvs_open("pass_battery", NVS_READWRITE, &s_nvs) == ESP_OK;
    if (!s_can_save) return;
    stored_usage_t stored;
    size_t size = sizeof(stored);
    if (nvs_get_blob(s_nvs, STATS_KEY, &stored, &size) == ESP_OK
        && size == sizeof(stored) && stored.schema == STATS_SCHEMA) {
        s_usage = stored;
    }
}

bool passport_battery_usage_sample(int pct, bool usb_host)
{
    if (!s_lock) return usb_host;
    xSemaphoreTake(s_lock, portMAX_DELAY);
    int64_t now = esp_timer_get_time();
    account_until(now);
    s_started = true;
    s_usb = usb_host;
    s_pct = pct >= 0 && pct <= 100 ? pct : -1;
    bool changed = update_source();
    if (s_usage.battery_start_pct < 0 && !s_usage.external && s_pct >= 0) {
        s_usage.battery_start_pct = s_pct;
        changed = true;
    }
    if (changed || now - s_saved_us >= SAVE_INTERVAL_US) save(now);
    bool external = s_usage.external;
    xSemaphoreGive(s_lock);
    return external;
}

void passport_battery_usage_toggle_charging(void)
{
    if (!s_lock) return;
    xSemaphoreTake(s_lock, portMAX_DELAY);
    if (s_started && (!s_usb || s_usage.manual)) {
        int64_t now = esp_timer_get_time();
        account_until(now);
        s_usage.manual = !s_usage.manual;
        // Keep the mark when a wall charger is exchanged for a USB host.
        if (s_usage.manual) s_usage.session_marked = true;
        update_source();
        save(now);
    }
    xSemaphoreGive(s_lock);
}

void passport_battery_usage_read(passport_battery_usage_t *out)
{
    *out = (passport_battery_usage_t){ .pct = -1 };
    if (!s_lock) return;
    xSemaphoreTake(s_lock, portMAX_DELAY);
    account_until(esp_timer_get_time());
    *out = (passport_battery_usage_t){
        .started = s_started, .manual = s_usage.manual, .usb = s_usb,
        .has_last_charge = s_usage.has_last_charge,
        .has_last_battery = s_usage.has_last_battery,
        .pct = s_pct, .battery_start_pct = s_usage.battery_start_pct,
        .charge_start_pct = s_usage.charge_start_pct,
        .last_charge_from = s_usage.last_charge_from, .last_charge_to = s_usage.last_charge_to,
        .battery_secs = s_usage.battery_us / US_PER_SEC,
        .charge_secs = s_usage.charge_us / US_PER_SEC,
        .last_charge_secs = s_usage.last_charge_us / US_PER_SEC,
        .last_battery_secs = s_usage.last_battery_us / US_PER_SEC,
    };
    xSemaphoreGive(s_lock);
}

int passport_battery_usage_spent(const passport_battery_usage_t *usage)
{
    int end = usage->manual || usage->usb ? usage->charge_start_pct : usage->pct;
    if (usage->battery_start_pct < 0 || end < 0) return -1;
    int spent = usage->battery_start_pct - end;
    return spent > 0 ? spent : 0;
}
