#!/bin/bash
# Self-test for dev/build-ide.sh pieces that need no real clone: keep_artifacts
# (dev/lib/keep-artifacts.sh), the BUILD_IDE_PRINT_TARGET_ONLY=1 output, and the main flow against
# a fake REPO_ROOT/clone (cases A-E and D2 below). Never runs a real build, stage or gradle.
# Cases that need timeout/gtimeout (A-D2) or, of those, xmllint (B, D, D2; C does not) print SKIP when the tool is missing; when
# the environment variable CI is non-empty every SKIP counts as a FAIL, so a runner without the tool
# cannot go green by skipping.
# Usage: dev/build-ide.test.sh
set -u -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
BUILD_IDE="$HERE/build-ide.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-buildide-test.XXXXXX")" || exit 1
trap 'rm -rf "$WORK"' EXIT
trap 'rm -rf "$WORK"; exit 130' INT
trap 'rm -rf "$WORK"; exit 143' TERM

# shellcheck source=lib/keep-artifacts.sh
. "$HERE/lib/keep-artifacts.sh"

PASS=0
FAIL=0
SKIPPED=0
ok() { echo "PASS: $1"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $1 -- $2"; FAIL=$((FAIL + 1)); }
# skip <what>: a SKIP is a FAIL when CI is set (see the header).
skip() {
  SKIPPED=$((SKIPPED + 1))
  if [ -n "${CI:-}" ]; then bad "$1" "skipped, but CI is set so a skip is not allowed"; else echo "SKIP: $1"; fi
}
# check <name> <condition-exit-code> <detail>
check() { if [ "$2" = 0 ]; then ok "$1"; else bad "$1" "$3"; fi; }
has() { [ -e "$1" ]; }
content_is() { [ "$(cat "$1" 2>/dev/null)" = "$2" ]; }

new_case() { CASE="$WORK/$1"; mkdir -p "$CASE/art"; ART="$CASE/art"; KEPT="$CASE/kept"; }

# ---- keep_artifacts ---------------------------------------------------------------------
new_case dmg
for s in .dmg .sit .sit.product-info.json .sit.sha256 .sit.sha512; do echo "x$s" > "$ART/rtlume-1.0$s"; done
for r in content-report.zip dependencies.txt rtlume-third-party-libraries.html; do echo r > "$ART/$r"; done
keep_artifacts "$ART" "$KEPT" > "$CASE/out" 2>&1; rc=$?
miss=""
for s in .dmg .sit .sit.product-info.json .sit.sha256 .sit.sha512; do
  has "$KEPT/rtlume-1.0$s" || miss="$miss $s"
  has "$ART/rtlume-1.0$s" && miss="$miss still-in-art:$s"
done
if [ "$rc" = 0 ] && [ -z "$miss" ]; then r=0; else r=1; fi
check "keep: dmg family moved to kept" "$r" "rc=$rc problems:$miss"
miss=""
for r in content-report.zip dependencies.txt rtlume-third-party-libraries.html; do
  has "$ART/$r" || miss="$miss $r"
  has "$KEPT/$r" && miss="$miss moved:$r"
done
if [ -z "$miss" ]; then r=0; else r=1; fi
check "keep: report files stay in art" "$r" "problems:$miss"

new_case targz
echo t > "$ART/rtlume-1.0.tar.gz"; echo s > "$ART/rtlume-1.0.tar.gz.sha256"
keep_artifacts "$ART" "$KEPT" > "$CASE/out" 2>&1; rc=$?
if [ "$rc" = 0 ] && has "$KEPT/rtlume-1.0.tar.gz" && has "$KEPT/rtlume-1.0.tar.gz.sha256" && ! has "$ART/rtlume-1.0.tar.gz" && ! has "$ART/rtlume-1.0.tar.gz.sha256"; then r=0; else r=1; fi
check "keep: tar.gz and tar.gz.sha256 moved" "$r" "rc=$rc"

new_case noart
keep_artifacts "$CASE/does-not-exist" "$KEPT" > "$CASE/out" 2>&1; rc=$?
if [ "$rc" = 0 ] && ! has "$KEPT"; then r=0; else r=1; fi
check "keep: missing art dir returns 0 and creates no kept" "$r" "rc=$rc kept-exists=$(has "$KEPT" && echo yes || echo no)"

new_case empty
keep_artifacts "$ART" "$KEPT" > "$CASE/out" 2>&1; rc=$?
if [ "$rc" = 0 ] && grep -q 'no .dmg/.tar.gz in' "$CASE/out"; then r=0; else r=1; fi
check "keep: empty art dir returns 0 with 'no .dmg/.tar.gz' message" "$r" "rc=$rc out=$(cat "$CASE/out")"

new_case samename
mkdir -p "$KEPT"
echo old-good > "$KEPT/rtlume-1.0.dmg"; echo new-partial > "$ART/rtlume-1.0.dmg"
keep_artifacts "$ART" "$KEPT" > "$CASE/out" 2>&1; rc=$?
if [ "$rc" = 0 ] && content_is "$KEPT/rtlume-1.0.dmg.prev" old-good; then r=0; else r=1; fi
check "keep: same-name file in kept becomes .prev with old content" "$r" "rc=$rc prev=$(cat "$KEPT/rtlume-1.0.dmg.prev" 2>&1)"
if content_is "$KEPT/rtlume-1.0.dmg" new-partial; then r=0; else r=1; fi
check "keep: same-name new file lands under original name with new content" "$r" "kept=$(cat "$KEPT/rtlume-1.0.dmg" 2>&1)"

new_case prevoverwrite
mkdir -p "$KEPT"
echo gen1 > "$KEPT/rtlume-1.0.dmg.prev"; echo gen2 > "$KEPT/rtlume-1.0.dmg"; echo gen3 > "$ART/rtlume-1.0.dmg"
keep_artifacts "$ART" "$KEPT" > "$CASE/out" 2>&1; rc=$?
if [ "$rc" = 0 ] && content_is "$KEPT/rtlume-1.0.dmg.prev" gen2 && content_is "$KEPT/rtlume-1.0.dmg" gen3; then r=0; else r=1; fi
check "keep: existing .prev is overwritten (one generation)" "$r" "rc=$rc"

new_case kept-is-file
echo notadir > "$KEPT"; echo d > "$ART/rtlume-1.0.dmg"
keep_artifacts "$ART" "$KEPT" > "$CASE/out" 2>&1; rc=$?
if [ "$rc" != 0 ] && content_is "$ART/rtlume-1.0.dmg" d; then r=0; else r=1; fi
check "keep: kept is a regular file -> non-zero, original stays in art" "$r" "rc=$rc"

# ---- print-only -------------------------------------------------------------------------
# Exits at BUILD_IDE_PRINT_TARGET_ONLY before touching the clone, so no clone is needed. Wipe M7A_*
# from the environment first so the developer's own shell cannot colour the result.
run_print() { # $1 = target, rest = extra env assignments
  local t="$1"; shift
  ( for v in $(env | sed -n 's/^\(M7A_[A-Za-z0-9_]*\)=.*/\1/p'); do unset "$v"; done
    env "$@" BUILD_IDE_PRINT_TARGET_ONLY=1 RTLUME_TARGET="$t" /bin/bash "$BUILD_IDE" ) 2>&1
}
LIN="$(run_print linux)"; MAC="$(run_print mac)"
miss=""
echo "$LIN" | grep -qx 'RTLUME_TARGET=linux' || miss="$miss RTLUME_TARGET=linux"
for want in M7A_TARGET_OS=linux M7A_TARGET_ARCH=x64 M7A_REQUIRE_TARGZ=1; do
  echo "$LIN" | grep -qx "$want" || miss="$miss $want"
done
if [ -z "$miss" ]; then r=0; else r=1; fi
check "print-only linux: OS/ARCH/TARGZ settings present" "$r" "missing:$miss output=$LIN"
LIN_LOCK="$(echo "$LIN" | grep '^M7A_LOCK_FILE=')"; MAC_LOCK="$(echo "$MAC" | grep '^M7A_LOCK_FILE=')"
if [ -n "$LIN_LOCK" ] && [ "$LIN_LOCK" = "$MAC_LOCK" ]; then r=0; else r=1; fi
check "print-only: M7A_LOCK_FILE identical for linux and mac" "$r" "linux='$LIN_LOCK' mac='$MAC_LOCK'"
miss=""
echo "$MAC" | grep -qx 'M7A_REQUIRE_DMG=1' || miss="$miss M7A_REQUIRE_DMG=1"
echo "$MAC" | grep -q '^M7A_TARGET_OS=' && miss="$miss unexpected-M7A_TARGET_OS"
if [ -z "$miss" ]; then r=0; else r=1; fi
check "print-only mac: REQUIRE_DMG set, no TARGET_OS" "$r" "problems:$miss output=$MAC"

# Leak cases: every name in build-ide.sh's unset list that is observable in the print-only output
# must vanish when the caller's shell sets it. A name is only visible if the target's own settings
# do not set it again, so each is paired with the target that leaves it alone:
#   mac   leaves TARGET_OS/TARGET_ARCH/REQUIRE_TARGZ alone; BUILD_CMD/PRINT_ARGS_ONLY are never set
#   linux leaves REQUIRE_DMG alone
# M7A_OUT_DIR and M7A_LOCK_FILE are always overwritten by TARGET_ENV, so dropping them from the unset
# list changes nothing observable (equivalent mutants); they are not tested.
LEAK="$(run_print mac M7A_TARGET_OS=windows M7A_TARGET_ARCH=aarch64 M7A_REQUIRE_TARGZ=1 M7A_BUILD_CMD=x M7A_PRINT_ARGS_ONLY=1)"
miss=""
for v in M7A_TARGET_OS M7A_TARGET_ARCH M7A_REQUIRE_TARGZ M7A_BUILD_CMD M7A_PRINT_ARGS_ONLY; do
  echo "$LEAK" | grep -q "^$v=" && miss="$miss $v"
done
if [ -z "$miss" ]; then r=0; else r=1; fi
check "print-only mac: leaked TARGET_OS/ARCH/REQUIRE_TARGZ/BUILD_CMD/PRINT_ARGS_ONLY are dropped" "$r" "leaked:$miss"
LEAK_LIN="$(run_print linux M7A_REQUIRE_DMG=1)"
miss=""
echo "$LEAK_LIN" | grep -q '^M7A_REQUIRE_DMG=' && miss="$miss M7A_REQUIRE_DMG"
if [ -z "$miss" ]; then r=0; else r=1; fi
check "print-only linux: leaked M7A_REQUIRE_DMG is dropped" "$r" "leaked:$miss output=$LEAK_LIN"
miss=""
echo "$LIN" | grep -q '^M7A_REQUIRE_DMG=' && miss="$miss unexpected-M7A_REQUIRE_DMG"
echo "$LIN" | grep -q '^M7A_OUT_DIR=.*/logs/m7b-linux$' || miss="$miss OUT_DIR-not-m7b-linux"
echo "$MAC" | grep -q '^M7A_TARGET_ARCH=' && miss="$miss unexpected-M7A_TARGET_ARCH"
echo "$MAC" | grep -q '^M7A_REQUIRE_TARGZ=' && miss="$miss unexpected-M7A_REQUIRE_TARGZ"
if [ -z "$miss" ]; then r=0; else r=1; fi
check "print-only: linux has no REQUIRE_DMG and OUT_DIR=logs/m7b-linux; mac has no ARCH/REQUIRE_TARGZ" "$r" "problems:$miss"
KEEP="$(run_print mac M7A_IC_ROOT=/some/clone)"
if echo "$KEEP" | grep -qx 'M7A_IC_ROOT=/some/clone'; then r=0; else r=1; fi
check "print-only: deliberately honoured M7A_IC_ROOT is present" "$r" "output=$KEEP"

# ---- main flow against a fake REPO_ROOT and a fake clone ---------------------------------
# A copy of build-ide.sh + keep-artifacts.sh runs inside a throwaway REPO_ROOT ($WORK/fake), so its
# logs/ and product/ are fake. M7A_IC_ROOT points at a fake clone under $WORK; git is a stub first
# on PATH, so the real ~/Developer/intellij-community is never consulted. Cases A, B and C abort before
# dev/preflight-product.sh, dev/stage-rtlume-bundle.sh and any gradle/bazel step could run (C only
# gets stubs for those so that its assertions would catch the argument validation being moved behind
# them); case D/D2 run the whole flow with stubs (preflight, stage, m7a) and a fake bazel.cmd/JPS
# command, so nothing real runs. reset_fake installs a pass-through m7a stub; C swaps in the real
# m7a, D/D2 a recorder. Cases B, D and D2 need xmllint; A and C need timeout/gtimeout only.
FAKE="$WORK/fake"; FCLONE="$WORK/fclone"; FBIN="$WORK/fbin"
mkdir -p "$FBIN"
cat > "$FBIN/git" <<'STUB'
#!/bin/bash
case "$*" in
  *"tag --points-at HEAD"*) echo t1; exit 0 ;;
  *"HEAD^{commit}"*) echo abc; exit 0 ;;
  *"refs/tags/t1^{commit}"*) echo abc; exit 0 ;;
esac
echo "git stub: unexpected call: $*" >&2
exit 1
STUB
chmod 755 "$FBIN/git"
run_fake() { # runs the copied build-ide.sh; stdout+stderr to $WORK/fake.out; sets FRC
  ( for v in $(env | sed -n 's/^\(M7A_[A-Za-z0-9_]*\)=.*/\1/p'); do unset "$v"; done
    unset BUILD_IDE_DRY_RUN BUILD_IDE_PRINT_TARGET_ONLY RTLUME_TARGET
    PATH="$FBIN:$PATH" M7A_IC_ROOT="$FCLONE" /bin/bash "$FAKE/dev/build-ide.sh" ) > "$WORK/fake.out" 2>&1
  FRC=$?
}
reset_fake() {
  rm -rf "$FAKE" "$FCLONE"
  mkdir -p "$FAKE/dev/lib" "$FAKE/product" "$FAKE/logs" "$FCLONE/android" "$FCLONE/out/rtlume/artifacts"
  cp "$BUILD_IDE" "$FAKE/dev/build-ide.sh"
  cp "$HERE/lib/keep-artifacts.sh" "$FAKE/dev/lib/keep-artifacts.sh"
  printf '#!/bin/bash\nexit 0\n' > "$FAKE/dev/m7a-validate-toolchain.sh"; chmod 755 "$FAKE/dev/m7a-validate-toolchain.sh"
  touch "$FCLONE/.community.root.marker"
  mkdir -p "$FCLONE/android/.git"
}
full_fake_setup() { # reset_fake plus stubs/fixtures so build-ide.sh reaches step 9 (m7a stub = pass-through)
  reset_fake
  # The preflight/stage stubs leave a marker, so a case can tell whether build-ide.sh got that far.
  rm -f "$WORK/preflighted" "$WORK/staged"
  printf '#!/bin/bash\ntouch "%s"\nexit 0\n' "$WORK/preflighted" > "$FAKE/dev/preflight-product.sh"
  printf '#!/bin/bash\ntouch "%s"\nexit 0\n' "$WORK/staged" > "$FAKE/dev/stage-rtlume-bundle.sh"
  chmod 755 "$FAKE/dev/preflight-product.sh" "$FAKE/dev/stage-rtlume-bundle.sh"
  echo '<module/>' > "$FAKE/product/dev.rtlume.ide.iml"
  mkdir -p "$FAKE/product/build"
  echo '<module/>' > "$FAKE/product/build/dev.rtlume.ide.build.iml"
  mkdir -p "$FCLONE/.idea"
  printf '<project>\n  <modules>\n  </modules>\n</project>\n' > "$FCLONE/.idea/modules.xml"
  printf '#!/bin/bash\nexit 0\n' > "$FCLONE/bazel.cmd"
  echo dmg > "$FCLONE/out/rtlume/artifacts/x.dmg"
}
JPS_FAKE='mkdir -p rtlume-ide/build; touch rtlume-ide/BUILD.bazel; echo "name = \"build\"" > rtlume-ide/build/BUILD.bazel'
run_full() { # $@ = extra env assignments; stdout+stderr to $WORK/fake.out; sets FRC
  ( for v in $(env | sed -n 's/^\(M7A_[A-Za-z0-9_]*\)=.*/\1/p'); do unset "$v"; done
    unset BUILD_IDE_DRY_RUN BUILD_IDE_PRINT_TARGET_ONLY RTLUME_TARGET
    env PATH="$FBIN:$PATH" M7A_IC_ROOT="$FCLONE" BUILD_IDE_JPS_CMD="$JPS_FAKE" "$@" /bin/bash "$FAKE/dev/build-ide.sh" ) > "$WORK/fake.out" 2>&1
  FRC=$?
}
# Case E: keep-artifacts.sh cannot be sourced -> rc 9 with 'cannot source' (needs no timeout/xmllint;
# build-ide.sh dies at its very first source line).
reset_fake
rm -f "$FAKE/dev/lib/keep-artifacts.sh"
run_fake
miss=""
[ "$FRC" = 9 ] || miss="$miss rc=$FRC"
grep -q 'cannot source' "$WORK/fake.out" || miss="$miss no-cannot-source-message"
grep -q 'build-ide: clone at' "$WORK/fake.out" && miss="$miss kept-running-after-source-failure"
if [ -z "$miss" ]; then r=0; else r=1; fi
check "main flow: keep-artifacts.sh cannot be sourced -> rc 9 'cannot source'" "$r" "problems:$miss out=$(tail -3 "$WORK/fake.out")"

if command -v timeout >/dev/null 2>&1 || command -v gtimeout >/dev/null 2>&1; then
  # Case A: m7a.lock present -> rc 10, and the early exit must not leak build-ide.lock.
  reset_fake
  mkdir -p "$FAKE/logs/m7b/m7a.lock"
  run_fake
  miss=""
  [ "$FRC" = 10 ] || miss="$miss rc=$FRC"
  grep -q 'm7a\.lock exists' "$WORK/fake.out" || miss="$miss no-m7a.lock-message"
  has "$FAKE/logs/m7b/build-ide.lock" && miss="$miss build-ide.lock-leaked"
  has "$FAKE/logs/m7b/m7a.lock" || miss="$miss m7a.lock-removed"
  if [ -z "$miss" ]; then r=0; else r=1; fi
  check "main flow: m7a.lock present -> rc 10, build-ide.lock released, m7a.lock untouched" "$r" "problems:$miss out=$(tail -3 "$WORK/fake.out")"

  # Case C: m7a rejects an argument (M7A_TIMEOUT_S=abc). The argument validation sits just before step 2,
  # before the xmllint check, so this case needs no xmllint. It must abort before staging and before
  # keep_artifacts moves x.dmg, release build-ide.lock, and m7a's own stderr message must reach the
  # output. The preflight/stage stubs (full_fake_setup) leave markers, so moving the validation behind
  # step 3 (preflight) or step 4 (stage) turns this case red; behind step 5 the rtlume-ide copy does
  # too. (Moving it between the XML check and preflight is not observable.) m7a itself is the real
  # copy; with the bad argument it exits at validation, never builds.
  full_fake_setup
  cp "$HERE/m7a-validate-toolchain.sh" "$FAKE/dev/m7a-validate-toolchain.sh"
  run_full M7A_TIMEOUT_S=abc
  miss=""
  [ "$FRC" = 9 ] || miss="$miss rc=$FRC"
  grep -q 'rejected its arguments' "$WORK/fake.out" || miss="$miss no-rejected-message"
  grep -q "m7a: TIMEOUT_S must be an integer, got 'abc'" "$WORK/fake.out" || miss="$miss m7a-own-stderr-message-not-shown"
  has "$FCLONE/out/rtlume/artifacts/x.dmg" || miss="$miss x.dmg-moved-or-gone"
  has "$FCLONE/out/rtlume-kept" && miss="$miss rtlume-kept-created"
  has "$FCLONE/rtlume-ide" && miss="$miss rtlume-ide-copied-into-clone"
  has "$WORK/preflighted" && miss="$miss preflight-ran"
  has "$WORK/staged" && miss="$miss stage-ran"
  has "$FAKE/logs/m7b/build-ide.lock" && miss="$miss build-ide.lock-leaked"
  if [ -z "$miss" ]; then r=0; else r=1; fi
  check "main flow: m7a rejects an argument -> rc 9 before staging/copy/keep_artifacts, lock released" "$r" "problems:$miss out=$(tail -3 "$WORK/fake.out")"

  # Case B: malformed XML under product/ -> rc 9 with the XML abort message, before keep_artifacts,
  # so the old .dmg stays put. (The m7a stub from reset_fake passes validation, so the rc 9 can only
  # come from the XML check.)
  if command -v xmllint >/dev/null 2>&1; then
    reset_fake
    echo '<a><!-- x -- y --></a>' > "$FAKE/product/bad.xml"
    echo dmg > "$FCLONE/out/rtlume/artifacts/x.dmg"
    run_fake
    miss=""
    [ "$FRC" = 9 ] || miss="$miss rc=$FRC"
    grep -q 'malformed XML' "$WORK/fake.out" || miss="$miss no-malformed-XML-message"
    has "$FCLONE/out/rtlume/artifacts/x.dmg" || miss="$miss x.dmg-moved-or-gone"
    has "$FCLONE/out/rtlume-kept" && miss="$miss rtlume-kept-created"
    has "$FAKE/logs/m7b/build-ide.lock" && miss="$miss build-ide.lock-leaked"
    if [ -z "$miss" ]; then r=0; else r=1; fi
    check "main flow: malformed XML -> rc 9, artifacts not moved, lock released" "$r" "problems:$miss out=$(tail -3 "$WORK/fake.out")"

    # Case D (needs xmllint: it runs the whole flow, so it passes step 2's xmllint check): m7a is a recorder. build-ide.sh must call it twice: the validation call (with
    # M7A_PRINT_ARGS_ONLY=1) and the step 9 handoff (without), and both must see the same M7A_*
    # environment apart from that one flag -- so the validation checks what the build will get, and
    # TARGET_ENV really reaches it. (Step 9's extra exports M7A_IC_ROOT/M7A_TARGET/M7A_LABEL/
    # M7A_SKIP_STEPS are also passed explicitly to the validation call, so they match too.)
    full_fake_setup
    REC="$WORK/m7a.rec"; rm -f "$REC"
    cat > "$FAKE/dev/m7a-validate-toolchain.sh" <<STUB
#!/bin/bash
{ env | grep '^M7A_' | LC_ALL=C sort; echo ---; } >> "$REC"
exit 0
STUB
    chmod 755 "$FAKE/dev/m7a-validate-toolchain.sh"
    run_full
    miss=""
    [ "$FRC" = 0 ] || miss="$miss rc=$FRC"
    [ "$(grep -c '^---$' "$REC" 2>/dev/null)" = 2 ] || miss="$miss not-two-calls"
    awk 'BEGIN{n=1} /^---$/{n++; next} {print > ("'"$WORK"'/rec." n)}' "$REC" 2>/dev/null
    touch "$WORK/rec.1" "$WORK/rec.2"
    grep -qx 'M7A_PRINT_ARGS_ONLY=1' "$WORK/rec.1" || miss="$miss first-call-lacks-PRINT_ARGS_ONLY"
    grep -q '^M7A_PRINT_ARGS_ONLY=' "$WORK/rec.2" && miss="$miss second-call-has-PRINT_ARGS_ONLY"
    for v in M7A_REQUIRE_DMG M7A_OUT_DIR M7A_LOCK_FILE M7A_IC_ROOT M7A_TARGET M7A_LABEL M7A_SKIP_STEPS; do
      grep -q "^$v=" "$WORK/rec.1" || miss="$miss first-call-lacks-$v"
    done
    if ! diff <(grep -v '^M7A_PRINT_ARGS_ONLY=' "$WORK/rec.1") "$WORK/rec.2" >/dev/null; then miss="$miss calls-differ-beyond-PRINT_ARGS_ONLY"; fi
    # The default skip list must stay exactly this (build-ide.sh: never skip the mac/dmg steps).
    grep -qx 'M7A_SKIP_STEPS=sources_archive,maven_artifacts' "$WORK/rec.2" || miss="$miss default-SKIP_STEPS-changed"
    # Positive control for Case C's markers: on a full run the stubs do leave them.
    has "$WORK/preflighted" || miss="$miss preflight-marker-missing"
    has "$WORK/staged" || miss="$miss stage-marker-missing"
    if [ -z "$miss" ]; then r=0; else r=1; fi
    check "main flow: m7a called twice (print-only validation, then handoff) with the same M7A_* env" "$r" "problems:$miss rec=$({ tr '\n' ' ' < "$REC"; } 2>/dev/null) out=$(tail -3 "$WORK/fake.out")"

    # Case D2: same recorder fixture, caller sets M7A_SKIP_STEPS= (empty). ${M7A_SKIP_STEPS-default}
    # must keep the empty value (":-" would swap in the default), in both calls.
    rm -f "$REC" "$WORK/rec.1" "$WORK/rec.2"
    run_full M7A_SKIP_STEPS=
    miss=""
    [ "$FRC" = 0 ] || miss="$miss rc=$FRC"
    [ "$(grep -c '^---$' "$REC" 2>/dev/null)" = 2 ] || miss="$miss not-two-calls"
    awk 'BEGIN{n=1} /^---$/{n++; next} {print > ("'"$WORK"'/rec." n)}' "$REC" 2>/dev/null
    touch "$WORK/rec.1" "$WORK/rec.2"
    grep -qx 'M7A_SKIP_STEPS=' "$WORK/rec.1" || miss="$miss first-call-SKIP_STEPS-not-empty"
    grep -qx 'M7A_SKIP_STEPS=' "$WORK/rec.2" || miss="$miss second-call-SKIP_STEPS-not-empty"
    if [ -z "$miss" ]; then r=0; else r=1; fi
    check "main flow: caller's empty M7A_SKIP_STEPS= reaches both m7a calls as an empty value" "$r" "problems:$miss rec=$({ tr '\n' ' ' < "$REC"; } 2>/dev/null) out=$(tail -3 "$WORK/fake.out")"
  else
    skip "main flow cases B, D, D2 (xmllint not installed)"
  fi
else
  skip "main flow cases A-D2 (no timeout/gtimeout installed)"
fi

echo "build-ide self-test: $PASS passed, $FAIL failed, $SKIPPED skipped"
[ "$FAIL" = 0 ] || exit 1
