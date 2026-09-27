#!/usr/bin/env python3
"""M7e real brand assets for RTLume IDE, rasterized from the SVG originals in `branding/`
(see PLAN.md M7e). This replaced dev/make-placeholder-images.py, which drew flat #3F8CFF
squares with no artwork; the four SVGs under `branding/` are the real, designed sources and
this script never edits their contents -- it only rasterizes them to the pixel formats the
platform's build scripts require.

Sources and where each output comes from:
  - branding/rtlume-app-icon.svg        (1024x1024, large)  -> .icns / .ico tiers >=128px,
                                                                 the Linux 128px PNG
  - branding/rtlume-app-icon-small.svg  (viewBox 16x16, small) -> .icns / .ico tiers <128px,
                                                                 resources/rtlume.svg,
                                                                 resources/rtlume_16.svg
  - branding/rtlume-splash.svg          (640x400)           -> resources/rtlume_logo.png
                                                                 (+ rtlume_logo@2x.png at 2x)
  - branding/rtlume-dmg-background.svg  (455x296)           -> images/mac/dmg_background.tiff

Large-vs-small rule for icon tiers: any tier whose *actual pixel size* is below 128 is
rasterized from the small SVG (which only draws "RL", legible at tiny sizes); 128 and above
use the large SVG (RL + waveform, macOS-style inset and drop shadow). This matches how
iconutil's own iconset naming works: the "128x128" tier is 128px, but "16x16@2x" is also
32px -- what matters is the rendered pixel size, not the iconset filename.

The splash and DMG-background SVGs render text with the system UI font (Helvetica Neue,
falling back to Helvetica/Arial) via `rsvg-convert`'s Pango backend. Rasterizing them on a
machine without that font installed will render different (fallback) glyphs, so a re-run's
output can differ from what is committed. This is only a hazard when *changing* branding;
the produced PNG/TIFF/icns/ico files are committed to the repo, so a normal dev/build does
not need to re-run this script.

No dark-variant assets are produced. RTLumeApplicationInfo.xml's <icon>/<logo> only ever
declare non-"_dark" filenames, and the splash-screen path the platform reads is hardcoded to
never look for a "_dark" suffix (iconutil.kt:285 in the clone) -- the app icon and small SVG
icon are legible on both light and dark, so there is nothing that would ever be shown.

Requires (no Pillow dependency, stdlib + external tools only):
  - /opt/homebrew/bin/rsvg-convert (or any `rsvg-convert` on PATH) -- SVG rasterization
  - macOS `iconutil`  -- iconset -> .icns
  - macOS `sips`      -- PNG -> TIFF for the DMG background

Usage: python3 dev/make-brand-images.py
"""
from __future__ import annotations

import re
import shutil
import struct
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PRODUCT = REPO_ROOT / "product"
BRANDING = REPO_ROOT / "branding"

LARGE_SVG = BRANDING / "rtlume-app-icon.svg"
SMALL_SVG = BRANDING / "rtlume-app-icon-small.svg"
SPLASH_SVG = BRANDING / "rtlume-splash.svg"
DMG_SVG = BRANDING / "rtlume-dmg-background.svg"


def _rsvg_convert() -> str:
    rsvg = shutil.which("rsvg-convert")
    if rsvg is None:
        print(
            "make-brand-images: ABORT: rsvg-convert not found (brew install librsvg)",
            file=sys.stderr,
        )
        sys.exit(1)
    return rsvg


def render_png(rsvg: str, svg: Path, out: Path, width: int, height: int | None = None) -> None:
    """Rasterize `svg` to a PNG of exactly `width`x`height` pixels (square when `height` is
    omitted). rsvg-convert scales the SVG's own aspect ratio to fill the given box, which is
    correct here since every source SVG's viewBox aspect matches the requested output."""
    if height is None:
        height = width
    out.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [rsvg, "-w", str(width), "-h", str(height), "-o", str(out), str(svg)],
        check=True,
    )


def png_bytes(rsvg: str, svg: Path, size: int, tmp_dir: Path, tag: str) -> bytes:
    tmp = tmp_dir / f"{tag}_{size}.png"
    render_png(rsvg, svg, tmp, size)
    return tmp.read_bytes()


def write_ico(path: Path, rsvg: str, tmp_dir: Path, sizes: list[int]) -> None:
    """Modern ICO: each directory entry's image data is a plain PNG, which every ICO reader
    since Windows Vista accepts -- this avoids hand-rolling the older BMP-in-ICO encoding.
    Sizes match the previous placeholder script (`file`-verified: 16/20/24/32/40/48/64/256).
    Tiers below 128px use the small SVG; 256 uses the large SVG."""
    blobs = []
    for size in sizes:
        svg = SMALL_SVG if size < 128 else LARGE_SVG
        blobs.append(png_bytes(rsvg, svg, size, tmp_dir, "ico"))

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


def write_icns(path: Path, rsvg: str, tmp_dir: Path) -> None:
    """Standard 10-file iconset -> .icns via `iconutil`. Tiers whose *rendered pixel size* is
    below 128 (16, 16@2x=32, 32, 32@2x=64) use the small SVG; 128 and above (128, 128@2x=256,
    256, 256@2x=512, 512, 512@2x=1024) use the large SVG."""
    iconutil = shutil.which("iconutil")
    if iconutil is None:
        print("make-brand-images: ABORT: iconutil not found (macOS only)", file=sys.stderr)
        sys.exit(1)
    iconset = tmp_dir / "rtlume.iconset"
    if iconset.exists():
        shutil.rmtree(iconset)
    iconset.mkdir(parents=True)
    # Standard .iconset naming; iconutil requires exactly these files (a subset is accepted).
    for base, size in [(16, 16), (32, 32), (128, 128), (256, 256), (512, 512)]:
        for suffix, px in ((f"icon_{base}x{base}.png", size), (f"icon_{base}x{base}@2x.png", size * 2)):
            svg = SMALL_SVG if px < 128 else LARGE_SVG
            render_png(rsvg, svg, iconset / suffix, px)
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([iconutil, "-c", "icns", "-o", str(path), str(iconset)], check=True)
    shutil.rmtree(iconset)


def write_dmg_background(path: Path, rsvg: str, tmp_dir: Path) -> None:
    """Size matches ProductImageFiles.kt's expectation (`file`-verified: 455x296)."""
    sips = shutil.which("sips")
    if sips is None:
        print("make-brand-images: ABORT: sips not found (macOS only)", file=sys.stderr)
        sys.exit(1)
    png = tmp_dir / "dmg_background.png"
    render_png(rsvg, DMG_SVG, png, 455, 296)
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [sips, "-s", "format", "tiff", str(png), "--out", str(path)],
        check=True,
        stdout=subprocess.DEVNULL,
    )


def write_scaled_svg(src: Path, out: Path, size: int) -> None:
    """Copy `src`'s content but override the root element's width/height to `size`, keeping
    its viewBox unchanged. The platform reads the root width as the rendered pixel size
    (About page, welcome screen), while the viewBox still governs the artwork's coordinates."""
    text = src.read_text(encoding="utf-8")
    # Find the <svg> start tag itself, not the first ">" in the file: an XML declaration or a
    # leading comment would otherwise end the match early and leave width/height untouched.
    m = re.search(r"<svg\b[^>]*>", text)
    if m is None:
        print(f"make-brand-images: ABORT: no <svg> start tag in {src}", file=sys.stderr)
        sys.exit(1)
    root = m.group(0)

    root, n_w = re.subn(r'\swidth="[^"]*"', f' width="{size}"', root, count=1)
    root, n_h = re.subn(r'\sheight="[^"]*"', f' height="{size}"', root, count=1)
    if n_w != 1 or n_h != 1:
        print(f"make-brand-images: ABORT: <svg> in {src} lacks width/height", file=sys.stderr)
        sys.exit(1)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text[: m.start()] + root + text[m.end() :], encoding="utf-8")


def main() -> None:
    rsvg = _rsvg_convert()
    tmp_dir = PRODUCT / ".make-brand-images-tmp"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    try:
        write_ico(PRODUCT / "images/win/product.ico", rsvg, tmp_dir, [16, 20, 24, 32, 40, 48, 64, 256])
        write_icns(PRODUCT / "images/mac/product.icns", rsvg, tmp_dir)
        write_dmg_background(PRODUCT / "images/mac/dmg_background.tiff", rsvg, tmp_dir)
        render_png(rsvg, LARGE_SVG, PRODUCT / "images/linux/product_128.png", 128)

        render_png(rsvg, SPLASH_SVG, PRODUCT / "resources/rtlume_logo.png", 640, 400)
        render_png(rsvg, SPLASH_SVG, PRODUCT / "resources/rtlume_logo@2x.png", 1280, 800)
        write_scaled_svg(SMALL_SVG, PRODUCT / "resources/rtlume.svg", 64)
        write_scaled_svg(SMALL_SVG, PRODUCT / "resources/rtlume_16.svg", 16)
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)

    print("make-brand-images: done")


if __name__ == "__main__":
    main()
