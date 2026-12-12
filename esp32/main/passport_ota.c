/* SPDX-License-Identifier: Apache-2.0 */
#include "passport_ota.h"

#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "esp_app_desc.h"
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_timer.h"
#include "muse_state.h"
#include "miniz.h"
#include "psa/crypto.h"
#include "passport_ota_public.h"
#include "src/libs/lz4/lz4.h"

#define MANIFEST_DATA 48
#define MANIFEST_SIZE (MANIFEST_DATA + 64)
#define VERSION_PREFIX "1.0.5-ota."
#define IDLE_US (5LL * 60 * 1000000)

enum { WRITE = 2, FINISH, CANCEL, STATUS };
enum { OK, BAD_REQUEST, BAD_SIGNATURE, OLD_VERSION, BUSY, POWER_LOW,
       FLASH_FAILURE, OFFSET_ERROR, INCOMPLETE, BAD_IMAGE, VERIFY_PENDING };

static struct {
    esp_ota_handle_t handle;
    const esp_partition_t *target;
    psa_hash_operation_t hash;
    uint8_t manifest[MANIFEST_DATA];
    uint8_t *decoded;
    tinfl_decompressor *inflater;
    uint32_t size, offset;
    int64_t started, last_write, erase_us, program_us;
} update;
static atomic_bool active;

static uint32_t get32(const uint8_t *p)
{
    return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

uint32_t passport_ota_build(void)
{
    const char *version = esp_app_get_description()->version;
    unsigned build = 0;
    char extra;
    return sscanf(version, VERSION_PREFIX "%u%c", &build, &extra) == 1 ? build : 0;
}

bool passport_ota_active(void) { return atomic_load(&active); }

static void clear_update(void)
{
    if (update.handle) esp_ota_abort(update.handle);
    psa_hash_abort(&update.hash);
    free(update.decoded);
    free(update.inflater);
    memset(&update, 0, sizeof(update));
    atomic_store(&active, false);
}

void passport_ota_expire(void)
{
    if (passport_ota_active() && esp_timer_get_time() - update.last_write >= IDLE_US) clear_update();
}

static bool valid_signature(const uint8_t *manifest)
{
    if (psa_crypto_init() != PSA_SUCCESS) return false;
    psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_VERIFY_MESSAGE);
    psa_set_key_algorithm(&attr, PSA_ALG_ECDSA(PSA_ALG_SHA_256));
    psa_set_key_type(&attr, PSA_KEY_TYPE_ECC_PUBLIC_KEY(PSA_ECC_FAMILY_SECP_R1));
    psa_set_key_bits(&attr, 256);
    psa_key_id_t key;
    if (psa_import_key(&attr, ota_public_key, sizeof(ota_public_key), &key) != PSA_SUCCESS) return false;
    psa_status_t status = psa_verify_message(key, PSA_ALG_ECDSA(PSA_ALG_SHA_256), manifest,
                                             MANIFEST_DATA, manifest + MANIFEST_DATA, 64);
    psa_destroy_key(key);
    return status == PSA_SUCCESS;
}

static int start(const uint8_t *m, size_t len)
{
    if (len != MANIFEST_SIZE || memcmp(m, "PASSOTA1", 8)) return BAD_REQUEST;
    const uint32_t build = get32(m + 8), size = get32(m + 12);
    if (build <= passport_ota_build() || build > 999999999U) return OLD_VERSION;
    const esp_partition_t *next = esp_ota_get_next_update_partition(NULL);
    if (!next || next == esp_ota_get_running_partition() || size < 4096 || size > next->size) return BAD_REQUEST;
    if (!valid_signature(m)) return BAD_SIGNATURE;
    if (passport_ota_active()) {
        if (memcmp(update.manifest, m, MANIFEST_DATA)) return BUSY;
        update.last_write = esp_timer_get_time();
        return OK;  /* Resume from the last flash-confirmed byte after a BLE interruption. */
    }
    const muse_mode_t mode = muse_state_mode(NULL);
    if (mode == MUSE_MODE_BOOT || mode == MUSE_MODE_LISTENING || mode == MUSE_MODE_THINKING) return BUSY;
    const muse_power_t power = muse_state_power();
    if (!power.usb && power.battery_pct < 30) return POWER_LOW;
    atomic_store(&active, true);
    update.target = next;
    update.size = size;
    update.started = update.last_write = esp_timer_get_time();
    memcpy(update.manifest, m, MANIFEST_DATA);
    if (psa_hash_setup(&update.hash, PSA_ALG_SHA_256) != PSA_SUCCESS) {
        clear_update();
        return FLASH_FAILURE;
    }
    // A contiguous erase lets the flash driver use 64 KiB block erases.
    int64_t erase_started = esp_timer_get_time();
    if (esp_ota_begin(next, size, &update.handle) != ESP_OK) {
        clear_update();
        return FLASH_FAILURE;
    }
    update.last_write = esp_timer_get_time();
    update.erase_us = update.last_write - erase_started;
    ESP_LOGI("link.passport_ota","prepared %lu bytes in %lld ms",
        (unsigned long)size, (long long)(update.erase_us / 1000));
    return OK;
}

enum ota_encoding { OTA_RAW, OTA_LZ4, OTA_DEFLATE };

static int write_chunk(const uint8_t *data, size_t len, enum ota_encoding encoding)
{
    if (!update.handle || len <= 4 || len > PASSPORT_OTA_MAX_REQUEST - 1) return BAD_REQUEST;
    uint32_t offset = get32(data);
    data += 4;
    len -= 4;
    size_t written = len;
    if (encoding != OTA_RAW) {
        if (len <= 2) return BAD_REQUEST;
        written = data[0] | (unsigned)data[1] << 8;
        if (written == 0 || written > 4096) return BAD_REQUEST;
    }
    if (offset < update.offset && written <= update.offset - offset) return OK;
    if (offset != update.offset || written > update.size - update.offset) return OFFSET_ERROR;
    if (encoding != OTA_RAW) {
        if (!update.decoded) update.decoded = malloc(4096);
        if (!update.decoded) return FLASH_FAILURE;
        if (encoding == OTA_LZ4) {
            if (LZ4_decompress_safe((const char *)data + 2, (char *)update.decoded, len - 2, written) != (int)written) {
                return BAD_REQUEST;
            }
        } else {
            /* The ROM decoder has large tables. Keep them off the bridge task stack. */
            if (!update.inflater) update.inflater = malloc(sizeof(*update.inflater));
            if (!update.inflater) return FLASH_FAILURE;
            tinfl_init(update.inflater);
            size_t consumed = len - 2, produced = written;
            tinfl_status status = tinfl_decompress(update.inflater, data + 2, &consumed,
                update.decoded, update.decoded, &produced, TINFL_FLAG_USING_NON_WRAPPING_OUTPUT_BUF);
            if (status != TINFL_STATUS_DONE || consumed != len - 2 || produced != written) return BAD_REQUEST;
        }
        data = update.decoded;
    }
    int64_t write_started = esp_timer_get_time();
    esp_err_t write_result = esp_ota_write(update.handle, data, written);
    update.program_us += esp_timer_get_time() - write_started;
    if (write_result != ESP_OK || psa_hash_update(&update.hash, data, written) != PSA_SUCCESS) {
        clear_update();
        return FLASH_FAILURE;
    }
    update.offset += written;
    update.last_write = esp_timer_get_time();
    return OK;
}

static int finish(void)
{
    if (!update.handle || update.offset != update.size) return INCOMPLETE;
    uint8_t digest[32];
    size_t digest_size = 0;
    if (psa_hash_finish(&update.hash, digest, sizeof(digest), &digest_size) != PSA_SUCCESS
        || digest_size != sizeof(digest) || memcmp(digest, update.manifest + 16, sizeof(digest))) {
        clear_update();
        return BAD_IMAGE;
    }
    const esp_partition_t *target = update.target;
    esp_ota_handle_t handle = update.handle;
    update.handle = 0;  /* End frees the handle, including on error. */
    esp_app_desc_t description;
    char version[32];
    snprintf(version, sizeof(version), VERSION_PREFIX "%lu", (unsigned long)get32(update.manifest + 8));
    if (esp_ota_end(handle) != ESP_OK
        || esp_ota_get_partition_description(target, &description) != ESP_OK
        || strncmp(description.version, version, sizeof(description.version))
        || esp_ota_set_boot_partition(target) != ESP_OK) {
        clear_update();
        return BAD_IMAGE;
    }
    ESP_LOGI("link.passport_ota","wrote %lu bytes: total=%lld ms, erase=%lld ms, program=%lld ms",
        (unsigned long)update.size, (long long)((esp_timer_get_time() - update.started) / 1000),
        (long long)(update.erase_us / 1000), (long long)(update.program_us / 1000));
    clear_update();
    return OK;
}

bool passport_ota_request(const uint8_t *data, size_t len, uint8_t reply[PASSPORT_OTA_REPLY_SIZE])
{
    passport_ota_expire();
    uint8_t op = len ? data[0] : 0;
    int code = BAD_REQUEST;
    if (op == PASSPORT_OTA_START) code = start(data + 1, len - 1);
    else if (op == WRITE || op == PASSPORT_OTA_WRITE_MORE) code = write_chunk(data + 1, len - 1, OTA_RAW);
    else if (op == PASSPORT_OTA_WRITE_LZ4 || op == PASSPORT_OTA_WRITE_MORE_LZ4) {
        code = write_chunk(data + 1, len - 1, OTA_LZ4);
    } else if (op == PASSPORT_OTA_WRITE_DEFLATE || op == PASSPORT_OTA_WRITE_MORE_DEFLATE) {
        code = write_chunk(data + 1, len - 1, OTA_DEFLATE);
    }
    else if (op == FINISH && len == 1) code = finish();
    else if (op == CANCEL && len == 1) { clear_update(); code = OK; }
    else if (op == STATUS && len == 1) {
        esp_ota_img_states_t state;
        esp_err_t err = esp_ota_get_state_partition(esp_ota_get_running_partition(), &state);
        code = err != ESP_OK ? FLASH_FAILURE : state == ESP_OTA_IMG_VALID ? OK : VERIFY_PENDING;
    }
    uint32_t value = op == STATUS ? passport_ota_build() : update.offset;
    reply[0] = op;
    reply[1] = code;
    for (unsigned i = 0; i < 4; i++) reply[2 + i] = (uint8_t)(value >> (8 * i));
    return op == FINISH && code == OK;
}
