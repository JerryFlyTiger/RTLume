#!/usr/bin/env bash
# Downloads and verifies a One Dark Theme v6.2.5 plugin release zip (PLAN.md M7 default-theme
# item). Locked to 6.2.5; bump the version and the sha256 value below together if we ever move.
#
# Usage: dev/fetch-one-dark-theme.sh <dest-dir>
#
# Extracts the zip's single top-level "one-dark-theme/" directory into <dest-dir>, unwrapped
# (so <dest-dir>/lib/*.jar is directly under <dest-dir>, matching the shape
# dev/stage-rtlume-bundle.sh and RTLumeProperties.kt read plugin/ in for the RTLume plugin
# itself).
set -euo pipefail

VERSION="6.2.5"
# The JetBrains Marketplace file URL (plugin id 11938, file id 1091393) confirmed via
# `plugins.jetbrains.com/plugin/11938-one-dark-theme/versions` for the 6.2.5 release.
DOWNLOAD_URL="https://plugins.jetbrains.com/files/11938/1091393/one-dark-theme-${VERSION}.zip"
EXPECTED_SHA256="46d9548d0844e3e27a9056ae54d055835e0ba2bcd88380b7f422ce915a399afb"

usage() {
    echo "usage: $0 <dest-dir>" >&2
    exit 1
}

if [ "$#" -ne 1 ]; then
    usage
fi

DEST_DIR="$1"

mkdir -p "$DEST_DIR"
TMP_ZIP="$(mktemp -t one-dark-theme-XXXXXX.zip)"
TMP_EXTRACT_DIR="$(mktemp -d -t one-dark-theme-extract-XXXXXX)"
trap 'rm -rf "$TMP_ZIP" "$TMP_EXTRACT_DIR"' EXIT

echo "== downloading one-dark-theme-${VERSION}.zip =="
# -f: an HTTP error must fail here, not surface later as a misleading sha256 mismatch.
curl -fsSL -o "$TMP_ZIP" "$DOWNLOAD_URL"

# sha256sum (coreutils) on Linux; shasum (Perl) on macOS, which lacks sha256sum.
if command -v sha256sum >/dev/null 2>&1; then
    ACTUAL_SHA256="$(sha256sum "$TMP_ZIP" | awk '{print $1}')"
else
    ACTUAL_SHA256="$(shasum -a 256 "$TMP_ZIP" | awk '{print $1}')"
fi
if [ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]; then
    echo "error: sha256 mismatch for one-dark-theme-${VERSION}.zip" >&2
    echo "  expected: $EXPECTED_SHA256" >&2
    echo "  actual:   $ACTUAL_SHA256" >&2
    exit 1
fi

echo "== sha256 verified, extracting =="
unzip -q "$TMP_ZIP" -d "$TMP_EXTRACT_DIR"

# The zip wraps everything in a single top-level "one-dark-theme/" directory (confirmed with
# `unzip -l`). Verify that shape rather than hard-code the name, so a rename upstream aborts
# here with a clear message instead of silently producing an empty dest-dir.
TOP_ENTRIES=()
while IFS= read -r -d '' entry; do
    TOP_ENTRIES+=("$entry")
done < <(find "$TMP_EXTRACT_DIR" -mindepth 1 -maxdepth 1 -print0)
if [ "${#TOP_ENTRIES[@]}" -ne 1 ] || [ ! -d "${TOP_ENTRIES[0]}" ]; then
    echo "error: expected exactly one top-level directory in one-dark-theme-${VERSION}.zip, got:" >&2
    find "$TMP_EXTRACT_DIR" -mindepth 1 -maxdepth 1 >&2
    exit 1
fi
PLUGIN_TOP="${TOP_ENTRIES[0]}"
if ! find "$PLUGIN_TOP/lib" -maxdepth 1 -name '*.jar' -print -quit 2>/dev/null | grep -q .; then
    echo "error: $PLUGIN_TOP has no lib/*.jar; actual top-level contents:" >&2
    find "$PLUGIN_TOP" -mindepth 1 -maxdepth 1 >&2
    exit 1
fi

cp -R "$PLUGIN_TOP/." "$DEST_DIR/"

echo "== done: $DEST_DIR/lib/one-dark-theme-${VERSION}.jar =="
