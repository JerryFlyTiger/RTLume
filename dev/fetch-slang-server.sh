#!/usr/bin/env bash
# Downloads and verifies a slang-server v0.3.0 release tarball (PLAN.md §4 M2
# item 6). Locked to v0.3.0; bump the version and the two sha256 values below
# together if we ever move.
#
# Usage: dev/fetch-slang-server.sh <linux-x64|macos-arm64> <dest-dir>
#
# Extracts the tarball into <dest-dir>; does not touch PATH or any installed
# slang-server (M2 spec: "不改變 PATH 上的 slang-server").
set -euo pipefail

VERSION="v0.3.0"
BASE_URL="https://github.com/hudson-trading/slang-server/releases/download/${VERSION}"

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
        # Asset name confirmed via `gh release view v0.3.0 -R hudson-trading/slang-server`.
        ASSET_NAME="slang-server-linux-x64.tar.gz"
        EXPECTED_SHA256="29ad91f245f100337c35ce27dba711d5f0ea50ebc70e73c78e2b27400a87ae62"
        ;;
    macos-arm64)
        # The upstream release does not ship a separate macos-arm64 asset:
        # "slang-server-macos.tar.gz" is a universal (x86_64 + arm64)
        # Mach-O binary (confirmed with `file` on the extracted binary).
        # Kept the `macos-arm64` CLI spelling since that's what M2's spec
        # names the two platforms this project supports.
        ASSET_NAME="slang-server-macos.tar.gz"
        EXPECTED_SHA256="86cf9ec974a2c6291f4c46bebdf4fc2d1774cb47e0934d0643abcacf8c4c916a"
        ;;
    *)
        usage
        ;;
esac

mkdir -p "$DEST_DIR"
TMP_TARBALL="$(mktemp -t slang-server-XXXXXX.tar.gz)"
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
tar xzf "$TMP_TARBALL" -C "$DEST_DIR"

echo "== done: $DEST_DIR/slang-server =="
