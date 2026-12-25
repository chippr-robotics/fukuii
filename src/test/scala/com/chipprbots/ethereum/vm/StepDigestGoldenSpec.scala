package com.chipprbots.ethereum.vm

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import scala.util.control.NonFatal

import com.typesafe.scalalogging
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.helpers.NOPLogger

import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.ExecPathCorpus.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** Spec 039 S0 (FR-001 to FR-003): the interpreter's behaviour before spec 039, recorded.
  *
  * `src/test/resources/vm/step-digests/spec039.tsv` has one row for each chain and program: how many steps a traced run
  * takes, the SHA-256 of those steps, and the SHA-256 of an untraced run's final state ([[StepDigest]] says what is in
  * each). [[ExecPathEquivalenceSpec]] compares two loops that share `OpCode.execute`; this compares `execute` with what
  * it did, so it sees a wrong charge, a wrong `pc` or a changed halt in either loop.
  *
  * The table is not to be regenerated to make a change pass. A slice that changes a row says why in its PR (FR-003). To
  * rewrite it on purpose, run this spec with `FUKUII_STEP_DIGEST_REGEN=1` in the environment; that run fails after
  * writing, so that no run that wrote its own expectation is green.
  */
// scalastyle:off magic.number
class StepDigestGoldenSpec extends AnyFlatSpec with Matchers:

  private val Resource: String = "vm/step-digests/spec039.tsv"
  private val RegenSwitch: String = "FUKUII_STEP_DIGEST_REGEN"

  // ── The rows ─────────────────────────────────────────────────────────────────────────────────────────────────────

  /** ETC with Wasp where the matrix has it and Stinger a million blocks later. A shipped conf cannot schedule Stinger
    * (B-925); the schedule itself can. `EvmConfig.StingerOverlay` is the identity until EIP-8141's ETC profile lands,
    * so today these rows are Wasp's under another block number.
    */
  private val stinger: Chain =
    val block = EtcForkMatrix.BastionZeroTestBlock + 1_000_000
    val config = EtcForkMatrix.shipped.copy(etcForkSchedule =
      EtcForkSchedule(
        wasp = Some(ForkActivation.AtBlock(EtcForkMatrix.BastionZeroTestBlock)),
        stinger = Some(ForkActivation.AtBlock(block))
      )
    )
    val header = EtcForkMatrix.BastionZero.header.copy(number = BlockNumber(block))
    config.etcForkSchedule.isStingerActive(block, header.unixTimestamp) shouldBe true
    Chain("ETC Stinger", EvmConfig.forBlock(block, header.unixTimestamp, config), header)

  /** Sepolia with Bogota a million seconds after Amsterdam: no shipped conf schedules it. It has the instructions of
    * EIP-8141 and EIP-7851, and is the only chain a frame transaction runs on.
    */
  private val bogota: Chain =
    val sepolia = PinHarness.sepolia
    val timestamp = sepolia.forkTimestamps.amsterdamTimestamp.get + 1_000_000
    val config = sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(timestamp)))
    val header = PinHarness.header(PinHarness.sepoliaAmsterdam._2.number.value, timestamp)
    val evmConfig = EvmConfig.forBlock(header.number.value, header.unixTimestamp, config)
    evmConfig.eip8141Enabled shouldBe true
    Chain("ETH Bogota", evmConfig, header)

  /** The chains under the table's own names, which do not follow a renamed era. */
  private val named: Seq[(String, Chain)] =
    val etc = Seq("etc-frontier", "etc-homestead", "etc-eip160", "etc-atlantis", "etc-agharta", "etc-phoenix") ++
      Seq("etc-magneto", "etc-mystique", "etc-spiral", "etc-wasp")
    val eth = Seq("eth-cancun", "eth-osaka", "eth-amsterdam")
    val (etcChains, ethChains) = chains.splitAt(EtcForkMatrix.eras.size)
    etcChains should have size etc.size
    ethChains should have size eth.size
    (etc.zip(etcChains) :+ ("etc-stinger" -> stinger)) ++ eth.zip(ethChains) :+ ("eth-bogota" -> bogota)

  private val programs: Seq[Case] =
    (groups ++ StepDigestPrograms.groups ++ StepDigestEthPrograms.groups).flatMap(_._2)

  final private case class Row(chain: String, program: String, steps: String, stepDigest: String, finalDigest: String):
    def key: (String, String) = (chain, program)
    def line: String = Seq(chain, program, steps, stepDigest, finalDigest).mkString("\t")

  /** A VM whose log is off whatever the test run's logback says: without a tracer, every frame is unwatched. */
  final private class QuietVM(tracer: Option[ExecutionTracer]) extends VM[MockWorldState, MockStorage](tracer):
    override protected val log: scalalogging.Logger = scalalogging.Logger(NOPLogger.NOP_LOGGER)

  /** Far above any program's steps (the longest takes about 13,000). A defect can turn a loop into one that only its
    * gas would end, and 2^63 - 1 gas ends nothing: the traced run stops here instead, and the row says so.
    */
  private val StepLimit: Int = 1_000_000

  /** One program on one chain. `state` is absent if the run threw. */
  final private case class Run(
      chain: String,
      program: Case,
      row: Row,
      completed: Set[OpCode],
      state: Option[PS],
      tracedFinal: String
  ):
    def aborted: Boolean = state.isEmpty

  private def execute(c: Chain, p: Case, tracer: Option[ExecutionTracer]): (PS, String) =
    val recorder = Option.when(c.config.amsterdamEnabled)(new BlockAccessRecorder)
    val state = finalState(new QuietVM(tracer), contextOf(c, p, recorder = recorder))
    (state, StepDigest.sha256(StepDigest.finalText(state, recorder)))

  /** Every program on every chain that has its opcodes, traced and then untraced. A run that throws is a row too, one
    * that matches nothing in the table, so that a defect is reported by all the rows it changes and not by the first.
    */
  private lazy val runs: Seq[Run] =
    for
      (name, c) <- named
      p <- programs if p.runsOn(c)
    yield
      val tracer = new StepDigest.Tracer(StepLimit)
      try
        val (_, tracedFinal) = execute(c, p, Some(tracer))
        val (state, finalDigest) = execute(c, p, None)
        val row = Row(name, p.name, StepDigest.num(tracer.steps), tracer.digest, finalDigest)
        Run(name, p, row, tracer.completed.toSet, Some(state), tracedFinal)
      catch
        case NonFatal(e) =>
          val row = Row(name, p.name, s"${StepDigest.num(tracer.steps)}, then ${e.getClass.getSimpleName}", "-", "-")
          Run(name, p, row, tracer.completed.toSet, None, "-")

  private lazy val actual: Seq[Row] = runs.map(_.row)

  // ── The table ────────────────────────────────────────────────────────────────────────────────────────────────────

  private def recorded: Seq[Row] =
    val in = Option(getClass.getResourceAsStream(s"/$Resource")).getOrElse(fail(s"$Resource is missing"))
    val text =
      try new String(in.readAllBytes(), StandardCharsets.UTF_8)
      finally in.close()
    text.linesIterator.toSeq.map { line =>
      line.split('\t') match
        case Array(chain, program, steps, stepDigest, finalDigest) =>
          Row(chain, program, steps, stepDigest, finalDigest)
        case _ => fail(s"$Resource: not a row: $line")
    }

  private def write(path: Path, rows: Seq[Row]): Path =
    Files.createDirectories(path.getParent)
    Files.write(path, rows.map(_.line + "\n").mkString.getBytes(StandardCharsets.UTF_8))

  private def differences(expected: Seq[Row], found: Seq[Row]): Seq[String] =
    val was = expected.map(r => r.key -> r).toMap
    val is = found.map(r => r.key -> r).toMap
    val changed = for
      now <- found
      before <- was.get(now.key) if before != now
    yield
      val what = Seq(
        Option.when(now.steps != before.steps)(s"steps ${before.steps} -> ${now.steps}"),
        Option.when(now.stepDigest != before.stepDigest)("step digest"),
        Option.when(now.finalDigest != before.finalDigest)("final digest")
      ).flatten
      s"${now.chain} | ${now.program}: ${what.mkString(", ")}"
    val missing = expected.filterNot(r => is.contains(r.key)).map(r => s"${r.chain} | ${r.program}: no longer run")
    val extra = found.filterNot(r => was.contains(r.key)).map(r => s"${r.chain} | ${r.program}: not in the table")
    changed ++ missing ++ extra

  private val Shown = 40

  "The interpreter" should "reproduce every recorded step digest and final-state digest" taggedAs (
    UnitTest,
    VMTest
  ) in {
    if sys.env.get(RegenSwitch).contains("1") then
      runs.filter(_.aborted).map(_.row.line) shouldBe empty
      val path = write(Paths.get("src", "test", "resources").resolve(Resource), actual)
      fail(s"$RegenSwitch=1: wrote ${actual.size} rows to $path. Review the diff and run again without the switch")
    val expected = recorded
    val found = differences(expected, actual)
    if found.nonEmpty then
      val out = write(Paths.get("target", "spec039-actual", "spec039.tsv"), actual)
      val more = if found.size > Shown then s"\n  ... and ${found.size - Shown} more" else ""
      fail(
        s"${found.size} rows differ from $Resource (this run's table is in $out):\n  " +
          found.take(Shown).mkString("\n  ") + more
      )
    // the same rows in the same order, so a row recorded twice fails too
    expected.map(_.key) shouldBe actual.map(_.key)
  }

  "The corpus" should "do on every chain what each program's name says, traced or not" taggedAs (
    UnitTest,
    VMTest
  ) in {
    // so that no row records an early failure the row is not about
    for run <- runs do
      withClue(s"${run.chain}, ${run.program.name}: ") {
        run.program.expect(run.state.getOrElse(fail(run.row.steps)))
        run.tracedFinal shouldBe run.row.finalDigest
      }
  }

  it should "have the pinned number of programs and rows" taggedAs (UnitTest, VMTest) in {
    programs.map(_.name).distinct should have size programs.size
    programs.filter(_.name.exists(_.isControl)) shouldBe empty
    // pinned, so that a row no longer run on a chain is a failure even in a regenerated table
    programs should have size 677
    val rows = actual.groupMapReduce(_.chain)(_ => 1)(_ + _)
    named.map { case (name, _) => name -> rows(name) } shouldBe Seq(
      "etc-frontier" -> 262,
      "etc-homestead" -> 276,
      "etc-eip160" -> 278,
      "etc-atlantis" -> 329,
      "etc-agharta" -> 346,
      "etc-phoenix" -> 348,
      "etc-magneto" -> 348,
      "etc-mystique" -> 348,
      "etc-spiral" -> 352,
      "etc-wasp" -> 378,
      "etc-stinger" -> 378,
      "eth-cancun" -> 474,
      "eth-osaka" -> 519,
      "eth-amsterdam" -> 646,
      "eth-bogota" -> 677
    )
    actual should have size 5959
  }

  it should "complete a step of every instruction that spec 039 updates in place, on every chain" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val completed = runs.groupMapReduce(_.chain)(_.completed)(_ ++ _)
    for (name, c) <- named do
      val inPlace = (0 to 0xff).flatMap(b => c.config.opCodeFor(b.toByte)).filter {
        case _: StackOnlyOp | _: ImmediateStackOp | JUMP | JUMPI => true
        case _                                                   => false
      }
      withClue(s"$name: ") {
        inPlace.size should be > 90
        inPlace.filterNot(completed(name).contains) shouldBe empty
      }
  }

  it should "complete a step of every other instruction too, on every ETH chain" taggedAs (UnitTest, VMTest) in {
    val completed = runs.groupMapReduce(_.chain)(_.completed)(_ ++ _)
    for (name, c) <- named if c.config.blockchainConfig.isEthereum do
      // these two never complete without an error
      val all = (0 to 0xff).flatMap(b => c.config.opCodeFor(b.toByte)).filterNot(Set[OpCode](REVERT, INVALID))
      withClue(s"$name: ")(all.filterNot(completed(name).contains) shouldBe empty)
  }
