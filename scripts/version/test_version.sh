#!/usr/bin/env bash
# Tests version.sh on throwaway repositories: a bare "origin" and clones of it, in a temporary directory. Nothing here
# touches this repository or any remote. Run: scripts/version/test_version.sh (seconds; gate-integrity.yml runs it).
set -euo pipefail
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_PREFIX

SRC=$(cd "$(dirname "$0")/../.." && pwd -P)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
export GIT_CONFIG_GLOBAL="$TMP/gitconfig" GIT_CONFIG_NOSYSTEM=1
git config --global user.name test
git config --global user.email test@example.invalid
git config --global init.defaultBranch staging
git config --global advice.detachedHead false
git config --global protocol.file.allow always

passed=0
failed=0
is() { # what, wanted, got
  if [ "$2" = "$3" ]; then passed=$((passed + 1)); else failed=$((failed + 1)); echo "FAIL $1: wanted '$2', got '$3'"; fi
}
version() { (cd "$1" && scripts/version/version.sh 2>/dev/null); }
plan() { (cd "$1" && scripts/version/version.sh plan "$2" 2>/dev/null || echo failed) | tr '\n' ' ' | sed 's/ $//'; }
refuses() { # what, dir, arguments
  local what=$1 dir=$2
  shift 2
  if (cd "$dir" && scripts/version/version.sh "$@" >/dev/null 2>&1); then is "$what" refused accepted; else is "$what" refused refused; fi
}
at() { git -C "$1" rev-parse "${2:-HEAD}"; }
short() { at "$@" | cut -c1-8; }

W="$TMP/work"     # the maintainers' clone: every "merge on GitHub" is made here and pushed to origin
O="$TMP/origin.git"
git init -q --bare "$O"
git init -q "$W"
git -C "$W" remote add origin "$O"
g() { git -C "$W" "$@"; }
push() { g push -q origin "$@"; }
n=0
edit() { n=$((n + 1)); echo "$n" > "$W/src/main/file$n"; g add -A; }
squash() { g checkout -q staging; edit; g commit -q -m "feat: $n (#$n)"; push staging; } # a squash-merged PR
merge_pr() { # a PR of two commits, merged with a merge commit
  g checkout -q -b "pr$n" staging; edit; g commit -q -m "a$n"; edit; g commit -q -m "b$n"
  g checkout -q staging; g merge -q --no-ff -m "Merge pull request" -; push staging
}
set_line() { sed -i "s/^(ThisBuild \/ version) := \"[^\"]*\"/(ThisBuild \/ version) := \"$1\"/" "$W/version.sbt"; g add version.sbt; }
tag() { g tag -a "v$1" -m "Release v$1" "${2:-HEAD}"; push "v$1"; }
promote() { g checkout -q main; g merge -q --no-ff -m "Promote staging" staging; push main; g checkout -q staging; }
# What actions/checkout leaves: with fetch-depth 0 every branch and tag and a detached commit (or a branch).
checkout() { # name, ref
  rm -rf "${TMP:?}/$1"; git clone -q --no-checkout "$O" "$TMP/$1"
  git -C "$TMP/$1" checkout -q "$2"; echo "$TMP/$1"
}

mkdir -p "$W/scripts/version" "$W/src/main" "$W/modules" "$W/project" "$W/docs"
cp "$SRC/scripts/version/version.sh" "$W/scripts/version/"
cp "$SRC/version.sbt" "$W/"
echo target/ > "$W/.gitignore"
touch "$W/build.sbt" "$W/docs/page.md" "$W/modules/m" "$W/project/p"

# The repository's own version.sbt: the line auto-version.yml edits, and the one that calls the script.
is "version.sbt: one release line" 1 "$(grep -cE '^\(ThisBuild / version\) := "[0-9]+\.[0-9]+\.0"$' "$SRC/version.sbt")"
is "version.sbt: the script is used" 1 "$(grep -c '^(ThisBuild / version) := BuildVersion(' "$SRC/version.sbt")"
# main's older nightly.yml reads it this way until the promotion that brings the new one.
is "version.sbt: the old readers" 1 "$(grep -coP '(?<=:= ")[^"]+(?=")' "$SRC/version.sbt")"

set_line 0.9.0; g add -A; g commit -q -m "history"; g branch main; push staging main
set_line 1.0.0; g commit -q -m "chore: bump version to 1.0.0"; push staging
is "bumped, not tagged yet" "1.0.0-unknown-$(short "$W")" "$(version "$W")"
tag 1.0.0
is "the release commit" 1.0.0 "$(version "$W")"
g tag v.3.2.0; g tag v3.0.0-rc.0; g tag nightly-20261229-abc # names that are no release of this line
is "other tags do not count" 1.0.0 "$(version "$W")"

squash;   is "a squash merge" 1.0.1 "$(version "$W")"
merge_pr; is "a merge commit counts once" 1.0.2 "$(version "$W")"
c=$(at "$W"); squash
is "nightly: a commit staging has passed, detached" 1.0.2 "$(version "$(checkout c "$c")")"
is "a local branch on a staging commit" 1.0.3 "$(g checkout -q -b same; version "$W")"

# Branches and pull requests
g checkout -q -b feat/x staging; edit; g commit -q -m x
is "a branch one commit ahead" "1.0.3-$(short "$W")" "$(version "$W")"
push feat/x
squash; g checkout -q --detach staging; g merge -q --no-ff -m "refs/pull/1/merge" feat/x
is "a pull request's merge ref" "1.0.4-$(short "$W")" "$(version "$W")"
g checkout -q staging; g merge -q --no-ff -m "local merge" feat/x
is "a local, unpushed merge on staging" "1.0.4-$(short "$W")" "$(version "$W")"
refuses "a patch release off staging" "$W" plan patch
g reset -q --hard origin/staging

# Dirty trees, and what .dockerignore leaves out of an image build
echo x >> "$W/build.sbt";        is "a changed file" 1.0.4-dirty "$(version "$W")"; refuses "check: dirty" "$W" check
g checkout -q build.sbt
touch "$W/src/main/new";         is "a new source file" 1.0.4-dirty "$(version "$W")"; rm "$W/src/main/new"
rm "$W/modules/m";               is "a deleted source file" 1.0.4-dirty "$(version "$W")"; g checkout -q modules/m
rm "$W/docs/page.md" "$W/.gitignore"; mkdir -p "$W/project/target" "$W/project/project/target" "$W/modules/a/target"
touch "$W/contents.txt" "$W/project/target/x" "$W/project/project/target/x" "$W/modules/a/target/x"
is "image build: no docs, no .gitignore, sbt's output" 1.0.4 "$(version "$W")"
is "check prints it" 1.0.4 "$(cd "$W" && scripts/version/version.sh check)"
g checkout -q docs/page.md .gitignore; rm -r "$W/contents.txt" "$W/project/target" "$W/project/project" "$W/modules/a"

# Patch release
is "plan patch" "action=tag version=1.0.4 commit=$(at "$W")" "$(plan "$W" patch)"
tag 1.0.4
is "the patch release commit" 1.0.4 "$(version "$W")"
is "patch dispatched twice" "action=none version=1.0.4 commit=$(at "$W")" "$(plan "$W" patch)"
git clone -q --depth 1 --branch v1.0.4 "file://$O" "$TMP/tagonly"
is "the tag alone, shallow" 1.0.4 "$(version "$TMP/tagonly")"
squash; is "staging counts on after a patch release" 1.0.5 "$(version "$W")"

# A hotfix tagged outside staging takes a number; staging does not claim it again.
g checkout -q -b hotfix v1.0.4; edit; g commit -q -m hotfix; tag 1.0.6
is "the hotfix" 1.0.6 "$(version "$W")"
squash; is "a number that is another commit's tag" "1.0.6-$(short "$W")" "$(version "$W")"
refuses "a patch release under a taken number" "$W" plan patch
squash; is "the number after it" 1.0.7 "$(version "$W")"

# Missing history
git clone -q --depth 1 --branch staging "file://$O" "$TMP/shallow"
is "a shallow clone" "1.0.0-unknown-$(short "$W")" "$(version "$TMP/shallow")"
refuses "check: shallow" "$TMP/shallow" check
refuses "plan: shallow" "$TMP/shallow" plan patch
git clone -q --depth 3 --branch staging "file://$O" "$TMP/shallow3"
git -C "$TMP/shallow3" fetch -q --depth 1 origin tag v1.0.0
is "a tag whose link to staging is cut" "1.0.0-unknown-$(short "$W")" "$(version "$TMP/shallow3")"
git clone -q --no-tags "$O" "$TMP/notags"
is "no tags" "1.0.0-unknown-$(short "$W")" "$(version "$TMP/notags")"
git clone -q "$O" "$TMP/noref"; git -C "$TMP/noref" update-ref -d refs/remotes/origin/staging
is "no origin/staging" "1.0.0-unknown-$(short "$W")" "$(version "$TMP/noref")"
mkdir "$W/archive"; g archive HEAD | tar x -C "$W/archive"
is "a source archive inside another repository" 1.0.0-unknown "$(version "$W/archive")"
mv "$W/archive" "$TMP/archive"
is "a source archive" 1.0.0-unknown "$(version "$TMP/archive")"
refuses "check: no git" "$TMP/archive" check
echo "gitdir: /nonexistent" > "$TMP/archive/.git"
is "a worktree's .git file in an image build" 1.0.0-unknown "$(version "$TMP/archive")"

# Devnets
g checkout -q -b wasp-devnet-0 staging~1; edit; g commit -q -m "devnet chain"; push wasp-devnet-0
is "a devnet branch" 1.0.6-wasp-devnet-0 "$(version "$W")"
g merge -q --no-ff -m "Merge staging" staging; push wasp-devnet-0
is "a devnet after merging staging" 1.0.7-wasp-devnet-0 "$(version "$(checkout d wasp-devnet-0)")"
refuses "a release on a devnet branch" "$W" plan minor
g checkout -q -b feat/wasp-devnet-0-mcp; is "a branch named like a devnet" "1.0.7-$(short "$W")" "$(version "$W")"
g checkout -q -b hegota-devnet-9 staging; is "a devnet just cut" 1.0.7-hegota-devnet-9 "$(version "$W")"

# Promotion without a release, main's own commits, and main back into staging
g checkout -q staging; promote
is "main after a promotion" 1.0.7 "$(version "$(checkout m main)")"
is "main: nothing to tag" "action=none version=1.0.0 commit=$(at "$W" 'v1.0.0^{}')" "$(plan "$TMP/m" main)"
g checkout -q main; edit; g commit -q -m "a fix on main"; push main
is "a commit made on main" "1.0.7-$(short "$W")" "$(version "$W")"
g checkout -q staging; g merge -q --no-ff -m "Merge main back" main; push staging
is "main brought back into staging" 1.0.8 "$(version "$W")"

# Minor release: the bump commit, the retry when its tag was not pushed, and the count after it
is "plan minor" "action=bump version=1.1.0" "$(plan "$W" minor)"
is "plan major" "action=bump version=2.0.0" "$(plan "$W" major)"
set_line 1.1.0; g commit -q -m "chore: bump version to 1.1.0"; push staging; bump=$(at "$W")
squash
is "minor again after a lost tag push finishes it" "action=tag version=1.1.0 commit=$bump" "$(plan "$W" minor)"
refuses "another type does not skip the lost one" "$W" plan major
refuses "nor does a patch" "$W" plan patch
tag 1.1.0 "$bump"
is "the first merge after it" 1.1.1 "$(version "$W")"
is "the minor release commit" 1.1.0 "$(version "$(checkout r "v1.1.0")")"
is "minor dispatched twice" "action=none version=1.1.0 commit=$bump" "$(plan "$TMP/r" minor)"
is "the devnet stays on what it holds" 1.0.7-wasp-devnet-0 "$(version "$(checkout d wasp-devnet-0)")"
tag 1.1.1
is "minor on a patch release's commit" "action=bump version=1.2.0" "$(plan "$W" minor)"
promote; is "main after the release" 1.1.1 "$(version "$(checkout m main)")"

# A line set by a pull request: main's push tags it where staging took it.
set_line 1.2.0; g commit -q -m "set 1.2.0 (#99)"; push staging; set=$(at "$W")
sed -i '1i // a comment' "$W/version.sbt"; g add -A; g commit -q -m "comment"; push staging; promote
is "main tags the commit that set the line" "action=tag version=1.2.0 commit=$set" "$(plan "$(checkout m main)" main)"
tag 1.2.0 "$set"; is "and staging counts from it" 1.2.1 "$(version "$W")"
g checkout -q main; set_line 1.3.0; g commit -q -m "a line set on main only"; push main
refuses "main names a line staging does not" "$W" plan main

# Staging moved onto main's history (a fast-forward): the count is lost, and says so.
g checkout -q staging; g reset -q --hard origin/main~1; g push -q -f origin staging
is "staging fast-forwarded to main" "1.2.0-unknown-$(short "$W")" "$(version "$W")"

# A patch number in version.sbt is not a line.
set_line 1.2.3; refuses "a patch number in version.sbt" "$W"

echo "version.sh: $passed passed, $failed failed"
[ "$failed" = 0 ]
