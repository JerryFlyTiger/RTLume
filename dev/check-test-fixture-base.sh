#!/usr/bin/env bash
# Guards the test fixture base classes (M32 F6). Under plugin/src/test/kotlin, *.kt files must not
# call a platform fixture constructor (BasePlatformTestCase(), CodeInsightFixtureTestCase<...>(), ...)
# directly. Tests extend RtlumePlatformTestCase or RtlumeHeavyLspTestCase instead: they carry the
# ultimate-confusion workaround and the error-processor token handling (PLAN M32 K7/D2). A direct
# subclass of a light fixture only goes green or red depending on suite order.
# Only the class declaration line of each of the two base files may name a platform constructor.
# The whole line must have the declaration shape: optional modifiers (abstract|open|internal|public),
# `class RtlumePlatformTestCase : [pkg.…]BasePlatformTestCase()` (Heavy: `class RtlumeHeavyLspTestCase :
# [pkg.…]CodeInsightFixtureTestCase<...>()`), then only blanks and an optional `{`. A longer class name,
# another supertype or anything after the `{` makes it an ordinary violation. Each declaration must be
# found (positive control: a stale pattern or allowlist must not pass silently).
# A CRLF base file is accepted (`\r` is allowed before the line end).
# Violations are printed first, then the stale messages; both can appear in one run.
# Lines whose first non-blank character is `*` or `//` (KDoc, comments) are ignored.
# Also flagged: a `typealias` line naming a platform class, and an `import ... as` of one
# (single-line forms only, see below).
#
# Known limits (recorded, not fixed):
# - Generics spread over several lines (`Name<\n...>()`) and secondary constructors
#   (`class A : X {` plus `constructor() : super()`) are not caught.
# - Only *.kt under plugin/src/test/kotlin is scanned. Java files, plugin/src/test/java and
#   ../product/src (also test sources in Gradle) are not; none holds test classes today.
# - False positives: a trailing comment, a string, or prose in a block comment that mentions a
#   platform constructor is flagged. That covers the opening line of a multi-line block comment
#   (`/** Uses BasePlatformTestCase(). ...`) and continuation lines without a leading `*`; only
#   lines starting with `*` or `//` are skipped. Fix by rewording.
# - More false positives: a function-type alias (`typealias Act = (BasePlatformTestCase) -> Unit`),
#   an `import a.b.UsefulTestCase.assertEquals as ae` (renamed member of a listed name), and an
#   import line with a trailing comment naming a listed class.
# - Misses: a typealias with an annotation prefix (`@Suppress("x") typealias B = ...`), a typealias
#   whose right side is on the next line, and a space before generics (`Name <X> ()`).
# - A line starting with `*/ class A : BasePlatformTestCase()` counts as a comment and is missed.
# - A trailing `// comment` on a base-file declaration line, or the supertype on the next line, makes
#   that declaration an ordinary violation (loud failure, plus the stale message). A `{` on the next
#   line (Allman style) is accepted.
# - A path containing `:` shifts the awk field split; the positive control then fails loudly.
#
# Usage: dev/check-test-fixture-base.sh
set -eu

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# RTLUME_FIXTURE_SCAN_DIR overrides the scanned directory (used by the self-test).
SCAN_DIR="${RTLUME_FIXTURE_SCAN_DIR:-$REPO_ROOT/plugin/src/test/kotlin}"

NAMES='LightPlatform4TestCase|FileEditorManagerTestCase|InspectionFixtureTestCase|CompletionAutoPopupTestCase|InlayHintsProviderTestCase|DeclarativeInlayHintsProviderTestCase|CodeVisionTestCase|BasePlatformTestCase|LightPlatformTestCase|HeavyPlatformTestCase|PlatformTestCase|LightPlatformCodeInsightTestCase|LightPlatformCodeInsightFixtureTestCase|LightPlatformCodeInsightFixture4TestCase|CodeInsightFixtureTestCase|LightJavaCodeInsightFixtureTestCase|JavaCodeInsightFixtureTestCase|CodeInsightTestCase|LightIdeaTestCase|UsefulTestCase|ParsingTestCase'
# A constructor call: the name (not a suffix of a longer one), optional generics, optional blanks, `(`.
# Plus a typealias of a name, and an import of a name renamed with `as`.
PATTERN="\\b($NAMES)(<.*>)?[[:space:]]*\\(|^[[:space:]]*([A-Za-z]+[[:space:]]+)*typealias[[:space:]].*\\b($NAMES)\\b|^[[:space:]]*import[[:space:]].*\\b($NAMES)\\b.*[[:space:]]as[[:space:]]"

ALLOW1="/dev/rtlume/RtlumePlatformTestCase.kt"
ALLOW2="/dev/rtlume/lsp/RtlumeHeavyLspTestCase.kt"

# Whole-line declaration shapes of the two base classes (see header).
MODS='^[ \t]*((abstract|open|internal|public)[ \t]+)*class[ \t]+'
DECL1="${MODS}RtlumePlatformTestCase[ \\t]*:[ \\t]*([A-Za-z0-9_]+\\.)*BasePlatformTestCase\\(\\)[ \\t]*\\{?[ \\t\\r]*\$"
DECL2="${MODS}RtlumeHeavyLspTestCase[ \\t]*:[ \\t]*([A-Za-z0-9_]+\\.)*CodeInsightFixtureTestCase<[^()]*>\\(\\)[ \\t]*\\{?[ \\t\\r]*\$"

if [ ! -d "$SCAN_DIR" ]; then
    echo "error: scan directory $SCAN_DIR does not exist" >&2
    exit 1
fi

# grep exits 1 on no match; the positive control below handles that, so only 2+ is an error.
rc=0
hits="$(grep -rnE --include='*.kt' "$PATTERN" "$SCAN_DIR")" || rc=$?
if [ "$rc" -gt 1 ]; then
    echo "error: grep failed (exit $rc) scanning $SCAN_DIR" >&2
    exit 1
fi

# Drop comment lines. Hit format: path:line:text. Prints "A <path>" for allowlist hits, else the hit.
# The shapes go through the environment: awk -v would process their backslash escapes.
export DECL1 DECL2
classified="$(printf '%s\n' "$hits" | awk -v a1="$ALLOW1" -v a2="$ALLOW2" '
    NF == 0 { next }
    BEGIN { D1 = ENVIRON["DECL1"]; D2 = ENVIRON["DECL2"] }
    {
        p = index($0, ":"); path = substr($0, 1, p - 1)
        rest = substr($0, p + 1)
        q = index(rest, ":"); text = substr(rest, q + 1)
        if (text ~ /^[ \t]*(\*|\/\/)/) next
        if (length(path) >= length(a1) && substr(path, length(path) - length(a1) + 1) == a1 \
            && text ~ D1) { print "A1"; next }
        if (length(path) >= length(a2) && substr(path, length(path) - length(a2) + 1) == a2 \
            && text ~ D2) { print "A2"; next }
        print
    }')"

status=0
bad="$(printf '%s\n' "$classified" | grep -vxE 'A1|A2' || true)"
if [ -n "$bad" ]; then
    echo "$bad"
    echo "error: tests must extend RtlumePlatformTestCase or RtlumeHeavyLspTestCase, not a platform fixture directly (ultimate-confusion workaround and error-processor token, see PLAN M32 K7/D2)" >&2
    status=1
fi
if ! printf '%s\n' "$classified" | grep -qx 'A1'; then
    echo "error: guard sees no base class, pattern or allowlist is stale (expected the declaration of RtlumePlatformTestCase extending BasePlatformTestCase in ...$ALLOW1 under $SCAN_DIR)" >&2
    status=1
fi
if ! printf '%s\n' "$classified" | grep -qx 'A2'; then
    echo "error: guard sees no base class, pattern or allowlist is stale (expected the declaration of RtlumeHeavyLspTestCase extending CodeInsightFixtureTestCase in ...$ALLOW2 under $SCAN_DIR)" >&2
    status=1
fi
if [ "$status" -ne 0 ]; then exit 1; fi
echo "OK: no direct platform fixture subclasses in $SCAN_DIR"
