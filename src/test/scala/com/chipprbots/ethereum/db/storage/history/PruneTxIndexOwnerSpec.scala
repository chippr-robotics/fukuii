package com.chipprbots.ethereum.db.storage.history

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import scala.collection.mutable.ArrayBuffer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.CanonicalHeadLock
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T331 (C9 d5 (b), V-B7): the compare-hash rule of the `l` rows and the lock it is read under. A transaction
  * in an uncle below the cutoff and in a canonical block above it keeps its row; a row whose stored block hash is the
  * pruned block is deleted; and a prune batch that races a writer of the canonical index (the fork choice on the hash
  * layout, which takes `CanonicalHeadLock`; an import on the unified layout, which takes the state's head-move lock)
  * waits for it and then reads what that writer wrote, so a kept block's row is never deleted. The batch is built and
  * written inside the lock and never inside the per-block insert lock.
  */
class PruneTxIndexOwnerSpec extends AnyFlatSpec with Matchers:

  private val Small = HistoryPruner.Limits(maxBlocks = 3, maxVisited = 4)

  private class Node(layout: Boolean) extends HistoryExpiryNode("sepolia", layout):
    val blocks: Vector[SeededBlock] = seed(19)
    cutoffAt(blocks(10), BigInt(10) + HistoryPruner.ImmutabilityThreshold)

    def pruner(withLock: HistoryLock = lock): HistoryPruner = new HistoryPruner(stores, withLock, Small)

    /** Whether a thread waits for the lock the writers of the canonical index take. */
    def waitsForTheLock(thread: Thread): Boolean =
      storagesInstance.storages.pathStateStorage match
        case Some(state) => state.lock.waiting > 0
        case None        => CanonicalHeadLock.isWaiting(thread)

    /** The prune's thread is held back until `release`; `writerHolds` runs inside the writer's hold. */
    def raced(writerHolds: () => Unit): Unit =
      // the intent is written before the race: the batches are what races
      val p = pruner()
      p.begin() shouldBe a[HistoryPruner.Begin.Begun]
      p.acknowledged()
      val inside = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val failure = new AtomicReference[Throwable](null)
      val writer = new Thread(() =>
        try
          // the writer's hold, as the node's own: the fork choice rewrites the index under CanonicalHeadLock; an import on
          // the unified layout moves the head under the state's lock
          lock.held("a writer of the canonical index") {
            inside.countDown()
            release.await(10, TimeUnit.SECONDS)
            writerHolds()
          }
        catch case e: Throwable => failure.set(e)
      )
      writer.start()
      inside.await(10, TimeUnit.SECONDS) shouldBe true
      val stepped = new AtomicReference[HistoryPruner.Step](null)
      val pruning = new Thread(() => stepped.set(p.step()))
      pruning.start()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while !waitsForTheLock(pruning) && pruning.isAlive && System.nanoTime() < deadline do Thread.onSpinWait()
      withClue("the prune's batch waits for the writer's hold: ")(waitsForTheLock(pruning) shouldBe true)
      stepped.get() shouldBe null // it has not run
      release.countDown()
      writer.join(10000)
      pruning.join(10000)
      Option(failure.get()).foreach(throw _)
      stepped.get() shouldBe a[HistoryPruner.Step.Pruned]

  for pathLive <- EphemOnLayout.Both do
    val tag = EphemOnLayout.name(pathLive)
    behavior of "the l compare-hash rule"

    it should s"keep the row of a transaction in an uncle below the cutoff and in a canonical block above it $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      val shared: SignedTransaction = blocks(15).txs.head
      // the uncle (a side block at height 5) holds the same transaction; stored first, so the canonical block's own body
      // write takes the row back, as a later canonical block does
      val uncle: SeededBlock = SeededBlock(headerOn(blocks(4).header, salt = 2), Seq(shared))
      blockchainWriter
        .storeBlockByHashOnly(com.chipprbots.ethereum.domain.Block(uncle.header, BlockBody(uncle.txs, Nil)))
        .and(blockchainWriter.storeBlockBody(BlockHash(uncle.hash), BlockBody(uncle.txs, Nil)))
        .commit()
      stores.txMapping.get(shared.hash.value) shouldBe Some(TransactionLocation(uncle.hash, 0))
      blockchainWriter.storeBlockBody(BlockHash(blocks(15).hash), BlockBody(blocks(15).txs, Nil)).commit()
      stores.txMapping.get(shared.hash.value) shouldBe Some(TransactionLocation(blocks(15).hash, 0))
      prune(pruner())
      stores.txMapping.get(shared.hash.value) shouldBe Some(TransactionLocation(blocks(15).hash, 0))
      hasBody(uncle) shouldBe true // a side block is not visited
      ownedRows(blocks(15)) shouldBe 2

    it should s"delete a row whose stored block hash is the pruned block $tag" taggedAs UnitTest in new Node(pathLive):
      val own: Seq[SignedTransaction] = blocks(5).txs
      own.foreach(tx => stores.txMapping.get(tx.hash.value).map(_.blockHash) shouldBe Some(blocks(5).hash))
      prune(pruner())
      own.foreach(tx => stores.txMapping.get(tx.hash.value) shouldBe None)

    behavior of "the prune batch racing a writer of the canonical index"

    it should s"never delete the row a kept block takes over while the batch waits for the lock $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      val shared: SignedTransaction = blocks(2).txs.head // block 2 is in the first batch
      // under the writer's hold a kept block (15) takes the row of a transaction of the block the batch is about to prune:
      // on the hash layout through the fork choice's own rewrite of the index (rewriteCanonicalIndex, whose write is
      // inside CanonicalHeadLock), on the unified layout through an import's write of the head
      val takeOver: () => Unit =
        () => stores.txMapping.put(shared.hash.value, TransactionLocation(blocks(15).hash, 0)).commit()
      raced { () =>
        if storagesInstance.storages.pathStateStorage.isDefined then takeOver()
        else
          blockchainWriter
            .rewriteCanonicalIndex(
              put = Seq((BigInt(15), BlockHash(blocks(15).hash))),
              remove = Nil,
              newBest = None,
              left = Nil,
              chain = Seq(BlockHash(blocks(15).hash)),
              reader = blockchainReader,
              beforeTheWrite = takeOver
            )
            .isRight shouldBe true
      }
      // the batch ran after the writer: the row the kept block took is kept, the other rows of the pruned block are gone
      stores.txMapping.get(shared.hash.value) shouldBe Some(TransactionLocation(blocks(15).hash, 0))
      stores.txMapping.get(blocks(2).txs(1).hash.value) shouldBe None

    it should s"build and write each batch inside the lock, and never inside the per-block insert lock $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      val taken: ArrayBuffer[String] = scala.collection.mutable.ArrayBuffer.empty[String]
      val checking: HistoryLock = new HistoryLock:
        def held[A](what: String)(body: => A): A =
          lock.held(what) {
            taken += what
            headMoveLockHeld shouldBe true
            com.chipprbots.ethereum.ledger.ChainInsertLock.heldByCurrentThread shouldBe false
            body
          }
      prune(pruner(checking))
      // the intent first, each batch, the end write last: each one of them took the lock, not only the batches
      taken.head shouldBe "the history prune's intent"
      taken.last shouldBe "the end of the history prune"
      taken.count(_ == "the history prune's intent") shouldBe 1
      taken.count(_ == "the end of the history prune") shouldBe 1
      taken.count(_ == "a batch of the history prune") should be >= 3
