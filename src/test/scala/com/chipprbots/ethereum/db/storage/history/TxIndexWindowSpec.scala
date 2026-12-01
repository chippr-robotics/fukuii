package com.chipprbots.ethereum.db.storage.history

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.db.storage.history.HistoryKillPoints.Point
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.CanonicalTxLookup
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T335 (C9 d10, V-W8): the transaction-index window. With `history.transactions = W` the un-indexer deletes
  * the `l` rows of blocks below `head + 1 - W` with the compare-hash rule, under the prune's lock, keeps
  * `history.txindex.tail`, resumes after a kill, and a lookup by hash below the window answers null; the backfill
  * stores bodies below the window without rows; when W grows, or returns to 0, the rows below the tail are indexed
  * again, down to the new window or to the earliest held block; with 0 (the default) nothing is deleted.
  */
class TxIndexWindowSpec extends AnyFlatSpec with Matchers:

  private val Last = 30
  private val Small = TxIndexWindow.Limits(maxBlocks = 4, maxVisited = 5)

  private class Counting extends HistoryKillPoints:
    val seen: scala.collection.mutable.Map[Point, Int] =
      scala.collection.mutable.Map.empty[HistoryKillPoints.Point, Int].withDefaultValue(0)
    def at(p: HistoryKillPoints.Point): Unit = seen(p) += 1

  private class Node(chain: String, layout: Boolean) extends HistoryExpiryNode(chain, layout):
    val blocks: Vector[SeededBlock] = seed(Last)
    val fullIndex: Rows = rows(Namespaces.TransactionMappingNamespace)
    @volatile var w: BigInt = 10
    val entered = new AtomicInteger(0)
    val countingLock: HistoryLock = new HistoryLock:
      def held[A](what: String)(body: => A): A =
        lock.held(what) {
          entered.incrementAndGet()
          body
        }

    def window(kill: HistoryKillPoints = HistoryKillPoints.None): TxIndexWindow =
      new TxIndexWindow(stores, () => w, countingLock, Small, kill)

    def runToIdle(win: TxIndexWindow): Unit =
      var step = win.step()
      BoundedLoop.whileDo(step != TxIndexWindow.Step.Idle) { step = win.step() }

    def lookup(b: SeededBlock): Option[CanonicalTxLookup.Found] =
      CanonicalTxLookup(stores.txMapping, blockchainReader, b.txs.head.hash.value)

    def everything: Rows =
      rows(
        Namespaces.TransactionMappingNamespace,
        Namespaces.AppStateNamespace,
        Namespaces.BodyNamespace,
        Namespaces.ReceiptsNamespace
      )

  for
    chain <- Seq("sepolia", "etc")
    pathLive <- EphemOnLayout.Both
  do
    val tag = s"($chain) ${EphemOnLayout.name(pathLive)}"
    behavior of "the transaction-index window"

    it should s"delete the rows of the blocks below head + 1 - W, keep the tail, and answer null below the window $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      runToIdle(window())
      // the head is 30 and W is 10: blocks 21 to 30 are indexed
      appState.getHistoryTxIndexTail() shouldBe Some(BigInt(21))
      blocks.slice(1, 21).foreach { b =>
        withClue(s"block ${b.number}: ") {
          ownedRows(b) shouldBe 0
          lookup(b) shouldBe None
          hasBody(b) shouldBe true // the body stays: only the index is windowed
          hasReceipts(b) shouldBe true
        }
      }
      blocks.drop(21).foreach { b =>
        ownedRows(b) shouldBe 2
        lookup(b) shouldBe defined
      }
      entered.get() should be > 0 // every batch took the prune's lock

    it should s"take the lock of the canonical index for every batch, and never inside the insert lock $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val insideChecks = new AtomicInteger(0)
      val checking: HistoryLock = new HistoryLock:
        def held[A](what: String)(body: => A): A =
          lock.held(what) {
            // the node's own lock is held by this thread, and the per-block insert lock is not
            insideChecks.incrementAndGet()
            com.chipprbots.ethereum.ledger.ChainInsertLock.heldByCurrentThread shouldBe false
            headMoveLockHeld shouldBe true
            body
          }
      runToIdle(new TxIndexWindow(stores, () => w, checking, Small))
      insideChecks.get() should be >= 5

    it should s"keep a row a kept block owns: a row is deleted only if it names the block being un-indexed $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val shared: SignedTransaction = blocks(5).txs.head
      stores.txMapping.put(shared.hash.value, TransactionLocation(blocks(25).hash, 0)).commit()
      runToIdle(window())
      stores.txMapping.get(shared.hash.value) shouldBe Some(TransactionLocation(blocks(25).hash, 0))
      stores.txMapping.get(blocks(5).txs(1).hash.value) shouldBe None

    it should s"follow the head: blocks leave the window as it moves $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val win: TxIndexWindow = window()
      runToIdle(win)
      appState.putBestBlockInfo(BlockInfo(ByteString(Array.fill[Byte](32)(9)), BigInt(Last + 5))).commit()
      runToIdle(win)
      appState.getHistoryTxIndexTail() shouldBe Some(BigInt(Last + 5 + 1 - 10))
      ownedRows(blocks(25)) shouldBe 0
      ownedRows(blocks(26)) shouldBe 2

    it should s"index again below the tail when W grows, and when it is set back to 0 $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      val win: TxIndexWindow = window()
      runToIdle(win)
      w = 20 // blocks 11 to 20 return
      runToIdle(win)
      appState.getHistoryTxIndexTail() shouldBe Some(BigInt(11))
      blocks.slice(11, 21).foreach(b => ownedRows(b) shouldBe 2)
      blocks.slice(1, 11).foreach(b => ownedRows(b) shouldBe 0)
      lookup(blocks(15)) shouldBe defined
      w = 0 // every held block: down to block 1, the earliest held, and no tail
      runToIdle(win)
      appState.getHistoryTxIndexTail() shouldBe None
      blocks.drop(1).foreach(b => ownedRows(b) shouldBe 2)
      // the index is as it was before any window: the same rows, byte for byte
      sameRows(fullIndex, rows(Namespaces.TransactionMappingNamespace))

    it should s"index again only down to the earliest held block $tag" taggedAs UnitTest in new Node(chain, pathLive):
      val win: TxIndexWindow = window()
      runToIdle(win)
      // a cutoff at 8: history below it is not held (the prune took its rows too)
      val cutoff: HistoryCutoff = cutoffAt(blocks(8), BigInt(Last))
      (1 until 8).foreach(n => blockchainWriter.removeBlockBody(BlockHash(blocks(n).hash)).commit())
      appState.historyRange.refresh().earliest shouldBe BigInt(8)
      w = 0
      runToIdle(win)
      appState.getHistoryTxIndexTail() shouldBe None
      blocks.slice(1, 8).foreach(b => ownedRows(b) shouldBe 0) // below the earliest held: not indexed again
      blocks.slice(8, 21).foreach(b => ownedRows(b) shouldBe 2)
      cutoff.number shouldBe BigInt(8)

    it should s"delete nothing and read nothing with the default window of 0 $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      w = 0
      val before = everything
      window().step() shouldBe TxIndexWindow.Step.Idle
      sameRows(before, everything)
      entered.get() shouldBe 0 // not even the lock is taken: the default window is inert
      appState.getHistoryTxIndexTail() shouldBe None

    it should s"store a backfilled body below head + 1 - W without its rows, and from there with them $tag" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      appState.setTxIndexWindow(10)
      val below: SeededBlock = SeededBlock(headerOn(blocks(2).header, salt = 3), Seq(transfer(7001)))
      val inside: SeededBlock = SeededBlock(headerOn(blocks(25).header, salt = 3), Seq(transfer(7002)))
      // a body below the window: stored, no row. A body inside: stored with its row.
      blockchainWriter
        .storeBackfilledBlockBody(BlockHash(below.hash), 2, BlockBody(below.txs, Nil))
        .and(blockchainWriter.storeBackfilledBlockBody(BlockHash(inside.hash), 25, BlockBody(inside.txs, Nil)))
        .commit()
      hasBody(below) shouldBe true
      hasBody(inside) shouldBe true
      ownedRows(below) shouldBe 0
      ownedRows(inside) shouldBe 1
      appState.setTxIndexWindow(0)
      blockchainWriter
        .storeBackfilledBlockBody(BlockHash(below.hash), 2, BlockBody(below.txs, Nil))
        .commit()
      ownedRows(below) shouldBe 1 // with no window every body is stored with its rows, as today

    it should s"report the window in eth_capabilities: tx and receipts, as go-ethereum does $tag" taggedAs (
      UnitTest,
      RPCTest
    ) in new Node(chain, pathLive):
      val service = new EthBlocksService(blockchain, blockchainReader, mining, blockQueue)
      def caps: EthBlocksService.CapabilitiesResponse =
        service.capabilities(EthBlocksService.CapabilitiesRequest()).unsafeRunSync().toOption.get
      // no window: the answer of today
      appState.setTxIndexWindow(0)
      caps.tx shouldBe EthBlocksService.CapabilitiesResource(false, BigInt(0), None)
      caps.receipts shouldBe EthBlocksService.CapabilitiesResource(false, BigInt(0), None)
      // the last 10 of 30: block 21 on, a sliding window; receipts are reached through the index, so bounded by it
      appState.setTxIndexWindow(10)
      caps.tx shouldBe EthBlocksService.CapabilitiesResource(false, BigInt(Last + 1 - 10), Some(BigInt(10)))
      caps.receipts shouldBe EthBlocksService.CapabilitiesResource(false, BigInt(Last + 1 - 10), None)
      caps.logs.oldestBlock shouldBe BigInt(0)
      caps.blocks.oldestBlock shouldBe BigInt(0)
      // a window wider than the chain: from the earliest held block
      appState.setTxIndexWindow(1000)
      caps.tx.oldestBlock shouldBe BigInt(0)
      caps.tx.deleteStrategy shouldBe Some(BigInt(1000))

    behavior of s"the un-indexer killed at every step $tag"

    it should "resume to the end an uninterrupted run reaches" taggedAs UnitTest in {
      val counting = new Counting
      val baselineNode = new Node(chain, pathLive)
      baselineNode.runToIdle(baselineNode.window(counting))
      val baseline = baselineNode.everything
      counting.seen(HistoryKillPoints.Point.InsideIndexBatch) should be > 1
      for
        point <- Seq(HistoryKillPoints.Point.InsideIndexBatch, HistoryKillPoints.Point.AfterIndexBatch)
        occurrence <- 1 to counting.seen(point)
      do
        val node = new Node(chain, pathLive)
        val killAt = new HistoryKillPoints:
          var seen = 0
          def at(p: HistoryKillPoints.Point): Unit =
            if p == point then
              seen += 1
              if seen == occurrence then throw new RuntimeException("killed")
        an[RuntimeException] should be thrownBy node.runToIdle(node.window(killAt))
        // a batch is all or nothing with its tail: a row is gone exactly when the tail is past its block
        val tail = node.appState.getHistoryTxIndexTail().getOrElse(BigInt(1))
        node.blocks.drop(1).foreach { b =>
          withClue(s"$point #$occurrence, block ${b.number}: ") {
            node.ownedRows(b) shouldBe (if b.number < tail then 0 else 2)
          }
        }
        node.runToIdle(node.window()) // the restart: from the tail
        node.sameRows(baseline, node.everything)
    }
