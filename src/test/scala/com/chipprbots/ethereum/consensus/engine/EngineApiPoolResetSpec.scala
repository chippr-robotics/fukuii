package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.HeadReset
import com.chipprbots.ethereum.transactions.TxPoolHead
import com.chipprbots.ethereum.transactions.TxPoolReset

/** B-253: a forkchoiceUpdated that moves the head resets the pool from the head it was last told of, as go-ethereum's
  * `LegacyPool.reset` does on the chain head event: every block moved onto leaves the pool, and the txs of the blocks
  * moved off that the new chain does not include come back. Before, only the head block's txs left the pool and none
  * came back. On the hash store: the pool is told after the head is set, by code both layouts share, and
  * [[com.chipprbots.ethereum.transactions.TxPoolResetSpec]] walks the chains as the unified layout's moves leave them.
  */
// scalastyle:off magic.number
class EngineApiPoolResetSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private trait Setup extends EphemBlockchainTestSetup:
    val pool: TestProbe[Command] = createTestProbe[PendingTransactionsManager.Command]()
    lazy val forkChoiceManager = new ForkChoiceManager(blockchainReader, blockchainWriter)
    // a reset that throws, when set: the fork choice is answered all the same
    @volatile var resetFails = false
    // the node's one record of the head the pool was last reset to, which regular sync's importer writes too (B-515)
    val txPoolHead: TxPoolHead = new TxPoolHead
    lazy val engineApi: EngineApiService = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      mkBlockExecution(validators), // never executes here: every block is stored with its receipts
      forkChoiceManager,
      Some(pool.ref),
      txPoolHead = txPoolHead,
      stateHeldInPlace = stateHeldAt
    )(using blockchainConfig, testKit.scheduler):
      override protected def poolReset(from: Option[BlockHeader], to: BlockHeader): TxPoolReset.Reset =
        if resetFails then throw new RuntimeException("a body read failed") else super.poolReset(from, to)

    val genesis: Block = BlockHelpers.genesis
    holdState(genesis)

    // the old chain, three blocks; the new chain, two, whose first includes a tx of the old chain's second
    val old: List[Block] = BlockHelpers.generateChain(3, genesis)
    val shared: SignedTransaction = old(1).body.transactionList.head
    val newChain: List[Block] =
      val first = BlockHelpers.generateBlock(genesis)
      val withShared = BlockHelpers.withTransactions(first, shared :: first.body.transactionList.toList)
      withShared :: BlockHelpers.generateChain(1, withShared)
    // executed blocks, their states kept beside the disk's: the fork choice makes them canonical
    (old ++ newChain).foreach { block =>
      commitExecuted(block, ChainWeight.zero, apart = true)
    }

    def headTo(block: Block): Unit =
      val answer = engineApi
        .forkchoiceUpdated(
          ForkChoiceState(block.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
          None
        )
        .unsafeRunSync()
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      blockchainReader.getBestBlockNumber shouldBe block.number.value

    def removed(blocks: Block*): Unit = told(blocks, Nil)
    def told(onto: Seq[Block], back: Seq[SignedTransaction]): Unit =
      pool.expectMessage(HeadReset(onto.map(_.body.transactionList), back))

  "forkchoiceUpdated" should "drop the txs of every block the head moves up onto, not only the head's" taggedAs UnitTest in new Setup:
    headTo(old.head)
    removed(old.head)
    headTo(old.last)
    removed(old(1), old(2))
    pool.expectNoMessage(200.millis)

  it should "take back the txs of the blocks a reorganisation moves off that the new chain does not include" taggedAs UnitTest in new Setup:
    headTo(old.last)
    removed(old.last)
    headTo(newChain.last)
    told(newChain, old.flatMap(_.body.transactionList).filterNot(_ == shared))
    pool.expectNoMessage(200.millis)

  // B-1281: the pool decides, by the sidecar it kept, whether the transaction returns
  it should "tell the pool back a blob tx of a block a reorganisation moves off" taggedAs UnitTest in new Setup:
    val blob: SignedTransaction = SignedTransaction.sign(
      com.chipprbots.ethereum.domain.BlobTransaction(
        chainId = 0x3d,
        nonce = 0,
        maxPriorityFeePerGas = 1,
        maxFeePerGas = 1,
        gasLimit = com.chipprbots.ethereum.domain.GasAmount(21000),
        receivingAddress = Some(com.chipprbots.ethereum.domain.Address(42)),
        value = 0,
        payload = org.apache.pekko.util.ByteString.empty,
        accessList = Nil,
        maxFeePerBlobGas = 1,
        blobVersionedHashes = List(
          com.chipprbots.ethereum.domain.BlobVersionedHash(org.apache.pekko.util.ByteString(Array.fill[Byte](32)(1)))
        )
      ),
      com.chipprbots.ethereum.crypto.generateKeyPair(new java.security.SecureRandom),
      Some(0x3d)
    )
    val withBlob: Block = BlockHelpers.withTransactions(BlockHelpers.generateBlock(genesis), List(blob))
    commitExecuted(withBlob, ChainWeight.zero, apart = true)
    headTo(withBlob)
    removed(withBlob)
    headTo(newChain.last)
    told(newChain, Seq(blob))
    pool.expectNoMessage(200.millis)

  it should "take nothing back when the heads are more than 64 blocks apart (go-ethereum's deep reorg)" taggedAs UnitTest in new Setup:
    val longer: List[Block] = BlockHelpers.generateChain(TxPoolReset.MaxReorgDepth + 4, newChain.last)
    headTo(old.last)
    removed(old.last)
    // the head is moved up the longer chain a few blocks at a time, as far as executed states are kept beside the
    // disk's; the pool is told of none of these moves
    (newChain ++ longer).init.grouped(16).foreach { blocks =>
      blocks.filter(longer.contains).foreach(commitExecuted(_, ChainWeight.zero, apart = true))
      forkChoiceManager.applyForkChoiceState(
        ForkChoiceState(blocks.last.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash)
      ) shouldBe Right(())
    }
    commitExecuted(longer.last, ChainWeight.zero, apart = true)
    headTo(longer.last)
    removed((newChain ++ longer).takeRight(TxPoolReset.MaxReorgDepth)*)
    pool.expectNoMessage(200.millis)

  it should "answer VALID, its head set, when the pool's reset fails; and reset from the head it was last reset to" taggedAs UnitTest in new Setup:
    headTo(old.head)
    removed(old.head)
    resetFails = true
    headTo(old(1))
    pool.expectNoMessage(200.millis)
    resetFails = false
    headTo(old.last)
    removed(old(1), old(2))
    pool.expectNoMessage(200.millis)

  // B-515 (beacon W1): regular sync's importer moved the head and reset the pool, then a fork choice moves it on. The
  // fork choice resets the pool from the head the importer left, not from the one it last set itself (here none)
  it should "reset from the head regular sync's importer last reset the pool to" taggedAs UnitTest in new Setup:
    // the importer's move onto old1..old3, as BlockImporter tells the pool of it
    txPoolHead.told(Some(old.last.header), pool.ref, TxPoolReset.ofBranches(old, Nil))
    removed(old*)
    headTo(newChain.last)
    told(newChain, old.flatMap(_.body.transactionList).filterNot(_ == shared))
    txPoolHead.current shouldBe Some(newChain.last.header)
    pool.expectNoMessage(200.millis)

  it should "tell the pool nothing for a fork choice that names the head it already has" taggedAs UnitTest in new Setup:
    headTo(old.last)
    removed(old.last)
    headTo(old.last)
    pool.expectNoMessage(200.millis)
