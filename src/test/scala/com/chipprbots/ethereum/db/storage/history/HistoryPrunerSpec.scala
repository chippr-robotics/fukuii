package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.blockchain.sync.HistoryPruneRunner
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.db.storage.history.HistoryPruner.Step
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.CanonicalTxLookup
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T297 (C9 d5): the prune on a seeded store, on an ETH-config and an ETC-config store, on both state layouts.
  * It deletes exactly `b`, `r` and `l` below the cutoff from block 1 and never the genesis body; the intent is one
  * synced write; nothing is deleted before the downloader acknowledges it; the batches are atomic and bounded; a kill
  * at every step resumes to the end an uninterrupted run reaches; it deletes only below `min(cutoff, head - 90,000)`.
  */
class HistoryPrunerSpec extends AnyFlatSpec with Matchers:

  /** Small batches, so a prune of nine blocks takes several. */
  private val Small = HistoryPruner.Limits(maxBlocks = 3, maxVisited = 4)
  private val Last = 19
  private val CutoffNumber = 10

  private class Node(chain: String, layout: Boolean) extends HistoryExpiryNode(chain, layout):
    val blocks: Vector[SeededBlock] = seed(Last)
    val cutoffBlock: SeededBlock = blocks(CutoffNumber)
    val head: BigInt = BigInt(CutoffNumber) + HistoryPruner.ImmutabilityThreshold
    val cutoff: HistoryCutoff = cutoffAt(cutoffBlock, head)
    def pruner(kill: HistoryKillPoints = HistoryKillPoints.None, limits: HistoryPruner.Limits = Small): HistoryPruner =
      new HistoryPruner(stores, lock, limits, kill)
    def below: Vector[SeededBlock] = blocks.slice(1, CutoffNumber)
    def kept: Vector[SeededBlock] = blocks.drop(CutoffNumber)

  for
    chain <- Seq("sepolia", "etc")
    pathLive <- EphemOnLayout.Both
  do
    val tag = s"($chain) ${EphemOnLayout.name(pathLive)}"
    behavior of "the history prune"

    it should s"delete exactly b, r and l below the cutoff from block 1, and nothing else $tag" taggedAs (UnitTest) in new Node(
      chain,
      pathLive
    ):
      below.foreach { b =>
        hasBody(b) shouldBe true
        hasReceipts(b) shouldBe true
        ownedRows(b) shouldBe 2
      }
      val untouchedBefore = untouched
      val keptBefore: Vector[(SeededBlock, (Boolean, Boolean, Int))] =
        kept.map(b => b -> (hasBody(b), hasReceipts(b), ownedRows(b)))

      prune(pruner())

      below.foreach { b =>
        withClue(s"block ${b.number}: ") {
          hasBody(b) shouldBe false
          hasReceipts(b) shouldBe false
          ownedRows(b) shouldBe 0
        }
      }
      // the genesis body stays, the cutoff block and everything above are untouched
      hasBody(blocks.head) shouldBe true
      kept.map(b => b -> (hasBody(b), hasReceipts(b), ownedRows(b))) shouldBe keptBefore
      kept.foreach(b => ownedRows(b) shouldBe 2)
      // headers, the number index, chain weights and block-access lists are never deleted
      sameRows(untouchedBefore, untouched)
      // the end write: the cursor is gone, history.earliest records the cutoff with its hash, the compaction is owed
      appState.getHistoryPruneCursor() shouldBe None
      appState.getHistoryEarliest() shouldBe Some(BigInt(CutoffNumber))
      appState.getHistoryEarliestHash() shouldBe Some(cutoffBlock.hash)
      appState.getHistoryPrunedTo() shouldBe Some(BigInt(CutoffNumber))
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice.First)

    it should s"never delete the genesis body, even when the cursor is asked for 0 $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      an[IllegalArgumentException] should be thrownBy appState.putHistoryPruneCursor(0)
      prune(pruner())
      hasBody(blocks.head) shouldBe true
      stores.dataSource.get(Namespaces.BodyNamespace, blocks.head.hash.toIndexedSeq) shouldBe defined

    it should s"keep a side-chain block below the cutoff: the prune walks canonical numbers $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val side: SeededBlock = SeededBlock(headerOn(blocks(3).header, salt = 1), Seq(transfer(9999)))
      // by hash only: a stored side block does not take the number index over
      blockchainWriter
        .storeBlockByHashOnly(Block(side.header, BlockBody(side.txs, Nil)))
        .and(blockchainWriter.storeBlockBody(side.header.hash, BlockBody(side.txs, Nil)))
        .and(
          blockchainWriter.storeReceipts(
            side.header.hash,
            Seq(
              LegacyReceipt.withHashOutcome(
                ByteString(Array.fill[Byte](32)(7)),
                21000,
                BloomFilter(ByteString(Array.fill[Byte](256)(0))),
                Nil
              )
            )
          )
        )
        .commit()
      hasBody(side) shouldBe true
      hasReceipts(side) shouldBe true
      prune(pruner())
      hasBody(side) shouldBe true
      hasReceipts(side) shouldBe true
      ownedRows(side) shouldBe 1
      hasBody(blocks(4)) shouldBe false

    it should s"batch atomically with its cursor and within its bounds $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val p: HistoryPruner = pruner()
      p.begin()
      p.acknowledged()
      var batches = 0
      var step: Step = p.step()
      while step.isInstanceOf[HistoryPruner.Step.Pruned] do
        val HistoryPruner.Step.Pruned(count, _, _, cursor) = step: @unchecked
        count should be <= Small.maxBlocks
        batches += 1
        // every block below the cursor is pruned and every block from it on is whole: the cursor and the deletes of a
        // batch are one write
        blocks.filter(b => b.number >= 1 && b.number < cursor).foreach(b => hasBody(b) shouldBe false)
        blocks.filter(b => b.number >= cursor).foreach(b => hasBody(b) shouldBe true)
        appState.getHistoryPruneCursor() shouldBe Some(cursor)
        step = p.step()
      batches should be > 1
      step shouldBe HistoryPruner.Step.Reached

    it should s"delete nothing before the intent is acknowledged $tag" taggedAs UnitTest in new Node(chain, pathLive):
      val p: HistoryPruner = pruner()
      p.step() shouldBe HistoryPruner.Step.NotAcknowledged // no intent yet: nothing can be deleted
      p.begin() shouldBe a[HistoryPruner.Begin.Begun]
      val before: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] =
        rows(Namespaces.BodyNamespace, Namespaces.ReceiptsNamespace, Namespaces.TransactionMappingNamespace)
      p.step() shouldBe HistoryPruner.Step.NotAcknowledged
      p.step() shouldBe HistoryPruner.Step.NotAcknowledged
      sameRows(
        before,
        rows(Namespaces.BodyNamespace, Namespaces.ReceiptsNamespace, Namespaces.TransactionMappingNamespace)
      )
      p.acknowledged()
      p.step() shouldBe a[HistoryPruner.Step.Pruned]
      // a resume is acknowledged again: a new begin takes the acknowledgement back
      p.begin() shouldBe a[HistoryPruner.Begin.Begun]
      p.step() shouldBe HistoryPruner.Step.NotAcknowledged

    it should s"delete only below min(cutoff, head - 90,000), and answer 4444 below the cutoff at once $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      // a head only 5 + 90,000 deep: the guard lets blocks 1 to 4 go
      appState.putBestBlockInfo(BlockInfo(ByteString(Array.fill[Byte](32)(9)), BigInt(5) + 90000)).commit()
      val p: HistoryPruner = pruner()
      p.begin()
      p.acknowledged()
      var step: Step = p.step()
      BoundedLoop.whileDo(step.isInstanceOf[HistoryPruner.Step.Pruned]) { step = p.step() }
      step shouldBe HistoryPruner.Step.Waiting(cursor = 5, ceiling = 5)
      blocks.slice(1, 5).foreach(b => hasBody(b) shouldBe false)
      blocks.drop(5).foreach(b => hasBody(b) shouldBe true)
      // blocks 5 to 9 are below the cutoff: their rows survive the guard, and a lookup by hash answers nothing, as
      // for any expired transaction (the gate reads the cutoff, which the intent made current)
      appState.historyRange.refresh().cutoff shouldBe BigInt(CutoffNumber)
      ownedRows(blocks(7)) shouldBe 2
      CanonicalTxLookup(stores.txMapping, blockchainReader, blocks(7).txs.head.hash.value) shouldBe None
      CanonicalTxLookup(stores.txMapping, blockchainReader, blocks(15).txs.head.hash.value) shouldBe defined
      // the head moves on: the prune goes on, and ends
      appState.putBestBlockInfo(BlockInfo(ByteString(Array.fill[Byte](32)(9)), head)).commit()
      step = p.step()
      BoundedLoop.whileDo(step.isInstanceOf[HistoryPruner.Step.Pruned]) { step = p.step() }
      step shouldBe HistoryPruner.Step.Reached
      p.finish() shouldBe true
      blocks.slice(1, CutoffNumber).foreach(b => hasBody(b) shouldBe false)

    it should s"keep the row a kept block owns: a row is deleted only if it names the pruned block $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      // a transaction of the pruned block 5 that a kept block (15) took the row of, as a reorg does: its row names 15
      val shared: SignedTransaction = blocks(5).txs.head
      stores.txMapping.put(shared.hash.value, TransactionLocation(blocks(15).hash, 0)).commit()
      prune(pruner())
      stores.txMapping.get(shared.hash.value) shouldBe Some(TransactionLocation(blocks(15).hash, 0))
      // the other transaction of block 5 named block 5, and is gone
      stores.txMapping.get(blocks(5).txs(1).hash.value) shouldBe None

    it should s"record history.earliest only where it claims no more than is known: not while the backfill has a gap above the cutoff $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      // SNAP handed off at 15 and the backfill has not run: blocks 10 to 15 are not held, so the marker, which says that
      // history from it is held, is not written by a prune that ends at 10
      appState.putSnapSyncPivotBlock(15).and(appState.snapSyncDone()).commit()
      prune(pruner())
      appState.getHistoryEarliest() shouldBe None
      appState.getHistoryPruneCursor() shouldBe None
      appState.historyRange.refresh().lowestHeld shouldBe BigInt(16)

    it should s"record it where the pivot cutoff is L itself (P + 1, anchored on P) $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      appState.putSnapSyncPivotBlock(15).and(appState.snapSyncDone()).commit()
      val pivotCutoff: HistoryCutoff = HistoryCutoff(16, blocks(15).hash, anchored = true)
      appState.recordHistoryCutoff(pivotCutoff).commit()
      appState
        .putBestBlockInfo(
          BlockInfo(ByteString(Array.fill[Byte](32)(9)), BigInt(16) + HistoryPruner.ImmutabilityThreshold)
        )
        .commit()
      prune(pruner())
      appState.getHistoryEarliest() shouldBe Some(BigInt(16))
      appState.getHistoryEarliestHash() shouldBe Some(blocks(15).hash)
      // the window bodies below the pivot went with the rest (the head is 90,000 past them), and 16 on is kept
      blocks.slice(1, 16).foreach(b => hasBody(b) shouldBe false)
      blocks.drop(16).foreach(b => hasBody(b) shouldBe true)

    it should s"write no namespace but b, r, l and AppState: a row seeded in every other one is as it was $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val written: Set[IndexedSeq[Byte]] = Set(
        Namespaces.BodyNamespace,
        Namespaces.ReceiptsNamespace,
        Namespaces.TransactionMappingNamespace,
        Namespaces.AppStateNamespace
      )
      val others: Seq[IndexedSeq[Byte]] = Namespaces.nsSeq.filterNot(written.contains)
      others.foreach { ns =>
        val key: IndexedSeq[Byte] = ByteString("seeded-row")
        stores.dataSource.update(Seq(DataSourceUpdate(ns, Nil, Seq(key -> ByteString(ns.head, 1.toByte)))))
      }
      val before: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] = rows(others*)
      before.size should be >= others.size
      prune(pruner())
      // state, code, flat and path-keyed rows, the headers and the indexes: the prune reaches none of them
      sameRows(before, rows(others*))

    it should s"hold the range its readers hold current when it ends, whatever they held before the cutoff $tag" taggedAs UnitTest in {
      val node = new HistoryExpiryNode(chain, pathLive) {}
      import node.*
      val seeded = seed(Last)
      appState.historyRange.current.cutoff shouldBe BigInt(0) // held before any cutoff was recorded
      cutoffAt(seeded(CutoffNumber), BigInt(CutoffNumber) + HistoryPruner.ImmutabilityThreshold)
      prune(new HistoryPruner(stores, lock, Small))
      appState.historyRange.current.cutoff shouldBe BigInt(CutoffNumber)
      appState.historyRange.current.earliest shouldBe BigInt(CutoffNumber)
    }

    it should s"never lower a marker a checkpoint import or a backfill recorded above the cutoff $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      appState.putHistoryEarliest(BigInt(14)).commit()
      prune(pruner())
      appState.getHistoryEarliest() shouldBe Some(BigInt(14))
      appState.getHistoryEarliestHash() shouldBe None

    it should s"refuse to begin when the canonical header at the cutoff has another hash, or is absent $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      // the recorded cutoff names another block's hash at the same number
      appState.recordHistoryCutoff(HistoryCutoff(CutoffNumber, blocks(CutoffNumber + 1).hash)).commit()
      val before: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] = rows(Namespaces.AppStateNamespace, Namespaces.BodyNamespace)
      pruner().begin() match
        case HistoryPruner.Begin.Refused(why) => why should include("not the hash")
        case other                            => fail(s"expected a refusal, got $other")
      sameRows(before, rows(Namespaces.AppStateNamespace, Namespaces.BodyNamespace))

    it should s"refuse to begin when the header at the cutoff is not stored $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val ahead: HistoryCutoff = HistoryCutoff(Last + 50, blocks(CutoffNumber).hash)
      appState.recordHistoryCutoff(ahead).commit()
      val before: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] = rows(Namespaces.AppStateNamespace)
      pruner().begin() match
        case HistoryPruner.Begin.Refused(why) => why should include("is not stored")
        case other                            => fail(s"expected a refusal, got $other")
      sameRows(before, rows(Namespaces.AppStateNamespace))

    it should s"do nothing with history.chain = none: no cutoff, no cursor, no row touched $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val fresh: HistoryExpiryNode = new HistoryExpiryNode(chain, this.pathLive) {}
      fresh.seed(Last)
      val before: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] = fresh.rows(
        Namespaces.AppStateNamespace,
        Namespaces.BodyNamespace,
        Namespaces.ReceiptsNamespace,
        Namespaces.TransactionMappingNamespace,
        Namespaces.HeaderNamespace
      )
      HistoryPruneRunner.owed(fresh.appState) shouldBe false
      val p = new HistoryPruner(fresh.stores, fresh.lock)
      p.begin() shouldBe a[HistoryPruner.Begin.Idle]
      p.acknowledged()
      p.step() shouldBe HistoryPruner.Step.Idle
      fresh.sameRows(
        before,
        fresh.rows(
          Namespaces.AppStateNamespace,
          Namespaces.BodyNamespace,
          Namespaces.ReceiptsNamespace,
          Namespaces.TransactionMappingNamespace,
          Namespaces.HeaderNamespace
        )
      )
