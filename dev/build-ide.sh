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
#      reads from at build time (plugin/ + bin-macos-arm64/*)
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
# BUILD_IDE_DRY_RUN=1 stops after step 6 and skips jps/bazel entirely, so the copy and the
# modules.xml edit -- the two things this script does that dev/m7a-validate-toolchain.sh does
# not already cover -- can be exercised against a throwaway fake clone. See product/README.md.
# (It does not skip step 4, dev/stage-rtlume-bundle.sh, which has no fake-clone equivalent and
# always builds the real plugin and fetches the real binaries.)
set -u -o pipefail

ROOT="${M7A_IC_ROOT:-$HOME/Developer/intellij-community}"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$REPO_ROOT/logs/m7b"
DRY_RUN="${BUILD_IDE_DRY_RUN:-0}"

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

# ---- step 9: hand off to the M7a-validated build+measure script --------------------------
# From here on dev/m7a-validate-toolchain.sh owns the Bazel server and does its own locking;
# drop this script's trap and lock explicitly (exec would drop the trap anyway, but being
# explicit costs nothing).
trap - EXIT INT TERM
rmdir "$LOCK" 2>/dev/null
export M7A_IC_ROOT="$ROOT"
export M7A_TARGET="//rtlume-ide/build:i_build_target"
export M7A_LABEL="RTLume IDE"
export M7A_OUT_DIR="$OUT"
export M7A_REQUIRE_DMG=1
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
#                                      filters non-mac out before the step is reached, because
#                                      dev/m7a-validate-toolchain.sh passes target.os=current
#   mac_sign/windows_sign/cross_platform_dist/windows_zip_archive
#                                      hard-coded in RTLumeInstallersBuildTarget.kt:21-26
#   mac_sign/mac_notarize              also auto-skipped in development mode
#                                      (computeInitialBuiltStepsToSkip, BuildOptions.kt:564-567)
#   repair_utility_bundle_step/lib_url_check/fus_metadata_bundle_step
#                                      always skipped regardless of mode (BuildOptions.kt:569-573)
# NEVER add os_specific_distributions, mac_artifacts or mac_dmg: those produce the .dmg this
# script exists to get.
# Overridable from the environment so a different-shaped run needs no edit here. The expansion is
# ${VAR-default}, not ${VAR:-default}, so `M7A_SKIP_STEPS= bash dev/build-ide.sh` really does skip
# nothing instead of silently falling back to this default list.
export M7A_SKIP_STEPS="${M7A_SKIP_STEPS-sources_archive,maven_artifacts}"
exec /bin/bash "$REPO_ROOT/dev/m7a-validate-toolchain.sh"
