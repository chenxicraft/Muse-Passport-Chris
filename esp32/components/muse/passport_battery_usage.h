/* SPDX-License-Identifier: Apache-2.0 */
#pragma once

#include <stdbool.h>
#include <stdint.h>

typedef struct {
    bool started, manual, usb, has_last_charge, has_last_battery;
    int pct, battery_start_pct, charge_start_pct, last_charge_from, last_charge_to;
    int64_t battery_secs, charge_secs, last_charge_secs, last_battery_secs;
} passport_battery_usage_t;

void passport_battery_usage_init(void);
/* True while USB host power or the manual charging mark excludes this interval. */
bool passport_battery_usage_sample(int pct, bool usb_host);
void passport_battery_usage_toggle_charging(void);
void passport_battery_usage_read(passport_battery_usage_t *out);
/* Battery percentage points used this cycle, excluding the charging interval. */
int passport_battery_usage_spent(const passport_battery_usage_t *usage);
