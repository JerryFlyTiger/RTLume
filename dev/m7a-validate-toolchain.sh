#!/bin/bash
# M7a: measure what it costs to build an unmodified upstream product (PyCharm Community,
# the default target) with the intellij-community Bazel toolchain, so M7 can be planned
# with real numbers instead of guesses. Nothing in the clone is modified.
# M7b (dev/build-ide.sh) execs this same script with M7A_TARGET/M7A_LABEL pointed at our
# own product instead, once its BUILD.bazel target exists inside the clone.
#
# What it answers (PLAN.md M7a exit criteria):
#   - wall clock of a cold first build
#   - disk footprint, per cache, plus the peak free-space dip over the whole run
#   - the exact artifact directory
#   - whether a `.dmg` actually landed in that directory (M7a's second real build found the
#     build can exit 0 with the dmg step silently cancelled by an internal 10-minute timeout)
#
# Execution discipline (see CLAUDE.md):
#   - the build runs under `timeout -k`, so the ceiling holds even if bazel swallows SIGTERM
#   - the disk sampler is a counted loop, not an unbounded poll
#   - an EXIT/INT/TERM trap stops the sampler and shuts the Bazel server down; the server is
#     a daemon that deliberately outlives its client, so without this it survives the script.
#     The trap fires at once, but teardown then waits on the build: against a child that
#     swallows SIGTERM it completes only once `timeout -k` escalates, so worst case is
#     KILL_GRACE_S seconds, not instant
#   - an INTERRUPTED marker is left behind until the measurement block completes, so a run
#     that was killed halfway is recognisable afterwards
set -u -o pipefail

ROOT="${M7A_IC_ROOT:-$HOME/Developer/intellij-community}"
OUT="${M7A_OUT_DIR:-$(cd "$(dirname "$0")/.." && pwd)/logs/m7a}"
TIMEOUT_S="${M7A_TIMEOUT_S:-10800}"
KILL_GRACE_S="${M7A_KILL_GRACE_S:-120}"
SAMPLE_EVERY_S="${M7A_SAMPLE_EVERY_S:-30}"
# M7b (dev/build-ide.sh) reuses this script against our own product instead of PyCharm's;
# both the target and the label used in log lines are overridable so that reuse does not
# leave "PyCharm Community" printed over a RTLume build. Defaults are unchanged from M7a.
TARGET="${M7A_TARGET:-//python/build:i_build_target}"
LABEL="${M7A_LABEL:-PyCharm Community}"
# Require the .dmg to actually be present (see M7a's second real build, PLAN.md: an
# upstream 10-minute timeout can swallow the dmg step as a cancellation and still exit 0).
REQUIRE_DMG="${M7A_REQUIRE_DMG:-0}"
# M7g: same idea for a Linux target -- require a .tar.gz newer than this run's build stamp
# (dev/build-ide.sh sets this together with M7A_TARGET_OS=linux M7A_TARGET_ARCH=x64).
REQUIRE_TARGZ="${M7A_REQUIRE_TARGZ:-0}"
# M7g: target platform passed to the build as -Dintellij.build.target.os / .arch. Defaults keep
# the M7a/M7b behaviour (the machine's own os+arch). The accepted literals are the ones
# BuildOptions.kt:539-551 accepts (os: current|mac|linux|windows, arch: current|x64|aarch64;
# arch goes through JvmArchitecture.valueOf, whose constants are lower-case x64/aarch64).
TARGET_OS="${M7A_TARGET_OS:-current}"
TARGET_ARCH="${M7A_TARGET_ARCH:-current}"
# Dry-run hook: set M7A_BUILD_CMD to exercise the bookkeeping without a three-hour build.
BUILD_CMD="${M7A_BUILD_CMD:-}"

TIMEOUT_BIN="$(command -v timeout || command -v gtimeout || true)"
if [ -z "$TIMEOUT_BIN" ]; then
  echo "m7a: GNU timeout not found (brew install coreutils)" >&2
  exit 9
fi
# Checked before anything uses them. "Looks like digits" is not enough: `08` is a parse
# error inside $(( )) because that is octal, `0700` is silently read as 448 there while
# timeout reads it as 700, and a 28-digit value wraps to whatever it happens to be modulo
# 2^64. Each of those leaves MAX_SAMPLES unset or nonsensical, which kills only the sampler
# subshell — the build still runs for hours and the report simply has no disk samples and
# no complaint.
require_int() { # name min: digits only, no leading zero, small enough for $(( ))
  local name="$1" min="$2" val="${!1}"
  case "$val" in
    ''|*[!0-9]*) echo "m7a: $name must be an integer, got '$val'" >&2; exit 9 ;;
  esac
  if [ "${#val}" -gt 7 ]; then
    echo "m7a: $name is implausibly large, got '$val'" >&2; exit 9
  fi
  # [ -lt ] compares in decimal, so this is safe even for a value like 08.
  if [ "$val" -lt "$min" ]; then
    echo "m7a: $name must be at least $min, got '$val'" >&2; exit 9
  fi
  case "$val" in
    0[0-9]*) echo "m7a: $name must not have a leading zero (that is octal to bash), got '$val'" >&2; exit 9 ;;
  esac
}
require_int TIMEOUT_S 1
require_int SAMPLE_EVERY_S 1
require_int KILL_GRACE_S 0
case "$REQUIRE_DMG" in
  0|1) ;;
  *) echo "m7a: M7A_REQUIRE_DMG must be 0 or 1, got '$REQUIRE_DMG'" >&2; exit 9 ;;
esac
case "$REQUIRE_TARGZ" in
  0|1) ;;
  *) echo "m7a: M7A_REQUIRE_TARGZ must be 0 or 1, got '$REQUIRE_TARGZ'" >&2; exit 9 ;;
esac
case "$TARGET_OS" in
  current|mac|linux|windows) ;;
  *) echo "m7a: M7A_TARGET_OS must be current, mac, linux or windows, got '$TARGET_OS'" >&2; exit 9 ;;
esac
case "$TARGET_ARCH" in
  current|x64|aarch64) ;;
  *) echo "m7a: M7A_TARGET_ARCH must be current, x64 or aarch64, got '$TARGET_ARCH'" >&2; exit 9 ;;
esac
# The two -D flags, built once: the real build command below expands this same array, and the
# print-only exit prints it, so the two cannot drift apart.
TARGET_ARGS=(
  "-Dintellij.build.target.os=$TARGET_OS"
  "-Dintellij.build.target.arch=$TARGET_ARCH"
)
# Print-only exit for static checks: shows the -D flags this run would pass, before
# anything is created or locked. Does not change the normal path.
# build-ide.sh depends on every argument validation happening before this line; put any new
# validation above it.
if [ "${M7A_PRINT_ARGS_ONLY:-0}" = 1 ]; then
  printf '%s\n' "${TARGET_ARGS[@]}"
  exit 0
fi
if ! mkdir -p "$OUT"; then
  echo "m7a: cannot create output dir $OUT" >&2
  exit 9
fi

METRICS="$OUT/m7a-metrics.txt"
BUILD_LOG="$OUT/m7a-build.log"
SAMPLES="$OUT/m7a-disk-samples.tsv"
MARKER="$OUT/m7a-INTERRUPTED"
# M7g: overridable so builds with different M7A_OUT_DIRs (dev/build-ide.sh mac vs linux) that write
# the same clone can share one lock. Default is unchanged. The parent dir must already exist.
LOCK="${M7A_LOCK_FILE:-$OUT/m7a.lock}"
STAMP="$OUT/m7a-build-stamp"

log() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$METRICS"; }

# Every directory the build writes to. The first one is the biggest and lives inside the
# clone: BuildContextImpl.kt:580-585 puts the build output root at <clone>/out/<product>,
# and PyCharmCommunityProperties.kt:140 names that "pycharm-ce".
DIRS=(
  "$ROOT/out"                                            # build output root; artifacts land here
  "$HOME/Library/Caches/JetBrains/MonorepoBazel"         # common.bazelrc:24 output_user_root (macOS)
  "$HOME/Library/Caches/JetBrains/monorepo-bazel-cache"  # common.bazelrc:55 disk_cache (macOS)
  "$HOME/Library/Caches/JetBrains/monorepo-bazelisk"     # bazel.cmd: the bazelisk launcher itself
  "$HOME/Library/Caches/bazelisk"                        # bazelisk's own default home (bazel distributions)
)

du_kib() { # prints KiB, or MISSING when the path does not exist yet
  if [ -e "$1" ]; then
    "$TIMEOUT_BIN" 300 du -sk "$1" 2>/dev/null | awk '{print $1}'
  else
    echo MISSING
  fi
}

human() { # KiB (or MISSING) -> human readable
  case "$1" in
    MISSING|"") echo "MISSING" ;;
    *) awk -v k="$1" 'BEGIN { printf (k >= 1048576) ? "%.2f GiB" : "%.1f MiB", (k >= 1048576) ? k/1048576 : k/1024 }' ;;
  esac
}

delta() { # before after -> signed human delta, treating MISSING or unreadable as 0
  local b="$1" a="$2"
  case "$b" in ''|*[!0-9]*) b=0 ;; esac
  case "$a" in ''|*[!0-9]*) a=0 ;; esac
  human $(( a - b ))
}

df_free_kib() { # KiB free on /, or MISSING if df gave back anything but digits
  local v
  v="$(df -k / | tail -1 | awk '{print $4}')"
  case "$v" in
    ''|*[!0-9]*) echo MISSING ;;
    *) echo "$v" ;;
  esac
}

stop_bg() { # stop a background job and its children; never leave a stray sleep behind
  local p="${1:-}" i=0
  [ -n "$p" ] || return 0
  # The job is asked first and killed second. Going straight for `pkill -P` signals the
  # job's own foreground child — typically a sleep — and the shell then announces
  # "Terminated: 15" in the middle of the report. A job with a TERM trap exits cleanly
  # here instead; the bounded wait below is what makes that reliable rather than a race.
  # The build job has no trap of its own, so on the interrupt path the shell does report it
  # — that line is accurate, and the metrics file itself never sees it.
  kill "$p" 2>/dev/null
  while [ "$i" -lt 30 ] && kill -0 "$p" 2>/dev/null; do
    sleep 0.1
    i=$(( i + 1 ))
  done
  if kill -0 "$p" 2>/dev/null; then
    pkill -P "$p" 2>/dev/null
    kill "$p" 2>/dev/null
  fi
  wait "$p" 2>/dev/null
  return 0
}

SAMPLER_PID=""
BUILD_PID=""
NEEDS_BAZEL_SHUTDOWN=0
# Set once this run has written its own marker. A marker left by an earlier interrupted run
# must not make a later preflight abort stamp "INTERRUPTED" onto that run's report.
OWNS_MARKER=0

cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  stop_bg "$BUILD_PID"
  stop_bg "$SAMPLER_PID"
  if [ "$NEEDS_BAZEL_SHUTDOWN" = 1 ]; then
    # The Bazel server is a separate daemon; the client exiting (or being killed by timeout)
    # does not touch it. Bounded, because shutdown itself can block on a running build.
    # Must run from inside the clone: bazel finds the server through the workspace, and from
    # anywhere else bazelisk falls back to a different Bazel in batch mode, reports success,
    # and leaves this build's server running (the first real run did exactly that).
    (cd "$ROOT" && "$TIMEOUT_BIN" 300 /bin/bash ./bazel.cmd shutdown) >> "$BUILD_LOG" 2>&1
    echo "[$(date +%H:%M:%S)] bazel shutdown rc=$?" >> "$METRICS"
    # rc=0 does not prove the server is gone (see above), so check for it by name.
    local left
    # Bazel titles its server "bazel(<workspace dir basename>)", so derive it from $ROOT
    # rather than hard-coding the default clone name. Only a log line; nothing branches on it.
    local name_re
    name_re="$(basename "$ROOT" | sed 's/[][\\.*^$+?(){}|]/\\&/g')"
    left="$(pgrep -f "^bazel\\(${name_re}\\)" | paste -sd' ' -)"
    echo "[$(date +%H:%M:%S)] bazel server after shutdown: ${left:-none}" >> "$METRICS"
  fi
  if [ "$OWNS_MARKER" = 1 ] && [ -e "$MARKER" ]; then
    echo "[$(date +%H:%M:%S)] INTERRUPTED: measurement block did not complete; numbers above are partial" >> "$METRICS"
  fi
  rmdir "$LOCK" 2>/dev/null
  exit "$rc"
}
# Taken here rather than earlier so that the trap that releases it is already armed: the
# lock has to outlive nothing. It is also taken before the metrics file is truncated, so a
# second run pointed at the same output dir cannot wipe the live run's report on its way
# to being refused. mkdir is atomic, which is what makes it usable as a lock at all.
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "m7a: $LOCK exists — another run is active, or a previous one died. Remove it to proceed." >&2
  exit 10
fi
trap cleanup EXIT INT TERM

# Preflight aborts go to stderr only. The metrics file is truncated after they pass, so a
# wrong M7A_IC_ROOT or a missing android/ cannot wipe the previous real run's report
# (the first preflight test on 2026-09-21 did exactly that).
if [ ! -d "$ROOT" ]; then
  echo "m7a: ABORT: clone not found at $ROOT (override with M7A_IC_ROOT)" >&2
  exit 9
fi

# The project model lists the Android modules, which live in a separate repo cloned into
# android/ (README.md "Get Android Modules"). Without it bazel fails a few minutes in, on the
# first missing .iml. README also requires both repos at the same tag; a mismatch could build
# "successfully" with the wrong module set and skew the numbers this script exists to take.
# -e, not -d: a worktree checkout has a .git file. Comparing tags also rejects an interrupted
# clone, whose HEAD does not resolve yet.
IC_TAGS="$(git -C "$ROOT" tag --points-at HEAD 2>/dev/null)"
IC_TAG="$(printf '%s\n' "$IC_TAGS" | head -n 1)"
if [ ! -e "$ROOT/android/.git" ]; then
  echo "m7a: ABORT: $ROOT/android is missing. Clone it at the same tag as the clone:" >&2
  echo "  git -C \"$ROOT\" clone --depth 1 --branch ${IC_TAG:-<tag>} https://github.com/JetBrains/android.git android" >&2
  exit 9
fi
# Resolve each of the clone's tags inside android/ rather than comparing two describe outputs:
# a commit carrying several tags lets describe pick a different name in each repo.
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
  echo "m7a: ABORT: clone and android/ must be at the same tag (clone tags: ${IC_TAGS:-none}; android/ HEAD is at none of them)" | tr '\n' ' ' >&2
  echo >&2
  exit 9
fi

if ! : > "$METRICS"; then
  echo "m7a: cannot write $METRICS" >&2
  exit 9
fi

: > "$MARKER"
OWNS_MARKER=1
: > "$SAMPLES"

log "START  $(date '+%Y-%m-%d %H:%M:%S')"
log "clone: $ROOT  tag: $MATCHED_TAG (android/ at the same tag)"
log "bazelisk pinned: $(cat "$ROOT/.bazeliskversion" 2>/dev/null || echo '?')  bazel pinned: $(cat "$ROOT/.bazelversion" 2>/dev/null || echo '?')"
log "ceiling: ${TIMEOUT_S}s (SIGKILL ${KILL_GRACE_S}s later)"
log "disk free on /: $(human "$(df_free_kib)")"

BEFORE=()
for d in "${DIRS[@]}"; do
  k="$(du_kib "$d")"
  BEFORE+=("$k")
  log "before  $(human "$k")  $d"
done

# Peak disk: a counted loop, so it terminates on its own even if the trap never runs.
# Only df is sampled — it is instant, whereas du over the Bazel tree would itself
# contend for I/O with the build and distort the wall clock we are trying to measure.
# The cost is precision: this is whole-disk free space, so anything else running on the
# machine during the build shows up in it too. The per-directory du deltas below are the
# attributable numbers; the dip is an upper bound.
MAX_SAMPLES=$(( TIMEOUT_S / SAMPLE_EVERY_S + 20 ))
# Unreachable while require_int holds (the floor is 20), and kept anyway as a tripwire:
# if the arithmetic above ever fails, set -u makes this line fail loudly in the main shell
# instead of letting the sampler die alone and unnoticed.
if [ "$MAX_SAMPLES" -lt 1 ]; then
  log "ABORT: computed MAX_SAMPLES=$MAX_SAMPLES, which would collect nothing"
  exit 9
fi
(
  # Exit cleanly on TERM: a job that dies by signal makes the parent shell print
  # "Terminated: 15" into the middle of the report.
  trap 'exit 0' TERM
  i=0
  while [ "$i" -lt "$MAX_SAMPLES" ]; do
    # A half row is worse than a missing one: stop_bg kills this subshell's children, so a
    # df caught mid-flight returns nothing, and an empty second column wins every numeric
    # comparison in the summary below.
    free="$(df_free_kib)"
    case "$free" in
      ''|*[!0-9]*) ;;
      *) printf '%s\t%s\n' "$(date +%s)" "$free" >> "$SAMPLES" ;;
    esac
    # Slept one second at a time: bash runs a trap only after the current foreground
    # command returns, so a single long sleep would leave the TERM trap above waiting a
    # full interval and push teardown back into the kill-the-children path.
    j=0
    while [ "$j" -lt "$SAMPLE_EVERY_S" ]; do
      sleep 1
      j=$(( j + 1 ))
    done
    i=$(( i + 1 ))
  done
) &
SAMPLER_PID=$!

# Keep the machine awake for an unattended multi-hour build. -w means it exits when this
# script does, so it ends itself and is never killed here: killing it made the shell print
# "Terminated: 15" into the middle of the report. disown takes a jobspec on bash 3.2, not a
# pid, so %% is what actually removes it from the job table.
if command -v caffeinate >/dev/null 2>&1; then
  caffeinate -i -w $$ &
  disown %% 2>/dev/null || true
fi

# Stamped right before the build starts, so a .dmg left by an earlier run or by a different
# product sharing out/ (e.g. out/pycharm-ce/artifacts) cannot satisfy M7A_REQUIRE_DMG below
# merely by existing -- only a .dmg newer than this file counts.
if ! : > "$STAMP"; then
  log "ABORT: cannot write $STAMP"
  exit 9
fi

# Optional extra -D flags. run_build_target.sh turns every argument after the target into
# --jvm_flag=<arg>, so a plain -D... is all that is needed. M7A_SKIP_STEPS is a comma-separated
# list of BuildOptions step names; the property it feeds is documented at BuildOptions.kt:328
# (BUILD_STEPS_TO_SKIP_PROPERTY) and unions with whatever the build target skips on its own.
# The ${a[@]+...} guard is required: this script runs under `set -u`, and bare "${a[@]}" on an
# empty array is an unbound-variable error in bash 3.2, which is what /bin/bash is on macOS.
# Guarded, an empty array expands to no arguments at all -- not to one empty argument, which
# would reach the build as a bare --jvm_flag= .
SKIP_ARGS=()
if [ -n "${M7A_SKIP_STEPS:-}" ]; then
  SKIP_ARGS+=("-Dintellij.build.skip.build.steps=$M7A_SKIP_STEPS")
  log "skipping build steps: $M7A_SKIP_STEPS"
fi

START=$SECONDS
if [ -n "$BUILD_CMD" ]; then
  log "DRY RUN: $BUILD_CMD"
  "$TIMEOUT_BIN" -k "$KILL_GRACE_S" "$TIMEOUT_S" /bin/bash -c "$BUILD_CMD" > "$BUILD_LOG" 2>&1 &
else
  log "building $TARGET ($LABEL) for target os=$TARGET_OS arch=$TARGET_ARCH"
  NEEDS_BAZEL_SHUTDOWN=1
  # target.arch matters: BuildOptions.kt:378 documents null as "all", and BuildOptions.kt:550
  # leaves it null when the property is unset, which would build every architecture.
  "$TIMEOUT_BIN" -k "$KILL_GRACE_S" "$TIMEOUT_S" \
    /bin/bash "$ROOT/build/run_build_target.sh" "$ROOT" "$TARGET" \
    "${TARGET_ARGS[@]}" \
    "${SKIP_ARGS[@]+"${SKIP_ARGS[@]}"}" > "$BUILD_LOG" 2>&1 &
fi
# The build runs in the background and is waited on, rather than run in the foreground.
# A foreground child makes bash defer signal handlers until the child returns, so a TERM
# aimed at this script would not reach the trap for hours while bazel kept going.
BUILD_PID=$!
wait "$BUILD_PID"
RC=$?
BUILD_PID=""
ELAPSED=$(( SECONDS - START ))
stop_bg "$SAMPLER_PID"; SAMPLER_PID=""

case "$RC" in
  0)   VERDICT="OK" ;;
  124) VERDICT="TIMED OUT at ${TIMEOUT_S}s (SIGTERM)" ;;
  137) VERDICT="TIMED OUT at ${TIMEOUT_S}s (SIGKILL after grace) or killed by something else" ;;
  143) VERDICT="this script was signalled while waiting on the build" ;;
  *)   VERDICT="BUILD FAILED" ;;
esac

log "EXIT_CODE=$RC  ($VERDICT)"
log "wall clock: ${ELAPSED}s ($(awk -v s="$ELAPSED" 'BEGIN{printf "%.2f", s/3600}')h)"

i=0
for d in "${DIRS[@]}"; do
  k="$(du_kib "$d")"
  log "after   $(human "$k")  (delta $(delta "${BEFORE[$i]}" "$k"))  $d"
  i=$(( i + 1 ))
done

log "disk free on /: $(human "$(df_free_kib)")"
if [ -s "$SAMPLES" ] && [ "$(awk -F'\t' '$2 ~ /^[0-9]+$/' "$SAMPLES" | wc -l | tr -d ' ')" -gt 0 ]; then
  # Numeric guard as well as the writer-side one: two defences, because a bad row here is
  # silent — it does not fail, it just reports the wrong number.
  LOW="$(awk -F'\t' '$2 ~ /^[0-9]+$/ { if (n++ == 0 || $2 < m) m = $2 } END { print m }' "$SAMPLES")"
  HIGH="$(awk -F'\t' '$2 ~ /^[0-9]+$/ { if (n++ == 0 || $2 > m) m = $2 } END { print m }' "$SAMPLES")"
  log "free-space samples: $(awk -F'\t' '$2 ~ /^[0-9]+$/' "$SAMPLES" | wc -l | tr -d ' ') usable, taken every ${SAMPLE_EVERY_S}s"
  log "lowest free: $(human "$LOW")  highest free: $(human "$HIGH")  deepest dip: $(delta "$LOW" "$HIGH")"
else
  log "free-space samples: none usable — the peak-disk figure is missing from this run"
fi

# The exact artifact directory is one of PLAN.md's open questions. Derived first, then
# cross-checked against whatever the log says, because the derivation depends on the
# product's getOutputDirectoryName and would silently go stale for our own product.
FOUND=0
DMG_FOUND=0
TARGZ_FOUND=0
for d in "$ROOT"/out/*/artifacts; do
  [ -d "$d" ] || continue
  FOUND=1
  log "artifacts: $d  ($(human "$(du_kib "$d")"))"
  find "$d" -maxdepth 2 -type f -size +1M -exec ls -lh {} + 2>/dev/null \
    | awk '{print "    " $5 "  " $NF}' >> "$METRICS"
  # PLAN.md "M7a 第二次真建置": the .dmg step can be cancelled by an internal 10-minute
  # timeout and swallowed as normal coroutine cancellation, so the build still exits 0 with
  # no .dmg in artifacts/. Exit code alone cannot be trusted; this is the actual check.
  while IFS= read -r dmg; do
    # -newer, not a raw mtime comparison: same find already used everywhere else here. A dmg
    # that vanished since the listing prints nothing, so it is logged as stale and not counted.
    if [ -n "$(find "$dmg" -newer "$STAMP" 2>/dev/null)" ]; then
      DMG_FOUND=1
      log "dmg: $dmg  ($(human "$(du_kib "$dmg")"))"
    else
      log "dmg: $dmg  ($(human "$(du_kib "$dmg")"))  [stale: older than this run's build, not counted]"
    fi
  done < <(find "$d" -maxdepth 2 -type f -name '*.dmg' 2>/dev/null)
  # M7g: same freshness rule for the Linux .tar.gz (rtlume-<buildNumber>.tar.gz for x64, no arch
  # suffix, OsSpecificDistributionBuilder.kt:36). Only counted for M7A_REQUIRE_TARGZ=1 below.
  while IFS= read -r tgz; do
    if [ -n "$(find "$tgz" -newer "$STAMP" 2>/dev/null)" ]; then
      TARGZ_FOUND=1
      log "tar.gz: $tgz  ($(human "$(du_kib "$tgz")"))"
    else
      log "tar.gz: $tgz  ($(human "$(du_kib "$tgz")"))  [stale: older than this run's build, not counted]"
    fi
  done < <(find "$d" -maxdepth 2 -type f -name '*.tar.gz' 2>/dev/null)
done
[ "$FOUND" = 1 ] || log "artifacts: none found under $ROOT/out/*/artifacts"
# "MISSING" is only worth a line for the kind this run is about: a linux run has no .dmg to miss.
if [ "$DMG_FOUND" != 1 ] && { [ "$REQUIRE_TARGZ" != 1 ] || [ "$REQUIRE_DMG" = 1 ]; }; then log "dmg: MISSING"; fi
if [ "$TARGZ_FOUND" != 1 ] && [ "$REQUIRE_TARGZ" = 1 ]; then log "tar.gz: MISSING"; fi
log "artifact-ish paths mentioned in the build log:"
grep -oE '/[^ "]*/(artifacts|dist\.[a-z0-9.]*)[^ "]*' "$BUILD_LOG" 2>/dev/null \
  | sort -u | head -20 | sed 's/^/    /' | tee -a "$METRICS"

# MacDistributionBuilder.kt logs this span around the external build.sh/makedmg.sh step;
# its length is what actually decides whether the .dmg survives the 10-minute internal
# timeout (see the "dmg: MISSING" case above), so it is worth keeping even on success.
grep -oE '\./build\.sh \(duration=[^)]*\)' "$BUILD_LOG" 2>/dev/null | while IFS= read -r line; do
  log "$line"
done

log "build log: $BUILD_LOG ($(wc -l < "$BUILD_LOG" | tr -d ' ') lines)"
log "END"
rm -f "$MARKER"

if [ "$REQUIRE_DMG" = 1 ] && [ "$DMG_FOUND" != 1 ]; then
  echo "m7a: ABORT: M7A_REQUIRE_DMG=1 but no .dmg was found under $ROOT/out/*/artifacts" >&2
  exit 11
fi
if [ "$REQUIRE_TARGZ" = 1 ] && [ "$TARGZ_FOUND" != 1 ]; then
  echo "m7a: ABORT: M7A_REQUIRE_TARGZ=1 but no .tar.gz was found under $ROOT/out/*/artifacts" >&2
  exit 12
fi
exit "$RC"
