#!/usr/bin/env bash
# The order of the JVM options that bin/fukuii passes (B-1293): defaults, then JAVA_OPTS, then arguments. The JVM takes
# the last of two equal options. A stand-in for java prints its arguments, so no JVM starts.
# Usage: test_launcher_java_opts.sh <launcher>   (sbt Universal/stage writes target/universal/stage/bin/fukuii)
set -euo pipefail
launcher=${1:?usage: $0 <launcher>}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/bin"
printf '%s\n' '#!/usr/bin/env bash' \
  'case " $* " in *" -version "*) echo "openjdk version \"25.0.5\"" >&2; exit 0 ;; esac' \
  'printf "%s\n" "$@"' > "$work/bin/java"
chmod +x "$work/bin/java"
fail=0
last() { # the last option in $1 that starts with $2
  grep -E -- "^$2" <<<"$1" | tail -1
}
check() {
  if [[ "$2" == "$3" ]]; then echo "ok    $1"; else echo "FAIL  $1: expected '$3', got '$2'"; fail=1; fi
}
run() { JAVA_HOME="$work" JAVA_OPTS="$1" "$launcher" "${@:2}"; }

out=$(run "" etc)
check "the default heap without JAVA_OPTS" "$(last "$out" -Xmx)" "-Xmx3g"
check "the network stays an argument" "$(tail -1 <<<"$out")" "etc"
out=$(run "-Xmx8g -Xms8g" etc)
check "JAVA_OPTS sets the heap" "$(last "$out" -Xmx)" "-Xmx8g"
check "JAVA_OPTS sets the initial heap" "$(last "$out" -Xms)" "-Xms8g"
check "the other defaults stay" "$(last "$out" -XX:MaxDirectMemorySize)" "-XX:MaxDirectMemorySize=512M"
check "the JDK workaround stays" "$(last "$out" -XX:.ReduceAllocationMerges)" "-XX:-ReduceAllocationMerges"
unlock=$(grep -n -m1 -- '-XX:+UnlockDiagnosticVMOptions' <<<"$out" | cut -d: -f1)
merges=$(grep -n -m1 -- '-XX:-ReduceAllocationMerges' <<<"$out" | cut -d: -f1)
check "the unlock option comes before it" "$((unlock < merges))" "1"
out=$(run "-Xmx8g" -J-Xmx5g etc)
check "an argument wins over JAVA_OPTS" "$(last "$out" -Xmx)" "-Xmx5g"
out=$(run "-agentlib:jdwp=transport=dt_socket" etc)
check "an option of JAVA_OPTS is passed once" "$(grep -c -- '-agentlib' <<<"$out")" "1"
out=$(run "-Xmx512m" etc)
check "no default -Xms next to an -Xmx of JAVA_OPTS" "$(last "$out" -Xms || true)" ""

# An edited application.ini: Windows line ends, two options in a line, lines without -J.
mkdir -p "$work/app/bin" "$work/app/conf"
cp "$launcher" "$work/app/bin/fukuii"
printf '# a comment\r\n-J-Xmx4g -J-Xss2M\r\n-Dfukuii.test=ini\r\nmordor\r\n' > "$work/app/conf/application.ini"
launcher="$work/app/bin/fukuii"
out=$(run "" --help-me)
check "an edited file: the heap" "$(last "$out" -Xmx)" "-Xmx4g"
check "an edited file: a second option in the line" "$(last "$out" -Xss)" "-Xss2M"
check "an edited file: a -D line" "$(last "$out" -Dfukuii.test)" "-Dfukuii.test=ini"
check "an edited file: an argument" "$(tail -2 <<<"$out" | head -1)" "mordor"
out=$(run "-Xmx8g" etc)
check "JAVA_OPTS wins over an edited file" "$(last "$out" -Xmx)" "-Xmx8g"
exit "$fail"
