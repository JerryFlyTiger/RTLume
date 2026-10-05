#!/bin/bash
# Self-test for dev/check-real-server-tests.sh: fake TEST-<fqcn>.xml reports in a temp dir
# (via RTLUME_TEST_RESULTS_DIR) and the checker's exit code for normal and optional classes.
# Also checks that every optional class still has its source file, declaring its package and class name.
# Usage: dev/check-real-server-tests.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/check-real-server-tests.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-realtests-test.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
trap 'rm -rf "$WORK"; exit 130' INT
trap 'rm -rf "$WORK"; exit 143' TERM

# Read the class lists from the checker itself instead of copying them.
read_array() {
  sed -n "/^$1=(/,/^)/p" "$CHECK" | grep -E '^\s+dev\.' | tr -d ' '
}
CLASSES=(); while IFS= read -r l; do CLASSES+=("$l"); done < <(read_array CLASSES)
OPTIONAL=(); while IFS= read -r l; do OPTIONAL+=("$l"); done < <(read_array OPTIONAL_CLASSES)
if [ "${#CLASSES[@]}" -lt 1 ] || [ "${#OPTIONAL[@]}" -lt 1 ]; then
  echo "FAIL  could not read the CLASSES / OPTIONAL_CLASSES arrays from check-real-server-tests.sh (${#CLASSES[@]} normal, ${#OPTIONAL[@]} optional)"; exit 1
fi

# write_xml <dir> <fqcn> <tests> <skipped> <failures> <errors>
write_xml() {
  printf '<?xml version="1.0"?>\n<testsuite name="%s" tests="%s" skipped="%s" failures="%s" errors="%s"/>\n' \
    "$2" "$3" "$4" "$5" "$6" > "$1/TEST-$2.xml"
}

# scenario <dir> <class-or-empty> <kind>: start from all-good reports, then break one class.
# kind: missing | skipped | partial | failure | error | empty | truncated | wrapped | wrapped_attrs | notests
build() {
  local dir="$1" target="$2" kind="$3" c
  mkdir -p "$dir"
  for c in "${CLASSES[@]}" "${OPTIONAL[@]}"; do write_xml "$dir" "$c" 3 0 0 0; done
  [ -z "$target" ] && return
  case "$kind" in
    missing) rm -f "$dir/TEST-$target.xml" ;;
    skipped) write_xml "$dir" "$target" 3 3 0 0 ;;
    partial) write_xml "$dir" "$target" 3 2 0 0 ;;
    empty)   : > "$dir/TEST-$target.xml" ;;
    truncated) printf '<?xml version="1.0"?>\n<testsuite name="%s" tests="3" ski' "$target" > "$dir/TEST-$target.xml" ;;
    wrapped) printf '<?xml version="1.0"?>\n<testsuites><testsuite name="%s" tests="3" skipped="0" failures="0" errors="0"/></testsuites>\n' "$target" > "$dir/TEST-$target.xml" ;;
    wrapped_attrs) printf '<?xml version="1.0"?>\n<testsuites tests="3" skipped="0" failures="0" errors="0"><testsuite name="%s" tests="3" skipped="0" failures="0" errors="0"/></testsuites>\n' "$target" > "$dir/TEST-$target.xml" ;;
    notests) printf '<?xml version="1.0"?>\n<testsuite name="%s" skipped="0" failures="0" errors="0"/>\n' "$target" > "$dir/TEST-$target.xml" ;;
    failure) write_xml "$dir" "$target" 3 0 1 0 ;;
    error)   write_xml "$dir" "$target" 3 0 0 1 ;;
  esac
}

PASS=0
FAIL=0

# A missing report for an optional class is only a note, so renaming or moving its test class
# would make the checker pass silently forever. Pin each optional class to its source file.
for o in "${OPTIONAL[@]}"; do
  src="$HERE/../plugin/src/test/kotlin/${o//.//}.kt"
  if [ -f "$src" ]; then
    echo "PASS  optional $o has a source file"; PASS=$((PASS + 1))
  else
    echo "FAIL  optional $o has no source file at plugin/src/test/kotlin/${o//.//}.kt"; FAIL=$((FAIL + 1))
    continue
  fi
  if grep -Eq "^package ${o%.*}$" "$src"; then
    echo "PASS  optional $o: source declares package ${o%.*}"; PASS=$((PASS + 1))
  else
    echo "FAIL  optional $o: source has no line 'package ${o%.*}'"; FAIL=$((FAIL + 1))
  fi
  # Annotations may sit on their own lines; the name may be followed by ' :', '(' or end of line.
  if grep -Eq "^[A-Za-z ]*class ${o##*.}( *:|\(|[ {]*$)" "$src"; then
    echo "PASS  optional $o: source declares class ${o##*.}"; PASS=$((PASS + 1))
  else
    echo "FAIL  optional $o: source does not declare class ${o##*.}"; FAIL=$((FAIL + 1))
  fi
done

# expect <name> <want-exit> <class-or-empty> <kind>
expect() {
  local name="$1" want="$2" target="$3" kind="$4" dir="$WORK/$1"
  dir="${dir// /_}"
  build "$dir" "$target" "$kind"
  RTLUME_TEST_RESULTS_DIR="$dir" bash "$CHECK" > "$dir.log" 2>&1
  local rc=$?
  if [ "$rc" -eq "$want" ]; then
    echo "PASS  $name (exit $rc)"; PASS=$((PASS + 1))
  else
    echo "FAIL  $name: exit $rc (want $want)"; tail -3 "$dir.log"; FAIL=$((FAIL + 1))
  fi
}

N="${CLASSES[0]}"
O="${OPTIONAL[0]}"
expect "all good"                  0 ""  ""
expect "normal class missing"      1 "$N" missing
expect "normal class all skipped"  1 "$N" skipped
expect "normal class failure"      1 "$N" failure
expect "normal class error"        1 "$N" error
expect "optional class missing"    0 "$O" missing
expect "optional class all skipped" 0 "$O" skipped
expect "optional class failure"    1 "$O" failure
expect "optional class error"      1 "$O" error
expect "normal class 1 of 3 ran"   0 "$N" partial
expect "normal class empty xml"    1 "$N" empty
expect "normal class truncated xml" 1 "$N" truncated
expect "optional class empty xml"  1 "$O" empty
expect "optional class truncated xml" 1 "$O" truncated
expect "optional class testsuites wrapper" 1 "$O" wrapped
expect "optional class testsuites wrapper with attrs" 1 "$O" wrapped_attrs
expect "optional class no tests attr" 1 "$O" notests
# every normal class is strict, not only the first
for c in "${CLASSES[@]}"; do expect "missing $c" 1 "$c" missing; done

echo
echo "check-real-server-tests.test: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
