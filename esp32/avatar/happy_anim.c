/* SPDX-License-Identifier: Apache-2.0 */
#include "happy_anim.h"
#if CONFIG_HOMEHUB_DISPLAY
const uint16_t happy_anim_palette[] = {0, 0x8d3a, 0x9edf};
const uint8_t happy_anim_frames[HAPPY_ANIM_FRAMES][HAPPY_ANIM_HEIGHT * HAPPY_ANIM_WIDTH] = {
    {0,0,0,2,2,0,0,0, 0,1,1,1,1,1,1,0, 0,1,2,2,2,2,1,0,
     0,1,1,2,2,1,1,0, 0,1,2,2,2,2,1,0, 0,1,2,1,1,2,1,0,
     0,1,1,1,1,1,1,0, 0,0,0,0,0,0,0,0},
    {0,0,0,2,2,0,0,0, 0,1,1,1,1,1,1,0, 0,1,2,2,2,2,1,0,
     0,1,2,2,2,2,1,0, 0,1,2,2,2,2,1,0, 0,1,2,1,1,2,1,0,
     0,1,1,1,1,1,1,0, 0,0,0,0,0,0,0,0},
};
#endif
