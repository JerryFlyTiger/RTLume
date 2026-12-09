#!/bin/bash
# Self-test for the failure path of dev/gate.sh (PLAN.md M9): exit code pass-through, the
# syspolicyd log saving and the make/c++/yosys/dot/cocotb-config/bender/fusesoc prerequisite checks (M16 D10, M18, M20, M22, M23). Runs a copy of gate.sh
# in a temp repo with a stub gradlew, stub tools on PATH and a stub `log`; never runs real gradle,
# log show or the full gate.
# RTLUME_GATE_SELFTEST=1 makes the copy skip its own self-tests (no recursion, no slow re-run).
# Darwin: log saving cases need a JDK 21 (gate.sh resolves it with java_home). Linux: JAVA_HOME
# is faked, and the cases check that no log file is written (gate.sh only saves on Darwin).
# Usage: dev/gate.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-gate-test.XXXXXX")" || exit 1
trap 'rm -rf "$WORK"' EXIT
trap 'rm -rf "$WORK"; exit 130' INT
trap 'rm -rf "$WORK"; exit 143' TERM

PASS=0
FAIL=0
ok() { echo "PASS: $1"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $1 -- $2"; FAIL=$((FAIL + 1)); }
check() { if [ "$2" = 0 ]; then ok "$1"; else bad "$1" "$3"; fi; }

DARWIN=0
[ "$(uname -s)" = "Darwin" ] && DARWIN=1

STUBS="$WORK/stubs"
mkdir -p "$STUBS"
for t in slang-server verible-verilog-format verible-verilog-lint iverilog vvp verilator yosys dot cocotb-config make c++ bender fusesoc; do
    printf '#!/bin/sh\nexit 0\n' > "$STUBS/$t"
    chmod +x "$STUBS/$t"
done
# Stub `log`: records its arguments, prints STUB_LOG_LINES (default: a Gatekeeper line and a noise
# line), exits STUB_LOG_EXIT (default 0). STUB_LOG_BINARY=1: prints one GK line containing a NUL.
cat > "$STUBS/log" <<'STUB'
#!/bin/sh
echo "$@" > "$STUB_LOG_ARGS"
if [ -n "${STUB_LOG_ERR:-}" ]; then echo "$STUB_LOG_ERR" >&2; fi
if [ -n "${STUB_LOG_BINARY:-}" ]; then printf 'syspolicyd: GK scan\000x\n'
elif [ -n "${STUB_LOG_LINES+x}" ]; then printf '%s' "$STUB_LOG_LINES"
else printf 'syspolicyd: GK scan queued\nsyspolicyd: unrelated noise line\n'; fi
exit "${STUB_LOG_EXIT:-0}"
STUB
chmod +x "$STUBS/log"

# Stub `timeout` (own dir: case 4 puts $STUBS on a PATH that must have no timeout): records its
# arguments, then runs the command after the duration like the real one.
TSTUB="$WORK/tstub"
mkdir -p "$TSTUB"
cat > "$TSTUB/timeout" <<'STUB'
#!/bin/sh
echo "$@" > "$STUB_TIMEOUT_ARGS"
shift
exec "$@"
STUB
chmod +x "$TSTUB/timeout"

# A PATH with no timeout/gtimeout anywhere: symlinks to only what gate.sh needs.
SYSBIN="$WORK/sysbin"
mkdir -p "$SYSBIN"
for t in python3 bash sh env dirname uname date mkdir grep cat rm ls sort tail head tr sed basename sleep awk; do
    p="$(command -v "$t")" && ln -s "$p" "$SYSBIN/$t"
done

FAKE_JDK="$WORK/jdk"
mkdir -p "$FAKE_JDK/bin"
printf '#!/bin/sh\nexit 0\n' > "$FAKE_JDK/bin/java"; chmod +x "$FAKE_JDK/bin/java"
echo 'JAVA_VERSION="21.0.0"' > "$FAKE_JDK/release"

# new_repo <name> <gradle-exit>: fake repo with a copy of gate.sh and a stub gradlew.
new_repo() {
    REPO="$WORK/$1"
    mkdir -p "$REPO/dev"
    cp "$HERE/gate.sh" "$REPO/dev/gate.sh"
    # gate.sh runs the notification-list guard before gradle; give it an empty test tree to scan.
    cp "$HERE/check-notification-lists.sh" "$REPO/dev/check-notification-lists.sh"
    mkdir -p "$REPO/plugin/src/test/kotlin"
    # ... and the JCEF isolation guard likewise scans plugin/src/main/kotlin.
    cp "$HERE/check-jcef-isolation.sh" "$REPO/dev/check-jcef-isolation.sh"
    mkdir -p "$REPO/plugin/src/main/kotlin"
    # ... and the test fixture base guard needs both base classes in the test tree (its positive control).
    cp "$HERE/check-test-fixture-base.sh" "$REPO/dev/check-test-fixture-base.sh"
    mkdir -p "$REPO/plugin/src/test/kotlin/dev/rtlume/lsp"
    printf 'abstract class RtlumePlatformTestCase : BasePlatformTestCase()\n' > "$REPO/plugin/src/test/kotlin/dev/rtlume/RtlumePlatformTestCase.kt"
    printf 'abstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>()\n' > "$REPO/plugin/src/test/kotlin/dev/rtlume/lsp/RtlumeHeavyLspTestCase.kt"
    # gradlew records its start time, then sleeps 1s so a gate_started taken after gradle is visible.
    printf '#!/bin/sh\ndate "+%%Y-%%m-%%d %%H:%%M:%%S" > "%s"\nsleep 1\nexit %s\n' "$WORK/$1.gradle-start" "$2" > "$REPO/gradlew"
    chmod +x "$REPO/gradlew"
    # gate.sh runs the zip checker after a green gradle; a stub whose exit code a case controls via
    # ZIPCHECK_EXIT, leaving a marker (with its arguments) so a case can tell whether it ran.
    printf '#!/bin/sh\necho "$@" > "%s"\nexit "${ZIPCHECK_EXIT:-0}"\n' "$WORK/$1.zipcheck-ran" > "$REPO/dev/check-plugin-zip.sh"
    ZIPCHECK_MARKER="$WORK/$1.zipcheck-ran"
    GF="$REPO/logs/gate-failures"
    export STUB_LOG_ARGS="$WORK/$1.log-args"
    export STUB_TIMEOUT_ARGS="$WORK/$1.timeout-args"
    GRADLE_START_FILE="$WORK/$1.gradle-start"
}
# run_gate <path>: sets GATE_EXIT and GATE_OUT.
run_gate() {
    GATE_OUT="$WORK/out.txt"
    (cd "$REPO" && PATH="$1" JAVA_HOME="$FAKE_JDK" RTLUME_GATE_SELFTEST=1 bash dev/gate.sh) > "$GATE_OUT" 2>&1
    GATE_EXIT=$?
}
count_logs() { ls -1 "$GF"/*-syspolicyd.log 2>/dev/null | wc -l | tr -d ' '; }
NORMAL_PATH="$STUBS:$PATH"

# 1: gradle exit 7 -> gate exit 7
new_repo c1 7; run_gate "$NORMAL_PATH"
check "1 gradle exit 7 -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"

check "1b self-tests skipped message printed" "$(grep -q '^gate: self-tests skipped (RTLUME_GATE_SELFTEST=1)$' "$GATE_OUT"; echo $?)" "$(head -3 "$GATE_OUT")"

# 2: saved non-empty, filtered file (Darwin) / no file (elsewhere)
new_repo c2 7; run_gate "$NORMAL_PATH"
if [ "$DARWIN" = 1 ]; then
    f="$(ls -1 "$GF"/*-syspolicyd.log 2>/dev/null | head -1)"
    check "2a Darwin: non-empty log file saved" "$([ -n "$f" ] && [ -s "$f" ]; echo $?)" "no non-empty file in $GF"
    check "2b only Gatekeeper lines kept" "$([ -n "$f" ] && grep -q 'GK scan' "$f" && ! grep -q 'noise' "$f"; echo $?)" "content: $(cat "$f" 2>/dev/null)"
    check "2c log show uses --start, not --last" "$(grep -q -- '--start' "$STUB_LOG_ARGS" && ! grep -q -- '--last' "$STUB_LOG_ARGS"; echo $?)" "args: $(cat "$STUB_LOG_ARGS" 2>/dev/null)"
    start_arg="$(sed -n 's/^show --start \([0-9-]* [0-9:]*\) --style.*/\1/p' "$STUB_LOG_ARGS")"
    gradle_start="$(cat "$GRADLE_START_FILE" 2>/dev/null)"
    check "2c2 --start is YYYY-MM-DD HH:MM:SS" "$(printf '%s\n' "$start_arg" | grep -qE '^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}$'; echo $?)" "start: '$start_arg' args: $(cat "$STUB_LOG_ARGS" 2>/dev/null)"
    check "2c3 --start is not later than gradle's start" "$([ -n "$gradle_start" ] && ! [[ "$start_arg" > "$gradle_start" ]]; echo $?)" "start '$start_arg' gradle '$gradle_start'"
    check "2d saved message printed" "$(grep -q 'syspolicyd log saved' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
    check "2e no .err file left" "$(! ls "$GF"/*.err >/dev/null 2>&1; echo $?)" "$(ls "$GF")"
else
    check "2 non-Darwin: no log file" "$([ "$(count_logs)" = 0 ]; echo $?)" "found files in $GF"
fi

# 3: stub log exits 1 -> gate still exit 7
new_repo c3 7; STUB_LOG_EXIT=1 run_gate "$NORMAL_PATH"
check "3 log exit 1 -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"

# 4: no timeout/gtimeout on PATH -> gate exit 7, still saves a file (Darwin)
new_repo c4 7; run_gate "$STUBS:$SYSBIN"
check "4a no timeout on PATH -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
if [ "$DARWIN" = 1 ]; then
    f="$(ls -1 "$GF"/*-syspolicyd.log 2>/dev/null | head -1)"
    check "4b no timeout: non-empty log file still saved" "$([ -n "$f" ] && [ -s "$f" ]; echo $?)" "no non-empty file in $GF"
    check "4c no timeout: warning printed" "$(grep -q 'timeout/gtimeout not found' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
fi

# 5: 12 old files -> 10 remain, the new one among them (Darwin); untouched elsewhere
new_repo c5 7; mkdir -p "$GF"
for i in 01 02 03 04 05 06 07 08 09 10 11 12; do echo old > "$GF/202001$i-000000-syspolicyd.log"; done
run_gate "$NORMAL_PATH"
if [ "$DARWIN" = 1 ]; then
    newest="$(ls -1 "$GF"/*-syspolicyd.log | sort | tail -1)"
    check "5a 12 old files -> 10 remain" "$([ "$(count_logs)" = 10 ]; echo $?)" "count $(count_logs)"
    check "5b the new file is kept" "$([ "${newest#*202001}" = "$newest" ] && [ -s "$newest" ]; echo $?)" "newest: $newest"
    check "5c oldest ones are the ones removed" "$([ ! -e "$GF/20200101-000000-syspolicyd.log" ] && [ -e "$GF/20200104-000000-syspolicyd.log" ]; echo $?)" "$(ls "$GF")"
else
    check "5 non-Darwin: old files untouched" "$([ "$(count_logs)" = 12 ]; echo $?)" "count $(count_logs)"
fi

# 3b: log show fails (124) with no Gatekeeper lines -> "log show failed", not "no Gatekeeper lines"
new_repo c3b 7; STUB_LOG_EXIT=124 STUB_LOG_LINES="" STUB_LOG_ERR="stub log: not permitted" run_gate "$NORMAL_PATH"
check "3b log exit 124 -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
if [ "$DARWIN" = 1 ]; then
    check "3c log failure reported with its exit code" "$(grep -q 'log show failed (exit 124)' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
    check "3d log show's stderr is shown" "$(grep -q 'stub log: not permitted' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
    check "3e failure is not reported as 'no Gatekeeper lines'" "$(! grep -q 'no Gatekeeper lines' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
    check "3b2 'nothing saved' message printed" "$(grep -q 'gate failed: nothing saved' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
    check "3f no file left" "$([ "$(count_logs)" = 0 ] && ! ls "$GF"/*.err >/dev/null 2>&1; echo $?)" "$(ls "$GF")"
fi

# 2f: a NUL byte in a GK line -> grep -a keeps the text, no "Binary file" marker (Darwin)
new_repo c2f 7; STUB_LOG_BINARY=1 run_gate "$NORMAL_PATH"
if [ "$DARWIN" = 1 ]; then
    f="$(ls -1 "$GF"/*-syspolicyd.log 2>/dev/null | head -1)"
    check "2f binary GK line: text saved, no 'Binary file'" "$([ -n "$f" ] && grep -qa 'GK scan' "$f" && ! grep -qa 'Binary file' "$f"; echo $?)" "content: $(cat -v "$f" 2>/dev/null)"
fi

# 3g: mkdir fails (logs is a file) -> gate still exit 7, skip message (Darwin)
new_repo c3g 7; echo x > "$REPO/logs"; run_gate "$NORMAL_PATH"
check "3g mkdir failure -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
[ "$DARWIN" = 1 ] && check "3h mkdir failure: skip message printed" "$(grep -q 'skipping the syspolicyd log save' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"

# 3i: a timeout on PATH is really used: 120 then log show (Darwin)
new_repo c3i 7; run_gate "$TSTUB:$NORMAL_PATH"
if [ "$DARWIN" = 1 ]; then
    check "3i timeout stub called with 120 log show" "$(grep -q '^120 log show ' "$STUB_TIMEOUT_ARGS" 2>/dev/null; echo $?)" "args: $(cat "$STUB_TIMEOUT_ARGS" 2>/dev/null)"
    check "3j log still saved through timeout" "$([ "$(count_logs)" = 1 ]; echo $?)" "count $(count_logs)"
fi

# 6: gradle exit 0 -> gate exit 0, no file
new_repo c6 0; run_gate "$NORMAL_PATH"
check "6a gradle exit 0 -> gate exit 0" "$([ "$GATE_EXIT" = 0 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "6b no file on success" "$([ "$(count_logs)" = 0 ]; echo $?)" "found files in $GF"

# 7: log has no Gatekeeper lines -> no empty file left, gate still exit 7 (Darwin)
new_repo c7 7; STUB_LOG_LINES="only noise
" run_gate "$NORMAL_PATH"
check "7a no Gatekeeper lines -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "7b no empty file left" "$([ "$(count_logs)" = 0 ]; echo $?)" "found files in $GF"
[ "$DARWIN" = 1 ] && check "7c 'nothing saved' message printed" "$(grep -q 'nothing saved' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
[ "$DARWIN" = 1 ] && check "7d no .err file left" "$(! ls "$GF"/*.err >/dev/null 2>&1; echo $?)" "$(ls "$GF")"

# 8: make / c++ / bender / fusesoc / yosys / dot / cocotb-config missing from PATH -> gate fails with the matching message (PLAN.md M16 D10, M20, M22, M23)
for t in make c++ bender fusesoc yosys dot cocotb-config; do
    new_repo "c8-$t" 0
    mkdir -p "$WORK/stubs-no-$t"
    for f in "$STUBS"/*; do [ "$(basename "$f")" = "$t" ] || ln -s "$f" "$WORK/stubs-no-$t/$(basename "$f")"; done
    run_gate "$WORK/stubs-no-$t:$SYSBIN"
    check "8 no $t -> gate exit 1" "$([ "$GATE_EXIT" = 1 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
    check "8 no $t -> message names $t" "$(grep -q "^error: $t not found on PATH" "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
done

# 9: a plain-list Notification collector fails the guard -> gate exit 1 before gradle runs
new_repo c9 0
printf 'package x\n\nclass X {\n    val n = mutableListOf<Notification>()\n}\n' > "$REPO/plugin/src/test/kotlin/X.kt"
run_gate "$NORMAL_PATH"
check "9a guard hit -> gate exit 1" "$([ "$GATE_EXIT" = 1 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "9b output names X.kt:" "$(grep -q 'X\.kt:' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
check "9c gradle was not called" "$([ ! -e "$GRADLE_START_FILE" ]; echo $?)" "gradle stub ran: $(cat "$GRADLE_START_FILE" 2>/dev/null)"

# 10: a core file referencing org.cef fails the JCEF isolation guard -> gate exit 1 before gradle runs
new_repo c10 0
printf 'package x\n\nimport org.cef.CefApp\n' > "$REPO/plugin/src/main/kotlin/X.kt"
run_gate "$NORMAL_PATH"
check "10a isolation hit -> gate exit 1" "$([ "$GATE_EXIT" = 1 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "10b output names X.kt:" "$(grep -q 'X\.kt:' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
check "10c gradle was not called" "$([ ! -e "$GRADLE_START_FILE" ]; echo $?)" "gradle stub ran: $(cat "$GRADLE_START_FILE" 2>/dev/null)"

# 11: a test extending a platform fixture directly fails the fixture base guard -> gate exit 1 before gradle runs
new_repo c11 0
printf 'package x\n\nclass X : BasePlatformTestCase()\n' > "$REPO/plugin/src/test/kotlin/X.kt"
run_gate "$NORMAL_PATH"
check "11a fixture base hit -> gate exit 1" "$([ "$GATE_EXIT" = 1 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "11b output names X.kt:" "$(grep -q 'X\.kt:' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"
check "11c gradle was not called" "$([ ! -e "$GRADLE_START_FILE" ]; echo $?)" "gradle stub ran: $(cat "$GRADLE_START_FILE" 2>/dev/null)"

# 12: gradle 0 + zip check non-zero -> gate non-zero (the check ran, with the sandbox flag), no syspolicyd evidence
new_repo c12 0; ZIPCHECK_EXIT=5 run_gate "$NORMAL_PATH"
check "12a gradle 0 + zip check 5 -> gate exit 5" "$([ "$GATE_EXIT" = 5 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "12b zip check ran with --require-test-sandbox" "$(grep -q -- '--require-test-sandbox' "$ZIPCHECK_MARKER" 2>/dev/null; echo $?)" "marker: $(cat "$ZIPCHECK_MARKER" 2>/dev/null)"
check "12c zip check failure leaves no syspolicyd log" "$([ "$(count_logs)" = 0 ] && ! grep -q 'syspolicyd' "$GATE_OUT"; echo $?)" "$(tail -3 "$GATE_OUT")"

# 13: gradle non-zero -> the zip check is not executed, gate exit is gradle's even if the check would fail
new_repo c13 7; ZIPCHECK_EXIT=5 run_gate "$NORMAL_PATH"
check "13a gradle 7 -> gate exit 7" "$([ "$GATE_EXIT" = 7 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "13b zip check not executed after a gradle failure" "$([ ! -e "$ZIPCHECK_MARKER" ]; echo $?)" "marker: $(cat "$ZIPCHECK_MARKER" 2>/dev/null)"

# 14: gradle 0 + zip check 0 -> the check ran and the gate is green
new_repo c14 0; run_gate "$NORMAL_PATH"
check "14a gradle 0 + zip check 0 -> gate exit 0" "$([ "$GATE_EXIT" = 0 ]; echo $?)" "got $GATE_EXIT: $(tail -3 "$GATE_OUT")"
check "14b zip check was executed" "$([ -e "$ZIPCHECK_MARKER" ]; echo $?)" "no marker"

echo "gate.test: $PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
