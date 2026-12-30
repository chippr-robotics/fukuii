// The release line, MAJOR.MINOR.0: the last minor or major release. auto-version.yml changes it when one is dispatched;
// a pull request leaves it alone. The version itself is not kept here: staging's builds are MAJOR.MINOR.N, where N
// counts the merges since that release (.github/VERSIONING.md, scripts/version/version.sh).
(ThisBuild / version) := "1.0.0"

(ThisBuild / version) := BuildVersion((ThisBuild / version).value, (ThisBuild / baseDirectory).value)
