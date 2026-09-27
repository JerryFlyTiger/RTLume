#!/bin/bash
# dev/stage-rtlume-bundle.sh: build the RTLume plugin and fetch the three native tool binaries,
# then lay them out under <dest-dir> in the staging contract RTLumeProperties.kt reads from at
# build time:
#
#   <dest-dir>/
#     plugin/                 <- Gradle buildPlugin zip's top-level dir, unwrapped (lib/*.jar
#                                directly under plugin/, not plugin/RTLume/lib/*.jar)
#     bin-macos-arm64/
#       slang-server
#       verible-verilog-format
#       verible-verilog-lint  <- all three chmod 755, flat, nothing else
#
# This contract is shared with RTLumeProperties.kt (a parallel change) and dev/build-ide.sh
# (which calls this script as a new step before it copies product/ into the clone) -- do not
# change the shape without updating both.
#
# Usage: dev/stage-rtlume-bundle.sh <dest-dir>
#
# Always wipes and rebuilds <dest-dir> from scratch (rm -rf then repopulate), so a stale run
# never lingers into the next one. Because of that, <dest-dir> is required to be a path whose
# final component is literally "rtlume-bundle" -- only that last path segment is checked, the
# parent path is not, so this only rules out the rm -rf landing on paths like $HOME, /, or
# $HOME// (whose final component isn't literally "rtlume-bundle"), not on every path outside
# our control.
#
# Only runs on macOS arm64: the three native binaries fetched here are macos-arm64 only.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LOG_DIR="$REPO_ROOT/logs"
mkdir -p "$LOG_DIR"

TIMEOUT_BIN="$(command -v timeout || command -v gtimeout || true)"
if [ -z "$TIMEOUT_BIN" ]; then
  echo "stage-bundle: ABORT: GNU timeout not found (brew install coreutils)" >&2
  exit 9
fi

if [ "$#" -ne 1 ]; then
  echo "usage: $0 <dest-dir>" >&2
  exit 1
fi
DEST="$1"

if [ -z "$DEST" ]; then
  echo "stage-bundle: ABORT: refusing to use dest-dir '$DEST'" >&2
  exit 9
fi
case "$DEST" in
  /*) ;;
  *) echo "stage-bundle: ABORT: dest-dir '$DEST' is not an absolute path" >&2; exit 9 ;;
esac
case "$DEST" in
  ..|../*|*/..|*/../*)
    echo "stage-bundle: ABORT: dest-dir '$DEST' contains a '..' path segment" >&2
    exit 9
    ;;
esac
# Guard: only ever rm -rf a directory whose final path component is literally
# "rtlume-bundle", no matter what its parent path is. The parent path itself is
# not checked, but this rules out the rm -rf landing on $HOME, /, or $HOME//,
# since none of those has "rtlume-bundle" as its final component.
if [ "$(basename "$DEST")" != "rtlume-bundle" ]; then
  echo "stage-bundle: ABORT: dest-dir '$DEST' must be a path ending in 'rtlume-bundle'" >&2
  exit 9
fi

if [ "$(uname -s)" != "Darwin" ] || [ "$(uname -m)" != "arm64" ]; then
  echo "stage-bundle: ABORT: this script only runs on macOS arm64 (native binaries fetched here are macos-arm64 only); got $(uname -s)/$(uname -m)" >&2
  exit 9
fi

echo "stage-bundle: staging into $DEST"
rm -rf "$DEST"
mkdir -p "$DEST"

TMP="$(mktemp -d -t stage-rtlume-bundle-XXXXXX)"
cleanup() { rm -rf "$TMP"; }
trap cleanup EXIT INT TERM

# ---- step 1: build the plugin -------------------------------------------------------------
GRADLE_LOG="$LOG_DIR/stage-bundle-gradle.log"
echo "stage-bundle: running ./gradlew :plugin:buildPlugin (log: $GRADLE_LOG)"
if ! ( cd "$REPO_ROOT" && "$TIMEOUT_BIN" -k 60 900 ./gradlew :plugin:buildPlugin > "$GRADLE_LOG" 2>&1 ); then
  echo "stage-bundle: ABORT: ./gradlew :plugin:buildPlugin failed, tail of $GRADLE_LOG:" >&2
  tail -n 60 "$GRADLE_LOG" >&2
  exit 9
fi
echo "stage-bundle: gradle build done"

# ---- step 2: locate and unwrap the plugin zip ---------------------------------------------
PLUGIN_VERSION="$(sed -n 's/^pluginVersion[[:space:]]*=[[:space:]]*//p' "$REPO_ROOT/gradle.properties" | head -n1)"
if [ -z "$PLUGIN_VERSION" ]; then
  echo "stage-bundle: ABORT: could not read pluginVersion from $REPO_ROOT/gradle.properties" >&2
  exit 9
fi
PLUGIN_ZIP="$REPO_ROOT/plugin/build/distributions/RTLume-${PLUGIN_VERSION}.zip"
if [ ! -e "$PLUGIN_ZIP" ]; then
  echo "stage-bundle: ABORT: plugin zip not found at $PLUGIN_ZIP" >&2
  exit 9
fi

UNZIP_DIR="$TMP/plugin-unzip"
mkdir -p "$UNZIP_DIR"
if ! unzip -q "$PLUGIN_ZIP" -d "$UNZIP_DIR"; then
  echo "stage-bundle: ABORT: unzip of $PLUGIN_ZIP failed" >&2
  exit 9
fi

# The buildPlugin zip wraps everything in a single top-level directory (observed:
# "RTLume/"). Verify that shape rather than hard-code the name, so a rename upstream aborts
# here with a clear message instead of silently producing an empty plugin/ dir.
TOP_ENTRIES=()
while IFS= read -r -d '' entry; do
  TOP_ENTRIES+=("$entry")
done < <(find "$UNZIP_DIR" -mindepth 1 -maxdepth 1 -print0)
if [ "${#TOP_ENTRIES[@]}" -ne 1 ] || [ ! -d "${TOP_ENTRIES[0]}" ]; then
  echo "stage-bundle: ABORT: expected exactly one top-level directory in $PLUGIN_ZIP, got:" >&2
  find "$UNZIP_DIR" -mindepth 1 -maxdepth 1 >&2
  exit 9
fi
PLUGIN_TOP="${TOP_ENTRIES[0]}"
if ! find "$PLUGIN_TOP/lib" -maxdepth 1 -name '*.jar' -print -quit 2>/dev/null | grep -q .; then
  echo "stage-bundle: ABORT: $PLUGIN_TOP has no lib/*.jar; actual top-level contents:" >&2
  find "$PLUGIN_TOP" -mindepth 1 -maxdepth 1 >&2
  exit 9
fi

mkdir -p "$DEST/plugin"
cp -R "$PLUGIN_TOP/." "$DEST/plugin/"
echo "stage-bundle: unwrapped $(basename "$PLUGIN_TOP")/ -> $DEST/plugin/"

# ---- step 3: verify plugin.xml is inside one of the jars ----------------------------------
PLUGIN_ID_FOUND=0
for jar in "$DEST"/plugin/lib/*.jar; do
  [ -e "$jar" ] || continue
  if unzip -p "$jar" META-INF/plugin.xml 2>/dev/null | grep -q '<id>dev.rtlume</id>'; then
    PLUGIN_ID_FOUND=1
    break
  fi
done
if [ "$PLUGIN_ID_FOUND" != 1 ]; then
  echo "stage-bundle: ABORT: no jar under $DEST/plugin/lib contains a META-INF/plugin.xml with <id>dev.rtlume</id>" >&2
  exit 9
fi
echo "stage-bundle: confirmed plugin.xml with <id>dev.rtlume</id>"

# ---- step 4: fetch the three native binaries -----------------------------------------------
mkdir -p "$DEST/bin-macos-arm64"

SLANG_TMP="$TMP/slang-server"
mkdir -p "$SLANG_TMP"
SLANG_LOG="$LOG_DIR/stage-bundle-fetch-slang-server.log"
if ! "$REPO_ROOT/dev/fetch-slang-server.sh" macos-arm64 "$SLANG_TMP" > "$SLANG_LOG" 2>&1; then
  echo "stage-bundle: ABORT: dev/fetch-slang-server.sh failed, tail of $SLANG_LOG:" >&2
  tail -n 60 "$SLANG_LOG" >&2
  exit 9
fi
if [ ! -e "$SLANG_TMP/slang-server" ]; then
  echo "stage-bundle: ABORT: $SLANG_TMP/slang-server not found after fetch-slang-server.sh; contents:" >&2
  find "$SLANG_TMP" -mindepth 1 -maxdepth 2 >&2
  exit 9
fi
cp "$SLANG_TMP/slang-server" "$DEST/bin-macos-arm64/slang-server"

VERIBLE_TMP="$TMP/verible"
mkdir -p "$VERIBLE_TMP"
VERIBLE_LOG="$LOG_DIR/stage-bundle-fetch-verible.log"
if ! "$REPO_ROOT/dev/fetch-verible.sh" macos-arm64 "$VERIBLE_TMP" > "$VERIBLE_LOG" 2>&1; then
  echo "stage-bundle: ABORT: dev/fetch-verible.sh failed, tail of $VERIBLE_LOG:" >&2
  tail -n 60 "$VERIBLE_LOG" >&2
  exit 9
fi
for name in verible-verilog-format verible-verilog-lint; do
  if [ ! -e "$VERIBLE_TMP/$name" ]; then
    echo "stage-bundle: ABORT: $VERIBLE_TMP/$name not found after fetch-verible.sh" >&2
    exit 9
  fi
  cp "$VERIBLE_TMP/$name" "$DEST/bin-macos-arm64/$name"
done

chmod 755 "$DEST/bin-macos-arm64/slang-server" "$DEST/bin-macos-arm64/verible-verilog-format" "$DEST/bin-macos-arm64/verible-verilog-lint"

# ---- step 5: verify the three binaries are real arm64 Mach-O executables that run ----------
for name in slang-server verible-verilog-format verible-verilog-lint; do
  bin="$DEST/bin-macos-arm64/$name"
  FILE_OUT="$(file "$bin")"
  case "$FILE_OUT" in
    *Mach-O*arm64*) ;;
    *) echo "stage-bundle: ABORT: $bin is not an arm64 Mach-O binary: $FILE_OUT" >&2; exit 9 ;;
  esac
  if ! "$TIMEOUT_BIN" 20 "$bin" --version >/dev/null 2>&1; then
    echo "stage-bundle: ABORT: $bin --version failed" >&2
    exit 9
  fi
  echo "stage-bundle: verified $name ($FILE_OUT)"
done

# ---- summary --------------------------------------------------------------------------------
echo "stage-bundle: done, contents of $DEST:"
find "$DEST" -print | sed "s#^$DEST#.#" | sort
echo "stage-bundle: size summary:"
du -sh "$DEST"/* 2>/dev/null
