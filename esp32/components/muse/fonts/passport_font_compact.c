/* SPDX-License-Identifier: Apache-2.0 */
#include "passport_font_compact.h"

/* Keep LVGL's original maps. The converter only emits these three types. */
static uint32_t glyph_id(const passport_font_data_t *font, uint32_t letter)
{
    for (unsigned i = 0; i < font->cmap_count; i++) {
        const lv_font_fmt_txt_cmap_t *map = &font->cmaps[i];
        uint32_t relative = letter - map->range_start;
        if (relative >= map->range_length) continue;
        if (map->type == LV_FONT_FMT_TXT_CMAP_FORMAT0_TINY) {
            return map->glyph_id_start + relative;
        }
        if (map->type == LV_FONT_FMT_TXT_CMAP_FORMAT0_FULL) {
            const uint8_t *offsets = map->glyph_id_ofs_list;
            if (relative && !offsets[relative]) continue;
            return map->glyph_id_start + offsets[relative];
        }
        if (map->type == LV_FONT_FMT_TXT_CMAP_SPARSE_TINY) {
            unsigned lo = 0, hi = map->list_length;
            while (lo < hi) {
                unsigned mid = lo + (hi - lo) / 2;
                unsigned cp = map->unicode_list[mid];
                if (cp == relative) return map->glyph_id_start + mid;
                if (cp < relative) lo = mid + 1;
                else hi = mid;
            }
        }
        return 0;
    }
    return 0;
}

bool passport_font_glyph(const lv_font_t *font, lv_font_glyph_dsc_t *out, uint32_t letter, uint32_t next)
{
    (void)next; // The Passport fonts have no kerning.
    const passport_font_data_t *data = font->dsc;
    bool tab = letter == '\t';
    uint32_t id = glyph_id(data, tab ? ' ' : letter);
    if (!id) return false;
    unsigned metric_id = data->wide_metric_ids ? ((const uint16_t *)data->metric_ids)[id]
                                              : ((const uint8_t *)data->metric_ids)[id];
    const passport_glyph_metrics_t *metric = &data->metrics[metric_id];
    out->adv_w = ((tab ? 2 : 1) * metric->advance + 8) >> 4;
    out->box_w = (tab ? 2 : 1) * metric->width;
    out->box_h = metric->height;
    out->ofs_x = metric->x;
    out->ofs_y = metric->y;
    out->stride = 0;
    out->format = data->bpp;
    out->is_placeholder = false;
    out->gid.index = id;
    return true;
}

const void *passport_font_bitmap(lv_font_glyph_dsc_t *glyph, lv_draw_buf_t *buffer)
{
    const passport_font_data_t *data = glyph->resolved_font->dsc;
    uint32_t id = glyph->gid.index;
    if (!id || !glyph->box_w || !glyph->box_h || glyph->req_raw_bitmap) return NULL;
    uint32_t block = id / PASSPORT_GLYPH_BLOCK;
    uint32_t offset = data->block_offsets[block];
    for (uint32_t i = block * PASSPORT_GLYPH_BLOCK; i < id; i++) {
        offset += data->lengths[i];
    }

    /* Each symbol holds a packed group of pixels or copies the group above.
     * Decode straight into LVGL's A8 buffer using the original alpha levels. */
    const uint8_t *input = data->bitmap + offset;
    uint8_t above[PASSPORT_GLYPH_MAX_WIDTH / 2] = {0};
    unsigned pixels_per_group = data->bpp == 4 ? 2 : 4;
    unsigned groups = (glyph->box_w + pixels_per_group - 1) / pixels_per_group;
    unsigned stride = lv_draw_buf_width_to_stride(glyph->box_w, LV_COLOR_FORMAT_A8);
    unsigned shift = 8 - data->bpp;
    unsigned alpha_scale = data->bpp == 4 ? 17 : 85;
    unsigned bit = 0;
    uint8_t *row = buffer->data;
    for (unsigned y = 0; y < glyph->box_h; y++, row += stride) {
        unsigned left = 0;
        unsigned x = 0;
        for (unsigned group = 0; group < groups; group++) {
            unsigned upper = above[group];
            unsigned context = (upper != 0) * 2 + (left != 0);
            /* Two bytes of padding at the end of the font allow lookahead. */
            const uint8_t *p = input + (bit >> 3);
            uint32_t window = ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2];
            unsigned prefix = (window >> (24 - PASSPORT_PREFIX_BITS - (bit & 7))) &
                              ((1u << PASSPORT_PREFIX_BITS) - 1);
            unsigned entry = data->prefix[context][prefix];
            bit += entry & 15;
            unsigned packed = entry >> 4;
            if (packed == PASSPORT_REPEAT_ABOVE) packed = upper;
            above[group] = packed;
            left = packed;
            unsigned count = LV_MIN(pixels_per_group, glyph->box_w - x);
            for (unsigned i = 0; i < count; i++) {
                row[x++] = (packed >> shift) * alpha_scale;
                packed = (packed << data->bpp) & 255;
            }
        }
    }
    lv_draw_buf_flush_cache(buffer, NULL);
    return buffer;
}
