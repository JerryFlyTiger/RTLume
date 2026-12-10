#!/bin/bash
# M7f-4: automated smoke test against a built RTLume .dmg (see PLAN.md M7f-4). Verifies, in
# order: the IDE launches and opens a folder, the RTLume plugin is loaded, slang-server starts
# from the bundle's own path, it publishes LSP diagnostics for a deliberately broken file,
# verible-based formatting works through the platform's `format` command-line starter, and
# idea.log has no SEVERE lines outside dev/smoke/severe-allowlist.txt.
#
# Never touches the user's real config/cache/log directories
# (~/Library/{Application Support,Caches,Logs}/RTLume/): every run points RTLUME_VM_OPTIONS
# at a scratch vmoptions file that sets idea.config.path/idea.system.path/idea.plugins.path/
# idea.log.path into a throwaway scratch directory (see "Isolation" below).
#
# Usage: dev/smoke-ide.sh [path-to.dmg]
#   With no argument, uses the single *.dmg under
#   ${M7A_IC_ROOT:-$HOME/Developer/intellij-community}/out/rtlume/artifacts/ -- exits 9 if
#   there isn't exactly one. After a dev/build-ide.sh run the .dmg may have been moved to
#   <clone>/out/rtlume-kept/; in that case pass its path as the argument.
#
# Env vars:
#   M7A_IC_ROOT        clone root, only used to find the default .dmg (same variable
#                       dev/build-ide.sh and dev/preflight-product.sh use)
#   SMOKE_KEEP_SCRATCH  1 to keep the scratch directory (mount, project copy, isolated
#                       config/system/logs) after the run and print its path; 0 (default)
#                       removes it. Same 0/1 validation style as BUILD_IDE_DRY_RUN.
#
# Isolation ("Isolation" referenced above): RTLUME_VM_OPTIONS is read by
# native/XPlatLauncher/src/default.rs's get_user_vm_options_file() as the product's
# user-editable vmoptions file, and collect_vm_options_from_files() APPENDS it after the
# app's own bin/rtlume.vmoptions (dist options first, then these, so these win on any
# JVM property both files set) -- it does not replace the dist file, so this script's
# scratch vmoptions file only needs to contain the overrides, not a full copy of
# bin/rtlume.vmoptions. Confirmed by reading default.rs (see comments below) and by an
# earlier interactive smoke session's idea.log, which logged exactly these four paths
# under isolated locations once passed this way (see comment above each -D flag).
set -u -o pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="${M7A_IC_ROOT:-$HOME/Developer/intellij-community}"
SMOKE_DIR="$REPO_ROOT/dev/smoke"
LOG_DIR="$REPO_ROOT/logs"
KEEP_SCRATCH="${SMOKE_KEEP_SCRATCH:-0}"

case "$KEEP_SCRATCH" in
  0|1) ;;
  *) echo "smoke-ide: SMOKE_KEEP_SCRATCH must be 0 or 1, got '$KEEP_SCRATCH'" >&2; exit 9 ;;
esac

TIMEOUT_BIN="$(command -v timeout || command -v gtimeout || true)"
if [ -z "$TIMEOUT_BIN" ]; then
  echo "smoke-ide: GNU timeout not found (brew install coreutils)" >&2
  exit 9
fi

mkdir -p "$LOG_DIR"
RUN_LOG="$LOG_DIR/smoke-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$RUN_LOG") 2>&1

# ---- resolve the .dmg ----------------------------------------------------------------------
DMG="${1:-}"
if [ -z "$DMG" ]; then
  ARTIFACTS_DIR="$ROOT/out/rtlume/artifacts"
  DMG_COUNT="$(ls "$ARTIFACTS_DIR"/*.dmg 2>/dev/null | wc -l | tr -d ' ')"
  if [ "$DMG_COUNT" != "1" ]; then
    echo "smoke-ide: expected exactly one .dmg under $ARTIFACTS_DIR, found $DMG_COUNT" >&2
    exit 9
  fi
  DMG="$(ls "$ARTIFACTS_DIR"/*.dmg)"
fi
if [ ! -f "$DMG" ]; then
  echo "smoke-ide: $DMG does not exist" >&2
  exit 9
fi
echo "smoke-ide: using $DMG"

PASS_COUNT=0
FAIL_COUNT=0
pass() { echo "PASS  $1: $2"; PASS_COUNT=$((PASS_COUNT + 1)); }
fail() { echo "FAIL  $1: $2"; FAIL_COUNT=$((FAIL_COUNT + 1)); }

# ---- scratch layout -------------------------------------------------------------------------
SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-smoke.XXXXXX")"
# Canonicalize: $TMPDIR ends with a trailing slash on macOS, so the mktemp result above has a
# "//" in it. macOS's LaunchServices (invoked via `open` below) silently collapses that when it
# reports the launched process's own executable path back through ps/pgrep, but does NOT touch
# the extra positional arguments we pass it -- so a literal "$APP" (built from $SCRATCH) used
# later as a pgrep -f pattern against the executable path would never match. Canonicalizing once
# here, before anything derives paths from $SCRATCH, avoids that mismatch everywhere downstream.
SCRATCH="$(cd "$SCRATCH" && pwd)"
MNT="$SCRATCH/mnt"
PROJECT="$SCRATCH/project"
CONFIG_DIR="$SCRATCH/config"
SYSTEM_DIR="$SCRATCH/system"
LOGS_DIR="$SCRATCH/logs"
VMOPTS_FILE="$SCRATCH/rtlume-smoke.vmoptions"
IDE_LOG="$LOGS_DIR/idea.log"

MOUNTED=0
APP_PID=""
BUNDLE_ID=""

# Any RTLume process that is not running from this run's scratch mount, i.e. someone else's.
other_rtlume_instances() {
  ps -eo pid,command | grep -E -i "RTLume\.app/Contents/MacOS/" | grep -v grep | grep -v -F "$SCRATCH" || true
}

# Ask the IDE this run launched to quit. SIGTERM, scoped to our own PID: the JVM's shutdown hook
# runs the IDE's normal shutdown (idea.log shows index dispose, then "IDE SHUTDOWN"). Not an
# AppleEvent `quit` by bundle id: the IDE answered that with -128 "user canceled" and, in 4 of 6
# smoke runs, never quit; it would also have reached any RTLume the user had open.
request_quit() {
  kill -TERM "$APP_PID" 2>/dev/null || true
}

cleanup() {
  trap - EXIT INT TERM
  # D: check 1 can time out (and fail/exit) before APP_PID is ever assigned, leaving a launched
  # IDE process that this cleanup would otherwise never find. Re-derive it from $APP, which is
  # unique to this run's scratch mount, so this only ever matches our own process.
  if [ -z "$APP_PID" ] && [ -n "${APP:-}" ] && [ -n "${EXECUTABLE:-}" ]; then
    APP_PID="$(pgrep -f "$APP/Contents/MacOS/" 2>/dev/null | head -1)"
  fi
  # Quit the IDE if it is still running, then wait (bounded) for its whole process tree
  # (including slang-server) to exit before touching the mount/scratch dir underneath it.
  if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
    request_quit
    "$TIMEOUT_BIN" 120 bash -c "while kill -0 $APP_PID 2>/dev/null; do sleep 1; done" || true
    if kill -0 "$APP_PID" 2>/dev/null; then
      echo "smoke-ide: cleanup: $APP_PID still alive 120s after TERM, sending TERM to its tree, then KILL"
      pkill -TERM -P "$APP_PID" 2>/dev/null || true
      kill -TERM "$APP_PID" 2>/dev/null || true
      sleep 2
      pkill -KILL -P "$APP_PID" 2>/dev/null || true
      kill -KILL "$APP_PID" 2>/dev/null || true
    fi
  fi
  if [ "$MOUNTED" = "1" ]; then
    hdiutil detach -force "$MNT" >/dev/null 2>&1 || true
  fi
  if [ "$KEEP_SCRATCH" = "1" ]; then
    echo "smoke-ide: SMOKE_KEEP_SCRATCH=1, keeping $SCRATCH"
  else
    rm -rf "$SCRATCH"
  fi
}
trap cleanup EXIT INT TERM

mkdir -p "$PROJECT" "$CONFIG_DIR" "$SYSTEM_DIR" "$LOGS_DIR" "$MNT"

# ---- snapshot the user's real RTLume directories (must not change) --------------------------
REAL_SUPPORT="$HOME/Library/Application Support/RTLume"
REAL_CACHES="$HOME/Library/Caches/RTLume"
REAL_LOGS="$HOME/Library/Logs/RTLume"
snapshot_real_dirs() {
  for d in "$REAL_SUPPORT" "$REAL_CACHES" "$REAL_LOGS"; do
    if [ -e "$d" ]; then
      stat -f "%Sm %N" "$d"
    else
      echo "(absent) $d"
    fi
  done
}
echo "smoke-ide: real RTLume dirs before run:"
REAL_DIRS_BEFORE="$(snapshot_real_dirs)"
echo "$REAL_DIRS_BEFORE"
# The top-level mtimes above miss writes into an existing subdirectory; check 11 also looks for
# anything under the real dirs that is newer than this marker.
REAL_DIRS_MARKER="$SCRATCH/real-dirs.marker"
touch "$REAL_DIRS_MARKER"

# ---- guard: refuse to run if another RTLume instance is already running -----------------------
# The user's own session writes into the real RTLume directories (at least discovery/<pid>.json),
# which check 11 would then report as this run's doing. Nothing under $SCRATCH can match yet (we
# have not launched anything), so any hit here is necessarily someone else's instance; check
# before mounting the .dmg so a blocked run leaves nothing attached.
OTHER_RTLUME="$(other_rtlume_instances)"
if [ -n "$OTHER_RTLUME" ]; then
  echo "smoke-ide: refusing to run -- another RTLume instance appears to be running already:" >&2
  echo "$OTHER_RTLUME" >&2
  echo "smoke-ide: quit it first, then re-run (it would write into the real RTLume directories" >&2
  echo "smoke-ide: that check 11 watches)" >&2
  exit 9
fi

# ---- detach any stray /Volumes/RTLume* mounts (they would make `open` resolve to the wrong
# app, e.g. a stale "RTLume 1") before attaching our own, scratch-mounted copy -----------------
for v in /Volumes/RTLume*; do
  [ -d "$v" ] || continue
  hdiutil detach -force "$v" >/dev/null 2>&1 || true
done

if ! hdiutil attach -nobrowse -readonly -mountpoint "$MNT" "$DMG" >/dev/null; then
  fail 0 "hdiutil attach $DMG failed"
  echo; echo "smoke-ide: $PASS_COUNT passed, $FAIL_COUNT failed"; exit 9
fi
MOUNTED=1

APP="$(ls -d "$MNT"/*.app 2>/dev/null | head -1)"
if [ -z "$APP" ] || [ ! -d "$APP" ]; then
  fail 0 "no .app bundle found at top level of $MNT"
  echo; echo "smoke-ide: $PASS_COUNT passed, $FAIL_COUNT failed"; exit 9
fi
echo "smoke-ide: app = $APP"

BUNDLE_ID="$(/usr/libexec/PlistBuddy -c "Print :CFBundleIdentifier" "$APP/Contents/Info.plist" 2>/dev/null)"
EXECUTABLE="$(/usr/libexec/PlistBuddy -c "Print :CFBundleExecutable" "$APP/Contents/Info.plist" 2>/dev/null)"
if [ -z "$BUNDLE_ID" ] || [ -z "$EXECUTABLE" ]; then
  fail 0 "could not read CFBundleIdentifier/CFBundleExecutable from $APP/Contents/Info.plist"
  echo; echo "smoke-ide: $PASS_COUNT passed, $FAIL_COUNT failed"; exit 9
fi
echo "smoke-ide: bundle id = $BUNDLE_ID, executable = $EXECUTABLE"

SLANG_SERVER="$APP/Contents/third-party-plugins/rtlume/bin/slang-server"
VERIBLE_FORMAT="$APP/Contents/third-party-plugins/rtlume/bin/verible-verilog-format"

# ---- stage a writable copy of the fixture project (the app is read-only from the mount) -----
cp -R "$SMOKE_DIR/project/." "$PROJECT/"
mkdir -p "$PROJECT/.idea"
cat > "$PROJECT/.idea/workspace.xml" <<XML
<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="RtlumeProjectSettings">
    <option name="compilationSource" value="TOP_FILE" />
    <option name="topFile" value="counter.sv" />
  </component>
</project>
XML

# ---- isolated vmoptions (RTLUME_VM_OPTIONS, see the header comment on why this only needs
# the overrides, not a copy of the dist file) --------------------------------------------------
cat > "$VMOPTS_FILE" <<VMOPTS
-Didea.config.path=$CONFIG_DIR
-Didea.system.path=$SYSTEM_DIR
-Didea.plugins.path=$CONFIG_DIR/plugins
-Didea.log.path=$LOGS_DIR
-Didea.trust.all.projects=true
-Didea.initially.ask.config=never
-Didea.log.debug.categories=#com.intellij.platform.lsp.impl.logging.LanguageServiceLoggerService,#com.intellij.platform.lsp
VMOPTS
export RTLUME_VM_OPTIONS="$VMOPTS_FILE"

wait_for_log() {
  # wait_for_log <seconds> <grep-pattern> <log-file> -- bounded poll, no unbounded loop.
  local secs="$1" pattern="$2" file="$3"
  "$TIMEOUT_BIN" "$secs" bash -c "until [ -f '$file' ] && grep -Eq '$pattern' '$file' 2>/dev/null; do sleep 2; done"
}

# ---- launch: open the project folder AND the deliberately-broken file in one shot. The
# platform's CommandLineProcessor (processExternalCommandLine) treats each positional arg as
# either a project directory or a file to open in whatever project is/becomes current, so
# passing the folder then the file opens the folder as a project and the file as an editor
# tab in it -- confirmed against this exact app by grepping
# platform-impl/src/com/intellij/ide/CommandLineProcessor.kt (doOpenFile /
# processExternalCommandLine) at dev time; verified end to end below by the LSP-start check,
# which only fires once a .sv file is actually open in an editor. -----------------------------
open -n -a "$APP" --args "$PROJECT" "$PROJECT/bad.sv"

# ---- find the IDE's own process (not `open`, which exits immediately) -----------------------
if ! wait_for_log 60 "AppStarter - args:" "$IDE_LOG"; then
  fail 1 "IDE did not start (no 'AppStarter - args:' line in $IDE_LOG within 60s)"
  echo; echo "smoke-ide: $PASS_COUNT passed, $FAIL_COUNT failed"; exit 9
fi
APP_PID="$(pgrep -f "$APP/Contents/MacOS/$EXECUTABLE" | head -1)"
if [ -z "$APP_PID" ]; then
  fail 1 "IDE logged startup but no process found for $APP/Contents/MacOS/$EXECUTABLE"
else
  pass 1 "IDE started (pid $APP_PID), $IDE_LOG has 'AppStarter - args:'"
fi

# ---- check 2: project opened -----------------------------------------------------------------
if wait_for_log 120 "Project model for project .* updated to version 1" "$IDE_LOG"; then
  pass 2 "project opened (WorkspaceModelImpl 'updated to version 1')"
else
  fail 2 "no 'Project model for project ... updated to version 1' in $IDE_LOG within 120s"
fi

# ---- check 3: RTLume plugin loaded -------------------------------------------------------
# "Loaded bundled plugins:" (PluginDescriptorLoader.kt:546) turned out, against the real .dmg,
# to list only platform-bundled plugins -- RTLume ships under Contents/third-party-plugins/,
# a separate mechanism, and does not appear on that line. Use the LSP client descriptor's own
# "Rtlume" name instead (dev.rtlume.lsp.RtlumeLspClientDescriptor, logged by LspClientImpl/
# LspClientDescriptor whenever the LSP starts, which check 4 already waits for) plus a direct
# check that the plugin jar the .dmg staged is present on disk under the app we launched.
if ls "$APP/Contents/third-party-plugins/rtlume/lib"/plugin-*.jar >/dev/null 2>&1; then
  pass 3a "RTLume plugin jar present under $APP/Contents/third-party-plugins/rtlume/lib"
else
  fail 3a "no plugin-*.jar under $APP/Contents/third-party-plugins/rtlume/lib"
fi

# ---- check 4: LSP started from the bundled path ----------------------------------------------
# Since M10 RtlumeLspClientDescriptor logs "starting LSP server (position transcoding): <cmd>";
# the optional group also matches the platform's default "starting LSP server: <cmd>" wording.
if wait_for_log 120 "starting LSP server( \(position transcoding\))?: .*third-party-plugins/rtlume/bin/slang-server" "$IDE_LOG"; then
  pass 4 "LSP started from bundled path (idea.log)"
  pass 3b "RTLume plugin loaded (its LspClientDescriptor started the LSP server)"
else
  fail 4 "no 'starting LSP server[ (position transcoding)]: .../third-party-plugins/rtlume/bin/slang-server' in $IDE_LOG within 120s"
  fail 3b "cannot confirm RTLume plugin loaded (LSP never started)"
fi

# ---- check 5: slang-server is really running, as a child of the IDE process -----------------
SLANG_PID=""
if [ -n "$APP_PID" ]; then
  SLANG_PID="$(pgrep -P "$APP_PID" -f "$SLANG_SERVER" | head -1)"
  if [ -z "$SLANG_PID" ]; then
    # LSP client processes are launched via a coroutine/process handle that may not be a
    # direct child of the main IDE process on macOS (JBR forks through a helper); fall back
    # to matching the full command line anywhere in the process tree.
    SLANG_PID="$(pgrep -f "$SLANG_SERVER" | head -1)"
  fi
fi
if [ -n "$SLANG_PID" ]; then
  pass 5 "slang-server running (pid $SLANG_PID, $SLANG_SERVER)"
else
  fail 5 "no running process matching $SLANG_SERVER"
fi

# ---- check 6: LSP published non-empty diagnostics for bad.sv ---------------------------------
LSP_LOG_DIR="$LOGS_DIR/language-services"
DIAG_FOUND=0
if [ -d "$LSP_LOG_DIR" ]; then
  DEADLINE=$(( $(date +%s) + 120 ))
  while [ "$(date +%s)" -lt "$DEADLINE" ]; do
    if ls "$LSP_LOG_DIR"/*.log >/dev/null 2>&1 && grep -l "publishDiagnostics" "$LSP_LOG_DIR"/*.log >/dev/null 2>&1; then
      MATCH_FILE="$(grep -l "publishDiagnostics" "$LSP_LOG_DIR"/*.log | head -1)"
      if grep -q "bad.sv" "$MATCH_FILE" && python3 - "$MATCH_FILE" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
ok = False
for m in re.finditer(r'"method":"textDocument/publishDiagnostics".*?"diagnostics":\[(.*?)\]', text):
    if m.group(1).strip():
        ok = True
        break
sys.exit(0 if ok else 1)
PY
      then
        DIAG_FOUND=1
        break
      fi
    fi
    sleep 2
  done
fi
if [ "$DIAG_FOUND" = "1" ]; then
  pass 6 "non-empty textDocument/publishDiagnostics seen for bad.sv in $LSP_LOG_DIR"
else
  fail 6 "no non-empty textDocument/publishDiagnostics for bad.sv found under $LSP_LOG_DIR within 120s"
fi

# ---- quit the GUI before running the CLI formatter (the IDE is single-instance; the CLI
# `format` starter needs to run standalone) -----------------------------------------------------
# 120s, not 60s: an empirical run against this exact .dmg took ~70-90s to fully shut down
# (VFS disconnect + index dispose on a freshly-indexed scratch project), so 60s produced a
# false FAIL 7 even though the IDE was shutting down cleanly the whole time.
if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
  request_quit
  "$TIMEOUT_BIN" 120 bash -c "while kill -0 $APP_PID 2>/dev/null; do sleep 1; done" || true
fi
if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
  fail 7 "IDE did not quit within 120s of SIGTERM"
  pkill -TERM -P "$APP_PID" 2>/dev/null || true
  kill -TERM "$APP_PID" 2>/dev/null || true
  sleep 2
else
  pass 7 "IDE quit cleanly"
fi
APP_PID=""

# ---- check 8/9: formatting via the platform's `format` CLI starter (RtlumeFormattingService,
# which shells out to verible-verilog-format -- FormatterStarter.kt's dry-run mode prints
# "Needs reformatting" / "Formatted well" per file, see FileSetCodeStyleProcessor.kt) ----------
# -allowDefaults is required or FileSetCodeStyleProcessor.processVirtualFile finds no
# primaryCodeStyle/projectSettings/defaultCodeStyle for a file outside any open project and
# prints "No style for ..., skipping..." without ever calling into RtlumeFormattingService
# (confirmed empirically: without this flag both checks below silently report "well formed"
# with that skip message -- see FormatterStarter.kt's "-allowDefaults" -> allowFactoryDefaults()
# and FileSetCodeStyleProcessor.kt:202).
#
# NOT using `-d` (dry run): empirically, against this exact .dmg, `-d` always reports
# "Formatted well" for BOTH fixtures, formatted and not -- FileSetFormatValidator.
# processFileInternal (FileSetCodeStyleProcessor.kt:127-151) runs CodeStyleManager.reformatText
# synchronously against a disconnected, non-physical PsiFile copy it builds itself
# (createPsiCopy, name "a.sv", no real VirtualFile/Document), and RtlumeFormattingService is an
# AsyncDocumentFormattingService -- its FormattingTask dispatch appears to silently no-op
# against that disconnected copy instead of actually invoking verible (confirmed by running the
# same command WITHOUT `-d`, on a throwaway writable copy of the exact same fixture: verible DID
# run and reformatted it, byte-for-byte matching dev/smoke/format/formatted.sv). So this check
# instead runs the real (non-dry) `format` command against throwaway copies and diffs the
# result -- this exercises the identical RtlumeFormattingService/verible code path, just via the
# write path instead of the broken dry-run path, and needs no changes to plugin/ or product/.
FORMAT_UNFORMATTED_COPY="$SCRATCH/unformatted.sv"
cp "$SMOKE_DIR/format/unformatted.sv" "$FORMAT_UNFORMATTED_COPY"
FORMAT_LOG="$SCRATCH/format.log"
"$TIMEOUT_BIN" 90 "$APP/Contents/MacOS/$EXECUTABLE" format -allowDefaults "$FORMAT_UNFORMATTED_COPY" > "$FORMAT_LOG" 2>&1
if grep -q "OK" "$FORMAT_LOG" && ! diff -q "$FORMAT_UNFORMATTED_COPY" "$SMOKE_DIR/format/unformatted.sv" >/dev/null; then
  pass 8 "format correctly reformats a copy of dev/smoke/format/unformatted.sv (verible ran; content changed)"
else
  fail 8 "format did not change dev/smoke/format/unformatted.sv's content, or reported an error ($FORMAT_LOG)"
fi

FORMAT_FORMATTED_COPY="$SCRATCH/formatted.sv"
cp "$SMOKE_DIR/format/formatted.sv" "$FORMAT_FORMATTED_COPY"
FORMAT_LOG_OK="$SCRATCH/format-ok.log"
"$TIMEOUT_BIN" 90 "$APP/Contents/MacOS/$EXECUTABLE" format -allowDefaults "$FORMAT_FORMATTED_COPY" > "$FORMAT_LOG_OK" 2>&1
if grep -q "OK" "$FORMAT_LOG_OK" && diff -q "$FORMAT_FORMATTED_COPY" "$SMOKE_DIR/format/formatted.sv" >/dev/null; then
  pass 9 "format leaves an already verible-formatted copy of dev/smoke/format/formatted.sv unchanged"
else
  fail 9 "format changed dev/smoke/format/formatted.sv's content, or reported an error ($FORMAT_LOG_OK)"
fi

# Detach the mount now, right after the last use of the .app -- not in the trap, so the
# "leftover mount" residue check below reflects the real end state instead of always firing
# (the trap only runs after the whole script body, i.e. after that check has already printed).
if [ "$MOUNTED" = "1" ]; then
  if hdiutil detach -force "$MNT" >/dev/null 2>&1; then
    MOUNTED=0
  fi
fi

# ---- check 10: idea.log has no SEVERE lines outside the allowlist -----------------------------
ALLOWLIST="$SMOKE_DIR/severe-allowlist.txt"
SEVERE_LINES=()
while IFS= read -r line; do
  SEVERE_LINES+=("$line")
done < <(grep " SEVERE - " "$IDE_LOG" 2>/dev/null || true)
UNMATCHED=()
for line in ${SEVERE_LINES[@]+"${SEVERE_LINES[@]}"}; do
  matched=0
  while IFS= read -r pat; do
    case "$pat" in
      ""|"#"*) continue ;;
    esac
    case "$line" in
      *"$pat"*) matched=1; break ;;
    esac
  done < "$ALLOWLIST"
  if [ "$matched" = "0" ]; then
    UNMATCHED+=("$line")
  fi
done
if [ "${#UNMATCHED[@]}" -eq 0 ]; then
  pass 10 "no SEVERE lines outside $ALLOWLIST (${#SEVERE_LINES[@]} SEVERE line(s) total)"
else
  fail 10 "${#UNMATCHED[@]} SEVERE line(s) not covered by $ALLOWLIST:"
  for line in "${UNMATCHED[@]}"; do
    echo "        $line"
  done
fi

# ---- check 11/12/13: residue -- these must be real FAILs, not just printed warnings, or a
# regression here would never show up in the exit code or the PASS/FAIL summary ----------------
echo "smoke-ide: real RTLume dirs after run:"
REAL_DIRS_AFTER="$(snapshot_real_dirs)"
echo "$REAL_DIRS_AFTER"
# One write is expected and not configurable: DiscoveryService.kt:65 puts <pid>.json into
# PathManager.getCommonDataPath()/discovery, which is shared by all IDE instances and ignores
# idea.config.path, then deletes it on shutdown. Allow the directory's own mtime to change;
# a file left inside it still fails (the IDE did not shut down cleanly).
REAL_DIRS_NEWER=""
REAL_DIRS_FIND_ERRORS=""
for d in "$REAL_SUPPORT" "$REAL_CACHES" "$REAL_LOGS"; do
  [ -e "$d" ] || continue
  # A find that timed out (124) or hit an error printed only part of the tree, so an empty
  # result from it proves nothing; count it as a failure instead of filtering what it printed.
  FIND_OUT="$("$TIMEOUT_BIN" 60 find "$d" -newer "$REAL_DIRS_MARKER" -print 2>/dev/null)"
  FIND_RC=$?
  if [ "$FIND_RC" -ne 0 ]; then
    REAL_DIRS_FIND_ERRORS="$REAL_DIRS_FIND_ERRORS $d (exit $FIND_RC);"
    continue
  fi
  NEWER_IN_D="$(printf '%s\n' "$FIND_OUT" | grep -v -x -F "$REAL_SUPPORT/discovery" || true)"
  [ -n "$NEWER_IN_D" ] && REAL_DIRS_NEWER="$REAL_DIRS_NEWER$NEWER_IN_D
"
done
if [ "$REAL_DIRS_BEFORE" != "$REAL_DIRS_AFTER" ]; then
  fail 11 "user's real RTLume config/cache/log directories changed during the run"
elif [ -n "$REAL_DIRS_FIND_ERRORS" ]; then
  fail 11 "could not fully scan the user's real RTLume directories (124 = timed out):$REAL_DIRS_FIND_ERRORS"
elif [ -n "$REAL_DIRS_NEWER" ]; then
  fail 11 "files under the user's real RTLume directories were modified during the run (first 5):"
  echo "$REAL_DIRS_NEWER" | head -5
else
  pass 11 "user's real RTLume config/cache/log directories unchanged"
fi

LEFTOVER_PS="$(ps -eo pid,etime,command | grep -E -i "$SLANG_SERVER|$APP/Contents/MacOS/$EXECUTABLE" | grep -v grep || true)"
if [ -n "$LEFTOVER_PS" ]; then
  fail 12 "process(es) matching this run still alive:"
  echo "$LEFTOVER_PS"
else
  pass 12 "no process matching this run still alive"
fi

# Match this run's unique scratch dir name, not "rtlume" (an unrelated volume could contain
# that). Not $MNT either: hdiutil prints /private/var/..., while $SCRATCH was canonicalized to
# /var/..., so only an unanchored substring match on $MNT would work, which is easy to break.
LEFTOVER_MOUNT="$(hdiutil info 2>/dev/null | grep -F "$(basename "$SCRATCH")" || true)"
if [ -n "$LEFTOVER_MOUNT" ]; then
  fail 13 "hdiutil still reports this run's mount:"
  echo "$LEFTOVER_MOUNT"
else
  pass 13 "hdiutil reports no mount left from this run"
fi

echo
echo "smoke-ide: $PASS_COUNT passed, $FAIL_COUNT failed"
if [ "$FAIL_COUNT" -gt 0 ]; then
  echo "smoke-ide: FAILED: $FAIL_COUNT check(s)" >&2
  exit 9
fi
exit 0
