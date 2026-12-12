/* The built-in LVGL BIN decoder reads these indexed sprites one row at a time.
 * Expose each frame as a read-only file, decoding at most one 1 KiB block per
 * open image. Grayscale changes only the three color channels of the palette. */
#include "passport_avatar.h"
#include "src/libs/lz4/lz4.h"
#include <stdlib.h>
#include <string.h>

typedef struct {
    uint16_t first_block;
    uint16_t side;
} avatar_frame_t;
#include "passport_avatar_frames.h"
extern const uint8_t avatar_data[] asm("_binary_passport_avatar_lz4_start");

typedef struct {
    const avatar_frame_t *frame;
    uint16_t side;
    uint32_t position;
    uint32_t cached_block;
    uint8_t *decoded;
    bool grayscale;
} avatar_file_t;

enum { PALETTE_BYTES = 256 * 4 };

int passport_avatar_side(bool small, unsigned step)
{
    if (small) return 32;
    return PASSPORT_AVATAR_FULL_SIDE - 6 * (int)(PASSPORT_AVATAR_SCALE_STEPS - LV_MIN(step, PASSPORT_AVATAR_SCALE_STEPS));
}

static uint32_t payload_size(uint16_t side)
{
    return PALETTE_BYTES + (uint32_t)side * side;
}

static void * open_frame(lv_fs_drv_t *driver, const char *path, lv_fs_mode_t mode)
{
    (void)driver;
    if (mode != LV_FS_MODE_RD || path[0] < '0' || path[0] > '9') return NULL;
    char *end;
    unsigned long id = strtoul(path, &end, 10);
    if (id >= sizeof(frames) / sizeof(frames[0])) return NULL;
    bool grayscale = !strcmp(end, "g.bin");
    unsigned step;
    if (grayscale) step = 0;
    else if (!strcmp(end, ".bin")) step = PASSPORT_AVATAR_SCALE_STEPS;
    else if (end[0] == 's' && end[1] >= '0' && end[1] <= '2' && !strcmp(end + 2, ".bin")) step = end[1] - '0';
    else return NULL;
    avatar_file_t *file = lv_malloc_zeroed(sizeof(*file));
    if (!file) return NULL;
    file->frame = &frames[id];
    file->side = passport_avatar_side(file->frame->side == 32, step);
    file->cached_block = UINT32_MAX;
    file->grayscale = grayscale;
    return file;
}

static lv_fs_res_t close_frame(lv_fs_drv_t *driver, void *handle)
{
    (void)driver;
    avatar_file_t *file = handle;
    lv_free(file->decoded);
    lv_free(file);
    return LV_FS_RES_OK;
}

static lv_fs_res_t read_frame(lv_fs_drv_t *driver, void *handle, void *buf,
                             uint32_t requested, uint32_t *count)
{
    (void)driver;
    avatar_file_t *file = handle;
    const avatar_frame_t *frame = file->frame;
    uint32_t size = payload_size(file->side);
    const lv_image_header_t header = {
        .magic = LV_IMAGE_HEADER_MAGIC, .cf = LV_COLOR_FORMAT_I8,
        .w = file->side, .h = file->side, .stride = file->side,
    };
    *count = 0;
    while (requested && file->position < sizeof(header) + size) {
        const uint8_t *source;
        uint32_t available;
        if (file->position < sizeof(header)) {
            source = (const uint8_t *)&header + file->position;
            available = sizeof(header) - file->position;
        } else {
            uint32_t at = file->position - sizeof(header);
            bool scaled = file->side != frame->side && at >= PALETTE_BYTES;
            if (scaled) {
                uint32_t pos = at - PALETTE_BYTES;
                uint32_t x = pos % file->side;
                uint32_t y = pos / file->side;
                // Sample the center of each destination pixel from the original indexed frame.
                uint32_t sx = (x * frame->side + frame->side / 2) / file->side;
                uint32_t sy = (y * frame->side + frame->side / 2) / file->side;
                at = PALETTE_BYTES + sy * frame->side + sx;
            }
            uint32_t block_start = at / AVATAR_BLOCK_SIZE * AVATAR_BLOCK_SIZE;
            uint32_t block = frame->first_block + at / AVATAR_BLOCK_SIZE;
            uint32_t raw_size = LV_MIN(payload_size(frame->side) - block_start, AVATAR_BLOCK_SIZE);
            uint32_t encoded_size = block_offsets[block + 1] - block_offsets[block];
            source = avatar_data + block_offsets[block];
            bool gray_palette = file->grayscale && block == frame->first_block;
            if (encoded_size != raw_size || gray_palette) {
                if (!file->decoded) file->decoded = lv_malloc(AVATAR_BLOCK_SIZE);
                if (!file->decoded) return LV_FS_RES_OUT_OF_MEM;
                if (file->cached_block != block) {
                    if (encoded_size == raw_size) {
                        memcpy(file->decoded, source, raw_size);
                    } else if (LZ4_decompress_safe((const char *)source, (char *)file->decoded,
                                            encoded_size, raw_size) != (int)raw_size) {
                        return LV_FS_RES_FS_ERR;
                    }
                    if (gray_palette) {
                        for (uint32_t i = 0; i < raw_size; i += 4) {
                            uint8_t *bgra = file->decoded + i;
                            uint8_t gray = (29 * bgra[0] + 150 * bgra[1] + 77 * bgra[2] + 128) >> 8;
                            bgra[0] = bgra[1] = bgra[2] = gray;
                        }
                    }
                    file->cached_block = block;
                }
                source = file->decoded;
            }
            source += at - block_start;
            available = scaled ? 1 : raw_size - (at - block_start);
        }
        uint32_t copied = LV_MIN(available, requested);
        memcpy((uint8_t *)buf + *count, source, copied);
        file->position += copied;
        *count += copied;
        requested -= copied;
    }
    return LV_FS_RES_OK;
}

static lv_fs_res_t seek_frame(lv_fs_drv_t *driver, void *handle, uint32_t pos, lv_fs_whence_t whence)
{
    (void)driver;
    avatar_file_t *file = handle;
    uint32_t length = sizeof(lv_image_header_t) + payload_size(file->side);
    uint32_t base = whence == LV_FS_SEEK_END ? length
                  : whence == LV_FS_SEEK_CUR ? file->position : 0;
    int64_t next = (int64_t)base + (whence == LV_FS_SEEK_SET ? (int64_t)pos : (int32_t)pos);
    if (next < 0 || next > length) return LV_FS_RES_INV_PARAM;
    file->position = (uint32_t)next;
    return LV_FS_RES_OK;
}

static lv_fs_res_t tell_frame(lv_fs_drv_t *driver, void *handle, uint32_t *pos)
{
    (void)driver;
    avatar_file_t *file = handle;
    *pos = file->position;
    return LV_FS_RES_OK;
}

void passport_avatar_init(void)
{
    static lv_fs_drv_t driver;
    lv_fs_drv_init(&driver);
    driver.letter = 'P';
    driver.open_cb = open_frame;
    driver.close_cb = close_frame;
    driver.read_cb = read_frame;
    driver.seek_cb = seek_frame;
    driver.tell_cb = tell_frame;
    lv_fs_drv_register(&driver);
}

const char *passport_avatar_frame(muse_mode_t mode, bool small, unsigned tick, bool grayscale, unsigned step)
{
#define FRAME_PATH(id) {"P:" #id "g.bin", "P:" #id "s0.bin", "P:" #id "s1.bin", "P:" #id "s2.bin", "P:" #id ".bin"}
    static const char * const paths[][PASSPORT_AVATAR_SCALE_STEPS + 2] = {
        FRAME_PATH(0), FRAME_PATH(0), FRAME_PATH(1), FRAME_PATH(2), FRAME_PATH(3), FRAME_PATH(3), FRAME_PATH(4),
        FRAME_PATH(5), FRAME_PATH(6), FRAME_PATH(7), FRAME_PATH(8), FRAME_PATH(9), FRAME_PATH(9), FRAME_PATH(9),
        FRAME_PATH(10), FRAME_PATH(11), FRAME_PATH(12), FRAME_PATH(13), FRAME_PATH(14), FRAME_PATH(15), FRAME_PATH(16), FRAME_PATH(17),
    };
#undef FRAME_PATH
    static const uint8_t enter[] = {0, 0, 1, 2, 3, 4, 5, 6, 7, 10};
    static const uint8_t blink[] = {8, 9, 8};
    static const uint8_t listen[] = {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 12, 11, 10, 7, 6, 5, 4, 3};
    static const uint8_t reply[] = {16, 17, 18, 19, 20, 21, 20, 19, 18, 17};
    unsigned variant = grayscale ? 0 : 1 + (small ? PASSPORT_AVATAR_SCALE_STEPS : LV_MIN(step, PASSPORT_AVATAR_SCALE_STEPS));
    if (small) {
        if (mode == MUSE_MODE_SPEAKING) return paths[reply[tick % sizeof(reply)]][variant];
        if (mode == MUSE_MODE_ERROR) return paths[20][variant];
        return paths[14 + (tick / 3) % 5][variant];
    }
    if (mode == MUSE_MODE_LISTENING) return paths[listen[tick % sizeof(listen)]][variant];
    if (mode == MUSE_MODE_ERROR) return paths[12][variant];
    if (tick < sizeof(enter)) return paths[enter[tick]][variant];
    unsigned phase = (tick - sizeof(enter)) % 43;
    return paths[phase < 40 ? 10 : blink[phase - 40]][variant];
}
