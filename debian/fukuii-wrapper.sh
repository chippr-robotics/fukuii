#!/bin/bash
# Fukuii wrapper script
# This script launches the Fukuii Ethereum client with the proper configuration

# fukuii needs Java 25. The launcher (bin/fukuii) takes JAVA_HOME first, then the java on PATH, and an older Java
# refuses fukuii's options. So pick one here. FUKUII_JAVA_HOME, if set, is taken as it is. Otherwise the first of
# these that is Java 25 or newer: JAVA_HOME, the java on PATH, the OpenJDK 25 this package depends on, any other
# JDK under /usr/lib/jvm (the dependency is also met by another vendor's Java 25 package). A machine whose default
# Java is older (another JDK first on the PATH, a JAVA_HOME from a profile) then still starts.
java_major() { "$1" -version 2>&1 | sed -n 's/.* version "\([0-9][0-9]*\).*/\1/p' | head -n 1; }
is_java25() { [ -x "$1" ] && [ "$(java_major "$1" || true)0" -ge 250 ] 2>/dev/null; }
if [ -n "${FUKUII_JAVA_HOME:-}" ]; then
    JAVA_HOME="$FUKUII_JAVA_HOME"
else
    candidates=()
    if [ -n "${JAVA_HOME:-}" ]; then candidates+=("$JAVA_HOME/bin/java"); fi
    path_java="$(command -v java || true)"
    if [ -n "$path_java" ]; then candidates+=("$path_java"); fi
    candidates+=(/usr/lib/jvm/java-25-openjdk-*/bin/java /usr/lib/jvm/*/bin/java)
    picked=""
    for candidate in "${candidates[@]}"; do
        if is_java25 "$candidate"; then picked="$candidate"; break; fi
    done
    if [ -n "$picked" ]; then
        # The JDK's own folder: /usr/bin/java is a chain of alternatives links into it.
        JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$picked")")")"
    else
        echo "fukuii: no Java 25 or newer found (JAVA_HOME, PATH, /usr/lib/jvm); install openjdk-25-jre-headless" \
             "or set FUKUII_JAVA_HOME" >&2
    fi
fi
if [ -n "${JAVA_HOME:-}" ]; then export JAVA_HOME; fi

# JVM flags (heap, GC, and the JDK-8385993 C2 ReduceAllocationMerges workaround) come from
# /etc/fukuii/application.ini, which the launcher reads through the /usr/share/fukuii/conf -> /etc/fukuii
# link (debian/fukuii.links). Do not repeat them here.
exec /usr/share/fukuii/bin/fukuii \
    -Dconfig.file=/etc/fukuii/app.conf \
    -Dlogback.configurationFile=/etc/fukuii/logback.xml \
    "$@"
