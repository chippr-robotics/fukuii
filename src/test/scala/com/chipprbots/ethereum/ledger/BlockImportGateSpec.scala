package com.chipprbots.ethereum.ledger

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.GenesisLayer
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The Engine API's `newPayload` (`executeAndValidateBlockFull`) and the regular-sync importer
  * (`executeAndValidateBlocks`) racing on the SAME block hash, against the real state storage: exactly one execution
  * and one commit, and both callers get the correct result.
  *
  * Deterministic: the first execution parks on a latch; the second caller is started only after the first is inside,
  * and the test waits (by thread state, never by sleeping) until it is either parked behind the first (the gate) or has
  * finished (no gate), before releasing the first.
  */
class BlockImportGateSpec extends AnyFlatSpec with Matchers:

  private def key(i: Int): ByteString = kec256(ByteString(s"k$i"))
  private def value(tag: String): ByteString = ByteString(s"$tag-padding-to-force-a-hashed-leaf-node-xxxxxxxx")

  private def write(root: ByteString, on: MptStorage, slot: Int, tag: String): ByteString =
    ByteString(
      MerklePatriciaTrie[ByteString, ByteString](root.toArray, on.forOwner(None)).put(key(slot), value(tag)).getRootHash
    )

  private def genesisState(on: MptStorage): ByteString =
    (0 until 20).foldLeft(ByteString(MerklePatriciaTrie.EmptyRootHash))((root, i) => write(root, on, i, s"g$i"))

  // the genesis and the one block every case executes, which replaces a slot: its root is worked out beside the node
  private val (genesis, theBlock) =
    val scratch = StateStorage.getReadOnlyStorage(EphemDataSource())
    val header = BlockHelpers.genesis.header.copy(stateRoot = TrieRoot(genesisState(scratch)))
    val first = BlockHelpers.genesis.copy(header = header)
    val child = BlockHelpers.generateBlock(first)
    val root = TrieRoot(write(header.stateRoot.value, scratch, 0, "b1"))
    (first, child.copy(header = child.header.copy(stateRoot = root)))

  class Setup extends EphemBlockchainTestSetup:
    val block: Block = theBlock
    val state: PathStateStorage = storagesInstance.storages.pathStateStorage.get
    val layer: GenesisLayer = state.genesisLayer()
    genesisState(layer.storage): Unit
    val records: DataSourceBatchUpdate =
      blockchainWriter.saveBatch(genesis, Nil, ChainWeight.zero.increase(genesis.header), saveAsBestBlock = true)
    state.commitGenesis(layer, BlockRef(genesis.hash.value, 0, genesis.header.stateRoot.value), Some(records))

    val executions = new AtomicInteger(0)

    /** The first execution parks on `release` after announcing itself on `firstInside`; others run straight through. */
    val firstInside = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    class GatedExecution
        extends BlockExecution(
          blockchain,
          blockchainReader,
          blockchainWriter,
          storagesInstance.storages.evmCodeStorage,
          null,
          null
        ):
      override protected[ledger] def executeAndValidateStaged(
          b: Block,
          alreadyValidated: Boolean,
          staged: StagedBlockState
      )(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
        val nth = executions.incrementAndGet()
        write(genesis.header.stateRoot.value, staged.storage, 0, "b1")
        if nth == 1 then
          firstInside.countDown()
          release.await(30, TimeUnit.SECONDS) shouldBe true
        Right((Nil, Seq(ByteString("requests")), None))

    val execution = new GatedExecution

    /** The block's state is kept beside the head's, once, and reads as the block left it. */
    def stateCommittedOnce(): Unit =
      state.overlayUsage.layers shouldBe 1
      state.holdsLayer(BlockRef(block.hash.value, 1, block.header.stateRoot.value)) shouldBe true
      val trie = MerklePatriciaTrie[ByteString, ByteString](
        block.header.stateRoot.value.toArray,
        blockchainReader.stateAt(block.header).forOwner(None)
      )
      (0 until 20).map(i => trie.get(key(i))) shouldBe
        (0 until 20).map(i => Some(value(if i == 0 then "b1" else s"g$i")))

  private def parkedOrFinished(t: Thread): Boolean =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while System.nanoTime() < deadline && t.getState != Thread.State.WAITING && t.getState != Thread.State.TERMINATED
    do Thread.`yield`()
    t.getState == Thread.State.WAITING || t.getState == Thread.State.TERMINATED

  private def race(
      first: Setup => Any,
      second: Setup => Any
  ): (Setup, Any, Any) =
    val s = new Setup
    @volatile var r1: Any = null
    @volatile var r2: Any = null
    val t1 = new Thread(() => r1 = first(s))
    val t2 = new Thread(() => r2 = second(s))
    t1.start()
    s.firstInside.await(20, TimeUnit.SECONDS) shouldBe true
    t2.start()
    parkedOrFinished(t2) shouldBe true
    s.release.countDown()
    t1.join(30000)
    t2.join(30000)
    t1.isAlive shouldBe false
    t2.isAlive shouldBe false
    (s, r1, r2)

  private def engine(s: Setup)(implicit c: BlockchainConfig) =
    s.execution.executeAndValidateBlockFull(s.block, alreadyValidated = true)
  private def importer(s: Setup)(implicit c: BlockchainConfig) =
    s.execution.executeAndValidateBlocks(List(s.block), ChainWeight.zero.increase(genesis.header))

  "Block execution" should "run and commit once when Engine newPayload and the importer race on the same hash (engine first)" taggedAs (
    UnitTest,
    DatabaseTest
  ) in new Setup:
    // (the outer Setup only supplies the implicit BlockchainConfig)
    given BlockchainConfig = blockchainConfig
    val (s, r1, r2) = race(engine(_), importer(_))
    s.executions.get() shouldBe 1
    s.stateCommittedOnce()
    val Right((receipts, requests, _)) = r1: @unchecked
    val (blocks, error) = r2.asInstanceOf[(List[BlockData], Option[BlockExecutionError])]
    error shouldBe None
    blocks.map(_.block.hash) shouldBe List(s.block.hash)
    // the importer got the engine's result (receipts and requests are not recomputed)
    blocks.head.receipts shouldBe receipts
    requests shouldBe Seq(ByteString("requests"))
    s.blockchainReader.getBlockByHash(s.block.hash) shouldBe defined

  it should "run and commit once when the importer is first and Engine newPayload arrives while it executes" taggedAs (
    UnitTest,
    DatabaseTest
  ) in new Setup:
    given BlockchainConfig = blockchainConfig
    val (s, r1, r2) = race(importer(_), engine(_))
    s.executions.get() shouldBe 1
    s.stateCommittedOnce()
    r1.asInstanceOf[(List[BlockData], Option[BlockExecutionError])]._2 shouldBe None
    // the engine caller still gets the requests the one execution derived
    val Right((_, requests, _)) = r2: @unchecked
    requests shouldBe Seq(ByteString("requests"))

  // B-1243: what the importer asks before it executes a block onto the head
  "A block held apart" should "be told as such once the payload's execution ends, and wait for it" taggedAs (
    UnitTest,
    DatabaseTest
  ) in new Setup:
    given BlockchainConfig = blockchainConfig
    val (s, _, r2) = race(engine(_), s => s.execution.isHeldApart(s.block))
    r2 shouldBe true
    s.executions.get() shouldBe 1
    s.stateCommittedOnce()
    s.blockchainWriter.dropForwardLayer(s.block.hash.value)
    s.execution.isHeldApart(s.block) shouldBe false

  "Block execution" should "execute again after the block's state was dropped (#1471): the gate reuses nothing stale" taggedAs (
    UnitTest,
    DatabaseTest
  ) in new Setup:
    given BlockchainConfig = blockchainConfig
    release.countDown()
    execution.executeAndValidateBlockFull(block, alreadyValidated = true).isRight shouldBe true
    executions.get() shouldBe 1
    // a second attempt while the block's state is still held reuses it
    execution.executeAndValidateBlockFull(block, alreadyValidated = true).isRight shouldBe true
    executions.get() shouldBe 1
    blockchainWriter.dropForwardLayer(block.hash.value)
    execution.executeAndValidateBlockFull(block, alreadyValidated = true).isRight shouldBe true
    executions.get() shouldBe 2
    stateCommittedOnce()
