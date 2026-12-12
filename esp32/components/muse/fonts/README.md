# Passport Chinese font

The font sets are generated from Adobe Source Han Sans CN Medium and Bold,
licensed under SIL Open Font License 1.1; see `SOURCE_HAN_LICENSE.txt`.
Source: https://github.com/adobe-fonts/source-han-sans/tree/release/SubsetOTF/CN

The checked-in symbol inventory covers printable ASCII, GB2312 (including
all 6,763 Chinese characters), standard Big5 CJK (13,061 traditional Chinese
characters, with overlap), and extra punctuation: 16,220 glyphs total. The
traditional repertoire is validated against the original font cmap before
generation. This preserves Muse text instead of applying lossy simplified
conversion. It does not cover arbitrary Unicode, all rare names, HKSCS or emoji.
LVGL shows placeholders for unsupported characters.

The body and menu use Medium at native 16 px. `passport_font_16.c` has 4-bit
grayscale coverage for the common Han characters and UI strings listed in
`passport_font_smooth_symbols.txt`. The common list was seeded by character
frequencies aggregated from the upstream jieba lexicon. Remaining glyphs are
in `passport_font_fallback_16.c` at 2 bits, using the same outline weight.
Both tiers are compressed, non-overlapping, and share the 21 px line height
and its baseline so reader pagination and scrolling stay consistent.
The generator deduplicates glyph metrics and uses byte lengths with an absolute
offset every 16 glyphs. Each glyph has an independent lossless stream. Packed
pixel groups can repeat the group in the preceding row or use a short Huffman
code. The decoder writes the original grayscale coverage into LVGL's A8 draw
buffer without allocating a decompression buffer or unpacking adjacent glyphs.

```sh
# With lv_font_conv 1.5.3 on PATH, from esp32/:
python3 tools/gen_passport_text_font.py /path/to/SourceHanSansCN-Medium.otf
```

Run `python3 -m unittest discover -s tests -p test_passport.py` from `esp32/`
to check the generated glyph inventory. Device rendering is a separate check.

`passport_header_14.c` contains just the Chinese connection-status glyphs,
rasterized from the Medium outlines at native 14 px. It shares Montserrat 14's baseline
and falls back to Montserrat for the battery percentage.
The same file includes the three portrait title glyphs, rasterized at their
native 22 px from `SourceHanSansCN-Bold.otf` with FreeType, stored at 4 bpp.
