#!/bin/bash
# Self-test for dev/check-test-fixture-base.sh: fake source trees in a temp dir
# (via RTLUME_FIXTURE_SCAN_DIR), one case per rule and per exemption.
# Usage: dev/check-test-fixture-base.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/check-test-fixture-base.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-fixturebase-test.XXXXXX")" || exit 1
cleanup() { chmod -R u+rwx "$WORK" 2>/dev/null; rm -rf "$WORK"; }
trap 'cleanup' EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

fails=0
cases=0
PB=dev/rtlume/RtlumePlatformTestCase.kt
HV=dev/rtlume/lsp/RtlumeHeavyLspTestCase.kt

# mk_tree <name>: a clean fake tree holding the two base files; prints its dir.
mk_tree() {
  local dir="$WORK/$1"
  mkdir -p "$dir/dev/rtlume/lsp"
  printf 'package x\n\nabstract class RtlumePlatformTestCase : BasePlatformTestCase()\n' > "$dir/$PB"
  printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>()\n' > "$dir/$HV"
  echo "$dir"
}

# expect <name> <want-exit> <output-regex-or-empty> <dir>
expect() {
  local name="$1" want="$2" pat="$3" dir="$4" out rc
  cases=$((cases + 1))
  out="$(RTLUME_FIXTURE_SCAN_DIR="$dir" bash "$CHECK" 2>&1)"; rc=$?
  if [ "$rc" != "$want" ]; then
    echo "FAIL  $name: exit $rc, wanted $want: $out"; fails=$((fails + 1)); return
  fi
  if [ -n "$pat" ] && ! printf '%s\n' "$out" | grep -qE "$pat"; then
    echo "FAIL  $name: output lacks /$pat/: $out"; fails=$((fails + 1)); return
  fi
  echo "ok    $name"
}

# run_case <name> <want> <pattern> <content of Other.kt, printf format>
run_case() {
  local dir; dir="$(mk_tree "$1")"
  printf "$4" > "$dir/dev/rtlume/Other.kt"
  expect "$1" "$2" "$3" "$dir"
}

run_case clean 0 '^OK' 'package x\n\nclass A\n'
run_case direct_base 1 'Other\.kt:3:' 'package x\n\nclass A : BasePlatformTestCase()\n'
run_case nested_generic 1 'Other\.kt:3:' 'package x\n\nclass A : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>()\n'
run_case supertype_newline 1 'Other\.kt:4:' 'package x\n\nclass A :\n    BasePlatformTestCase()\n'
run_case object_expr 1 'Other\.kt:3:' 'package x\n\nval o = object : LightPlatformTestCase() {}\n'
run_case rtlume_base 0 '^OK' 'package x\n\nclass A : RtlumePlatformTestCase()\n'
run_case rtlume_heavy 0 '^OK' 'package x\n\nclass A : RtlumeHeavyLspTestCase()\n'
run_case junit_testcase 0 '^OK' 'package x\n\nclass A : TestCase()\n'
run_case line_comment 0 '^OK' 'package x\n\n// class A : BasePlatformTestCase()\n'
run_case kdoc 0 '^OK' 'package x\n\n/**\n * BasePlatformTestCase()\n */\nclass A\n'
run_case useful 1 'Other\.kt:3:' 'package x\n\nclass A : UsefulTestCase()\n'

# The allowlist compares the path tail, not just the file name.
d="$(mk_tree same_name_elsewhere)"
mkdir -p "$d/other"
printf 'package x\n\nclass RtlumePlatformTestCase : BasePlatformTestCase()\n' > "$d/other/RtlumePlatformTestCase.kt"
expect same_name_elsewhere 1 'other/RtlumePlatformTestCase\.kt:3:' "$d"

# Positive control: both base files must hit.
d="$(mk_tree missing_heavy)"; rm "$d/$HV"
expect missing_heavy 1 'guard sees no base class, pattern or allowlist is stale' "$d"
d="$(mk_tree missing_platform)"; rm "$d/$PB"
expect missing_platform 1 'guard sees no base class, pattern or allowlist is stale' "$d"
d="$(mk_tree heavy_no_longer_hits)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : TestCase()\n' > "$d/$HV"
expect heavy_no_longer_hits 1 'guard sees no base class, pattern or allowlist is stale' "$d"
d="$(mk_tree platform_no_longer_hits)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : TestCase()\n' > "$d/$PB"
expect platform_no_longer_hits 1 'guard sees no base class, pattern or allowlist is stale' "$d"

# Spacing, FQN, typealias and import-as variants.
run_case fqn 1 'Other\.kt:3:' 'package x\n\nclass A : com.intellij.testFramework.fixtures.BasePlatformTestCase()\n'
run_case space_before_paren 1 'Other\.kt:3:' 'package x\n\nclass A : BasePlatformTestCase ()\n'
run_case typealias 1 'Other\.kt:3:' 'package x\n\ntypealias B = BasePlatformTestCase\n'
run_case import_as 1 'Other\.kt:3:' 'package x\n\nimport com.intellij.testFramework.fixtures.BasePlatformTestCase as BPT\n'
run_case private_typealias 1 'Other\.kt:3:' 'package x\n\nprivate typealias B = BasePlatformTestCase\n'
run_case typealias_rtlume 0 '^OK' 'package x\n\ntypealias B = RtlumePlatformTestCase\n'
run_case import_as_rtlume 0 '^OK' 'package x\n\nimport dev.rtlume.RtlumePlatformTestCase as RPT\n'
run_case my_prefixed_class 0 '^OK' 'package x\n\nclass A : MyBasePlatformTestCase()\n'
run_case my_prefixed_typealias 0 '^OK' 'package x\n\ntypealias B = MyBasePlatformTestCase\n'
run_case suffixed_typealias 0 '^OK' 'package x\n\ntypealias B = BasePlatformTestCaseHelper\n'
run_case suffixed_import_as 0 '^OK' 'package x\n\nimport x.BasePlatformTestCaseHelper as H\n'
run_case my_prefixed_import_as 0 '^OK' 'package x\n\nimport x.MyBasePlatformTestCase as H\n'
run_case import_member_assert 0 '^OK' 'package x\n\nimport com.intellij.testFramework.UsefulTestCase.assertEquals\n'
run_case import_plain 0 '^OK' 'package x\n\nimport com.intellij.testFramework.fixtures.BasePlatformTestCase\n'
# Pinned trade-off: a trailing comment that mentions a constructor is a false positive.
run_case trailing_comment_known_fp 1 'Other\.kt:3:' 'package x\n\nclass A : RtlumePlatformTestCase() // was BasePlatformTestCase()\n'

# Sentinel names A1/A2 in the path or class name must not hide a violation (-x on the filter).
d="$(mk_tree sentinel_names)"
printf 'package x\n\nclass A1 : BasePlatformTestCase()\n' > "$d/dev/rtlume/A2.kt"
expect sentinel_names 1 'A2\.kt:3:' "$d"

# Only *.kt files are scanned.
d="$(mk_tree non_kt)"
printf 'class A : BasePlatformTestCase()\n' > "$d/dev/rtlume/Other.txt"
expect non_kt 0 '^OK' "$d"

# Every name in NAMES must be caught: one file per name, one hit line each.
# The 15 names below are real classes (checked against test-framework-262.10968.63.jar). Each must
# be a whole token of NAMES, so a typo or a deletion in NAMES turns this red. No count floor: adding
# names or dropping dead ones needs no change here.
REAL_NAMES="LightPlatform4TestCase FileEditorManagerTestCase InspectionFixtureTestCase CompletionAutoPopupTestCase InlayHintsProviderTestCase DeclarativeInlayHintsProviderTestCase CodeVisionTestCase BasePlatformTestCase LightPlatformTestCase HeavyPlatformTestCase LightPlatformCodeInsightTestCase LightPlatformCodeInsightFixture4TestCase CodeInsightFixtureTestCase UsefulTestCase ParsingTestCase"
d="$(mk_tree every_name)"
names_raw="$(grep '^NAMES=' "$CHECK" | sed "s/^NAMES='//; s/'\$//")"
names="$(printf '%s' "$names_raw" | tr '|' ' ')"
missing=""
for nm in $REAL_NAMES; do
  case "|$names_raw|" in *"|$nm|"*) ;; *) missing="$missing $nm" ;; esac
done
n=0
for nm in $names; do
  n=$((n + 1))
  printf 'package x\n\nclass A%s : %s()\n' "$n" "$nm" > "$d/dev/rtlume/N$n.kt"
done
cases=$((cases + 1))
out="$(RTLUME_FIXTURE_SCAN_DIR="$d" bash "$CHECK" 2>&1)"; rc=$?
hitn="$(printf '%s\n' "$out" | grep -c '/N[0-9]*\.kt:3:')"
if [ -n "$missing" ]; then
  echo "FAIL  every_name: real names missing from NAMES:$missing"; fails=$((fails + 1))
elif [ "$rc" != 1 ] || [ "$hitn" != "$n" ]; then
  echo "FAIL  every_name: rc=$rc hits=$hitn names=$n: $out"; fails=$((fails + 1))
else echo "ok    every_name ($n names)"; fi

# Base files: only the declaration line is exempt.
d="$(mk_tree base_extra_class)"
printf 'class Extra : BasePlatformTestCase()\n' >> "$d/$PB"
expect base_extra_class 1 'RtlumePlatformTestCase\.kt:4:' "$d"
d="$(mk_tree heavy_extra_class)"
printf 'class Extra : CodeInsightFixtureTestCase<X>()\n' >> "$d/$HV"
expect heavy_extra_class 1 'RtlumeHeavyLspTestCase\.kt:4:' "$d"
d="$(mk_tree platform_wrong_super)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : UsefulTestCase()\n' > "$d/$PB"
expect platform_wrong_super 1 'guard sees no base class.*RtlumePlatformTestCase' "$d"
d="$(mk_tree same_line_second_violation)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : BasePlatformTestCase() { val o = object : UsefulTestCase() {} }\n' > "$d/$PB"
expect same_line_second_violation 1 'RtlumePlatformTestCase\.kt:3:' "$d"
d="$(mk_tree platform_prefix_class)"
printf 'class RtlumePlatformTestCaseExtra : BasePlatformTestCase()\n' >> "$d/$PB"
expect platform_prefix_class 1 'RtlumePlatformTestCase\.kt:4:' "$d"
d="$(mk_tree heavy_prefix_class)"
printf 'class RtlumeHeavyLspTestCase2 : CodeInsightFixtureTestCase<X>()\n' >> "$d/$HV"
expect heavy_prefix_class 1 'RtlumeHeavyLspTestCase\.kt:4:' "$d"
d="$(mk_tree platform_trailing_comment_disguise)"
printf 'class Extra : BasePlatformTestCase() // class RtlumePlatformTestCase : BasePlatformTestCase()\n' >> "$d/$PB"
expect platform_trailing_comment_disguise 1 'RtlumePlatformTestCase\.kt:4:' "$d"
d="$(mk_tree platform_violation_before_decl)"
printf 'val o = object : UsefulTestCase() {}; abstract class RtlumePlatformTestCase : BasePlatformTestCase()\n' >> "$d/$PB"
expect platform_violation_before_decl 1 'RtlumePlatformTestCase\.kt:4:' "$d"
d="$(mk_tree heavy_light_super)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : LightPlatformCodeInsightFixtureTestCase<X>()\n' > "$d/$HV"
expect heavy_light_super 1 'guard sees no base class.*RtlumeHeavyLspTestCase' "$d"
# Same rejection without relying on the dead name above: pins the DECL2 prefix rule if dead names are pruned.
d="$(mk_tree heavy_listed_then_suffix_super)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : UsefulTestCase(), CodeInsightFixtureTestCase<X>()\n' > "$d/$HV"
expect heavy_listed_then_suffix_super 1 'RtlumeHeavyLspTestCase\.kt:3:' "$d"
d="$(mk_tree platform_listed_then_suffix_super)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : UsefulTestCase(), BasePlatformTestCase()\n' > "$d/$PB"
expect platform_listed_then_suffix_super 1 'RtlumePlatformTestCase\.kt:3:' "$d"
# Violations and stale are both reported (violations first).
d="$(mk_tree stale_and_violation)"; rm "$d/$HV"
printf 'package x\n\nclass A : BasePlatformTestCase()\n' > "$d/dev/rtlume/Other.kt"
expect stale_and_violation 1 'Other\.kt:3:' "$d"
expect stale_and_violation_text 1 'tests must extend' "$d"
cases=$((cases + 1))
out="$(RTLUME_FIXTURE_SCAN_DIR="$d" bash "$CHECK" 2>&1)"
vl="$(printf '%s\n' "$out" | grep -n 'Other\.kt:3:' | head -1 | cut -d: -f1)"
sl="$(printf '%s\n' "$out" | grep -n 'guard sees no base class' | head -1 | cut -d: -f1)"
if [ -n "$vl" ] && [ -n "$sl" ] && [ "$vl" -lt "$sl" ]; then echo "ok    stale_and_violation_order"
else echo "FAIL  stale_and_violation_order: violation line $vl, stale line $sl: $out"; fails=$((fails + 1)); fi
expect stale_and_violation_msg 1 'guard sees no base class.*RtlumeHeavyLspTestCase' "$d"
d="$(mk_tree heavy_wrong_super)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : BasePlatformTestCase()\n' > "$d/$HV"
expect heavy_wrong_super 1 'guard sees no base class.*RtlumeHeavyLspTestCase' "$d"
d="$(mk_tree platform_comment_only)"
printf 'package x\n\n// class RtlumePlatformTestCase : BasePlatformTestCase()\nabstract class RtlumePlatformTestCase\n' > "$d/$PB"
expect platform_comment_only 1 'guard sees no base class.*RtlumePlatformTestCase' "$d"
d="$(mk_tree heavy_comment_only)"
printf 'package x\n\n// class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<X>()\nabstract class RtlumeHeavyLspTestCase\n' > "$d/$HV"
expect heavy_comment_only 1 'guard sees no base class.*RtlumeHeavyLspTestCase' "$d"

# Accepted declaration shapes of the base files (FQN, modifiers, trailing blanks, CRLF, Allman).
d="$(mk_tree decl_fqn)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : com.intellij.testFramework.fixtures.BasePlatformTestCase()\n' > "$d/$PB"
expect decl_fqn 0 '^OK' "$d"
d="$(mk_tree decl_open_trailing_blanks)"
printf 'package x\n\nopen class RtlumePlatformTestCase : BasePlatformTestCase()  {  \n' > "$d/$PB"
expect decl_open_trailing_blanks 0 '^OK' "$d"
d="$(mk_tree decl_internal)"
printf 'package x\n\ninternal class RtlumePlatformTestCase : BasePlatformTestCase()\n' > "$d/$PB"
expect decl_internal 0 '^OK' "$d"
d="$(mk_tree decl_crlf)"
printf 'package x\r\n\r\nabstract class RtlumePlatformTestCase : BasePlatformTestCase() {\r\n' > "$d/$PB"
printf 'package x\r\n\r\nabstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>()\r\n' > "$d/$HV"
expect decl_crlf 0 '^OK' "$d"
d="$(mk_tree decl_allman)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : BasePlatformTestCase()\n{\n}\n' > "$d/$PB"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<X>()\n{\n}\n' > "$d/$HV"
expect decl_allman 0 '^OK' "$d"
# Heavy: same-line `{` with blanks around it (pins DECL2's blanks, `{?` and trailing blanks off real_repo).
d="$(mk_tree decl_heavy_brace_blanks)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<X>()  {  \n}\n' > "$d/$HV"
expect decl_heavy_brace_blanks 0 '^OK' "$d"
# Rejected (documented loud failures): supertype on the next line, trailing comment on the declaration.
d="$(mk_tree decl_supertype_next_line)"
printf 'package x\n\nabstract class RtlumePlatformTestCase\n    : BasePlatformTestCase()\n' > "$d/$PB"
expect decl_supertype_next_line 1 'RtlumePlatformTestCase\.kt:4:' "$d"
expect decl_supertype_next_line_stale 1 'guard sees no base class.*RtlumePlatformTestCase' "$d"
d="$(mk_tree decl_heavy_supertype_next_line)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase\n    : CodeInsightFixtureTestCase<X>()\n' > "$d/$HV"
expect decl_heavy_supertype_next_line 1 'RtlumeHeavyLspTestCase\.kt:4:' "$d"
d="$(mk_tree decl_trailing_comment)"
printf 'package x\n\nabstract class RtlumePlatformTestCase : BasePlatformTestCase() // note\n' > "$d/$PB"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<X>() // note\n' > "$d/$HV"
expect decl_trailing_comment 1 'RtlumePlatformTestCase\.kt:3:' "$d"
expect decl_trailing_comment_heavy 1 'RtlumeHeavyLspTestCase\.kt:3:' "$d"
d="$(mk_tree heavy_second_supertype)"
printf 'package x\n\nabstract class RtlumeHeavyLspTestCase : CodeInsightFixtureTestCase<X>(), Foo<Y>()\n' > "$d/$HV"
expect heavy_second_supertype 1 'RtlumeHeavyLspTestCase\.kt:3:' "$d"

# A grep failure (unreadable subdirectory) must fail the check, not print OK. Not testable as root.
if [ "$(id -u)" = 0 ]; then
  echo "SKIP  grep_error (running as root)"
else
  d="$(mk_tree grep_error)"
  mkdir -p "$d/locked"
  printf 'package x\n\nclass A : BasePlatformTestCase()\n' > "$d/locked/Bad.kt"
  chmod 000 "$d/locked"
  cases=$((cases + 1))
  out="$(RTLUME_FIXTURE_SCAN_DIR="$d" bash "$CHECK" 2>&1)"; rc=$?
  chmod -R u+rwx "$d/locked"
  if [ "$rc" != 1 ]; then echo "FAIL  grep_error: exit $rc, wanted 1: $out"; fails=$((fails + 1))
  elif ! printf '%s\n' "$out" | grep -q 'grep failed'; then echo "FAIL  grep_error: output lacks 'grep failed': $out"; fails=$((fails + 1))
  else echo "ok    grep_error"; fi
fi

# A missing scan directory must not pass silently, and must say why.
expect missing_dir 1 'does not exist' "$WORK/nope"

# Last: the real repo, no env override.
cases=$((cases + 1))
out="$(env -u RTLUME_FIXTURE_SCAN_DIR bash "$CHECK" 2>&1)"; rc=$?
if [ "$rc" != 0 ]; then echo "FAIL  real_repo: exit $rc: $out"; fails=$((fails + 1)); else echo "ok    real_repo"; fi

cleanup
if [ -e "$WORK" ]; then echo "FAIL  temp dir $WORK still exists"; fails=$((fails + 1)); fi

if [ "$fails" -ne 0 ]; then echo "$fails case(s) failed"; exit 1; fi
echo "all passed ($cases cases)"
