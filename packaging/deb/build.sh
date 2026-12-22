#!/usr/bin/env bash
# Builds the release's .deb: fukuii_<version>_all.deb, for `sudo apt install ./fukuii_<version>_all.deb`.
#
# It is the package the Launchpad PPA publishes, built the same way (.github/workflows/launchpad-ppa.yml): the
# upstream tarball is the released distribution fukuii-<version>.tgz, and the repository's debian/ lays it out. The
# one difference is the version, <version>-1 with no series suffix. A PPA build of the same release is
# <version>-1~<series>1, which sorts lower, so a machine that installed this file and later adds the PPA keeps what
# it has and takes the next release from the PPA.
#
# Usage: packaging/deb/build.sh <fukuii-VERSION.tgz> <VERSION> <output directory>
# Needs: debhelper, devscripts (dch).
set -euo pipefail

[ $# -eq 3 ] || { echo "usage: $0 <fukuii-VERSION.tgz> <VERSION> <output directory>" >&2; exit 2; }
TGZ=$(readlink -f "$1")
VERSION=$2
mkdir -p "$3"
OUT=$(readlink -f "$3")
REPO=$(cd "$(dirname "$0")/../.." && pwd)

[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "not a release version: '$VERSION'" >&2; exit 1; }
[ -f "$TGZ" ] || { echo "no such tarball: $1" >&2; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

cp "$TGZ" "$WORK/fukuii_$VERSION.orig.tar.gz"
tar xzf "$TGZ" -C "$WORK"
SRC="$WORK/fukuii-$VERSION"
[ -d "$SRC" ] || { echo "$1 does not hold fukuii-$VERSION/" >&2; exit 1; }
rm -rf "$SRC/debian"
cp -r "$REPO/debian" "$SRC/"

cd "$SRC"
export DEBFULLNAME="${DEBFULLNAME:-Chippr Robotics}" DEBEMAIL="${DEBEMAIL:-info@chipprbots.com}"
dch --newversion "$VERSION-1" --distribution stable --force-distribution \
  "Release $VERSION. See https://github.com/chippr-robotics/fukuii/releases/tag/v$VERSION"
# Binary only and unsigned: the release's SHA256SUMS.txt covers the file. -d: debhelper is checked by running it.
dpkg-buildpackage -b -d -us -uc

DEB="$WORK/fukuii_$VERSION-1_all.deb"
[ -f "$DEB" ] || { echo "dpkg-buildpackage left no $(basename "$DEB")" >&2; exit 1; }
cp "$DEB" "$OUT/fukuii_${VERSION}_all.deb"
echo "built $OUT/fukuii_${VERSION}_all.deb"
