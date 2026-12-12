/* SPDX-License-Identifier: Apache-2.0 */
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define PASSPORT_OTA_MAX_REQUEST 4101
#define PASSPORT_OTA_REPLY_SIZE 6
#define PASSPORT_OTA_WINDOW_BLOCKS 4
enum {
    PASSPORT_OTA_START = 1,
    PASSPORT_OTA_WRITE_MORE = 6,
    PASSPORT_OTA_WRITE_MORE_LZ4,
    PASSPORT_OTA_WRITE_LZ4,
    PASSPORT_OTA_WRITE_MORE_DEFLATE,
    PASSPORT_OTA_WRITE_DEFLATE,
};
uint32_t passport_ota_build(void);
bool passport_ota_active(void);
void passport_ota_expire(void);
/* Runs on the authenticated BLE bridge worker. Returns true to reboot after ACK. */
bool passport_ota_request(const uint8_t *data, size_t len, uint8_t reply[PASSPORT_OTA_REPLY_SIZE]);
