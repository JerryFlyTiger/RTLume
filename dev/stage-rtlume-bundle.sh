#!/bin/bash
# dev/stage-rtlume-bundle.sh: build the RTLume plugin, fetch the three native tool binaries for macos-arm64 and linux-x64, and
# fetch the bundled One Dark Theme plugin, then lay them out under <dest-dir> in the staging
# contract RTLumeProperties.kt reads from at build time:
#
#   <dest-dir>/
#     plugin/                 <- Gradle buildPlugin zip's top-level dir, unwrapped (lib/*.jar
#                                directly under plugin/, not plugin/RTLume/lib/*.jar)
#     bin-macos-arm64/
#       slang-server
#       verible-verilog-format
#       verible-verilog-lint  <- all three chmod 755, flat, nothing else
#     bin-linux-x64/          <- same three names, linux-x64 ELF (verified with file(1), never
#                                executed: this script runs on macOS arm64), chmod 755
#     licenses/
#       slang-server-LICENSE.txt        <- copied from licenses/slang-server-LICENSE.txt (MIT)
#       slang-server-THIRD-PARTY.txt    <- copied from licenses/slang-server-THIRD-PARTY.txt
#       verible-LICENSE.txt             <- copied from licenses/verible-LICENSE.txt (Apache-2.0)
#       verible-THIRD-PARTY.txt         <- copied from licenses/verible-THIRD-PARTY.txt
#     one-dark-theme/
#       lib/*.jar             <- One Dark Theme release zip's top-level dir, unwrapped
#       LICENSE.txt           <- copied from licenses/one-dark-theme-LICENSE.txt (ISC)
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
# Only runs on macOS arm64 (host check): the macos-arm64 binaries are run here, the linux-x64 ones are only inspected.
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
  echo "stage-bundle: ABORT: this script only runs on macOS arm64 (host check; the macos-arm64 binaries are executed here to verify them, linux-x64 ones are only inspected); got $(uname -s)/$(uname -m)" >&2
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

# ---- step 5a: fetch and verify the linux-x64 binaries -------------------------------------
# Same three tools for the Linux tarball. They are ELF x86-64 and cannot run on this macOS
# arm64 host, so they are verified with file(1) plus the exec bit only, not with --version.
mkdir -p "$DEST/bin-linux-x64"

SLANG_LX_TMP="$TMP/slang-server-linux-x64"
mkdir -p "$SLANG_LX_TMP"
SLANG_LX_LOG="$LOG_DIR/stage-bundle-fetch-slang-server-linux-x64.log"
if ! "$REPO_ROOT/dev/fetch-slang-server.sh" linux-x64 "$SLANG_LX_TMP" > "$SLANG_LX_LOG" 2>&1; then
  echo "stage-bundle: ABORT: dev/fetch-slang-server.sh linux-x64 failed, tail of $SLANG_LX_LOG:" >&2
  tail -n 60 "$SLANG_LX_LOG" >&2
  exit 9
fi
if [ ! -e "$SLANG_LX_TMP/slang-server" ]; then
  echo "stage-bundle: ABORT: $SLANG_LX_TMP/slang-server not found after fetch-slang-server.sh linux-x64; contents:" >&2
  find "$SLANG_LX_TMP" -mindepth 1 -maxdepth 2 >&2
  exit 9
fi
cp "$SLANG_LX_TMP/slang-server" "$DEST/bin-linux-x64/slang-server"

VERIBLE_LX_TMP="$TMP/verible-linux-x64"
mkdir -p "$VERIBLE_LX_TMP"
VERIBLE_LX_LOG="$LOG_DIR/stage-bundle-fetch-verible-linux-x64.log"
if ! "$REPO_ROOT/dev/fetch-verible.sh" linux-x64 "$VERIBLE_LX_TMP" > "$VERIBLE_LX_LOG" 2>&1; then
  echo "stage-bundle: ABORT: dev/fetch-verible.sh linux-x64 failed, tail of $VERIBLE_LX_LOG:" >&2
  tail -n 60 "$VERIBLE_LX_LOG" >&2
  exit 9
fi
for name in verible-verilog-format verible-verilog-lint; do
  if [ ! -e "$VERIBLE_LX_TMP/$name" ]; then
    echo "stage-bundle: ABORT: $VERIBLE_LX_TMP/$name not found after fetch-verible.sh linux-x64" >&2
    exit 9
  fi
  cp "$VERIBLE_LX_TMP/$name" "$DEST/bin-linux-x64/$name"
done

chmod 755 "$DEST/bin-linux-x64/slang-server" "$DEST/bin-linux-x64/verible-verilog-format" "$DEST/bin-linux-x64/verible-verilog-lint"

for name in slang-server verible-verilog-format verible-verilog-lint; do
  bin="$DEST/bin-linux-x64/$name"
  FILE_OUT="$(file "$bin")"
  case "$FILE_OUT" in
    *"ELF 64-bit"*"x86-64"*) ;;
    *) echo "stage-bundle: ABORT: $bin is not an ELF 64-bit x86-64 binary: $FILE_OUT" >&2; exit 9 ;;
  esac
  if [ ! -x "$bin" ]; then
    echo "stage-bundle: ABORT: $bin is not executable (mode bit missing)" >&2
    exit 9
  fi
  echo "stage-bundle: verified linux-x64 $name ($FILE_OUT)"
done

# ---- step 5b: stage slang-server / verible third-party license texts -----------------------
# Neither release tarball ships a LICENSE or NOTICE file (confirmed by listing the tarball
# contents), so M7f-1 fetched the upstream license texts by hand into licenses/ (see
# licenses/README.md for exact sources and commit/tag pins). Staged here, next to
# bin-macos-arm64/, so RTLumeProperties.kt can copy them into Contents/license/ alongside the
# platform and One Dark Theme licenses it already copies from there.
mkdir -p "$DEST/licenses"
for name in \
  slang-server-LICENSE.txt \
  slang-server-THIRD-PARTY.txt \
  verible-LICENSE.txt \
  verible-THIRD-PARTY.txt \
; do
  SRC="$REPO_ROOT/licenses/$name"
  if [ ! -s "$SRC" ]; then
    echo "stage-bundle: ABORT: $SRC not found (or empty)" >&2
    exit 9
  fi
  cp "$SRC" "$DEST/licenses/$name"
done
echo "stage-bundle: staged slang-server/verible third-party license texts -> $DEST/licenses/"

# ---- step 6: fetch and stage the One Dark Theme plugin -------------------------------------
# Ships as a bundled third-party plugin (like plugin/ above) so a fresh install has it available
# and RTLumeApplicationInfo.xml's <default-laf> can select its Islands variant as the default
# dark appearance. Kept in the same "out/rtlume-bundle" root as plugin/ and bin-macos-arm64/, in
# its own "one-dark-theme" subdirectory -- that literal is checked for staging-path drift against
# RTLumeProperties.kt by dev/preflight-product.sh's check 15 (parallel to check 13 for the rtlume
# plugin's own path).
ONE_DARK_TMP="$TMP/one-dark-theme"
mkdir -p "$ONE_DARK_TMP"
ONE_DARK_LOG="$LOG_DIR/stage-bundle-fetch-one-dark-theme.log"
if ! "$REPO_ROOT/dev/fetch-one-dark-theme.sh" "$ONE_DARK_TMP" > "$ONE_DARK_LOG" 2>&1; then
  echo "stage-bundle: ABORT: dev/fetch-one-dark-theme.sh failed, tail of $ONE_DARK_LOG:" >&2
  tail -n 60 "$ONE_DARK_LOG" >&2
  exit 9
fi
ONE_DARK_JARS=()
while IFS= read -r -d '' jar; do
  ONE_DARK_JARS+=("$jar")
done < <(find "$ONE_DARK_TMP/lib" -maxdepth 1 -name '*.jar' -print0 2>/dev/null)
if [ "${#ONE_DARK_JARS[@]}" -ne 1 ]; then
  echo "stage-bundle: ABORT: $ONE_DARK_TMP/lib must contain exactly one .jar after fetch-one-dark-theme.sh, found ${#ONE_DARK_JARS[@]}:" >&2
  [ "${#ONE_DARK_JARS[@]}" -eq 0 ] || printf '%s\n' "${ONE_DARK_JARS[@]}" >&2
  exit 9
fi
ONE_DARK_JAR="${ONE_DARK_JARS[0]}"

ONE_DARK_LICENSE="$REPO_ROOT/licenses/one-dark-theme-LICENSE.txt"
if [ ! -e "$ONE_DARK_LICENSE" ]; then
  echo "stage-bundle: ABORT: $ONE_DARK_LICENSE not found" >&2
  exit 9
fi

# Guard: every One Dark theme id RTLumeApplicationInfo.xml's <default-laf> names (dark,
# dark-classic) must actually exist as a <themeProvider id="..."> in the plugin's own
# META-INF/plugin.xml. Without this, an upstream One Dark version bump that renames/removes a
# theme id would silently fall back to the platform default at runtime (LafManagerImpl.kt's
# getDefaultLaf: LOG.error + fallthrough, not a crash) instead of failing loudly here at stage
# time.
APPINFO="$REPO_ROOT/product/resources/idea/RTLumeApplicationInfo.xml"
if [ ! -e "$APPINFO" ]; then
  echo "stage-bundle: ABORT: $APPINFO not found, cannot verify default-laf theme ids" >&2
  exit 9
fi
PLUGIN_XML_TMP="$TMP/one-dark-plugin.xml"
if ! unzip -p "$ONE_DARK_JAR" META-INF/plugin.xml > "$PLUGIN_XML_TMP" 2>/dev/null; then
  echo "stage-bundle: ABORT: could not extract META-INF/plugin.xml from $ONE_DARK_JAR" >&2
  exit 9
fi
if ! python3 - "$APPINFO" "$PLUGIN_XML_TMP" <<'PY'
import sys
import xml.etree.ElementTree as ET

appinfo_path, plugin_xml_path = sys.argv[1], sys.argv[2]

appinfo_root = ET.parse(appinfo_path).getroot()
ns = {"a": "http://jetbrains.org/intellij/schema/application-info"}
default_laf = appinfo_root.find("a:default-laf", ns)
if default_laf is None:
    print(f"no <default-laf> element found in {appinfo_path}")
    sys.exit(1)

wanted_ids = set()
for attr in ("dark", "dark-classic"):
    value = default_laf.get(attr)
    if value:
        wanted_ids.add(value)
if not wanted_ids:
    print(f"<default-laf> in {appinfo_path} has neither dark= nor dark-classic= set")
    sys.exit(1)

# themeProvider elements can sit anywhere under <extensions> regardless of
# depth or namespace prefix on the enclosing extension point, so search the
# whole tree by local (namespace-stripped) tag name instead of a fixed path.
plugin_root = ET.parse(plugin_xml_path).getroot()
available_ids = {
    element.get("id")
    for element in plugin_root.iter()
    if element.tag.rsplit("}", 1)[-1] == "themeProvider" and element.get("id")
}

missing = wanted_ids - available_ids
if missing:
    print(
        f"default-laf theme id(s) {sorted(missing)} from {appinfo_path} not found among "
        f"themeProvider ids in the One Dark plugin.xml: {sorted(available_ids)}"
    )
    sys.exit(1)

print(f"default-laf theme id(s) {sorted(wanted_ids)} all found in the One Dark plugin.xml")
PY
then
  echo "stage-bundle: ABORT: default-laf theme id guard failed (see above)" >&2
  exit 9
fi
echo "stage-bundle: verified default-laf theme ids against the One Dark Theme plugin.xml"

mkdir -p "$DEST/one-dark-theme"
cp -R "$ONE_DARK_TMP/." "$DEST/one-dark-theme/"
cp "$ONE_DARK_LICENSE" "$DEST/one-dark-theme/LICENSE.txt"
echo "stage-bundle: staged One Dark Theme -> $DEST/one-dark-theme/"

# ---- summary --------------------------------------------------------------------------------
echo "stage-bundle: done, contents of $DEST:"
find "$DEST" -print | sed "s#^$DEST#.#" | sort
echo "stage-bundle: size summary:"
du -sh "$DEST"/* 2>/dev/null
