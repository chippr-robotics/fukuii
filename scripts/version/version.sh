#!/usr/bin/env bash
# fukuii's version, computed from git: the one place that knows the rule (.github/VERSIONING.md).
#
#   version.sbt names the release line, X.Y.0. The version of a staging commit is X.Y.N, where N counts the commits on
#   staging's own line (first parents: one per merged PR) since the tag vX.Y.0. sbt asks this script when it loads
#   (project/BuildVersion.scala); so do the workflows.
#
#   a release tag of this line on HEAD               X.Y.Z, exactly the tag
#   a commit of staging                              X.Y.N
#   a commit of main that is an unchanged promotion  the version of the staging commit it merged
#   a branch <fork>-devnet-<n>                       X.Y.N-<fork>-devnet-<n>, N of the last staging commit it holds
#   any other commit (branch, PR merge)              X.Y.N-<commit>, the same N
#   not enough history or tags to count              X.Y.0-unknown-<commit>, X.Y.0-unknown without git
#   uncommitted changes                              the above and -dirty
#
# Usage:
#   version.sh                          print the version; never fails for want of history or git
#   version.sh check                    print it, but fail if it is unknown or dirty (for jobs that publish)
#   version.sh plan patch|minor|major   what a release dispatched on this staging commit does (auto-version.yml)
#   version.sh plan main                what a push to main has to tag (auto-version.yml, tag-release)
# `plan` prints action=tag|bump|none, version=X.Y.Z and, unless it is a bump, commit=<sha>; it changes nothing.
#
# "On staging" means on the first-parent line of refs/remotes/origin/staging. A count alone cannot tell: a PR's merge
# ref counts the same as the merge that follows. In CI use actions/checkout with fetch-depth: 0, which brings every
# branch and tag. Tested by scripts/version/test_version.sh.
set -euo pipefail

unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_PREFIX
export GIT_OPTIONAL_LOCKS=0
ROOT=$(cd "$(dirname "$0")/../.." && pwd -P)
cd "$ROOT"

STAGING=refs/remotes/origin/staging
MAIN=refs/remotes/origin/main

say() { echo "version.sh: $*" >&2; }
die() { say "$*"; exit 1; }

# The release line X.Y.0 in a version.sbt read from stdin; fails on anything else.
parse_line() {
  local v
  v=$(sed -n 's/^(ThisBuild \/ version) := "\([^"]*\)".*$/\1/p')
  [[ "$v" =~ ^[0-9]+\.[0-9]+\.0$ ]] && echo "$v"
}
line_of() { git show "$1:version.sbt" 2>/dev/null | parse_line; }

commit_of() { git rev-parse --quiet --verify "$1^{commit}"; }

# The last commit of staging's own line that $1 contains.
staging_commit_in() {
  local missing
  commit_of "$STAGING" >/dev/null || return 1
  missing=$(git rev-list --first-parent "$STAGING" "^$1" | tail -n 1)
  if [ -z "$missing" ]; then commit_of "$STAGING"; else commit_of "$missing^1"; fi
}

# X.Y.N of a commit of staging. Fails unless the walk along first parents ends exactly at the tag of version.sbt's line:
# a missing tag, a truncated history and a bump that is not tagged yet all end elsewhere.
number() {
  local line tag commits
  line=$(line_of "$1") || return 1
  tag=$(commit_of "refs/tags/v$line") || return 1
  commits=$(git rev-list --first-parent "$1" "^$tag")
  if [ -z "$commits" ]; then
    [ "$(commit_of "$1")" = "$tag" ] || return 1
    echo "$line"
  else
    [ "$(commit_of "$(tail -n 1 <<< "$commits")^1")" = "$tag" ] || return 1
    echo "${line%.0}.$(wc -l <<< "$commits" | tr -d ' ')"
  fi
}

# The tag vX.Y.* on commit $1, without the v, if version.sbt there names the same line.
release_on() {
  local line
  line=$(line_of "$1") || return 1
  git tag --points-at "$1" | sed -n "s/^v\(${line%.0}\.[0-9][0-9]*\)$/\1/p" | sort -V | tail -n 1 | grep .
}

# HEAD is a promotion merge on main whose content is the staging commit $1.
promotes() {
  [ "$(commit_of HEAD^2)" = "$1" ] && [ "$(git rev-parse 'HEAD^{tree}')" = "$(git rev-parse "$1^{tree}")" ] &&
    commit_of "$MAIN" >/dev/null && git rev-list --first-parent "$MAIN" | grep -cx "$(commit_of HEAD)" >/dev/null
}

# Uncommitted changes. A deleted file counts only where the code is: .dockerignore keeps docs and CI files out of the
# image build, which has .git. The same directories are searched for files git does not know, but sbt's own output: the
# image build has no .gitignore either.
dirty() {
  [ -n "$(git diff --name-only --diff-filter=d --ignore-submodules HEAD)" ] ||
    [ -n "$(git status --porcelain --untracked-files=all -- src/main modules project build.sbt version.sbt \
      ':(exclude,glob)**/target/**' ':(exclude)project/project' ':(exclude)project/boot')" ]
}

describe() {
  local line head sha version staging branch suffix="" tagged
  line=$(parse_line < version.sbt) || die "version.sbt must name a release line X.Y.0"
  # The toplevel test: a source archive unpacked inside some other repository is not that repository.
  if ! head=$(commit_of HEAD 2>/dev/null) || [ "$(cd "$(git rev-parse --show-toplevel)" && pwd -P)" != "$ROOT" ]; then
    echo "$line-unknown"
    return
  fi
  sha=${head:0:8}

  if version=$(release_on HEAD); then
    :
  elif staging=$(staging_commit_in HEAD) && version=$(number "$staging"); then
    if [ "$head" != "$staging" ] && ! promotes "$staging"; then
      suffix="-$sha"
    elif tagged=$(commit_of "refs/tags/v$version") && [ "$tagged" != "$staging" ]; then
      say "v$version is the tag of another commit (${tagged:0:8}); this one does not claim it"
      suffix="-$sha"
    fi
  else
    say "cannot count from v$line: it needs that tag, origin/staging and the history between them (fetch-depth: 0)"
    version="$line-unknown"
    suffix="-$sha"
  fi

  branch=$(git symbolic-ref --quiet --short HEAD || true)
  if [[ "$branch" =~ ^[a-z0-9]+-devnet-[0-9]+$ ]]; then suffix="-$branch"; fi
  if dirty; then suffix="$suffix-dirty"; fi
  echo "$version$suffix"
}

check() {
  local version
  version=$(describe)
  echo "$version"
  case "$version" in
    *-unknown*) die "$version: a build that is published needs a known version" ;;
    *-dirty) git status --short >&2; die "$version: a build that is published needs a clean tree" ;;
  esac
}

plan_out() { printf 'action=%s\nversion=%s\n' "$1" "$2"; [ -z "${3:-}" ] || echo "commit=$3"; }

# The commit of staging's line, at or before $1, that set version.sbt to line $2.
setter() {
  local c found=""
  for c in $(git rev-list --first-parent "$1" -- version.sbt); do
    [ "$(line_of "$c")" = "$2" ] || break
    found=$c
  done
  [ -n "$found" ] && echo "$found"
}

plan() {
  local kind=$1 head line version tagged staging major minor
  head=$(commit_of HEAD)
  line=$(line_of HEAD) || die "version.sbt must name a release line X.Y.0"

  if [ "$kind" = main ]; then
    if tagged=$(commit_of "refs/tags/v$line"); then plan_out none "$line" "$tagged"; return; fi
    # A line set by a pull request instead of a dispatch: tag it where staging took it, so that staging can count on.
    staging=$(staging_commit_in HEAD) && [ "$(line_of "$staging")" = "$line" ] ||
      die "main names $line, which staging does not: set the version on staging and promote it"
    plan_out tag "$line" "$(setter "$staging" "$line")"
    return
  fi

  staging=$(staging_commit_in HEAD) && [ "$staging" = "$head" ] ||
    die "$(git rev-parse --short HEAD) is not a commit of staging; releases are dispatched there"

  # Finish a line that was set but never tagged (a tag push that failed), rather than skip its number.
  if [ "$kind" != patch ] && ! commit_of "refs/tags/v$line" >/dev/null; then
    case "$kind:$line" in
      major:*.0.0) ;;
      major:* | minor:*.0.0) die "v$line is set in version.sbt but not tagged; dispatch its own type to finish it" ;;
    esac
    say "v$line is set in version.sbt but not tagged: finishing it"
    plan_out tag "$line" "$(setter HEAD "$line")"
    return
  fi

  version=$(number HEAD) || die "cannot count from v$line (tag missing, or history not fetched)"
  if tagged=$(release_on HEAD) && { [ "$kind" = patch ] || [ "$tagged" = "$line" ]; }; then
    say "this commit is v$tagged already; nothing was merged since"
    plan_out none "$tagged" "$head"
    return
  fi

  if [ "$kind" = patch ]; then
    if commit_of "refs/tags/v$version" >/dev/null; then die "v$version is the tag of another commit; its number is gone"; fi
    plan_out tag "$version" "$head"
    return
  fi
  IFS=. read -r major minor _ <<< "$line"
  if [ "$kind" = major ]; then version="$((major + 1)).0.0"; else version="$major.$((minor + 1)).0"; fi
  if commit_of "refs/tags/v$version" >/dev/null; then die "v$version is tagged already"; fi
  plan_out bump "$version"
}

case "${1:-}:${2:-}" in
  :) describe ;;
  check:) check ;;
  plan:patch | plan:minor | plan:major | plan:main) plan "$2" ;;
  *) die "usage: version.sh [check | plan patch|minor|major|main]" ;;
esac
