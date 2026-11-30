package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T332, the `none` cases (C9 d6, beacon Bc-B2): the earliest block a node advertises is `min(latest,
  * max(cutoff, L))`, with L anchored on what the datadir recorded and "absence of evidence means not held". Before C9a
  * every node advertised 0, which a node mid-backfill does not hold.
  */
class AdvertisedEarliestSpec extends AnyFlatSpec with Matchers:

  private val P = BigInt(1000) // a SNAP pivot
  private val C = BigInt(5000) // a checkpoint import's block

  /** The AppState of a datadir on the hash layout or, with `pathLive`, on the unified one. */
  private def fresh(pathLive: Boolean): AppStateStorage =
    val layout = pathLive
    val node = new EphemOnLayout:
      def pathLive: Boolean = layout
    node.storagesInstance.storages.appStateStorage

  private def best(appState: AppStateStorage, n: BigInt): Unit =
    appState.putBestBlockInfo(BlockInfo(ByteString(Array.fill[Byte](32)(1)), n)).commit()

  private def snapHandedOffAt(appState: AppStateStorage, pivot: BigInt): Unit =
    appState.putSnapSyncPivotBlock(pivot).and(appState.snapSyncDone()).commit()
    best(appState, pivot)

  private def cursors(appState: AppStateStorage, bodies: BigInt, receipts: BigInt): Unit =
    appState.putBackfillBestBody(bodies).and(appState.putBackfillBestReceipt(receipts)).commit()

  private def range(appState: AppStateStorage): HistoryRange = HistoryRange.of(HistoryRange.evidence(appState))

  for pathLive <- EphemOnLayout.Both do
    behavior of "the advertised earliest block with history.chain = none"

    it should s"be 0 on a genuine full sync with no cursors: it holds everything (ETC and Mordor from genesis) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest
    ) in {
      val appState = fresh(pathLive)
      best(appState, 12345)
      appState.getBackfillBestBody() shouldBe 0
      appState.historyRange.deriveAtStart().advertisedEarliest(12345) shouldBe 0
      appState.getHistoryEarliest() shouldBe None // nothing written on a full sync
    }

    it should s"be P + 1 on a node with a SNAP hand-off at P whose backfill has not run (not 0) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      val r = appState.historyRange.deriveAtStart()
      r.lowestHeld shouldBe P + 1
      r.advertisedEarliest(P + 50) shouldBe P + 1
    }

    it should s"be P + 1 with the chain download disabled and no BackfillTarget ever recorded (Bc-B2) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      appState.getBackfillTarget() shouldBe 0 // `chain-download-enabled = false`: ChainDownloader never got Start
      appState.historyRange.deriveAtStart().advertisedEarliest(P + 7) shouldBe P + 1
    }

    it should s"take no anchor from a pivot whose SNAP never handed off: a node that then synced from genesis holds all ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest
    ) in {
      val appState = fresh(pathLive)
      appState.putSnapSyncPivotBlock(P).commit() // an abandoned SNAP run; SnapSyncDone never written
      best(appState, P * 5)
      appState.historyRange.deriveAtStart().advertisedEarliest(P * 5) shouldBe 0
      appState.getHistoryEarliest() shouldBe None
    }

    it should s"advertise P right after the hand-off (latest = P): never above latest (H note) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      appState.historyRange.deriveAtStart().advertisedEarliest(P) shouldBe P
    }

    it should s"hold L at P + 1 while receipts lag the bodies (min of the two cursors) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      cursors(appState, bodies = P, receipts = P - 10)
      appState.historyRange.deriveAtStart().lowestHeld shouldBe P + 1
      appState.getHistoryEarliest() shouldBe None
    }

    it should s"record history.earliest once at start when both cursors reach P, and advertise 0 ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      cursors(appState, bodies = P, receipts = P)
      appState.historyRange.deriveAtStart().advertisedEarliest(P + 50) shouldBe 0
      appState.getHistoryEarliest() shouldBe Some(0)
    }

    it should s"not take a marker the cursors no longer back: a re-armed or reset backfill is P + 1 again ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      appState.putHistoryEarliest(0).commit()
      cursors(appState, bodies = P - 1, receipts = P) // StoredBodyRepair.armBackfill: body cursor just below the pivot
      range(appState).lowestHeld shouldBe P + 1
    }

    it should s"not take a marker left from before a re-SNAP to a higher pivot (cursors below the new one) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest
    ) in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      cursors(appState, bodies = P, receipts = P)
      appState.historyRange.deriveAtStart().lowestHeld shouldBe 0
      // an escalation keeps history.* (V-W5) and the next SNAP hands off higher; the backfill below it has not run
      val p2 = P * 3
      snapHandedOffAt(appState, p2)
      appState.historyRange.refresh().lowestHeld shouldBe p2 + 1
    }

    it should s"not be among the keys a clear of the state removes (V-W5) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      appState.putHistoryEarliest(0).commit()
      appState.stateClearRemovals(None).commit()
      appState.getHistoryEarliest() shouldBe Some(0)
    }

    it should s"keep a recorded history cutoff through a clear of the state, so it survives an escalation (T330, V-W5) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      val cutoff = HistoryCutoff(BigInt(1450409), org.apache.pekko.util.ByteString(Array.fill(32)(0x22.toByte)))
      appState.recordHistoryCutoff(cutoff).commit()
      appState.stateClearRemovals(None).commit()
      appState.getHistoryCutoff() shouldBe Some(cutoff)
      appState.historyFloor shouldBe BigInt(1450409)
    }

    it should s"be C + 1 after a checkpoint import that recorded its block ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      // what CheckpointImporter's final batch writes: done, no pivot, the best block C and history.earliest = C + 1
      appState.snapSyncDone().and(appState.putHistoryEarliest(C + 1)).commit()
      best(appState, C)
      val r = appState.historyRange.deriveAtStart()
      r.lowestHeld shouldBe C + 1
      r.advertisedEarliest(C + 100) shouldBe C + 1
    }

    it should s"derive C + 1 from the unified layout's state origin for an import that recorded none ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      appState.snapSyncDone().commit()
      appState
        .putStateOrigin(BlockRef(ByteString(Array.fill[Byte](32)(2)), C, ByteString(Array.fill[Byte](32)(3))))
        .commit()
      best(appState, C + 40)
      appState.historyRange.deriveAtStart().lowestHeld shouldBe C + 1
      appState.getHistoryEarliest() shouldBe Some(C + 1)
    }

    it should s"claim nothing below the best block for a hash-layout import that recorded none, and keep that ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest
    ) in {
      val appState = fresh(pathLive)
      appState.snapSyncDone().commit()
      best(appState, C + 40)
      appState.historyRange.deriveAtStart().lowestHeld shouldBe C + 41
      best(appState, C + 90) // the head moves on; L does not follow it
      appState.historyRange.deriveAtStart().lowestHeld shouldBe C + 41
    }

    behavior of "the end of a backfill"

    it should s"write history.earliest in the last cursor's batch when it reached the pivot ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      HistoryRange
        .backfillCompleted(appState, reached = P)
        .and(appState.putBackfillBestBody(P))
        .and(appState.putBackfillBestReceipt(P))
        .commit()
      appState.getHistoryEarliest() shouldBe Some(0)
      appState.historyRange.refresh().advertisedEarliest(P + 3) shouldBe 0
    }

    it should s"write nothing when it stopped below the pivot ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      HistoryRange.backfillCompleted(appState, reached = P - 2).commit()
      appState.getHistoryEarliest() shouldBe None
    }

    behavior of "the cached range"

    it should s"answer from the cache at send time, and change only on a refresh ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      snapHandedOffAt(appState, P)
      val live = appState.historyRange
      live.deriveAtStart().lowestHeld shouldBe P + 1
      cursors(appState, bodies = P, receipts = P)
      appState.putHistoryEarliest(0).commit()
      live.current.lowestHeld shouldBe P + 1 // no read of AppState at send time
      live.refresh().lowestHeld shouldBe 0
      live.current.lowestHeld shouldBe 0
    }

    it should s"be one per AppState, shared by every reader of the node ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      (appState.historyRange eq appState.historyRange) shouldBe true
    }

    it should s"refuse an unreadable history.earliest loudly rather than read it as absent ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      appState.put(AppStateStorage.Keys.HistoryEarliest, "not-a-number").commit()
      an[IllegalStateException] should be thrownBy appState.getHistoryEarliest()
    }

    it should s"read a number followed by a reserved ':' part ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val appState = fresh(pathLive)
      appState.put(AppStateStorage.Keys.HistoryEarliest, "42:abcd").commit()
      appState.getHistoryEarliest() shouldBe Some(42)
    }
