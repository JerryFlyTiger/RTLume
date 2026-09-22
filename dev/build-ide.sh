#!/bin/bash
# M7b: the ONE command that builds RTLume's self-branded IDE (no RTLume plugin bundled yet,
# see PLAN.md M7b) and produces an unsigned .dmg.
#
# What it does, in order (see product/README.md):
#   1. preflight: clone present, community-only marker present, clone tag matches android/'s,
#      GNU timeout present, the four brand-image files product/ needs are present
#   2. rm -rf <clone>/rtlume-ide && cp -R product <clone>/rtlume-ide
#   3. idempotently register both product/*.iml files in <clone>/.idea/modules.xml
#   4. run ./build/jpsModelToBazelCommunityOnly.cmd from inside the clone (NOT
#      jpsModelToBazel.cmd -- that script does not exist in this community-only clone;
#      AGENTS.md:46 and this repo's own product/README.md used to say otherwise)
#   5. verify the auto-generated `build` target actually landed under rtlume-ide/build/
#   6. exec dev/m7a-validate-toolchain.sh, pointed at //rtlume-ide/build:i_build_target and
#      requiring a .dmg in the artifacts (M7A_REQUIRE_DMG=1) -- that script already has its
#      own timeout, disk sampling and Bazel-server cleanup; this script does not repeat any
#      of that.
#
# Execution discipline (see CLAUDE.md): steps 1-5 are quick and run in the foreground; step 6
# execs (replaces this process) into a script that already runs its own multi-hour build
# under `timeout -k`, so there is nothing left here to wait on.
#
# BUILD_IDE_DRY_RUN=1 stops after step 3 and skips jps/bazel entirely, so the copy and the
# modules.xml edit -- the two things this script does that dev/m7a-validate-toolchain.sh does
# not already cover -- can be exercised against a throwaway fake clone. See product/README.md.
set -u -o pipefail

ROOT="${M7A_IC_ROOT:-$HOME/Developer/intellij-community}"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$REPO_ROOT/build/m7b"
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
# Same mkdir-based lock as dev/m7a-validate-toolchain.sh: steps 2-3 below write into the clone
# (rm/cp, modules.xml edit) and must not run twice concurrently.
LOCK="$OUT/build-ide.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "build-ide: ABORT: $LOCK exists — another run is active, or a previous one died. Remove it to proceed." >&2
  exit 10
fi

# Step 4 (below) execs jpsModelToBazelCommunityOnly.cmd, which itself runs bazel.cmd and
# starts a Bazel server daemon that outlives it. If step 4 times out, fails, or this script is
# interrupted, nothing else shuts that server down until dev/m7a-validate-toolchain.sh's own
# handoff, so this trap mirrors that script's shutdown from the point step 4 starts.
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

# ProductImageFiles.kt requires all four of these even for a Mac-only build (BuildTasksImpl.kt:552-556).
for f in \
  images/win/product.ico \
  images/mac/product.icns \
  images/mac/dmg_background.tiff \
  images/linux/product_128.png \
; do
  if [ ! -e "$REPO_ROOT/product/$f" ]; then
    echo "build-ide: ABORT: $REPO_ROOT/product/$f is missing (run: python3 dev/make-placeholder-images.py)" >&2
    exit 9
  fi
done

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
done < <(find "$REPO_ROOT/product" -type f \( -name '*.iml' -o -name '*.xml' \))
if [ "$XML_BAD" = 1 ]; then
  echo "build-ide: ABORT: malformed XML under $REPO_ROOT/product (see above)" >&2
  exit 9
fi

# ---- step 2: copy product/ into the clone as rtlume-ide/ ----------------------------------
# rm -rf first, then a plain copy: cp -R into an existing directory nests instead of
# replacing it, so a second run without the rm would produce rtlume-ide/product/ instead of
# rtlume-ide/, breaking the paths RTLumeProperties.kt resolves (see product/README.md).
rm -rf "$ROOT/rtlume-ide"
cp -R "$REPO_ROOT/product" "$ROOT/rtlume-ide"
echo "build-ide: copied product/ -> $ROOT/rtlume-ide"

# ---- step 3: register both modules in .idea/modules.xml, idempotently --------------------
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

# ---- step 4: sync the JPS project model to Bazel ------------------------------------------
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

# ---- step 5: verify the auto-generated section actually landed ---------------------------
if [ ! -e "$ROOT/rtlume-ide/BUILD.bazel" ]; then
  echo "build-ide: ABORT: $ROOT/rtlume-ide/BUILD.bazel does not exist after the sync" >&2
  exit 9
fi
if ! grep -q 'name = "build"' "$ROOT/rtlume-ide/build/BUILD.bazel" 2>/dev/null; then
  echo "build-ide: ABORT: $ROOT/rtlume-ide/build/BUILD.bazel has no 'build' target after the sync" >&2
  exit 9
fi
echo "build-ide: rtlume-ide/build/BUILD.bazel has a build target"

# ---- step 6: hand off to the M7a-validated build+measure script --------------------------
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
exec /bin/bash "$REPO_ROOT/dev/m7a-validate-toolchain.sh"
