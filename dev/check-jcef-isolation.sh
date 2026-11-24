#!/usr/bin/env bash
# Guards the optional JCEF module boundary (M32 D). Under plugin/src/main/kotlin, *.kt files
# outside .../run/waveform/embedded/jcef/ must not:
#   - A: mention com.intellij.ui.jcef.* or org.cef.* (an IDE without JCEF would fail to load them)
#   - B: mention dev.rtlume.run.waveform.embedded.jcef (core referencing the optional module
#        throws NoClassDefFoundError in an IDE without JCEF)
# Lines whose first non-blank character is `*` or `//` (KDoc, comments) are ignored.
#
# Usage: dev/check-jcef-isolation.sh
set -eu

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# RTLUME_JCEF_SCAN_DIR overrides the scanned directory (used by the self-test).
SCAN_DIR="${RTLUME_JCEF_SCAN_DIR:-$REPO_ROOT/plugin/src/main/kotlin}"

PATTERN='com\.intellij\.ui\.jcef\.|org\.cef\.|dev\.rtlume\.run\.waveform\.embedded\.jcef'

if [ ! -d "$SCAN_DIR" ]; then
    echo "error: scan directory $SCAN_DIR does not exist" >&2
    exit 1
fi

# grep exits 1 on no match; that is the good case, so only 2+ is an error.
rc=0
hits="$(grep -rnE --include='*.kt' "$PATTERN" "$SCAN_DIR")" || rc=$?
if [ "$rc" -gt 1 ]; then
    echo "error: grep failed (exit $rc) scanning $SCAN_DIR" >&2
    exit 1
fi

# Drop the jcef package and comment lines. Hit format: path:line:text.
bad=""
if [ -n "$hits" ]; then
    bad="$(printf '%s\n' "$hits" | awk '
        {
            p = index($0, ":"); path = substr($0, 1, p - 1)
            if (index(path, "/run/waveform/embedded/jcef/") > 0) next
            rest = substr($0, p + 1)
            q = index(rest, ":"); text = substr(rest, q + 1)
            if (text ~ /^[ \t]*(\*|\/\/)/) next
            print
        }')"
fi
if [ -n "$bad" ]; then
    echo "$bad"
    echo "error: JCEF/CEF types and the jcef package may only be referenced from .../run/waveform/embedded/jcef/ (M32 D, optional module)" >&2
    exit 1
fi
echo "OK: no JCEF references outside the jcef package in $SCAN_DIR"
