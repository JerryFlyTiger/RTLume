#!/bin/bash
# dev/preflight-product.sh: statically verify, BEFORE any real build, everything the upstream
# IntelliJ build scripts require from product/ (RTLumeApplicationInfo.xml, the .iml module, the
# product plugin descriptor, brand images). Motivation (see PLAN.md M7b): the real build is
# fail-fast and reports one missing field at a time, and every check below is source-derived
# from the local clone's Kotlin (default $HOME/Developer/intellij-community, same default as
# dev/build-ide.sh:28 M7A_IC_ROOT), so it can all be verified without running bazel/gradle at
# all. Two rounds of the real build already died on exactly this class of mistake ('--' inside
# an XML comment; a missing build/@majorReleaseDate) -- this script exists to end that pattern.
#
# Checked out of RTLume/product/ (the source of truth), NOT <clone>/rtlume-ide/ -- the latter is
# only a copy dev/build-ide.sh's step 5 makes with `rm -rf` + `cp -R`. Checking the clone copy
# instead would silently pass on stale state after product/ changes but before a rebuild.
#
# This script is read-only: it never writes to product/ or to the clone.
#
# Usage: dev/preflight-product.sh   (no arguments; M7A_IC_ROOT overrides the clone path, same
# variable dev/build-ide.sh uses)
set -u -o pipefail

ROOT="${M7A_IC_ROOT:-$HOME/Developer/intellij-community}"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PRODUCT="$REPO_ROOT/product"
APPINFO="$PRODUCT/resources/idea/RTLumeApplicationInfo.xml"

PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0

pass() { echo "PASS  $1: $2"; PASS_COUNT=$((PASS_COUNT + 1)); }
fail() { echo "FAIL  $1: $2"; FAIL_COUNT=$((FAIL_COUNT + 1)); }
skip() { echo "SKIP  $1: $2"; SKIP_COUNT=$((SKIP_COUNT + 1)); }

# Runs a python3 check script (arguments after $2) that prints one message line to stdout and
# exits 0 (pass) / 2 (skip) / anything else (fail). Used for every check that needs real XML
# parsing instead of grep/sed against a namespaced document.
run_py() {
  local num="$1" desc="$2"
  shift 2
  local out rc
  out="$(python3 "$@" 2>&1)"
  rc=$?
  if [ "$rc" -eq 0 ]; then
    pass "$num" "$out"
  elif [ "$rc" -eq 2 ]; then
    skip "$num" "$out"
  else
    fail "$num" "${out:-$desc failed with no output (exit $rc)}"
  fi
}

if [ ! -e "$APPINFO" ]; then
  fail 1 "$APPINFO does not exist"
  fail 2 "$APPINFO does not exist"
  fail 3 "$APPINFO does not exist"
  fail 4 "$APPINFO does not exist"
  fail 5 "$APPINFO does not exist"
  fail 6 "$APPINFO does not exist"
  skip 7 "$APPINFO does not exist, cannot check version against platform snapshot"
else

# ---- check 1: <version> element with a 'major' attribute --------------------------------
# ApplicationInfoPropertiesImpl.kt:67-68 -- `root.getChild("version")!!` then
# `versionTag.getAttributeValue("major")!!`.
run_py 1 "version/@major present" - "$APPINFO" <<'PY'
import sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except Exception as e:
    print(f"cannot parse {path}: {e}")
    sys.exit(1)
version = root.find(f"{NS}version")
if version is None:
    print(f"<version> element missing in {path} (ApplicationInfoPropertiesImpl.kt:67)")
    sys.exit(1)
if version.get("major") is None:
    print(f"<version> is missing required 'major' attribute in {path} (ApplicationInfoPropertiesImpl.kt:68)")
    sys.exit(1)
print(f'<version major="{version.get("major")}"> present')
PY

# ---- check 2: <names> element with 'product' and 'script' attributes --------------------
# ApplicationInfoPropertiesImpl.kt:80-81 (shortProductName), :123 (launcherName = script!!).
run_py 2 "names/@product and names/@script present" - "$APPINFO" <<'PY'
import sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except Exception as e:
    print(f"cannot parse {path}: {e}")
    sys.exit(1)
names = root.find(f"{NS}names")
if names is None:
    print(f"<names> element missing in {path} (ApplicationInfoPropertiesImpl.kt:80-81,123)")
    sys.exit(1)
missing = [a for a in ("product", "script") if names.get(a) is None]
if missing:
    print(f"<names> is missing required attribute(s) {missing} in {path} (ApplicationInfoPropertiesImpl.kt:80-81,123)")
    sys.exit(1)
print(f'<names product="{names.get("product")}" script="{names.get("script")}"> present')
PY

# ---- check 3: <build> element with a 'number' attribute ---------------------------------
# ApplicationInfoPropertiesImpl.kt:82-83.
run_py 3 "build/@number present" - "$APPINFO" <<'PY'
import sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except Exception as e:
    print(f"cannot parse {path}: {e}")
    sys.exit(1)
build = root.find(f"{NS}build")
if build is None:
    print(f"<build> element missing in {path} (ApplicationInfoPropertiesImpl.kt:82-83)")
    sys.exit(1)
if build.get("number") is None:
    print(f"<build> is missing required 'number' attribute in {path} (ApplicationInfoPropertiesImpl.kt:82-83)")
    sys.exit(1)
print(f'<build number="{build.get("number")}"> present')
PY

# ---- check 4: build/@number must contain '-' --------------------------------------------
# ApplicationInfoPropertiesImpl.kt:84-96 -- without a '-', productCode stays null and
# `this.productCode = productCode!!` throws, unless ProductProperties sets a productCode
# (RTLume's RTLumeProperties.kt does not).
run_py 4 "build/@number contains '-'" - "$APPINFO" <<'PY'
import sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except Exception as e:
    print(f"cannot parse {path}: {e}")
    sys.exit(1)
build = root.find(f"{NS}build")
number = build.get("number") if build is not None else None
if number is None:
    print(f"build/@number missing, cannot check for '-' (ApplicationInfoPropertiesImpl.kt:84-96)")
    sys.exit(1)
if "-" not in number:
    print(f'build/@number="{number}" has no \'-\'; productCode!! throws unless ProductProperties sets '
          f'productCode (RTLume does not) (ApplicationInfoPropertiesImpl.kt:84-96)')
    sys.exit(1)
print(f'build/@number="{number}" contains \'-\'')
PY

# ---- check 5: <company> element with a 'name' attribute ---------------------------------
# ApplicationInfoPropertiesImpl.kt:124-125.
run_py 5 "company/@name present" - "$APPINFO" <<'PY'
import sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except Exception as e:
    print(f"cannot parse {path}: {e}")
    sys.exit(1)
company = root.find(f"{NS}company")
if company is None:
    print(f"<company> element missing in {path} (ApplicationInfoPropertiesImpl.kt:124-125)")
    sys.exit(1)
if company.get("name") is None:
    print(f"<company> is missing required 'name' attribute in {path} (ApplicationInfoPropertiesImpl.kt:124-125)")
    sys.exit(1)
print(f'<company name="{company.get("name")}"> present')
PY

# ---- check 6: majorReleaseDate required unless version/@eap="true" ----------------------
# ApplicationInfoPropertiesImpl.kt:113-116: `majorReleaseDate == null || majorReleaseDate.
# startsWith("__") -> error(...)`, guarded only by isEAP. Regression check for the exact bug
# fixed in e38aa9b (appinfo had no majorReleaseDate at all).
run_py 6 "build/@majorReleaseDate valid when not EAP" - "$APPINFO" <<'PY'
import datetime, sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except Exception as e:
    print(f"cannot parse {path}: {e}")
    sys.exit(1)
version = root.find(f"{NS}version")
eap = version.get("eap") if version is not None else None
# Kotlin's String.toBoolean() is java.lang.Boolean.parseBoolean: case-insensitive but it does
# NOT trim, so " true " is false upstream. No .strip() here on purpose -- stripping would make
# this check treat a padded value as EAP and waive majorReleaseDate that the build still demands.
if eap is not None and eap.lower() == "true":
    print('version/@eap="true", majorReleaseDate not required (ApplicationInfoPropertiesImpl.kt:113-116)')
    sys.exit(0)
build = root.find(f"{NS}build")
if build is None:
    print("<build> missing, cannot check majorReleaseDate (ApplicationInfoPropertiesImpl.kt:113-116)")
    sys.exit(1)
mrd = build.get("majorReleaseDate")
if mrd is None:
    print("build/@majorReleaseDate is missing and version/@eap is not \"true\" (ApplicationInfoPropertiesImpl.kt:113-116)")
    sys.exit(1)
if mrd.startswith("__"):
    print(f'build/@majorReleaseDate="{mrd}" starts with \'__\' (placeholder not filled in) (ApplicationInfoPropertiesImpl.kt:113-116)')
    sys.exit(1)
if not (len(mrd) == 8 and mrd.isdigit()):
    print(f'build/@majorReleaseDate="{mrd}" is not 8 digits (uuuuMMdd) (ApplicationInfoPropertiesImpl.kt:113-116)')
    sys.exit(1)
# 8 digits is not enough. formatMajorReleaseDate (ApplicationInfoPropertiesImpl.kt:265-279)
# parses the value with a uuuuMMdd DateTimeFormatter, and bad values split into two classes
# (both verified against openjdk 21, which is what the build runs on):
#   * month/day outside their own field range ("20261301", "20260132", "20260000") -> parse
#     throws. The catch block at :276 re-parses with a 12-char uuuuMMddHHmm pattern, and that
#     second parse sits *outside* the try, so the build dies on a bare DateTimeParseException
#     with no indication of which field was wrong.
#   * a day that does not exist in that month ("20260431", "20250229") -> the formatter uses
#     the default SMART resolver, so the parse SUCCEEDS, and :273 returns the raw string
#     unchanged. Nothing clamps it: the product ships a majorReleaseDate naming a date that
#     never existed, with no error anywhere.
# The second class is where this check is deliberately stricter than the build: upstream would
# accept it, but it is always a typo, and it is silent. Reject both here, with a message.
try:
    datetime.datetime.strptime(mrd, "%Y%m%d")
except ValueError:
    print(f'build/@majorReleaseDate="{mrd}" is 8 digits but not a real calendar date (uuuuMMdd). '
          f'The build either dies on an unguarded DateTimeParseException or, for a day that does '
          f'not exist in that month, accepts it silently and ships it verbatim '
          f'(ApplicationInfoPropertiesImpl.kt:265-279)')
    sys.exit(1)
print(f'build/@majorReleaseDate="{mrd}" is a valid 8-digit date')
PY

# ---- check 7: version major/minor must match the clone's platform snapshot --------------
# ApplicationInfoPropertiesImpl.kt:139-142 (computeAppInfoXml): check("$major$minor".
# removePrefix("20").take(snapshotBuildNumber.count()) == snapshotBuildNumber). Needs the
# clone's build.txt, so it is SKIPped (not PASS/FAIL) when the clone is not present.
if [ ! -d "$ROOT" ]; then
  skip 7 "clone not found at $ROOT (override with M7A_IC_ROOT) -- cannot check version against platform snapshot"
elif [ ! -f "$ROOT/build.txt" ]; then
  skip 7 "$ROOT/build.txt does not exist -- cannot check version against platform snapshot"
else
  run_py 7 "version major/minor match platform snapshot" - "$APPINFO" "$ROOT/build.txt" <<'PY'
import sys, xml.etree.ElementTree as ET
NS = "{http://jetbrains.org/intellij/schema/application-info}"
appinfo_path, build_txt_path = sys.argv[1], sys.argv[2]
try:
    root = ET.parse(appinfo_path).getroot()
except Exception as e:
    print(f"cannot parse {appinfo_path}: {e}")
    sys.exit(1)
version = root.find(f"{NS}version")
major = version.get("major") if version is not None else None
minor = version.get("minor") if version is not None else None
if major is None or minor is None:
    print("version/@major or version/@minor missing, cannot check against platform snapshot")
    sys.exit(1)
with open(build_txt_path) as f:
    snap = f.readline().strip().split(".")[0]
combined = (major + minor).removeprefix("20")[: len(snap)]
if combined != snap:
    print(f'major="{major}" minor="{minor}" -> "{major}{minor}".removePrefix("20")[:{len(snap)}]="{combined}" '
          f'!= platform snapshot "{snap}" (from {build_txt_path}); update RTLumeApplicationInfo.xml after a '
          f'clone version bump (ApplicationInfoPropertiesImpl.kt:139-142)')
    sys.exit(1)
print(f'major="{major}" minor="{minor}" matches platform snapshot "{snap}" (from {build_txt_path})')
PY
fi

fi # $APPINFO exists

# ---- check 8: product plugin descriptor exists -------------------------------------------
# productModuleLayout.kt:31-34: unconditional requireNotNull for either META-INF/plugin.xml or
# META-INF/${platformPrefix}Plugin.xml in the applicationInfoModule's sources, checked BEFORE
# getProductContentDescriptor() is read. platformPrefix ("RTLume") comes from
# product/build/src/RTLumeProperties.kt's init{} -- not hardcoded here beyond that filename
# pattern, so a platformPrefix rename would make this check (correctly) start failing too.
PLATFORM_PREFIX="$(sed -n 's/.*platformPrefix *= *"\([^"]*\)".*/\1/p' "$PRODUCT/build/src/RTLumeProperties.kt" 2>/dev/null | head -1)"
if [ -z "$PLATFORM_PREFIX" ]; then
  fail 8 "could not find platformPrefix assignment in $PRODUCT/build/src/RTLumeProperties.kt"
elif [ -e "$PRODUCT/resources/META-INF/plugin.xml" ] || [ -e "$PRODUCT/resources/META-INF/${PLATFORM_PREFIX}Plugin.xml" ]; then
  pass 8 "product plugin descriptor present (META-INF/plugin.xml or META-INF/${PLATFORM_PREFIX}Plugin.xml)"
else
  fail 8 "neither $PRODUCT/resources/META-INF/plugin.xml nor $PRODUCT/resources/META-INF/${PLATFORM_PREFIX}Plugin.xml exists (productModuleLayout.kt:31-34)"
fi

# ---- check 9: applicationInfoModule's .iml declares a SOURCE root containing idea/RTLumeApplicationInfo.xml
# applicationInfoModule ("dev.rtlume.ide", set in RTLumeProperties.kt's init{}) must resolve to a
# module whose source roots contain idea/${platformPrefix}ApplicationInfo.xml
# (ApplicationInfoPropertiesImpl.kt:253-260, findApplicationInfoInSources). Parses the .iml's XML
# instead of just checking the appinfo file exists, so a root move that leaves the file in place
# on disk but off the module's roots is still caught.
# It reads <sourceFolder>, NOT <content>: findApplicationInfoInSources walks module.sourceRoots,
# and a content root can be wider than the source roots inside it (PyCharm's ide-common is that
# shape). Right now the two happen to coincide in dev.rtlume.ide.iml; checking <content> would
# still pass today but would silently accept a file that JPS cannot see once they diverge.
APP_MODULE="$(sed -n 's/.*applicationInfoModule *= *"\([^"]*\)".*/\1/p' "$PRODUCT/build/src/RTLumeProperties.kt" 2>/dev/null | head -1)"
IML="$PRODUCT/${APP_MODULE}.iml"
if [ -z "$APP_MODULE" ]; then
  fail 9 "could not find applicationInfoModule assignment in $PRODUCT/build/src/RTLumeProperties.kt"
elif [ -z "$PLATFORM_PREFIX" ]; then
  fail 9 "platformPrefix unknown (check 8 failed), cannot compute idea/\${platformPrefix}ApplicationInfo.xml"
elif [ ! -e "$IML" ]; then
  fail 9 "$IML does not exist (module name is applicationInfoModule=\"$APP_MODULE\" from RTLumeProperties.kt)"
else
  run_py 9 "$IML declares a source root containing idea/${PLATFORM_PREFIX}ApplicationInfo.xml" - "$IML" "$PRODUCT" "$APP_MODULE" "$PLATFORM_PREFIX" <<'PY'
import sys, os, xml.etree.ElementTree as ET
iml_path, product_dir, app_module, platform_prefix = sys.argv[1:5]
try:
    root = ET.parse(iml_path).getroot()
except Exception as e:
    print(f"cannot parse {iml_path}: {e}")
    sys.exit(1)
module_dir = os.path.dirname(iml_path)
rel_target = f"idea/{platform_prefix}ApplicationInfo.xml"
found_roots = []
ok = False
for folder in root.iter("sourceFolder"):
    url = folder.get("url", "")
    if not url.startswith("file://$MODULE_DIR$"):
        continue
    root_rel = url[len("file://$MODULE_DIR$"):].lstrip("/")
    root_abs = os.path.normpath(os.path.join(module_dir, root_rel))
    found_roots.append(root_rel or ".")
    candidate = os.path.join(root_abs, rel_target)
    if os.path.exists(candidate):
        ok = True
if ok:
    print(f'{iml_path} source root(s) {found_roots} contain {rel_target}')
    sys.exit(0)
if not found_roots:
    print(f'{iml_path} declares no <sourceFolder> under $MODULE_DIR$, so module.sourceRoots is '
          f'empty and {rel_target} can never be found '
          f'(ApplicationInfoPropertiesImpl.kt:253-260, module "{app_module}")')
    sys.exit(1)
print(f'{iml_path} source root(s) {found_roots} do NOT contain {rel_target} '
      f'(ApplicationInfoPropertiesImpl.kt:253-260, module "{app_module}")')
sys.exit(1)
PY
fi

# ---- check 10: the four brand-image files, plus the images/ directory itself ------------
# ProductImageFiles.kt:134-149 / BuildTasksImpl.kt:554-555 (verifyThatProductImageFilesExist,
# called unconditionally from checkProductProperties, before compilation) -- required even for
# a Mac-only build. Moved here from dev/build-ide.sh, which used to run this same loop inline.
if [ ! -d "$PRODUCT/images" ]; then
  fail 10 "$PRODUCT/images does not exist (ProductImageFiles.kt:134-149, BuildTasksImpl.kt:554-555)"
else
  IMG_MISSING=""
  for f in \
    images/win/product.ico \
    images/mac/product.icns \
    images/mac/dmg_background.tiff \
    images/linux/product_128.png \
  ; do
    if [ ! -e "$PRODUCT/$f" ]; then
      IMG_MISSING="$IMG_MISSING $f"
    fi
  done
  if [ -z "$IMG_MISSING" ]; then
    pass 10 "all four brand-image files present under $PRODUCT/images"
  else
    fail 10 "missing:$IMG_MISSING under $PRODUCT (run: python3 dev/make-brand-images.py) (ProductImageFiles.kt:134-149, BuildTasksImpl.kt:554-555)"
  fi
fi

# ---- check 11: branding resource directory exists ----------------------------------------
# BuildTasksImpl.kt:557 (checkPaths(properties.brandingResourcePaths, ...)) -- RTLumeProperties
# points brandingResourcePaths at product/resources.
if [ -d "$PRODUCT/resources" ]; then
  pass 11 "$PRODUCT/resources exists (brandingResourcePaths)"
else
  fail 11 "$PRODUCT/resources does not exist (BuildTasksImpl.kt:557, brandingResourcePaths)"
fi

# ---- check 12: bundleIdentifier is set in the Mac customizer -----------------------------
# MacDistributionCustomizer.kt:328 declares `lateinit var bundleIdentifier: String`; leaving it
# unset throws UninitializedPropertyAccessException at build time. This is a WEAK check: it only
# greps for the assignment text in Kotlin source, it does not prove the assignment actually runs
# (e.g. it could be inside dead code or a conditional branch that is never taken).
if grep -q 'bundleIdentifier *= *"' "$PRODUCT/build/src/RTLumeProperties.kt" 2>/dev/null; then
  pass 12 "bundleIdentifier assignment found in $PRODUCT/build/src/RTLumeProperties.kt (MacDistributionCustomizer.kt:328; grep only, not proof it executes)"
else
  fail 12 "no 'bundleIdentifier = \"...\"' found in $PRODUCT/build/src/RTLumeProperties.kt (MacDistributionCustomizer.kt:328)"
fi

# ---- check 13: staging bundle path literal matches between RTLumeProperties.kt and build-ide.sh
# RTLumeProperties.kt's MacDistributionCustomizer.copyAdditionalFiles (M7c) reads the plugin +
# native-tool staging directory from a hardcoded communityHome.resolve("out/rtlume-bundle")
# literal, and dev/build-ide.sh must stage into that exact same path (via
# dev/stage-rtlume-bundle.sh) before the real build runs, or the packaged .dmg silently ships
# without the RTLume plugin. There is no shared constant for this string across the shell script
# and the Kotlin source, so this check exists purely to catch the two drifting.
#
# Extracts the literal from each file's non-comment lines rather than a plain grep across the
# whole file: both files also mention "out/rtlume-bundle" inside comments (this very check's own
# explanatory prose does too), so a plain grep would still PASS after only the comment is edited
# to match and the code is left drifting.
KT_FILE="$PRODUCT/build/src/RTLumeProperties.kt"
BUILD_IDE_SH="$REPO_ROOT/dev/build-ide.sh"
if [ ! -e "$KT_FILE" ]; then
  fail 13 "$KT_FILE does not exist"
elif [ ! -e "$BUILD_IDE_SH" ]; then
  fail 13 "$BUILD_IDE_SH does not exist, cannot check it stages into the same path"
else
  run_py 13 "staging bundle path literal matches between RTLumeProperties.kt and build-ide.sh" - "$KT_FILE" "$BUILD_IDE_SH" <<'PY'
import re, sys

def strip_kotlin_comments(text):
    # Character-level scanner: preserves raw strings ("""..."""), regular strings
    # ("...", terminated same-line), and char literals ('...', terminated same-line)
    # verbatim, so substrings inside them (e.g. "MacOS/*") are never mistaken for
    # the start of a block comment. Drops // to end of line and /* ... */ (which
    # nest in Kotlin) entirely, but keeps any newlines inside a block comment so
    # line numbers of the surrounding code are unaffected.
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        if c == '"' or c == "'":
            quote = c
            j = i + 1
            while j < n and text[j] != '\n':
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            if j == -1:
                i = n
            else:
                out.append('\n')
                i = j + 1
            continue
        if text.startswith('/*', i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith('/*', j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith('*/', j):
                    depth -= 1
                    j += 2
                    continue
                if text[j] == '\n':
                    out.append('\n')
                j += 1
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)

def code_lines(path, comment_prefixes):
    with open(path) as f:
        text = f.read()
    lines = []
    for line in text.splitlines(keepends=True):
        stripped = line.strip()
        if any(stripped.startswith(p) for p in comment_prefixes):
            continue
        lines.append(line)
    return lines

kt_path, sh_path = sys.argv[1], sys.argv[2]

with open(kt_path) as f:
    kt_text = strip_kotlin_comments(f.read())
kt_values = set()
for m in re.finditer(r'communityHome\.resolve\("([^"]*rtlume-bundle[^"]*)"\)', kt_text):
    kt_values.add(m.group(1))
if not kt_values:
    print(f'no non-comment communityHome.resolve("...rtlume-bundle...") literal found in {kt_path}')
    sys.exit(1)
if len(kt_values) > 1:
    print(f'multiple differing communityHome.resolve("...rtlume-bundle...") literals found in {kt_path}: {sorted(kt_values)}')
    sys.exit(1)
kt_value = next(iter(kt_values))

sh_lines = code_lines(sh_path, ("#",))
sh_values = set()
for line in sh_lines:
    if "stage-rtlume-bundle.sh" not in line:
        continue
    for m in re.finditer(r'stage-rtlume-bundle\.sh"?\s+"\$(?:ROOT|\{ROOT\})/([^"]+)"', line):
        sh_values.add(m.group(1))
if not sh_values:
    print(f'no non-comment call to stage-rtlume-bundle.sh with a "$ROOT/..." or "${{ROOT}}/..." destination argument found in {sh_path}')
    sys.exit(1)
if len(sh_values) > 1:
    print(f'multiple differing stage-rtlume-bundle.sh destination arguments found in {sh_path}: {sorted(sh_values)}')
    sys.exit(1)
sh_value = next(iter(sh_values))

if kt_value != sh_value:
    print(f'staging path mismatch: {kt_path} resolves "{kt_value}" but {sh_path} stages into '
          f'"$ROOT/{sh_value}" -- the real build would package an IDE without the RTLume plugin')
    sys.exit(1)
print(f'staging path "{kt_value}" matches between {kt_path} and {sh_path}')
PY
fi

# ---- check 14: useSplash is turned on ----------------------------------------------------
# ProductProperties.kt:127 defaults useSplash to false, and BuildContextImpl.kt:503-506 only adds
# -Dsplash=true when it is set; without the flag CommandLineArgs.isSplashNeeded returns false and the
# splash in RTLumeApplicationInfo.xml is packaged but never shown (M7e real build, 2026-09-28).
# WEAK check like 12: the line must start with the assignment, so a `//` comment does not count, but
# a line inside a /* ... */ block still would.
if grep -Eq '^[[:space:]]*useSplash[[:space:]]*=[[:space:]]*true([^[:alnum:]_]|$)' "$PRODUCT/build/src/RTLumeProperties.kt" 2>/dev/null; then
  pass 14 "useSplash = true found in $PRODUCT/build/src/RTLumeProperties.kt (ProductProperties.kt:127 defaults to false; grep only, not proof it executes)"
else
  fail 14 "no 'useSplash = true' line in $PRODUCT/build/src/RTLumeProperties.kt -- the launcher would never get -Dsplash=true (BuildContextImpl.kt:503-506)"
fi

# ---- check 15: One Dark Theme staging path literal matches between RTLumeProperties.kt and
# dev/stage-rtlume-bundle.sh ------------------------------------------------------------------
# Same drift risk as check 13, one level down: inside the shared "out/rtlume-bundle" root that
# check 13 already covers, RTLumeProperties.kt reads the bundled One Dark Theme plugin from a
# hardcoded bundle.resolve("one-dark-theme") literal, and dev/stage-rtlume-bundle.sh must stage
# it into that same subdirectory name, or the packaged .dmg silently ships without the default
# dark theme. There is no shared constant for this string across the two files either.
#
# Approach: collect every literal directory name each file uses under its staging root (Kotlin:
# bundle.resolve("...")); shell: "$DEST/..."), subtract the ones already known to be used for the
# RTLume plugin itself and the native tool binaries, and expect exactly one name left over in
# each file -- which must then match between the two files. This avoids hardcoding
# "one-dark-theme" as the expected value, so a coordinated rename in both files still passes.
KT_FILE="$PRODUCT/build/src/RTLumeProperties.kt"
STAGE_SH="$REPO_ROOT/dev/stage-rtlume-bundle.sh"
if [ ! -e "$KT_FILE" ]; then
  fail 15 "$KT_FILE does not exist"
elif [ ! -e "$STAGE_SH" ]; then
  fail 15 "$STAGE_SH does not exist, cannot check it stages into the same subdirectory"
else
  run_py 15 "One Dark Theme staging path literal matches between RTLumeProperties.kt and dev/stage-rtlume-bundle.sh" - "$KT_FILE" "$STAGE_SH" <<'PY'
import re
import sys

def strip_kotlin_comments(text):
    # Same character-level scanner as check 13's (kept in sync manually; there is no shared
    # module these standalone check scripts can import from).
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        if c == '"' or c == "'":
            quote = c
            j = i + 1
            while j < n and text[j] != '\n':
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            if j == -1:
                i = n
            else:
                out.append('\n')
                i = j + 1
            continue
        if text.startswith('/*', i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith('/*', j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith('*/', j):
                    depth -= 1
                    j += 2
                    continue
                if text[j] == '\n':
                    out.append('\n')
                j += 1
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)

def code_lines(path, comment_prefixes):
    with open(path) as f:
        text = f.read()
    lines = []
    for line in text.splitlines(keepends=True):
        stripped = line.strip()
        if any(stripped.startswith(p) for p in comment_prefixes):
            continue
        lines.append(line)
    return lines

kt_path, sh_path = sys.argv[1], sys.argv[2]
known_other_names = {"plugin", "bin-macos-arm64", "bin-linux-x64", "licenses"}

with open(kt_path) as f:
    kt_text = strip_kotlin_comments(f.read())
kt_all = set(re.findall(r'bundle\.resolve\("([^"]+)"\)', kt_text))
kt_values = kt_all - known_other_names
if not kt_values:
    print(f'no non-comment bundle.resolve("...") literal (other than {sorted(known_other_names)}) found in {kt_path}')
    sys.exit(1)
if len(kt_values) > 1:
    print(f'multiple candidate One Dark Theme bundle.resolve("...") literals found in {kt_path}: {sorted(kt_values)}')
    sys.exit(1)
kt_value = next(iter(kt_values))

sh_lines = code_lines(sh_path, ("#",))
sh_all = set()
for line in sh_lines:
    for m in re.finditer(r'"\$DEST/([^"/]+)/?"', line):
        sh_all.add(m.group(1))
sh_values = sh_all - known_other_names
if not sh_values:
    print(f'no non-comment "$DEST/..." literal (other than {sorted(known_other_names)}) found in {sh_path}')
    sys.exit(1)
if len(sh_values) > 1:
    print(f'multiple candidate One Dark Theme "$DEST/..." literals found in {sh_path}: {sorted(sh_values)}')
    sys.exit(1)
sh_value = next(iter(sh_values))

if kt_value != sh_value:
    print(f'staging path mismatch: {kt_path} resolves "{kt_value}" but {sh_path} stages into '
          f'"$DEST/{sh_value}" -- the real build would package an IDE without the One Dark Theme plugin')
    sys.exit(1)
print(f'One Dark Theme staging path "{kt_value}" matches between {kt_path} and {sh_path}')
PY
fi

# ---- check 16: third-party license files present and referenced --------------------------
# M7f-1: slang-server and verible ship no LICENSE/NOTICE in their release tarballs, so their
# upstream license texts were fetched by hand into licenses/ and must be (a) present and
# non-empty in the repo, and (b) actually wired into both dev/stage-rtlume-bundle.sh (which
# copies them into the staging bundle) and RTLumeProperties.kt (which copies them from the
# staging bundle into Contents/license/) -- otherwise the packaged .dmg silently ships without
# them even though the files exist in the repo.
LICENSE_FILES="one-dark-theme-LICENSE.txt slang-server-LICENSE.txt slang-server-THIRD-PARTY.txt verible-LICENSE.txt verible-THIRD-PARTY.txt"
LICENSE_MISSING=""
for f in $LICENSE_FILES; do
  if [ ! -s "$REPO_ROOT/licenses/$f" ]; then
    LICENSE_MISSING="$LICENSE_MISSING $f"
  fi
done
if [ -n "$LICENSE_MISSING" ]; then
  fail 16 "missing or empty under $REPO_ROOT/licenses/:$LICENSE_MISSING"
else
  # Non-comment-line check: excludes lines whose trimmed content starts with '#' (shell), and for
  # Kotlin uses the same strip_kotlin_comments() character-level scanner as check 13/15/17 (kept
  # in sync manually; there is no shared module these standalone check scripts can import from) --
  # a plain '^[[:space:]]*//' grep only drops line comments and would still PASS on a filename left
  # only inside a /* ... */ block comment.
  KT_FILE="$PRODUCT/build/src/RTLumeProperties.kt"
  STAGE_SH="$REPO_ROOT/dev/stage-rtlume-bundle.sh"
  if [ ! -e "$KT_FILE" ]; then
    fail 16 "$KT_FILE does not exist"
  elif [ ! -e "$STAGE_SH" ]; then
    fail 16 "$STAGE_SH does not exist"
  else
    run_py 16 "third-party license files present and referenced" - "$KT_FILE" "$STAGE_SH" <<'PY'
import sys

def strip_kotlin_comments(text):
    # Same character-level scanner as check 13's (kept in sync manually; there is no shared
    # module these standalone check scripts can import from).
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        if c == '"' or c == "'":
            quote = c
            j = i + 1
            while j < n and text[j] != '\n':
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            if j == -1:
                i = n
            else:
                out.append('\n')
                i = j + 1
            continue
        if text.startswith('/*', i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith('/*', j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith('*/', j):
                    depth -= 1
                    j += 2
                    continue
                if text[j] == '\n':
                    out.append('\n')
                j += 1
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)

kt_path, sh_path = sys.argv[1], sys.argv[2]
names = ["slang-server-LICENSE.txt", "slang-server-THIRD-PARTY.txt", "verible-LICENSE.txt", "verible-THIRD-PARTY.txt"]

with open(kt_path) as f:
    kt_text = strip_kotlin_comments(f.read())

with open(sh_path) as f:
    sh_lines = [line for line in f if not line.strip().startswith('#')]
sh_text = ''.join(sh_lines)

unreferenced = []
for f in names:
    if f not in kt_text:
        unreferenced.append(f'{kt_path}:{f}')
    if f not in sh_text:
        unreferenced.append(f'{sh_path}:{f}')

if unreferenced:
    print('license filename(s) not referenced in non-comment lines: ' + ' '.join(unreferenced))
    sys.exit(1)
print(f'all 5 license files present under licenses/ and the 4 slang-server/verible ones are referenced in {kt_path} and {sh_path}')
PY
  fi
fi

# ---- check 17: com.intellij.modules.rtlume alias matches across RTLumeProperties.kt and
# RTLumePlugin.xml ---------------------------------------------------------------------------
# RTLumeProperties.getProductContentDescriptor() declares the product alias with alias("..."),
# RTLumePlugin.xml's <module value="..."/> is the dev-mode/documentation mirror of that same
# call (see the comment at the top of that file). Both must name the same module or the
# packaging build and the dev-mode run disagree on it, and neither throws -- the real build just
# behaves differently from what the source says it does.
# Only two parties are compared since M7f-3: plugin.xml used to carry an optional
# <depends config-file="rtlume-product.xml"> on this alias to gate the
# ExternalProductResourceUrls override, but that override now lives in the product module
# (dev.rtlume.ide.RtlumeExternalProductResourceUrls, registered by rtlume-customization.xml), so
# the plugin no longer depends on the alias. The alias itself is kept for future plugins to
# depend on. The override wiring is guarded by RtlumeExternalProductResourceUrlsWiringTest.
KT_FILE="$PRODUCT/build/src/RTLumeProperties.kt"
PRODUCT_PLUGIN_XML="$PRODUCT/resources/META-INF/RTLumePlugin.xml"
if [ ! -e "$KT_FILE" ]; then
  fail 17 "$KT_FILE does not exist"
elif [ ! -e "$PRODUCT_PLUGIN_XML" ]; then
  fail 17 "$PRODUCT_PLUGIN_XML does not exist"
else
  run_py 17 "com.intellij.modules.rtlume alias matches across RTLumeProperties.kt and RTLumePlugin.xml" - "$KT_FILE" "$PRODUCT_PLUGIN_XML" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET

def strip_kotlin_comments(text):
    # Same character-level scanner as check 13's (kept in sync manually; there is no shared
    # module these standalone check scripts can import from).
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        if c == '"' or c == "'":
            quote = c
            j = i + 1
            while j < n and text[j] != '\n':
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            if j == -1:
                i = n
            else:
                out.append('\n')
                i = j + 1
            continue
        if text.startswith('/*', i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith('/*', j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith('*/', j):
                    depth -= 1
                    j += 2
                    continue
                if text[j] == '\n':
                    out.append('\n')
                j += 1
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)

kt_path, product_plugin_xml_path = sys.argv[1], sys.argv[2]

with open(kt_path) as f:
    kt_text = strip_kotlin_comments(f.read())
kt_values = set(re.findall(r'alias\("([^"]+)"\)', kt_text))
if not kt_values:
    print(f'no non-comment alias("...") call found in {kt_path}')
    sys.exit(1)
if len(kt_values) > 1:
    print(f'multiple differing alias("...") literals found in {kt_path}: {sorted(kt_values)}')
    sys.exit(1)
kt_value = next(iter(kt_values))

product_tree = ET.parse(product_plugin_xml_path)
product_modules = [
    el.get('value')
    for el in product_tree.getroot().iter('module')
    if el.get('value')
]
if not product_modules:
    print(f'no <module value="..."/> element found in {product_plugin_xml_path}')
    sys.exit(1)
if len(set(product_modules)) > 1:
    print(f'multiple differing <module value="..."/> elements found in {product_plugin_xml_path}: {sorted(set(product_modules))}')
    sys.exit(1)
product_value = product_modules[0]

if kt_value != product_value:
    print(f'com.intellij.modules.rtlume alias mismatch: {kt_path} alias("{kt_value}"), '
          f'{product_plugin_xml_path} <module value="{product_value}"/> -- '
          f'a real build would silently drop the alias or disagree with the dev-mode run')
    sys.exit(1)
print(f'com.intellij.modules.rtlume alias "{kt_value}" matches across {kt_path} and {product_plugin_xml_path}')
PY
fi

# ---- check 18: consents-<shortCompanyName>.json exists and only contains deleted placeholders --
# M7f: non-JetBrains vendors read "consents-" + ApplicationInfoImpl.getShortCompanyName() + ".json"
# off the classpath (ConsentOptions.java InstanceHolder.getBundledResourcePath(), :163-170). When
# that resource is missing there are no default consents, getConsents() returns an immutable
# List.of() (ConsentOptions.java:391-392), and AppUIUtil.kt's loadConsentsForEditing() (:377-403)
# calls removeIf() on it, throwing UnsupportedOperationException the moment Settings > Data Sharing
# is created -- this is what killed the M7f real build in its search_index step (PLAN.md "M7f
# 第一次真建置"). The fix is to ship a placeholder consent with "deleted": true: getConsents() then
# takes the mutable ArrayList branch (:394-410) and skips the placeholder (:401), and
# needReconfirm() (:467-472) ignores it too -- so this check fails loudly if the file goes missing
# again, or if someone flips deleted to false and ships a real, user-visible consent checkbox.
#
# The file must sit directly in product/resources/: dev.rtlume.ide.iml maps that directory as the
# resource root of lib/dev.rtlume.ide.jar (the same jar as idea/RTLumeApplicationInfo.xml), which
# is on the core classloader ConsentOptions reads from. The existence check below looks exactly
# there.
#
# shortCompanyName mirrors ApplicationInfoImpl.java's parsing (:130 for the shortName attribute
# override, :572-577 for shortenCompanyName()'s " s.r.o."/" Inc." suffix strip): <company
# shortName="..."> wins if present, otherwise fall back to shortenCompanyName(<company name="...">).
if [ ! -e "$APPINFO" ]; then
  fail 18 "$APPINFO does not exist, cannot derive shortCompanyName"
else
  run_py 18 "consents-<shortCompanyName>.json exists, is valid JSON, and only contains deleted placeholders" - "$APPINFO" "$PRODUCT/resources" <<'PY'
import json
import os
import sys
import xml.etree.ElementTree as ET

appinfo_path, resources_root = sys.argv[1], sys.argv[2]

def shorten_company_name(name):
    # copy of ApplicationInfoImpl.java:573-577 shortenCompanyName()
    if name.endswith(" s.r.o."):
        name = name[: -len(" s.r.o.")]
    if name.endswith(" Inc."):
        name = name[: -len(" Inc.")]
    return name

tree = ET.parse(appinfo_path)
root = tree.getroot()
ns = {"a": "http://jetbrains.org/intellij/schema/application-info"}
company = root.find("a:company", ns)
if company is None:
    company = root.find("company")
if company is None:
    print(f'no <company> element found in {appinfo_path}')
    sys.exit(1)

short_name = company.get("shortName")
if short_name:
    short_company_name = short_name
else:
    name = company.get("name")
    if not name:
        print(f'<company> in {appinfo_path} has neither shortName nor name')
        sys.exit(1)
    short_company_name = shorten_company_name(name)

consents_path = os.path.join(resources_root, f"consents-{short_company_name}.json")
if not os.path.exists(consents_path):
    print(f'{consents_path} does not exist (derived shortCompanyName="{short_company_name}" from {appinfo_path})')
    sys.exit(1)

with open(consents_path) as f:
    raw = f.read()
try:
    data = json.loads(raw)
except json.JSONDecodeError as e:
    print(f'{consents_path} is not valid JSON: {e}')
    sys.exit(1)

if not isinstance(data, list) or len(data) == 0:
    print(f'{consents_path} must decode to a non-empty JSON array, got: {type(data).__name__}')
    sys.exit(1)

bad = []
for i, entry in enumerate(data):
    if not isinstance(entry, dict) or not entry.get("consentId"):
        bad.append(f'entry {i} has no consentId')
        continue
    if entry.get("deleted") is not True:
        bad.append(f'entry {i} (consentId="{entry.get("consentId")}") has deleted={entry.get("deleted")!r}, must be true -- '
                    f'a non-deleted entry here would show a real, user-visible consent checkbox')

if bad:
    print(f'{consents_path}: ' + '; '.join(bad))
    sys.exit(1)

print(f'{consents_path} exists and has {len(data)} entrie(s), all deleted')
PY
fi

# ---- check 19: RTLumeProperties.kt turns off both "publish compatible plugins" flags together ----
# M7f-1 stopped skipping provided_modules_list. With that step on, BuildTasksImpl.kt:438-440 puts
# every marketplace plugin compatible with RTLume into pluginsToPublish when
# productLayout.buildAllCompatiblePlugins is true (its default, ProductModulesLayout.kt:132), and the
# non_bundled_plugins step then builds them -- the M7f third real build died there on
# intellij.android.plugin.descriptor. RTLume publishes no plugins, so it sets that flag to false.
# But checkProductLayout() (BuildTasksImpl.kt:655-662) throws at the start of the build when
# prepareCustomPluginRepositoryForPublishedPlugins is true (its default, ProductModulesLayout.kt:125),
# pluginModulesToPublish is empty and buildAllCompatiblePlugins is false. So both flags have to be
# false together, as MPSProperties.kt:97-98 does. Neither mistake shows up anywhere before a real
# build: product/build/src/ is not compiled by Gradle and no test reads these flags.
KT_FILE="$PRODUCT/build/src/RTLumeProperties.kt"
if [ ! -e "$KT_FILE" ]; then
  fail 19 "$KT_FILE does not exist"
else
  run_py 19 "RTLumeProperties.kt sets both compatible-plugin flags to false" - "$KT_FILE" <<'PY'
import re
import sys

def strip_kotlin_comments(text):
    # Same character-level scanner as check 13's (kept in sync manually; there is no shared
    # module these standalone check scripts can import from).
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        if c == '"' or c == "'":
            quote = c
            j = i + 1
            while j < n and text[j] != '\n':
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            if j == -1:
                i = n
            else:
                out.append('\n')
                i = j + 1
            continue
        if text.startswith('/*', i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith('/*', j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith('*/', j):
                    depth -= 1
                    j += 2
                    continue
                if text[j] == '\n':
                    out.append('\n')
                j += 1
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)

kt_path = sys.argv[1]
with open(kt_path) as f:
    kt_text = strip_kotlin_comments(f.read())

problems = []
for flag in ('buildAllCompatiblePlugins', 'prepareCustomPluginRepositoryForPublishedPlugins'):
    values = re.findall(r'productLayout\.' + flag + r'\s*=\s*(\w+)', kt_text)
    if not values:
        problems.append(f'no non-comment "productLayout.{flag} = false" (upstream default is true)')
    elif any(v != 'false' for v in values):
        problems.append(f'productLayout.{flag} is assigned {values}, every assignment must be false')

if problems:
    print(f'{kt_path}: ' + '; '.join(problems))
    sys.exit(1)
print(f'{kt_path} sets buildAllCompatiblePlugins and prepareCustomPluginRepositoryForPublishedPlugins to false')
PY
fi

# ---- check 20: Linux/Mac customizers are wired to the native-binary staging dirs -----------------
# M7g F4: RTLumeProperties.kt's shared copyRtlumeFiles(homeDir, arch, context, nativeArch,
# nativeBinDirName, nativeArchLabel) is called once per customizer with a hardcoded bin directory
# name, and dev/stage-rtlume-bundle.sh must stage exactly those directories under "$DEST/<name>".
# A typo on either side (or a deleted Linux call) would silently ship a tarball without the
# language-server binaries. Checks, all on comment-stripped source:
#   (a) every copyRtlumeFiles( CALL (the `fun` definition excluded) has the literal shape
#       (x, x, x, JvmArchitecture.<arch>, "<bin-dir>", "<label>"), and its <bin-dir> is one of the
#       "$DEST/bin-*" directories stage-rtlume-bundle.sh creates; and every such stage directory is
#       used by some call. bin-macos-arm64 and bin-linux-x64 must both be called.
#   (b) the arch <-> dir pairing is a hardcoded table: aarch64<->bin-macos-arm64, x64<->bin-linux-x64.
#   (c) `extraExecutables += listOf("third-party-plugins/rtlume/bin/*")` appears in both customizers.
#       Regions are cut by the text positions of `createMacCustomizer(` / `createLinuxCustomizer(`:
#       the Mac region is [createMacCustomizer, createLinuxCustomizer) and the Linux region is
#       [createLinuxCustomizer, EOF). LIMITATION: the region cut is textual, so a customizer moved
#       after another, or a new member added at the end of the class, would be attributed to the wrong
#       region; the call in (a) is also required to sit in the region matching its pairing.
# KNOWN FALSE PASSES (not fixed; this is a plain-text check, not a Kotlin parse):
#   - The Linux region has no upper bound (createLinuxCustomizer to EOF), so a decoy
#     `extraExecutables += listOf("third-party-plugins/rtlume/bin/*")` placed at the end of the
#     file satisfies (c) even if the real Linux customizer lost it.
#   - `if (false) copyRtlumeFiles(...)` (or a call in dead/commented-out-by-logic code) still
#     counts as a call.
#   - A call moved into the Linux customizer but outside its copyAdditionalFiles override is not
#     detected; only the text position inside the region is checked.
# KNOWN FALSE FAIL (safe direction): a ktlint-style multi-line call with a trailing comma after the
#   last argument does not match shape_re and is reported as a shape mismatch.
KT_FILE="$PRODUCT/build/src/RTLumeProperties.kt"
STAGE_SH="$REPO_ROOT/dev/stage-rtlume-bundle.sh"
if [ ! -e "$KT_FILE" ]; then
  fail 20 "$KT_FILE does not exist"
elif [ ! -e "$STAGE_SH" ]; then
  fail 20 "$STAGE_SH does not exist, cannot check the bin-* directories it stages"
else
  run_py 20 "Mac/Linux customizers call copyRtlumeFiles with staged bin directories and set extraExecutables" - "$KT_FILE" "$STAGE_SH" <<'PY'
import re
import sys

def strip_kotlin_comments(text):
    # Character-level scanner: preserves raw strings ("""..."""), regular strings
    # ("...", terminated same-line), and char literals ('...', terminated same-line)
    # verbatim, so substrings inside them (e.g. "MacOS/*") are never mistaken for
    # the start of a block comment. Drops // to end of line and /* ... */ (which
    # nest in Kotlin) entirely, but keeps any newlines inside a block comment so
    # line numbers of the surrounding code are unaffected.
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        if c == '"' or c == "'":
            quote = c
            j = i + 1
            while j < n and text[j] != '\n':
                if text[j] == '\\':
                    j += 2
                    continue
                if text[j] == quote:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith('//', i):
            j = text.find('\n', i)
            if j == -1:
                i = n
            else:
                out.append('\n')
                i = j + 1
            continue
        if text.startswith('/*', i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith('/*', j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith('*/', j):
                    depth -= 1
                    j += 2
                    continue
                if text[j] == '\n':
                    out.append('\n')
                j += 1
            i = j
            continue
        out.append(c)
        i += 1
    return ''.join(out)

kt_path, sh_path = sys.argv[1], sys.argv[2]
PAIRING = {"aarch64": "bin-macos-arm64", "x64": "bin-linux-x64"}
REQUIRED_DIRS = {"bin-macos-arm64", "bin-linux-x64"}

with open(kt_path) as f:
    kt_text = strip_kotlin_comments(f.read())

mac_at = kt_text.find('createMacCustomizer(')
lin_at = kt_text.find('createLinuxCustomizer(')
if mac_at == -1 or lin_at == -1 or lin_at < mac_at:
    print(f'{kt_path}: cannot locate createMacCustomizer( followed by createLinuxCustomizer( '
          f'(mac at {mac_at}, linux at {lin_at})')
    sys.exit(1)
regions = {"mac": (mac_at, lin_at), "linux": (lin_at, len(kt_text))}
expected_region = {"aarch64": "mac", "x64": "linux"}

problems = []

# every call, definition excluded
call_re = re.compile(r'(?<!fun )(?<![\w.])copyRtlumeFiles\s*\(')
shape_re = re.compile(
    r'copyRtlumeFiles\s*\(\s*[^,()]+,[^,()]+,[^,()]+,\s*JvmArchitecture\.(\w+)\s*,\s*"([^"]+)"\s*,\s*"[^"]*"\s*\)')
calls = []
n_calls = 0
for m in call_re.finditer(kt_text):
    n_calls += 1
    s = shape_re.match(kt_text, m.start())
    if not s:
        problems.append(f'copyRtlumeFiles( call at offset {m.start()} does not match '
                        f'(_, _, _, JvmArchitecture.<arch>, "<bin-dir>", "<label>")')
        continue
    calls.append((m.start(), s.group(1), s.group(2)))

# stage-script directories
sh_dirs = set()
with open(sh_path) as f:
    for line in f:
        if line.strip().startswith('#'):
            continue
        for m in re.finditer(r'"\$DEST/(bin-[^"/]+)/?"', line):
            sh_dirs.add(m.group(1))

called_dirs = {d for _, _, d in calls}
for d in sorted(called_dirs - sh_dirs):
    problems.append(f'copyRtlumeFiles is called with "{d}" but {sh_path} never stages "$DEST/{d}"')
for d in sorted(sh_dirs - called_dirs):
    problems.append(f'{sh_path} stages "$DEST/{d}" but no copyRtlumeFiles( call uses it')
for d in sorted(REQUIRED_DIRS - called_dirs):
    problems.append(f'no copyRtlumeFiles( call uses required bin directory "{d}"')

for pos, arch, d in calls:
    want = PAIRING.get(arch)
    if want is None:
        problems.append(f'copyRtlumeFiles call passes unknown JvmArchitecture.{arch}, expected one of {sorted(PAIRING)}')
    elif want != d:
        problems.append(f'copyRtlumeFiles call passes JvmArchitecture.{arch} with "{d}", expected "{want}"')
    region = expected_region.get(arch)
    if region and not (regions[region][0] <= pos < regions[region][1]):
        problems.append(f'copyRtlumeFiles call (JvmArchitecture.{arch}, "{d}") is not inside the {region} customizer')
for arch in PAIRING:
    if not any(a == arch for _, a, _ in calls):
        problems.append(f'no copyRtlumeFiles( call with JvmArchitecture.{arch}')

exe_re = re.compile(r'extraExecutables\s*\+=\s*listOf\([^)]*"third-party-plugins/rtlume/bin/\*"')
for name, (a, b) in regions.items():
    if not exe_re.search(kt_text, a, b):
        problems.append(f'no extraExecutables += listOf("third-party-plugins/rtlume/bin/*") in the {name} customizer')

if problems:
    print(f'{kt_path} vs {sh_path}: ' + '; '.join(problems))
    sys.exit(1)
print(f'{len(calls)} copyRtlumeFiles call(s) pair aarch64/x64 with staged {sorted(called_dirs)}; '
      f'extraExecutables set in both customizers (textual region cut)')
PY
fi

echo
echo "preflight-product: $PASS_COUNT passed, $FAIL_COUNT failed, $SKIP_COUNT skipped"
if [ "$FAIL_COUNT" -gt 0 ]; then
  echo "preflight-product: FAILED: $FAIL_COUNT check(s)" >&2
  exit 9
fi
exit 0
