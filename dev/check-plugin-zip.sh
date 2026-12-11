#!/bin/bash
# M37: the plugin zip must also carry RTLume's own LICENSE at RTLume/LICENSE (identical to the repo root one).
# M34: the plugin zip must carry the upstream Surfer web build under RTLume/surfer/ (byte-identical,
# index.html carries SRI), must carry exactly the files third_party/surfer-web/SHA256SUMS lists (plus
# SHA256SUMS and SOURCE.md themselves) and nothing else, and the *test* sandbox must not carry it
# (unit tests assume "no dist").
#
# Usage: dev/check-plugin-zip.sh [--require-test-sandbox] [path-to-RTLume-<pluginVersion>.zip]
#   no zip argument: plugin/build/distributions/RTLume-<pluginVersion>.zip (version from gradle.properties)
#   --require-test-sandbox: a missing test sandbox plugins-test/RTLume is a FAIL, not a SKIP (gate.sh)
# RTLUME_REPO_ROOT overrides the repo root (for dev/check-plugin-zip.test.sh).
# Always ends with a summary line "check-plugin-zip: N FAIL" or "check-plugin-zip: all PASS".
# No `set -e`: every problem must be counted and the summary must always be printed.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="${RTLUME_REPO_ROOT:-$(cd "$SCRIPT_DIR/.." && pwd)}"
SURFER_SRC="$REPO_ROOT/third_party/surfer-web"
SUMS="$SURFER_SRC/SHA256SUMS"
REQUIRED="index.html surfer.js surfer_bg.wasm integration.js LICENSE-EUPL-1.2.txt THIRD-PARTY-NOTICES.txt"
fails=0
pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*"; fails=$((fails + 1)); }

TMP=""
cleanup() { if [ -n "$TMP" ]; then rm -rf "$TMP"; fi; }
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

finish() {
  if [ "$fails" -ne 0 ]; then echo "check-plugin-zip: $fails FAIL"; exit 1; fi
  echo "check-plugin-zip: all PASS"
  exit 0
}

REQUIRE_SANDBOX=0
ZIP=""
for arg in "$@"; do
  case "$arg" in
    --require-test-sandbox) REQUIRE_SANDBOX=1 ;;
    *) ZIP="$arg" ;;
  esac
done

if [ -z "$ZIP" ]; then
  # Same read as dev/stage-rtlume-bundle.sh: the exact file name, not a glob.
  VERSION="$(sed -n 's/^pluginVersion[[:space:]]*=[[:space:]]*//p' "$REPO_ROOT/gradle.properties" 2>/dev/null | head -n1)"
  if [ -z "$VERSION" ]; then
    fail "could not read pluginVersion from $REPO_ROOT/gradle.properties"
    finish
  fi
  ZIP="$REPO_ROOT/plugin/build/distributions/RTLume-${VERSION}.zip"
fi

TMP="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-zipcheck.XXXXXX")" || { echo "FAIL: mktemp failed"; echo "check-plugin-zip: 1 FAIL"; exit 1; }

# ---- the expected file list (SHA256SUMS), parsed without relying on a trailing newline ----------
want_names="$TMP/want-names.txt"
want_hashes="$TMP/want-hashes.txt"
: > "$want_names"
: > "$want_hashes"
if [ ! -s "$SUMS" ]; then
  fail "$SUMS missing or empty"
else
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    [ -n "$line" ] || continue
    hash="${line%%[[:space:]]*}"
    name="${line#"$hash"}"
    name="${name#"${name%%[![:space:]]*}"}"
    name="${name#\*}"
    if [ -z "$name" ]; then fail "SHA256SUMS line without a file name: $line"; continue; fi
    printf '%s\n' "$name" >> "$want_names"
    printf '%s %s\n' "$hash" "$name" >> "$want_hashes"
  done < "$SUMS"
  if [ ! -s "$want_names" ]; then fail "SHA256SUMS lists no files"; fi
  for need in $REQUIRED; do
    if grep -qxF "$need" "$want_names"; then pass "SHA256SUMS lists $need"; else fail "SHA256SUMS does not list $need"; fi
  done
fi

# ---- the zip ------------------------------------------------------------------------------------
if [ ! -f "$ZIP" ]; then
  fail "zip not found: $ZIP"
  finish
fi
mkdir -p "$TMP/x"
if ! unzip -q "$ZIP" -d "$TMP/x" </dev/null 2>"$TMP/unzip.err"; then
  fail "cannot unzip $ZIP: $(head -c 200 "$TMP/unzip.err" | tr '\n' ' ')"
  finish
fi

# The plugin jar must sit in <pluginPath>/lib/: SurferDistLocator finds surfer/ two levels above it.
if [ -d "$TMP/x/RTLume/lib" ] && [ -n "$(find "$TMP/x/RTLume/lib" -maxdepth 1 -name '*.jar' 2>/dev/null | head -n1)" ]; then
  pass "zip has RTLume/lib/*.jar"
else
  fail "zip has no RTLume/lib/*.jar"
fi

# M37: RTLume's own LICENSE (repo root) travels in the plugin directory, byte-identical.
if [ ! -f "$REPO_ROOT/LICENSE" ]; then
  fail "repo LICENSE missing: $REPO_ROOT/LICENSE (cannot compare)"
elif [ ! -f "$TMP/x/RTLume/LICENSE" ]; then
  fail "zip has no RTLume/LICENSE"
elif [ ! -s "$TMP/x/RTLume/LICENSE" ]; then
  fail "RTLume/LICENSE is empty in zip"
elif cmp -s "$TMP/x/RTLume/LICENSE" "$REPO_ROOT/LICENSE"; then
  pass "RTLume/LICENSE identical to repo LICENSE"
else
  fail "RTLume/LICENSE differs from repo LICENSE"
fi

S="$TMP/x/RTLume/surfer"
if [ -d "$S" ]; then
  pass "zip has RTLume/surfer/"

  # the licence text carries the EUPL terms: an empty one is as bad as a missing one
  if [ -f "$S/LICENSE-EUPL-1.2.txt" ] && [ ! -s "$S/LICENSE-EUPL-1.2.txt" ]; then
    fail "surfer/LICENSE-EUPL-1.2.txt is empty in zip"
  fi

  # same for the third-party notices (M38 B): the hash check below catches a changed one, not an empty one
  if [ -f "$S/THIRD-PARTY-NOTICES.txt" ] && [ ! -s "$S/THIRD-PARTY-NOTICES.txt" ]; then
    fail "surfer/THIRD-PARTY-NOTICES.txt is empty in zip"
  fi

  # each listed file: present and byte-identical by hash
  while read -r want name; do
    [ -n "$name" ] || continue
    if [ ! -f "$S/$name" ]; then
      fail "surfer/$name missing in zip"
      continue
    fi
    got="$(shasum -a 256 "$S/$name" | awk '{print $1}')"
    if [ "$got" = "$want" ]; then pass "surfer/$name sha256 matches"; else fail "surfer/$name sha256 differs from SHA256SUMS"; fi
  done < "$want_hashes"

  # the two provenance files travel as-is
  for f in SHA256SUMS SOURCE.md; do
    if [ ! -f "$S/$f" ]; then
      fail "surfer/$f missing in zip"
    elif [ "$f" = SOURCE.md ] && [ ! -s "$S/$f" ]; then
      fail "surfer/$f is empty in zip"
    elif cmp -s "$S/$f" "$SURFER_SRC/$f"; then
      pass "surfer/$f identical to third_party/surfer-web/$f"
    else
      fail "surfer/$f differs from third_party/surfer-web/$f"
    fi
  done

  # both directions: everything under surfer/ (hidden files too) must be listed or be a provenance file
  { cat "$want_names"; printf 'SHA256SUMS\nSOURCE.md\n'; } | sort -u > "$TMP/expected.txt"
  # Relative paths straight from `find` (no sed with $S in the pattern: a `|` in TMPDIR broke it and the
  # check passed on an empty list). `find` writes to a file first: no pipeline that could end early.
  if ! ( cd "$S" && find . ! -type d ) > "$TMP/found-rel.txt" 2>"$TMP/find.err"; then
    fail "find under surfer/ failed: $(head -c 200 "$TMP/find.err" | tr '\n' ' ')"
  fi
  sed 's|^\./||' "$TMP/found-rel.txt" | sort -u > "$TMP/found.txt"
  if [ ! -s "$TMP/found.txt" ]; then fail "no files found under surfer/ (file list empty)"; fi
  extras="$(comm -13 "$TMP/expected.txt" "$TMP/found.txt" | tr '\n' ' ')"
  if [ -z "$extras" ]; then pass "no unexpected files under surfer/"; else fail "unexpected files under surfer/: $extras"; fi
else
  fail "zip has no RTLume/surfer/"
fi

# ---- the test sandbox must NOT carry surfer/ ----------------------------------------------------
shopt -s nullglob
tests=("$REPO_ROOT"/.intellijPlatform/sandbox/*/*/plugins-test/RTLume)
shopt -u nullglob
if [ "${#tests[@]}" -eq 0 ]; then
  if [ "$REQUIRE_SANDBOX" -eq 1 ]; then
    fail "no test sandbox plugins-test/RTLume (required)"
  else
    echo "SKIP: no test sandbox plugins-test/RTLume"
  fi
else
  for d in "${tests[@]}"; do
    if [ -e "$d/surfer" ]; then fail "test sandbox has surfer/: $d/surfer"; else pass "test sandbox has no surfer/: $d"; fi
  done
fi

finish
