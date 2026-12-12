#!/usr/bin/env python3
"""Generate the native-size medium-weight Passport fonts using lv_font_conv 1.5.3."""
import argparse
from collections import Counter
import heapq
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory


def array(type_, name, values):
    return (f'static const {type_} {name}[] = {{\n' + '\n'.join(
        '    ' + ', '.join(map(str, values[i:i + 16])) + ',' for i in range(0, len(values), 16)) + '\n};\n')


def glyph_tokens(bitmap, width, height, bpp, repeat):
    """Group one row at a time, in MSB-first order, and predict from the row above."""
    pixels_per_group = 8 // bpp
    groups = (width + pixels_per_group - 1) // pixels_per_group
    above = [0] * groups
    index = 0
    for _ in range(height):
        left = 0
        for group in range(groups):
            count = min(pixels_per_group, width - group * pixels_per_group)
            packed = 0
            for pixel in range(count):
                byte, position = divmod(index, pixels_per_group)
                value = (bitmap[byte] >> (8 - (position + 1) * bpp)) & ((1 << bpp) - 1)
                packed |= value << (8 - (pixel + 1) * bpp)
                index += 1
            upper = above[group]
            yield (upper != 0) * 2 + (left != 0), repeat if packed == upper else packed
            above[group] = left = packed


def prefix_table(counts, lookahead):
    """Limit Huffman codes to the firmware's single-table lookup width."""
    floor = 1
    while True:
        heap = [(max(count, floor), (symbol,)) for symbol, count in counts.items()]
        heapq.heapify(heap)
        lengths = Counter()
        while len(heap) > 1:
            left_weight, left = heapq.heappop(heap)
            right_weight, right = heapq.heappop(heap)
            lengths.update(left + right)
            heapq.heappush(heap, (left_weight + right_weight, left + right))
        if max(lengths.values()) <= lookahead:
            break
        floor *= 2

    codes = {}
    table = [0] * (1 << lookahead)
    code = previous = 0
    for symbol, length in sorted(lengths.items(), key=lambda item: (item[1], item[0])):
        code <<= length - previous
        codes[symbol] = (code, length)
        repeat = 1 << (lookahead - length)
        offset = code * repeat
        table[offset:offset + repeat] = [(symbol << 4) | length] * repeat
        code += 1
        previous = length
    return codes, table


def encode_glyph(tokens, codes):
    result = bytearray()
    window = bits = 0
    for context, symbol in tokens:
        code, length = codes[context][symbol]
        window = (window << length) | code
        bits += length
        while bits >= 8:
            bits -= 8
            result.append(window >> bits)
            window &= (1 << bits) - 1
    if bits:
        result.append(window << (8 - bits))
    return result


def compact(source, constants):
    """Preserve the converter's cmap, metrics and grayscale pixels."""
    bitmap_start = source.index('static LV_ATTRIBUTE_LARGE_CONST const uint8_t glyph_bitmap[]')
    bitmap_end = source.index('};', bitmap_start) + 2
    start = source.index('static const lv_font_fmt_txt_glyph_dsc_t glyph_dsc[]')
    end = source.index('};', start) + 2
    original = source[start:end]
    glyphs = re.findall(r'\.bitmap_index = (\d+), \.adv_w = (\d+), \.box_w = (\d+), '
                        r'\.box_h = (\d+), \.ofs_x = (-?\d+), \.ofs_y = (-?\d+)', original)
    if len(glyphs) != original.count('.bitmap_index =') or not glyphs:
        raise ValueError('Unrecognized lv_font_conv glyph descriptors')
    section = source.index('#if LVGL_VERSION_MAJOR == 8\n/*Store all the custom data')
    stop = source.index('\n};', section) + 3
    old_layout = source[section:stop]
    if '.bitmap_format = 0' not in old_layout or '.kern_dsc = NULL' not in old_layout:
        raise ValueError('Expected raw bitmaps and no kerning')
    supported = {'FORMAT0_TINY', 'FORMAT0_FULL', 'SPARSE_TINY'}
    if set(re.findall('LV_FONT_FMT_TXT_CMAP_([A-Z0-9_]+)', source)) - supported:
        raise ValueError('Unsupported glyph map type')
    bpp = int(re.search(r'\.bpp = (\d+)', old_layout)[1])
    count = re.search(r'\.cmap_num = (\d+)', old_layout)[1]
    if bpp not in (2, 4):
        raise ValueError('Unsupported number of grayscale bits')

    original_bitmap = source[bitmap_start:bitmap_end]
    labels = re.findall(r'/\* U\+[^\n]* \*/', original_bitmap)
    raw = bytes(int(value, 16) for value in re.findall(r'0x[0-9a-fA-F]+',
                re.sub(r'/\*.*?\*/', '', original_bitmap, flags=re.S)))
    blocks = [int(glyph[0]) for glyph in glyphs] + [len(raw)]
    if len(labels) + 1 != len(glyphs):
        raise ValueError('Glyph bitmap comments do not match the descriptor count')
    token_sets = []
    counts = [Counter() for _ in range(4)]
    for glyph, start_byte, end_byte in zip(glyphs, blocks, blocks[1:]):
        width, height = map(int, glyph[2:4])
        if width > constants['GLYPH_MAX_WIDTH'] or end_byte - start_byte != (width * height * bpp + 7) // 8:
            raise ValueError('Unexpected raw glyph dimensions or byte count')
        tokens = list(glyph_tokens(raw[start_byte:end_byte], width, height, bpp, constants['REPEAT_ABOVE']))
        token_sets.append(tokens)
        for context, symbol in tokens:
            counts[context][symbol] += 1
    codes, tables = zip(*(prefix_table(context, constants['PREFIX_BITS']) for context in counts))
    new_bitmap = ['static LV_ATTRIBUTE_LARGE_CONST const uint8_t glyph_bitmap[] = {']
    offsets = []
    lengths = []
    offset = 0
    for tokens, label in zip(token_sets, ['', *labels]):
        compressed = encode_glyph(tokens, codes)
        offsets.append(offset)
        lengths.append(len(compressed))
        offset += len(compressed)
        if label:
            new_bitmap.append('    ' + label)
        for index in range(0, len(compressed), 12):
            new_bitmap.append('    ' + ', '.join(f'0x{byte:02x}' for byte in compressed[index:index + 12]) + ',')
    new_bitmap.append('    0, 0, /* Lookahead padding. */\n};')
    if max(lengths) > 255:
        raise ValueError('Glyph length cannot be stored in one byte')

    metrics = {metric: index for index, metric in enumerate(dict.fromkeys(glyph[1:] for glyph in glyphs))}
    wide = len(metrics) > 256
    packed = array('uint8_t', 'lengths', lengths)
    packed += array('uint32_t', 'block_offsets', offsets[::constants['GLYPH_BLOCK']])
    packed += array('uint16_t' if wide else 'uint8_t', 'metric_ids', [metrics[glyph[1:]] for glyph in glyphs])
    packed += 'static const passport_glyph_metrics_t metrics[] = {\n' + '\n'.join(
        '    {' + ', '.join(metric) + '},' for metric in metrics) + '\n};'
    packed += '\nstatic const uint16_t prefix[4][1 << PASSPORT_PREFIX_BITS] = {\n'
    for table in tables:
        packed += '    {\n' + '\n'.join('        ' + ', '.join(map(str, table[i:i + 16])) + ','
                                          for i in range(0, len(table), 16)) + '\n    },\n'
    packed += '};'
    source = source[:section] + f'''static const passport_font_data_t font_dsc = {{
    .bitmap = glyph_bitmap, .prefix = prefix, .lengths = lengths, .block_offsets = block_offsets,
    .metric_ids = metric_ids, .metrics = metrics, .cmaps = cmaps,
    .cmap_count = {count}, .bpp = {bpp}, .wide_metric_ids = {str(wide).lower()},
}};''' + source[stop:]
    source = source[:start] + packed + source[end:]
    source = source[:bitmap_start] + '\n'.join(new_bitmap) + source[bitmap_end:]
    source = source.replace('.get_glyph_dsc = lv_font_get_glyph_dsc_fmt_txt,', '.get_glyph_dsc = passport_font_glyph,')
    source = source.replace('.get_glyph_bitmap = lv_font_get_bitmap_fmt_txt,', '.get_glyph_bitmap = passport_font_bitmap,')
    return source.replace('#include "lvgl.h"', '#include "passport_font_compact.h"')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('font', type=Path, help='SourceHanSansCN-Medium.otf')
    parser.add_argument('--converter', default='lv_font_conv')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1] / 'components/muse/fonts'
    constants = {key: int(value) for key, value in re.findall(r'^#define PASSPORT_(\w+) (\d+)$',
                 (root / 'passport_font_compact.h').read_text(), flags=re.M)}
    inventory = set((root / 'passport_font_symbols.txt').read_text())
    smooth = set((root / 'passport_font_smooth_symbols.txt').read_text())
    if not smooth or not smooth < inventory:
        parser.error('The 4 bpp inventory must be a proper subset of the complete font inventory')

    def convert(symbols, bpp, name, fallback, sources):
        output = root / f'{name}.c'
        with TemporaryDirectory() as tmp:
            raw = Path(tmp) / output.name
            subprocess.run([args.converter, '--font', str(args.font), '--symbols', ''.join(sorted(symbols)),
                            '--size', '16', '--bpp', str(bpp), '--format', 'lvgl', '--no-kerning', '--no-compress',
                            '--lv-include', 'lvgl.h', '--lv-font-name', name, '--output', str(raw)], check=True)
            source = raw.read_text()
        source = re.sub(r'^ \* Opts:.*$', ' * Generated by gen_passport_text_font.py from ' + sources + '.', source, flags=re.M)
        # Both tiers share the body's original line metrics; the fallback is
        # picked per glyph, so line wrapping and scrolling retain their spacing.
        source = re.sub(r'(\.line_height = )\d+', r'\g<1>21', source)
        source = re.sub(r'(\.base_line = )\d+', r'\g<1>5', source)
        source = source.replace('.fallback = NULL', f'.fallback = &{fallback}')
        if fallback == 'passport_font_fallback_16':
            source = source.replace('#include "lvgl.h"\n', '#include "lvgl.h"\nLV_FONT_DECLARE(passport_font_fallback_16);\n')
        output.write_text('\n'.join(line.rstrip() for line in compact(source, constants).splitlines()).rstrip() + '\n')

    convert(inventory - smooth, 2, 'passport_font_fallback_16', 'lv_font_montserrat_16', 'the remaining Passport symbols')
    convert(smooth, 4, 'passport_font_16', 'passport_font_fallback_16', 'passport_font_smooth_symbols.txt')


if __name__ == '__main__':
    main()
