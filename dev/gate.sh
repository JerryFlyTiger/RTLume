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

cd "$REPO_ROOT"

# M7g-4: self-test of the linux tarball checker (fake tarballs, no downloads, a few seconds).
echo "== check-linux-tarball self-test =="
bash dev/check-linux-tarball.test.sh
echo "== build-ide self-test =="
bash dev/build-ide.test.sh

echo "== JAVA_HOME=$JAVA_HOME =="

./gradlew check verifyPlugin buildPlugin --stacktrace
