#!/bin/bash
# Sourced by dev/build-ide.sh (and dev/build-ide.test.sh). Defines keep_artifacts only: no side
# effects when sourced, no shell options set.

# keep_artifacts <art_dir> <kept_dir>
# Moves every .dmg / .tar.gz in <art_dir> plus its same-basename sidecars (.sit, .sha256,
# .product-info.json, ...) into <kept_dir>. A same-named file already in <kept_dir> is renamed to
# <name>.prev first (an existing .prev is overwritten, so only one older generation is kept), so a
# truncated file left by an interrupted build cannot clobber a good one. Other files in <art_dir>
# are left where they are. Returns 0 when there is nothing to do, non-zero when a move fails.
keep_artifacts() {
  local art="$1" kept="$2" f base g name n=0
  [ -d "$art" ] || { echo "build-ide: no $art to keep artifacts from"; return 0; }
  for f in "$art"/*.dmg "$art"/*.tar.gz; do
    [ -f "$f" ] || continue
    base="${f%.dmg}"
    [ "$base" = "$f" ] && base="${f%.tar.gz}"
    mkdir -p "$kept" || return 1
    for g in "$base".*; do
      [ -f "$g" ] || continue
      name="$(basename "$g")"
      if [ -e "$kept/$name" ]; then
        mv -f "$kept/$name" "$kept/$name.prev" || return 1
      fi
      mv -f "$g" "$kept/" || return 1
      echo "build-ide: kept $name -> $kept/"
      n=$((n + 1))
    done
  done
  [ "$n" = 0 ] && echo "build-ide: no .dmg/.tar.gz in $art to keep"
  return 0
}
