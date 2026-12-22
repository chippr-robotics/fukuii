#!/usr/bin/env bash
# Installs the release's .deb on this machine the way a user does, runs fukuii from it, and removes it again.
# It changes the machine (apt installs the package and, where no Java 25 is there, an OpenJDK 25 runtime), so it is
# for CI runners and throwaway containers; packaging/deb/test-in-containers.sh runs it in clean Ubuntu images.
#
# Usage: packaging/deb/test.sh <fukuii_VERSION_all.deb> <VERSION>
# FUKUII_TEST_CLEAN=1 says the machine had no Java: the OpenJDK 25 dependency must then be what apt installed.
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
if grep -q '\.bat$' <<<"$CONTENTS"; then fail "a Windows launcher is in the package"; fi

# apt, not dpkg -i: it resolves the Java dependency, as the documented install command does. The file is copied to
# /tmp first, where apt's unprivileged download user can read it whatever the folder it came from.
export DEBIAN_FRONTEND=noninteractive
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
chmod 755 "$TMP"
cp "$DEB" "$TMP/fukuii.deb"
$SUDO apt-get update -q
$SUDO apt-get install -y --no-install-recommends "$TMP/fukuii.deb"
[ "$(dpkg-query -W -f '${Status}' fukuii)" = "install ok installed" ] || fail "fukuii is not installed"
if [ "${FUKUII_TEST_CLEAN:-}" = "1" ]; then
  [ "$(dpkg-query -W -f '${Status}' openjdk-25-jre-headless 2>/dev/null)" = "install ok installed" ] ||
    fail "apt did not install openjdk-25-jre-headless with fukuii"
fi

# Run it from a login's PATH, so nothing a CI runner put in front decides which Java starts.
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
unset JAVA_HOME FUKUII_JAVA_HOME
[ "$(command -v fukuii)" = /usr/bin/fukuii ] || fail "fukuii on the PATH is '$(command -v fukuii)'"
fukuii cli --help >/dev/null || fail "fukuii cli --help exited $?"
# The chain registry is read from /etc/fukuii through the /usr/share/fukuii/conf link.
fukuii chains list | grep -qw mordor || fail "fukuii chains list does not name mordor"
grep -q '^-J-XX:HeapDumpPath=/var/tmp$' /etc/fukuii/application.ini || fail "the heap-dump path is not /var/tmp"

# /usr/bin/fukuii picks the Java. -XshowSettings prints the JVM's properties on stderr: java.home and java.version
# say which runtime started.
jvm_property() { sed -n "s/^ *$1 = //p" | head -n 1; }

# An older Java as JAVA_HOME and first on the PATH (a stand-in that answers -version as Java 17 and refuses to
# run): fukuii must look past it and start on a Java 25.
mkdir -p "$TMP/java17/bin" "$TMP/mine/bin"
cat > "$TMP/java17/bin/java" <<'JAVA17'
#!/bin/sh
if [ "$1" = "-version" ]; then echo 'openjdk version "17.0.13" 2024-10-15' >&2; exit 0; fi
echo "this is the stand-in Java 17; fukuii must not start on it" >&2
exit 1
JAVA17
chmod +x "$TMP/java17/bin/java"
SETTINGS=$(JAVA_HOME="$TMP/java17" PATH="$TMP/java17/bin:$PATH" fukuii -J-XshowSettings:properties cli --help 2>&1) ||
  fail "with an older Java as JAVA_HOME and on the PATH, fukuii did not start: $(tail -n 3 <<<"$SETTINGS")"
REAL_HOME=$(jvm_property 'java\.home' <<<"$SETTINGS")
REAL_VERSION=$(jvm_property 'java\.version' <<<"$SETTINGS")
[ "${REAL_VERSION%%.*}" -ge 25 ] || fail "with an older default Java, fukuii ran on Java '$REAL_VERSION'"
echo "with an older default Java, fukuii runs on Java $REAL_VERSION ($REAL_HOME)"

# FUKUII_JAVA_HOME is taken as it is: a home whose java leaves a mark, then runs the real one.
cat > "$TMP/mine/bin/java" <<MINE
#!/bin/sh
touch "$TMP/mine/used"
exec "$REAL_HOME/bin/java" "\$@"
MINE
chmod +x "$TMP/mine/bin/java"
FUKUII_JAVA_HOME="$TMP/mine" fukuii cli --help >/dev/null || fail "fukuii did not start on FUKUII_JAVA_HOME"
[ -e "$TMP/mine/used" ] || fail "fukuii ignored FUKUII_JAVA_HOME"

$SUDO apt-get remove -y fukuii
# The files, not `command -v`: this shell has /usr/bin/fukuii hashed from the runs above.
if [ -e /usr/bin/fukuii ] || [ -e /usr/share/fukuii/bin ]; then fail "fukuii survived the removal"; fi
echo "PASS: $(basename "$DEB") installs, runs and is removed"
