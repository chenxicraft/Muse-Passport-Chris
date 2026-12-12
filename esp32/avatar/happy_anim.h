/* SPDX-License-Identifier: Apache-2.0 */
#pragma once
#include <stdint.h>
#include "sdkconfig.h"
#define HAPPY_ANIM_WIDTH 8
#define HAPPY_ANIM_HEIGHT 8
#define HAPPY_ANIM_FRAMES 2
#define HAPPY_ANIM_FRAME_MS 400
#if CONFIG_HOMEHUB_DISPLAY
extern const uint16_t happy_anim_palette[3];
extern const uint8_t happy_anim_frames[HAPPY_ANIM_FRAMES][HAPPY_ANIM_HEIGHT * HAPPY_ANIM_WIDTH];
#endif
