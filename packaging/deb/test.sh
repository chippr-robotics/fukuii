#!/usr/bin/env bash
# Installs the release's .deb on this machine the way a user does, runs fukuii from it, and removes it again.
# It changes the machine (apt installs the package and an OpenJDK 25 runtime), so it is for CI runners and throwaway
# containers.
#
# Usage: packaging/deb/test.sh <fukuii_VERSION_all.deb> <VERSION>
set -euo pipefail

[ $# -eq 2 ] || { echo "usage: $0 <fukuii_VERSION_all.deb> <VERSION>" >&2; exit 2; }
DEB=$(readlink -f "$1")
VERSION=$2
SUDO=""
[ "$(id -u)" -eq 0 ] || SUDO="sudo"

fail() { echo "FAIL: $*" >&2; exit 1; }

# What the file says it is.
[ "$(dpkg-deb --field "$DEB" Package)" = "fukuii" ] || fail "Package is not fukuii"
[ "$(dpkg-deb --field "$DEB" Version)" = "$VERSION-1" ] || fail "Version is not $VERSION-1"
[ "$(dpkg-deb --field "$DEB" Architecture)" = "all" ] || fail "Architecture is not all"
dpkg-deb --field "$DEB" Depends | grep -q 'openjdk-25-jre-headless' || fail "no OpenJDK 25 dependency"
CONTENTS=$(dpkg-deb --contents "$DEB")
for path in ./usr/bin/fukuii ./usr/share/fukuii/bin/fukuii ./etc/fukuii/app.conf ./etc/fukuii/application.ini; do
  grep -q " $path\$" <<<"$CONTENTS" || fail "$path is not in the package"
done
grep -q '\.bat$' <<<"$CONTENTS" && fail "a Windows launcher is in the package"

# apt, not dpkg -i: it resolves the Java dependency, as the documented install command does.
export DEBIAN_FRONTEND=noninteractive
$SUDO apt-get update -q
$SUDO apt-get install -y --no-install-recommends "$DEB"
[ "$(dpkg-query -W -f '${Status}' fukuii)" = "install ok installed" ] || fail "fukuii is not installed"

# Run it from a login's PATH, so nothing a CI runner put in front (another JDK) decides which Java starts.
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
unset JAVA_HOME FUKUII_JAVA_HOME
[ "$(command -v fukuii)" = /usr/bin/fukuii ] || fail "fukuii on the PATH is '$(command -v fukuii)'"
fukuii cli --help >/dev/null || fail "fukuii cli --help exited $?"
# The chain registry is read from /etc/fukuii through the /usr/share/fukuii/conf link.
fukuii chains list | grep -qw mordor || fail "fukuii chains list does not name mordor"
grep -q '^-J-XX:HeapDumpPath=/var/tmp$' /etc/fukuii/application.ini || fail "the heap-dump path is not /var/tmp"

# /usr/bin/fukuii picks the Java: with a JAVA_HOME that is no Java 25, it must start on the OpenJDK 25 the package
# depends on. -XshowSettings prints the JVM's properties on stderr; java.home says which runtime started.
java_home_of() { "$@" -J-XshowSettings:properties cli --help 2>&1 | sed -n 's/^ *java\.home = //p' | head -n 1; }
JH=$(JAVA_HOME=/no/such/java java_home_of fukuii)
case "$JH" in
  /usr/lib/jvm/java-25-openjdk-*) echo "with a bad JAVA_HOME, fukuii runs on $JH" ;;
  *) fail "with a bad JAVA_HOME, fukuii ran on '$JH', not the packaged OpenJDK 25" ;;
esac
JH=$(FUKUII_JAVA_HOME="$JH" JAVA_HOME=/no/such/java java_home_of fukuii)
[ -n "$JH" ] || fail "fukuii did not start on FUKUII_JAVA_HOME"

$SUDO apt-get remove -y fukuii
# The files, not `command -v`: this shell has /usr/bin/fukuii hashed from the runs above.
if [ -e /usr/bin/fukuii ] || [ -e /usr/share/fukuii/bin ]; then fail "fukuii survived the removal"; fi
echo "PASS: $(basename "$DEB") installs, runs and is removed"
