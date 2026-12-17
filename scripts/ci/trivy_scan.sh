#!/usr/bin/env bash
# Spec 037 S9 (B-957): scan a container image for known vulnerabilities before it is pushed or tagged.
#
#   scripts/ci/trivy_scan.sh <image-ref> <name> <out-dir>
#
# Writes, under <out-dir>:
#   trivy-<name>.txt    the report a person reads: HIGH and CRITICAL, fixed or not (attached to releases)
#   trivy-<name>.sarif  the same findings for code scanning (category trivy-<name>)
# and exits 1 when the image has a CRITICAL vulnerability with a fixed version available (the gate:
# --ignore-unfixed --severity CRITICAL), 0 when it has none, and 2 when Trivy itself fails (no
# database, image not found), so a broken scan never reads as a pass or as a finding.
#
# Trivy runs from its image, pinned by digest (0.77.0), against the local Docker daemon, so the image
# is scanned where the build loaded it. Not the trivy-action: its tags were rewritten with malicious
# code in March 2026, and a digest leaves nothing to move. Set TRIVY_BIN to a local binary to run the
# script without Docker (the vulnerability database then comes from the default repositories).
set -euo pipefail

if [ "$#" -ne 3 ]; then
  echo "usage: $0 <image-ref> <name> <out-dir>" >&2
  exit 64
fi
image="$1" name="$2" out="$3"
mkdir -p "$out"
out="$(cd "$out" && pwd)"

TRIVY_IMAGE="ghcr.io/aquasecurity/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36"
cache="${TRIVY_CACHE_DIR:-${RUNNER_TEMP:-/tmp}/trivy-cache}"
mkdir -p "$cache"

trivy() {
  if [ -n "${TRIVY_BIN:-}" ]; then
    "$TRIVY_BIN" --cache-dir "$cache" "$@"
  else
    docker run --rm \
      -v /var/run/docker.sock:/var/run/docker.sock \
      -v "$cache":/cache -v "$out":/out \
      "$TRIVY_IMAGE" --cache-dir /cache "$@"
  fi
}
# Paths as Trivy sees them.
if [ -n "${TRIVY_BIN:-}" ]; then dest="$out"; else dest=/out; fi

common=(image --scanners vuln --timeout 15m --no-progress --skip-version-check)

broken() {
  echo "::error title=Image scan ($name)::Trivy failed ($1); the image was not scanned"
  exit 2
}

# The report and the SARIF: HIGH and above, fixed or not. Findings never fail these two.
trivy "${common[@]}" --severity HIGH,CRITICAL --format table --output "$dest/trivy-$name.txt" "$image" \
  || broken "report, exit $?"
trivy "${common[@]}" --skip-db-update --skip-java-db-update --severity HIGH,CRITICAL \
  --format sarif --output "$dest/trivy-$name.sarif" "$image" \
  || broken "SARIF, exit $?"

# The gate: a CRITICAL vulnerability that has a fix.
set +e
trivy "${common[@]}" --skip-db-update --skip-java-db-update --severity CRITICAL --ignore-unfixed \
  --exit-code 1 --format table --output "$dest/trivy-$name-gate.txt" "$image"
rc=$?
set -e

case "$rc" in
  0)
    echo "Trivy: $name has no fixable CRITICAL vulnerability."
    ;;
  1)
    echo "::error title=Image scan ($name)::fixable CRITICAL vulnerabilities; the image is not published as scanned"
    cat "$out/trivy-$name-gate.txt"
    ;;
  *)
    broken "gate, exit $rc"
    ;;
esac
exit "$rc"
