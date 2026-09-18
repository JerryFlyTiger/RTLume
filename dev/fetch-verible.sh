#!/usr/bin/env bash
# Downloads and verifies a verible-verilog-format v0.0-4126-g2b611e4d release
# tarball (PLAN.md §4 M3b spec 4), matching the version installed locally at
# /Users/jerrychen/.local/bin/verible-verilog-format. Locked to that version;
# bump the version and the two sha256 values below together if we ever move.
#
# Usage: dev/fetch-verible.sh <linux-x64|macos-arm64> <dest-dir>
#
# Extracts verible-verilog-format and verible-verilog-lint (PLAN.md §4 M3c:
# same release tarball has both - confirmed via `ls` on the local install)
# into <dest-dir> (flat, so <dest-dir> can be added directly to PATH - same
# shape as dev/fetch-slang-server.sh's `<dest-dir>/slang-server`).
set -euo pipefail

VERSION="v0.0-4126-g2b611e4d"
BASE_URL="https://github.com/chipsalliance/verible/releases/download/${VERSION}"

usage() {
    echo "usage: $0 <linux-x64|macos-arm64> <dest-dir>" >&2
    exit 1
}

if [ "$#" -ne 2 ]; then
    usage
fi

PLATFORM="$1"
DEST_DIR="$2"

case "$PLATFORM" in
    linux-x64)
        # Asset name confirmed via the release page's asset list.
        ASSET_NAME="verible-${VERSION}-linux-static-x86_64.tar.gz"
        EXPECTED_SHA256="fa39e567f2dd20641489602fb1cca88e7125fc63f0bfc142140b75e69f61f057"
        ;;
    macos-arm64)
        # Unlike slang-server's macOS asset, this one is arm64-only (confirmed
        # with `file` on the extracted binary), not universal.
        ASSET_NAME="verible-${VERSION}-macOS.tar.gz"
        EXPECTED_SHA256="a7716abb4eaca6c9104d0fe2d0d32f3e34329d288ebfad411a7a47376c376b93"
        ;;
    *)
        usage
        ;;
esac

mkdir -p "$DEST_DIR"
TMP_TARBALL="$(mktemp -t verible-XXXXXX.tar.gz)"
TMP_EXTRACT_DIR="$(mktemp -d -t verible-extract-XXXXXX)"
trap 'rm -rf "$TMP_TARBALL" "$TMP_EXTRACT_DIR"' EXIT

echo "== downloading $ASSET_NAME ($VERSION) =="
# -f: an HTTP error must fail here, not surface later as a misleading sha256 mismatch.
curl -fsSL -o "$TMP_TARBALL" "${BASE_URL}/${ASSET_NAME}"

# sha256sum (coreutils) on Linux; shasum (Perl) on macOS, which lacks sha256sum.
if command -v sha256sum >/dev/null 2>&1; then
    ACTUAL_SHA256="$(sha256sum "$TMP_TARBALL" | awk '{print $1}')"
else
    ACTUAL_SHA256="$(shasum -a 256 "$TMP_TARBALL" | awk '{print $1}')"
fi
if [ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]; then
    echo "error: sha256 mismatch for $ASSET_NAME" >&2
    echo "  expected: $EXPECTED_SHA256" >&2
    echo "  actual:   $ACTUAL_SHA256" >&2
    exit 1
fi

echo "== sha256 verified, extracting =="
tar xzf "$TMP_TARBALL" -C "$TMP_EXTRACT_DIR"

for name in verible-verilog-format verible-verilog-lint; do
    binary="$(find "$TMP_EXTRACT_DIR" -type f -name "$name" -print -quit)"
    if [ -z "$binary" ]; then
        echo "error: $name not found inside $ASSET_NAME" >&2
        exit 1
    fi
    cp "$binary" "$DEST_DIR/$name"
    chmod +x "$DEST_DIR/$name"
done

echo "== done: $DEST_DIR/verible-verilog-format, $DEST_DIR/verible-verilog-lint =="
