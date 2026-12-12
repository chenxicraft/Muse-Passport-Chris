/* Copyright (c) Meta Platforms, Inc. and affiliates. */
#pragma once
#include "lvgl.h"
#include "muse_state.h"
void passport_avatar_init(void);
enum { PASSPORT_AVATAR_FULL_SIDE = 190, PASSPORT_AVATAR_SCALE_STEPS = 3 };
int passport_avatar_side(bool small, unsigned step);
const char *passport_avatar_frame(muse_mode_t mode, bool small, unsigned tick, bool grayscale, unsigned step);
