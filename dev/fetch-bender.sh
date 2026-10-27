#!/usr/bin/env bash
# Downloads and verifies a bender v0.32.1 release tarball (PLAN.md M18). Locked to
# v0.32.1; bump the version and the two sha256 values below together if we ever move.
#
# Usage: dev/fetch-bender.sh <linux-x64|macos-arm64> <dest-dir>
#
# Extracts only the `bender` binary into <dest-dir>; does not touch PATH or any
# installed bender.
set -euo pipefail

VERSION="v0.32.1"
BASE_URL="https://github.com/pulp-platform/bender/releases/download/${VERSION}"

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
        ASSET_NAME="bender-x86_64-unknown-linux-gnu.tar.xz"
        EXPECTED_SHA256="59a36723b056a06b266dc68d4ceedcd0aa17a1c096e8c2ea512af264ff6a13f6"
        ;;
    macos-arm64)
        ASSET_NAME="bender-aarch64-apple-darwin.tar.xz"
        EXPECTED_SHA256="eee823f229f5451b420fb12d54320767b1358cbca1388e85b260a6f53fa186ec"
        ;;
    *)
        usage
        ;;
esac

# The tarball holds a top-level directory named after the asset (minus .tar.xz).
ARCHIVE_DIR="${ASSET_NAME%.tar.xz}"

mkdir -p "$DEST_DIR"
TMP_TARBALL="$(mktemp -t bender-XXXXXX.tar.xz)"
trap 'rm -f "$TMP_TARBALL"' EXIT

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

echo "== sha256 verified, extracting to $DEST_DIR =="
tar xJf "$TMP_TARBALL" -C "$DEST_DIR" --strip-components=1 "${ARCHIVE_DIR}/bender"

echo "== done: $DEST_DIR/bender =="
