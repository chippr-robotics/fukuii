#!/usr/bin/env bash
# Runs packaging/deb/test.sh in a clean container of each Ubuntu release the .deb is offered for, so the check does
# not depend on what the machine it runs on has installed (a CI runner has several JDKs): apt must bring the
# OpenJDK 25 runtime itself, and fukuii must start on it.
#
# Usage: packaging/deb/test-in-containers.sh <fukuii_VERSION_all.deb> <VERSION> [ubuntu release ...]
# Needs: docker.
set -euo pipefail

[ $# -ge 2 ] || { echo "usage: $0 <fukuii_VERSION_all.deb> <VERSION> [ubuntu release ...]" >&2; exit 2; }
DEB=$(readlink -f "$1")
VERSION=$2
shift 2
# The series the PPA publishes for (launchpad-ppa.yml): jammy, noble, resolute.
RELEASES=("$@")
[ ${#RELEASES[@]} -gt 0 ] || RELEASES=(22.04 24.04 26.04)
REPO=$(cd "$(dirname "$0")/../.." && pwd)

for release in "${RELEASES[@]}"; do
  echo "::group::ubuntu:$release"
  docker run --rm -e FUKUII_TEST_CLEAN=1 \
    -v "$REPO/packaging/deb:/packaging:ro" -v "$(dirname "$DEB"):/deb:ro" \
    "ubuntu:$release" /packaging/test.sh "/deb/$(basename "$DEB")" "$VERSION"
  echo "::endgroup::"
done
echo "PASS: $(basename "$DEB") on Ubuntu ${RELEASES[*]}"
