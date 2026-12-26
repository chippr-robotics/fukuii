package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import scala.collection.mutable
import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.blockchain.sync.PowEscalationFeed
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.RepairOutcome
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.StateMove
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.mpt.HexPrefix
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingStorageNodeException
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.*

/** A node missing from the state on disk, met while a heavier side branch is executed beside the head (B-1184): it is
  * fetched by its position, written there once, and the branch is adopted; and where no peer serves it, the escalation
  * is told, as before.
  *
  * Real execution, consensus, position store and importer on the unified layout; only the fetcher is a probe. Every
  * block calls a contract that reads a storage slot no block writes, so the row that holds the slot is in no forward
  * layer and in no changeset record, and every block reads it.
  */
class SideBranchHoleSpec extends AnyFlatSpec with Matchers:
  import SideBranchHoleSpec.*

  "A heavier side branch that meets a hole on disk" should "ask for the node by its position, move nothing, and be adopted once it is written" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val hole: Hole = node.loseTheReadSlot()
    val answer: BlockImportResult = node.evaluate(side)
    asksFor(answer, hole)
    answer match
      case beside: MissingNodeBesideTheHead => beside.branch.toList shouldBe side
      case other                            => fail(s"not told as met beside the head: $other")
    node.bestHash shouldBe chain.last.hash
    node.pathState.anchor shouldBe Some(refOf(chain.last.header))
    side.foreach(block => node.blockQueue.isQueued(block.hash) shouldBe true)
    // no fault of this node yet: the escalation has not begun
    node.feed.refusedWeight shouldBe None

    node.repair(hole) shouldBe RepairOutcome.Written
    node.repair(hole) shouldBe RepairOutcome.AlreadyValid
    node.evaluate(side) shouldBe a[ChainReorganised]
    node.holds(oracle, side.last)
    node.feed.refusedWeight shouldBe None

  // The blocks the branch stands on were executed before the hole was there, and are not executed again: the block that
  // meets it reads through their forward layers
  it should "do so where the hole is met through the forward layers of side blocks kept from before" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val stands: List[Block] = side.take(2)
    node.evaluate(stands :+ oracle.invalidChild(stands.last)) shouldBe a[BlockImportFailed]
    node.bestHash shouldBe chain.last.hash
    stands.foreach(block => node.keepsALayerOf(block) shouldBe true)

    val hole: Hole = node.loseTheReadSlot()
    val tip: List[Block] = side.drop(2)
    asksFor(node.evaluate(tip), hole)
    stands.foreach(block => node.keepsALayerOf(block) shouldBe true)
    node.bestHash shouldBe chain.last.hash
    node.repair(hole) shouldBe RepairOutcome.Written
    node.evaluate(tip) shouldBe a[ChainReorganised]
    node.holds(oracle, side.last)

  // A restart loses the executed blocks kept in memory: those the branch stands on are executed again, and a hole met
  // there is this disk's. Taken for a block that fails now and did not before, it dropped the branch until a restart.
  it should "do so where the hole is met by the side blocks it stands on, executed again after a restart" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val stands: List[Block] = side.take(2)
    val invalid: Block = oracle.invalidChild(stands.last)
    node.evaluate(stands :+ invalid) shouldBe a[BlockImportFailed]
    node.bestHash shouldBe chain.last.hash

    val restarted = new Node(node.source)
    val hole: Hole = restarted.loseTheReadSlot()
    val tip: List[Block] = side.drop(2)
    asksFor(restarted.evaluate(tip), hole)
    restarted.bestHash shouldBe chain.last.hash
    restarted.repair(hole) shouldBe RepairOutcome.Written
    restarted.evaluate(tip) shouldBe a[ChainReorganised]
    restarted.holds(oracle, side.last)

  "A block on the head that meets a hole on disk" should "ask for the node as before, and not as a branch does" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val hole: Hole = node.loseTheReadSlot()
    val next: List[Block] = oracle.extend(chain.last, 1)
    val answer: BlockImportResult = node.evaluate(next)
    asksFor(answer, hole)
    answer should not be a[MissingNodeBesideTheHead]
    node.repair(hole) shouldBe RepairOutcome.Written
    node.evaluate(next) shouldBe a[BlockImportedToTop]
    node.holds(oracle, next.last)

  "The importer" should "fetch the hole under a fetched side branch, write it at its position and adopt the branch" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(side)))
      servedAndAdopted(hole)
    }

  // Blocks of a branch that all came by announcement are in no batch the fetcher picks, so no later fetch of headers
  // would meet the hole again
  it should "do so for a side branch that came by announcement, from its first block" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      // the first two do not outweigh the head and wait in the queue; the last makes the branch the heavier
      side.init.foreach { block =>
        importer ! BlockImporter.ImportNewBlock(block, PeerId("peer"))
        node.fetcher.awaitCond(node.blockQueue.isQueued(block.hash), 10.seconds)
        // the import has ended when the importer asks for the next blocks
        node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.PickBlocks => m }
      }
      importer ! BlockImporter.ImportNewBlock(side.last, PeerId("peer"))
      servedAndAdopted(hole)
    }

  it should "tell the escalation of a hole under a side branch as soon as a fetch has ended with nothing, and write nothing" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(side)))
      val asked = node.asked()
      node.feed.refusedWeight shouldBe None
      // no peer serves it
      asked.replyTo ! BlockFetcher.FetchedStateNode(Nil)
      val back = node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.InvalidateBlocksFrom => m }
      back.fromBlock shouldBe side.head.number.value
      back.toBlacklist shouldBe None
      node.fetcher.awaitCond(node.feed.refusedWeight.isDefined, 10.seconds)
      // counted from here by how far the branch grows, as any fault of this node: it is not given up at once
      node.escalated shouldBe empty
      node.rows.read(hole.position) shouldBe None
      node.bestHash shouldBe chain.last.hash
    }

  /** A node on a chain of six blocks, and a branch off its third that outweighs it by its last block alone. */
  private trait Case:
    val oracle = new Oracle
    val chain: List[Block] = oracle.extend(oracle.genesis, 6)
    val side: List[Block] = oracle.side(chain(2), Seq(1000, 1000, 5000))
    val node = new Node(EphemDataSource())
    node.evaluate(chain) shouldBe a[BlockImportedToTop]

    def asksFor(answer: BlockImportResult, hole: Hole): Unit = answer match
      case BlockImportFailedDueToMissingNode(missing: MissingStorageNodeException, imported) =>
        missing.hash shouldBe hole.hash
        missing.accountAddress shouldBe Reader.bytes
        missing.location shouldBe Some(hole.position.hp)
        imported shouldBe Nil
      case other => fail(s"the node is not asked for: $other")

    def servedAndAdopted(hole: Hole): Unit =
      val asked = node.asked()
      asked.hash shouldBe hole.hash
      asked.paths shouldBe Some(Seq(Seq(hole.position.owner.get, hole.position.hp)))
      // the state of the block the branch leaves the chain at, which every state above it holds the node of
      asked.stateRoot shouldBe Some(chain(2).header.stateRoot.value)
      node.bestHash shouldBe chain.last.hash
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
      node.pathState.clock.awaitRest()
      node.rows.read(hole.position).map(ByteString(_)) shouldBe Some(hole.node)
      node.holds(oracle, side.last)
      node.feed.refusedWeight shouldBe None
      node.escalated shouldBe empty
      // one fetch was enough
      node.fetcher.receiveWhile(500.millis, 100.millis) { case m => m }.collect { case m: BlockFetcher.FetchStateNode =>
        m
      } shouldBe Nil

object SideBranchHoleSpec:

  val SenderKeyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(BigInt(1, Hex.decode("f3202185c84325302d43887e90a2e23e7bc058d0450bb58ef2f7585765d7d48b")))
  val SenderAddress: Address = Address(SenderKeyPair)

  /** `PUSH1 2; SLOAD; POP; STOP`: reads slot 2 and writes nothing. */
  val Reader: Address = Address(0x5104d)
  val ReaderCode: ByteString = ByteString(Hex.decode("6002545000"))
  val ReadSlot: UInt256 = UInt256(2)
  val OtherSlot: UInt256 = UInt256(1)

  private val Genesis: GenesisData = GenesisData(
    nonce = ByteString(new Array[Byte](8)),
    mixHash = None,
    difficulty = "0x3e8",
    extraData = ByteString.empty,
    gasLimit = "0xf4240",
    coinbase = ByteString(new Array[Byte](20)),
    timestamp = "0xf4240",
    alloc = Map(
      Hex.toHexString(SenderAddress.bytes.toArray) ->
        GenesisAccount(None, UInt256(BigInt(10).pow(20)), None, None, None),
      // two slots, so that the storage trie's root is a branch and each slot a leaf of its own row
      Hex.toHexString(Reader.bytes.toArray) -> GenesisAccount(
        None,
        UInt256.Zero,
        Some(ReaderCode),
        None,
        Some(Map(OtherSlot -> UInt256(0x11), ReadSlot -> UInt256(0x22)))
      )
    )
  )

  def refOf(header: BlockHeader): BlockRef = BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  /** A row taken off the disk, and the node it held. */
  final case class Hole(position: PositionKey, node: ByteString):
    val hash: ByteString = ByteString(kec256(node.toArray))

  abstract class Host(source: EphemDataSource) extends EphemBlockchainTestSetup:
    override protected def seedDatabase(dataSource: EphemDataSource): Unit = dataSource.storage = source.storage

    val genesis: Block =
      GenesisDataLoader
        .over(blockchainReader, blockchainWriter, storagesInstance.storages)
        .loadGenesisData(Genesis)
        .get
      blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, 0).get

  /** Seals blocks by executing them apart from any node's import. */
  final class Oracle extends Host(EphemDataSource()):
    scratchTheHeldState()

    def extend(parent: Block, count: Int): List[Block] =
      (1 to count).foldLeft(List.empty[Block])((made, _) =>
        made :+ seal(made.lastOption.getOrElse(parent), 1000, 0, Address(0x6d696e))
      )

    def side(parent: Block, difficulties: Seq[Int]): List[Block] =
      difficulties.foldLeft(List.empty[Block])((made, difficulty) =>
        made :+ seal(made.lastOption.getOrElse(parent), difficulty, 1, Address(0x6f746872))
      )

    /** A child of `parent` whose header commits to a state root no execution gives. */
    def invalidChild(parent: Block): Block =
      val valid = seal(parent, 5000, 2, Address(0x6f746872))
      valid.copy(header = valid.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))

    private def seal(parent: Block, difficulty: Int, tag: Byte, miner: Address): Block =
      val call = SignedTransaction.sign(
        LegacyTransaction(
          nonce = parent.number.value,
          gasPrice = GasPrice(1),
          gasLimit = GasAmount(100000),
          receivingAddress = Reader,
          value = 0,
          payload = ByteString.empty
        ),
        SenderKeyPair,
        None
      )
      val template = parent.header.copy(
        parentHash = parent.hash,
        number = parent.number + 1,
        difficulty = Difficulty(difficulty),
        unixTimestamp = Timestamp(parent.header.unixTimestamp.toLong + 15),
        extraData = ByteString(tag),
        beneficiary = miner.bytes,
        gasLimit = GasAmount(1000000),
        gasUsed = GasAmount.Zero
      )
      val block = Block(template, BlockBody(Seq(call), Nil))
      sealer.executeBlockNoValidation(block) match
        case Right((_, gasUsed, stateRoot)) =>
          val made = block.copy(header = template.copy(stateRoot = TrieRoot(stateRoot), gasUsed = GasAmount(gasUsed)))
          blockchainWriter.storeBlockByHashOnly(made).commit()
          made
        case Left(error) => throw new IllegalStateException(s"block ${template.number} could not be sealed: $error")

  /** The node under test, over what `from` holds: a fresh datadir, or another node's, as after a restart. */
  final class Node(from: EphemDataSource) extends Host(from) with TestSyncConfig:

    val escalated: mutable.ArrayBuffer[EscalationKind] = mutable.ArrayBuffer.empty
    lazy val feed: PowEscalationFeed = new PowEscalationFeed(
      new EscalationWatch(new EscalationTrigger(64), () => 0L, escalated += _, (_, _) => ()),
      blockchainReader.getChainWeightByHash,
      () => blockchainReader.getBestBlockHeader.flatMap(head => blockchainReader.getChainWeightByHash(head.hash))
    )
    override lazy val powEscalationFeed: Option[PowEscalationFeed] = Some(feed)

    def source: EphemDataSource = storagesInstance.dataSource
    def pathState: PathStateStorage = storagesInstance.storages.pathStateStorage.get
    lazy val rows: PathNodeStorage = new PathNodeStorage(source)

    def keepsALayerOf(block: Block): Boolean = pathState.holdsLayer(refOf(block.header))

    def bestHash: BlockHash = blockchainReader.getBestBlockHeader.get.hash

    def evaluate(blocks: List[Block]): BlockImportResult =
      consensusAdapter
        .evaluateBranch(NonEmptyList.fromListUnsafe(blocks))(using IORuntime.global, blockchainConfig)
        .unsafeRunSync()(using IORuntime.global)

    /** The leaf of the slot every block reads goes from the disk, and from the cache of the rows with it. */
    def loseTheReadSlot(): Hole =
      val owner = ByteString(kec256(Reader.bytes.toArray))
      val read = HexPrefix.bytesToNibbles(kec256(ReadSlot.bytes.toArray))
      val (key, node) = PathStateTestKit
        .allRows(rows)
        ._2
        .filter { (key, _) =>
          val path = HexPrefix.decode(key.drop(owner.length).toArray)._1
          key.startsWith(owner) && path.nonEmpty && read.startsWith(path)
        }
        .maxBy(_._1.length)
      val position = PositionKey(Some(owner), key.drop(owner.length))
      pathState.clock.inFlight(StateMove(pathState.anchor.get, Map(position -> Some(node))))(
        source.update(rows.rowUpdates(Seq(position -> None)))
      )
      require(rows.read(position).isEmpty, "the row is still there")
      Hole(position, node)

    def repair(hole: Hole): RepairOutcome = pathState.repairNodeAt(hole.position, hole.hash, hole.node.toArray)

    /** The head is `block`, and the disk is its state, row for row, as the oracle executed it. */
    def holds(oracle: Oracle, block: Block): Unit =
      require(bestHash == block.hash, s"the head is not block ${block.number}")
      require(pathState.anchor.contains(refOf(block.header)), "the anchor is not the head")
      val states = RawTrieWalk.statePositions(
        block.header.stateRoot.value.toArray,
        hash => oracle.scratchNodes.get(ByteString(hash)).getOrElse(throw new IllegalStateException("no such node"))
      )
      val expected = (
        states.getOrElse(None, Map.empty),
        states.collect { case (Some(owner), trie) => trie.map((path, node) => (owner ++ path) -> node) }.flatten.toMap
      )
      require(PathStateTestKit.allRows(rows) == expected, s"the disk is not the state of block ${block.number}")

    private lazy val testKit: ActorTestKit = ActorTestKit()
    private given ActorSystem = testKit.system.classicSystem
    lazy val fetcher: TestProbe = TestProbe()

    def asked(): BlockFetcher.FetchStateNode =
      fetcher.fishForSpecificMessage(15.seconds) { case m: BlockFetcher.FetchStateNode => m }

    /** `test` with this node's importer running, on proof of work. */
    def running(test: TypedActorRef[BlockImporter.Command] => Any): Unit =
      try
        val importer = testKit.spawn(
          BlockImporter(
            fetcher.ref.toTyped[BlockFetcher.FetchCommand],
            consensusAdapter,
            blockchainReader,
            blockchainWriter,
            storagesInstance.storages.stateStorage,
            storagesInstance.storages.evmCodeStorage,
            new BranchResolution(blockchainReader),
            syncConfig,
            TestProbe().ref.toTyped[com.chipprbots.ethereum.ommers.OmmersPool.Command],
            TestProbe().ref.toTyped,
            TestProbe().ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
            testKit.spawn(
              org.apache.pekko.actor.typed.pubsub.Topic[com.chipprbots.ethereum.jsonrpc.NewBlockImported](
                "side-branch-hole-block-topic"
              )
            ),
            TestProbe().ref.toTyped,
            TestProbe().ref.toTyped,
            TestProbe().ref.toTyped,
            blockchain,
            CacheBasedBlacklist.empty(100),
            this,
            exhausts = new BlockImporter.ExhaustCount,
            importLock = ImportLock()
          )
        )
        fetcher.expectMsgClass(10.seconds, classOf[BlockFetcher.Start])
        test(importer): Unit
      finally testKit.shutdownTestKit()
