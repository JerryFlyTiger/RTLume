#!/bin/bash
# M7g-4: automated smoke test against a built RTLume linux-x64 .tar.gz. Linux port of
# dev/smoke-ide.sh (same 14 checks, same numbering), meant for the GitHub ubuntu-24.04 runner
# (.github/workflows/smoke-linux.yml). It needs a display: when DISPLAY is unset it re-executes
# itself once under `xvfb-run`.
#
# NOT VERIFIED BY A REAL RUN. Written on macOS, where only `bash -n` and shellcheck could be
# applied; the first real execution is the first CI run. Expect to fix small things then.
#
# Differences from dev/smoke-ide.sh:
#   - hdiutil mount            -> `tar xzf` into a scratch dir (ROOT=<scratch>/x/rtlume)
#   - Info.plist / `open -a`   -> fixed bin/rtlume, started directly in the background, PID from $!
#   - $APP/Contents/...        -> $ROOT/...
#   - check 13 (mount residue) -> extraction directory is really gone
#   - real dirs to protect (PathManager.platformPath, XDG branch, vendor dir "RTLume"):
#       config  ${XDG_CONFIG_HOME:-~/.config}/RTLume
#       system  ${XDG_CACHE_HOME:-~/.cache}/RTLume      (logs are <that>/<selector>/log)
#       data    ${XDG_DATA_HOME:-~/.local/share}/RTLume (plugins, and the shared discovery/ dir)
#     The vendor dir name is inferred from the macOS dir name "RTLume"; not confirmed on Linux.
#   - RTLUME_VM_OPTIONS: XPlatLauncher's default.rs get_user_vm_options_file() reads
#     <envVarBaseName>_VM_OPTIONS on every OS (not #[cfg]-gated), same as on macOS.
#
# Usage: dev/smoke-ide-linux.sh <path-to-rtlume-*.tar.gz>
# Env:   SMOKE_KEEP_SCRATCH  1 to keep the scratch dir; default 0.
# Logs:  logs/smoke-linux-<ts>.log, plus (always) logs/smoke-linux-<ts>.scratch/ with a copy of
#        idea.log, language-services/ and the IDE's stdout, for artifact upload on failure.
set -u -o pipefail
umask 022

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SMOKE_DIR="$REPO_ROOT/dev/smoke"
LOG_DIR="$REPO_ROOT/logs"
KEEP_SCRATCH="${SMOKE_KEEP_SCRATCH:-0}"

case "$KEEP_SCRATCH" in
  0|1) ;;
  *) echo "smoke-ide-linux: SMOKE_KEEP_SCRATCH must be 0 or 1, got '$KEEP_SCRATCH'" >&2; exit 9 ;;
esac

TARBALL="${1:-}"
if [ -z "$TARBALL" ] || [ ! -f "$TARBALL" ]; then
  echo "usage: dev/smoke-ide-linux.sh <path-to-rtlume-*.tar.gz>" >&2
  exit 9
fi
case "$TARBALL" in /*) ;; *) TARBALL="$PWD/$TARBALL" ;; esac

TIMEOUT_BIN="$(command -v timeout || true)"
if [ -z "$TIMEOUT_BIN" ]; then
  echo "smoke-ide-linux: GNU timeout not found" >&2
  exit 9
fi

# ---- need a display: re-exec once under xvfb-run (it stops its own Xvfb when we exit) --------
if [ -z "${DISPLAY:-}" ]; then
  if [ -n "${SMOKE_UNDER_XVFB:-}" ]; then
    echo "smoke-ide-linux: DISPLAY still unset under xvfb-run" >&2
    exit 9
  fi
  if ! command -v xvfb-run >/dev/null 2>&1; then
    echo "smoke-ide-linux: DISPLAY unset and xvfb-run not found (apt-get install xvfb)" >&2
    exit 9
  fi
  SMOKE_UNDER_XVFB=1 exec xvfb-run -a -s "-screen 0 1600x1000x24" bash "$0" "$@"
fi

mkdir -p "$LOG_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
RUN_LOG="$LOG_DIR/smoke-linux-$STAMP.log"
KEEP_LOGS="$LOG_DIR/smoke-linux-$STAMP.scratch"
exec > >(tee "$RUN_LOG") 2>&1
echo "smoke-ide-linux: using $TARBALL (DISPLAY=$DISPLAY)"

PASS_COUNT=0
FAIL_COUNT=0
pass() { echo "PASS  $1: $2"; PASS_COUNT=$((PASS_COUNT + 1)); }
fail() { echo "FAIL  $1: $2"; FAIL_COUNT=$((FAIL_COUNT + 1)); }

# ---- scratch layout -------------------------------------------------------------------------
SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-smoke.XXXXXX")"
SCRATCH="$(cd "$SCRATCH" && pwd -P)"
EXTRACT="$SCRATCH/x"
ROOT="$EXTRACT/rtlume"
PROJECT="$SCRATCH/project"
CONFIG_DIR="$SCRATCH/config"
SYSTEM_DIR="$SCRATCH/system"
LOGS_DIR="$SCRATCH/logs"
VMOPTS_FILE="$SCRATCH/rtlume-smoke.vmoptions"
IDE_LOG="$LOGS_DIR/idea.log"
IDE_STDOUT="$SCRATCH/ide-stdout.log"
APP_PID=""
SELF_PID="$$"

request_quit() { kill -TERM "$APP_PID" 2>/dev/null || true; }

# Everything that runs from this run's extraction dir (and only that: the path is unique).
run_procs() { ps -eo pid,etime,command | grep -F "$ROOT/" | grep -v grep | grep -v "^ *$SELF_PID " || true; }

cleanup() {
  trap - EXIT INT TERM
  if [ -z "$APP_PID" ]; then
    APP_PID="$(pgrep -f "$ROOT/" 2>/dev/null | grep -v -x "$SELF_PID" | head -1 || true)"
  fi
  if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
    request_quit
    "$TIMEOUT_BIN" 120 bash -c "while kill -0 $APP_PID 2>/dev/null; do sleep 1; done" || true
    if kill -0 "$APP_PID" 2>/dev/null; then
      echo "smoke-ide-linux: cleanup: $APP_PID still alive 120s after TERM, sending TERM to its tree, then KILL"
      pkill -TERM -P "$APP_PID" 2>/dev/null || true
      kill -TERM "$APP_PID" 2>/dev/null || true
      sleep 2
      pkill -KILL -P "$APP_PID" 2>/dev/null || true
      kill -KILL "$APP_PID" 2>/dev/null || true
    fi
  fi
  # last resort: anything still running out of this run's unique extraction dir (e.g. slang-server)
  pkill -KILL -f "$ROOT/" 2>/dev/null || true
  # keep evidence for the CI artifact before the scratch dir goes away
  mkdir -p "$KEEP_LOGS"
  cp "$IDE_LOG" "$IDE_STDOUT" "$SCRATCH/format.log" "$SCRATCH/format-ok.log" "$KEEP_LOGS/" 2>/dev/null || true
  [ -d "$LOGS_DIR/language-services" ] && cp -R "$LOGS_DIR/language-services" "$KEEP_LOGS/" 2>/dev/null
  if [ "$KEEP_SCRATCH" = "1" ]; then
    echo "smoke-ide-linux: SMOKE_KEEP_SCRATCH=1, keeping $SCRATCH"
  else
    rm -rf "$SCRATCH"
  fi
}
# cleanup clears all three traps first, so it runs once; INT/TERM then exit with the usual 128+signal.
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

finish_early() {
  echo; echo "smoke-ide-linux: $PASS_COUNT passed, $FAIL_COUNT failed"; exit 9
}

mkdir -p "$PROJECT" "$CONFIG_DIR" "$SYSTEM_DIR" "$LOGS_DIR" "$EXTRACT"

# ---- snapshot the real RTLume directories (must not change) ---------------------------------
REAL_CONFIG="${XDG_CONFIG_HOME:-$HOME/.config}/RTLume"
REAL_CACHES="${XDG_CACHE_HOME:-$HOME/.cache}/RTLume"
REAL_DATA="${XDG_DATA_HOME:-$HOME/.local/share}/RTLume"
mtime_of() { stat -c '%y' "$1" 2>/dev/null || stat -f '%Sm' "$1"; }  # GNU first, BSD fallback
snapshot_real_dirs() {
  for d in "$REAL_CONFIG" "$REAL_CACHES" "$REAL_DATA"; do
    if [ -e "$d" ]; then echo "$(mtime_of "$d") $d"; else echo "(absent) $d"; fi
  done
}
echo "smoke-ide-linux: real RTLume dirs before run:"
REAL_DIRS_BEFORE="$(snapshot_real_dirs)"
echo "$REAL_DIRS_BEFORE"
REAL_DIRS_MARKER="$SCRATCH/real-dirs.marker"
touch "$REAL_DIRS_MARKER"

# ---- guard: refuse to run if another RTLume instance is already running ---------------------
OTHER_RTLUME="$(ps -eo pid,command | grep -E "/rtlume/(bin/rtlume|jbr/bin/java)" | grep -v grep | grep -v -F "$SCRATCH" || true)"
if [ -n "$OTHER_RTLUME" ]; then
  echo "smoke-ide-linux: refusing to run -- another RTLume instance appears to be running already:" >&2
  echo "$OTHER_RTLUME" >&2
  exit 9
fi

# ---- extract ---------------------------------------------------------------------------------
if ! tar -xzf "$TARBALL" -C "$EXTRACT"; then
  fail 0 "tar -xzf $TARBALL failed"
  finish_early
fi
if [ ! -x "$ROOT/bin/rtlume" ]; then
  fail 0 "$ROOT/bin/rtlume missing or not executable"
  finish_early
fi
echo "smoke-ide-linux: root = $ROOT"

SLANG_SERVER="$ROOT/third-party-plugins/rtlume/bin/slang-server"

# ---- stage a writable copy of the fixture project ---------------------------------------------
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

# ---- isolated vmoptions (appended after bin/rtlume64.vmoptions by XPlatLauncher) ------------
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
  local secs="$1" pattern="$2" file="$3"
  "$TIMEOUT_BIN" "$secs" bash -c "until [ -f '$file' ] && grep -Eq '$pattern' '$file' 2>/dev/null; do sleep 2; done"
}

# ---- launch: folder and the broken file in one shot (see dev/smoke-ide.sh for why) -----------
"$ROOT/bin/rtlume" "$PROJECT" "$PROJECT/bad.sv" > "$IDE_STDOUT" 2>&1 &
APP_PID=$!

# ---- check 1 ----------------------------------------------------------------------------------
if ! wait_for_log 60 "AppStarter - args:" "$IDE_LOG"; then
  fail 1 "IDE did not start (no 'AppStarter - args:' line in $IDE_LOG within 60s)"
  tail -20 "$IDE_STDOUT" 2>/dev/null
  finish_early
fi
if kill -0 "$APP_PID" 2>/dev/null; then
  pass 1 "IDE started (pid $APP_PID), $IDE_LOG has 'AppStarter - args:'"
else
  fail 1 "IDE logged startup but pid $APP_PID is gone"
  APP_PID=""
fi

# ---- check 2 ----------------------------------------------------------------------------------
if wait_for_log 120 "Project model for project .* updated to version 1" "$IDE_LOG"; then
  pass 2 "project opened (WorkspaceModelImpl 'updated to version 1')"
else
  fail 2 "no 'Project model for project ... updated to version 1' in $IDE_LOG within 120s"
fi

# ---- check 3a/3b -------------------------------------------------------------------------------
if ls "$ROOT/third-party-plugins/rtlume/lib"/plugin-*.jar >/dev/null 2>&1; then
  pass 3a "RTLume plugin jar present under $ROOT/third-party-plugins/rtlume/lib"
else
  fail 3a "no plugin-*.jar under $ROOT/third-party-plugins/rtlume/lib"
fi

# ---- check 4 -----------------------------------------------------------------------------------
# Since M10 RtlumeLspClientDescriptor logs "starting LSP server (position transcoding): <cmd>";
# the optional group also matches the platform's default "starting LSP server: <cmd>" wording.
if wait_for_log 120 "starting LSP server( \(position transcoding\))?: .*third-party-plugins/rtlume/bin/slang-server" "$IDE_LOG"; then
  pass 4 "LSP started from bundled path (idea.log)"
  pass 3b "RTLume plugin loaded (its LspClientDescriptor started the LSP server)"
else
  fail 4 "no 'starting LSP server[ (position transcoding)]: .../third-party-plugins/rtlume/bin/slang-server' in $IDE_LOG within 120s"
  fail 3b "cannot confirm RTLume plugin loaded (LSP never started)"
fi

# ---- check 5 -----------------------------------------------------------------------------------
SLANG_PID=""
if [ -n "$APP_PID" ]; then
  SLANG_PID="$(pgrep -P "$APP_PID" -f "$SLANG_SERVER" | head -1)"
  [ -z "$SLANG_PID" ] && SLANG_PID="$(pgrep -f "$SLANG_SERVER" | head -1)"
fi
if [ -n "$SLANG_PID" ]; then
  pass 5 "slang-server running (pid $SLANG_PID, $SLANG_SERVER)"
else
  fail 5 "no running process matching $SLANG_SERVER"
fi

# ---- check 6 -----------------------------------------------------------------------------------
LSP_LOG_DIR="$LOGS_DIR/language-services"
DIAG_FOUND=0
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
if [ "$DIAG_FOUND" = "1" ]; then
  pass 6 "non-empty textDocument/publishDiagnostics seen for bad.sv in $LSP_LOG_DIR"
else
  fail 6 "no non-empty textDocument/publishDiagnostics for bad.sv found under $LSP_LOG_DIR within 120s"
fi

# ---- check 7: quit the GUI before running the CLI formatter -----------------------------------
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

# ---- check 8/9: `format` CLI starter, non-dry-run on throwaway copies (rationale in
# dev/smoke-ide.sh). Runs under the same Xvfb display; the starter is headless but the JBR/AWT
# init does not hurt with one available. -----------------------------------------------------------
FORMAT_UNFORMATTED_COPY="$SCRATCH/unformatted.sv"
cp "$SMOKE_DIR/format/unformatted.sv" "$FORMAT_UNFORMATTED_COPY"
FORMAT_LOG="$SCRATCH/format.log"
"$TIMEOUT_BIN" 90 "$ROOT/bin/rtlume" format -allowDefaults "$FORMAT_UNFORMATTED_COPY" > "$FORMAT_LOG" 2>&1
if grep -q "OK" "$FORMAT_LOG" && ! diff -q "$FORMAT_UNFORMATTED_COPY" "$SMOKE_DIR/format/unformatted.sv" >/dev/null; then
  pass 8 "format correctly reformats a copy of dev/smoke/format/unformatted.sv (verible ran; content changed)"
else
  fail 8 "format did not change dev/smoke/format/unformatted.sv's content, or reported an error ($FORMAT_LOG)"
fi

FORMAT_FORMATTED_COPY="$SCRATCH/formatted.sv"
cp "$SMOKE_DIR/format/formatted.sv" "$FORMAT_FORMATTED_COPY"
FORMAT_LOG_OK="$SCRATCH/format-ok.log"
"$TIMEOUT_BIN" 90 "$ROOT/bin/rtlume" format -allowDefaults "$FORMAT_FORMATTED_COPY" > "$FORMAT_LOG_OK" 2>&1
if grep -q "OK" "$FORMAT_LOG_OK" && diff -q "$FORMAT_FORMATTED_COPY" "$SMOKE_DIR/format/formatted.sv" >/dev/null; then
  pass 9 "format leaves an already verible-formatted copy of dev/smoke/format/formatted.sv unchanged"
else
  fail 9 "format changed dev/smoke/format/formatted.sv's content, or reported an error ($FORMAT_LOG_OK)"
fi

# ---- check 10: SEVERE lines vs allowlist ------------------------------------------------------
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

# ---- check 11: real dirs untouched ---------------------------------------------------------------
echo "smoke-ide-linux: real RTLume dirs after run:"
REAL_DIRS_AFTER="$(snapshot_real_dirs)"
echo "$REAL_DIRS_AFTER"
# DiscoveryService writes <pid>.json into <common data path>/discovery (ignores idea.config.path)
# and deletes it on shutdown: allow that directory's own mtime to change, not a file left in it.
# On a clean runner $REAL_DATA itself is created by this run (PathManager.getCommonDataPath()), so
# its own entry is allowed too. Only these two entries are exempt: find prints every path under
# discovery/ separately, so a file left there (or any other new file under $REAL_DATA) still fails.
REAL_DIRS_NEWER=""
REAL_DIRS_FIND_ERRORS=""
for d in "$REAL_CONFIG" "$REAL_CACHES" "$REAL_DATA"; do
  [ -e "$d" ] || continue
  FIND_OUT="$("$TIMEOUT_BIN" 60 find "$d" -newer "$REAL_DIRS_MARKER" -print 2>/dev/null)"
  FIND_RC=$?
  if [ "$FIND_RC" -ne 0 ]; then
    REAL_DIRS_FIND_ERRORS="$REAL_DIRS_FIND_ERRORS $d (exit $FIND_RC);"
    continue
  fi
  NEWER_IN_D="$(printf '%s\n' "$FIND_OUT" | grep -v -x -F -e "$REAL_DATA" -e "$REAL_DATA/discovery" || true)"
  [ -n "$NEWER_IN_D" ] && REAL_DIRS_NEWER="$REAL_DIRS_NEWER$NEWER_IN_D
"
done
# the shared data dir's own mtime moves when discovery/ is created for the first time
REAL_BEFORE_NO_DATA="$(printf '%s\n' "$REAL_DIRS_BEFORE" | grep -v -F " $REAL_DATA" || true)"
REAL_AFTER_NO_DATA="$(printf '%s\n' "$REAL_DIRS_AFTER" | grep -v -F " $REAL_DATA" || true)"
if [ "$REAL_BEFORE_NO_DATA" != "$REAL_AFTER_NO_DATA" ]; then
  fail 11 "user's real RTLume config/cache directories changed during the run"
elif [ -n "$REAL_DIRS_FIND_ERRORS" ]; then
  fail 11 "could not fully scan the real RTLume directories (124 = timed out):$REAL_DIRS_FIND_ERRORS"
elif [ -n "$REAL_DIRS_NEWER" ]; then
  fail 11 "files under the real RTLume directories were modified during the run (first 5):"
  echo "$REAL_DIRS_NEWER" | head -5
else
  pass 11 "real RTLume config/cache/data directories unchanged"
fi

# ---- check 12: no process left from this run -----------------------------------------------------
LEFTOVER_PS="$(run_procs)"
if [ -n "$LEFTOVER_PS" ]; then
  fail 12 "process(es) matching this run still alive:"
  echo "$LEFTOVER_PS"
else
  pass 12 "no process matching this run still alive"
fi

# ---- check 13: extraction dir is removed (it is not needed after the last use above) ---------------
rm -rf "$EXTRACT"
if [ -e "$EXTRACT" ]; then
  fail 13 "extraction dir $EXTRACT still exists after rm -rf"
else
  pass 13 "extraction dir removed"
fi

echo
echo "smoke-ide-linux: $PASS_COUNT passed, $FAIL_COUNT failed"
if [ "$FAIL_COUNT" -gt 0 ]; then
  echo "smoke-ide-linux: FAILED: $FAIL_COUNT check(s)" >&2
  exit 9
fi
exit 0
