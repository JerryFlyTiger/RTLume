#!/usr/bin/env python3
"""M7e placeholder brand assets for RTLume IDE (see PLAN.md decision 2 in the M7b task, and
product/README.md "目前還不存在的東西").

Every file this script writes is a flat #3F8CFF square with no text and no third-party
artwork -- PyCharm's actual icons are trademarked and are only used here as a *size*
reference (see the `sips`/`file` output recorded in this script's comments below), never
copied. Real branding is M7e's job; this only keeps the build from failing on missing files
(ProductImageFiles.kt requires all four `images/` files to exist, even for a Mac-only build).

Stdlib only: PNGs are hand-written via zlib/struct (no Pillow dependency), and the two
Apple-only formats (`.icns`, the DMG background `.tiff`) are produced by shelling out to the
macOS `iconutil`/`sips` tools that ship on this machine.

Usage: python3 dev/make-placeholder-images.py
"""
from __future__ import annotations

import shutil
import struct
import subprocess
import sys
import zlib
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PRODUCT = REPO_ROOT / "product"

# The plugin's own color (PLAN.md M7 偵察結論: "只有 ... 色票 #3F8CFF"). No text, no gradient.
COLOR = (0x3F, 0x8C, 0xFF)


def write_png(path: Path, width: int, height: int | None = None, color: tuple[int, int, int] = COLOR) -> None:
    """A flat, opaque RGBA rectangle (square when `height` is omitted), hand-encoded (no
    third-party libraries)."""
    if height is None:
        height = width
    r, g, b = color
    raw = bytearray()
    row = bytes([r, g, b, 255]) * width
    for _ in range(height):
        raw.append(0)  # filter type 0 (None) for this scanline
        raw.extend(row)

    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)  # 8-bit RGBA, no interlace
    idat = zlib.compress(bytes(raw), 9)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(png)


def write_svg(path: Path, size: int, color: tuple[int, int, int] = COLOR) -> None:
    r, g, b = color
    svg = (
        f'<svg width="{size}" height="{size}" viewBox="0 0 {size} {size}" '
        f'xmlns="http://www.w3.org/2000/svg">\n'
        f'  <rect width="{size}" height="{size}" fill="rgb({r},{g},{b})"/>\n'
        f"</svg>\n"
    )
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(svg, encoding="utf-8")


def write_ico(path: Path, sizes: list[int], color: tuple[int, int, int] = COLOR) -> None:
    """Modern ICO: each directory entry's image data is a plain PNG, which every ICO reader
    since Windows Vista accepts -- this avoids hand-rolling the older BMP-in-ICO encoding.
    Sizes match python/build/images/win/product.ico (`file`-verified: 16/20/24/32/40/48/64/256)."""
    blobs = []
    for size in sizes:
        # write_png always writes to a path; the PNG bytes are built inline here instead so
        # they can be embedded straight into the .ico without a round trip through a file.
        r, g, b = color
        raw = bytearray()
        row = bytes([r, g, b, 255]) * size
        for _ in range(size):
            raw.append(0)
            raw.extend(row)

        def chunk(tag: bytes, data: bytes) -> bytes:
            return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

        ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
        idat = zlib.compress(bytes(raw), 9)
        png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")
        blobs.append(png)

    header = struct.pack("<HHH", 0, 1, len(sizes))
    dir_entries = b""
    data_offset = 6 + 16 * len(sizes)
    for size, blob in zip(sizes, blobs):
        wh = size if size < 256 else 0  # 0 means 256 in the ICO format
        dir_entries += struct.pack(
            "<BBBBHHII", wh, wh, 0, 0, 1, 32, len(blob), data_offset
        )
        data_offset += len(blob)

    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(header + dir_entries + b"".join(blobs))


def write_icns(path: Path, tmp_dir: Path, color: tuple[int, int, int] = COLOR) -> None:
    """Sizes match python/build/images/mac/product.icns (`sips`-verified: 1024x1024 top
    resolution). Built via a standard .iconset + `iconutil`, both stdlib-adjacent macOS tools."""
    iconutil = shutil.which("iconutil")
    if iconutil is None:
        print("make-placeholder-images: ABORT: iconutil not found (macOS only)", file=sys.stderr)
        sys.exit(1)
    iconset = tmp_dir / "rtlume.iconset"
    if iconset.exists():
        shutil.rmtree(iconset)
    iconset.mkdir(parents=True)
    # Standard .iconset naming; iconutil requires exactly these files (a subset is accepted).
    for base, size in [(16, 16), (32, 32), (128, 128), (256, 256), (512, 512)]:
        write_png(iconset / f"icon_{base}x{base}.png", size, color=color)
        write_png(iconset / f"icon_{base}x{base}@2x.png", size * 2, color=color)
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([iconutil, "-c", "icns", "-o", str(path), str(iconset)], check=True)
    shutil.rmtree(iconset)


def write_dmg_background(path: Path, tmp_dir: Path, color: tuple[int, int, int] = COLOR) -> None:
    """Size matches python/build/images/mac/dmg_background.tiff (`file`-verified: 455x296)."""
    sips = shutil.which("sips")
    if sips is None:
        print("make-placeholder-images: ABORT: sips not found (macOS only)", file=sys.stderr)
        sys.exit(1)
    png = tmp_dir / "dmg_background.png"
    write_png(png, 455, 296, color)
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [sips, "-s", "format", "tiff", str(png), "--out", str(path)],
        check=True,
        stdout=subprocess.DEVNULL,
    )


def main() -> None:
    tmp_dir = PRODUCT / ".make-placeholder-images-tmp"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        write_ico(PRODUCT / "images/win/product.ico", [16, 20, 24, 32, 40, 48, 64, 256])
        write_icns(PRODUCT / "images/mac/product.icns", tmp_dir)
        write_dmg_background(PRODUCT / "images/mac/dmg_background.tiff", tmp_dir)
        write_png(PRODUCT / "images/linux/product_128.png", 128)

        write_png(PRODUCT / "resources/rtlume_logo.png", 640, 400)  # size matches PyCharm's
        write_svg(PRODUCT / "resources/rtlume.svg", 64)
        write_svg(PRODUCT / "resources/rtlume_16.svg", 16)
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)

    print("make-placeholder-images: done")


if __name__ == "__main__":
    main()
