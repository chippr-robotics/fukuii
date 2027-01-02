package com.chipprbots.ethereum.ledger

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.ReexecutionDiverged
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.db.storage.pathstate.UnavailableCause
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockAccessList
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** What is kept of the blocks under execution (B-1341), and that it changes nothing of their import: 60 of Mordor's
  * blocks, all of them empty, with it on and with it off.
  */
class BlocksAtWorkSpec extends AnyFlatSpec with Matchers:

  private def hash(mark: Int): ByteString = ByteString(Array.fill[Byte](32)(mark.toByte))

  "The blocks at work" should "be those executed now, each only the first time" taggedAs UnitTest in {
    val work = new BlocksAtWork.Kept
    work.first shouldBe empty
    work.during(hash(1))(work.first.size) shouldBe 1
    work.first shouldBe empty
    withClue("again: ")(work.during(hash(1))(work.first) shouldBe empty)
    withClue("a second caller, while the first executes it: ") {
      work.during(hash(2))(work.during(hash(2))(work.first.size)) shouldBe 1
    }
  }

  it should "be forgotten when an execution throws, and not hold what it threw back" taggedAs UnitTest in {
    val work = new BlocksAtWork.Kept
    val thrown = intercept[IllegalStateException](work.during(hash(1))(throw new IllegalStateException("the block")))
    thrown.getMessage shouldBe "the block"
    work.first shouldBe empty
  }

  it should "let a block be the first again that another writer's race ended, and no other" taggedAs UnitTest in {
    val at = BlockRef(hash(9), 9, hash(8))
    def tried(fault: RuntimeException): Int =
      val work = new BlocksAtWork.Kept
      intercept[RuntimeException](work.during(hash(1))(throw fault)) shouldBe fault
      work.first shouldBe empty
      work.during(hash(1))(work.first.size)
    Seq(
      new StateBusy("another", "an adoption"),
      new StaleStateViewException(at, 1, 3, "it moved"),
      // the head moved under the batch: the commit finds another block's state
      new StateUnavailable("the disk holds another block")
    ).foreach(race => withClue(s"$race: ")(tried(race) shouldBe 1))
    Seq(
      new ReexecutionDiverged("block 9"),
      new StateUnavailable("the root", cause = Some(UnavailableCause.RootDamaged)),
      new IllegalStateException("anything else")
    ).foreach(kept => withClue(s"$kept: ")(tried(kept) shouldBe 0))
  }

  it should "be more than one where two threads execute" taggedAs UnitTest in {
    val work = new BlocksAtWork.Kept
    val (begun, end) = (new CountDownLatch(1), new CountDownLatch(1))
    val other = new Thread(() =>
      work.during(hash(1)) {
        begun.countDown()
        end.await(60, TimeUnit.SECONDS): Unit
      }
    )
    other.start()
    begun.await(60, TimeUnit.SECONDS) shouldBe true
    work.during(hash(2))(work.first.size) shouldBe 2
    val left = work.first
    left should have size 1
    end.countDown()
    other.join(60000)
    work.first shouldBe empty
  }

  it should "remember a bounded number of blocks" taggedAs UnitTest in {
    val work = new BlocksAtWork.Kept
    def blockOf(i: Int): ByteString = ByteString(BigInt(i).toByteArray)
    (0 to BlocksAtWork.Remembered).foreach(i => work.during(blockOf(i))(()))
    withClue("the newest is known: ")(work.during(blockOf(BlocksAtWork.Remembered))(work.first) shouldBe empty)
    withClue("the oldest is not: ")(work.during(blockOf(0))(work.first.size) shouldBe 1)
  }

  /** A store that records every batch written to it, in order, keys and values. */
  final private class Recording extends EphemDataSource(Map.empty):
    var writes: Vector[Seq[(String, Seq[ByteString])]] = Vector.empty
    private def bytes(of: IterableOnce[Byte]): ByteString = ByteString(of.iterator.toArray)
    override def update(updates: Seq[DataUpdate]): Unit =
      writes :+= updates.map {
        case DataSourceUpdate(namespace, toRemove, toUpsert) =>
          namespace.map(_.toChar).mkString ->
            (toRemove.map(bytes(_)) ++ toUpsert.flatMap((k, v) => Seq(bytes(k), bytes(v))))
        case DataSourceUpdateOptimized(namespace, toRemove, toUpsert) =>
          namespace.map(_.toChar).mkString ->
            (toRemove.map(bytes(_)) ++ toUpsert.flatMap((k, v) => Seq(bytes(k), bytes(v))))
      }
      super.update(updates)

  /** What came of an import: the results, the head, the writes, and how many blocks were at work at each execution. */
  final private case class Imported(
      results: List[String],
      apart: String,
      head: Option[BlockHash],
      writes: Vector[Seq[(String, Seq[ByteString])]],
      atWork: Vector[Int]
  )

  final private class Mordor(work: BlocksAtWork) extends EphemBlockchainTestSetup:
    val source = new Recording
    implicit override lazy val blockchainConfig: BlockchainConfig = PowHeaderFixtures.mordorConfig
    override lazy val validators: Validators = ValidatorsExecutor(Protocol.PoW)
    override lazy val vm: VMImpl = new VMImpl
    private trait Shared extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new Shared with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = true
    // how many blocks were at work as each one was executed
    var atWork: Vector[Int] = Vector.empty
    lazy val execution: BlockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      new BlockValidation(mining, blockchainReader, blockQueue),
      work
    ):
      override def executeAndValidateStaged(block: Block, alreadyValidated: Boolean, staged: StagedBlockState)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
        atWork :+= work.first.size
        super.executeAndValidateStaged(block, alreadyValidated, staged)
    def weightUnder(block: Block): ChainWeight =
      blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)

  // the blocks that are their header alone: no transaction, no ommer
  private val blocks: List[Block] = PowHeaderFixtures.fromGenesis.tail
    .takeWhile(h => h.transactionsRoot.value == BlockHeader.EmptyMpt && h.ommersHash.value == BlockHeader.EmptyOmmers)
    .map(Block(_, BlockBody(Nil, Nil)))
    .take(60)
    .toList

  "Mordor's import" should "give the same results and the same writes, in the same order, with and without them" taggedAs
    (UnitTest, ConsensusTest) in {
      def imported(work: BlocksAtWork): Imported =
        val node = new Mordor(work)
        given BlockchainConfig = node.blockchainConfig
        node.loadGenesisWith(_.loadGenesisData())
        val (batch, error) = node.execution.executeAndValidateBlocks(
          blocks.take(30),
          node.weightUnder(blocks.head),
          adoptEachBlock = true
        )
        error shouldBe None
        // the other entry to the same commit: a recovery's and the offline import's
        val (next, last) = blocks.drop(30).splitAt(29)
        val one = next.map(block =>
          node.execution.executeAndAdoptBlockIf(block, node.weightUnder(block), () => None).toOption.get
        )
        // and a payload's: its state is kept apart
        val apart = node.execution.executeAndValidateBlockFull(last.head).toOption.get
        val head = node.blockchainReader.getBestBlockHeader.map(_.hash)
        Imported((batch ++ one).map(_.toString), apart.toString, head, node.source.writes, node.atWork)
      val without = imported(BlocksAtWork.NotAsked)
      val beside = imported(new BlocksAtWork.Kept)
      beside.results shouldBe without.results
      beside.apart shouldBe without.apart
      beside.head shouldBe without.head
      beside.head shouldBe Some(blocks(58).header.hash)
      without.writes.size should be >= 60
      withClue("the writes: ")((beside.writes == without.writes) shouldBe true)
      withClue("asked at every block, by each entry: ") {
        without.atWork shouldBe Vector.fill(60)(0)
        beside.atWork shouldBe Vector.fill(60)(1)
      }
    }
