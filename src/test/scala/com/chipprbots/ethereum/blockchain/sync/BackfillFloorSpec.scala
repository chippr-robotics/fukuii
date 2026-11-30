package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.AppStateStorage.Keys
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T330 (C9a PR3, decision 4; V-B5, F-B3, F-B4): the history floor under the backfill's body and receipt
  * cursors, on write and on read.
  *
  * Every writer of the two cursors (the reset to 0 and the fork lowering in `ChainDownloader`, `StoredBodyRepair`'s
  * re-arm, `headerCursorsBackTo` and `backfillCursorsAtMost`) goes through `putBackfillBestBody` /
  * `putBackfillBestReceipt`, which store `max(floor - 1, n)`; every reader sees `max(stored, floor - 1)`, so a value
  * written before the cutoff was recorded never sends the backfill, or the resumer, below it. The ChainDownloader side
  * (what is queued, asked for and stored) is in `ChainDownloaderCutoffSpec`.
  */
class BackfillFloorSpec extends AnyFlatSpec with Matchers:

  private val C: BigInt = 100
  private val cutoffHash: ByteString = ByteString(Array.fill(32)(0x3c.toByte))

  final private class Datadir(layout: Boolean):
    val node: EphemOnLayout = new EphemOnLayout:
      def pathLive: Boolean = layout
    val appState: AppStateStorage = node.storagesInstance.storages.appStateStorage
    def stored(key: String): Option[BigInt] = appState.get(key).map(BigInt(_))
    def cursors: (BigInt, BigInt) = (appState.getBackfillBestBody(), appState.getBackfillBestReceipt())
    def cutAt(c: BigInt = C, anchored: Boolean = false): Unit =
      appState.recordHistoryCutoff(HistoryCutoff(c, cutoffHash, anchored)).commit()

  for pathLive <- EphemOnLayout.Both do
    "The body and receipt cursors" should s"read at the floor on a datadir that wrote them before the cutoff (pre-C9a) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.putBackfillBestBody(0).and(d.appState.putBackfillBestReceipt(0)).commit()
      // the cutoff written alone, as a datadir older than this rule would have it
      d.appState.put(Keys.HistoryCutoff, HistoryCutoff(C, cutoffHash).encode).commit()
      d.stored(Keys.BackfillBestBody) shouldBe Some(BigInt(0))
      d.cursors shouldBe (C - 1, C - 1)
    }

    it should s"read at the floor after a clear removed them ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.cutAt()
      d.appState.clearBackfillCursors().commit()
      d.stored(Keys.BackfillBestBody) shouldBe None
      d.cursors shouldBe (C - 1, C - 1)
    }

    it should s"read at the floor for a point set on a datadir mid-backfill, and keep a cursor already above it ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.putBackfillBestBody(30).and(d.appState.putBackfillBestReceipt(250)).commit()
      d.cutAt()
      d.cursors shouldBe (C - 1, BigInt(250))
    }

    it should s"be raised in the batch that records the cutoff ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.putBackfillBestBody(7).and(d.appState.putBackfillBestReceipt(3)).commit()
      val batch = d.appState.recordHistoryCutoff(HistoryCutoff(C, cutoffHash))
      // nothing is written before the batch is
      d.appState.getHistoryCutoff() shouldBe None
      d.stored(Keys.BackfillBestBody) shouldBe Some(BigInt(7))
      batch.commit()
      d.appState.getHistoryCutoff() shouldBe Some(HistoryCutoff(C, cutoffHash))
      d.stored(Keys.BackfillBestBody) shouldBe Some(C - 1)
      d.stored(Keys.BackfillBestReceipt) shouldBe Some(C - 1)
    }

    it should s"not be written below the floor by a reset to 0 or a rewind ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.cutAt()
      // ChainDownloader.establishTip's reset and rewindTo's lowering write through these setters
      d.appState.putBackfillBestBody(0).and(d.appState.putBackfillBestReceipt(0)).commit()
      d.stored(Keys.BackfillBestBody) shouldBe Some(C - 1)
      d.stored(Keys.BackfillBestReceipt) shouldBe Some(C - 1)
      d.appState.putBackfillBestBody(40).commit()
      d.stored(Keys.BackfillBestBody) shouldBe Some(C - 1)
      d.appState.putBackfillBestBody(140).commit()
      d.stored(Keys.BackfillBestBody) shouldBe Some(BigInt(140))
    }

    it should s"not be lowered below the floor by backfillCursorsAtMost or headerCursorsBackTo ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.cutAt()
      d.appState
        .putBackfillBestHeader(300)
        .and(d.appState.putBackfillBestBody(300))
        .and(d.appState.putBackfillBestReceipt(300))
        .commit()
      d.appState.backfillCursorsAtMost(50, ByteString(Array.fill(32)(1.toByte))).commit()
      d.appState.getBackfillBestHeader() shouldBe BigInt(50) // the header cursor has no floor: headers are all kept
      d.cursors shouldBe (C - 1, C - 1)
      d.stored(Keys.BackfillBestBody) shouldBe Some(C - 1)

      val e = new Datadir(pathLive)
      e.cutAt()
      e.appState.putBackfillBestHeader(300).and(e.appState.putBackfillBestBody(300)).commit()
      e.appState
        .holdTheSyncToTheBranch(
          PivotOnBranch(41, ByteString(Array.fill(32)(2.toByte))),
          _ => Some(ByteString(Array.fill(32)(3.toByte)))
        )
        .commit()
      e.appState.getBackfillBestHeader() shouldBe BigInt(40)
      e.stored(Keys.BackfillBestBody) shouldBe Some(C - 1)
    }

    it should s"leave the resumer nothing to do below the floor, for a pivot hand-off then a restart ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      val P: BigInt = 500
      // a SNAP hand-off at P with pivot's cutoff P + 1 anchored on P; the backfill target was P, nothing fetched
      d.appState.putSnapSyncPivotBlock(P).and(d.appState.snapSyncDone()).commit()
      d.appState.putBackfillTarget(P).and(d.appState.putBackfillBestHeader(P)).commit()
      d.appState.putBackfillBestBody(0).and(d.appState.putBackfillBestReceipt(0)).commit()
      d.appState.needsBackfillResume() shouldBe true // without the cutoff, every body below P is still to fetch
      d.cutAt(P + 1, anchored = true)
      // the restart: the cursors read at P, and no backfill is resumed
      d.cursors shouldBe (P, P)
      d.appState.needsBackfillResume() shouldBe false
    }

    it should s"still resume the blocks above the floor ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.snapSyncDone().commit()
      d.appState.putBackfillTarget(150).and(d.appState.putBackfillBestHeader(150)).commit()
      d.cutAt()
      d.appState.needsBackfillResume() shouldBe true // 100..150 are held from the cutoff and not fetched yet
      d.cursors shouldBe (C - 1, C - 1)
    }

    "The history floor" should s"be the recorded cutoff, kept with none, and 0 with none recorded ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val d = new Datadir(pathLive)
      d.appState.historyFloor shouldBe BigInt(0)
      d.appState.putBackfillBestBody(0).commit()
      d.stored(Keys.BackfillBestBody) shouldBe Some(BigInt(0)) // with none recorded, today's values exactly
      d.appState.getBackfillBestBody() shouldBe BigInt(0)
      d.cutAt()
      d.appState.historyFloor shouldBe C
    }

    // ── StoredBodyRepair below the floor (F-B4) ───────────────────────────────────────────────────────────────────────

    /** A pivot whose header commits to transactions, so no body can be derived for it. */
    final class RepairDatadir(pivot: BigInt, cutoff: Option[BigInt], layout: Boolean):
      val d = new Datadir(layout)
      private val fixture = Fixtures.Blocks.Block3125369
      val header: BlockHeader = fixture.header.copy(number = BlockNumber(pivot))
      val genesis: BlockHeader = fixture.header.copy(
        number = BlockNumber(0),
        transactionsRoot = com.chipprbots.ethereum.domain.TrieRoot(BlockHeader.EmptyMpt),
        ommersHash = BlockHash(BlockHeader.EmptyOmmers)
      )
      d.node.blockchainWriter.storeBlockHeader(genesis).commit()
      d.node.blockchainWriter.storeBlockHeader(header).commit()
      d.appState.putSnapSyncPivotBlock(pivot).and(d.appState.snapSyncDone()).commit()
      d.appState.putBackfillBestHeader(pivot).commit()
      cutoff.foreach(c => d.cutAt(c))
      def run(): Seq[StoredBodyRepair.Outcome] =
        StoredBodyRepair.run(d.node.blockchainReader, d.node.blockchainWriter, d.appState)
      def body: Option[BlockBody] = d.node.blockchainReader.getBlockBodyByHash(header.hash)
      def bodyOfGenesis: Option[BlockBody] = d.node.blockchainReader.getBlockBodyByHash(genesis.hash)

    "StoredBodyRepair" should s"remove a wrong pivot body below the floor (an ommer-window block) and never re-arm ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val r = new RepairDatadir(pivot = 90, cutoff = Some(C), pathLive)
      r.d.node.blockchainWriter.storeBlockBody(r.header.hash, BlockBody.empty).commit()
      r.d.appState.putBackfillTarget(0).commit()
      val outcomes = r.run()
      outcomes.map(o => (o.label, o.action.getClass.getSimpleName, o.refetchArmed)) should contain(
        ("SNAP pivot", "Remove", false)
      )
      r.body shouldBe None
      r.d.appState.getBackfillTarget() shouldBe BigInt(0) // not raised: no resume below the floor
      r.d.appState.needsBackfillResume() shouldBe false
    }

    it should s"leave an absent pivot body below the floor absent, with no re-arm ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val r = new RepairDatadir(pivot = 90, cutoff = Some(C), pathLive)
      r.d.appState.putBackfillTarget(0).commit()
      r.run().filter(_.label == "SNAP pivot") shouldBe empty
      r.d.appState.getBackfillTarget() shouldBe BigInt(0)
      r.d.appState.needsBackfillResume() shouldBe false
    }

    it should s"re-arm as before above the floor, and with none ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      Seq(Some(C), None).foreach { cutoff =>
        withClue(s"cutoff $cutoff: ") {
          val r = new RepairDatadir(pivot = 150, cutoff = cutoff, pathLive)
          r.d.node.blockchainWriter.storeBlockBody(r.header.hash, BlockBody.empty).commit()
          val pivot = r.run().find(_.label == "SNAP pivot").getOrElse(fail("the pivot was not repaired"))
          pivot.action.getClass.getSimpleName shouldBe "Remove"
          pivot.refetchArmed shouldBe true
          r.d.appState.getBackfillTarget() shouldBe BigInt(150)
          r.d.appState.needsBackfillResume() shouldBe true
        }
      }
    }

    it should s"always rewrite an absent genesis body ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val r = new RepairDatadir(pivot = 90, cutoff = Some(C), pathLive)
      r.bodyOfGenesis shouldBe None
      r.run().map(_.label) should contain("genesis")
      r.bodyOfGenesis shouldBe Some(BlockBody.empty)
    }
