#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
# Semantic versioning for the helix-vfs plugin. VERSION (in plugins/helix-vfs) is the single source of truth; this
# script copies it into every file that also carries the version, and checks that they agree.
#
#   scripts/version.sh                 print the current version (same as `get`)
#   scripts/version.sh set 0.2.0       set VERSION and every versioned file (X.Y.Z[-pre], e.g. 1.0.0-rc.1)
#   scripts/version.sh sync            copy VERSION into every versioned file
#   scripts/version.sh check           exit 1 when a versioned file disagrees with VERSION
#   scripts/version.sh valid 0.2.0     exit 1 unless the argument is a semantic version
#   scripts/version.sh release         print the release version: VERSION without -SNAPSHOT
#   scripts/version.sh next minor      print the next development version (patch|minor|major), e.g. 0.2.0-SNAPSHOT
#
# The branch always carries X.Y.Z-SNAPSHOT; only a release commit (tagged helix-vfs-vX.Y.Z) carries X.Y.Z. See RELEASING.md.
# The plugin's version is its own: it has nothing to do with the version of PDI it is built for (pdi.version in pom.xml).
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
VERSION_FILE="$HERE/VERSION"

# The poms that name the plugin's parent or are it, and the property of the plugins assembly that names the zip.
# In each, the version that counts is the one after <artifactId>helix-vfs</artifactId> (the plugin's own pom, or the
# <parent> of the core and the assemblies), never the PDI parent's.
POMS=(pom.xml core/pom.xml assemblies/pom.xml)
PROPERTY_FILES=("$REPO/assemblies/plugins/pom.xml")

SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'

die() { echo "version.sh: $*" >&2; exit 1; }
current() { [[ -f "$VERSION_FILE" ]] || die "no VERSION file"; tr -d ' \t\r\n' < "$VERSION_FILE"; }
valid() { [[ "$1" =~ $SEMVER ]] || die "'$1' is not a semantic version (X.Y.Z or X.Y.Z-prerelease)"; }

pom_version() { perl -0ne 'print $1 if /<artifactId>helix-vfs<\/artifactId>\s*<version>\s*([^<\s]+)\s*<\/version>/' "$1"; }
set_pom() { V="$2" perl -0pi -e 's/(<artifactId>helix-vfs<\/artifactId>\s*<version>)\s*[^<\s]+\s*(<\/version>)/$1$ENV{V}$2/' "$1"; }
prop_version() { perl -0ne 'print $1 if /<helix-vfs-plugin\.version>\s*([^<\s]+)\s*<\/helix-vfs-plugin\.version>/' "$1"; }
set_prop() { V="$2" perl -0pi -e 's/(<helix-vfs-plugin\.version>)\s*[^<\s]+\s*(<\/helix-vfs-plugin\.version>)/$1$ENV{V}$2/' "$1"; }

sync() {
  local v; v="$(current)"; valid "$v"
  for p in "${POMS[@]}"; do set_pom "$HERE/$p" "$v"; done
  for f in "${PROPERTY_FILES[@]}"; do [[ -f "$f" ]] && set_prop "$f" "$v"; done
  return 0
}

check() {
  local v bad=0 found; v="$(current)"; valid "$v"
  for p in "${POMS[@]}"; do
    found="$(pom_version "$HERE/$p")"
    [[ "$found" == "$v" ]] || { echo "$p has '$found', VERSION has $v" >&2; bad=1; }
  done
  for f in "${PROPERTY_FILES[@]}"; do
    [[ -f "$f" ]] || continue
    found="$(prop_version "$f")"
    [[ "$found" == "$v" ]] || { echo "${f#$REPO/} has '$found', VERSION has $v" >&2; bad=1; }
  done
  (( bad == 0 )) || die "versions disagree: run scripts/version.sh sync"
  echo "$v"
}

next() {
  local part="${1:-minor}" v="${2:-$(current)}" major minor patch
  v="${v%%-*}"; valid "$v"
  IFS=. read -r major minor patch <<< "$v"
  case "$part" in
    major) echo "$((major + 1)).0.0-SNAPSHOT" ;;
    minor) echo "$major.$((minor + 1)).0-SNAPSHOT" ;;
    patch) echo "$major.$minor.$((patch + 1))-SNAPSHOT" ;;
    *) die "next takes patch, minor or major" ;;
  esac
}

case "${1:-get}" in
  get) current; echo ;;
  set) [[ $# -eq 2 ]] || die "usage: set X.Y.Z[-pre]"; valid "$2"; echo "$2" > "$VERSION_FILE"; sync; echo "$2" ;;
  sync) sync; current; echo ;;
  check) check ;;
  valid) [[ $# -eq 2 ]] || die "usage: valid X.Y.Z[-pre]"; valid "$2"; echo "$2" ;;
  release) v="$(current)"; echo "${v%-SNAPSHOT}" ;;
  next) next "${2:-minor}" "${3:-}" ;;
  *) die "unknown command '$1' (get, set, sync, check, valid, release, next)" ;;
esac
