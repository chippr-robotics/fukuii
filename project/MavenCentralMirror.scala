import sbt._
import sbt.Keys._

/** In CI, resolve from Google's mirror of Maven Central first and from repo1.maven.org second (B-993).
  *
  * Maven Central answers a runner's address with HTTP 429 for minutes at a time (#2029, #2390, nightly run
  * 50385299347), and the jobs that hit it fetch something the restored cache lacks. A mirror placed AFTER repo1 is not
  * enough: coursier falls through to the next repository when a POM fetch fails, but it fetches the JAR only from the
  * repository the POM came from, so a POM in the cache under repo1 plus a missing JAR still fails on 429. So the mirror
  * goes first, and repo1 stays after it for an artifact the mirror does not have yet (it answers 404, and coursier moves
  * on).
  *
  * Coursier keys its cache by URL, so the mirror's files would not be found under the repo1 paths that the CI cache
  * holds; `.github/actions/setup-sbt` links the mirror's cache directory to repo1's, so both names read the same files.
  * A job without that action (the Windows BLS job) downloads the mirror's copies instead of reading its cache.
  * The mirror serves the same bytes and checksums as Central.
  *
  * Only where `CI=true` (GitHub Actions sets it): a developer's build resolves as before. The meta-build's copy of this
  * rule is in `project/plugins.sbt`, and the sbt launcher's in `.github/actions/setup-sbt`.
  */
object MavenCentralMirror extends AutoPlugin {
  override def trigger = allRequirements

  val MirrorRoot = "https://maven-central.storage-download.googleapis.com/maven2/"
  val Mirror: MavenRepository = "Maven Central (Google mirror)".at(MirrorRoot)

  def enabled: Boolean = sys.env.get("CI").contains("true")

  private def isCentral(r: Resolver): Boolean = r match {
    case m: MavenRepository => m.root.stripSuffix("/") == "https://repo1.maven.org/maven2"
    case _                  => false
  }

  /** `resolvers` with the mirror placed before the first Maven Central entry (appended if there is none). */
  def mirrorFirst(resolvers: Seq[Resolver]): Seq[Resolver] = {
    val (before, rest) = resolvers.filterNot(_ == Mirror).span(r => !isCentral(r))
    before ++ (Mirror +: rest)
  }

  override def projectSettings: Seq[Setting[_]] =
    if (enabled) Seq(externalResolvers := mirrorFirst(externalResolvers.value)) else Nil
}
