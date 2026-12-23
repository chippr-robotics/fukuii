package com.chipprbots.ethereum.nodebuilder

import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.pekko.util.ByteString

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.db.storage.history.HistoryPolicy
import com.chipprbots.ethereum.db.storage.pathstate.StateImportIncomplete
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.HistoryPoint
import com.chipprbots.ethereum.utils.InstanceConfig

/** Spec 018 T295 (C9a PR3, Bc-B1): the history policy is checked in Phase -1 of `StdNode.start()`. Each refusal stops
  * the start with the dedicated refusal, before anything in `StdNode.scala`'s start after the allowlist check has run
  * (TLS, the identity reload, the TUI, the metrics listener, the start-up repairs, the genesis load, the stored-body
  * repair, the chain import, P2P, the RPC servers, the sync controller) and with nothing written. What starts: an
  * absent header at the cutoff, `none` on a datadir with a recorded cutoff (kept as the floor, one WARN), a datadir
  * that holds history below a new cutoff (one WARN); on a proof-of-stake chain `pivot` or a young custom point WARN
  * once.
  */
class HistoryStartupRefusalSpec extends AnyFlatSpec with Matchers:

  private val chain: Vector[com.chipprbots.ethereum.domain.Block] =
    BlockHelpers.genesis +: BlockHelpers.generateChain(12, BlockHelpers.genesis).toVector

  private val now: Long = 2_000_000_000L
  private val windowDays: Long = HistoryPolicy.ConsensusClientServingWindowSeconds / 86400

  /** A datadir holding the headers of `chain` up to `best`, with what a sync recorded. */
  final private class Datadir(layout: Boolean, best: Int = 12, timestamps: Long = now):
    val node: EphemOnLayout = new EphemOnLayout:
      def pathLive: Boolean = layout
    val appState: AppStateStorage = node.storagesInstance.storages.appStateStorage
    chain.take(best + 1).foreach { b =>
      node.blockchainWriter.storeBlockHeader(b.header.copy(unixTimestamp = Timestamp(timestamps))).commit()
    }
    // the headers were restamped: the chain is read by number from here on
    private val stored: Vector[BlockHeader] =
      (0 to best).toVector.flatMap(n => node.blockchainReader.getBlockHeaderByNumber(n))
    def headerAt(n: Int): BlockHeader = stored(n)
    appState.putBestBlockNumber(best).commit()

    def checked(
        raw: String,
        points: Map[String, HistoryPoint] = Map.empty,
        fullSyncCertain: Boolean = false,
        proofOfStake: Boolean = false
    ): Option[String] =
      val base = Config.blockchains.blockchainConfig.copy(historyPoints = points)
      val config = if proofOfStake then base.copy(terminalTotalDifficulty = Some(BigInt(0))) else base
      StdNode.historyRefusal(
        ConfigFactory.parseString(s"""history.chain = "$raw""""),
        "test",
        config,
        appState,
        n => node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = fullSyncCertain,
        nowSeconds = now
      )

    def point(n: Int): String = s"$n:0x${com.chipprbots.ethereum.utils.Hex.toHexString(headerAt(n).hash.value.toArray)}"

  /** The WARNs the history check logs while `body` runs (the test logging config keeps the root at ERROR). */
  private def warnings[A](body: => A): (A, Seq[String]) =
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    val history = LoggerFactory.getLogger("com.chipprbots.ethereum.db.storage.history").asInstanceOf[LogbackLogger]
    val before = history.getLevel
    history.setLevel(Level.WARN)
    history.addAppender(appender)
    try
      val result = body
      (result, appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage))
    finally
      history.detachAppender(appender)
      history.setLevel(before)

  private def refused(outcome: Option[String], words: String*): Unit =
    val message = outcome.getOrElse(fail("the start was not refused"))
    message should startWith("Refusing to start:")
    words.foreach(w => message should include(w))

  // ── refusals ──────────────────────────────────────────────────────────────────────────────────────────────────────

  for pathLive <- EphemOnLayout.Both do
    "The history check at start" should s"refuse a policy that does not resolve, naming the value, and write nothing ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      refused(d.checked("merge"), "fukuii.history.chain = \"merge\"", "no merge point on this chain")
      refused(d.checked("12"), "needs its block hash")
      refused(d.checked("bogus"), "\"bogus\" is not a history mode")
      d.appState.getHistoryCutoff() shouldBe None
    }

    it should s"refuse pivot when a sync from genesis is certain and no pivot is recorded ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive, best = 0)
      refused(d.checked("pivot", fullSyncCertain = true), "pivot", "a full sync has no pivot")
      d.appState.getHistoryCutoff() shouldBe None
    }

    it should s"refuse pivot on a synced datadir that recorded no pivot ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive, best = 12)
      refused(d.checked("pivot"), "records no SNAP hand-off", "best block is 12")
      // a checkpoint import that recorded no cutoff (one older than C9a PR4) has no anchor either
      d.appState.snapSyncDone().commit()
      refused(d.checked("pivot"), "checkpoint import", "recorded no history cutoff")
    }

    it should s"start pivot on a fresh datadir, record nothing, and leave the cutoff to the hand-off (PR4) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive, best = 0)
      d.checked("pivot") shouldBe None
      d.appState.getHistoryCutoff() shouldBe None
      d.appState.historyPolicy shouldBe HistoryPolicy.Pivot
    }

    it should s"refuse a datadir pruned beyond the configured cutoff ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.recordHistoryCutoff(HistoryCutoff(8, d.headerAt(8).hash.value)).commit()
      refused(d.checked(d.point(5)), "keeps history only from block 8", "pruned beyond requested history")
      // a lower named point too
      refused(d.checked("merge", points = Map("merge" -> HistoryPoint(5, d.headerAt(5).hash.value))), "block 8")
      d.appState.getHistoryCutoff().map(_.number) shouldBe Some(BigInt(8))
    }

    it should s"refuse another cutoff at the recorded block ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.recordHistoryCutoff(HistoryCutoff(8, d.headerAt(8).hash.value, anchored = true)).commit()
      refused(d.checked(d.point(8)), "another cutoff at the same block")
    }

    it should s"refuse a canonical header at the cutoff with another hash ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val other = "0x" + "77" * 32
      refused(d.checked(s"6:$other"), "canonical block 6 is", "not on this chain")
      refused(
        d.checked("osaka", points = Map("osaka" -> HistoryPoint(6, ByteString(Array.fill(32)(0x77.toByte))))),
        "block 6"
      )
      d.appState.getHistoryCutoff() shouldBe None
    }

    it should s"refuse pivot whose recorded anchor is not the canonical block under it ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState
        .recordHistoryCutoff(HistoryCutoff(9, ByteString(Array.fill(32)(0x66.toByte)), anchored = true))
        .commit()
      refused(d.checked("pivot"), "canonical block 8")
    }

    // ── starts ────────────────────────────────────────────────────────────────────────────────────────────────────────

    it should s"start with an absent header at the cutoff, and record it with the cursors raised in one write ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive, best = 0)
      val ahead = "500:0x" + "42" * 32
      d.checked(ahead) shouldBe None
      d.appState.getHistoryCutoff() shouldBe Some(HistoryCutoff(500, ByteString(Array.fill(32)(0x42.toByte))))
      d.appState.getBackfillBestBody() shouldBe BigInt(499)
      d.appState.getBackfillBestReceipt() shouldBe BigInt(499)
      // a second start records nothing new and says nothing
      val (again, warned) = warnings(d.checked(ahead))
      again shouldBe None
      warned.filter(_.contains("[HISTORY]")) shouldBe empty
    }

    it should s"start none on a datadir with a recorded cutoff, keeping it as the floor, with one WARN ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val recorded = HistoryCutoff(8, d.headerAt(8).hash.value)
      d.appState.recordHistoryCutoff(recorded).commit()
      val (outcome, warned) = warnings(d.checked("none"))
      outcome shouldBe None
      d.appState.getHistoryCutoff() shouldBe Some(recorded)
      d.appState.historyFloor shouldBe BigInt(8)
      warned.count(_.contains("kept as the floor")) shouldBe 1
    }

    it should s"start a datadir that holds history below a new cutoff, with one WARN ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val (outcome, warned) = warnings(d.checked(d.point(6)))
      outcome shouldBe None
      d.appState.getHistoryCutoff().map(_.number) shouldBe Some(BigInt(6))
      warned.count(_.contains("already holds bodies and receipts below it")) shouldBe 1
    }

    it should s"adopt a recorded SNAP hand-off as pivot's anchor: cutoff P + 1, P's hash ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.putSnapSyncPivotBlock(7).and(d.appState.snapSyncDone()).commit()
      d.checked("pivot") shouldBe None
      d.appState.getHistoryCutoff() shouldBe Some(HistoryCutoff(8, d.headerAt(7).hash.value, anchored = true))
    }

    it should s"WARN once on a proof-of-stake chain for pivot and for a custom point younger than the serving window ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val young = new Datadir(pathLive, timestamps = now - 86400)
      young.appState.putSnapSyncPivotBlock(7).and(young.appState.snapSyncDone()).commit()
      val (_, pivotWarned) = warnings(young.checked("pivot", proofOfStake = true))
      pivotWarned.count(_.contains("consensus client")) shouldBe 1

      val recent = new Datadir(pathLive, timestamps = now - 86400)
      warnings(recent.checked(recent.point(5), proofOfStake = true))._2
        .count(_.contains(s"$windowDays days")) shouldBe 1

      val old = new Datadir(pathLive, timestamps = now - 200 * 86400)
      warnings(old.checked(old.point(5), proofOfStake = true))._2.count(_.contains("consensus client")) shouldBe 0

      // a named point, and any point on a proof-of-work chain, is no such case
      val named = new Datadir(pathLive, timestamps = now - 86400)
      val p = HistoryPoint(5, named.headerAt(5).hash.value)
      warnings(named.checked("osaka", points = Map("osaka" -> p), proofOfStake = true))._2
        .count(_.contains("consensus client")) shouldBe 0
      val pow = new Datadir(pathLive, timestamps = now - 86400)
      warnings(pow.checked(pow.point(5)))._2.count(_.contains("consensus client")) shouldBe 0
    }

    it should s"be inert with none on a datadir that recorded no cutoff: nothing written, nothing said ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val (outcome, warned) = warnings(d.checked("none"))
      outcome shouldBe None
      d.appState.getHistoryCutoff() shouldBe None
      d.appState.historyFloor shouldBe BigInt(0)
      d.appState.getBackfillBestBody() shouldBe BigInt(0)
      warned.filter(_.contains("[HISTORY]")) shouldBe empty
      // and a missing key is none
      StdNode.historyRefusal(
        ConfigFactory.empty(),
        "test",
        Config.blockchains.blockchainConfig,
        d.appState,
        _ => None,
        fullSyncCertain = true
      ) shouldBe None
    }

    // ── where it runs ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** The production node with its history policy refused: every start step it reaches is recorded. */
    def refusedConfig(chainName: String, transactions: Int): com.typesafe.config.Config =
      Config.config
        .withValue("history.chain", ConfigValueFactory.fromAnyRef(chainName))
        .withValue("history.transactions", ConfigValueFactory.fromAnyRef(transactions))

    final class RefusedNode(chainName: String, layout: Boolean, transactions: Int = 0)
        extends StdNode(new InstanceConfig(refusedConfig(chainName, transactions)))
        with EphemOnLayout:
      def pathLive: Boolean = layout
      // EphemBlockchainTestSetup's provider would put the test suite's shared config back
      override lazy val instanceConfig: InstanceConfig =
        new InstanceConfig(refusedConfig(chainName, transactions))
      val steps = new ConcurrentLinkedQueue[String]()
      override lazy val ioRuntime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      implicit override def blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig
      override def startIdentityReload(): Unit = steps.add("identity-reload"): Unit
      override def repairStoredBodies(): Unit = steps.add("repair-stored-bodies"): Unit
      override def deriveHistoryRange(): Unit = steps.add("derive-history-range"): Unit

    "StdNode.start" should s"refuse a history policy in Phase -1, before any step after the allowlist check, writing nothing ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val node = new RefusedNode("spiral-and-more", pathLive)
      val refusal = the[EngineApiStartupRefusal] thrownBy node.start()
      refusal.getMessage should startWith("Refusing to start: fukuii.history.chain = \"spiral-and-more\"")
      // TLS is checked and the identity reload started right after the history check; the stored-body repair and the
      // history range come after the genesis load: none of them ran
      node.steps.asScala.toList shouldBe Nil
      val appState = node.storagesInstance.storages.appStateStorage
      appState.getHistoryCutoff() shouldBe None
      appState.getBestBlockNumber() shouldBe BigInt(0)
      node.blockchainReader.getBlockHeaderByNumber(0) shouldBe None // no genesis was loaded
    }

    it should s"set the transaction-index window from history.transactions at the start, before any writer of bodies ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val node = new RefusedNode("spiral-and-more", pathLive, transactions = 2350000)
      a[EngineApiStartupRefusal] should be thrownBy node.start()
      node.storagesInstance.storages.appStateStorage.txIndexWindow shouldBe BigInt(2350000)
      new RefusedNode(
        "spiral-and-more",
        pathLive
      ).storagesInstance.storages.appStateStorage.txIndexWindow shouldBe BigInt(0)
    }

    it should s"refuse a canonical header at the cutoff with another hash, through the node's own start ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      // the Phase -1 caller of the cutoff check (HistoryCutoff.contradictedBy), reached through StdNode.start: the node's
      // number index names another block at the configured cutoff
      val wrongHash = "0x" + "77" * 32
      val node = new RefusedNode(s"3:$wrongHash", pathLive)
      val held = chain(3).header
      node.blockchainWriter.storeBlockHeader(held).commit()
      val refusal = the[EngineApiStartupRefusal] thrownBy node.start()
      refusal.getMessage should include(s"canonical block 3 is ${held.hashAsHexString}")
      node.steps.asScala.toList shouldBe Nil
      node.storagesInstance.storages.appStateStorage.getHistoryCutoff() shouldBe None
    }

    // B-1145: refused before the history check, which sets the transaction-index window and may record a cutoff
    if pathLive then
      it should "refuse a datadir whose offline import did not finish before any step writes to the database" taggedAs UnitTest in {
        val node = new RefusedNode("none", pathLive, transactions = 2350000)
        val appState = node.storagesInstance.storages.appStateStorage
        appState.put(StateImportIncomplete.Key, "v1:41").commit()
        def written =
          node.storagesInstance.dataSource.storage.map((k, v) => ByteString(k.array()) -> ByteString(v)).toMap
        val before = written
        val refusal = the[EngineApiStartupRefusal] thrownBy node.start()
        refusal.getMessage should startWith(
          "Refusing to start: An offline chain import into this data directory did not"
        )
        refusal.getMessage should include("fukuii.state.import.accept-incomplete = true")
        node.steps.asScala.toList shouldBe Nil
        written shouldBe before
        appState.txIndexWindow shouldBe BigInt(0)
      }
