"""Check Passport battery accounting against a monotonic clock and persisted NVS."""
from pathlib import Path
import subprocess
import tempfile
import unittest


ESP32 = Path(__file__).resolve().parents[1]
STATS = ESP32 / 'components/muse'

HARNESS = r'''
#include <assert.h>
#include <string.h>
#include "passport_battery_usage.c"

static int64_t clock_us;
static stored_usage_t flash;
static bool have_saved;
static unsigned commits;

int64_t esp_timer_get_time(void) { return clock_us; }
static void advance(int seconds) { clock_us += seconds * US_PER_SEC; }
esp_err_t nvs_open(const char *name, nvs_open_mode_t mode, nvs_handle_t *out)
{
    assert(!strcmp(name, "pass_battery") && mode == NVS_READWRITE);
    *out = 1;
    return ESP_OK;
}
esp_err_t nvs_get_blob(nvs_handle_t handle, const char *key, void *value, size_t *len)
{
    assert(handle == 1 && !strcmp(key, "usage") && *len == sizeof(flash));
    if (!have_saved) return ESP_ERR_NVS_NOT_FOUND;
    memcpy(value, &flash, sizeof(flash));
    return ESP_OK;
}
esp_err_t nvs_set_blob(nvs_handle_t handle, const char *key, const void *value, size_t len)
{
    assert(handle == 1 && !strcmp(key, "usage") && len == sizeof(flash));
    memcpy(&flash, value, len);
    have_saved = true;
    return ESP_OK;
}
esp_err_t nvs_commit(nvs_handle_t handle)
{
    assert(handle == 1);
    commits++;
    return ESP_OK;
}
const char *esp_err_to_name(esp_err_t err) { (void)err; return "test error"; }

static passport_battery_usage_t read_usage(void)
{
    passport_battery_usage_t out;
    passport_battery_usage_read(&out);
    return out;
}

int main(void)
{
    passport_battery_usage_init();
    assert(!passport_battery_usage_sample(83, false));
    advance(60);
    assert(!passport_battery_usage_sample(82, false));
    assert(commits == 1 && read_usage().battery_secs == 60);
    advance(60);
    passport_battery_usage_sample(80, false);
    assert(commits == 2 && read_usage().battery_secs == 120);

    // A computer cable pauses the clock even before the battery level changes.
    assert(passport_battery_usage_sample(80, true));
    advance(90);
    passport_battery_usage_t plugged = read_usage();
    assert(plugged.charge_secs == 90 && plugged.battery_secs == 120);
    assert(passport_battery_usage_spent(&plugged) == 3);
    assert(!passport_battery_usage_sample(80, false));
    assert(!read_usage().has_last_charge);
    advance(60);
    assert(read_usage().battery_secs == 180);

    // A wall charger is marked manually. Moving to a computer keeps one session.
    passport_battery_usage_toggle_charging();
    advance(150);
    assert(passport_battery_usage_sample(85, true));
    passport_battery_usage_toggle_charging();
    assert(read_usage().usb && !read_usage().manual);
    advance(30);
    plugged = read_usage();
    assert(plugged.battery_secs == 180);
    assert(passport_battery_usage_spent(&plugged) == 3);
    assert(!passport_battery_usage_sample(88, false));
    passport_battery_usage_t finished = read_usage();
    assert(finished.battery_secs == 0 && finished.battery_start_pct == 88);
    assert(passport_battery_usage_spent(&finished) == 0);
    assert(finished.has_last_battery && finished.last_battery_secs == 180);
    assert(finished.last_charge_secs == 180 && finished.last_charge_from == 80 && finished.last_charge_to == 88);

    // Restore an active manual charge across a restart without adding off-time.
    advance(90);
    passport_battery_usage_sample(86, false);
    passport_battery_usage_toggle_charging();
    advance(120);
    passport_battery_usage_sample(91, false);
    s_usage = (stored_usage_t){.battery_start_pct = -1, .charge_start_pct = -1};
    clock_us = s_accounted_us = s_saved_us = 0;
    s_started = false;
    passport_battery_usage_init();
    advance(2);
    assert(passport_battery_usage_sample(93, false));
    assert(read_usage().manual && read_usage().battery_secs == 90 && read_usage().charge_secs == 120);
    advance(10);
    passport_battery_usage_toggle_charging();
    finished = read_usage();
    assert(!finished.manual && finished.battery_secs == 0 && finished.battery_start_pct == 93);
    assert(finished.has_last_battery && finished.last_battery_secs == 90);
    assert(finished.last_charge_secs == 130 && finished.last_charge_from == 86 && finished.last_charge_to == 93);
}
'''


class PassportBatteryUsageTest(unittest.TestCase):
    def test_charging_is_excluded_and_saved_across_boots(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'usage.c'
            binary = Path(tmp) / 'usage'
            source.write_text(HARNESS)
            subprocess.run(['cc', '-std=gnu11', '-Wall', '-Wextra', '-Werror', '-I', str(STATS),
                            '-I', str(ESP32 / 'tests/battery_fakes'), '-I', str(ESP32 / 'tests/link_fakes'),
                            str(source), '-o', str(binary)], check=True, capture_output=True, text=True)
            result = subprocess.run([str(binary)], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
