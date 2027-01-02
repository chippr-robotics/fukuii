#!/usr/bin/env bash
# Downloads the release pinned in release.json, checks its sha256 and unpacks it (B-1340).
# Usage: scripts/upgrade-test/fetch-release.sh <empty directory> [curl options]
# Prints the path of the unpacked release on its last line.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
into=$1
shift
pin() { python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$here/release.json" "$1"; }

mkdir -p "$into/download" "$into/release"
archive="$into/download/$(pin asset)"
[ -f "$archive" ] || curl -sSfL --retry 3 "$@" -o "$archive" "$(pin url)"
echo "$(pin sha256)  $archive" | sha256sum -c - >&2
tar -xzf "$archive" -C "$into/release"
echo "$into/release/fukuii-$(pin version)"
