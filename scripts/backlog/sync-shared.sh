#!/usr/bin/env bash
# Refresh (or check) the vendored shared backlog CLI from a chippr-tf-modules clone.
#   scripts/backlog/sync-shared.sh <tf-modules clone> [ref]            copy backlog.py, test_backlog.py, set SOURCE_SHA
#   scripts/backlog/sync-shared.sh --check <tf-modules clone> [ref]    exit 1 when the vendored files differ from ref
# ref defaults to origin/main of the clone, else HEAD. Never edit the vendored files: change them in tf-modules
# (ways-of-working/tools/backlog/) and re-sync.
set -euo pipefail
check=0
if [ "${1:-}" = "--check" ]; then check=1; shift; fi
clone=${1:?usage: sync-shared.sh [--check] <tf-modules clone> [ref]}
ref=${2:-}
here=$(cd "$(dirname "$0")" && pwd)
src=ways-of-working/tools/backlog
files="backlog.py test_backlog.py"
if [ -z "$ref" ]; then
  if git -C "$clone" rev-parse --verify -q origin/main >/dev/null; then ref=origin/main; else ref=HEAD; fi
fi
sha=$(git -C "$clone" rev-parse --verify "$ref^{commit}")
status=0
for f in $files; do
  if [ $check = 1 ]; then
    if git -C "$clone" show "$sha:$src/$f" | cmp -s - "$here/$f"; then
      echo "ok      $f"
    else
      echo "DIFFERS $f (vs $sha)"; status=1
    fi
  else
    git -C "$clone" show "$sha:$src/$f" > "$here/$f"
    echo "copied  $f"
  fi
done
if [ $check = 1 ]; then
  [ $status = 0 ] && echo "identical to chippr-tf-modules @ $sha" || echo "run: scripts/backlog/sync-shared.sh <clone> $ref"
  exit $status
fi
echo "$sha" > "$here/SOURCE_SHA"
echo "SOURCE: chippr-robotics/chippr-tf-modules $src/ @ $sha"
