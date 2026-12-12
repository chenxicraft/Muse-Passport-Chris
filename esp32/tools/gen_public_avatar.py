#!/usr/bin/env python3
"""Render the original, generic Passport assistant artwork."""
from pathlib import Path

from pack_passport_avatar import pack_avatar

ROOT = Path(__file__).resolve().parents[1]
PALETTE = [(0, 0, 0, 0), (60, 81, 106, 255), (222, 240, 246, 255),
           (49, 67, 85, 255), (107, 199, 176, 255)]
FRAMES = (190,) * 10 + (32,) * 8


def pixel(x, y, frame):
    if y in range(9, 14) and x in range(29, 35):
        return 4
    if not (8 <= x < 56 and 14 <= y < 53):
        return 0
    if not (12 <= x < 52 and 18 <= y < 49):
        return 1
    eyes = 28 <= y < (29 if frame in (7, 12, 16) else 33) and (20 <= x < 24 or 39 <= x < 43)
    mouth = 29 <= x < 35 and 39 <= y < (43 if frame in (6, 13, 17) else 41)
    return 3 if eyes or mouth else 2


def main():
    palette = bytes(channel for r, g, b, a in PALETTE for channel in (b, g, r, a)).ljust(1024, b"\0")
    sprites = b"".join(
        palette + bytes(pixel(64*x // side, 64*y // side, frame) for y in range(side) for x in range(side))
        for frame, side in enumerate(FRAMES)
    )
    pack_avatar(sprites, ROOT / "components/muse")


if __name__ == "__main__":
    main()
