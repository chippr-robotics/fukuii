#!/usr/bin/env bash
# Self-test for run-eg12.sh's history guard (spec 018 T343): the EG-12 datadir is the archive source for T329, B-379
# and T340, and a pruned one would be one-way on ETC, so the harness runs every node with fukuii.history.chain = none
# and refuses any other value before it starts anything. Runs the harness in --dry-run only (no node, no network).
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
: >"$tmp/fukuii.jar"
fail=0

run() { # run EXTRA_JAVA_OPTS -> sets out, rc
  out="$("$here/run-eg12.sh" --network mordor --jar "$tmp/fukuii.jar" --heap 1g --datadir "$tmp/a" \
    --reimport-datadir "$tmp/b" --out "$tmp/out" --reference-rpc http://127.0.0.1:1 --few-snap-peers continue \
    --java true --extra-java-opts "$1" --dry-run 2>&1)"
  rc=$?
}
ok() { echo "ok:   $1"; }
bad() { echo "FAIL: ${1:0:300}"; fail=1; }

run ""
if [ "$rc" -eq 0 ] && [ "$(grep -c -- '-Dfukuii.history.chain=none' <<<"$out")" -eq 2 ]; then
  ok "both nodes run with fukuii.history.chain=none"
else
  bad "both nodes run with fukuii.history.chain=none (exit $rc): $out"
fi

for v in pivot spiral merge "19250000:0x$(printf 'ab%.0s' {1..32})" all postmerge; do
  run "-Xss4m -Dfukuii.history.chain=$v"
  if [ "$rc" -eq 2 ] && grep -q "fukuii.history.chain" <<<"$out" && grep -q "EG-12" <<<"$out"; then
    ok "a cutoff in --extra-java-opts is refused: $v"
  else
    bad "a cutoff in --extra-java-opts is refused: $v (exit $rc): $out"
  fi
done

run "-Dfukuii.history.chain=none -Xss4m"
if [ "$rc" -eq 0 ]; then ok "none in --extra-java-opts is accepted"; else bad "none in --extra-java-opts is accepted (exit $rc): $out"; fi

run "-Dconfig.file=/etc/fukuii/other.conf"
if [ "$rc" -eq 2 ] && grep -q "config.file" <<<"$out"; then
  ok "another config file, which could configure a cutoff, is refused"
else
  bad "another config file, which could configure a cutoff, is refused (exit $rc): $out"
fi

exit $fail
