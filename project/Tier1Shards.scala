import java.io.File

import scala.io.Source

/** B-937: Tier 1 (testEssential) split into shards that CI runs as parallel jobs. The map is project/tier1-shards.txt;
  * this reads it, checks it, and gives each member's sbt command. The tag exclusions are testEssential's, so a shard
  * runs exactly what testEssential runs for its members.
  */
object Tier1Shards {

  /** testEssential's exclusions for the root and its test units (build.sbt explains each tag). */
  val Exclusions: String =
    "-l SlowTest -l IntegrationTest -l SyncTest -l DisabledTest -l DifferentialTest -l BenchmarkTest"

  /** The sub-modules testEssential runs, in its order, with their commands. */
  val ModuleCommands: Seq[(String, String)] = Seq(
    "rlp" -> "rlp / test",
    "bytes" -> "bytes / test",
    // ECDSARecoveryDifferentialFullSpec (B-870) runs in its own CI step; build.sbt's testEssential comment has why.
    "crypto" -> "crypto / testOnly -- -l DifferentialTest",
    "scalanetDiscovery" -> "scalanetDiscovery / test"
  )

  final case class Shard(id: String, members: Seq[String])

  private val ShardId = "[a-z][a-z0-9]*".r

  def load(file: File): Seq[Shard] = {
    val src = Source.fromFile(file, "UTF-8")
    val lines =
      try src.getLines().toList
      finally src.close()
    lines.zipWithIndex.flatMap { case (raw, i) =>
      val line = raw.takeWhile(_ != '#').trim
      if (line.isEmpty) None
      else
        line.split(":", 2) match {
          case Array(id, rest) if ShardId.pattern.matcher(id.trim).matches() =>
            Some(Shard(id.trim, rest.trim.split("\\s+").filter(_.nonEmpty).toSeq))
          case _ => sys.error(s"B-937: ${file.getName}:${i + 1}: expected `<shard>: <member> ...`, got `$raw`")
        }
    }
  }

  /** Fails the build load unless every member is known and appears in exactly one shard. */
  def validate(file: File, shards: Seq[Shard]): Unit = {
    val expected = (Seq("node") ++ TestUnits.units.map(_.id) ++ ModuleCommands.map(_._1)).toSet
    val all = shards.flatMap(_.members)
    val problems = Seq(
      shards.groupBy(_.id).collect { case (id, ss) if ss.size > 1 => s"shard `$id` is defined twice" },
      shards.collect { case s if s.members.isEmpty => s"shard `${s.id}` has no members" },
      all.groupBy(identity).collect { case (m, ms) if ms.size > 1 => s"`$m` is in more than one shard" },
      (all.toSet -- expected).toSeq.sorted.map(m => s"`$m` is not node, a test unit or a testEssential sub-module"),
      (expected -- all.toSet).toSeq.sorted.map(m => s"`$m` is in no shard, so CI would not run its Tier 1 suites")
    ).flatten
    if (shards.isEmpty) sys.error(s"B-937: ${file.getPath} defines no shard")
    if (problems.nonEmpty) sys.error(problems.mkString(s"B-937: ${file.getPath}:\n  ", "\n  ", ""))
  }

  /** The sbt command for one member. The root's `Test / aggregate` is true, so `node / testOnly` would run every test
    * unit too; the shard alias turns that off first (see `aliasFor`).
    */
  def command(member: String): String =
    ModuleCommands.toMap.getOrElse(
      member,
      if (member == "node") s"node / testOnly -- $Exclusions"
      else s"${TestUnits.projectId(member)} / testOnly -- $Exclusions"
    )

  /** The alias body for one shard. No compile-all: CI's build job compiles and checks everything once. */
  def aliasFor(shard: Shard): String = {
    val noAggregate =
      if (shard.members.contains("node")) Seq("set node / Test / testOnly / aggregate := false") else Seq.empty
    (noAggregate ++ shard.members.map(command)).mkString("; ", "; ", "")
  }
}
