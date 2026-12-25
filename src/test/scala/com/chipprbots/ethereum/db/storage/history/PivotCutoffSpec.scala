package com.chipprbots.ethereum.db.storage.history

import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe as TypedTestProbe
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestActor.AutoPilot
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.compiletime.asMatchable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.RecordHistoryCutoff
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.HeaderChainCheck
import com.chipprbots.ethereum.blockchain.sync.snap.PlacedRoots
import com.chipprbots.ethereum.blockchain.sync.snap.PosHeaderFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.Command
import com.chipprbots.ethereum.blockchain.sync.snap.UnifiedHandOff
import com.chipprbots.ethereum.consensus.pow.blocks.OmmersSeqEnc
import com.chipprbots.ethereum.consensus.pow.validators.OmmersValidator
import com.chipprbots.ethereum.consensus.pow.validators.StdOmmersValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.AppStateStorage.Keys
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** Spec 018 T334 (C9a PR4, decision 1a; F-B1, F-B2, F-B3): `pivot`, the cutoff a SNAP hand-off records.
  *
  *   - At a hand-off at P the record is (P + 1, anchored on P's hash), with the cursors raised to P, in the hand-off's
  *     own write; nothing before it (a re-peg records nothing).
  *   - A re-SNAP to P2 keeps the number and never lowers it. Whether every block from the cutoff to P2 is held is
  *     judged by a walk of parent hashes down from P2 (`ancestry-not-index.md`), never by number: held, the cutoff
  *     stays and its anchor is the new chain's block under it; not held, it rises to P2 + 1 through the intent write,
  *     before the hand-off.
  *   - The header download from genesis runs and is exact; an anchored cutoff is the node's own record, so a branch
  *     that forks below it is followed and the hand-off re-anchors it.
  *   - `none` records nothing and raises nothing.
  *
  * On both state layouts ([[EphemOnLayout]]). The hand-off itself, through a SNAP controller, is in
  * [[PivotCutoffHandOffSpec]] and [[PivotCutoffUnifiedHandOffSpec]] below.
  */
class PivotCutoffSpec extends AnyFlatSpec with Matchers:
  import PivotCutoff.AtHandOff

  /** The chain the node follows: genesis and 30 blocks. P = 10, the first hand-off. */
  private val main: Vector[Block] =
    BlockHelpers.genesis +: BlockHelpers.generateChain(30, BlockHelpers.genesis).toVector
  private val P = 10

  /** Another chain, from block `n` of `main` up, `length` blocks. */
  private def branchFrom(n: Int, length: Int): Vector[Block] =
    main.take(n + 1) ++ BlockHelpers.generateChain(length, main(n)).toVector

  final private class Datadir(layout: Boolean):
    val node: EphemOnLayout = new EphemOnLayout:
      def pathLive: Boolean = layout
    val appState: AppStateStorage = node.storagesInstance.storages.appStateStorage
    private val writer = node.blockchainWriter
    private val reader = node.blockchainReader

    /** Headers of `chain` up to `to`, in the index of blocks by number, as the validated header download writes them.
      */
    def headers(chain: Vector[Block], to: Int): Unit =
      chain.take(to + 1).foreach(b => writer.storeBlockHeader(b.header).commit())

    /** Headers stored by hash only: a side chain's. */
    def sideHeaders(chain: Vector[Block], from: Int, to: Int): Unit =
      (from to to).foreach(n => writer.storeBlockHeaderByHashOnly(chain(n).header).commit())

    /** Bodies and receipts of `chain` from `from` to `to`: blocks the node imported. */
    def held(chain: Vector[Block], from: Int, to: Int): Unit =
      (from to to).foreach { n =>
        writer.storeBlockBody(chain(n).hash, chain(n).body).and(writer.storeReceipts(chain(n).hash, Nil)).commit()
      }

    /** The decision as the hand-off makes it: the policy in force, over the node's own reader. */
    def decide(policy: HistoryPolicy, pivot: BlockHeader): AtHandOff =
      appState.setHistoryPolicy(policy)
      PivotCutoff.atHandOff(appState, pivot, reader)

    def record(c: HistoryCutoff): Unit = appState.recordHistoryCutoff(c).commit()

    /** The SNAP hand-off's view of history over this datadir, as SnapFinalization builds it. */
    def handOff: PivotCutoff.HandOff = new PivotCutoff.HandOff(appState, reader)

  private def anchoredOn(chain: Vector[Block], n: Int): HistoryCutoff =
    HistoryCutoff(n + 1, chain(n).hash.value, anchored = true)

  for pathLive <- EphemOnLayout.Both do
    val on = EphemOnLayout.name(pathLive)

    // ── the first hand-off ─────────────────────────────────────────────────────────────────────────────────────────────

    "A SNAP hand-off at P with pivot" should s"record (P + 1, anchored on P's hash), never the hash of P + 1 $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, P)
      val decision = d.decide(HistoryPolicy.Pivot, main(P).header)
      decision shouldBe AtHandOff.Record(anchoredOn(main, P))
      decision match
        case AtHandOff.Record(c) =>
          c.checkAt shouldBe BigInt(P)
          c.hash should not be main(P + 1).hash.value
        case other => fail(s"not a record: $other")
    }

    it should s"write the cutoff with the cursors at P, over any cursor write earlier in the same batch $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, P)
      // cursors a backfill left: the body ahead of the pivot (a stale run), the receipt below it
      d.appState
        .putBackfillBestHeader(P + 5)
        .and(d.appState.putBackfillBestBody(P + 5))
        .and(d.appState.putBackfillBestReceipt(3))
        .commit()
      val decision = d.decide(HistoryPolicy.Pivot, main(P).header)
      // the hand-off's own cursor write first (`backfillCursorsAtMost`), then the record, in one batch
      d.appState
        .backfillCursorsAtMost(P, main(P).hash.value)
        .and(PivotCutoff.handOffRecords(d.appState, decision, P))
        .commit()
      d.appState.getHistoryCutoff() shouldBe Some(anchoredOn(main, P))
      d.appState.get(Keys.BackfillBestBody) shouldBe Some(P.toString)
      d.appState.get(Keys.BackfillBestReceipt) shouldBe Some(P.toString)
      d.appState.historyFloor shouldBe BigInt(P + 1)
    }

    it should s"record nothing with none or a named point, and none stays inert $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, P)
      d.decide(HistoryPolicy.KeepAll, main(P).header) shouldBe AtHandOff.Keep
      val point = HistoryCutoff(5, main(5).hash.value)
      d.decide(HistoryPolicy.Point(point, Some("spiral")), main(P).header) shouldBe AtHandOff.Keep
      d.record(point)
      d.decide(HistoryPolicy.KeepAll, main(P).header) shouldBe AtHandOff.Keep
      d.decide(HistoryPolicy.Point(point, Some("spiral")), main(P).header) shouldBe AtHandOff.Keep
      PivotCutoff.handOffRecords(d.appState, AtHandOff.Keep, P).commit()
      d.appState.getHistoryCutoff() shouldBe Some(point)
    }

    // ── a re-SNAP after a hand-off ──────────────────────────────────────────────────────────────────────────────────────

    it should s"keep the cutoff on a re-SNAP to P2 when every block from it to P2 is held on P2's chain $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(anchoredOn(main, P))
      d.held(main, P + 1, 20)
      d.decide(HistoryPolicy.Pivot, main(20).header) shouldBe AtHandOff.Keep
    }

    it should s"re-anchor, keeping the number, on a re-SNAP onto a branch that forks below P + 1 where the branch is held $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val branch = branchFrom(6, 20) // forks above block 6: the branch's block P is not main's
      d.headers(main, 25)
      d.sideHeaders(branch, 7, 26)
      d.record(anchoredOn(main, P))
      d.held(branch, P + 1, 24) // the node imported the branch before it was given up for it
      // the index still names main from 7 up: a judgement by number would read main's blocks
      d.decide(HistoryPolicy.Pivot, branch(24).header) shouldBe AtHandOff.Record(anchoredOn(branch, P))
    }

    it should s"rise to P2 + 1, through the intent, on a re-SNAP to P2 above what is held $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 30)
      d.record(anchoredOn(main, P))
      d.held(main, P + 1, 20) // regular sync imported to 20; the re-SNAP's pivot is 28
      d.decide(HistoryPolicy.Pivot, main(28).header) shouldBe AtHandOff.Raise(anchoredOn(main, 28))
    }

    it should s"judge held by parent hashes, not by number: a branch from P whose blocks are not held rises $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val branch = branchFrom(P, 15) // P is shared; P + 1 and above are the branch's
      d.headers(main, 25)
      d.held(main, P + 1, 25) // every height from the cutoff to P2 is held, by number, on main
      d.sideHeaders(branch, P + 1, 22)
      d.record(anchoredOn(main, P))
      d.decide(HistoryPolicy.Pivot, branch(22).header) shouldBe AtHandOff.Raise(anchoredOn(branch, 22))
    }

    it should s"never lower the number: a re-SNAP whose pivot is below the anchor keeps it, anchored on P2 $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val branch = branchFrom(3, 20) // a heavier chain, here the shorter one when its re-SNAP picks 7
      d.headers(main, 20)
      d.sideHeaders(branch, 4, 7)
      d.record(anchoredOn(main, 15))
      val decision = d.decide(HistoryPolicy.Pivot, branch(7).header)
      decision shouldBe AtHandOff.Record(
        HistoryCutoff(16, branch(7).hash.value, anchored = true, anchorAt = Some(BigInt(7)))
      )
      // and from there a re-SNAP above the cutoff re-anchors under it, as usual
      PivotCutoff.handOffRecords(d.appState, decision, 7).commit()
      d.appState.getHistoryCutoff().map(_.checkAt) shouldBe Some(BigInt(7))
      d.appState.historyFloor shouldBe BigInt(16)
      d.headers(branch, 20)
      d.held(branch, 16, 20)
      d.decide(HistoryPolicy.Pivot, branch(20).header) shouldBe AtHandOff.Record(anchoredOn(branch, 15))
    }

    it should s"re-anchor a pivot P2 at the block under the cutoff, and nothing more $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val branch = branchFrom(5, 10)
      d.headers(main, 20)
      d.sideHeaders(branch, 6, P)
      d.record(anchoredOn(main, P))
      d.decide(HistoryPolicy.Pivot, branch(P).header) shouldBe AtHandOff.Record(anchoredOn(branch, P))
      d.decide(HistoryPolicy.Pivot, main(P).header) shouldBe AtHandOff.Keep
    }

    it should s"with none write nothing at a hand-off, not even over an anchored cutoff on a branch it no longer follows $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val branch = branchFrom(6, 20)
      d.headers(main, 25)
      d.sideHeaders(branch, 7, 26)
      d.record(anchoredOn(main, P))
      // nothing of the branch is held: pivot would rise, and re-anchor; none is inert (decision 11)
      d.decide(HistoryPolicy.Pivot, branch(24).header) shouldBe AtHandOff.Raise(anchoredOn(branch, 24))
      d.decide(HistoryPolicy.KeepAll, branch(24).header) shouldBe AtHandOff.Keep
      d.decide(HistoryPolicy.KeepAll, branch(5).header) shouldBe AtHandOff.Keep // below the anchor too
      d.decide(HistoryPolicy.KeepAll, main(24).header) shouldBe AtHandOff.Keep
    }

    it should s"rise from a named point recorded earlier when pivot finds the range to P2 not held $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(HistoryCutoff(5, main(5).hash.value))
      d.decide(HistoryPolicy.Pivot, main(20).header) shouldBe AtHandOff.Raise(anchoredOn(main, 20))
      // a pivot below the point keeps the point
      d.decide(HistoryPolicy.Pivot, main(3).header) shouldBe AtHandOff.Keep
    }

    it should s"refuse to write a raise into a hand-off: it is the intent's, before the hand-off $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      an[IllegalStateException] should be thrownBy
        PivotCutoff.handOffRecords(d.appState, AtHandOff.Raise(anchoredOn(main, 20)), 20)
    }

    // ── the hand-off's view (PivotCutoff.HandOff, what SnapFinalization calls) ──────────────────────────────────────────

    "The hand-off's view of history" should s"move the range the node holds once its write is on disk $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, P)
      // the range is held from before the hand-off, as a running node's is: only a refresh moves it
      d.appState.historyRange.current.cutoff should not be BigInt(P + 1)
      d.appState.setHistoryPolicy(HistoryPolicy.Pivot)
      val handOff = d.handOff
      val records = handOff.records(main(P).header)
      records.commit()
      handOff.written(records)
      d.appState.getHistoryCutoff() shouldBe Some(anchoredOn(main, P))
      d.appState.historyRange.current.cutoff shouldBe BigInt(P + 1)
    }

    it should s"hold the cursors at the pivot header's number on a re-anchor, never above it $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val branch = branchFrom(6, 20)
      d.headers(main, 25)
      d.sideHeaders(branch, 7, 26)
      d.record(anchoredOn(main, P))
      d.held(branch, P + 1, 24)
      // cursors above the re-SNAP's pivot (a stale run): the record holds them at the pivot
      d.appState.putBackfillBestBody(30).and(d.appState.putBackfillBestReceipt(30)).commit()
      d.appState.setHistoryPolicy(HistoryPolicy.Pivot)
      d.handOff.records(branch(24).header).commit()
      d.appState.getHistoryCutoff() shouldBe Some(anchoredOn(branch, P))
      d.appState.get(Keys.BackfillBestBody) shouldBe Some("24")
      d.appState.get(Keys.BackfillBestReceipt) shouldBe Some("24")
    }

    // ── the intent write (V-B6) ─────────────────────────────────────────────────────────────────────────────────────────

    "The intent write" should s"record the cutoff with the cursors raised, in one synced write, and refresh the range $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(anchoredOn(main, P))
      d.appState.putSnapSyncPivotBlock(20).and(d.appState.snapSyncDone()).commit()
      d.appState.historyRange.refresh()
      val raised = anchoredOn(main, 20)
      HistoryIntent.write(d.appState, raised, "test") shouldBe HistoryIntent.Recorded(raised, "test", None)
      d.appState.getHistoryCutoff() shouldBe Some(raised)
      d.appState.get(Keys.BackfillBestBody) shouldBe Some("20")
      d.appState.get(Keys.BackfillBestReceipt) shouldBe Some("20")
      d.appState.historyRange.current.cutoff shouldBe BigInt(21)
    }

    it should s"never lower a recorded cutoff, and say so $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val recorded = anchoredOn(main, 20)
      d.record(recorded)
      val lower = anchoredOn(main, P)
      val answer = HistoryIntent.write(d.appState, lower, "test")
      answer.refusal.getOrElse(fail("a lower cutoff was written")) should include("never lowered")
      d.appState.getHistoryCutoff() shouldBe Some(recorded)
    }

    it should s"leave a resumable state when the node is killed between the intent and the hand-off $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 28)
      d.record(anchoredOn(main, P))
      // the re-SNAP's intent is written; SNAP is not done yet: the kill comes here
      HistoryIntent.write(d.appState, anchoredOn(main, 28), "test").refusal shouldBe None
      d.appState.isSnapSyncDone() shouldBe false
      // the next start: pivot starts, keeping what was written
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = false,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) shouldBe
        HistoryStartup.Outcome.Start(None, Some(anchoredOn(main, 28)), Nil)
      // and the resumed SNAP's hand-off at the same pivot writes nothing more
      d.decide(HistoryPolicy.Pivot, main(28).header) shouldBe AtHandOff.Keep
    }

    // ── the start after a hand-off (F-B2) ──────────────────────────────────────────────────────────────────────────────

    "A start with pivot" should s"start after a PoW reorg replaced P + 1: the check is at P $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(anchoredOn(main, P))
      d.appState.putSnapSyncPivotBlock(P).and(d.appState.snapSyncDone()).commit()
      // a short reorg: the index now names another block P + 1 and above
      val reorg = branchFrom(P, 10)
      d.headers(reorg, 20)
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = false,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) shouldBe
        HistoryStartup.Outcome.Start(None, Some(anchoredOn(main, P)), Nil)
    }

    it should s"start a re-SNAP in progress whose header download passed the anchor on another branch $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(anchoredOn(main, P))
      // an escalation's clear (SNAP not done), a new SNAP's pivot, then its header download of the heavier branch from
      // block 6 up
      d.appState.putSnapSyncPivotBlock(20).commit()
      d.headers(branchFrom(6, 14), 20)
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = false,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) match
        case HistoryStartup.Outcome.Start(None, Some(c), warnings) =>
          c shouldBe anchoredOn(main, P)
          warnings.exists(_.contains("re-anchors")) shouldBe true
        case other => fail(s"not started: $other")
      // a SNAP that is done is held to its anchor, as before, and so is a node with no SNAP under way
      HistoryStartup.decide(HistoryPolicy.Pivot, facts.copy(snapDone = true)) shouldBe a[HistoryStartup.Outcome.Refuse]
      HistoryStartup.decide(HistoryPolicy.Pivot, facts.copy(snapPivot = None)) shouldBe a[HistoryStartup.Outcome.Refuse]
    }

    it should s"refuse an anchored cutoff whose anchor is no longer canonical as that, not as a wrong configured point $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(anchoredOn(main, P))
      d.appState.putSnapSyncPivotBlock(P).and(d.appState.snapSyncDone()).commit()
      // the chain the node follows now forks below the anchor, and no SNAP sync is under way
      val other = branchFrom(6, 14)
      d.headers(other, 20)
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = false,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) match
        case HistoryStartup.Outcome.Refuse(message) =>
          message should include("no longer holds the block the cutoff is anchored on")
          message should include(s"canonical block $P is now ${other(P).header.hashAsHexString}")
          (message should not).include("The point is not on this chain")
        case started => fail(s"not refused: $started")
      // a configured point with another hash is still the operator's wrong point
      val point = HistoryCutoff(P, main(P).hash.value)
      HistoryStartup.decide(HistoryPolicy.Point(point, None), facts.copy(recorded = None)) match
        case HistoryStartup.Outcome.Refuse(message) => message should include("The point is not on this chain")
        case started                                => fail(s"not refused: $started")
    }

    it should s"start on a fresh datadir, record nothing, and leave the cutoff to the hand-off $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 0)
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = false,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) shouldBe HistoryStartup.Outcome.Start(None, None, Nil)
      HistoryStartup.run(HistoryPolicy.Pivot, d.appState, facts) shouldBe None
      d.appState.getHistoryCutoff() shouldBe None
      d.appState.historyPolicy shouldBe HistoryPolicy.Pivot
    }

    it should s"start a datadir killed inside the hash layout's hand-off: best block at the pivot, SNAP not done $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, P)
      // the hash layout's hand-off writes the best block before its synced write of the flags and the cutoff
      d.appState.putSnapSyncPivotBlock(P).and(d.appState.putBestBlockNumber(P)).commit()
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = false,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) shouldBe HistoryStartup.Outcome.Start(None, None, Nil)
      // a best block past an unfinished SNAP's pivot is a sync from genesis after it: refused, as before
      HistoryStartup.decide(HistoryPolicy.Pivot, facts.copy(best = P + 5)) shouldBe a[HistoryStartup.Outcome.Refuse]
    }

    it should s"on a proof-of-stake chain WARN once about the consensus client, on a fresh datadir too $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 0)
      val facts = HistoryStartup.factsOf(
        d.appState,
        n => d.node.blockchainReader.getBlockHeaderByNumber(n),
        fullSyncCertain = false,
        proofOfStake = true,
        nowSeconds = 0L
      )
      HistoryStartup.decide(HistoryPolicy.Pivot, facts) match
        case HistoryStartup.Outcome.Start(None, None, warnings) =>
          warnings.count(_.contains("consensus client")) shouldBe 1
        case other => fail(s"not started: $other")
    }

    it should s"on a proof-of-stake chain WARN about the consensus client only while the recorded cutoff is inside its serving window $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, 20)
      d.record(anchoredOn(main, P))
      d.appState.putSnapSyncPivotBlock(P).and(d.appState.snapSyncDone()).commit()
      val cutoffTime = main(P + 1).header.unixTimestamp.toLong
      def warningsAt(now: Long, namedPoints: Seq[String] = Nil): Seq[String] =
        val facts = HistoryStartup.factsOf(
          d.appState,
          n => d.node.blockchainReader.getBlockHeaderByNumber(n),
          fullSyncCertain = false,
          proofOfStake = true,
          nowSeconds = now,
          namedPoints = namedPoints
        )
        HistoryStartup.decide(HistoryPolicy.Pivot, facts) match
          case HistoryStartup.Outcome.Start(None, Some(c), warnings) if c == anchoredOn(main, P) => warnings
          case other => fail(s"not started on the recorded cutoff: $other")
      // a day after the cutoff's block: inside the window (about 147 days)
      warningsAt(cutoffTime + 86400L).count(_.contains("consensus client")) shouldBe 1
      // 148 days after it: the consensus client no longer serves those blocks, so it never asks for them
      warningsAt(cutoffTime + 148L * 86400L).count(_.contains("consensus client")) shouldBe 0
      // the WARN names both consensus clients' settings, and the chain's named points as the older alternative
      val young = warningsAt(cutoffTime + 86400L, Seq("merge", "prague")).filter(_.contains("consensus client"))
      young.head should include("Lighthouse: `--prune-payloads=false`; Prysm: `--save-full-execution-payloads`")
      young.head should include("this chain's named points: merge, prague")
      warningsAt(cutoffTime + 86400L).filter(_.contains("consensus client")).head should include(
        "an older custom \"<number>:<hash>\" point"
      )
    }

    it should s"take a checkpoint import as no full sync, so pivot is not refused for it $on" taggedAs UnitTest in {
      com.chipprbots.ethereum.nodebuilder.StdNode
        .fullSyncCertain(doSnapSync = false, checkpointImport = true) shouldBe false
      com.chipprbots.ethereum.nodebuilder.StdNode
        .fullSyncCertain(doSnapSync = false, checkpointImport = false) shouldBe true
      com.chipprbots.ethereum.nodebuilder.StdNode
        .fullSyncCertain(doSnapSync = true, checkpointImport = false) shouldBe false
    }

    "A SNAP-configured PoW node that falls back to a sync from genesis" should s"record no anchor, run as none, and WARN once $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.setHistoryPolicy(HistoryPolicy.Pivot)
      val first = HistoryStartup.pivotFallsBackToGenesis(d.appState)
      first.getOrElse(fail("no WARN")) should include("runs as none")
      first.getOrElse(fail("no WARN")) should include("refused, unless a SNAP sync hands off on it later")
      d.appState.historyPolicy shouldBe HistoryPolicy.KeepAll
      HistoryStartup.pivotFallsBackToGenesis(d.appState) shouldBe None // once
      d.appState.getHistoryCutoff() shouldBe None
      // a hand-off would now record nothing
      d.headers(main, P)
      d.decide(d.appState.historyPolicy, main(P).header) shouldBe AtHandOff.Keep
      // and with none it says nothing
      val other = new Datadir(pathLive)
      HistoryStartup.pivotFallsBackToGenesis(other.appState) shouldBe None
    }

    "The range after a pivot hand-off at P" should s"cut at P + 1, hold from P + 1, and advertise P at latest P $on" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.headers(main, P)
      d.appState
        .putSnapSyncPivotBlock(P)
        .and(d.appState.snapSyncDone())
        .and(PivotCutoff.handOffRecords(d.appState, d.decide(HistoryPolicy.Pivot, main(P).header), P))
        .commit()
      val range = d.appState.historyRange.refresh()
      (range.cutoff, range.lowestHeld) shouldBe (BigInt(P + 1), BigInt(P + 1))
      range.advertisedEarliest(latest = P) shouldBe BigInt(P)
      // the headers from genesis are all there (F-B1): nothing of the record touches them
      (0 to P).foreach(n => d.node.blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(main(n).hash))
    }

  // ── ommer validation of the first blocks above the pivot (F-N1, F-B3) ──────────────────────────────────────────────────

  /** Every header valid: the rules under test are the ommers' own (ancestry, used before), which read the window. */
  private object AnyHeader extends BlockHeaderValidator:
    def validate(
        header: BlockHeader,
        getBlockHeaderByHash: com.chipprbots.ethereum.consensus.mining.GetBlockHeaderByHash
    )(implicit
        blockchainConfig: BlockchainConfig
    ): Either[BlockHeaderError, BlockHeaderValid] = Right(BlockHeaderValid)
    def validateHeaderOnly(header: BlockHeader)(implicit
        blockchainConfig: BlockchainConfig
    ): Either[BlockHeaderError, BlockHeaderValid] = Right(BlockHeaderValid)

  for pathLive <- EphemOnLayout.Both do
    "Ommer validation above a pivot cutoff" should s"pass with the window bodies P..P-4 kept below the floor, and still see an ommer used in them ${EphemOnLayout
        .name(pathLive)}" taggedAs UnitTest in {
      given BlockchainConfig = Config.blockchains.blockchainConfig
      val d = new Datadir(pathLive)
      // P - 1 names an uncle (a sibling of P - 2, child of P - 3) in its header; the other blocks name none, so theirs
      // are bodies the check never reads (B-302)
      val base = BlockHelpers.genesis +: BlockHelpers.generateChain(P - 2, BlockHelpers.genesis).toVector
      val uncle = BlockHelpers.generateBlock(base(P - 3)).header
      val namesIt = BlockHelpers.generateBlock(base(P - 2))
      val ommersHash = BlockHash(ByteString(kec256(OmmersSeqEnc(Seq(uncle)).toBytes: Array[Byte])))
      val pm1 = Block(namesIt.header.copy(ommersHash = ommersHash), BlockBody(Nil, Seq(uncle)))
      val oc = (base :+ pm1) ++ BlockHelpers.generateChain(2, pm1).toVector // 0..P + 1
      d.headers(oc, P)
      d.node.blockchainWriter.storeBlockHeaderByHashOnly(uncle).commit()
      // the window's bodies, held below the floor P + 1; nothing else below it
      (P - 4 to P).foreach(n => d.node.blockchainWriter.storeBlockBody(oc(n).hash, oc(n).body).commit())
      d.appState.recordHistoryCutoff(anchoredOn(oc, P)).commit()
      val reader = d.node.blockchainReader
      val validator = new StdOmmersValidator(AnyHeader)
      // block P + 1 with a fresh uncle of its own (child of P - 2): valid, through the reader as import reads it
      val fresh = BlockHelpers.generateBlock(oc(P - 2)).header
      d.node.blockchainWriter.storeBlockHeaderByHashOnly(fresh).commit()
      validator.validate(oc(P).hash.value, P + 1, Seq(fresh), reader) shouldBe Right(OmmersValidator.OmmersValid)
      // the uncle P - 1 already used is refused: its window body was read, though it is below the cutoff
      validator.validate(oc(P).hash.value, P + 1, Seq(uncle), reader) shouldBe
        Left(OmmersValidator.OmmersError.OmmersUsedBeforeError)
      // and that body is what the check needs: without it the check cannot be made
      d.node.storagesInstance.storages.blockBodiesStorage.remove(oc(P - 1).hash.value).commit()
      an[Exception] should be thrownBy validator.validate(oc(P).hash.value, P + 1, Seq(fresh), reader)
    }

/** Spec 018 T334, the hand-off itself: a SNAP controller ends a sync with `pivot` in force and writes the cutoff in the
  * final synced write with the done flag; a re-SNAP that must raise sends the intent through its parent (SyncController
  * routes it back to the sync's chain downloader), waits for it, and hands off after; an intent the parent never routes
  * goes to the sync's live chain downloader directly (with none alive the sync writes it itself, bounded:
  * `SnapFinalizationSpec`).
  */
class PivotCutoffHandOffSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = scaled(Span(20, Seconds)), interval = scaled(Span(50, Millis)))

  /** A receipt read held until `release`: `entered` once one is held. */
  final class Gate:
    val entered = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)

  /** Every synced write, as the AppState keys it upserts; and receipt reads held at a gate, when one is set. */
  final class Recording extends EphemDataSource(Map.empty):
    val synced = new ConcurrentLinkedQueue[Set[String]]()
    @volatile private var gate: Option[Gate] = None

    /** From now on every receipt read waits for the gate's release (at most 30 s). */
    def gateReceipts(): Gate =
      val g = new Gate
      gate = Some(g)
      g

    override def get(
        namespace: com.chipprbots.ethereum.db.dataSource.DataSource.Namespace,
        key: com.chipprbots.ethereum.db.dataSource.DataSource.Key
    ): Option[com.chipprbots.ethereum.db.dataSource.DataSource.Value] =
      if namespace == Namespaces.ReceiptsNamespace then
        gate.foreach { g =>
          g.entered.countDown()
          val _ = g.release.await(30, java.util.concurrent.TimeUnit.SECONDS)
        }
      super.get(namespace, key)
    override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit =
      val keys = dataSourceUpdates.flatMap {
        case DataSourceUpdate(ns, _, upserts) if ns == Namespaces.AppStateNamespace =>
          upserts.map(kv => new String(kv._1.toArray, StandardCharsets.UTF_8))
        case DataSourceUpdateOptimized(ns, _, upserts) if ns == Namespaces.AppStateNamespace =>
          upserts.map(kv => new String(kv._1, StandardCharsets.UTF_8))
        case _ => Nil
      }.toSet
      synced.add(keys)
      super.updateSync(dataSourceUpdates)

  trait RecordingSource extends EphemDataSourceComponent:
    override val dataSource: EphemDataSource = new Recording

  private val root: ByteString = PlacedRoots.root(0x11)

  /** A chain whose blocks all carry the state root the sync ends on (the pivot's is the one that is read). */
  private val chain: Vector[Block] =
    BlockHelpers.genesis +: BlockHelpers
      .generateChain(
        PivotCutoff.InlineWalkBlocks + 50,
        BlockHelpers.genesis,
        b => b.copy(header = b.header.copy(stateRoot = TrieRoot(root), ommersHash = BlockHash(BlockHeader.EmptyOmmers)))
      )
      .toVector

  class Fixture extends EphemBlockchainTestSetup with TestSyncConfig:
    implicit override lazy val classicSystem: ActorSystem = PivotCutoffHandOffSpec.this.system.classicSystem
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new EphemDataSourceComponent
        with RecordingSource
        with LocalPruningConfigBuilder
        with Storages.DefaultStorages
        with com.chipprbots.ethereum.TestInstanceConfigProvider
    def recording: Recording = storagesInstance.dataSource.asInstanceOf[Recording]

    val appStateStorage: AppStateStorage = storagesInstance.storages.appStateStorage
    private val networkPeerManager: TestProbe = TestProbe()
    networkPeerManager.setAutoPilot(
      new AutoPilot:
        override def run(sender: ActorRef, msg: Any): AutoPilot =
          msg.asMatchable match
            case GetHandshakedPeersCmd(replyTo) => replyTo ! HandshakedPeers(Map.empty)
            case _                              => ()
          this
    )
    val parent: TypedTestProbe[SyncProtocol.SyncControllerReply] =
      testKit.createTestProbe[SyncProtocol.SyncControllerReply]()

    /** Headers 0..`to` with their exact weights, as the header download stores them (F-B1). */
    def headersFromGenesis(to: Int): Unit =
      val genesis = chain.head
      blockchainWriter.save(
        Block(genesis.header, BlockBody.empty),
        Nil,
        ChainWeight.totalDifficultyOnly(genesis.header.difficulty.value),
        saveAsBestBlock = true
      )
      (1 to to).foldLeft(ChainWeight.totalDifficultyOnly(genesis.header.difficulty.value)) { (weight, n) =>
        val next = weight.increase(chain(n).header)
        blockchainWriter
          .storeBlockHeader(chain(n).header)
          .and(blockchainWriter.storeChainWeight(chain(n).hash, next))
          .commit()
        next
      }

    def exactWeight(n: Int): BigInt = chain.take(n + 1).map(_.header.difficulty.value).sum

    def startSnap(
        pivot: Int,
        headerChainCheck: HeaderChainCheck = HeaderChainCheck.LinkOnly
    ): org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command] =
      appStateStorage
        .putSnapSyncAccountsComplete(true)
        .and(appStateStorage.putSnapSyncStorageComplete(true))
        .and(appStateStorage.putSnapSyncBytecodeComplete(true))
        .and(appStateStorage.putSnapSyncPivotBlock(pivot))
        .and(appStateStorage.putSnapSyncStateRoot(root))
        .commit()
      PlacedRoots.place(storagesInstance.storages.flatSlotStorage.dataSource, root)
      given ExecutionContext = system.executionContext
      val snap = testKit.spawn(
        SNAPSyncController(
          blockchainReader,
          blockchainWriter,
          appStateStorage,
          storagesInstance.storages.stateStorage,
          storagesInstance.storages.evmCodeStorage,
          storagesInstance.storages.flatSlotStorage,
          networkPeerManager.ref.toTyped[NetworkPeerManagerActor.Command],
          testKit.spawn(PeerEventBusActor.behavior()),
          syncConfig,
          SNAPSyncConfig(deferredMerkleization = false, movingRootDeltaHeal = true),
          system.classicSystem.scheduler,
          CacheBasedBlacklist.empty(100),
          parent.ref,
          headerChainCheck = headerChainCheck,
          handoff = Some(UnifiedHandOff.over(this))
        )
      )
      snap ! SNAPSyncController.Start
      snap ! SNAPSyncController.HealingRootUnservable(root) // lazy-heal hand-off -> completeSnapSync()
      snap

    def awaitFinalized(pivot: Int): Unit =
      parent.fishForMessage(20.seconds) {
        case SNAPSyncController.SnapSyncFinalized(p) if p == pivot => FishingOutcomes.complete
        case SyncProtocol.HealingImpossible                        => FishingOutcomes.fail("finalisation aborted")
        case _: SyncProtocol.RecordHistoryCutoff                   => FishingOutcomes.fail("an intent was sent")
        case _                                                     => FishingOutcomes.continueAndIgnore
      }

  private def anchoredOn(n: Int): HistoryCutoff = HistoryCutoff(n + 1, chain(n).hash.value, anchored = true)

  "A SNAP hand-off with pivot" should "write (P + 1, anchored on P) with the cursors at P in the synced write that marks SNAP done" taggedAs UnitTest in new Fixture:
    headersFromGenesis(12)
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    startSnap(12)
    awaitFinalized(12)
    appStateStorage.getHistoryCutoff() shouldBe Some(anchoredOn(12))
    appStateStorage.get(Keys.BackfillBestBody) shouldBe Some("12")
    appStateStorage.get(Keys.BackfillBestReceipt) shouldBe Some("12")
    val writes = recording.synced.asScala.toList
    withClue(s"synced writes: $writes") {
      writes.count(_.contains(Keys.HistoryCutoff)) shouldBe 1
      writes.find(_.contains(Keys.HistoryCutoff)).exists(_.contains(Keys.SnapSyncDone)) shouldBe true
    }
    // F-B1: every header from genesis, and the weight at the pivot is the exact one
    (0 to 12).foreach(n => blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(chain(n).hash))
    blockchainReader.getChainWeightByHash(chain(12).hash).map(_.totalDifficulty.value) shouldBe Some(exactWeight(12))

  it should "write (P + 1, anchored on P) at a proof-of-stake pivot the consensus layer pinned" taggedAs UnitTest in new Fixture:
    headersFromGenesis(12)
    PivotCutoffPoS.pin(appStateStorage, chain(12).header)
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    startSnap(12, PivotCutoffPoS.check)
    awaitFinalized(12)
    appStateStorage.getHistoryCutoff() shouldBe Some(anchoredOn(12))
    appStateStorage.get(Keys.BackfillBestBody) shouldBe Some("12")
    appStateStorage.get(Keys.BackfillBestReceipt) shouldBe Some("12")
    // the pin stays the pivot's identity: the cutoff is anchored on the pinned hash
    appStateStorage.getSnapSyncPivotHash() shouldBe Some(chain(12).hash.value)
    recording.synced.asScala.find(_.contains(Keys.HistoryCutoff)).exists(_.contains(Keys.SnapSyncDone)) shouldBe true

  it should "write nothing of history with none" taggedAs UnitTest in new Fixture:
    headersFromGenesis(12)
    startSnap(12)
    awaitFinalized(12)
    appStateStorage.getHistoryCutoff() shouldBe None
    recording.synced.asScala.exists(_.contains(Keys.HistoryCutoff)) shouldBe false

  it should "send the raise of a re-SNAP to its parent, wait for it, and hand off once the downloader wrote it" taggedAs UnitTest in new Fixture:
    headersFromGenesis(22)
    appStateStorage.recordHistoryCutoff(anchoredOn(10)).commit()
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    val snap: org.apache.pekko.actor.typed.ActorRef[Command] = startSnap(22)
    val intent: RecordHistoryCutoff = parent.fishForMessage(20.seconds) {
      case _: SyncProtocol.RecordHistoryCutoff     => FishingOutcomes.complete
      case SNAPSyncController.SnapSyncFinalized(_) => FishingOutcomes.fail("handed off before the raise")
      case _                                       => FishingOutcomes.continueAndIgnore
    } match
      case Seq(i: SyncProtocol.RecordHistoryCutoff) => i
      case other                                    => fail(s"no intent: $other")
    intent.cutoff shouldBe anchoredOn(22)
    // its answer goes to the sync's own message adapter, a child of the sync: what SyncController reads the sender by
    // when it drops an intent of a SNAP sync it has replaced (SyncController.intentOfAnotherSnapSync)
    intent.replyTo.path.parent shouldBe snap.path
    // nothing is written before the intent is routed
    appStateStorage.getHistoryCutoff() shouldBe Some(anchoredOn(10))
    appStateStorage.isSnapSyncDone() shouldBe false
    // SyncController routes it to the live SNAP sync, which hands it to its chain downloader (or writes it, with none)
    snap ! SNAPSyncController.RecordHistoryCutoff(intent.cutoff, intent.replyTo)
    awaitFinalized(22)
    appStateStorage.getHistoryCutoff() shouldBe Some(anchoredOn(22))
    appStateStorage.isSnapSyncDone() shouldBe true
    // the intent's write and the hand-off's are two synced writes, the intent first
    val writes = recording.synced.asScala.toList
    val intentAt: Int = writes.indexWhere(_.contains(Keys.HistoryCutoff))
    val doneAt: Int = writes.indexWhere(_.contains(Keys.SnapSyncDone))
    withClue(s"synced writes: $writes")(intentAt should ((be >= 0).and(be < doneAt)))

  it should "end an intent the parent never routes by asking its live chain downloader directly, and hand off" taggedAs UnitTest in new Fixture:
    headersFromGenesis(22)
    appStateStorage.recordHistoryCutoff(anchoredOn(10)).commit()
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    val logger: LogbackLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
    val before = logger.getLevel
    logger.setLevel(Level.ERROR)
    logger.addAppender(appender)
    try
      startSnap(22)
      // the parent never routes the intent: SNAP sends it again, then, its chain downloader being alive, asks that
      // downloader directly (it never writes over a live one, V-B6)
      parent.fishForMessage(30.seconds) {
        case SNAPSyncController.SnapSyncFinalized(p) if p == 22 => FishingOutcomes.complete
        case SyncProtocol.HealingImpossible                     => FishingOutcomes.fail("finalisation aborted")
        case _                                                  => FishingOutcomes.continueAndIgnore
      }
      appStateStorage.getHistoryCutoff() shouldBe Some(anchoredOn(22))
      appender.list.asScala.exists(_.getFormattedMessage.contains("chain downloader is alive")) shouldBe true
    finally
      logger.detachAppender(appender)
      logger.setLevel(before)

  it should "walk a long held range off its own thread, serving status meanwhile, and hand off on its decision" taggedAs UnitTest in new Fixture:
    // beacon W3: a re-SNAP whose pivot is far above the cutoff walks every block between, which is not done on the
    // SNAP actor's thread
    val far: Int = PivotCutoff.InlineWalkBlocks + 40
    headersFromGenesis(far)
    appStateStorage.recordHistoryCutoff(anchoredOn(10)).commit()
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    (11 to far).foreach { n =>
      blockchainWriter
        .storeBlockBody(chain(n).hash, chain(n).body)
        .and(blockchainWriter.storeReceipts(chain(n).hash, Nil))
        .commit()
    }
    val gate: Gate = recording.gateReceipts()
    try
      val snap = startSnap(far)
      // the walk is held on its first receipt read
      gate.entered.await(20, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      val status = testKit.createTestProbe[SyncProtocol.Status]()
      snap ! SNAPSyncController.GetStatus(status.ref)
      status.expectMessageType[SyncProtocol.Status](5.seconds)
      appStateStorage.isSnapSyncDone() shouldBe false
    finally gate.release.countDown()
    // every block from the cutoff to the pivot is held on its chain: the cutoff stays, and the hand-off goes on
    awaitFinalized(far)
    appStateStorage.getHistoryCutoff() shouldBe Some(anchoredOn(10))
    appStateStorage.isSnapSyncDone() shouldBe true

/** Spec 018 T334, the hand-off itself on the unified layout: a SNAP controller with its [[SyncHandoff]] samples the
  * rows it wrote, holds for the window below the pivot, and writes `pivot`'s cutoff in the one synced write that
  * anchors the state; with `none` it writes none.
  */
class PivotCutoffUnifiedHandOffSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with Eventually:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = scaled(Span(20, Seconds)), interval = scaled(Span(50, Millis)))

  private val hashed = new com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit.HashedState

  /** Every block carries the state the rows hold, and names no ommers: the window is its headers. */
  private val chain: Vector[Block] =
    BlockHelpers.genesis +: BlockHelpers
      .generateChain(
        14,
        BlockHelpers.genesis,
        b =>
          b.copy(
            header = b.header.copy(
              stateRoot = TrieRoot(hashed.root),
              ommersHash = BlockHash(BlockHeader.EmptyOmmers)
            ),
            body = BlockBody(Nil, Nil)
          )
      )
      .toVector

  class Fixture extends EphemOnLayout with TestSyncConfig:
    def pathLive: Boolean = true
    implicit override lazy val classicSystem: ActorSystem = PivotCutoffUnifiedHandOffSpec.this.system.classicSystem

    val storages = storagesInstance.storages
    val appStateStorage: AppStateStorage = storages.appStateStorage
    private val rows = new com.chipprbots.ethereum.db.storage.PathNodeStorage(storages.flatSlotStorage.dataSource)
    com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit.writeState(rows, hashed.positions())
    // the stamp a unified datadir carries before any sync (a hand-off refuses a datadir without it)
    appStateStorage.putStateLayout().and(appStateStorage.markDatadirCreated(countsExact = false)).commit()
    val handoff = new com.chipprbots.ethereum.db.storage.pathstate.SyncHandoff(
      storages.pathStateStorage.get,
      rows,
      appStateStorage,
      storages.blockHeadersStorage,
      storages.blockNumberMappingStorage,
      storages.chainWeightStorage,
      storages.blockBodiesStorage,
      storages.evmCodeStorage
    )
    private val networkPeerManager: TestProbe = TestProbe()
    networkPeerManager.setAutoPilot(
      new AutoPilot:
        override def run(sender: ActorRef, msg: Any): AutoPilot =
          msg.asMatchable match
            case GetHandshakedPeersCmd(replyTo) => replyTo ! HandshakedPeers(Map.empty)
            case _                              => ()
          this
    )
    val parent: TypedTestProbe[SyncProtocol.SyncControllerReply] =
      testKit.createTestProbe[SyncProtocol.SyncControllerReply]()

    /** Headers and bodies from genesis to `to`, with their exact weights, as the header download and the window leave
      * them before the hand-off.
      */
    def chainTo(to: Int): Unit =
      (0 to to).foldLeft(Option.empty[ChainWeight]) { (prev, n) =>
        val weight =
          prev.fold(ChainWeight.totalDifficultyOnly(chain(n).header.difficulty.value))(_.increase(chain(n).header))
        blockchainWriter
          .storeBlockHeader(chain(n).header)
          .and(blockchainWriter.storeBlockBody(chain(n).hash, chain(n).body))
          .and(blockchainWriter.storeChainWeight(chain(n).hash, weight))
          .commit()
        Some(weight)
      }: Unit

    def handOffAt(pivot: Int, headerChainCheck: HeaderChainCheck = HeaderChainCheck.LinkOnly): Unit =
      appStateStorage
        .putSnapSyncAccountsComplete(true)
        .and(appStateStorage.putSnapSyncStorageComplete(true))
        .and(appStateStorage.putSnapSyncBytecodeComplete(true))
        .and(appStateStorage.putSnapSyncPivotBlock(pivot))
        .and(appStateStorage.putSnapSyncStateRoot(hashed.root))
        .commit()
      given ExecutionContext = system.executionContext
      val snap = testKit.spawn(
        SNAPSyncController(
          blockchainReader,
          blockchainWriter,
          appStateStorage,
          storages.stateStorage,
          storages.evmCodeStorage,
          storages.flatSlotStorage,
          networkPeerManager.ref.toTyped[NetworkPeerManagerActor.Command],
          testKit.spawn(PeerEventBusActor.behavior()),
          syncConfig,
          SNAPSyncConfig(
            deferredMerkleization = false,
            movingRootDeltaHeal = true
          ),
          system.classicSystem.scheduler,
          CacheBasedBlacklist.empty(100),
          parent.ref,
          headerChainCheck = headerChainCheck,
          handoff = Some(handoff)
        )
      )
      snap ! SNAPSyncController.Start
      snap ! SNAPSyncController.HealingRootUnservable(hashed.root)
      parent.fishForMessage(20.seconds) {
        case SNAPSyncController.SnapSyncFinalized(p) if p == pivot => FishingOutcomes.complete
        case SyncProtocol.HealingImpossible                        => FishingOutcomes.fail("finalisation aborted")
        case other: SyncProtocol.HandoffSampleStopped              => FishingOutcomes.fail(s"sample stopped: $other")
        case _                                                     => FishingOutcomes.continueAndIgnore
      }: Unit

  "A SNAP hand-off with pivot" should "write (P + 1, anchored on P) with the cursors at P in the write that anchors the state [unified layout]" taggedAs UnitTest in new Fixture:
    chainTo(12)
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    handOffAt(12)
    storages.pathStateStorage.get.anchor.map(_.number) shouldBe Some(BigInt(12))
    appStateStorage.isSnapSyncDone() shouldBe true
    appStateStorage.getHistoryCutoff() shouldBe Some(HistoryCutoff(13, chain(12).hash.value, anchored = true))
    appStateStorage.get(Keys.BackfillBestBody) shouldBe Some("12")
    appStateStorage.get(Keys.BackfillBestReceipt) shouldBe Some("12")
    appStateStorage.historyRange.current.cutoff shouldBe BigInt(13)

  it should "write nothing of history with none [unified layout]" taggedAs UnitTest in new Fixture:
    chainTo(12)
    handOffAt(12)
    appStateStorage.isSnapSyncDone() shouldBe true
    appStateStorage.getHistoryCutoff() shouldBe None

  it should "write (P + 1, anchored on P) at a proof-of-stake pivot the consensus layer pinned [unified layout]" taggedAs UnitTest in new Fixture:
    chainTo(12)
    PivotCutoffPoS.pin(appStateStorage, chain(12).header)
    appStateStorage.setHistoryPolicy(HistoryPolicy.Pivot)
    handOffAt(12, PivotCutoffPoS.check)
    storages.pathStateStorage.get.anchor.map(_.number) shouldBe Some(BigInt(12))
    appStateStorage.getHistoryCutoff() shouldBe Some(HistoryCutoff(13, chain(12).hash.value, anchored = true))
    appStateStorage.get(Keys.BackfillBestBody) shouldBe Some("12")
    appStateStorage.get(Keys.BackfillBestReceipt) shouldBe Some("12")

/** A pivot the consensus layer chose, as a post-merge SNAP sync finds it at its hand-off: the header download reached
  * it (cursor and target at the pivot) and its hash is pinned. The hand-off checks it with the proof-of-stake header
  * check (`trustsPinnedPivot`), whose anchor is the pin, not the downloaded chain.
  */
object PivotCutoffPoS:
  def check: HeaderChainCheck = new HeaderChainCheck.ProofOfStake(PosHeaderFixtures.sepoliaConfig, BigInt(0))

  def pin(appState: AppStateStorage, pivot: BlockHeader): Unit =
    appState
      .putBackfillBestHeader(pivot.number.value)
      .and(appState.putBackfillBestHeaderHash(pivot.hash.value))
      .and(appState.putBackfillTargetHash(pivot.hash.value))
      .and(appState.putSnapSyncPivotHash(pivot.hash.value))
      .commit()
