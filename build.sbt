enablePlugins(JavaAppPackaging, SolidityPlugin)

import scala.sys.process.Process
import NativePackagerHelper._
import com.github.sbt.git.SbtGit.git

// Necessary for the nix build, please do not remove.
val nixBuild = sys.props.isDefinedAt("nix")

// Enable dev mode: disable certain flags, etc.
val fukuiiDev = sys.props.get("fukuiiDev").contains("true") || sys.env.get("FUKUII_DEV").contains("true")

// Scala 3 has a different optimizer, no explicit optimization flags needed
lazy val scala3OptimizationsForProd = Seq.empty[String]

// Releasing. https://github.com/olafurpg/sbt-ci-release
inThisBuild(
  List(
    homepage := Some(url("https://github.com/chippr-robotics/fukuii")),
    scmInfo := Some(
      ScmInfo(url("https://github.com/chippr-robotics/fukuii"), "git@github.com:chippr-robotics/fukuii.git")
    ),
    licenses := List("Apache-2.0" -> url("http://www.apache.org/licenses/LICENSE-2.0")),
    developers := List(),
    scalaVersion := `scala-3`, // must be in inThisBuild for scalafixSemanticdb.revision
    semanticdbEnabled := true, // required for scalafix semantic rules
    semanticdbVersion := scalafixSemanticdb.revision,
    // Add reliable resolvers to avoid transient HTTP 503 errors
    resolvers ++= Seq(
      Resolver.mavenCentral,
      "Typesafe Releases".at("https://repo.typesafe.com/typesafe/releases/"),
      "Sonatype OSS Releases".at("https://oss.sonatype.org/content/repositories/releases/"),
      "Sonatype OSS Snapshots".at("https://oss.sonatype.org/content/repositories/snapshots/"),
      "Hyperledger Besu".at("https://hyperledger.jfrog.io/artifactory/besu-maven/")
    )
  )
)

// https://github.com/sbt/sbt/issues/3570
updateOptions := updateOptions.value.withGigahorse(false)

// artifact name will include scala version
crossPaths := true

// patch for error on 'early-semver' problems
ThisBuild / evictionErrorLevel := Level.Info

val `scala-3` = "3.9.0" // 3.9.0 LTS (spec 020); the only 3.9 release on Maven Central at PR 3
val supportedScalaVersions = List(`scala-3`) // Scala 3 only

// Base scalac options
val baseScalacOptions = Seq(
  "-unchecked",
  "-deprecation",
  "-feature",
  "-encoding",
  "utf-8"
)

// Scala 3 warning and feature options
val scala3Options = Seq(
  // -source:3.8 and later enable SIP-62 "better fors": for-comprehension elaboration changes with no rewrite and no
  // warning, so the "no rewrite diff" 3.8 step is NOT elaboration-neutral. See dc4-ledger.md, "Better fors".
  "-source:3.9", // spec 020 DC-2 step 3.9; `import x.*` is enforced by scripts/ci/check_scala_imports.sh
  "-language:adhocExtensions", // Allow extending non-open classes (TestKit, Pekko test patterns)
  "-Wunused:all", // Enable unused warnings for Scala 3 (required for scalafix)
  "-Wconf:id=E198:error", // Ratchet step 4/4: unused symbols are build errors (Scala 3: id=E198, cat=unused is not valid)
  "-Wconf:cat=feature:s", // Suppress adhocExtensions feature warnings (extending non-open Pekko/library classes)
  "-Wconf:cat=unchecked:error", // Ratchet step 4/4: unchecked patterns are build errors
  // Spec 020 PR 6 (DC-4) ratchets. In Scala 3.9 the LAST matching -Wconf wins, so add new ones below existing ones.
  "-Wconf:id=E205:error", // Given prioritisation (DC-3): inert at -source:3.9, errors if a 3.6- or -migration source level returns
  "-Wconf:id=E028:error", // Illegal literal: write `(-98).toByte`, not `-98.toByte`
  // Migration warnings have no id, so the next five match the message. Keep the backticks: the compiler's own text has them.
  "-Wconf:msg=Implicit parameters should be provided with a `using` clause:error",
  "-Wconf:msg=Alphanumeric method .* is not declared infix:error", // write a.m(b) or a `m` b
  "-Wconf:msg=`_` is deprecated for wildcard arguments of types:error", // write `?`
  "-Wconf:msg=with as a type operator has been deprecated:error", // write `&`
  "-Wconf:msg=Type ascriptions after patterns other than:error", // `val (a, b): (A, B) = e`: ascribe e instead
  "-Xmax-inlines:64" // Increase inline depth limit for complex boopickle/circe derivations
)

def commonSettings(projectName: String): Seq[sbt.Def.Setting[_]] = fukuiiBaseSettings(projectName) ++ Seq(
  // The `it` config extends Test, so without this it inherits the `-l IntegrationTest` exclusion in
  // fukuiiBaseSettings and silently skips every suite tagged IntegrationTest — `IntegrationTest / test`, `pp`,
  // `testStandard` and `testComprehensive` were running only the untagged suites (EthSmokeSpec). Keep every other
  // Test option; drop only that exclusion.
  (Integration / testOptions) := (Test / testOptions).value.filterNot {
    case Tests.Argument(_, args) => args == List("-l", "IntegrationTest")
    case _                       => false
  }
)

// commonSettings without the `it` config's line: for the root's test units (B-633), which have no `it` config.
def fukuiiBaseSettings(projectName: String): Seq[sbt.Def.Setting[_]] = Seq(
  name := projectName,
  organization := "com.chipprbots",
  scalaVersion := `scala-3`,
  // AvoidRequire flags every `require`: here that is how an argument is checked, failing at once (B-1195)
  scapegoatDisabledInspections := Seq("AvoidRequire"),
  // Override Scala library version to prevent SIP-51 errors with mixed Scala patch versions
  scalaModuleInfo ~= (_.map(_.withOverrideScalaVersion(true))),
  // organize-imports removed — built-in to Scalafix 0.11.0+
  // Scalanet snapshots are published to Sonatype after each build (now defined in inThisBuild resolvers).
  (Test / testOptions) += Tests
    .Argument(TestFrameworks.ScalaTest, "-l", "EthashMinerSpec"), // miner tests disabled by default
  (Test / testOptions) += Tests
    .Argument(TestFrameworks.ScalaTest, "-l", "IntegrationTest"), // network-dependent tests excluded by default
  // Configure scalacOptions for Scala 3
  scalacOptions := {
    val base = baseScalacOptions
    val optimizations = if (fukuiiDev) Seq.empty else scala3OptimizationsForProd
    base ++ scala3Options ++ optimizations
  },
  (Compile / console / scalacOptions) ~= (_.filterNot(
    Set(
      "-Xfatal-warnings"
    )
  )),
  (Compile / doc / scalacOptions) := baseScalacOptions ++ Seq(
    "-no-link-warnings" // Suppress link resolution warnings for F-bounded polymorphism issues
  ),
  scalacOptions ~= (options => if (fukuiiDev) options.filterNot(_ == "-Xfatal-warnings") else options),
  Test / parallelExecution := true,
  Test / fork := true, // Fork JVM for tests to ensure clean shutdown and avoid resource leak issues
  Test / javaOptions ++= Seq(
    "-Dpekko.coordinated-shutdown.exit-jvm=off", // Prevent CoordinatedShutdown from calling System.exit
    "-Dpekko.coordinated-shutdown.run-by-actor-system-terminate=on", // Ensure proper shutdown on ActorSystem.terminate
    "-Dpekko.jvm-shutdown-hooks=off", // Disable Pekko JVM shutdown hooks that may interfere with test cleanup
    // B-511: a thread that asks for the head's lock while it holds a lock taken inside it throws in tests (CanonicalHeadLock)
    "-Dfukuii.head-lock.order-check=fail",
    // JDK-8385993: C2 ReduceAllocationMerges miscompiles field reads on JDK 23+ (fixed in JDK 28). .jvmopts only
    // reaches the sbt JVM, so forked test JVMs need it here. Order matters: Unlock must precede the diagnostic flag;
    // Ignore keeps JDK 21 (no such flag) starting. Drop once the test JDK carries the fix.
    "-XX:+IgnoreUnrecognizedVMOptions",
    "-XX:+UnlockDiagnosticVMOptions",
    "-XX:-ReduceAllocationMerges"
  ),
  // B-632: the forked test JVM's heap is set here, not left to the JVM, whose default is a quarter of the host's RAM (3 GB
  // in a 12 GB WSL, 4 GB on a GitHub runner, 16 GB on a 64 GB workstation). Measured 2026-12-02 over most of Tier 1 and
  // the SlowTest suites: live heap 0.3-0.45 GB, with one transient peak of 1.46 GB (humongous arrays late in the
  // jsonrpc/db/ledger/vm/mpt/domain suites). 3g is twice that peak. RocksDB's native memory is outside the heap: the fork's
  // RSS reached 4 GB with a 3 GB heap. A job that needs more (a large fixture corpus) sets FUKUII_TEST_HEAP, e.g. `4g`.
  // G1 by name: the JVM picks Serial on a host with one CPU or under 1792 MB. Test / javaOptions is the one list of
  // forked test JVM options: IntegrationTest copies it and passes it to its per-suite forks (B-634, `val node` below).
  Test / javaOptions ++= Seq(
    s"-Xmx${sys.env.getOrElse("FUKUII_TEST_HEAP", "3g")}",
    "-XX:+UseG1GC"
  ),
  // Scoverage's statement/branch instrumentation slows forked test JVMs several-fold; the 3 s TestKit expectMsg
  // defaults in BlockFetcherSpec then time out (observed: 3 failures only when the root module is instrumented).
  // (Classic TestKit and the typed ActorTestKit use separate timefactor keys.) Scale timeouts only while `sbt coverage` is active; normal runs are unchanged.
  // B-125: JDK 24+ warns on stderr the first time Scala 3 lazy vals touch sun.misc.Unsafe. The forked test JVM uses
  // sbt's java, and JDK 22 and older refuse the flag, so add it only when sbt itself runs on 24 or newer.
  Test / javaOptions ++= (if (sys.props("java.specification.version").toDouble >= 24)
                            Seq("--sun-misc-unsafe-memory-access=allow")
                          else Seq.empty),
  Test / javaOptions ++= (if (coverageEnabled.value)
                            Seq("-Dpekko.test.timefactor=4", "-Dpekko.actor.testkit.typed.timefactor=4")
                          else Seq.empty),
  Test / testForkedParallel := false, // Run tests sequentially in the forked JVM to avoid resource contention
  Test / logBuffered := false, // Stream forked JVM test output immediately rather than buffering per-suite
  (Test / testOptions) += Tests.Argument("-oDG"),
  // Ensure JUnit XML report directory exists after `sbt clean` deletes it (forked JVM writes there)
  (Test / testOptions) += {
    val reportsDir = (Test / target).value / "test-reports"
    Tests.Setup(_ => IO.createDirectory(reportsDir))
  },
  // Only publish selected libraries.
  (publish / skip) := true
)

val publishSettings = Seq(
  publish / skip := false,
  crossScalaVersions := supportedScalaVersions // Scala 3 only
)

// Adding an "it" config because in `Dependencies.scala` some are declared with `% "it,test"`
// which would fail if the project didn't have configuration to add to.
val Integration = config("it").extend(Test)

// Library modules live under modules/ in the standard sbt layout (src/main/scala, src/test/scala). Code with no
// dependency on the node lives in its module; see ARCHITECTURE.md at the repository root, "Modules".
// Vendored scalanet modules (from IOHK's scalanet library)
lazy val scalanet = {
  val scalanet = project
    .in(file("modules/scalanet"))
    .configs(Integration)
    .settings(commonSettings("fukuii-scalanet"))
    .settings(inConfig(Integration)(scalafixConfigSettings(Integration)))
    .settings(publishSettings)
    .settings(
      libraryDependencies ++=
        Dependencies.pekko ++
          Dependencies.cats ++
          Dependencies.fs2 ++
          Dependencies.monix ++
          Dependencies.scodec ++
          Dependencies.netty ++
          Dependencies.crypto ++
          Dependencies.jodaTime ++
          Dependencies.ipmath ++
          Dependencies.scaffeine ++
          Dependencies.logging ++
          Dependencies.testing
    )

  scalanet
}

lazy val scalanetDiscovery = {
  val scalanetDiscovery = project
    .in(file("modules/scalanet-discovery"))
    .configs(Integration)
    .dependsOn(scalanet)
    .settings(commonSettings("fukuii-scalanet-discovery"))
    .settings(inConfig(Integration)(scalafixConfigSettings(Integration)))
    .settings(publishSettings)
    .settings(
      Integration / unmanagedSourceDirectories += baseDirectory.value / "src" / "it" / "scala",
      libraryDependencies ++=
        Dependencies.pekko ++
          Dependencies.cats ++
          Dependencies.fs2 ++
          Dependencies.monix ++
          Dependencies.scodec ++
          Dependencies.netty ++
          Dependencies.crypto ++
          Dependencies.jodaTime ++
          Dependencies.ipmath ++
          Dependencies.scaffeine ++
          Dependencies.logging ++
          Dependencies.testing
    )

  scalanetDiscovery
}

lazy val bytes = {
  val bytes = project
    .in(file("modules/bytes"))
    .configs(Integration)
    .settings(commonSettings("fukuii-bytes"))
    .settings(inConfig(Integration)(scalafixConfigSettings(Integration)))
    .settings(publishSettings)
    .settings(
      libraryDependencies ++=
        Dependencies.pekkoUtil ++
          Dependencies.testing
    )

  bytes
}

lazy val crypto = {
  val crypto = project
    .in(file("modules/crypto"))
    .configs(Integration)
    .dependsOn(bytes)
    .settings(commonSettings("fukuii-crypto"))
    .settings(inConfig(Integration)(scalafixConfigSettings(Integration)))
    .settings(publishSettings)
    .settings(
      libraryDependencies ++=
        Dependencies.pekkoUtil ++
          Dependencies.crypto ++
          Dependencies.testing,
      // B-1069, B-872: the native library in the jar, at fukuii-native/<os>-<arch>/ (NativeCrypto.platform). This host's
      // build comes from `cargo build --release` in native/crypto; the other platforms' from native/crypto/dist, where a
      // release puts them. Without either the jar has none, and the JVM code runs.
      Compile / resourceGenerators += Def.task {
        val native = (LocalRootProject / baseDirectory).value / "native" / "crypto"
        val target = (Compile / resourceManaged).value / "fukuii-native"
        val os = sys.props("os.name").toLowerCase match {
          case n if n.startsWith("linux") => "linux"
          case n if n.startsWith("mac")   => "macos"
          case _                          => "windows"
        }
        val arch = if (sys.props("os.arch") == "amd64") "x86_64" else sys.props("os.arch")
        val file = System.mapLibraryName("fukuii_crypto")
        val host = Seq((native / "target" / "release" / file) -> s"$os-$arch/$file")
        val dist = ((native / "dist") ** "*fukuii_crypto.*").get
          .map(f => s"${f.getParentFile.getName}/${f.getName}" -> f)
        // by path in the jar: this host's own build wins over one in dist
        (dist ++ host.map(_.swap)).filter(_._2.isFile).toMap.toSeq.map { case (to, from) =>
          IO.copyFile(from, target / to)
          target / to
        }
      }.taskValue
    )

  crypto
}

lazy val rlp = {
  val rlp = project
    .in(file("modules/rlp"))
    .configs(Integration)
    .dependsOn(bytes)
    .settings(commonSettings("fukuii-rlp"))
    .settings(inConfig(Integration)(scalafixConfigSettings(Integration)))
    .settings(publishSettings)
    .settings(
      libraryDependencies ++=
        Dependencies.pekkoUtil ++
          Dependencies.testing
    )

  rlp
}

lazy val node = {
  val Benchmark = config("benchmark").extend(Test)

  val Evm = config("evm").extend(Test)

  val Rpc = config("rpcTest").extend(Test)

  // Spec 037 S7 (T044): the devp2p / RLPx / eth / snap / discovery hostile-input probe (src/probe/scala). It extends
  // Test, as Rpc does, so it sees the node's own codecs (AuthHandshaker, FrameCodec, the message decoders, the
  // scalanet discovery codec). Run it with `sbt "Probe / runMain com.chipprbots.ethereum.probe.DevP2PProbe ..."`, or
  // through scripts/probe/devp2p_probe.py, which also builds the report.
  val Probe = config("probe").extend(Test)

  val malletDeps = Seq(
    Dependencies.scopt
  ).flatten ++ Seq(
    Dependencies.jline,
    Dependencies.jna
  )

  val dep =
    Seq(
      Dependencies.pekko,
      Dependencies.pekkoHttp,
      Dependencies.apacheCommons,
      Dependencies.apacheHttpClient,
      Dependencies.boopickle,
      Dependencies.cats,
      Dependencies.circe,
      Dependencies.cli,
      Dependencies.crypto,
      Dependencies.dependencies,
      Dependencies.enumeratum,
      Dependencies.fs2,
      Dependencies.guava,
      Dependencies.json4s,
      Dependencies.logging,
      Dependencies.micrometer,
      Dependencies.monix,
      Dependencies.network,
      Dependencies.prometheus,
      Dependencies.rocksDb,
      Dependencies.sangria,
      Dependencies.scaffeine,
      Dependencies.scopt,
      Dependencies.testing,
      Dependencies.blsDifferentialOracles
    ).flatten ++ malletDeps

  // Inert since the Mantis build: these are bare expressions in this block, not settings of the project, so
  // Evm / sourceDirectory stays src/evm (absent) and `Evm / compile` compiles nothing (B-082 follow-up).
  (Evm / test) := (Evm / test).dependsOn(solidityCompile).value
  (Evm / sourceDirectory) := baseDirectory.value / "src" / "evmTest"

  val node = project
    .in(file("."))
    .configs(Integration, Benchmark, Evm, Rpc, Probe)
    .enablePlugins(BuildInfoPlugin)
    .dependsOn(bytes, crypto, rlp, scalanet, scalanetDiscovery)
    // B-633: the root's test units (project/TestUnits.scala). Which tasks reach them is set in the root's settings
    // below: test tasks, formatting, scalafix and clean do; packaging, run, publish and the other configs do not.
    // By id, not by the lazy vals: each unit depends on `node`, so naming them here would make `node`'s initializer
    // re-enter itself (a StackOverflowError when the build loads).
    .aggregate(TestUnits.units.map(u => LocalProject(TestUnits.projectId(u.id))): _*)
    .settings(
      buildInfoKeys ++= Seq[BuildInfoKey](
        name,
        version,
        scalaVersion,
        sbtVersion,
        // engine_getClientVersionV1 requires `commit` to be exactly 8 hex chars
        // (4 bytes per execution-apis spec); 7 trips Lighthouse's length check.
        BuildInfoKey.action("gitHeadCommit")(git.gitHeadCommit.?.value.flatten.map(_.take(8)).getOrElse("unknown")),
        BuildInfoKey.action("gitCurrentBranch") {
          val branch = git.gitCurrentBranch.?.value.getOrElse("")
          if (branch != null && branch.nonEmpty) branch else "unknown"
        },
        BuildInfoKey.action("gitCurrentTags")(git.gitCurrentTags.?.value.getOrElse(Seq.empty).mkString(",")),
        BuildInfoKey.action("gitDescribedVersion")(git.gitDescribedVersion.?.value.flatten.getOrElse("unknown")),
        BuildInfoKey.action("gitUncommittedChanges")(git.gitUncommittedChanges.?.value.getOrElse(false)),
        (Compile / libraryDependencies)
      ),
      buildInfoPackage := "com.chipprbots.ethereum.utils",
      (Test / fork) := true,
      (Compile / buildInfoOptions) += BuildInfoOption.ToMap
    )
    .settings(commonSettings("fukuii"): _*)
    // Spec 037 S9 (B-957): `sbt makeBom` writes the CycloneDX SBOM of the resolved Runtime classpath (fukuii's own
    // modules and every library the distribution ships, with hashes and licences) to target/fukuii-sbom.json. Release
    // and nightly attach it; it replaced the hand-written release SBOM, whose component list was empty.
    .settings(
      bomFileName := "fukuii-sbom.json",
      bomConfigurations := Seq(Runtime)
    )
    .settings(
      // B-633: the root's Test compiles the shared fixtures and the suites no test unit takes; each rootTests* project
      // compiles its own suites (project/TestUnits.scala has the rule).
      Test / unmanagedSources := {
        val base = baseDirectory.value
        val log = streams.value.log
        TestUnits
          .missingSharedSuites(base)
          .foreach(rel => log.warn(s"B-633: TestUnits.sharedSuites lists $rel, which does not exist; remove it"))
        (Test / unmanagedSources).value.filter(f => TestUnits.unitOf(base, f).isEmpty)
      },
      // Aggregation is opt-in, so a task the units must not run stays the root's alone, as before B-633: assembly,
      // dist, the Universal and Docker packages, run, publish, dependencyTree, coverageReport, and the it, benchmark,
      // evm, rpcTest and probe configs (they extend Test, so each is switched off by name).
      aggregate := false,
      Test / aggregate := true, // test, testOnly, testQuick, Test / compile: every unit runs them too
      Test / run / aggregate := false, // Test / runMain runs the oracle seeders, which are root fixtures
      Test / runMain / aggregate := false,
      Test / console / aggregate := false,
      Integration / aggregate := false,
      Benchmark / aggregate := false,
      Evm / aggregate := false,
      Rpc / aggregate := false,
      Probe / aggregate := false,
      clean / aggregate := true,
      scalafmtAll / aggregate := true, // so formatAll, formatCheck, pp and autofix cover the units
      scalafmtCheckAll / aggregate := true,
      scalafixAll / aggregate := true
    )
    .settings(inConfig(Integration)(scalafixConfigSettings(Integration)))
    .settings(inConfig(Evm)(scalafixConfigSettings(Evm)))
    .settings(inConfig(Rpc)(scalafixConfigSettings(Rpc)))
    .settings(inConfig(Probe)(scalafixConfigSettings(Probe)))
    .settings(
      libraryDependencies ++= dep
    )
    .settings(
      executableScriptName := name.value
    )
    .settings(
      inConfig(Integration)(
        Defaults.testSettings
          ++ org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(Integration)
          :+ (parallelExecution := false)
          // B-634: each suite runs in its own fork. Its ForkOptions used to carry only FUKUII_TEST_ID, so the fork got
          // none of Test / javaOptions: no JDK-8385993 C2 workaround, no Pekko shutdown flags, no
          // -Dfukuii.head-lock.order-check=fail, and the JVM's default heap (a quarter of the host's RAM). The
          // config's options are Test's, set here rather than left to delegation, and every fork gets them, so an
          // IntegrationTest fork has the same heap (FUKUII_TEST_HEAP, default 3g) and flags as the Test fork.
          // parallelExecution := false runs the forks one after another, so one test heap is live at a time.
          :+ (javaOptions := (Test / javaOptions).value)
          :+ (testGrouping := {
            val tests = (definedTests).value
            val jvmOptions = javaOptions.value.toVector
            tests.map { test =>
              Tests.Group(
                name = test.name,
                tests = Seq(test),
                runPolicy = Tests.SubProcess(
                  ForkOptions().withRunJVMOptions(
                    jvmOptions :+ s"-DFUKUII_TEST_ID=${System.currentTimeMillis()}-${test.name.hashCode.abs}"
                  )
                )
              )
            }
          })
      ): _*
    )
    .settings(inConfig(Benchmark)(Defaults.testSettings :+ (Test / parallelExecution := true)): _*)
    .settings(inConfig(Evm)(Defaults.testSettings :+ (Test / parallelExecution := true)): _*)
    .settings(inConfig(Rpc)(Defaults.testSettings :+ (Test / parallelExecution := true)): _*)
    .settings(inConfig(Probe)(Defaults.testSettings :+ (Test / parallelExecution := true)): _*)
    // B-082: scalafmt for src/benchmark, src/evmTest and src/rpcTest. sbt-scalafmt sets up Compile and Test only;
    // with these, the root's scalafmtAll and scalafmtCheckAll (and so formatAll, formatCheck and the autofix job)
    // format and check the three configurations too, as IntegrationTest's settings above do for src/it.
    .settings(inConfig(Benchmark)(org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(Benchmark)): _*)
    .settings(inConfig(Rpc)(org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(Rpc)): _*)
    .settings(inConfig(Probe)(org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(Probe)): _*)
    .settings(inConfig(Evm)(org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(Evm)): _*)
    // Evm's own source directory is src/evm, which does not exist (the two settings above `val node` are inert), so
    // scalafmt is pointed at src/evmTest directly. Compiling it is a separate fix: src/evmTest predates GasAmount,
    // CodeHash and the Scala 3 circe, and does not compile.
    .settings(
      Evm / scalafmt / unmanagedSourceDirectories := Seq(baseDirectory.value / "src" / "evmTest" / "scala"),
      Evm / scalafmt / unmanagedSources := ((baseDirectory.value / "src" / "evmTest" / "scala") ** "*.scala").get
    )
    .settings(
      // Packaging
      maintainer := "chippr-robotics@github.com",
      (Compile / mainClass) := Some("com.chipprbots.ethereum.App"),
      (Compile / discoveredMainClasses) := Seq(),
      (Universal / mappings) ++= directory((Compile / resourceDirectory).value / "conf"),
      (Universal / mappings) += (Compile / resourceDirectory).value / "logback.xml" -> "conf/logback.xml",
      bashScriptExtraDefines += """addJava "-Dconfig.file=${app_home}/../conf/app.conf"""",
      bashScriptExtraDefines += """addJava "-Dlogback.configurationFile=${app_home}/../conf/logback.xml"""",
      // CVE-2026-114938: the launcher may run on a host JDK older than 25.0.5.1, whose x86-64 Base64 decode intrinsic
      // can be driven to memory corruption by crafted input. Disabling it costs a slower decoder on a cold path.
      // Remove once no supported JDK predates the fix.
      bashScriptExtraDefines += """addJava "-XX:+UnlockDiagnosticVMOptions"""",
      bashScriptExtraDefines += """addJava "-XX:DisableIntrinsic=_base64_decodeBlock"""",
      // B-1291: glibc keeps the memory that native code (RocksDB, the crypto libraries) has freed; the JVM gives it back
      // every 5 minutes. Only Linux has it: elsewhere the JVM warns that it cannot.
      bashScriptExtraDefines += """if [ "$(uname -s)" = Linux ]; then addJava "-XX:TrimNativeHeapInterval=300000"; fi""",
      // B-125: Scala 3 lazy vals (LazyVals) use sun.misc.Unsafe, and JDK 24+ prints a four-line warning on stderr
      // the first time, over the TUI's first frame. --sun-misc-unsafe-memory-access=allow silences it, but JDK 22 and
      // older refuse to start with it, so add it only when this java accepts it. process_my_args is the template's
      // hook that runs after -java-home has picked java_cmd; it must hand the residual arguments back.
      bashScriptExtraDefines += """process_my_args() {
  case " ${JDK_JAVA_OPTIONS:-} ${JAVA_OPTS:-} " in
    *--sun-misc-unsafe-memory-access=*) ;;
    *) "$java_cmd" --sun-misc-unsafe-memory-access=allow -version >/dev/null 2>&1 &&
         addJava "--sun-misc-unsafe-memory-access=allow" ;;
  esac
  residual_args+=("$@")
}""",
      // B-1293: JAVA_OPTS wins over the launcher's own defaults (the -J lines of conf/application.ini), and an argument
      // (-J...) wins over both: the JVM takes the last of two equal options. The template puts the defaults after
      // JAVA_OPTS, so JAVA_OPTS=-Xmx8g was ignored. The other lines of application.ini go the template's way.
      // With an -Xmx in JAVA_OPTS the default -Xms is left out: the JVM refuses to start with an -Xms above the -Xmx.
      bashScriptExtraDefines += """if [[ -f "$script_conf_file" ]]; then
  launcher_defaults="-XX:+UnlockDiagnosticVMOptions $(tr -d '\r' < "$script_conf_file" | sed -n -E '/^-J/{s/(^|[[:space:]])-J/\1/g;p;}')"
  case " ${JAVA_OPTS:-} " in
    *" -Xmx"*) launcher_defaults="$(printf '%s\n' $launcher_defaults | grep -v '^-Xms')" ;;
  esac
  JAVA_OPTS="$launcher_defaults ${JAVA_OPTS:-}"
fi
loadConfigFile() {
  tr -d '\r' < "$1" | sed '/^#/d;/^-J/d'
}""",
      batScriptExtraDefines += """call :add_java "-Dconfig.file=%APP_HOME%\conf\app.conf"""",
      batScriptExtraDefines += """call :add_java "-Dlogback.configurationFile=%APP_HOME%\conf\logback.xml"""",
      batScriptExtraDefines += """call :add_java "-XX:+UnlockDiagnosticVMOptions"""",
      batScriptExtraDefines += """call :add_java "-XX:DisableIntrinsic=_base64_decodeBlock"""",
      // B-1293: as in the bash launcher. SCRIPT_CONF_FILE is emptied so that the template does not read the file again.
      batScriptExtraDefines += """set _DEFAULT_OPTS=
set _OTHER_ARGS=
set _USER_XMX=
set "_USER_OPTS= !_JAVA_OPTS!"
if not "!_USER_OPTS: -Xmx=!"=="!_USER_OPTS!" set _USER_XMX=1
if exist "%SCRIPT_CONF_FILE%" (
  for /F "tokens=* eol=# usebackq delims=" %%i in ("%SCRIPT_CONF_FILE%") do (
    set "_CONF_LINE=%%i"
    if "!_CONF_LINE:~0,2!"=="-J" (
      if "!_CONF_LINE:~0,6!"=="-J-Xms" if defined _USER_XMX set _CONF_LINE=
      if defined _CONF_LINE set "_DEFAULT_OPTS=!_DEFAULT_OPTS! !_CONF_LINE:-J-=-!"
    ) else (
      set "_OTHER_ARGS=!_OTHER_ARGS! !_CONF_LINE!"
    )
  )
)
set "_JAVA_OPTS=-XX:+UnlockDiagnosticVMOptions !_DEFAULT_OPTS! !_JAVA_OPTS!"
if defined _OTHER_ARGS call :process_args %_OTHER_ARGS%
set SCRIPT_CONF_FILE=""",
      // Keep sbt-native-packager Docker builds on the same supported runtime as the hand-written Dockerfiles.
      // Without this, the plugin default generated `FROM openjdk:8`, which Docker Hub no longer serves.
      dockerBaseImage := "eclipse-temurin:25.0.5.1_2-jre-noble", // CVE-2026-114938 fix
      // Use a wildcard classpath ("lib/*") instead of enumerating every
      // jar by name. The default sbt-native-packager behaviour wrote
      // ~12KB of `-cp lib/jar1;lib/jar2;...` into bin/fukuii.bat (147
      // jars), exceeding cmd.exe's ~8KB command-line limit on Windows
      // so users got "input line is too long / syntax of the command is
      // incorrect" before the JVM even launched. Java accepts `*` as a
      // classpath glob on every supported platform, so this also keeps
      // bin/fukuii (bash) working.
      scriptClasspath := Seq("*"),
      // Assembly configuration
      (assembly / mainClass) := Some("com.chipprbots.ethereum.App"),
      (assembly / assemblyJarName) := s"fukuii-assembly-${version.value}.jar",
      (assembly / assemblyMergeStrategy) := {
        case PathList("META-INF", "MANIFEST.MF")                                       => MergeStrategy.discard
        case PathList("META-INF", xs @ _*) if xs.lastOption.exists(_.endsWith(".SF"))  => MergeStrategy.discard
        case PathList("META-INF", xs @ _*) if xs.lastOption.exists(_.endsWith(".DSA")) => MergeStrategy.discard
        case PathList("META-INF", xs @ _*) if xs.lastOption.exists(_.endsWith(".RSA")) => MergeStrategy.discard
        case PathList("META-INF", "io.netty.versions.properties")                      => MergeStrategy.first
        case PathList("META-INF", "native", xs @ _*)                                   => MergeStrategy.first
        case PathList("META-INF", "native-image", xs @ _*)                             => MergeStrategy.first
        case PathList("META-INF", "versions", xs @ _*)                                 => MergeStrategy.first
        case "module-info.class"                                                       => MergeStrategy.discard
        case "reference.conf"                                                          => MergeStrategy.concat
        case "application.conf"                                                        => MergeStrategy.concat
        case x if x.endsWith(".proto")                                                 => MergeStrategy.first
        case x if x.contains("pekko")                                                  => MergeStrategy.first
        case x if x.contains("akka")                                                   => MergeStrategy.first
        case _                                                                         => MergeStrategy.first
      }
    )

  node

}

// B-633: a test unit compiles the root's suites under some package directories in its own compiler run, so no run holds
// all the root's test sources (project/TestUnits.scala has the rule, the sizes and how to split further). It has no
// sources of its own: its Test sources are the root's src/test/scala filtered to its unit. It depends on the root's
// Test, which keeps the shared fixtures, and gets the same test settings and forked-JVM options (fukuiiBaseSettings:
// heap, G1, the JDK-8385993 workaround, the Pekko shutdown flags, the tag exclusions). The root aggregates every unit,
// so `test`, `testOnly *Foo*`, `Test / compile`, the test tiers, scalafmt and scalafix at the root cover them all.
def rootTestUnit(id: String): Project =
  Project(TestUnits.projectId(id), file("test-units") / id)
    .dependsOn(node % "compile->compile;test->test")
    .settings(fukuiiBaseSettings(s"fukuii-tests-$id"))
    .settings(
      Test / unmanagedSourceDirectories := TestUnits.sourceDirs((node / baseDirectory).value, id),
      Test / unmanagedSources := {
        val base = (node / baseDirectory).value
        val mine = (Test / unmanagedSources).value.filter(f => TestUnits.unitOf(base, f).contains(id))
        // Fail loudly: an empty unit means the rule matched nothing, and the root would be the only one compiling.
        if (mine.isEmpty) sys.error(s"B-633: test unit '$id' has no sources; check project/TestUnits.scala")
        mine
      },
      // The suites read repo-relative paths (src/main/scala, hive/fukuii, specs/, scripts/), so the forked test JVM
      // runs in the repository root, as the root's own fork does; by default it would run in test-units/<id>.
      // testGrouping is what `test` and `testOnly` fork from (IntegrationTest's per-suite forks above use it too).
      Test / testGrouping := {
        val rootDir = (node / baseDirectory).value
        (Test / testGrouping).value.map { group =>
          group.runPolicy match {
            case Tests.SubProcess(opts) => group.withRunPolicy(Tests.SubProcess(opts.withWorkingDirectory(rootDir)))
            case _                      => group
          }
        }
      },
      // JUnit XML goes where the root's goes (target/test-reports), which snap-synctest.yml and windows-bls.yml read.
      // Suite names are unique across units, so the files do not collide.
      Test / testReportsDirectory := (node / Test / testReportsDirectory).value,
      (Test / testOptions) += {
        val reportsDir = (node / Test / testReportsDirectory).value
        Tests.Setup(_ => IO.createDirectory(reportsDir))
      }
    )

lazy val rootTestsSnap = rootTestUnit("snap")
lazy val rootTestsBlockchain = rootTestUnit("blockchain")
lazy val rootTestsConsensus = rootTestUnit("consensus")
lazy val rootTestsVm = rootTestUnit("vm")
lazy val rootTestsJsonrpc = rootTestUnit("jsonrpc")
lazy val rootTestsNetwork = rootTestUnit("network")
lazy val rootTestsDb = rootTestUnit("db")
lazy val rootTestsConsole = rootTestUnit("console")

// B-633: with the root's tests in several projects, an aggregated task would otherwise run them side by side.
// - Two compiler runs at a time: the sbt heap peak is then the two largest units (about 2 GB live by B-632's
//   per-file slope), not every unit at once. 1 is the strict bound; 2 keeps some parallelism on a cold build.
// - One forked test JVM at a time, as before the split: each takes FUKUII_TEST_HEAP (3g) plus RocksDB's native memory,
//   and suites in different forks would race for fixed ports and shared paths under target/.
Global / concurrentRestrictions ++= Seq(
  Tags.limit(Tags.Compile, 2),
  Tags.limit(Tags.ForkedTestGroup, 1)
)

// Coverage-only aggregator. The root project does not `aggregate` the sub-modules (it only dependsOn them), so
// `coverageAggregate` on the root found just the root's scoverage-data. CI runs `coverageAgg/coverageAggregate`
// to merge root + bytes/crypto/rlp/scalanet/scalanetDiscovery into coverageAgg/target/scala-*/scoverage-report/.
// It has no sources and is not published; no other task is routed through it. The root's test units (B-633) need no
// entry: they have no main sources, and the root's instrumented classes record into the root's scoverage-data from
// whichever fork runs them.
lazy val coverageAgg = (project
  .in(file(".coverage-agg")))
  .aggregate(node, bytes, crypto, rlp, scalanet, scalanetDiscovery)
  .settings(
    name := "fukuii-coverage-agg",
    scalaVersion := `scala-3`,
    publish / skip := true
  )

// Scoverage configuration
// Must be ThisBuild-scoped: `sbt coverage` sets ThisBuild / coverageEnabled, and a project-scoped (root) value
// would shadow it, leaving the root module uninstrumented ("No coverage data, skipping reports").
ThisBuild / coverageEnabled := false // Disabled by default, enable with `sbt coverage`
coverageMinimumStmtTotal := 70
coverageFailOnMinimum := true
coverageHighlighting := true
coverageExcludedPackages := Seq(
  "com\\.chipprbots\\.ethereum\\.utils\\.BuildInfo" // BuildInfo generated code
).mkString(";")
coverageExcludedFiles := Seq(
  ".*/src_managed/.*", // All managed sources
  ".*/target/.*/src_managed/.*" // Target managed sources
).mkString(";")

// `Test / compile`, `testOnly`, `test`, `testQuick`, scalafmtAll, scalafmtCheckAll and scalafixAll at the root also run
// in each of the root's test units (B-633), so the aliases below cover every root test source without naming the units.
addCommandAlias(
  "compile-all",
  """; bytes / compile
    |; bytes / Test / compile
    |; crypto / compile
    |; crypto / Test / compile
    |; rlp / compile
    |; rlp / Test / compile
    |; compile
    |; Test / compile
    |; Evm / compile
    |; IntegrationTest / compile
    |; RpcTest / compile
    |; Probe / compile
    |; Benchmark / compile
    |""".stripMargin
)

// prepare PR
addCommandAlias(
  "pp",
  """; compile-all
    |; bytes / scalafmtAll
    |; crypto / scalafmtAll
    |; rlp / scalafmtAll
    |; scalafmtAll
    |; rlp / test
    |; testQuick
    |; IntegrationTest / test
    |""".stripMargin
)

// format all modules
addCommandAlias(
  "formatAll",
  """; compile-all
    |; bytes / scalafixAll
    |; bytes / scalafmtAll
    |; crypto / scalafixAll
    |; crypto / scalafmtAll
    |; rlp / scalafixAll
    |; rlp / scalafmtAll
    |; scalanet / scalafmtAll
    |; scalanetDiscovery / scalafmtAll
    |; scalafixAll
    |; scalafmtAll
    |""".stripMargin
)

// check modules formatting
addCommandAlias(
  "formatCheck",
  """; compile-all
    |; bytes / scalafixAll --check
    |; bytes / scalafmtCheckAll
    |; crypto / scalafixAll --check
    |; crypto / scalafmtCheckAll
    |; rlp / scalafixAll --check
    |; rlp / scalafmtCheckAll
    |; scalanet / scalafmtCheckAll
    |; scalanetDiscovery / scalafmtCheckAll
    |; scalafixAll --check
    |; scalafmtCheckAll
    |""".stripMargin
)

// testAll
addCommandAlias(
  "testAll",
  """; compile-all
    |; rlp / test
    |; bytes / test
    |; crypto / test
    |; scalanetDiscovery / test
    |; test
    |; IntegrationTest / test
    |""".stripMargin
)

// runScapegoat - Run scapegoat analysis on all modules
// It stops at the first module with an Error-level finding (Scala 3 scapegoat raises those as compile errors); the
// nightly runs scripts/ci/sast/run_scapegoat.sh instead, one module per sbt run (spec 037 S4).
// Re-enabled with Scala 3 compatible version 2.x/3.x
addCommandAlias(
  "runScapegoat",
  """; compile-all
    |; bytes / scapegoat
    |; crypto / scapegoat
    |; rlp / scapegoat
    |; scapegoat
    |""".stripMargin
)

// testCoverage - Run tests with coverage
addCommandAlias(
  "testCoverage",
  """; coverage
    |; testAll
    |; coverageReport
    |; coverageAggregate
    |""".stripMargin
)

// testCoverageOff - Run tests without coverage (cleanup)
addCommandAlias(
  "testCoverageOff",
  """; coverageOff
    |; testAll
    |""".stripMargin
)

// ===== Test Tagging Commands (ADR-017) =====
// These commands enable selective test execution based on ScalaTest tags

// testEssential - Tier 1: Essential tests (< 5 minutes)
// Runs fast unit tests, excludes integration and slow tests.
// SlowTest: legitimately too slow for the daily commit gate (runs in testStandard).
// IntegrationTest: network-dependent or actor-choreography tests that belong in Tier 2+.
// SyncTest: complex actor choreography (ADR-017) that times out under CI load.
//   CI runs them in their own job, `Sync Tests (testSync)` in ci.yml (B-1169), and the nightly in testComprehensive.
// DisabledTest: tests explicitly turned off (timing-flaky / WIP) — the tag exists to keep
//   them out of the gate; see the silenced-test inventory before un-silencing.
// DifferentialTest: spec 021's full GT-2 suites (>= 10^7 cases per operation, minutes of CPU). Their fast siblings
//   stay in this tier; the full ones run in CI's own step (nightly, and on PRs touching domain/UInt256* or vm/).
// BenchmarkTest: wall-clock assertions (TuiRenderBenchmarkSpec's render medians), which a slow or shared CI runner
//   fails without any change to the code (B-555: 3.09, 6.16 and 3.92 ms against a 3 ms bound). Tier 3 per ADR TEST-002;
//   testComprehensive runs them, and so do `sbt pp` and `testOnly *TuiRender*` locally. Their deterministic parts stay
//   here, untagged.
// crypto runs without DifferentialTest too: ECDSARecoveryDifferentialFullSpec (B-870) compares secp256k1 recovery
//   with the pre-B-870 code on over 100,000 recoveries; ECDSARecoveryDifferentialSpec, its subset, stays in this tier.
//   The full suite runs in CI's own step (PRs touching ECDSASignature.scala or the suites) and weekly in
//   testComprehensive (nightly.yml).
// The exclusions and the sub-module commands live in project/Tier1Shards.scala, which CI's shards share.
addCommandAlias(
  "testEssential",
  (Seq("compile-all", s"testOnly -- ${Tier1Shards.Exclusions}") ++ Tier1Shards.ModuleCommands.map(_._2))
    .mkString("; ", "; ", "")
)

// B-937: Tier 1 split for CI. Each line of project/tier1-shards.txt becomes `testEssentialShard-<shard>`, which runs
// testEssential's suites for that shard's members without compile-all (CI's build job compiles everything once).
// Together the shards run what testEssential runs: the build does not load unless every member is in one shard.
val tier1ShardsFile = file("project") / "tier1-shards.txt"
val tier1Shards = {
  val shards = Tier1Shards.load(tier1ShardsFile)
  Tier1Shards.validate(tier1ShardsFile, shards)
  shards
}
tier1Shards.flatMap(s => addCommandAlias(s"testEssentialShard-${s.id}", Tier1Shards.aliasFor(s)))

// testStandard - Tier 2: Standard tests (< 30 minutes)
// Runs unit and integration tests. Excludes only Tier 3 tests:
// BenchmarkTest/EthereumTest: the 3-hour compliance suite — belongs in testComprehensive only.
// DifferentialTest: spec 021's full GT-2 suites, run by their own CI step (see testEssential).
addCommandAlias(
  "testStandard",
  """; compile-all
    |; testOnly -- -l BenchmarkTest -l EthereumTest -l SyncTest -l DisabledTest -l DifferentialTest
    |""".stripMargin
)

// testComprehensive - Tier 3: Comprehensive tests (< 3 hours)
// Runs all tests including the ethereum/tests compliance suite. No exclusions.
addCommandAlias(
  "testComprehensive",
  """; compile-all
    |; rlp / test
    |; bytes / test
    |; crypto / test
    |; scalanetDiscovery / test
    |; testOnly
    |; IntegrationTest / testOnly
    |""".stripMargin
)

// testEthSmoke - Fast ETH-path smoke target (< 60s)
// Runs only EthSmoke-tagged vectors in the IntegrationTest config to exercise the ETH
// execution path (chainId=1, forTimestamp dispatch) below testComprehensive.
// Mirrors the testEssential pattern (compile-all + filtered testOnly), but scoped to
// IntegrationTest and using an inclusion filter (-n EthSmoke) instead of exclusions.
addCommandAlias(
  "testEthSmoke",
  """; compile-all
    |; IntegrationTest / testOnly -- -n EthSmoke
    |""".stripMargin
)

// Module-specific test commands
addCommandAlias("testCrypto", "testOnly -- -n CryptoTest")
addCommandAlias("testVM", "testOnly -- -n VMTest")
addCommandAlias("testNetwork", "testOnly -- -n NetworkTest")
addCommandAlias("testDatabase", "testOnly -- -n DatabaseTest")
addCommandAlias("testRLP", "testOnly -- -n RLPTest")
addCommandAlias("testMPT", "testOnly -- -n MPTTest")
addCommandAlias("testEthereum", "testOnly -- -n EthereumTest")
// Domain test commands — added in P12 (tag taxonomy audit)
// ConsensusTest (284), RPCTest (219), OlympiaTest (201), StateTest (63), SyncTest (84)
addCommandAlias("testConsensus", "testOnly -- -n ConsensusTest")
addCommandAlias("testRPC", "testOnly -- -n RPCTest")
addCommandAlias("testState", "testOnly -- -n StateTest")
addCommandAlias("testOlympia", "testOnly -- -n OlympiaTest")
addCommandAlias("testSync", "testOnly -- -n SyncTest")

// Scapegoat configuration for Scala 3
(ThisBuild / scapegoatVersion) := "3.4.1" // scalac-scapegoat-plugin is published per full Scala version; 3.4.1 has _3.9.0
scapegoatReports := Seq("xml", "html")
scapegoatConsoleOutput := false
scapegoatDisabledInspections += "UnsafeTraversableMethods" // the root's alone; AvoidRequire is every module's
scapegoatIgnoredFiles := Seq(
  ".*/src_managed/.*",
  ".*/BuildInfo\\.scala"
)
