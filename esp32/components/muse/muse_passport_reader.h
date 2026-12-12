/* SPDX-License-Identifier: Apache-2.0 */
#pragma once
#include <stdbool.h>
#include "sdkconfig.h"
#include "muse_state.h"

enum {
    MUSE_PASSPORT_PAGE_COLUMNS = 10,
    MUSE_PASSPORT_PAGE_LINES_MAX = 11,
    /* Four UTF-8 bytes per character, plus line breaks and the terminator. */
    MUSE_PASSPORT_PAGE_CAPACITY = MUSE_PASSPORT_PAGE_LINES_MAX * (4 * MUSE_PASSPORT_PAGE_COLUMNS + 1),
};

typedef struct {
    char text[MUSE_PASSPORT_PAGE_CAPACITY];
    int page, pages, role_page, role_pages;
    bool assistant, truncated, ready, chat_layout;
    char question[MUSE_PASSPORT_PAGE_CAPACITY];
} muse_passport_page_t;

#if CONFIG_MUSE_PHONE_BRIDGE
void muse_passport_reader_start(void);
/* All calls are safe from voice, input and LVGL tasks. */
void muse_passport_reader_note(const char *identifier);
void muse_passport_reader_step(int direction);
void muse_passport_reader_home(void);
bool muse_passport_reader_incoming(const char *note, const char *preview);
bool muse_passport_reader_at_home(void);
bool muse_passport_reader_waiting(void);
/* A NULL out only checks whether reading content is available. */
bool muse_passport_reader_page(muse_passport_page_t *out);
uint32_t muse_passport_reader_speech_begin(const char *note, const char *message);
void muse_passport_reader_speech_position(uint32_t generation, uint32_t offset);
bool muse_passport_reader_following(void);
void muse_passport_reader_resume(void);
#else
static inline void muse_passport_reader_start(void) {}
static inline void muse_passport_reader_note(const char *identifier) { (void)identifier; }
static inline void muse_passport_reader_step(int direction) { (void)direction; }
static inline void muse_passport_reader_home(void) {}
static inline bool muse_passport_reader_incoming(const char *note, const char *preview) { (void)note; (void)preview; return false; }
static inline bool muse_passport_reader_at_home(void) { return false; }
static inline bool muse_passport_reader_page(muse_passport_page_t *out) { (void)out; return false; }
static inline bool muse_passport_reader_following(void) { return false; }
static inline void muse_passport_reader_resume(void) {}
#endif
