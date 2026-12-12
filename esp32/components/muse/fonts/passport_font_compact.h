/* SPDX-License-Identifier: Apache-2.0 */
#pragma once
#include "lvgl.h"

#define PASSPORT_GLYPH_BLOCK 16
#define PASSPORT_GLYPH_MAX_WIDTH 32
#define PASSPORT_PREFIX_BITS 10
#define PASSPORT_REPEAT_ABOVE 256

typedef struct {
    uint16_t advance;
    uint8_t width, height;
    int8_t x, y;
} passport_glyph_metrics_t;

typedef struct {
    const uint8_t *bitmap;
    const uint16_t (*prefix)[1 << PASSPORT_PREFIX_BITS];
    const uint8_t *lengths;
    const uint32_t *block_offsets;
    const void *metric_ids;
    const passport_glyph_metrics_t *metrics;
    const lv_font_fmt_txt_cmap_t *cmaps;
    uint16_t cmap_count;
    uint8_t bpp;
    bool wide_metric_ids;
} passport_font_data_t;

bool passport_font_glyph(const lv_font_t *font, lv_font_glyph_dsc_t *out, uint32_t letter, uint32_t next);
const void *passport_font_bitmap(lv_font_glyph_dsc_t *glyph, lv_draw_buf_t *buffer);
