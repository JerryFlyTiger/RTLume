#!/usr/bin/env bash
# Guards the gate's meaning: a green build must mean the real-slang-server
# tests actually ran. If they are ever skipped, filtered out or renamed away,
# `./gradlew check` alone would still pass with nothing to show for it.
#
# Usage: dev/check-real-server-tests.sh   (after the gate has run the tests)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
RESULTS_DIR="$REPO_ROOT/plugin/build/test-results/test"

# Test classes that drive a real slang-server or verible process (PLAN.md §5).
CLASSES=(
    dev.rtlume.lsp.RtlumeLspIntegrationTest
    dev.rtlume.lsp.RtlumeRealServerFeatureTest
    dev.rtlume.lsp.RtlumeRealServerInlayHintTest
    dev.rtlume.lsp.RtlumeRealServerPositionEncodingTest
    dev.rtlume.project.RtlumeRealServerCompilationSourceTest
    dev.rtlume.project.RtlumeRealServerTopFileBugTest
    dev.rtlume.hierarchy.RtlumeRealServerHierarchyContractTest
    dev.rtlume.format.RtlumeRealVeribleFormatTest
    dev.rtlume.lint.RtlumeRealVeribleLintTest
    dev.rtlume.run.filelist.RealIverilogFilelistTest
    dev.rtlume.run.iverilog.RealIverilogRunConfigurationTest
)

status=0
for cls in "${CLASSES[@]}"; do
    file="$RESULTS_DIR/TEST-$cls.xml"
    if [ ! -f "$file" ]; then
        echo "error: no test results for $cls ($file); it did not run." >&2
        status=1
        continue
    fi
    # `tests` counts every case in the class, `skipped` the ignored ones.
    # Failures are normally caught by the gate itself (a failing test fails
    # `./gradlew check`), but this script must not report success on a report
    # full of failures if it is ever run on its own.
    if ! python3 -c '
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
tests, skipped = int(root.get("tests", 0)), int(root.get("skipped", 0))
failures, errors = int(root.get("failures", 0)), int(root.get("errors", 0))
print(f"{sys.argv[2]}: ran {tests - skipped} of {tests} tests, {failures} failures, {errors} errors")
sys.exit(1 if tests - skipped < 1 or failures or errors else 0)
' "$file" "$cls"; then
        echo "error: $cls ran no tests, or had failures." >&2
        status=1
    fi
done

exit $status
