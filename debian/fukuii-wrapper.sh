#!/bin/bash
# Fukuii wrapper script
# This script launches the Fukuii Ethereum client with the proper configuration

# fukuii needs Java 25. The launcher (bin/fukuii) takes JAVA_HOME first, then the java on PATH, and an older Java
# refuses fukuii's options. So pick one here: FUKUII_JAVA_HOME if set; else JAVA_HOME, or the java on PATH, when
# that is Java 25 or newer; else the OpenJDK 25 this package depends on. A machine whose default Java is older
# (another JDK on the PATH, a JAVA_HOME from a profile) then still starts.
java_major() { "$1" -version 2>&1 | sed -n 's/.* version "\([0-9][0-9]*\).*/\1/p' | head -n 1; }
if [ -n "${FUKUII_JAVA_HOME:-}" ]; then
    JAVA_HOME="$FUKUII_JAVA_HOME"
else
    if [ -n "${JAVA_HOME:-}" ]; then current="$JAVA_HOME/bin/java"; else current="$(command -v java || true)"; fi
    major=""
    if [ -n "$current" ] && [ -x "$current" ]; then major="$(java_major "$current")"; fi
    if [ "${major:-0}" -lt 25 ]; then
        for jh in /usr/lib/jvm/java-25-openjdk-*; do
            if [ -x "$jh/bin/java" ]; then JAVA_HOME="$jh"; break; fi
        done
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
