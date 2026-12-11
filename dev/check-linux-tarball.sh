#!/bin/bash
# M7g-4: static checks on a built RTLume linux-x64 .tar.gz. Runs on macOS or Linux and never
# executes anything from the tarball (ELF files are only inspected with `file`).
#
# Usage: dev/check-linux-tarball.sh <path-to.tar.gz>
# Exit:  0 all checks passed, 1 at least one FAIL, 2 bad usage.
# RTLUME_REPO_ROOT overrides the repo root (for dev/check-linux-tarball.test.sh).
#
# Layout expected (see PLAN.md "M7g"): single root dir rtlume/ with bin/rtlume (native launcher),
# bin/rtlume.sh, bin/rtlume64.vmoptions, bin/rtlume.png, jbr/, lib/, license/, product-info.json,
# third-party-plugins/rtlume/{LICENSE,lib/plugin-*.jar,surfer/{LICENSE-EUPL-1.2.txt,THIRD-PARTY-NOTICES.txt,index.html,surfer.js,
# surfer_bg.wasm,integration.js,SOURCE.md,SHA256SUMS},bin/{slang-server,verible-verilog-format,
# verible-verilog-lint}} and third-party-plugins/one-dark-theme/lib/*.jar.
#
# product-info.json has NO top-level os/arch fields: they live in launch[] entries
# (ProductInfoLaunchData in platform/buildData/src/productInfo/ProductInfoData.kt; values come
# from OsFamily.LINUX.osName = "Linux" and JvmArchitecture.x64.dirName = "amd64").
set -u -o pipefail
umask 022

if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
  echo "usage: dev/check-linux-tarball.sh <path-to.tar.gz>" >&2
  exit 2
fi
TARBALL="$1"

PASS_COUNT=0
FAIL_COUNT=0
pass() { echo "PASS  $1"; PASS_COUNT=$((PASS_COUNT + 1)); }
fail() { echo "FAIL  $1"; FAIL_COUNT=$((FAIL_COUNT + 1)); }
finish() {
  echo
  echo "$PASS_COUNT passed, $FAIL_COUNT failed"
  [ "$FAIL_COUNT" -eq 0 ] && exit 0
  exit 1
}

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-tarcheck.XXXXXX")"
trap 'rm -rf "$SCRATCH"' EXIT
trap 'rm -rf "$SCRATCH"; exit 130' INT
trap 'rm -rf "$SCRATCH"; exit 143' TERM

# ---- 1. gzip tar, listable ---------------------------------------------------------------------
if ! gzip -t "$TARBALL" 2>/dev/null; then
  fail "not a valid gzip file: $TARBALL"
  finish
fi
if ! tar -tzf "$TARBALL" > "$SCRATCH/list.raw" 2>"$SCRATCH/list.err"; then
  fail "gzip file is not a readable tar archive ($(head -1 "$SCRATCH/list.err"))"
  finish
fi
pass "file is a gzip tar archive"
# strip a leading ./ so both tar flavours agree
sed 's|^\./||' "$SCRATCH/list.raw" | grep -v '^$' > "$SCRATCH/list.txt"

# ---- 2. single root rtlume/ --------------------------------------------------------------------
ROOTS="$(sed 's|/.*||' "$SCRATCH/list.txt" | sort -u | tr '\n' ' ')"
if [ "$ROOTS" = "rtlume " ]; then
  pass "single top-level directory rtlume/"
else
  fail "top-level entries should be exactly 'rtlume', found: $ROOTS"
fi

# ---- 3. mac residue ----------------------------------------------------------------------------
MAC_HITS="$(grep -E '(^|/)Contents(/|$)|\.app(/|$)|(^|/)Info\.plist$' "$SCRATCH/list.txt" | head -3 | tr '\n' ' ')"
if [ -z "$MAC_HITS" ]; then
  pass "no Contents/, .app or Info.plist entries"
else
  fail "macOS leftovers in archive: $MAC_HITS"
fi

# ---- extract -----------------------------------------------------------------------------------
EX="$SCRATCH/x"
mkdir -p "$EX"
if ! tar -xzf "$TARBALL" -C "$EX" 2>"$SCRATCH/extract.err"; then
  fail "tar extraction failed: $(head -1 "$SCRATCH/extract.err")"
  finish
fi
R="$EX/rtlume"
if [ ! -d "$R" ]; then
  fail "rtlume/ missing after extraction"
  finish
fi

# ---- 4. key paths ------------------------------------------------------------------------------
for p in bin/rtlume bin/rtlume.sh bin/rtlume64.vmoptions bin/rtlume.png product-info.json \
         jbr/bin/java lib license third-party-plugins/rtlume/bin/slang-server \
         third-party-plugins/rtlume/bin/verible-verilog-format \
         third-party-plugins/rtlume/bin/verible-verilog-lint; do
  if [ -e "$R/$p" ]; then pass "present: $p"; else fail "missing: $p"; fi
done
# lib/ must hold at least one jar (an empty directory passes the -e test above)
if ls "$R"/lib/*.jar >/dev/null 2>&1; then pass "present: lib/*.jar"; else fail "missing: lib/*.jar (lib/ has no jar)"; fi
for pat in 'third-party-plugins/rtlume/lib/plugin-*.jar' 'third-party-plugins/one-dark-theme/lib/*.jar'; do
  # shellcheck disable=SC2086
  if ls $R/$pat >/dev/null 2>&1; then pass "present: $pat"; else fail "missing: $pat"; fi
done

# ---- 5. ELF x86-64 + executable bit ------------------------------------------------------------
for p in bin/rtlume bin/fsnotifier jbr/bin/java third-party-plugins/rtlume/bin/slang-server \
         third-party-plugins/rtlume/bin/verible-verilog-format \
         third-party-plugins/rtlume/bin/verible-verilog-lint; do
  f="$R/$p"
  [ -f "$f" ] || { fail "ELF check: $p missing"; continue; }
  desc="$(file -b "$f" 2>/dev/null)"
  case "$desc" in
    *"ELF 64-bit"*"x86-64"*) pass "ELF 64-bit x86-64: $p" ;;
    *) fail "not ELF 64-bit x86-64: $p ($desc)" ;;
  esac
  if [ -x "$f" ]; then pass "executable bit: $p"; else fail "no executable bit: $p"; fi
done
if [ -f "$R/bin/rtlume.sh" ]; then
  if [ -x "$R/bin/rtlume.sh" ]; then pass "executable bit: bin/rtlume.sh"; else fail "no executable bit: bin/rtlume.sh"; fi
fi

# ---- 6. license files --------------------------------------------------------------------------
for n in intellij-community-LICENSE.txt intellij-community-NOTICE.txt one-dark-theme-LICENSE.txt \
         slang-server-LICENSE.txt slang-server-THIRD-PARTY.txt verible-LICENSE.txt verible-THIRD-PARTY.txt; do
  if [ -s "$R/license/$n" ]; then pass "license/$n"; else fail "license/$n missing or empty"; fi
done
# M34: the Surfer web build and its EUPL-1.2 text travel with the plugin directory, not license/.
for n in LICENSE-EUPL-1.2.txt THIRD-PARTY-NOTICES.txt index.html surfer.js surfer_bg.wasm integration.js SOURCE.md SHA256SUMS; do
  if [ -s "$R/third-party-plugins/rtlume/surfer/$n" ]; then pass "surfer/$n"; else fail "third-party-plugins/rtlume/surfer/$n missing or empty"; fi
done

# M37: RTLume's own LICENSE sits in the plugin directory (copied there with the whole plugin dir).
RTL_LIC="$R/third-party-plugins/rtlume/LICENSE"
REPO_LIC="${RTLUME_REPO_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}/LICENSE"
if [ ! -f "$REPO_LIC" ]; then
  fail "repo LICENSE missing: $REPO_LIC (cannot compare)"
elif [ ! -s "$RTL_LIC" ]; then
  fail "third-party-plugins/rtlume/LICENSE missing or empty"
elif ! cmp -s "$RTL_LIC" "$REPO_LIC"; then
  fail "third-party-plugins/rtlume/LICENSE differs from repo LICENSE"
else
  pass "third-party-plugins/rtlume/LICENSE"
fi

# ---- 7. product-info.json ----------------------------------------------------------------------
if [ -f "$R/product-info.json" ]; then
  PI_OUT="$(python3 - "$R/product-info.json" <<'PY'
import json, sys
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception as e:
    print("FAIL product-info.json does not parse: %s" % e)
    sys.exit(0)
launch = d.get("launch") or []
if not launch:
    print("FAIL product-info.json has no launch[] entries")
else:
    bad = [(l.get("os"), l.get("arch")) for l in launch
           if l.get("os") != "Linux" or l.get("arch") not in ("amd64", "x64")]
    if bad:
        print("FAIL product-info.json launch[] os/arch not Linux/amd64: %r" % bad)
    else:
        print("PASS product-info.json launch[] is Linux/%s" % launch[0].get("arch"))
    if launch[0].get("launcherPath") == "bin/rtlume":
        print("PASS product-info.json launcherPath is bin/rtlume")
    else:
        print("FAIL product-info.json launcherPath is %r, expected bin/rtlume" % launch[0].get("launcherPath"))
    if launch[0].get("javaExecutablePath") == "jbr/bin/java":
        print("PASS product-info.json javaExecutablePath is jbr/bin/java")
    else:
        print("FAIL product-info.json javaExecutablePath is %r, expected jbr/bin/java" % launch[0].get("javaExecutablePath"))
bp = d.get("bundledPlugins")
if isinstance(bp, list) and bp:
    print("PASS product-info.json bundledPlugins non-empty (%d)" % len(bp))
else:
    print("FAIL product-info.json bundledPlugins empty or missing")
PY
)"
  if [ -z "$PI_OUT" ]; then
    fail "product-info.json check produced no output (python3 failed)"
  else
    while IFS= read -r line; do
      case "$line" in
        PASS\ *) pass "${line#PASS }" ;;
        *) fail "${line#FAIL }" ;;
      esac
    done <<< "$PI_OUT"
  fi
else
  fail "product-info.json missing, cannot check os/arch"
fi

finish
