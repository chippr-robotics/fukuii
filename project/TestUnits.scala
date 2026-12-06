import java.io.File
import java.nio.file.Path

// B-633: the root module's test sources compile in several sbt projects ("test units"), not in one compiler run.
//
// Why: Scala 3 runs each phase over every compilation unit before the next phase, so one `Test / compile` keeps the
// trees of all its files live until the backend. With 1,198 root test sources that peaked at about 5.8 GB of sbt heap
// (B-632), growing about 4.5 MB per file. Each test unit is its own compiler run, so the peak follows the largest
// unit, not the sum.
//
// No file moves. build.sbt applies this rule to src/test/scala: the root's `Test / unmanagedSources` keeps the files
// with no unit, and each `rootTests<Id>` project keeps its own.
//   1. A suite file (name ends in Spec, Specs, Suite, Test or Tests) under one of a unit's package directories is
//      compiled by that unit. The longest matching directory wins, so `snap` takes blockchain/sync/snap from
//      `blockchain`.
//   2. Everything else stays in the root's Test: every fixture and helper (a file whose name is not a suite's), every
//      file outside the units' directories, and the suites in `sharedSuites`. Each unit depends on the root with
//      "test->test", so it sees all of them, and so do IntegrationTest, Benchmark and RpcTest, which extend the root's
//      Test.
//
// A unit sees the root's Test and itself, never another unit. When a suite starts to use a definition that lives in a
// suite file of another unit (a companion object, or a class defined next to the suite), its unit fails to compile
// with "Not found". Move the definition to a fixture file, or add the suite file to `sharedSuites`. A root fixture that
// uses a definition in a unit's suite file fails the root's compile the same way.
//
// Sizes on 2026-12-02 (1,198 files, 326,605 lines): root 254 files (13.7% of the lines), consensus 193 (16.8%), snap
// 147 (18.2%), vm 124 (8.0%), jsonrpc 114 (12.2%), network 110 (7.9%), db 106 (7.4%), blockchain 84 (10.5%), console 66
// (5.3%). Keep each unit under about 350 files or a quarter of the lines; split a unit by package when it grows past
// that. A unit id here needs its `rootTests<Id>` project in build.sbt, and the reverse.
object TestUnits {

  final case class TestUnit(id: String, packageDirs: Seq[String])

  // The directory the units' package directories are relative to.
  val PackageRoot: String = "src/test/scala/com/chipprbots/ethereum"

  val units: Seq[TestUnit] = Seq(
    TestUnit("snap", Seq("blockchain/sync/snap")),
    TestUnit("blockchain", Seq("blockchain")),
    TestUnit("consensus", Seq("consensus", "ledger")),
    TestUnit("vm", Seq("vm", "domain", "mpt")),
    TestUnit("jsonrpc", Seq("jsonrpc")),
    TestUnit("network", Seq("network")),
    TestUnit("db", Seq("db")),
    TestUnit("console", Seq("console"))
  )

  // Suite files, relative to PackageRoot, that stay in the root's Test because another unit or a root fixture uses a
  // definition in them. They still run, in the root's test fork.
  val sharedSuites: Set[String] = Set(
    // the root's CheckpointUnifiedKit uses CheckpointImporterSpec.FixedDataSource
    "blockchain/checkpoint/CheckpointImporterSpec.scala",
    // snap's SNAPPivotBodyFinalizeSpec uses StoredBodyCheckSpec.withdrawalsPivot
    "blockchain/sync/StoredBodyCheckSpec.scala",
    // blockchain's PowEscalationFeedSpec uses PowForkChoiceSpec.NoCoin
    "consensus/PowForkChoiceSpec.scala",
    // db's PathStagedBlockSpec uses RecordingDataSource, which is defined in this file
    "ledger/BlockExecutionSpec.scala"
  )

  private val SuiteName = """.*(Spec|Specs|Suite|Test|Tests)\.scala""".r

  private def isSuite(fileName: String): Boolean = SuiteName.pattern.matcher(fileName).matches()

  private def norm(f: File): Path = f.toPath.toAbsolutePath.normalize

  // The sbt project id of unit `id`, e.g. rootTestsSnap. build.sbt's root aggregates the units by this id.
  def projectId(id: String): String = s"rootTests${id.capitalize}"

  // The source directories of unit `id`: the subtrees of the root's src/test/scala that it filters.
  def sourceDirs(rootBase: File, id: String): Seq[File] =
    units.find(_.id == id) match {
      case Some(u) => u.packageDirs.map(d => new File(rootBase, s"$PackageRoot/$d"))
      case None    => sys.error(s"B-633: no test unit '$id' in project/TestUnits.scala")
    }

  // The unit that compiles `file`, or None when the root's Test compiles it.
  def unitOf(rootBase: File, file: File): Option[String] = {
    val root = norm(new File(rootBase, PackageRoot))
    val path = norm(file)
    if (!path.startsWith(root)) None
    else {
      val rel = root.relativize(path).toString.replace(File.separatorChar, '/')
      if (sharedSuites.contains(rel) || !isSuite(path.getFileName.toString)) None
      else {
        val matches = for {
          u <- units
          d <- u.packageDirs
          if rel.startsWith(d + "/")
        } yield (d.length, u.id)
        if (matches.isEmpty) None else Some(matches.maxBy(_._1)._2)
      }
    }
  }

  // sharedSuites entries whose file is gone: the list is stale. build.sbt warns; nothing breaks.
  def missingSharedSuites(rootBase: File): Seq[String] =
    sharedSuites.toSeq.sorted.filterNot(rel => new File(rootBase, s"$PackageRoot/$rel").isFile)
}
