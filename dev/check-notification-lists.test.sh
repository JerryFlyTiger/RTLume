#!/bin/bash
# Self-test for dev/check-notification-lists.sh: fake test trees in a temp dir
# (via RTLUME_NOTIFICATION_SCAN_DIR), one case per flagged shape plus clean ones.
# Usage: dev/check-notification-lists.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/check-notification-lists.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-notiflists-test.XXXXXX")" || exit 1
trap 'rm -rf "$WORK"' EXIT
trap 'rm -rf "$WORK"; exit 130' INT
trap 'rm -rf "$WORK"; exit 143' TERM

fails=0
# run_case <name> <expected-exit> <expected-output-regex-or-empty> <kotlin line>
run_case() {
  local name="$1" want="$2" pat="$3" line="$4" dir="$WORK/$1" out rc
  mkdir -p "$dir/a/b"
  printf 'package x\n\nclass T {\n%s\n}\n' "$line" > "$dir/a/b/T.kt"
  out="$(RTLUME_NOTIFICATION_SCAN_DIR="$dir" bash "$CHECK" 2>&1)"; rc=$?
  if [ "$rc" != "$want" ]; then
    echo "FAIL  $name: exit $rc, wanted $want: $out"; fails=$((fails + 1)); return
  fi
  if [ -n "$pat" ] && ! printf '%s\n' "$out" | grep -qE "$pat"; then
    echo "FAIL  $name: output lacks /$pat/: $out"; fails=$((fails + 1)); return
  fi
  echo "ok    $name"
}

run_case clean 0 '^OK' '    val n = 1'
run_case cow 0 '^OK' '    val n = CopyOnWriteArrayList<Notification>()'
run_case cow_typed 0 '^OK' '    val n: MutableList<Notification> = CopyOnWriteArrayList()'
run_case other_type 0 '^OK' '    val n = mutableListOf<String>()'
run_case mutableListOf 1 'T\.kt:4:' '    val n = mutableListOf<Notification>()'
run_case arrayList 1 'T\.kt:4:' '    val n = ArrayList<Notification>()'
run_case arrayListOf 1 'T\.kt:4:' '    val n = arrayListOf<Notification>()'
run_case untyped_ctor 1 'T\.kt:4:' '    val notifications: MutableList<Notification> = mutableListOf()'
run_case typed_arraylist 1 'T\.kt:4:' '    val n: MutableList<Notification> = ArrayList()'
run_case typed_arrayListOf 1 'T\.kt:4:' '    val n: MutableList<Notification> = arrayListOf()'
run_case typed_linkedlist 1 'T\.kt:4:' '    val n: MutableList<Notification> = LinkedList()'
run_case typed_mutableListOf_args 1 'T\.kt:4:' '    val n: MutableList<Notification> = mutableListOf(x)'
run_case linkedList 1 'T\.kt:4:' '    val n = LinkedList<Notification>()'
run_case cow_fqn 0 '^OK' '    val n = java.util.concurrent.CopyOnWriteArrayList<Notification>()'
run_case fqn_arraylist 1 'T\.kt:4:' '    val n = java.util.ArrayList<Notification>()'
# No indentation: only the `^` branch of the pattern can match this line.
run_case line_start 1 'T\.kt:4:' 'ArrayList<Notification>()'

# A missing scan directory must not pass silently, and must say why.
out="$(RTLUME_NOTIFICATION_SCAN_DIR="$WORK/nope" bash "$CHECK" 2>&1)"; rc=$?
if [ "$rc" = 0 ]; then echo "FAIL  missing_dir: exit 0: $out"; fails=$((fails + 1))
elif ! printf '%s\n' "$out" | grep -q 'does not exist'; then echo "FAIL  missing_dir: output lacks 'does not exist': $out"; fails=$((fails + 1))
else echo "ok    missing_dir"; fi

if [ "$fails" -ne 0 ]; then echo "$fails case(s) failed"; exit 1; fi
echo "all passed"
