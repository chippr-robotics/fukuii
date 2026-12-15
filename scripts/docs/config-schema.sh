#!/usr/bin/env bash
# Regenerates docs/tools/configurator-app/schema.json, the settings the docs configurator offers, from the shipped
# defaults in src/main/resources/conf/base (scripts/docs/ConfigSchema.java does the reading, with the real Typesafe
# Config parser).
#
#   scripts/docs/config-schema.sh           write the schema
#   scripts/docs/config-schema.sh --check   fail when the committed schema is not what the confs produce (CI)
#
# Run it after changing any conf/base/*.conf or a network preset (conf/<network>.conf). Needs a JDK 17+; the config
# jar comes from the local Coursier/Ivy cache when sbt has fetched it, else from Maven Central.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="$ROOT/docs/tools/configurator-app/schema.json"
# The presets a generated file may include: the networks a plain `-Dconfig.file` start supports (ephemery needs the
# launcher's network argument, bootnode and hive are not operator nodes).
NETWORKS="etc,mordor,gorgoroth,eth,sepolia,hoodi,plataberget,hegota-devnet-0"
CONFIG_VERSION="1.4.3"

jar="$(find "${COURSIER_CACHE:-$HOME/.cache/coursier}" "$HOME/.ivy2" "$HOME/.sbt" -name "config-${CONFIG_VERSION}.jar" 2>/dev/null | head -1 || true)"
if [[ -z "$jar" ]]; then
  jar="${TMPDIR:-/tmp}/config-${CONFIG_VERSION}.jar"
  [[ -s "$jar" ]] || curl -sSfL -o "$jar" \
    "https://repo1.maven.org/maven2/com/typesafe/config/${CONFIG_VERSION}/config-${CONFIG_VERSION}.jar"
fi

target="$OUT"
if [[ "${1:-}" == "--check" ]]; then target="$(mktemp)"; fi

java -cp "$jar" "$ROOT/scripts/docs/ConfigSchema.java" "$ROOT/src/main/resources/conf/base" "$target" "$NETWORKS"

if [[ "${1:-}" == "--check" ]]; then
  if ! diff -q "$OUT" "$target" >/dev/null; then
    diff -u "$OUT" "$target" | head -40 >&2
    echo "::error::docs/tools/configurator-app/schema.json is stale: run scripts/docs/config-schema.sh and commit it" >&2
    exit 1
  fi
  echo "config-schema: up to date"
fi
