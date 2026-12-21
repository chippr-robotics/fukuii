logLevel := sbt.Level.Warn

// Fix dependency conflict for scala-xml
ThisBuild / libraryDependencySchemes += "org.scala-lang.modules" %% "scala-xml" % "always"

// Override problematic transitive dependencies
ThisBuild / dependencyOverrides ++= Seq(
  "org.apache.httpcomponents" % "httpcore" % "4.4.16",
  "org.scala-lang.modules" %% "scala-xml" % "2.3.0"
)

// Add required plugin resolvers
resolvers += Resolver.sbtPluginRepo("releases")
resolvers += "Sonatype OSS Releases".at("https://oss.sonatype.org/content/repositories/releases/")
resolvers += "scalasbt".at("https://repo.scala-sbt.org/scalasbt/sbt-plugin-releases/")

// B-993: in CI, Google's mirror of Maven Central before repo1.maven.org, as project/MavenCentralMirror.scala does for
// the build (that file explains why first, not as a fallback after it). The meta-build cannot use that plugin, so the
// rule is repeated here.
externalResolvers := {
  val rs = externalResolvers.value
  if (sys.env.get("CI").contains("true")) {
    val mirror = "Maven Central (Google mirror)".at("https://maven-central.storage-download.googleapis.com/maven2/")
    val (before, rest) = rs.filterNot(_ == mirror).span {
      case m: MavenRepository => m.root.stripSuffix("/") != "https://repo1.maven.org/maven2"
      case _                  => true
    }
    before ++ (mirror +: rest)
  } else rs
}

addSbtPlugin("com.eed3si9n" % "sbt-buildinfo" % "0.13.2")
addSbtPlugin("com.sksamuel.scapegoat" % "sbt-scapegoat" % "1.2.13")
addSbtPlugin("com.thoughtworks.sbt-api-mappings" % "sbt-api-mappings" % "3.1.0")
addSbtPlugin("com.timushev.sbt" % "sbt-updates" % "0.7.1")
addSbtPlugin("com.github.sbt" % "sbt-git" % "2.2.0")
addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("org.scoverage" % "sbt-scoverage" % "2.4.4")
addSbtPlugin("com.github.sbt" % "sbt-ci-release" % "1.12.1")
addSbtPlugin("ch.epfl.scala" % "sbt-scalafix" % "0.14.9")
addSbtPlugin("com.github.sbt" % "sbt-sbom" % "0.7.0") // spec 037 S9 (B-957): CycloneDX SBOM from the resolved build
