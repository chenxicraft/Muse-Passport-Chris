/* SPDX-License-Identifier: Apache-2.0 */
#include "muse_pixel.h"

static int side;
static unsigned blink;

uint32_t muse_pixel_accent(muse_mode_t mode)
{
    return mode == MUSE_MODE_LISTENING ? 0x6bc7b0 : 0x3c516a;
}

void muse_pixel_set_size(int px)
{
    side = px;
}

void muse_pixel_render(const muse_pose_t *pose)
{
    blink = (unsigned)(pose->t * 10) % 40 == 0;
}

static uint16_t pixel(int x, int y)
{
    if (y >= 9 && y < 14 && x >= 29 && x < 35) return 0x6e36;
    if (x < 8 || x >= 56 || y < 14 || y >= 53) return 0;
    if (x < 12 || x >= 52 || y < 18 || y >= 49) return 0x3a8d;
    bool eye = y >= 28 && y < (blink ? 29 : 33) &&
               ((x >= 20 && x < 24) || (x >= 39 && x < 43));
    bool mouth = x >= 29 && x < 35 && y >= 39 && y < 41;
    return eye || mouth ? 0x320a : 0xdf9e;
}

void muse_pixel_scale(uint16_t *dst, int stride_px, int x0, int x1, int y0, int y1)
{
    if (side <= 0) return;
    for (int y = y0; y <= y1; ++y, dst += stride_px)
        for (int x = x0; x <= x1; ++x) dst[x - x0] = pixel(x * 64 / side, y * 64 / side);
}
