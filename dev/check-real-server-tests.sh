#!/usr/bin/env bash
# Guards the gate's meaning: a green build must mean the real-slang-server
# tests actually ran. If they are ever skipped, filtered out or renamed away,
# `./gradlew check` alone would still pass with nothing to show for it.
#
# Usage: dev/check-real-server-tests.sh   (after the gate has run the tests)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# RTLUME_TEST_RESULTS_DIR overrides the results directory (used by the self-test).
RESULTS_DIR="${RTLUME_TEST_RESULTS_DIR:-$REPO_ROOT/plugin/build/test-results/test}"

# Test classes that drive a real slang-server, verible, bender or fusesoc process (PLAN.md §5).
CLASSES=(
    dev.rtlume.lsp.RtlumeLspIntegrationTest
    dev.rtlume.lsp.RtlumeRealServerFeatureTest
    dev.rtlume.lsp.RtlumeRealServerDocumentHighlightTest
    dev.rtlume.lsp.RtlumeRealServerNavigationTest
    dev.rtlume.lsp.RtlumeRealServerInlayHintTest
    dev.rtlume.lsp.RtlumeRealServerCodeLensTest
    dev.rtlume.lsp.RtlumeRealServerPositionEncodingTest
    dev.rtlume.project.RtlumeRealServerCompilationSourceTest
    dev.rtlume.project.RtlumeRealServerTopFileBugTest
    dev.rtlume.hierarchy.RtlumeRealServerHierarchyContractTest
    dev.rtlume.trace.RtlumeRealServerSignalTraceTest
    dev.rtlume.format.RtlumeRealVeribleFormatTest
    dev.rtlume.lint.RtlumeRealVeribleLintTest
    dev.rtlume.lint.RtlumeRealVerilatorLintTest
    dev.rtlume.run.filelist.RealIverilogFilelistTest
    dev.rtlume.run.iverilog.RealIverilogRunConfigurationTest
    dev.rtlume.run.iverilog.RealIverilogRunLineMarkerTest
    dev.rtlume.run.verilator.RealVerilatorRunConfigurationTest
    dev.rtlume.run.yosys.RealYosysRunConfigurationTest
    dev.rtlume.schematic.RealSchematicRunnerTest
    dev.rtlume.run.cocotb.RealCocotbRunConfigurationTest
    dev.rtlume.lang.RealIverilogLiveTemplateTest
    dev.rtlume.lang.RealIverilogFileTemplateTest
    dev.rtlume.project.generator.RtlumeRealBenderGenerateTest
    dev.rtlume.project.generator.RtlumeRealFusesocGenerateTest
    dev.rtlume.run.waveform.embedded.RtlumeRealSlangWcpBridgeTest
    dev.rtlume.run.waveform.RtlumeRealSlangWcpSentinelTest
)

# Optional classes: Darkfield is a private repo, so CI cannot get darkfield-lsp
# and these classes are skipped entirely there. A missing report or an all-skipped
# run is only a note; failures or errors still count as errors.
OPTIONAL_CLASSES=(
    dev.rtlume.lsp.RtlumeRealDarkfieldTest
    dev.rtlume.run.waveform.RtlumeRealDarkfieldWcpSentinelTest
)

status=0
for cls in "${CLASSES[@]}" "${OPTIONAL_CLASSES[@]}"; do
    optional=0
    for o in "${OPTIONAL_CLASSES[@]}"; do
        [ "$o" = "$cls" ] && optional=1
    done
    file="$RESULTS_DIR/TEST-$cls.xml"
    if [ ! -f "$file" ]; then
        if [ "$optional" = 1 ]; then
            echo "note: no test results for optional $cls ($file); skipped."
        else
            echo "error: no test results for $cls ($file); it did not run." >&2
            status=1
        fi
        continue
    fi
    # `tests` counts every case in the class, `skipped` the ignored ones.
    # Failures are normally caught by the gate itself (a failing test fails
    # `./gradlew check`), but this script must not report success on a report
    # full of failures if it is ever run on its own.
    if python3 -c '
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
if root.tag != "testsuite" or root.get("tests") is None:
    print(f"{sys.argv[2]}: report root is not a <testsuite> with a tests attribute", file=sys.stderr)
    sys.exit(1)
tests, skipped = int(root.get("tests", 0)), int(root.get("skipped", 0))
failures, errors = int(root.get("failures", 0)), int(root.get("errors", 0))
print(f"{sys.argv[2]}: ran {tests - skipped} of {tests} tests, {failures} failures, {errors} errors")
if failures or errors:
    sys.exit(1)
sys.exit(2 if tests - skipped < 1 else 0)
' "$file" "$cls"; then
        :
    else
        rc=$?
        if [ "$rc" = 2 ] && [ "$optional" = 1 ]; then
            echo "note: optional $cls ran no tests (all skipped); not an error."
        else
            echo "error: $cls ran no tests, had failures, or its XML report is unreadable." >&2
            status=1
        fi
    fi
done

exit $status
