#!/usr/bin/env bash
# RTLume gates (PLAN.md §5). Run from repo root or anywhere; paths are
# resolved relative to this script.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

# Always JDK 21 (PLAN.md M0: Temurin 21), even if the caller exported another JAVA_HOME.
# -F: fail instead of silently falling back to another JDK. Assignment and export
# are separate so a failing command substitution is not masked by `export`.
if ! JAVA_HOME="$(/usr/libexec/java_home -v 21 -F)"; then
    echo "error: JDK 21 not found. Install Eclipse Temurin 21 (see PLAN.md M0)." >&2
    exit 1
fi
export JAVA_HOME

cd "$REPO_ROOT"

echo "== JAVA_HOME=$JAVA_HOME =="

./gradlew check verifyPlugin buildPlugin --stacktrace
