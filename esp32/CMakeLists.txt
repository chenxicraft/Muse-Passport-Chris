# Copyright (c) Meta Platforms, Inc. and affiliates.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

cmake_minimum_required(VERSION 3.16)
include("${CMAKE_CURRENT_LIST_DIR}/cmake/project.cmake")
project(muse-gadget)
include("${CMAKE_CURRENT_LIST_DIR}/cmake/validate_config.cmake")
if(CONFIG_MUSE_BOARD_FOLOTOY_PASSPORT AND CONFIG_LV_USE_LZ4)
    # LVGL 9.5 prints an int bitfield with a uint32_t format when LZ4 is enabled.
    idf_component_get_property(passport_lvgl_dir lvgl__lvgl COMPONENT_DIR)
    idf_component_get_property(passport_lvgl_lib lvgl__lvgl COMPONENT_LIB)
    set_property(SOURCE "${passport_lvgl_dir}/src/libs/bin_decoder/lv_bin_decoder.c"
        TARGET_DIRECTORY ${passport_lvgl_lib} APPEND PROPERTY COMPILE_OPTIONS -Wno-error=format)
endif()
