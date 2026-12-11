#!/bin/bash
# Self-test for dev/check-linux-tarball.sh: builds fake tarballs (tiny real-ELF-header files, no
# real binaries) and checks the exit code of the checker for one passing and several broken shapes.
# Usage: dev/check-linux-tarball.test.sh
set -u -o pipefail
# Cases inherit the environment; only the repo-LICENSE-missing case sets this on purpose.
unset RTLUME_REPO_ROOT

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/check-linux-tarball.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rtlume-tarcheck-test.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
trap 'rm -rf "$WORK"; exit 130' INT
trap 'rm -rf "$WORK"; exit 143' TERM

# mode: ok | no-license | no-exec | bad-root | aarch64 | bad-os | fsnotifier-arm | java-arm |
#       bad-launcher | bad-javapath | no-bundled | mac-residue | no-plugin-jar | no-theme-jar | empty-lib |
#       no-fsnotifier | sh-not-exec | empty-license | empty-surfer-license |
#       no-rtlume-license | bad-rtlume-license | empty-rtlume-license |
#       nosurfer=<file name under surfer/> (that one file missing)
make_tar() {
  RTLUME_TEST_REPO_ROOT="$HERE/.." python3 - "$1" "$2" <<'PY'
import io, json, os, struct, sys, tarfile
out, mode = sys.argv[1], sys.argv[2]
# the checker compares against the repo LICENSE when it exists, so the fixture carries the real one
with open(os.path.join(os.environ["RTLUME_TEST_REPO_ROOT"], "LICENSE"), "rb") as fh:
    repo_license = fh.read()

def elf(machine):
    ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + bytes(8)
    return ident + struct.pack("<HHIQQQIHHHHHH", 2, machine, 1, 0, 64, 0, 0, 64, 56, 0, 64, 0, 0)

X86, ARM = 0x3E, 0xB7
root = "wrongname" if mode == "bad-root" else "rtlume"
files = {}  # relpath -> (bytes, mode)
def add(p, data, m=0o644): files[p] = (data, m)

arch_machine = ARM if mode == "aarch64" else X86
exe = 0o644 if mode == "no-exec" else 0o755
add("bin/rtlume", elf(arch_machine), 0o755)
if mode != "no-fsnotifier":
    add("bin/fsnotifier", elf(ARM if mode == "fsnotifier-arm" else X86), 0o755)
add("bin/rtlume.sh", b"#!/bin/sh\n", 0o644 if mode == "sh-not-exec" else 0o755)
add("bin/rtlume64.vmoptions", b"-Xmx1g\n")
add("bin/rtlume.png", b"png")
add("jbr/bin/java", elf(ARM if mode == "java-arm" else X86), 0o755)
if mode != "empty-lib":
    add("lib/app.jar", b"jar")
if mode != "no-plugin-jar":
    add("third-party-plugins/rtlume/lib/plugin-0.1.jar", b"jar")
if mode != "no-theme-jar":
    add("third-party-plugins/one-dark-theme/lib/one-dark.jar", b"jar")
if mode == "mac-residue":
    add("Contents/Info.plist", b"<plist/>")
for n in ("slang-server", "verible-verilog-format", "verible-verilog-lint"):
    add("third-party-plugins/rtlume/bin/" + n, elf(X86), exe)
lic = ["intellij-community-LICENSE.txt", "intellij-community-NOTICE.txt", "one-dark-theme-LICENSE.txt",
       "slang-server-LICENSE.txt", "slang-server-THIRD-PARTY.txt", "verible-LICENSE.txt", "verible-THIRD-PARTY.txt"]
for n in lic:
    if mode == "no-license" and n == "verible-LICENSE.txt":
        continue
    add("license/" + n, b"" if mode == "empty-license" and n == "verible-LICENSE.txt" else b"text\n")
for n in ("LICENSE-EUPL-1.2.txt", "THIRD-PARTY-NOTICES.txt", "index.html", "surfer.js", "surfer_bg.wasm", "integration.js", "SOURCE.md", "SHA256SUMS"):
    if mode == "nosurfer=" + n:
        continue
    empty = mode == "empty-surfer-license" and n == "LICENSE-EUPL-1.2.txt"
    add("third-party-plugins/rtlume/surfer/" + n, b"" if empty else b"surfer\n")
if mode != "no-rtlume-license":
    add("third-party-plugins/rtlume/LICENSE", b"not the licence\n" if mode == "bad-rtlume-license" else (b"" if mode == "empty-rtlume-license" else repo_license))
osname = "macOS" if mode == "bad-os" else "Linux"
add("product-info.json", json.dumps({
    "name": "RTLume",
    "launch": [{"os": osname, "arch": "amd64", "launcherPath": "bin/wrong" if mode == "bad-launcher" else "bin/rtlume",
                "javaExecutablePath": "jbr/wrong/java" if mode == "bad-javapath" else "jbr/bin/java", "vmOptionsFilePath": "bin/rtlume64.vmoptions"}],
    "bundledPlugins": [] if mode == "no-bundled" else ["com.intellij.modules.platform"],
}).encode())

with tarfile.open(out, "w:gz") as tf:
    if mode == "empty-lib":
        d = tarfile.TarInfo(root + "/lib")
        d.type = tarfile.DIRTYPE
        d.mode = 0o755
        tf.addfile(d)
    for p, (data, m) in files.items():
        ti = tarfile.TarInfo(root + "/" + p)
        ti.size = len(data)
        ti.mode = m
        tf.addfile(ti, io.BytesIO(data))
PY
}

PASS=0
FAIL=0
# expect <name> <mode> <expected-exit> <pattern-in-output> [<expected-fail-count>]
# The pattern must name the specific check; the fail count (when given) proves nothing else went red.
expect() {
  local name="$1" mode="$2" want="$3" pat="$4" nfail="${5:-}"
  local tar="$WORK/$mode.tar.gz" log="$WORK/$mode.log"
  make_tar "$tar" "$mode" || { echo "FAIL  $name: could not build fixture"; FAIL=$((FAIL + 1)); return; }
  bash "$CHECK" "$tar" > "$log" 2>&1
  local rc=$?
  if [ "$rc" -eq "$want" ] && grep -Eq "$pat" "$log" \
     && { [ -z "$nfail" ] || grep -Eq " ${nfail} failed\$" "$log"; }; then
    echo "PASS  $name (exit $rc)"; PASS=$((PASS + 1))
  else
    echo "FAIL  $name: exit $rc (want $want, pattern '$pat', fail count '$nfail')"; grep '^FAIL' "$log" | head -5; tail -1 "$log"
    FAIL=$((FAIL + 1))
  fi
}

expect "all good"            ok         0 ' 0 failed$' 0
expect "missing license"     no-license 1 '^FAIL  license/verible-LICENSE.txt' 1
expect "bin without x bit"   no-exec    1 '^FAIL  no executable bit: third-party-plugins/rtlume/bin/slang-server' 3
expect "wrong root dir"      bad-root   1 '^FAIL  top-level entries' 2
expect "aarch64 ELF"         aarch64    1 '^FAIL  not ELF 64-bit x86-64: bin/rtlume ' 1
expect "product-info os"     bad-os     1 '^FAIL  product-info.json launch\[\] os/arch' 1
expect "fsnotifier aarch64"  fsnotifier-arm 1 '^FAIL  not ELF 64-bit x86-64: bin/fsnotifier' 1
expect "jbr java aarch64"    java-arm   1 '^FAIL  not ELF 64-bit x86-64: jbr/bin/java' 1
expect "launcherPath wrong"  bad-launcher 1 '^FAIL  product-info.json launcherPath' 1
expect "javaExecutablePath"  bad-javapath 1 '^FAIL  product-info.json javaExecutablePath' 1
expect "bundledPlugins empty" no-bundled 1 '^FAIL  product-info.json bundledPlugins' 1
expect "mac residue"         mac-residue 1 '^FAIL  macOS leftovers' 1
expect "no plugin jar"       no-plugin-jar 1 '^FAIL  missing: third-party-plugins/rtlume/lib/plugin-\*\.jar' 1
expect "no theme jar"        no-theme-jar 1 '^FAIL  missing: third-party-plugins/one-dark-theme/lib/\*\.jar' 1
expect "empty lib/"          empty-lib  1 '^FAIL  missing: lib/\*\.jar' 1
expect "no fsnotifier"       no-fsnotifier 1 '^FAIL  ELF check: bin/fsnotifier missing' 1
expect "rtlume.sh not exec"  sh-not-exec 1 '^FAIL  no executable bit: bin/rtlume\.sh' 1
expect "empty license file"  empty-license 1 '^FAIL  license/verible-LICENSE\.txt missing or empty' 1
for n in LICENSE-EUPL-1.2.txt THIRD-PARTY-NOTICES.txt index.html surfer.js surfer_bg.wasm integration.js SOURCE.md SHA256SUMS; do
  esc="${n//./\\.}"
  expect "surfer/$n missing" "nosurfer=$n" 1 "^FAIL  third-party-plugins/rtlume/surfer/$esc missing" 1
done
expect "empty surfer license" empty-surfer-license 1 '^FAIL  third-party-plugins/rtlume/surfer/LICENSE-EUPL-1\.2\.txt missing or empty' 1
expect "no rtlume LICENSE"   no-rtlume-license 1 '^FAIL  third-party-plugins/rtlume/LICENSE missing or empty' 1
expect "rtlume LICENSE differs" bad-rtlume-license 1 '^FAIL  third-party-plugins/rtlume/LICENSE differs from repo LICENSE' 1
expect "rtlume LICENSE empty" empty-rtlume-license 1 '^FAIL  third-party-plugins/rtlume/LICENSE missing or empty' 1
# repo LICENSE missing (checker pointed at an empty repo root) must FAIL, not skip the comparison
make_tar "$WORK/ok-nolic.tar.gz" ok && mkdir -p "$WORK/emptyrepo"
RTLUME_REPO_ROOT="$WORK/emptyrepo" bash "$CHECK" "$WORK/ok-nolic.tar.gz" > "$WORK/nolic.log" 2>&1; rc=$?
if [ "$rc" -eq 1 ] && grep -Eq '^FAIL  repo LICENSE missing: ' "$WORK/nolic.log" && grep -Eq ' 1 failed$' "$WORK/nolic.log"; then
  echo "PASS  repo LICENSE missing (exit $rc)"; PASS=$((PASS + 1))
else
  echo "FAIL  repo LICENSE missing: exit $rc"; grep '^FAIL' "$WORK/nolic.log" | head -5; tail -1 "$WORK/nolic.log"; FAIL=$((FAIL + 1))
fi

# usage errors
bash "$CHECK" >/dev/null 2>&1; rc=$?
if [ "$rc" -eq 2 ]; then echo "PASS  no argument (exit 2)"; PASS=$((PASS + 1)); else echo "FAIL  no argument: exit $rc"; FAIL=$((FAIL + 1)); fi
bash "$CHECK" "$WORK/does-not-exist.tar.gz" >/dev/null 2>&1; rc=$?
if [ "$rc" -eq 2 ]; then echo "PASS  missing file (exit 2)"; PASS=$((PASS + 1)); else echo "FAIL  missing file: exit $rc"; FAIL=$((FAIL + 1)); fi
echo "not a tar" > "$WORK/junk.tar.gz"
bash "$CHECK" "$WORK/junk.tar.gz" >/dev/null 2>&1; rc=$?
if [ "$rc" -eq 1 ]; then echo "PASS  non-gzip file (exit 1)"; PASS=$((PASS + 1)); else echo "FAIL  non-gzip file: exit $rc"; FAIL=$((FAIL + 1)); fi

echo
echo "check-linux-tarball.test: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
