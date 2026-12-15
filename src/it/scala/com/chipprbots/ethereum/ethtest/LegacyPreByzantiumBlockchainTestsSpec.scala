package com.chipprbots.ethereum.ethtest

import java.io.File
import java.io.PrintWriter

import scala.io.Source

import io.circe.Json
import io.circe.parser.parse

import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.consensus.validators.BlockValidator
import com.chipprbots.ethereum.consensus.validators.SignedTransactionValidator
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.domain.ChainId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** Runs the pre-Byzantium slice (Frontier, Homestead, EIP150, EIP158) of the ethereum/legacytests BlockchainTests
  * through the in-process block-execution path, with full post-execution validation (state root, receipts root, gas,
  * bloom) on every block.
  *
  * Pre-Byzantium receipts carry the intermediate post-transaction STATE ROOT rather than a status byte, so this slice
  * is the only one that checks per-transaction state byte-for-byte — which is exactly the rule set ETC mainnet history
  * below Atlantis executes under.
  *
  * The fixtures are not vendored. Point `FUKUII_LEGACY_TESTS_DIRS` at one or more (colon-separated)
  * `<Era>/BlockchainTests` checkouts of https://github.com/ethereum/legacytests; the spec cancels when none is present.
  * Do not use the `ets/tests/LegacyTests` tree: the submodule is pinned at ethereum/tests 5490db3 (May 2021), whose
  * copy predates legacytests 7cee603/1938508 (PR #5, April 2024), the EIP-7610 refill of 10 CREATE/CREATE2 collision
  * fixtures (InitCollision, create2collisionStorage, RevertInCreateInInit(Create2), dynamicAccountOverwriteEmpty), so
  * its copies of those expect the pre-EIP-7610 result (B-619). Since B-723 that is fukuii's result too, and the pinned
  * legacytests' refilled vectors are the known failures; the spec still refuses such a root, as a stale corpus is not
  * the one the ratchet is kept against.
  *
  * CI runs it nightly (`.github/workflows/ethereum-tests-nightly.yml`, job `legacy-blockchain-tests`) over a sparse
  * checkout of legacytests pinned by commit, with `FUKUII_LEGACY_TESTS_REQUIRED=1`.
  *
  * Optional: `FUKUII_LEGACY_TESTS_FILTER` (regex on the test name), `FUKUII_LEGACY_TESTS_REPORT` (file receiving one
  * line per failing test), `FUKUII_LEGACY_TESTS_VECTORS` (file appended with one `network, name, file, PASS|FAIL` line
  * per vector run, by both slices, the file relative to the legacytests root; spec 018 T007's per-vector diff) and
  * `FUKUII_LEGACY_TESTS_NETWORK_TYPE=ETC`.
  *
  * Blocks that the fixture marks invalid (`expectException*`, or carrying only raw `rlp`) are not imported: they are
  * never part of the canonical chain, so the valid blocks around them still determine the expected state. This runner
  * therefore checks valid-block execution only; rejection of the invalid blocks is covered by hive `consensus`.
  */
class LegacyPreByzantiumBlockchainTestsSpec extends EthereumTestsSpec:
  import LegacyPreByzantiumBlockchainTestsSpec.*

  private val defaultNetworks = Set("Frontier", "Homestead", "EIP150", "EIP158")

  /** Byzantium..Berlin: the block-number-dispatched ETH forks whose rules ETC runs as Atlantis, Agharta, Phoenix and
    * Magneto. (London and later are not modelled faithfully by `TestConverter`.)
    */
  private val postByzantiumNetworks = Set("Byzantium", "Constantinople", "ConstantinopleFix", "Istanbul", "Berlin")

  /** `FUKUII_LEGACY_TESTS_NETWORKS` (comma-separated) replaces a slice's network set, e.g. to replay the post-merge
    * copies of a vector. Such runs are report-only: the known-failure ratchets are not enforced.
    */
  private val networksOverride: Option[Set[String]] =
    sys.env.get("FUKUII_LEGACY_TESTS_NETWORKS").map(_.split(",").map(_.trim).filter(_.nonEmpty).toSet)

  /** `FUKUII_LEGACY_TESTS_NETWORK_TYPE=ETC` re-runs a slice under the ETC network type (TestConverter forces ETH), i.e.
    * the configuration ETC history is executed with. The fixtures encode ETH rules, so such runs are report-only;
    * compare their report with the ETH run's.
    */
  private val etcNetworkType: Boolean = sys.env.get("FUKUII_LEGACY_TESTS_NETWORK_TYPE").contains("ETC")

  /** `FUKUII_LEGACY_TESTS_REQUIRED=1`, as the nightly CI job sets it (B-429): a root of `FUKUII_LEGACY_TESTS_DIRS` that
    * is not a directory, no root at all, or a slice that runs no vector FAILS the slice instead of cancelling it, so a
    * checkout that went missing cannot pass as a green run.
    */
  private val required: Boolean = sys.env.get("FUKUII_LEGACY_TESTS_REQUIRED").contains("1")

  private def configFor(network: String, fixtureChainId: Option[BigInt]): BlockchainConfig =
    val cfg = TestConverter.networkToConfig(network, baseBlockchainConfig)
    val networkType = if etcNetworkType then NetworkType.ETC else cfg.networkType
    // The fixtures are mainnet-ETH vectors: chain id 1 (as hive's genesis sets it) unless the fixture's
    // `config.chainid` says otherwise. The base config's chain id is ETC's, which breaks EIP-155 signatures and CHAINID.
    val chainId = ChainId(fixtureChainId.getOrElse(BigInt(1)))
    cfg.copy(networkType = networkType, chainId = chainId)

  private def fixtureChainId(test: Json): Option[BigInt] =
    test.hcursor.downField("config").downField("chainid").as[String].toOption.map { hex =>
      BigInt(hex.stripPrefix("0x"), 16)
    }

  private def canonicalBlocksOnly(test: Json): Json =
    test.hcursor
      .downField("blocks")
      .withFocus(_.mapArray(_.filter { block =>
        block.asObject.exists(o => o.contains("blockHeader") && !o.keys.exists(_.startsWith("expectException")))
      }))
      .top
      .getOrElse(test)

  /** The VM recurses once per call frame, and the 1024-deep call fixtures overflow the default 1 MiB test-thread stack
    * (the node itself runs with -Xss2M, see hive/fukuii/fukuii.sh). Execute on a thread with a larger stack.
    */
  private def onLargeStack[A](body: => A): Either[Throwable, A] =
    var result: Option[Either[Throwable, A]] = None
    val thread = new Thread(
      null,
      () =>
        result = Some(
          try Right(body)
          catch case t: Throwable => Left(t)
        ),
      "legacy-blockchain-test",
      64L * 1024 * 1024
    )
    thread.start()
    thread.join()
    result.get

  private def jsonFiles(root: File): Seq[File] =
    if root.isDirectory then root.listFiles().toSeq.sortBy(_.getName).flatMap(jsonFiles)
    else if root.getName.endsWith(".json") then Seq(root)
    else Seq.empty

  /** Runs every fixture of the slice under the roots in `FUKUII_LEGACY_TESTS_DIRS` and enforces the ratchet against
    * `knownFailures` — unless `FUKUII_LEGACY_TESTS_NETWORKS` overrides the network set (report-only).
    */
  private def runSlice(defaultSlice: Set[String], knownFailures: Set[String]): Unit =
    val sliceNetworks = networksOverride.getOrElse(defaultSlice)
    val enforce = networksOverride.isEmpty && !etcNetworkType
    val listed = sys.env
      .get("FUKUII_LEGACY_TESTS_DIRS")
      .toSeq
      .flatMap(_.split(":").toSeq)
      .filter(_.nonEmpty)
      .map(new File(_))
    val roots = listed.filter(_.isDirectory)
    if required then
      // CI (B-429): a missing or partial checkout fails, it does not cancel
      withClue("FUKUII_LEGACY_TESTS_REQUIRED is set: every root of FUKUII_LEGACY_TESTS_DIRS must be a directory: ") {
        listed should not be empty
        listed.filterNot(_.isDirectory).map(_.getPath) shouldBe empty
      }
    // B-619: the ets/tests submodule's LegacyTests copy (ethereum/tests 5490db3) predates the EIP-7610 refill of
    // legacytests, so its collision vectors disagree with the pinned legacytests the ratchet below is kept against
    // (since B-723 the pinned copy's refilled vectors are the known failures). Refuse it loudly.
    withClue("FUKUII_LEGACY_TESTS_DIRS points into the stale ets/tests/LegacyTests copy; use ethereum/legacytests: ") {
      listed.map(_.getCanonicalPath).filter(_.contains("/ets/tests/LegacyTests")) shouldBe empty
    }
    assume(roots.nonEmpty, "FUKUII_LEGACY_TESTS_DIRS not set or not a directory")
    val nameFilter = sys.env.get("FUKUII_LEGACY_TESTS_FILTER").map(_.r)

    // Failures stream to the report as they happen, so a crashed fork still leaves evidence.
    val report = sys.env.get("FUKUII_LEGACY_TESTS_REPORT").map(path => new PrintWriter(path))
    val vectors =
      sys.env.get("FUKUII_LEGACY_TESTS_VECTORS").map(path => new PrintWriter(new java.io.FileWriter(path, true)))
    val counts = scala.collection.mutable.Map.empty[String, (Int, Int)].withDefaultValue((0, 0))
    val failures = scala.collection.mutable.ArrayBuffer.empty[String]
    val ran = scala.collection.mutable.Set.empty[String]
    var mirroredFixtures, mirroredUnits = 0
    var mirroredReads = 0L

    for
      root <- roots
      file <- jsonFiles(root)
    do
      val source = Source.fromFile(file)
      val text =
        try source.mkString
        finally source.close()
      val suite = parse(text).flatMap(_.as[Map[String, Json]]).fold(e => fail(s"$file: $e"), identity)
      for (name, raw) <- suite.toSeq.sortBy(_._1) do
        val network = raw.hcursor.downField("network").as[String].getOrElse("")
        if sliceNetworks.contains(network) && nameFilter.forall(_.findFirstIn(name).isDefined) then
          val result = canonicalBlocksOnly(raw).as[BlockchainTest] match
            case Left(err)   => Left(s"decode: ${err.getMessage}")
            case Right(test) =>
              // EthereumTestExecutor.executeTest re-derives the config from the network name, so the helper is
              // driven directly. executeAndValidateBlock checks state root, receipts root, gasUsed and bloom on
              // every block; the last imported block must also be the fixture's `lastblockhash`.
              val expectedHead = raw.hcursor.downField("lastblockhash").as[String].toOption.map(_.stripPrefix("0x"))
              // A Throwable escaping execution (e.g. OutOfMemoryError on a memory-expansion fixture) is recorded as
              // this test's failure — it still fails the ratchet — instead of aborting the remaining fixtures.
              val helper = new ReceiptValidatingHelper(using configFor(network, fixtureChainId(raw)))
              val executed = onLargeStack(helper.setupAndExecuteTest(test.pre, test.blocks, test.genesisBlockHeader))
              // Spec 018 T026: the fixtures the position mirror ran on, and what it saw.
              helper.mirrorFigures.foreach { (units, reads) =>
                mirroredFixtures += 1
                mirroredUnits += units
                mirroredReads += reads
              }
              executed.left.map(t => s"uncaught ${t.getClass.getName}: ${t.getMessage}").flatten.flatMap { _ =>
                val headers = (test.genesisBlockHeader.toSeq ++ test.blocks.map(_.blockHeader))
                  .map(TestConverter.toBlockHeader)
                // Fork-choice fixtures (side chains, reorgs) import non-canonical blocks too; their head is decided
                // by total difficulty, which this sequential runner does not model — only linear chains are checked.
                val linear = headers.zip(headers.drop(1)).forall { case (parent, child) => parent.isParentOf(child) }
                val head = headers.lastOption.map(_.hashAsHexString.stripPrefix("0x"))
                if !linear || expectedHead.isEmpty || head == expectedHead then Right(())
                else Left(s"head ${head.getOrElse("none")} != lastblockhash ${expectedHead.get}")
              }
          ran += name
          vectors.foreach { out =>
            val relative = root.getParentFile.getParentFile.toPath.relativize(file.toPath).toString
            out.println(s"$network\t$name\t$relative\t${if result.isRight then "PASS" else "FAIL"}")
            out.flush()
          }
          val (p, f) = counts(network)
          result match
            case Right(_) => counts(network) = (p + 1, f)
            case Left(err) =>
              counts(network) = (p, f + 1)
              val line = s"$network\t$name\t${file.getPath}\t${err.linesIterator.nextOption().getOrElse("")}"
              failures += line
              report.foreach { out =>
                out.println(line); out.flush()
              }

    sliceNetworks.toSeq.sorted.foreach { n =>
      val (p, f) = counts(n)
      info(s"$n: ${p + f} run, $p passed, $f failed")
    }
    val (tp, tf) = counts.values.foldLeft((0, 0)) { case ((a, b), (p, f)) => (a + p, b + f) }
    if required then
      withClue("FUKUII_LEGACY_TESTS_REQUIRED is set, and the slice ran no vector: ")(tp + tf should be > 0)
    info(s"TOTAL: ${tp + tf} run, $tp passed, $tf failed")
    info(
      s"POSITION MIRROR: $mirroredFixtures fixtures mirrored (the rest are not one chain), $mirroredUnits units kept, " +
        s"$mirroredReads reads checked"
    )
    report.foreach { out =>
      try
        sliceNetworks.toSeq.sorted.foreach { n =>
          val (p, f) = counts(n); out.println(s"# $n run=${p + f} passed=$p failed=$f")
        }
      finally out.close()
    }
    vectors.foreach(_.close())
    failures.take(50).foreach(f => info(s"FAIL $f"))

    // Ratchet: no failure outside the known list, and a known failure that starts passing must be removed from it.
    if enforce then
      val failedNames = failures.map(_.split('\t')(1)).toSet
      val unexpected = failures.filterNot { f =>
        val name = f.split('\t')(1)
        knownFailures.contains(name) || HeapBound.contains(name)
      }
      unexpected shouldBe empty
      withClue("known failures that now pass (remove them from the known list): ") {
        (knownFailures.intersect(ran) -- failedNames).toSeq.sorted shouldBe empty
      }

  "Legacy pre-Byzantium BlockchainTests" should "execute every valid block of the Frontier/Homestead/EIP150/EIP158 slice" taggedAs (
    EthereumTest,
    SlowTest
  ) in {
    runSlice(defaultNetworks, KnownFailures)
  }

  "Legacy Byzantium..Berlin BlockchainTests" should "execute every valid block of the Byzantium..Berlin slice" taggedAs (
    EthereumTest,
    SlowTest
  ) in {
    runSlice(postByzantiumNetworks, KnownFailuresPostByzantium)
  }

object LegacyPreByzantiumBlockchainTestsSpec:

  /** Fixtures whose outcome depends on the test JVM's heap, not on consensus logic: exempt from both ratchet checks.
    * randomStatetest94 expands EVM memory to ~1.5 GB (header gasUsed 0x0449e8c0a3dd); with `Memory`'s ByteString
    * representation it passes under -Xmx4g in-process and exhausts the heap below that (hive runs it under a smaller
    * heap and fails there too). Tracked as a memory-footprint issue, not a rule divergence.
    */
  val HeapBound: Set[String] =
    Seq("Homestead", "Byzantium", "Constantinople", "ConstantinopleFix").map(n => s"randomStatetest94_$n").toSet

  /** Divergences of the Byzantium..Berlin slice (legacytests 1f581b8c, Constantinople + Cancun BlockchainTests). The 63
    * it held before, the EIP-2681 CREATE/CREATE2 nonce-cap class, pass since `VM.create` applies the cap on every fork
    * (B-432).
    *
    * The 61 below are the vectors legacytests PR #5 refilled for EIP-7610 (a CREATE onto an account with storage but no
    * nonce or code collides). fukuii applies EIP-684's rule alone (nonce or code) since B-723, the owner's decision of
    * 2026-12-12 to follow go-ethereum master, which has dropped EIP-7610's storage condition and skips the same
    * families as "Broken tests" (tests/state_test.go, tests/block_test.go). Every one fails on the block's gas used.
    * The names are the failures of this slice run over those fixture files at 1f581b8c (Constantinople tree:
    * stSStoreTest/InitCollision_d0..3, stCreate2/create2collisionStorage_d0..2 and RevertInCreateInInitCreate2_d0,
    * stRevertTest/RevertInCreateInInit_d0, stExtCodeHash/dynamicAccountOverwriteEmpty_d0; Cancun tree: the same five
    * families and their Paris copies). The pre-Byzantium slice passes them all.
    */
  val KnownFailuresPostByzantium: Set[String] = Set(
    "InitCollisionParis_d0g0v0_Berlin",
    "InitCollisionParis_d0g0v0_Istanbul",
    "InitCollisionParis_d1g0v0_Berlin",
    "InitCollisionParis_d1g0v0_Istanbul",
    "InitCollisionParis_d2g0v0_Berlin",
    "InitCollisionParis_d2g0v0_Istanbul",
    "InitCollisionParis_d3g0v0_Berlin",
    "InitCollisionParis_d3g0v0_Istanbul",
    "InitCollision_d0g0v0_Berlin",
    "InitCollision_d0g0v0_Constantinople",
    "InitCollision_d0g0v0_ConstantinopleFix",
    "InitCollision_d0g0v0_Istanbul",
    "InitCollision_d1g0v0_Berlin",
    "InitCollision_d1g0v0_Constantinople",
    "InitCollision_d1g0v0_ConstantinopleFix",
    "InitCollision_d1g0v0_Istanbul",
    "InitCollision_d2g0v0_Berlin",
    "InitCollision_d2g0v0_Constantinople",
    "InitCollision_d2g0v0_ConstantinopleFix",
    "InitCollision_d2g0v0_Istanbul",
    "InitCollision_d3g0v0_Berlin",
    "InitCollision_d3g0v0_Constantinople",
    "InitCollision_d3g0v0_ConstantinopleFix",
    "InitCollision_d3g0v0_Istanbul",
    "RevertInCreateInInitCreate2Paris_d0g0v0_Berlin",
    "RevertInCreateInInitCreate2Paris_d0g0v0_Istanbul",
    "RevertInCreateInInitCreate2_d0g0v0_Berlin",
    "RevertInCreateInInitCreate2_d0g0v0_Constantinople",
    "RevertInCreateInInitCreate2_d0g0v0_ConstantinopleFix",
    "RevertInCreateInInitCreate2_d0g0v0_Istanbul",
    "RevertInCreateInInit_Paris_d0g0v0_Berlin",
    "RevertInCreateInInit_Paris_d0g0v0_Istanbul",
    "RevertInCreateInInit_d0g0v0_Berlin",
    "RevertInCreateInInit_d0g0v0_Byzantium",
    "RevertInCreateInInit_d0g0v0_Constantinople",
    "RevertInCreateInInit_d0g0v0_ConstantinopleFix",
    "RevertInCreateInInit_d0g0v0_Istanbul",
    "create2collisionStorageParis_d0g0v0_Berlin",
    "create2collisionStorageParis_d0g0v0_Istanbul",
    "create2collisionStorageParis_d1g0v0_Berlin",
    "create2collisionStorageParis_d1g0v0_Istanbul",
    "create2collisionStorageParis_d2g0v0_Berlin",
    "create2collisionStorageParis_d2g0v0_Istanbul",
    "create2collisionStorage_d0g0v0_Berlin",
    "create2collisionStorage_d0g0v0_Constantinople",
    "create2collisionStorage_d0g0v0_ConstantinopleFix",
    "create2collisionStorage_d0g0v0_Istanbul",
    "create2collisionStorage_d1g0v0_Berlin",
    "create2collisionStorage_d1g0v0_Constantinople",
    "create2collisionStorage_d1g0v0_ConstantinopleFix",
    "create2collisionStorage_d1g0v0_Istanbul",
    "create2collisionStorage_d2g0v0_Berlin",
    "create2collisionStorage_d2g0v0_Constantinople",
    "create2collisionStorage_d2g0v0_ConstantinopleFix",
    "create2collisionStorage_d2g0v0_Istanbul",
    "dynamicAccountOverwriteEmpty_Paris_d0g0v0_Berlin",
    "dynamicAccountOverwriteEmpty_Paris_d0g0v0_Istanbul",
    "dynamicAccountOverwriteEmpty_d0g0v0_Berlin",
    "dynamicAccountOverwriteEmpty_d0g0v0_Constantinople",
    "dynamicAccountOverwriteEmpty_d0g0v0_ConstantinopleFix",
    "dynamicAccountOverwriteEmpty_d0g0v0_Istanbul"
  )

  /** Pre-existing divergences of the Frontier/Homestead/EIP150/EIP158 slice (legacytests 1f581b8c). Empty: the 22 it
    * held, the same EIP-2681 class, pass (B-432). A new divergence is added here by name, each a separate consensus
    * fix.
    */
  val KnownFailures: Set[String] = Set.empty

  /** `EthereumTestHelper` inherits `MockValidatorsAlwaysSucceed`, under which `executeAndValidateBlock` checks only
    * gasUsed and the state root: the receipts root and logs bloom are never compared, so a wrong intermediate state
    * root in a pre-Byzantium receipt passes silently. Swap in the real block-body/receipt and transaction validators.
    * Header and ommer validation stay mocked — the fixtures are NoProof (zero nonce/mixHash) and carry no Ethash seal.
    */
  object ReceiptValidatingValidators extends MockValidatorsAlwaysSucceed:
    override val blockValidator: BlockValidator = StdBlockValidator
    override val signedTransactionValidator: SignedTransactionValidator = StdSignedTransactionValidator

  final class ReceiptValidatingHelper(using BlockchainConfig) extends EthereumTestHelper:
    override lazy val validators: Validators = ReceiptValidatingValidators
