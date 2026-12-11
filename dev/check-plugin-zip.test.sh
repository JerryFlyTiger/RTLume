#!/bin/bash
# Self-test for dev/check-plugin-zip.sh (M34): builds a fake repo root (RTLUME_REPO_ROOT) with a fake
# third_party/surfer-web, fake plugin zips made with `zip`, and a fake test sandbox, then checks the
# exit code and the output of the checker for one passing and several broken shapes.
# Usage: dev/check-plugin-zip.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/check-plugin-zip.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-zipcheck-test.XXXXXX")" || exit 1
trap 'rm -rf "$WORK"' EXIT
trap 'rm -rf "$WORK"; exit 130' INT
trap 'rm -rf "$WORK"; exit 143' TERM

if ! command -v zip >/dev/null 2>&1 || ! command -v unzip >/dev/null 2>&1; then
  echo "check-plugin-zip.test: zip/unzip not found" >&2
  exit 1
fi

PASS=0
FAIL=0
# LICENSE-EUPL-1.2.txt stays last: test 3's second case tampers with LICENSE-EUPL-1.2.txt to check that
# the last line of SHA256SUMS (no trailing newline) is still compared.
FILES="index.html surfer.js surfer_bg.wasm integration.js THIRD-PARTY-NOTICES.txt LICENSE-EUPL-1.2.txt"

# new_repo <name>: fake repo root with surfer-web sources + SHA256SUMS + SOURCE.md, version 0.1.0.
# Sets REPO. The zip content tree is prepared by new_zip.
new_repo() {
  REPO="$WORK/$1"
  mkdir -p "$REPO/third_party/surfer-web" "$REPO/plugin/build/distributions"
  echo "pluginVersion = 0.1.0" > "$REPO/gradle.properties"
  printf 'RTLume licence text\n' > "$REPO/LICENSE"
  local f
  for f in $FILES; do printf 'content of %s\n' "$f" > "$REPO/third_party/surfer-web/$f"; done
  printf 'source notes\n' > "$REPO/third_party/surfer-web/SOURCE.md"
  ( cd "$REPO/third_party/surfer-web" && shasum -a 256 $FILES > SHA256SUMS )
}

# new_zip <repo> <zip-path> [mutator-name]: zip with RTLume/surfer/ copied from the repo's surfer-web,
# then the mutator (a shell function taking the staged surfer dir) breaks it.
new_zip() {
  local repo="$1" out="$2" mut="${3:-}"
  local stage="$WORK/stage.$$.$RANDOM"
  mkdir -p "$stage/RTLume/lib" "$stage/RTLume/surfer"
  echo jar > "$stage/RTLume/lib/plugin.jar"
  if [ -f "$repo/LICENSE" ]; then cp "$repo/LICENSE" "$stage/RTLume/LICENSE"; fi
  local f
  for f in $FILES SHA256SUMS SOURCE.md; do
    # a file the repo does not have is left out of the zip too (cases that remove it from both)
    if [ -f "$repo/third_party/surfer-web/$f" ]; then cp "$repo/third_party/surfer-web/$f" "$stage/RTLume/surfer/$f"; fi
  done
  if [ -n "$mut" ]; then "$mut" "$stage/RTLume/surfer" "$stage"; fi
  rm -f "$out"
  ( cd "$stage" && zip -q -r "$out" RTLume )
  rm -rf "$stage"
}

mut_none() { :; }
mut_no_surfer() { rm -rf "$1"; }
mut_no_integration() { rm -f "$1/integration.js"; }
mut_evil() { echo evil > "$1/evil.wasm"; }
mut_hidden() { echo h > "$1/.hidden"; }
mut_vcd() { echo v > "$1/wave.vcd"; }
mut_source_differs() { echo "different" > "$1/SOURCE.md"; }
mut_sums_differs() { echo "# extra" >> "$1/SHA256SUMS"; }
mut_no_lib() { rm -rf "$2/RTLume/lib"; }
mut_lib_no_jar() { rm -f "$2"/RTLume/lib/*.jar; echo x > "$2/RTLume/lib/readme.txt"; }
mut_no_license() { rm -f "$2/RTLume/LICENSE"; }
mut_license_differs() { echo "different" > "$2/RTLume/LICENSE"; }
mut_license_empty() { : > "$2/RTLume/LICENSE"; }
mut_wasm_bytes() { echo "tampered" > "$1/surfer_bg.wasm"; }

# run <name> <want-exit> <pattern> [args...]: runs the checker against $REPO, logs to $WORK/<name>.log.
# The pattern must match the output; the summary line must always be present (not for usage-type cases).
run() {
  local name="$1" want="$2" pat="$3"; shift 3
  local log="$WORK/$(echo "$name" | tr -c 'A-Za-z0-9\n' '_').log"
  RTLUME_REPO_ROOT="$REPO" bash "$CHECK" "$@" > "$log" 2>&1
  local rc=$?
  if [ "$rc" -eq "$want" ] && grep -Eq "$pat" "$log" && grep -Eq '^check-plugin-zip: (all PASS|[0-9]+ FAIL)$' "$log"; then
    echo "PASS  $name (exit $rc)"; PASS=$((PASS + 1))
  else
    echo "FAIL  $name: exit $rc (want $want, pattern '$pat')"; grep -E '^FAIL|^check-plugin-zip' "$log" | head -5
    FAIL=$((FAIL + 1))
  fi
}

DEFAULT_ZIP() { echo "$REPO/plugin/build/distributions/RTLume-0.1.0.zip"; }

# 1: all good (default zip name from pluginVersion; sandbox absent without the flag -> SKIP)
new_repo t1; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "all good" 0 '^check-plugin-zip: all PASS$'
run "no sandbox without flag -> SKIP" 0 '^SKIP: no test sandbox'

# 2: all good with explicit zip argument
run "explicit zip argument" 0 '^check-plugin-zip: all PASS$' "$(DEFAULT_ZIP)"

# 3: SHA256SUMS without trailing newline and a wrong hash on the last line (that line must still be checked)
new_repo t3
printf '%s' "$(cat "$REPO/third_party/surfer-web/SHA256SUMS")" > "$REPO/third_party/surfer-web/SHA256SUMS.tmp"
mv "$REPO/third_party/surfer-web/SHA256SUMS.tmp" "$REPO/third_party/surfer-web/SHA256SUMS"
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "no trailing newline, good hashes" 0 '^check-plugin-zip: all PASS$'
# last line = LICENSE-EUPL-1.2.txt; change the zip's copy so only that hash mismatches
mut_lic() { echo "tampered" > "$1/LICENSE-EUPL-1.2.txt"; }
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_lic
run "no trailing newline, wrong last hash" 1 '^FAIL: surfer/LICENSE-EUPL-1.2.txt sha256 differs'

# 4: empty SHA256SUMS
new_repo t4; : > "$REPO/third_party/surfer-web/SHA256SUMS"; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "empty SHA256SUMS" 1 'SHA256SUMS (missing or empty|lists no files)'

new_repo t4b; printf '\n\n' > "$REPO/third_party/surfer-web/SHA256SUMS"; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "SHA256SUMS with no entries" 1 '^FAIL: SHA256SUMS lists no files'

# 5: SHA256SUMS lacks integration.js (and the zip lacks it too)
new_repo t5
grep -v ' integration.js$' "$REPO/third_party/surfer-web/SHA256SUMS" > "$REPO/third_party/surfer-web/SHA256SUMS.tmp"
mv "$REPO/third_party/surfer-web/SHA256SUMS.tmp" "$REPO/third_party/surfer-web/SHA256SUMS"
rm "$REPO/third_party/surfer-web/integration.js"
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "SHA256SUMS does not list integration.js" 1 '^FAIL: SHA256SUMS does not list integration.js'

# 6: the zip lacks integration.js
new_repo t6; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_no_integration
run "zip missing integration.js" 1 '^FAIL: surfer/integration.js missing in zip'

# 7: extra files
new_repo t7; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_evil
run "extra evil.wasm" 1 '^FAIL: unexpected files under surfer/: .*evil\.wasm'
new_repo t7b; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_hidden
run "extra .hidden" 1 '^FAIL: unexpected files under surfer/: .*\.hidden'
new_repo t7c; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_vcd
run "extra .vcd" 1 '^FAIL: unexpected files under surfer/: .*wave\.vcd'

# 8: SOURCE.md differs; a listed file's bytes differ
new_repo t8; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_source_differs
run "SOURCE.md differs" 1 '^FAIL: surfer/SOURCE.md differs'
new_repo t8b; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_wasm_bytes
run "surfer_bg.wasm bytes differ" 1 '^FAIL: surfer/surfer_bg.wasm sha256 differs'

# 9: zip without surfer/ -> red, and the summary line is still printed (run() checks it)
new_repo t9; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_no_surfer
run "zip without surfer/" 1 '^FAIL: zip has no RTLume/surfer/'

# 10: --require-test-sandbox with no sandbox -> FAIL; with a clean sandbox -> PASS; sandbox with surfer/ -> FAIL
new_repo t10; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "--require-test-sandbox, no sandbox" 1 '^FAIL: no test sandbox plugins-test/RTLume \(required\)' --require-test-sandbox
mkdir -p "$REPO/.intellijPlatform/sandbox/IC-2025.1/idea_test/plugins-test/RTLume/lib"
run "--require-test-sandbox, clean sandbox" 0 '^check-plugin-zip: all PASS$' --require-test-sandbox
mkdir -p "$REPO/.intellijPlatform/sandbox/IC-2025.1/idea_test/plugins-test/RTLume/surfer"
run "test sandbox has surfer/" 1 '^FAIL: test sandbox has surfer/'

# 11: two zip versions side by side; only pluginVersion's counts (the stray one is broken)
new_repo t11; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
new_zip "$REPO" "$REPO/plugin/build/distributions/RTLume-0.2.0.zip" mut_evil
run "two zips, only pluginVersion's is checked" 0 '^check-plugin-zip: all PASS$'

# 12: no zip at all (default name) -> red with summary
new_repo t12
run "default zip missing" 1 '^FAIL: zip not found'

# 13 (B1): the licence text is required; gone from repo+SHA256SUMS+zip all together must still be red
new_repo t13
rm "$REPO/third_party/surfer-web/LICENSE-EUPL-1.2.txt"
grep -v ' LICENSE-EUPL-1.2.txt$' "$REPO/third_party/surfer-web/SHA256SUMS" > "$REPO/third_party/surfer-web/SHA256SUMS.tmp"
mv "$REPO/third_party/surfer-web/SHA256SUMS.tmp" "$REPO/third_party/surfer-web/SHA256SUMS"
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "licence text absent everywhere" 1 '^FAIL: SHA256SUMS does not list LICENSE-EUPL-1.2.txt'
new_repo t13b; : > "$REPO/third_party/surfer-web/LICENSE-EUPL-1.2.txt"
( cd "$REPO/third_party/surfer-web" && shasum -a 256 $FILES > SHA256SUMS )
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "empty licence text, matching hash" 1 '^FAIL: surfer/LICENSE-EUPL-1.2.txt is empty in zip'
new_repo t13c; : > "$REPO/third_party/surfer-web/SOURCE.md"; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "empty SOURCE.md" 1 '^FAIL: surfer/SOURCE.md is empty in zip'

# 14 (B10): every REQUIRED name missing from SHA256SUMS, one at a time
for need in index.html surfer.js surfer_bg.wasm integration.js LICENSE-EUPL-1.2.txt THIRD-PARTY-NOTICES.txt; do
  new_repo "t14-$need"
  grep -v " $need\$" "$REPO/third_party/surfer-web/SHA256SUMS" > "$REPO/third_party/surfer-web/SHA256SUMS.tmp"
  mv "$REPO/third_party/surfer-web/SHA256SUMS.tmp" "$REPO/third_party/surfer-web/SHA256SUMS"
  new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
  run "SHA256SUMS lacks $need" 1 "^FAIL: SHA256SUMS does not list ${need//./\\.}"
done

# 15 (B2): TMPDIR containing '|' must not hide an extra file
mkdir -p "$WORK/tm|p"
new_repo t15; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_evil
TMPDIR="$WORK/tm|p" run "TMPDIR with | still catches extra file" 1 '^FAIL: unexpected files under surfer/: .*evil\.wasm'
TMPDIR="$WORK/tm|p" run "TMPDIR with | does not break a good zip" 0 '^check-plugin-zip: all PASS$' "$WORK/t1/plugin/build/distributions/RTLume-0.1.0.zip"

# 16 (B3): plugin lib jar
new_repo t16; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_no_lib
run "zip without lib/" 1 '^FAIL: zip has no RTLume/lib/\*\.jar'
new_repo t16b; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_lib_no_jar
run "lib/ without a jar" 1 '^FAIL: zip has no RTLume/lib/\*\.jar'

# 17 (B10): zip's SHA256SUMS differs; broken zip; CRLF SHA256SUMS; unreadable pluginVersion
new_repo t17; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_sums_differs
run "zip SHA256SUMS differs" 1 '^FAIL: surfer/SHA256SUMS differs'
new_repo t17b; echo "this is not a zip" > "$WORK/bad.zip"
run "broken zip" 1 '^FAIL: cannot unzip' "$WORK/bad.zip"
new_repo t17c
sed $'s/$/\r/' "$REPO/third_party/surfer-web/SHA256SUMS" > "$REPO/third_party/surfer-web/SHA256SUMS.tmp"
mv "$REPO/third_party/surfer-web/SHA256SUMS.tmp" "$REPO/third_party/surfer-web/SHA256SUMS"
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "CRLF SHA256SUMS" 0 '^check-plugin-zip: all PASS$'
new_repo t17d; rm "$REPO/gradle.properties"
run "pluginVersion unreadable" 1 '^FAIL: could not read pluginVersion'

# 19 (M38 B): THIRD-PARTY-NOTICES.txt in the zip
mut_no_notices() { rm -f "$1/THIRD-PARTY-NOTICES.txt"; }
mut_notices_bytes() { printf 'x' >> "$1/THIRD-PARTY-NOTICES.txt"; }
new_repo t19; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_no_notices
run "zip without THIRD-PARTY-NOTICES.txt" 1 '^FAIL: surfer/THIRD-PARTY-NOTICES.txt missing in zip'
new_repo t19b; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_notices_bytes
run "zip THIRD-PARTY-NOTICES.txt differs" 1 '^FAIL: surfer/THIRD-PARTY-NOTICES.txt sha256 differs'
new_repo t19c; : > "$REPO/third_party/surfer-web/THIRD-PARTY-NOTICES.txt"
( cd "$REPO/third_party/surfer-web" && shasum -a 256 $FILES > SHA256SUMS )
new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none
run "empty THIRD-PARTY-NOTICES.txt, matching hash" 1 '^FAIL: surfer/THIRD-PARTY-NOTICES.txt is empty in zip'

# 18 (M37): RTLume/LICENSE in the zip
new_repo t18; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_no_license
run "zip without RTLume/LICENSE" 1 '^FAIL: zip has no RTLume/LICENSE'
new_repo t18b; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_license_differs
run "zip RTLume/LICENSE differs" 1 '^FAIL: RTLume/LICENSE differs from repo LICENSE'
new_repo t18c; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_license_empty
run "zip RTLume/LICENSE empty" 1 '^FAIL: RTLume/LICENSE is empty in zip'
new_repo t18d; new_zip "$REPO" "$(DEFAULT_ZIP)" mut_none; rm "$REPO/LICENSE"
run "repo LICENSE missing, zip has one" 1 '^FAIL: repo LICENSE missing: '

echo
echo "check-plugin-zip.test: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
