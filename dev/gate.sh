#!/usr/bin/env bash
# RTLume gates (PLAN.md §5). Run from repo root or anywhere; paths are
# resolved relative to this script.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

if [ "$(uname -s)" = "Darwin" ]; then
    # Always JDK 21 (PLAN.md M0: Temurin 21), even if the caller exported another JAVA_HOME.
    # -F: fail instead of silently falling back to another JDK. Assignment and export
    # are separate so a failing command substitution is not masked by `export`.
    if ! JAVA_HOME="$(/usr/libexec/java_home -v 21 -F)"; then
        echo "error: JDK 21 not found. Install Eclipse Temurin 21 (see PLAN.md M0)." >&2
        exit 1
    fi
    export JAVA_HOME
else
    # Linux (CI): no java_home helper, so the caller must export JAVA_HOME
    # pointing at JDK 21 (actions/setup-java does). Check it instead of trusting it.
    if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
        echo "error: JAVA_HOME is not set to a JDK. Point it at JDK 21." >&2
        exit 1
    fi
    if [ ! -f "$JAVA_HOME/release" ]; then
        echo "error: $JAVA_HOME/release not found; can't tell which JDK JAVA_HOME is." >&2
        exit 1
    fi
    if ! grep -q '^JAVA_VERSION="21' "$JAVA_HOME/release"; then
        echo "error: JAVA_HOME ($JAVA_HOME) is not JDK 21." >&2
        exit 1
    fi
fi

# The real-server integration tests need slang-server; fail up front with a
# clear message instead of deep inside a test run.
if ! command -v slang-server >/dev/null 2>&1; then
    echo "error: slang-server not found on PATH (dev/fetch-slang-server.sh downloads it)." >&2
    exit 1
fi

# The real-verible formatting tests need verible-verilog-format (PLAN.md §4 M3b spec 4).
if ! command -v verible-verilog-format >/dev/null 2>&1; then
    echo "error: verible-verilog-format not found on PATH (dev/fetch-verible.sh downloads it)." >&2
    exit 1
fi

# The real-verible lint tests need verible-verilog-lint (PLAN.md §4 M3c spec 3),
# same tarball as verible-verilog-format above (dev/fetch-verible.sh extracts both).
if ! command -v verible-verilog-lint >/dev/null 2>&1; then
    echo "error: verible-verilog-lint not found on PATH (dev/fetch-verible.sh downloads it)." >&2
    exit 1
fi

# The real-iverilog filelist test needs iverilog (PLAN.md §4 M5a spec 4).
if ! command -v iverilog >/dev/null 2>&1; then
    echo "error: iverilog not found on PATH (brew install icarus-verilog / apt-get install iverilog)." >&2
    exit 1
fi

# The real iverilog/vvp Run Configuration tests need vvp too (PLAN.md §4 M5b
# spec 6); it ships in the same icarus-verilog package as iverilog.
if ! command -v vvp >/dev/null 2>&1; then
    echo "error: vvp not found on PATH (brew install icarus-verilog / apt-get install iverilog)." >&2
    exit 1
fi

# The real-verilator lint tests need verilator (PLAN.md M11 D8).
if ! command -v verilator >/dev/null 2>&1; then
    echo "error: verilator not found on PATH (brew install verilator / apt-get install verilator)." >&2
    exit 1
fi

# The real verilator run configuration tests need make and a C++ compiler: verilator --binary
# runs make and c++ (PLAN.md M16 D10); without make it exits 127, without c++ the build fails.
if ! command -v make >/dev/null 2>&1; then
    echo "error: make not found on PATH (macOS: xcode-select --install / Linux: apt-get install build-essential)." >&2
    exit 1
fi
if ! command -v c++ >/dev/null 2>&1; then
    echo "error: c++ not found on PATH (macOS: xcode-select --install / Linux: apt-get install build-essential)." >&2
    exit 1
fi

# The real yosys run configuration tests need yosys (PLAN.md M20).
if ! command -v yosys >/dev/null 2>&1; then
    echo "error: yosys not found on PATH (brew install yosys / apt-get install yosys)." >&2
    exit 1
fi

# The real schematic runner tests need dot from Graphviz (PLAN.md M23).
if ! command -v dot >/dev/null 2>&1; then
    echo "error: dot not found on PATH (brew install graphviz / apt-get install graphviz)." >&2
    exit 1
fi

# The real bender generate tests need bender (PLAN.md M18).
if ! command -v bender >/dev/null 2>&1; then
    echo "error: bender not found on PATH (dev/fetch-bender.sh downloads it)." >&2
    exit 1
fi

# The real fusesoc generate tests need fusesoc (PLAN.md M18); pip install -c dev/fusesoc-constraints.txt fusesoc==2.4.7.
if ! command -v fusesoc >/dev/null 2>&1; then
    echo "error: fusesoc not found on PATH (pip install -c dev/fusesoc-constraints.txt fusesoc==2.4.7)." >&2
    exit 1
fi

# The real cocotb run configuration tests need cocotb 2.x (PLAN.md M22); the test itself checks the version.
if ! command -v cocotb-config >/dev/null 2>&1; then
    echo "error: cocotb-config not found on PATH (uv tool install --python 3.12 cocotb==2.1.0, or pip install -c dev/cocotb-constraints.txt cocotb==2.1.0)." >&2
    exit 1
fi

# The stdio fake-LSP-server tests need python3 (PLAN.md M12-3).
if ! command -v python3 >/dev/null 2>&1; then
    echo "error: python3 not found on PATH (the stdio fake LSP server tests need it)." >&2
    exit 1
fi

cd "$REPO_ROOT"

# M26 problem A: tests must not collect notifications in a plain list. Static and fast, so it
# runs always (also under RTLUME_GATE_SELFTEST), before gradle.
echo "== check-notification-lists =="
bash dev/check-notification-lists.sh

# M32 D: core code must not reference JCEF/CEF or the optional jcef package (static, fast, runs always).
echo "== check-jcef-isolation =="
bash dev/check-jcef-isolation.sh

# M32 F6: tests must extend the Rtlume base classes, not a platform fixture directly (static, fast, runs always).
echo "== check-test-fixture-base =="
bash dev/check-test-fixture-base.sh

# Self-tests. dev/gate.test.sh runs a copy of this script, which would run them again:
# RTLUME_GATE_SELFTEST=1 (set by gate.test.sh) skips them there, so no recursion and
# no slow re-run of the other self-tests (PLAN.md M9).
if [ "${RTLUME_GATE_SELFTEST:-0}" != "1" ]; then
    # M7g-4: self-test of the linux tarball checker (fake tarballs, no downloads, a few seconds).
    echo "== check-linux-tarball self-test =="
    bash dev/check-linux-tarball.test.sh
    # M34: self-test of the plugin zip checker (fake zips and repo root, a few seconds).
    echo "== check-plugin-zip self-test =="
    bash dev/check-plugin-zip.test.sh
    echo "== build-ide self-test =="
    bash dev/build-ide.test.sh
    echo "== check-real-server-tests self-test =="
    bash dev/check-real-server-tests.test.sh
    echo "== check-notification-lists self-test =="
    bash dev/check-notification-lists.test.sh
    echo "== check-jcef-isolation self-test =="
    bash dev/check-jcef-isolation.test.sh
    echo "== check-test-fixture-base self-test =="
    bash dev/check-test-fixture-base.test.sh
    echo "== gate self-test =="
    bash dev/gate.test.sh
else
    echo "gate: self-tests skipped (RTLUME_GATE_SELFTEST=1)"
fi

echo "== JAVA_HOME=$JAVA_HOME =="

# M9: a flaky real-verible test is usually macOS Gatekeeper (syspolicyd) queueing a
# first exec (PLAN.md M9). Those log lines are kept locally for under a day, so on a
# Darwin failure save the Gatekeeper lines since the gate started (not a fixed window,
# which would miss the start of a long run), then exit with gradle's own exit code.
# This is evidence gathering only: nothing in this block may change that exit code (the zip check's
# own status is only used when gradle succeeded, see the end of the script).
gate_started="$(date '+%Y-%m-%d %H:%M:%S')"
gradle_status=0
./gradlew check verifyPlugin buildPlugin --stacktrace || gradle_status=$?
# M34: the zip must carry the Surfer web build (and the test sandbox must not). Own variable: a
# failing zip check is not a Gatekeeper symptom, so it must not trigger the syspolicyd evidence below.
zip_status=0
if [ "$gradle_status" -eq 0 ]; then
    bash dev/check-plugin-zip.sh --require-test-sandbox || zip_status=$?
fi
if [ "$gradle_status" -ne 0 ] && [ "$(uname -s)" = "Darwin" ]; then
    gate_failures_dir="$REPO_ROOT/logs/gate-failures"
    # `if !` so a failing mkdir (e.g. `logs` is a file) skips the saving instead of
    # ending the gate early under set -e with the wrong exit code.
    if ! mkdir -p "$gate_failures_dir"; then
        echo "gate failed: cannot create $gate_failures_dir, skipping the syspolicyd log save" >&2
    else
    syspolicyd_log="$gate_failures_dir/$(date +%Y%m%d-%H%M%S)-syspolicyd.log"
    syspolicyd_err="$syspolicyd_log.err"
    # Missing timeout/gtimeout only warns; the log is still worth trying to get.
    timeout_bin="$(command -v timeout || command -v gtimeout || true)"
    if [ -z "$timeout_bin" ]; then
        echo "warning: timeout/gtimeout not found (brew install coreutils); running log show without a time limit" >&2
    fi
    gate_log_show() {
        if [ -n "$timeout_bin" ]; then
            "$timeout_bin" 120 log show --start "$gate_started" --style compact --predicate 'process == "syspolicyd"'
        else
            log show --start "$gate_started" --style compact --predicate 'process == "syspolicyd"'
        fi
    }
    # ~94% of the output is noise (measured: 4,736 of 84,100 lines matched over 30 minutes):
    # keep Gatekeeper lines only. -a: BSD grep prints just "Binary file matches" otherwise.
    # log show's stderr goes to its own file (not through grep) and its exit status is taken
    # from PIPESTATUS, so a failed log show is not reported as "no Gatekeeper lines".
    # errexit is off around the pipeline: neither log show nor grep may end the gate early.
    set +e
    gate_log_show 2>"$syspolicyd_err" | grep -aE 'GK |GatekeeperPolicyScanError' >"$syspolicyd_log"
    log_show_status="${PIPESTATUS[0]}"
    set -e
    if [ "$log_show_status" -ne 0 ]; then
        echo "gate failed: log show failed (exit $log_show_status): $(head -c 300 "$syspolicyd_err" 2>/dev/null | tr '\n' ' ')" >&2
    fi
    rm -f "$syspolicyd_err"
    if [ -s "$syspolicyd_log" ]; then
        echo "gate failed: syspolicyd log saved to $syspolicyd_log (this log is kept locally for less than a day)" >&2
    else
        rm -f "$syspolicyd_log"
        if [ "$log_show_status" -eq 0 ]; then
            echo "gate failed: no Gatekeeper lines found in the syspolicyd log, nothing saved" >&2
        else
            echo "gate failed: nothing saved" >&2
        fi
    fi
    # Keep the 10 newest (names start with a timestamp, so name order is age order).
    # `|| true`: no old files at all must not trip set -e.
    old_logs="$(ls -1 "$gate_failures_dir"/*-syspolicyd.log 2>/dev/null | sort -r | tail -n +11 || true)"
    while IFS= read -r old_log; do
        if [ -n "$old_log" ]; then rm -f "$old_log"; fi
    done <<<"$old_logs"
    fi
fi
# gradle's own exit code first, otherwise the zip check's.
if [ "$gradle_status" -ne 0 ]; then exit "$gradle_status"; fi
exit "$zip_status"
