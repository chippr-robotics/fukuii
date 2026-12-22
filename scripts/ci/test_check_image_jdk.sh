#!/usr/bin/env bash
# Self-test for check_image_jdk.sh: it passes on LTS images, fails on each kind of reference that is off the LTS
# line or has no readable version, fails on a workflow that sets up another JDK, and fails when it finds nothing to
# check.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
check="$here/check_image_jdk.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

# A tree shaped like the repository, all on the LTS.
make_tree() {
  rm -rf "$tmp/repo"
  mkdir -p "$tmp/repo/docker" "$tmp/repo/hive/fukuii" "$tmp/repo/.github/workflows" "$tmp/repo/scripts/hive"
  cat > "$tmp/repo/docker/Dockerfile" <<'D'
FROM eclipse-temurin:25.0.5.1_2-jdk-noble AS builder
FROM eclipse-temurin:25.0.5.1_2-jre-noble
D
  echo 'FROM gcr.io/distroless/java25-debian13:nonroot' > "$tmp/repo/docker/Dockerfile.distroless"
  echo 'FROM ubuntu:26.04' > "$tmp/repo/docker/Dockerfile-base"
  echo 'FROM eclipse-temurin:25-jre-noble' > "$tmp/repo/hive/fukuii/Dockerfile.git"
  echo '      dockerBaseImage := "eclipse-temurin:25.0.5.1_2-jre-noble",' > "$tmp/repo/build.sbt"
  printf "          java-version: '25'\n          FROM eclipse-temurin:25-jre-noble\n" \
    > "$tmp/repo/.github/workflows/_hive-sim.yml"
  echo 'FROM eclipse-temurin:25-jre-noble' > "$tmp/repo/scripts/hive/local.sh"
}

expect_pass() {
  "$check" "$tmp/repo" > "$tmp/out" 2> "$tmp/err" || fail "$1: expected a pass, got: $(cat "$tmp/err")"
}

# $1 = what is being tested, $2 = text the error must name.
expect_fail() {
  if "$check" "$tmp/repo" > "$tmp/out" 2> "$tmp/err"; then fail "$1: expected a failure"; fi
  grep -qF "$2" "$tmp/err" || fail "$1: the error does not name '$2': $(cat "$tmp/err")"
}

make_tree
expect_pass "all images on the LTS"
grep -q '7 references' "$tmp/out" || fail "expected 7 references, got: $(cat "$tmp/out")"

make_tree
echo 'FROM eclipse-temurin:26.0.2.1_1-jre-noble' >> "$tmp/repo/docker/Dockerfile"
expect_fail "a Dockerfile on JDK 26" "docker/Dockerfile:3: eclipse-temurin:26.0.2.1_1-jre-noble is JDK 26"

make_tree
echo 'FROM gcr.io/distroless/java21-debian12:nonroot' > "$tmp/repo/docker/Dockerfile.distroless"
expect_fail "a distroless image on JDK 21" "distroless/java21-debian12:nonroot is JDK 21"

make_tree
echo '      dockerBaseImage := "eclipse-temurin:27-jre-noble",' > "$tmp/repo/build.sbt"
expect_fail "sbt's base image on JDK 27" "build.sbt:1: eclipse-temurin:27-jre-noble is JDK 27"

make_tree
echo '          FROM eclipse-temurin:26-jre-noble' > "$tmp/repo/.github/workflows/_hive-sim.yml"
expect_fail "an inline workflow Dockerfile on JDK 26" ".github/workflows/_hive-sim.yml:1"

make_tree
echo "          java-version: '26'" > "$tmp/repo/.github/workflows/ci.yml"
expect_fail "a workflow that sets up JDK 26" ".github/workflows/ci.yml:1: java-version is '26'"

make_tree
echo 'FROM eclipse-temurin AS builder' >> "$tmp/repo/docker/Dockerfile"
expect_fail "a Temurin image with no tag" "docker/Dockerfile:3: a Temurin base image without a version tag"

make_tree
echo 'FROM eclipse-temurin@sha256:0123abcd' >> "$tmp/repo/docker/Dockerfile"
expect_fail "a Temurin image by digest alone" "docker/Dockerfile:3: a Temurin base image without a version tag"

make_tree
printf 'ARG JDK=26\nFROM eclipse-temurin:${JDK}-jre-noble\n' > "$tmp/repo/hive/fukuii/Dockerfile.git"
expect_fail "a Temurin image versioned by a build argument" "hive/fukuii/Dockerfile.git:2: a Temurin base image"

make_tree
echo 'FROM eclipse-temurin:latest' > "$tmp/repo/hive/fukuii/Dockerfile.git"
expect_fail "a floating tag" "eclipse-temurin:latest is JDK ?"

rm -rf "$tmp/repo"; mkdir -p "$tmp/repo/docker"; echo 'FROM ubuntu:26.04' > "$tmp/repo/docker/Dockerfile-base"
expect_fail "a tree with no JDK image" "no JDK base image found"

echo "check_image_jdk.sh self-test: 11 cases passed"
