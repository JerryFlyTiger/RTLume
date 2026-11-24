#!/bin/bash
# Self-test for dev/check-jcef-isolation.sh: fake source trees in a temp dir
# (via RTLUME_JCEF_SCAN_DIR), one case per rule and per exemption.
# Usage: dev/check-jcef-isolation.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/check-jcef-isolation.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-jcefiso-test.XXXXXX")" || exit 1
cleanup() { chmod -R u+rwx "$WORK" 2>/dev/null; rm -rf "$WORK"; }
trap 'cleanup' EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

fails=0
# run_case <name> <expected-exit> <expected-output-regex-or-empty> <relative dir> <kotlin line>
run_case() {
  local name="$1" want="$2" pat="$3" sub="$4" line="$5" dir="$WORK/$1" out rc
  mkdir -p "$dir/$sub"
  printf 'package x\n\n%s\n' "$line" > "$dir/$sub/Panel.kt"
  out="$(RTLUME_JCEF_SCAN_DIR="$dir" bash "$CHECK" 2>&1)"; rc=$?
  if [ "$rc" != "$want" ]; then
    echo "FAIL  $name: exit $rc, wanted $want: $out"; fails=$((fails + 1)); return
  fi
  if [ -n "$pat" ] && ! printf '%s\n' "$out" | grep -qE "$pat"; then
    echo "FAIL  $name: output lacks /$pat/: $out"; fails=$((fails + 1)); return
  fi
  echo "ok    $name"
}

CORE=dev/rtlume/run/waveform/embedded
JC=dev/rtlume/run/waveform/embedded/jcef
JX=dev/rtlume/run/waveform/embedded/jcefx

run_case clean 0 '^OK' "$CORE" 'class Panel'
run_case a_import 1 'Panel\.kt:3:' "$CORE" 'import com.intellij.ui.jcef.JBCefApp'
run_case a_fqn 1 'Panel\.kt:3:' "$CORE" 'val x = org.cef.CefApp.getInstance()'
run_case a_kdoc 0 '^OK' "$CORE" ' * see com.intellij.ui.jcef.JBCefApp'
run_case a_line_comment 0 '^OK' "$CORE" '    // org.cef.x'
run_case a_in_jcef 0 '^OK' "$JC" 'import org.cef.browser.CefBrowser'
run_case a_in_jcefx 1 'Panel\.kt:3:' "$JX" 'import org.cef.browser.CefBrowser'
run_case b_core 1 'Panel\.kt:3:' "$CORE" 'import dev.rtlume.run.waveform.embedded.jcef.RtlumeSurferPanel'
run_case b_in_jcef 0 '^OK' "$JC" 'import dev.rtlume.run.waveform.embedded.jcef.RtlumeSurferPanel'

# The jcef-package exemption looks at the path field only, not at text that mentions the path.
run_case a_path_text_in_core 1 'Panel\.kt:3:' "$CORE" 'val x = org.cef.CefApp.getInstance() // /run/waveform/embedded/jcef/'
# Single-line block comments are NOT skipped (pinned: a false block is cheaper than a missed leak).
run_case a_single_line_kdoc 1 'Panel\.kt:3:' "$CORE" '/** see org.cef.CefApp */'
run_case a_single_line_block_comment 1 'Panel\.kt:3:' "$CORE" '/* org.cef.CefApp */'

# A grep failure (unreadable subdirectory) must fail the check, not print OK. Not testable as root.
if [ "$(id -u)" = 0 ]; then
  echo "SKIP  grep_error (running as root)"
else
  gdir="$WORK/grep_error"
  mkdir -p "$gdir/$CORE" "$gdir/locked"
  printf 'package x\n\nclass Panel\n' > "$gdir/$CORE/Panel.kt"
  chmod 000 "$gdir/locked"
  out="$(RTLUME_JCEF_SCAN_DIR="$gdir" bash "$CHECK" 2>&1)"; rc=$?
  chmod -R u+rwx "$gdir/locked"
  if [ "$rc" != 1 ]; then echo "FAIL  grep_error: exit $rc, wanted 1: $out"; fails=$((fails + 1))
  elif printf '%s\n' "$out" | grep -q '^OK'; then echo "FAIL  grep_error: printed OK: $out"; fails=$((fails + 1))
  else echo "ok    grep_error"; fi
fi

# A missing scan directory must not pass silently, and must say why.
out="$(RTLUME_JCEF_SCAN_DIR="$WORK/nope" bash "$CHECK" 2>&1)"; rc=$?
if [ "$rc" != 1 ]; then echo "FAIL  missing_dir: exit $rc, wanted 1: $out"; fails=$((fails + 1))
elif ! printf '%s\n' "$out" | grep -q 'does not exist'; then echo "FAIL  missing_dir: output lacks 'does not exist': $out"; fails=$((fails + 1))
else echo "ok    missing_dir"; fi

cleanup
if [ -e "$WORK" ]; then echo "FAIL  temp dir $WORK still exists"; fails=$((fails + 1)); fi

if [ "$fails" -ne 0 ]; then echo "$fails case(s) failed"; exit 1; fi
echo "all passed"
