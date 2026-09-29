#!/bin/bash
# M7b: the ONE command that builds RTLume's self-branded IDE (no RTLume plugin bundled yet,
# see PLAN.md M7b) and produces an unsigned .dmg.
#
# What it does, in order (see product/README.md):
#   1. preflight: clone present, community-only marker present, clone tag matches android/'s,
#      GNU timeout present
#   2. xmllint --noout every .iml/.xml/.svg under product/ (catches malformed XML with a clear
#      message before dev/preflight-product.sh tries to parse the same files; .svg is XML too,
#      and the same "--" inside a comment trap applies to it)
#   3. dev/preflight-product.sh: statically verify every field the upstream build scripts
#      require from product/ (appinfo, .iml, plugin descriptor, brand images) against the
#      local clone's own Kotlin source, so a missing field aborts here instead of minutes into
#      a real build
#   4. dev/stage-rtlume-bundle.sh: build the RTLume plugin and fetch the three native tool
#      binaries into <clone>/out/rtlume-bundle/, the staging directory RTLumeProperties.kt
#      reads from at build time (plugin/ + bin-macos-arm64/* and bin-linux-x64/*)
#   5. rm -rf <clone>/rtlume-ide && cp -R product <clone>/rtlume-ide
#   6. idempotently register both product/*.iml files in <clone>/.idea/modules.xml
#   7. run ./build/jpsModelToBazelCommunityOnly.cmd from inside the clone (NOT
#      jpsModelToBazel.cmd -- that script does not exist in this community-only clone;
#      AGENTS.md:46 and this repo's own product/README.md used to say otherwise)
#   8. verify the auto-generated `build` target actually landed under rtlume-ide/build/
#   9. exec dev/m7a-validate-toolchain.sh, pointed at //rtlume-ide/build:i_build_target and
#      requiring a .dmg in the artifacts (M7A_REQUIRE_DMG=1) -- that script already has its
#      own timeout, disk sampling and Bazel-server cleanup; this script does not repeat any
#      of that.
#
# Execution discipline (see CLAUDE.md): steps 1-8 are quick and run in the foreground; step 9
# execs (replaces this process) into a script that already runs its own multi-hour build
# under `timeout -k`, so there is nothing left here to wait on.
#
# M7g: RTLUME_TARGET=linux (default mac) builds linux/x64 from macOS instead and requires a
# tar.gz, then runs dev/check-linux-tarball.sh on it. Step 9 is then not exec'd (the check runs
# after the build), and dev/m7a-validate-toolchain.sh writes into logs/m7b-linux/ so it does not
# overwrite the mac run's logs/m7b/m7a-* files. BUILD_IDE_PRINT_TARGET_ONLY=1 prints the resolved
# target settings and exits before touching anything.
#
# Upstream cleanOutDir defaults to true: every build empties <clone>/out/rtlume/ first, so a linux
# build would delete the last mac .dmg and a mac build the last linux tar.gz. Just before handing
# off to the build (real builds only, after the dry-run exit) this script therefore MOVES the
# .dmg/.tar.gz in <clone>/out/rtlume/artifacts/ (plus same-basename sidecars such as .sit, .sha256,
# .product-info.json) to <clone>/out/rtlume-kept/, which the build does not clean. A same-named
# file already there is kept one generation as <name>.prev. Other report files there
# (content-report.zip and the like) are not moved and are cleaned by the upstream build.
# The function lives in dev/lib/keep-artifacts.sh so dev/build-ide.test.sh can call it directly.
#
# BUILD_IDE_DRY_RUN=1 stops after step 6 and skips jps/bazel entirely, so the copy and the
# modules.xml edit -- the two things this script does that dev/m7a-validate-toolchain.sh does
# not already cover -- can be exercised against a throwaway fake clone. See product/README.md.
# The M7A_* argument validation (just before step 2) sits before the dry-run exit, so a bad M7A_* value gives
# rc 9 in a dry run too, and a dry run also needs dev/m7a-validate-toolchain.sh to exist.
# (It does not skip step 4, dev/stage-rtlume-bundle.sh, which has no fake-clone equivalent and
# always builds the real plugin and fetches the real binaries.)
set -u -o pipefail

ROOT="${M7A_IC_ROOT:-$HOME/Developer/intellij-community}"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$REPO_ROOT/logs/m7b"
# shellcheck source=dev/lib/keep-artifacts.sh
. "$REPO_ROOT/dev/lib/keep-artifacts.sh" || { echo "build-ide: ABORT: cannot source $REPO_ROOT/dev/lib/keep-artifacts.sh" >&2; exit 9; }
DRY_RUN="${BUILD_IDE_DRY_RUN:-0}"
# M7g: RTLUME_TARGET picks the platform. Unset or "mac" is the M7b behaviour (mac/current,
# requires a .dmg); "linux" builds linux/x64 (cross-build from macOS) and requires a tar.gz.
RTLUME_TARGET="${RTLUME_TARGET:-mac}"
case "$RTLUME_TARGET" in
  mac|linux) ;;
  *) echo "build-ide: ABORT: RTLUME_TARGET must be mac or linux, got '$RTLUME_TARGET'" >&2; exit 9 ;;
esac
# Target settings are computed once, here, and both the print-only exit below and step 9 use this
# same TARGET_ENV. Anything the caller's shell left in these names is dropped first, so only what
# is computed here reaches dev/m7a-validate-toolchain.sh (nothing legitimate passes them in from
# outside; M7A_IC_ROOT, M7A_SKIP_STEPS and the other M7A_* knobs are still honoured). M7A_BUILD_CMD
# and M7A_PRINT_ARGS_ONLY are dropped too: the first swaps out the real build, the second makes m7a
# print its arguments and stop.
unset M7A_TARGET_OS M7A_TARGET_ARCH M7A_REQUIRE_DMG M7A_REQUIRE_TARGZ M7A_OUT_DIR M7A_LOCK_FILE \
  M7A_PRINT_ARGS_ONLY M7A_BUILD_CMD
# The m7a lock is shared by both targets (both write the same clone), so it stays in $OUT even
# though M7A_OUT_DIR differs. A linux run gets its own M7A_OUT_DIR for m7a's metrics/build log/
# stamp so it never overwrites the m7a-* files of the last mac run (logs/m7b). The modules.xml
# backup, jps log and build-ide lock stay in $OUT.
if [ "$RTLUME_TARGET" = linux ]; then
  M7A_OUT="$REPO_ROOT/logs/m7b-linux"
  # x64 must be passed explicitly: on an arm64 Mac "current" would mean aarch64
  # (BuildOptions.kt:551), and leaving it unset builds every architecture.
  TARGET_ENV=("M7A_TARGET_OS=linux" "M7A_TARGET_ARCH=x64" "M7A_REQUIRE_TARGZ=1")
else
  M7A_OUT="$OUT"
  TARGET_ENV=("M7A_REQUIRE_DMG=1")
fi
TARGET_ENV+=("M7A_OUT_DIR=$M7A_OUT" "M7A_LOCK_FILE=$OUT/m7a.lock")
# Static-check exit: print what the handoff would export, before any slow or clone-touching step.
if [ "${BUILD_IDE_PRINT_TARGET_ONLY:-0}" = 1 ]; then
  echo "RTLUME_TARGET=$RTLUME_TARGET"
  # The M7A_* variables that survived the unset above plus TARGET_ENV (deliberately honoured ones
  # such as M7A_IC_ROOT are present, unset ones are absent). It does NOT include what step 9 exports
  # later (M7A_IC_ROOT from $ROOT, M7A_TARGET, M7A_LABEL, M7A_SKIP_STEPS). A caller-set M7A_TARGET or
  # M7A_LABEL survives the unset above but is overwritten by step 9, so it is not what m7a will see.
  (export "${TARGET_ENV[@]}"; env | grep '^M7A_' | LC_ALL=C sort)
  exit 0
fi

TIMEOUT_BIN="$(command -v timeout || command -v gtimeout || true)"
if [ -z "$TIMEOUT_BIN" ]; then
  echo "build-ide: GNU timeout not found (brew install coreutils)" >&2
  exit 9
fi

if ! mkdir -p "$OUT"; then
  echo "build-ide: ABORT: cannot create output dir $OUT" >&2
  exit 9
fi

case "$DRY_RUN" in
  0|1) ;;
  *) echo "build-ide: BUILD_IDE_DRY_RUN must be 0 or 1, got '$DRY_RUN'" >&2; exit 9 ;;
esac

# ---- preflight ---------------------------------------------------------------------------
if [ ! -d "$ROOT" ]; then
  echo "build-ide: ABORT: clone not found at $ROOT (override with M7A_IC_ROOT)" >&2
  exit 9
fi
if [ ! -e "$ROOT/.community.root.marker" ]; then
  echo "build-ide: ABORT: $ROOT does not look like the community-only clone (no .community.root.marker)" >&2
  exit 9
fi

# Same tag check as dev/m7a-validate-toolchain.sh, mirrored rather than shared: that script
# is meant to keep running standalone (M7a) and is not structured to be sourced. See its own
# comments for why each of these steps is here (marker/tag mismatch history, -e vs -d, etc).
IC_TAGS="$(git -C "$ROOT" tag --points-at HEAD 2>/dev/null)"
IC_TAG="$(printf '%s\n' "$IC_TAGS" | head -n 1)"
if [ ! -e "$ROOT/android/.git" ]; then
  echo "build-ide: ABORT: $ROOT/android is missing. Clone it at the same tag as the clone:" >&2
  echo "  git -C \"$ROOT\" clone --depth 1 --branch ${IC_TAG:-<tag>} https://github.com/JetBrains/android.git android" >&2
  exit 9
fi
ANDROID_HEAD="$(git -C "$ROOT/android" rev-parse -q --verify 'HEAD^{commit}' 2>/dev/null)"
MATCHED_TAG=""
if [ -n "$ANDROID_HEAD" ]; then
  while IFS= read -r t; do
    [ -n "$t" ] || continue
    if [ "$(git -C "$ROOT/android" rev-parse -q --verify "refs/tags/$t^{commit}" 2>/dev/null)" = "$ANDROID_HEAD" ]; then
      MATCHED_TAG="$t"
      break
    fi
  done <<< "$IC_TAGS"
fi
if [ -z "$MATCHED_TAG" ]; then
  echo "build-ide: ABORT: clone and android/ must be at the same tag (clone tags: ${IC_TAGS:-none}; android/ HEAD is at none of them)" | tr '\n' ' ' >&2
  echo >&2
  exit 9
fi
echo "build-ide: clone at $ROOT, tag $MATCHED_TAG (android/ at the same tag)"

# ---- lock ---------------------------------------------------------------------------------
# Same mkdir-based lock as dev/m7a-validate-toolchain.sh: steps 4-5 below write into the clone
# (rm/cp, modules.xml edit) and must not run twice concurrently.
LOCK="$OUT/build-ide.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "build-ide: ABORT: $LOCK exists — another run is active, or a previous one died. Remove it to proceed." >&2
  exit 10
fi

# Step 7 (below) execs jpsModelToBazelCommunityOnly.cmd, which itself runs bazel.cmd and
# starts a Bazel server daemon that outlives it. If step 7 times out, fails, or this script is
# interrupted, nothing else shuts that server down until dev/m7a-validate-toolchain.sh's own
# handoff, so this trap mirrors that script's shutdown from the point step 7 starts.
JPS_LOG="$OUT/jps-to-bazel.log"
NEEDS_BAZEL_SHUTDOWN=0
JPS_PID=""
cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  # Interrupted mid-sync: stop the sync before shutting its server down. timeout relays the
  # TERM to its child and escalates to KILL after its own -k grace, so this wait is bounded.
  if [ -n "$JPS_PID" ]; then
    kill -TERM "$JPS_PID" 2>/dev/null
    wait "$JPS_PID" 2>/dev/null
  fi
  if [ "$NEEDS_BAZEL_SHUTDOWN" = 1 ]; then
    # Must run from inside the clone: bazel finds the server through the workspace, and from
    # anywhere else bazelisk falls back to a different Bazel in batch mode, reports success,
    # and leaves this build's server running (dev/m7a-validate-toolchain.sh's first real run
    # did exactly that).
    (cd "$ROOT" && "$TIMEOUT_BIN" 120 /bin/bash ./bazel.cmd shutdown) >> "$JPS_LOG" 2>&1
    echo "build-ide: bazel shutdown rc=$?" >> "$JPS_LOG"
    local left name_re
    # Bazel titles its server "bazel(<workspace dir basename>)", mirroring
    # dev/m7a-validate-toolchain.sh's own regex for finding it.
    name_re="$(basename "$ROOT" | sed 's/[][\\.*^$+?(){}|]/\\&/g')"
    left="$(pgrep -f "^bazel\\(${name_re}\\)" | paste -sd' ' -)"
    echo "build-ide: bazel server after shutdown: ${left:-none}" >> "$JPS_LOG"
  fi
  rmdir "$LOCK" 2>/dev/null
  exit "$rc"
}
trap cleanup EXIT INT TERM

# m7a's own lock (a mkdir lock, so a directory) is shared by both targets. Check it now, before
# anything is moved, staged or copied into the clone, rather than after minutes of work. This sits
# after the trap on purpose: an exit 10 here must still remove build-ide.lock (NEEDS_BAZEL_SHUTDOWN
# is 0 at this point, so cleanup only rmdirs this script's own lock). m7a.lock is never touched here.
if [ -e "$OUT/m7a.lock" ]; then
  echo "build-ide: ABORT: $OUT/m7a.lock exists -- another build is in its m7a stage, or a previous one died there. If nothing is running, remove it (rmdir \"$OUT/m7a.lock\") and retry." >&2
  exit 10
fi

# Validate m7a's arguments now, before anything is staged, copied or moved: same environment step 9
# will export, through m7a's own print-only exit (after all argument checks, before any
# mkdir/lock/clone access). keep_artifacts moves files, so a bad M7A_* value must abort long before
# it. After the trap on purpose (an exit 9 here still releases build-ide.lock). m7a's stderr is left
# visible so its own rejection message reaches the user; only its printed -D flags are discarded.
if ! env M7A_IC_ROOT="$ROOT" M7A_TARGET="//rtlume-ide/build:i_build_target" M7A_LABEL="RTLume IDE" \
     M7A_SKIP_STEPS="${M7A_SKIP_STEPS-sources_archive,maven_artifacts}" "${TARGET_ENV[@]}" \
     M7A_PRINT_ARGS_ONLY=1 /bin/bash "$REPO_ROOT/dev/m7a-validate-toolchain.sh" >/dev/null; then
  echo "build-ide: ABORT: dev/m7a-validate-toolchain.sh rejected its arguments (see above); nothing was staged or moved" >&2
  exit 9
fi

# ---- step 2: well-formedness of every XML under product/ ---------------------------------
# The JPS loader rejects a malformed .iml only after bazel has started and the sync has run for
# minutes (the first real run died on a "--" inside an XML comment), so parse them up front.
if ! command -v xmllint >/dev/null 2>&1; then
  echo "build-ide: ABORT: xmllint not found (it ships with macOS in /usr/bin)" >&2
  exit 9
fi
XML_BAD=0
while IFS= read -r f; do
  if ! out="$(xmllint --noout "$f" 2>&1)"; then
    printf '%s\n' "$out" | head -3 >&2
    XML_BAD=1
  fi
done < <(find "$REPO_ROOT/product" -type f \( -name '*.iml' -o -name '*.xml' -o -name '*.svg' \))
if [ "$XML_BAD" = 1 ]; then
  echo "build-ide: ABORT: malformed XML under $REPO_ROOT/product (see above)" >&2
  exit 9
fi

# ---- step 3: static preflight of product/'s contents -------------------------------------
# Runs after xmllint on purpose: xmllint's job is to catch malformed XML with a clear
# well-formedness error; dev/preflight-product.sh parses the same files to check their
# *content* (required elements/attributes, version-vs-platform match, etc.), so letting
# xmllint go first means a syntax error is reported as a syntax error, not as a confusing
# "element missing" from a parser that never should have gotten this file.
if ! "$REPO_ROOT/dev/preflight-product.sh"; then
  echo "build-ide: ABORT: dev/preflight-product.sh found problems in product/ (see above)" >&2
  exit 9
fi

# ---- step 4: stage the RTLume plugin and native tool binaries into the clone -------------
# Builds the plugin (./gradlew :plugin:buildPlugin) and fetches slang-server and the two
# verible binaries, laying them out under <clone>/out/rtlume-bundle/ in the contract
# RTLumeProperties.kt reads from at build time. See dev/stage-rtlume-bundle.sh for the exact
# layout; do not change it without updating that script and RTLumeProperties.kt together.
if ! "$REPO_ROOT/dev/stage-rtlume-bundle.sh" "$ROOT/out/rtlume-bundle"; then
  echo "build-ide: ABORT: dev/stage-rtlume-bundle.sh failed (see above)" >&2
  exit 9
fi

# ---- step 5: copy product/ into the clone as rtlume-ide/ -----------------------------------
# rm -rf first, then a plain copy: cp -R into an existing directory nests instead of
# replacing it, so a second run without the rm would produce rtlume-ide/product/ instead of
# rtlume-ide/, breaking the paths RTLumeProperties.kt resolves (see product/README.md).
rm -rf "$ROOT/rtlume-ide"
cp -R "$REPO_ROOT/product" "$ROOT/rtlume-ide"
echo "build-ide: copied product/ -> $ROOT/rtlume-ide"

# ---- step 6: register both modules in .idea/modules.xml, idempotently --------------------
MODULES_XML="$ROOT/.idea/modules.xml"
if [ ! -e "$MODULES_XML" ]; then
  echo "build-ide: ABORT: $MODULES_XML does not exist" >&2
  exit 9
fi
BACKUP="$OUT/modules.xml.orig"
if [ ! -e "$BACKUP" ]; then
  if ! cp "$MODULES_XML" "$BACKUP"; then
    echo "build-ide: ABORT: could not back up $MODULES_XML to $BACKUP" >&2
    exit 9
  fi
  echo "build-ide: backed up original modules.xml to $BACKUP"
fi

register_module() { # $1 = .iml path, relative to $PROJECT_DIR$ (the clone root)
  local rel="$1" line tmp
  line="      <module fileurl=\"file://\$PROJECT_DIR\$/$rel\" filepath=\"\$PROJECT_DIR\$/$rel\" />"
  if grep -qF "$rel" "$MODULES_XML"; then
    echo "build-ide: $rel already registered in modules.xml"
    return 0
  fi
  # Insert before the first </modules>, via a temp file + mv so a reader never sees a
  # half-written file (mv is atomic within the same filesystem).
  tmp="$(mktemp "$MODULES_XML.XXXXXX")"
  if ! awk -v line="$line" '
    !done && /<\/modules>/ { print line; done = 1 }
    { print }
  ' "$MODULES_XML" > "$tmp"; then
    echo "build-ide: ABORT: awk failed while inserting $rel into modules.xml" >&2
    rm -f "$tmp"
    exit 9
  fi
  if ! mv "$tmp" "$MODULES_XML"; then
    echo "build-ide: ABORT: could not replace modules.xml with the updated copy ($tmp)" >&2
    rm -f "$tmp"
    exit 9
  fi
  # A self-closing <modules /> has no </modules> for the awk pattern above to match, so the
  # insert above can silently do nothing while awk and mv both exit 0. Confirm the entry
  # actually landed before declaring success.
  if ! grep -qF "$rel" "$MODULES_XML"; then
    echo "build-ide: ABORT: $rel still not registered in modules.xml after insertion (self-closing <modules />?)" >&2
    exit 9
  fi
  echo "build-ide: registered $rel in modules.xml"
}

register_module "rtlume-ide/dev.rtlume.ide.iml"
register_module "rtlume-ide/build/dev.rtlume.ide.build.iml"

if [ "$DRY_RUN" = 1 ]; then
  echo "build-ide: BUILD_IDE_DRY_RUN=1, stopping before jpsModelToBazelCommunityOnly.cmd / bazel"
  exit 0
fi

# ---- step 7: sync the JPS project model to Bazel ------------------------------------------
JPS_START=$SECONDS
NEEDS_BAZEL_SHUTDOWN=1
# Overridable so a dry run can exercise the shutdown trap against a fake bazel.cmd without a
# real jpsModelToBazelCommunityOnly.cmd run, mirroring dev/m7a-validate-toolchain.sh's
# M7A_BUILD_CMD dry-run hook. Default is unchanged from M7a.
JPS_CMD="${BUILD_IDE_JPS_CMD:-./build/jpsModelToBazelCommunityOnly.cmd}"
# Background + wait, not foreground: bash defers signal handlers until a foreground child
# returns, so a TERM aimed at this script would not reach the trap until the sync ended
# (same reason as the build in dev/m7a-validate-toolchain.sh).
(cd "$ROOT" && exec "$TIMEOUT_BIN" -k 60 900 /bin/bash -c "$JPS_CMD") > "$JPS_LOG" 2>&1 &
JPS_PID=$!
wait "$JPS_PID"
JPS_RC=$?
JPS_PID=""
if [ "$JPS_RC" != 0 ]; then
  echo "build-ide: ABORT: jpsModelToBazelCommunityOnly.cmd failed (see $JPS_LOG)" >&2
  exit 9
fi
echo "build-ide: jpsModelToBazelCommunityOnly.cmd done in $(( SECONDS - JPS_START ))s ($JPS_LOG)"

# ---- step 8: verify the auto-generated section actually landed ---------------------------
if [ ! -e "$ROOT/rtlume-ide/BUILD.bazel" ]; then
  echo "build-ide: ABORT: $ROOT/rtlume-ide/BUILD.bazel does not exist after the sync" >&2
  exit 9
fi
if ! grep -q 'name = "build"' "$ROOT/rtlume-ide/build/BUILD.bazel" 2>/dev/null; then
  echo "build-ide: ABORT: $ROOT/rtlume-ide/build/BUILD.bazel has no 'build' target after the sync" >&2
  exit 9
fi
echo "build-ide: rtlume-ide/build/BUILD.bazel has a build target"

# ---- keep the other platform's artifacts out of the build's clean-out ---------------------
# See the header. Placed after the dry-run exit and every abort-prone step so a failed preflight
# never shuffles files. Move, never delete. (m7a's arguments are validated much earlier, right after
# the m7a.lock check.)
if ! keep_artifacts "$ROOT/out/rtlume/artifacts" "$ROOT/out/rtlume-kept"; then
  echo "build-ide: ABORT: could not move existing artifacts out of $ROOT/out/rtlume/artifacts" >&2
  exit 9
fi

# ---- step 9: hand off to the M7a-validated build+measure script --------------------------
# From here on dev/m7a-validate-toolchain.sh owns the Bazel server and does its own locking;
# drop this script's trap and lock explicitly (exec would drop the trap anyway, but being
# explicit costs nothing).
trap - EXIT INT TERM
rmdir "$LOCK" 2>/dev/null
export M7A_IC_ROOT="$ROOT"
export M7A_TARGET="//rtlume-ide/build:i_build_target"
export M7A_LABEL="RTLume IDE"
export "${TARGET_ENV[@]}"
# Steps worth skipping, verified one by one against BuildOptions.kt rather than guessed. M7b
# skipped all five of these for a fast local dev-mode build; M7f-3 turns three of them back on
# because a release build needs what they produce:
#   search_index          (searchableOptions.kt:72)   builds the Preferences/Settings search
#                          index. Skipping it ships a product where searching Settings for a
#                          feature by name silently finds nothing -- fine for a throwaway M7b dev
#                          build, not for something users install.
#   provided_modules_list  (BuildTasksImpl.kt:409)     runs a headless IDE to write
#                          builtinModules.json, which the platform's plugin-compatibility checks
#                          (does this plugin's since-build/until-build match what's actually
#                          bundled) read at runtime. Without it those checks silently no-op.
#   broken_plugins_list                                downloads the broken-plugins list so the
#                          plugin manager can warn about/block known-bad third-party plugins
#                          instead of silently allowing them.
# Still skipped in a release build -- neither is something this project ships or needs:
#   sources_archive   (moduleSourceArchive.kt:45) packs a sources zip nobody reads here; M7f does
#                      not publish source archives.
#   maven_artifacts                               publishes maven jars for other projects to
#                      depend on; RTLume is an end-user IDE, not a library other builds consume.
# Deliberately NOT listed, because they are already skipped or are no-ops:
#   windows_artifacts/linux_artifacts  shouldBuildDistributionForOS (BuildTasksImpl.kt:332-343)
#                                      filters by target.os/arch. mac target (target.os=current
#                                      on macOS): non-mac is filtered out, so these are no-ops.
#                                      linux target (RTLUME_TARGET=linux, os=linux arch=x64):
#                                      linux_artifacts DOES run (it makes the tar.gz) and mac is
#                                      the one filtered out. Never put linux_artifacts in
#                                      M7A_SKIP_STEPS for a linux run.
#   mac_sign/windows_sign/cross_platform_dist/windows_zip_archive
#                                      hard-coded in RTLumeInstallersBuildTarget.kt:21-26
#   mac_sign/mac_notarize              also auto-skipped in development mode
#                                      (computeInitialBuiltStepsToSkip, BuildOptions.kt:564-567)
#   repair_utility_bundle_step/lib_url_check/fus_metadata_bundle_step
#                                      always skipped regardless of mode (BuildOptions.kt:569-573)
# NEVER add os_specific_distributions, mac_artifacts or mac_dmg: those produce the .dmg this
# script exists to get (and os_specific_distributions/linux_artifacts the Linux tar.gz).
# Overridable from the environment so a different-shaped run needs no edit here. The expansion is
# ${VAR-default}, not ${VAR:-default}, so `M7A_SKIP_STEPS= bash dev/build-ide.sh` really does skip
# nothing instead of silently falling back to this default list.
export M7A_SKIP_STEPS="${M7A_SKIP_STEPS-sources_archive,maven_artifacts}"
if [ "$RTLUME_TARGET" != linux ]; then
  exec /bin/bash "$REPO_ROOT/dev/m7a-validate-toolchain.sh"
fi

# ---- linux: run the build, then statically check the tar.gz it produced -------------------
# Not exec'd, because the check has to run afterwards. The build runs in the background and is
# waited on so a TERM aimed at this script reaches the forward-and-wait handler at once (bash
# defers handlers while a foreground child runs); dev/m7a-validate-toolchain.sh has its own
# trap that shuts Bazel down when it receives the forwarded TERM.
M7A_PID=""
forward_term() {
  trap - INT TERM
  [ -n "$M7A_PID" ] && kill -TERM "$M7A_PID" 2>/dev/null && wait "$M7A_PID" 2>/dev/null
  exit 143
}
trap forward_term INT TERM
/bin/bash "$REPO_ROOT/dev/m7a-validate-toolchain.sh" &
M7A_PID=$!
wait "$M7A_PID"
M7A_RC=$?
M7A_PID=""
trap - INT TERM
if [ "$M7A_RC" = 10 ]; then
  echo "build-ide: ABORT: m7a lock conflict (rc=10): another m7a run is active or left $OUT/m7a.lock behind; see the m7a message above" >&2
  exit 10
fi
if [ "$M7A_RC" != 0 ]; then
  echo "build-ide: linux build failed or produced no fresh .tar.gz (rc=$M7A_RC, see $M7A_OUT/m7a-metrics.txt)" >&2
  exit "$M7A_RC"
fi

# Newest-than-this-run's-stamp, bundled-runtime tar.gz only ("-no-jbr" variants are not what
# we ship). The stamp is the one dev/m7a-validate-toolchain.sh wrote right before the build.
STAMP="$M7A_OUT/m7a-build-stamp"
TARBALLS=()
while IFS= read -r t; do
  [ -n "$t" ] && TARBALLS+=("$t")
done < <(find "$ROOT"/out/*/artifacts -maxdepth 1 -type f -name 'rtlume-*.tar.gz' ! -name '*-no-jbr*' -newer "$STAMP" 2>/dev/null)
if [ "${#TARBALLS[@]}" != 1 ]; then
  echo "build-ide: ABORT: expected exactly one fresh rtlume-*.tar.gz under $ROOT/out/*/artifacts, found ${#TARBALLS[@]}: ${TARBALLS[*]-}" >&2
  exit 13
fi
TARBALL="${TARBALLS[0]}"
echo "build-ide: linux tar.gz: $TARBALL"

CHECK="$REPO_ROOT/dev/check-linux-tarball.sh"
if [ ! -f "$CHECK" ]; then
  echo "build-ide: ABORT: $CHECK does not exist; the linux tar.gz was built but NOT checked" >&2
  exit 14
fi
if ! /bin/bash "$CHECK" "$TARBALL"; then
  echo "build-ide: ABORT: dev/check-linux-tarball.sh rejected $TARBALL" >&2
  exit 15
fi
echo "build-ide: linux tar.gz passed dev/check-linux-tarball.sh: $TARBALL"
exit 0
