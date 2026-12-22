#!/usr/bin/env bash
# ADR INF-007: every image fukuii builds runs the LTS JDK, the one CI builds and tests on. This fails when a JDK base
# image names another major version or none (no tag, a digest, a build argument), and when a workflow sets up another
# JDK than the LTS.
#
# Why a check: Dependabot's grouped "base-images" update (#2395, 2026-12-17) moved eclipse-temurin from 25.0.5.1_2 to
# 26.0.2.1_1, a non-LTS line, and the 0.16.0 images shipped on it (B-1132). .github/dependabot.yml now ignores major
# updates of that image; this check is what catches a hand edit, or a new image that the ignore rule does not name.
#
# To move to the next LTS: change LTS_MAJOR here with the images, CI's java-version and INF-007, in one change.
# Usage: check_image_jdk.sh [root-dir]   (default: the repository root)
set -euo pipefail

LTS_MAJOR=25

# A Temurin image, or a distroless Java image, with its tag.
PATTERN='(eclipse-temurin:[A-Za-z0-9._-]+|[a-z0-9./-]*distroless/java[0-9]+[A-Za-z0-9._:-]*)'

root="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"

# Every place a JDK base image is named: the Dockerfiles, sbt-native-packager's base image, and the Dockerfiles the
# Hive workflow and script write inline. Documentation and specs quote old versions on purpose and are not read.
mapfile -t files < <(
  cd "$root" && {
    find docker hive -type f -name 'Dockerfile*' 2>/dev/null
    for f in build.sbt scripts/hive/local.sh; do [ -f "$f" ] && echo "$f"; done
    find .github/workflows -type f -name '*.yml' 2>/dev/null
  } | sort
)

found=0
checked=0
for f in "${files[@]}"; do
  while IFS=: read -r line ref; do
    [ -n "$ref" ] || continue
    checked=$((checked + 1))
    case "$ref" in
      eclipse-temurin:*) major="${ref#eclipse-temurin:}"; major="${major%%[^0-9]*}" ;;
      *distroless/java*) major="${ref##*distroless/java}"; major="${major%%[^0-9]*}" ;;
    esac
    if [ "$major" != "$LTS_MAJOR" ]; then
      echo "$f:$line: $ref is JDK ${major:-?}, not the LTS JDK $LTS_MAJOR (ADR INF-007)" >&2
      found=1
    fi
  done < <(grep -noE "$PATTERN" "$root/$f" || true)

  # A Temurin base image whose version this cannot read: no tag, a digest alone, or a build argument.
  while IFS=: read -r line text; do
    [ -n "$line" ] || continue
    checked=$((checked + 1))
    echo "$f:$line: a Temurin base image without a version tag: write eclipse-temurin:$LTS_MAJOR... (ADR INF-007)" >&2
    found=1
  done < <(grep -nE '(FROM|dockerBaseImage).*eclipse-temurin' "$root/$f" | grep -vE 'eclipse-temurin:[0-9]' || true)

  # The JDK a workflow sets up (actions/setup-java) is the one the images must match.
  case "$f" in
    .github/workflows/*)
      while IFS=: read -r line text; do
        [ -n "$line" ] || continue
        version="${text#*java-version:}"
        version="${version//[[:space:]\'\"]/}"
        if [ "$version" != "$LTS_MAJOR" ]; then
          echo "$f:$line: java-version is '$version', not the LTS JDK $LTS_MAJOR (ADR INF-007)" >&2
          found=1
        fi
      done < <(grep -nE '^[[:space:]]*java-version:' "$root/$f" || true)
      ;;
  esac
done

if [ "$found" -ne 0 ]; then
  echo "ERROR: a JDK is off the LTS line. See docs/adr/infrastructure/INF-007-jdk-25-baseline.md." >&2
  exit 1
fi
if [ "$checked" -eq 0 ]; then
  echo "ERROR: no JDK base image found under $root: the check is reading the wrong files." >&2
  exit 1
fi
echo "JDK base images: $checked references, all on JDK $LTS_MAJOR."
