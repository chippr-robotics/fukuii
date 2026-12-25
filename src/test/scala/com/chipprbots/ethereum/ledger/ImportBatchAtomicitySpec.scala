package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList

import scala.collection.mutable

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.Consensus.*
import com.chipprbots.ethereum.consensus.ConsensusImpl
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.DataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.components.Storages.DefaultStorages
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockExecutionError.MPTError
import com.chipprbots.ethereum.ledger.BlockExecutionError.ValidationAfterExecError
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The extends-best import path against the real state storage and the real `BlockExecution` / `ConsensusImpl`
  * plumbing; only the EVM is replaced by a deterministic writer that persists the trie once per "transaction", exactly
  * where `BlockPreparator` does.
  *
  * What it pins, byte for byte on the database contents:
  *   - a batch whose block k fails (missing node, or invalid after execution) adopts blocks 0..k-1, leaves NOTHING of
  *     block k, and the retry from k gives the database an import of each block once would give;
  *   - a kill at any write boundary is the same, because a block's state, its undo record, header, receipts, weight and
  *     best-block pointer are one atomic write;
  *   - a reorganisation leaves the state of the branch it moves to, also where the two branches write the same bytes,
  *     and also after a restart;
  *   - a block the database holds always has its state, and a block that failed holds nothing (what the Engine API's
  *     "already known" and "parent validated" shortcuts key on).
  */
class ImportBatchAtomicitySpec extends AnyFlatSpec with Matchers with MockFactory:

  private val history = 2
  private val keyCount = 40
  private val lastBlock = 12

  private def key(i: Int): ByteString = kec256(ByteString(s"k$i"))
  private def value(tag: String): ByteString = ByteString(s"$tag-padding-to-force-a-hashed-leaf-node-xxxxxxxx")

  sealed trait Failure

  /** MissingNodeException after `txs` transactions persisted. */
  final case class MissingAfter(txs: Int) extends Failure

  /** Invalid (state root / gas) after the whole block executed. */
  case object InvalidAfterExecution extends Failure

  /** A data source whose writes can be made to die: a kill at a write boundary. */
  class KillableDataSource extends EphemDataSource(Map.empty):
    /** `Some(n)`: n more updates succeed, then every update throws. */
    var updatesUntilKill: Option[Int] = None
    var updates = 0
    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      updatesUntilKill match
        case Some(0) => throw new RuntimeException("simulated kill")
        case Some(n) =>
          updatesUntilKill = Some(n - 1); updates += 1; super.update(dataSourceUpdates)
        case None => updates += 1; super.update(dataSourceUpdates)

  trait KillableDataSourceComponent extends DataSourceComponent:
    val dataSource: KillableDataSource = new KillableDataSource

  /** What each block writes, per transaction, and the state root it leaves, worked out over a trie store of the spec's
    * own: a block names its state root before it is imported.
    */
  private val scratch: MptStorage = StateStorage.getReadOnlyStorage(EphemDataSource())
  private val plans: mutable.Map[ByteString, Seq[(Int, String)]] = mutable.Map.empty

  private def write(root: ByteString, on: MptStorage, slot: Int, tag: String): ByteString =
    ByteString(
      MerklePatriciaTrie[ByteString, ByteString](root.toArray, on.forOwner(None)).put(key(slot), value(tag)).getRootHash
    )

  private def genesisState(on: MptStorage): ByteString =
    (0 until keyCount).foldLeft(ByteString(MerklePatriciaTrie.EmptyRootHash))((root, i) => write(root, on, i, s"g$i"))

  private val genesis: Block =
    val header = BlockHelpers.genesis.header
    BlockHelpers.genesis.copy(header = header.copy(stateRoot = TrieRoot(genesisState(scratch))))

  /** A child of `parent` that writes `plan`. */
  private def child(parent: Block, plan: Seq[(Int, String)], difficulty: Option[BigInt] = None): Block =
    val root = plan.foldLeft(parent.header.stateRoot.value) { case (r, (slot, tag)) => write(r, scratch, slot, tag) }
    val made = BlockHelpers.generateBlock(parent)
    val header = made.header.copy(
      stateRoot = TrieRoot(root),
      difficulty = difficulty.fold(parent.header.difficulty)(Difficulty(_))
    )
    val block = made.copy(header = header)
    plans(block.hash.value) = plan
    block

  private def defaultPlan(n: Int): Seq[(Int, String)] =
    val parity = n % 2
    Seq(0 -> s"p$parity", (1 + n % 5) -> s"n$n", 0 -> s"p${1 - parity}")

  class Setup extends EphemBlockchainTestSetup:
    val ds: KillableDataSource = new KillableDataSource
    var pendingFailure: Option[(ByteString, Failure)] = None

    /** A process over the database: its state storage, and what that keeps in memory, are its own. */
    class Node:
      trait OverTheDatabase extends DataSourceComponent:
        val dataSource: KillableDataSource = ds
      val bs: (OverTheDatabase & (LocalPruningConfigBuilder & DefaultStorages))#Storages =
        (new OverTheDatabase with LocalPruningConfigBuilder with Storages.DefaultStorages).storages
      val state: PathStateStorage = bs.pathStateStorage.get
      val reader: BlockchainReader = BlockchainReader(bs)
      val writer: BlockchainWriter = BlockchainWriter(bs)
      val chain: BlockchainImpl = BlockchainImpl(bs, reader)

      class SimExecution extends BlockExecution(chain, reader, writer, bs.evmCodeStorage, null, null):
        override protected[ledger] def executeAndValidateStaged(
            block: Block,
            alreadyValidated: Boolean,
            staged: StagedBlockState
        )(implicit
            blockchainConfig: BlockchainConfig
        ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
          val plan = plans(block.hash.value)
          var root = reader.getBlockHeaderByHash(block.header.parentHash).get.stateRoot.value
          val failure = pendingFailure.collect { case (h, f) if h == block.hash.value => f }
          var result: Option[Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])]] =
            None
          plan.zipWithIndex.foreach { case ((slot, tag), i) =>
            if result.isEmpty then
              // one transaction: persist the trie, straight into the (staged) storage
              root = write(root, staged.storage, slot, tag)
              failure.foreach {
                case MissingAfter(txs) if txs == i + 1 =>
                  pendingFailure = None
                  result = Some(Left(MPTError(new MissingNodeException(block.hash.value))))
                case _ => ()
              }
          }
          result.getOrElse {
            if failure.contains(InvalidAfterExecution) then
              pendingFailure = None
              Left(ValidationAfterExecError("state root mismatch"))
            else Right((Nil, Nil, None))
          }

      val execution = new SimExecution
      val consensus = new ConsensusImpl(reader, writer, execution, reorgState = chain)

      def importBatch(blocks: List[Block]): ConsensusResult =
        consensus.evaluateBranch(NonEmptyList.fromListUnsafe(blocks)).unsafeRunSync()

      def importEach(blocks: List[Block]): Unit = blocks.foreach { b =>
        importBatch(List(b)) shouldBe a[ExtendedCurrentBestBranch]
      }

      /** Reads every slot of `block`'s state from the database, the way a later block's execution would. */
      def readWholeState(block: Block): Map[Int, Option[ByteString]] = ReadScope.run {
        val trie =
          MerklePatriciaTrie[ByteString, ByteString](
            block.header.stateRoot.value.toArray,
            reader.stateAt(block.header).forOwner(None)
          )
        (0 until keyCount).map(i => i -> trie.get(key(i))).toMap
      }

      /** Everything the Engine API's "already known => VALID" shortcut relies on: a stored block has its state. Only
        * the blocks within `history` of the best are checked: older state may be pruned.
        */
      def assertStoredBlocksHaveState(blocks: List[Block]): Unit =
        val best = reader.getBestBlockNumber
        blocks.filter(b => reader.getBlockByHash(b.hash).isDefined && best - b.number.value < history).foreach { b =>
          noException should be thrownBy readWholeState(b)
        }

      def assertNothingOf(block: Block): Unit =
        reader.getBlockByHash(block.hash) shouldBe None
        reader.getReceiptsByHash(block.hash) shouldBe None
        reader.getChainWeightByHash(block.hash) shouldBe None
        reader.getCanonicalHashByNumber(block.number.value) shouldBe None
        state.stateAvailable(
          BlockRef(block.hash.value, block.number.value, block.header.stateRoot.value)
        ) shouldBe false

    def dbContent: Map[Seq[Byte], Seq[Byte]] =
      ds.storage.map { case (k, v) => k.array().toSeq -> v.toSeq }.toMap

    /** The first process: the genesis, a trie of `keyCount` slots, stored as the best block. */
    def started(): Node =
      val node = new Node
      val layer = node.state.genesisLayer()
      genesisState(layer.storage) shouldBe genesis.header.stateRoot.value
      val records =
        node.writer.saveBatch(genesis, Nil, ChainWeight.zero.increase(genesis.header), saveAsBestBlock = true)
      node.state.commitGenesis(layer, BlockRef(genesis.hash.value, 0, genesis.header.stateRoot.value), Some(records))
      node

  /** Names the step in a failure that is not an assertion (an exception from deep inside execution). */
  private def phase[A](label: String)(body: => A): A =
    try body
    catch
      case t: Throwable if !t.isInstanceOf[org.scalatest.exceptions.TestFailedException] =>
        throw new RuntimeException(s"$label: ${t.getMessage}", t)

  private val chain: List[Block] =
    (1 to lastBlock).scanLeft(genesis)((parent, n) => child(parent, defaultPlan(n))).tail.toList

  /** The database after importing blocks 1..`upTo` one at a time: the reference every variant must equal. */
  private def referenceContent(upTo: Int): Map[Seq[Byte], Seq[Byte]] =
    val ref = new Setup
    ref.started().importEach(chain.take(upTo))
    ref.dbContent

  // (first block of the batch, batch length, index within the batch of the failing block)
  private val cases = for
    start <- Seq(4, 7)
    length <- Seq(4)
    failIndex <- Seq(0, 1, 3)
    failure <- Seq(MissingAfter(1), MissingAfter(2), MissingAfter(3), InvalidAfterExecution)
  yield (start, length, failIndex, failure)

  cases.foreach { case (start, length, failIndex, failure) =>
    val title = s"A batch whose block $failIndex fails ($failure, batch $start+$length)"
    title should
      "adopt the validated prefix, leave nothing of the failing block, and retry to the single-application DB" taggedAs (
        UnitTest,
        DatabaseTest,
        ConsensusTest
      ) in (new Setup:
        val node: Node = started()
        node.importEach(chain.take(start - 1))
        val batch: List[Block] = chain.slice(start - 1, start - 1 + length)
        val failing: Block = batch(failIndex)
        pendingFailure = Some(failing.hash.value -> failure)

        val result: ConsensusResult = node.importBatch(batch)

        failure match
          case MissingAfter(_) =>
            result match
              case ConsensusErrorDueToMissingNode(Nil, _, imported) =>
                imported.map(_.block) shouldBe batch.take(failIndex)
              case other => fail(s"expected ConsensusErrorDueToMissingNode, got $other")
          case InvalidAfterExecution =>
            if failIndex == 0 then result shouldBe a[BranchExecutionFailure]
            else result shouldBe a[ExtendedCurrentBestBranchPartially]

        // adopted: best moved to the last validated block, and is exactly what importing that prefix leaves
        val adoptedUpTo: Int = start - 1 + failIndex
        node.reader.getBestBlockNumber shouldBe BigInt(adoptedUpTo)
        dbContent shouldBe referenceContent(adoptedUpTo)
        // the failing block left nothing: no block data, and (the line above) not one state byte
        node.assertNothingOf(failing)
        node.assertStoredBlocksHaveState(chain)

        // retry from the failing block: the whole import ends in the database a single application gives
        node.importBatch(chain.drop(adoptedUpTo)) shouldBe a[ExtendedCurrentBestBranch]
        dbContent shouldBe referenceContent(lastBlock)
        noException should be thrownBy node.readWholeState(chain.last)
      )
  }

  "A kill at a write boundary" should "leave the database as if the block was never started (before the commit)" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new Setup:
    val node: Node = started()
    node.importEach(chain.take(6))
    ds.updatesUntilKill = Some(0) // the next write, which is block 7's one atomic commit, dies
    an[RuntimeException] should be thrownBy node.importBatch(List(chain(6)))
    ds.updatesUntilKill = None
    dbContent shouldBe referenceContent(6)

    // restart, and carry on from the failed block
    val restarted = new Node
    restarted.assertNothingOf(chain(6))
    restarted.importBatch(chain.drop(6)) shouldBe a[ExtendedCurrentBestBranch]
    dbContent shouldBe referenceContent(lastBlock)

  it should "leave block, state and best pointer all applied (after the commit): never applied-but-not-adopted" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new Setup:
    val node: Node = started()
    node.importEach(chain.take(6))
    val before: Int = ds.updates
    node.importBatch(List(chain(6))) shouldBe a[ExtendedCurrentBestBranch]
    withClue("block 7 is one write, so a kill after it is after everything: ")(ds.updates - before shouldBe 1)

    val restarted = new Node
    restarted.reader.getBestBlockNumber shouldBe BigInt(7)
    restarted.reader.getBlockByHash(chain(6).hash) shouldBe defined
    noException should be thrownBy restarted.readWholeState(chain(6))
    dbContent shouldBe referenceContent(7)

    // nothing is applied twice
    restarted.importBatch(chain.drop(7)) shouldBe a[ExtendedCurrentBestBranch]
    dbContent shouldBe referenceContent(lastBlock)
    noException should be thrownBy restarted.readWholeState(chain.last)

  it should "leave whole blocks only, whichever write of a batch it falls before" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    val batch = chain.drop(6)
    val counted = new Setup
    val whole = counted.started()
    whole.importEach(chain.take(6))
    val before = counted.ds.updates
    whole.importBatch(batch) shouldBe a[ExtendedCurrentBestBranch]
    val writes = counted.ds.updates - before
    writes should be >= batch.size

    (0 until writes).foreach { landed =>
      withClue(s"killed after $landed of $writes writes: ") {
        val setup = new Setup
        val node = setup.started()
        node.importEach(chain.take(6))
        setup.ds.updatesUntilKill = Some(landed)
        a[RuntimeException] should be thrownBy node.importBatch(batch)
        setup.ds.updatesUntilKill = None

        val restarted = new setup.Node
        val best = restarted.reader.getBestBlockNumber.toInt
        best should ((be >= 6).and(be < lastBlock))
        setup.dbContent shouldBe referenceContent(best)
        restarted.importBatch(chain.drop(best)) shouldBe a[ExtendedCurrentBestBranch]
        setup.dbContent shouldBe referenceContent(lastBlock)
      }
    }
  }

  /** `block` with a state root its transactions do not leave. The execution of this spec checks no root, so nothing
    * before the state's own commit can tell.
    */
  private def withFalseRoot(block: Block): Block =
    val forged = block.copy(header = block.header.copy(stateRoot = TrieRoot(kec256(ByteString("no state has this")))))
    plans(forged.hash.value) = plans(block.hash.value)
    forged

  "A block with a false state root that validation let through" should
    "be refused where it would extend the head: nothing is stored, and it is not called invalid" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in (new Setup:
      val node: Node = started()
      node.importEach(chain.take(6))
      val before: Map[Seq[Byte], Seq[Byte]] = dbContent
      val forged: Block = withFalseRoot(chain(6))
      // no verdict on the block is returned, which is what a caller would blame a peer or answer INVALID by
      (the[IllegalStateException] thrownBy node.importBatch(List(forged))).getMessage should
        include("are not what a block does to the state of")
      dbContent shouldBe before
      node.reader.getBestBlock.map(_.hash) shouldBe Some(chain(5).hash)
      node.assertNothingOf(forged)
      // and the honest block goes in after it
      node.importBatch(chain.drop(6)) shouldBe a[ExtendedCurrentBestBranch]
      dbContent shouldBe referenceContent(lastBlock)
    )

  it should "be refused where a payload beside the head brings it: nothing is stored, and it is not called invalid" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new Setup:
    val node: Node = started()
    node.importEach(chain.take(6))
    val before: Map[Seq[Byte], Seq[Byte]] = dbContent
    val forged: Block = withFalseRoot(child(chain(4), Seq(9 -> "sibling")))
    // what `engine_newPayload` executes a payload by: a throw is no verdict, where a Left would be INVALID
    (the[IllegalStateException] thrownBy node.execution.executeAndValidateBlockFull(forged)).getMessage should
      include("are not what a block does to the state of")
    dbContent shouldBe before
    node.reader.getBestBlock.map(_.hash) shouldBe Some(chain(5).hash)
    node.reader.getBlockByHash(forged.hash) shouldBe None
    node.state.stateAvailable(BlockRef(forged.hash.value, forged.number.value, forged.header.stateRoot.value)) shouldBe
      false

  it should "be refused where a heavier branch brings it: the head stays, and what is left of it is not trusted" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new Setup:
    val node: Node = started()
    node.importEach(chain.take(6))
    val before: Map[Seq[Byte], Seq[Byte]] = dbContent
    val head: Map[Int, Option[ByteString]] = node.readWholeState(chain(5))
    val forged: Block = withFalseRoot(child(chain(4), Seq(9 -> "sibling"), heavy(12)))
    def refused(): Unit =
      (the[IllegalStateException] thrownBy node.importBatch(List(forged))).getMessage should
        include("are not what a block does to the state of")
    refused()
    // A block executed apart has its records stored by its hash before its state (`BlockExecution`): those are left,
    // and nothing else, not one byte of what was there before, no index entry and no state.
    val after: Map[Seq[Byte], Seq[Byte]] = dbContent
    after.filter((k, _) => before.contains(k)) shouldBe before
    (after.keySet -- before.keySet).map(_.tail) shouldBe Set(forged.hash.value.toSeq)
    node.reader.getCanonicalHashByNumber(forged.number.value) shouldBe Some(chain(5).hash)
    node.state.stateAvailable(BlockRef(forged.hash.value, forged.number.value, forged.header.stateRoot.value)) shouldBe
      false
    node.reader.getBestBlock.map(_.hash) shouldBe Some(chain(5).hash)
    node.readWholeState(chain(5)) shouldBe head
    // presented again it is executed again, and refused again: its records vouch for nothing
    refused()
    dbContent shouldBe after

  "A shorter-heavier reorg that writes the same bytes as the block it replaces" should
    "keep them, across a restart" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in (new Setup:
      // PR #1464 undid the replaced block by number on restart and lost what the two blocks shared.
      val node: Node = started()
      val a1: Block = child(genesis, defaultPlan(1))
      val a2: Block = child(a1, defaultPlan(2))
      // a3 writes slot 9 = SHARED; the replacing b2 writes the very same leaf
      val a3: Block = child(a2, Seq(9 -> "shared"))
      phase("importing the old chain")(node.importEach(List(a1, a2, a3)))
      val b2: Block = child(a1, Seq(9 -> "shared"), heavy(12))
      phase("importing the reorg block")(node.importBatch(List(b2)) shouldBe a[SelectedNewBestBranch])
      node.reader.getBestBlock.map(_.hash) shouldBe Some(b2.hash)
      val atB2: Map[Int, Option[ByteString]] = node.readWholeState(b2)

      // restart, then one block on top of the reorg block
      val restarted = new Node
      restarted.readWholeState(b2) shouldBe atB2
      val c3: Block = child(b2, defaultPlan(3))
      phase("importing the block after the reorg")(restarted.importEach(List(c3)))

      restarted.readWholeState(c3)(9) shouldBe Some(value("shared"))
      restarted.readWholeState(b2)(9) shouldBe Some(value("shared"))
    )

  private def heavy(exponent: Int): Option[BigInt] = Some(BigInt(10).pow(exponent))

  /** Blocks on top of `parent` that each write one slot nobody else touches (slot 20+n), so they never rewrite a node
    * of the sibling branches under test.
    */
  private def extendQuiet(parent: Block, count: Int): List[Block] =
    (1 to count)
      .scanLeft(parent) { (p, _) =>
        val n = p.number.value.toInt + 1
        child(p, Seq((20 + n) -> s"q$n"))
      }
      .tail
      .toList

  "An abandoned sibling block" should
    "leave nothing of what it wrote in the state of the chain that replaced it" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in (new Setup:
      // a2 replaces the leaf of slot 3; the heavier sibling b2 (same parent) does not touch it, so slot 3's old leaf is
      // live in b2's state.
      val node: Node = started()
      val a1: Block = child(genesis, Seq(1 -> "a1"))
      val a2: Block = child(a1, Seq(3 -> "aOnly"))
      phase("importing the old chain")(node.importEach(List(a1, a2)))
      val b2: Block = child(a1, Seq(7 -> "bOnly"), heavy(12))
      phase("reorganising to the sibling")(node.importBatch(List(b2)) shouldBe a[SelectedNewBestBranch])
      node.reader.getBestBlock.map(_.hash) shouldBe Some(b2.hash)

      val tail: List[Block] = extendQuiet(b2, 5)
      phase("extending the new chain")(node.importEach(tail))

      val finalState: Map[Int, Option[ByteString]] =
        phase("reading the final state")(node.readWholeState(tail.last))
      finalState(3) shouldBe Some(value("g3"))
      finalState(7) shouldBe Some(value("bOnly"))
      finalState(1) shouldBe Some(value("a1"))
    )

  it should "have its changes put back, and its sibling's taken out, when a new branch builds on it" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new Setup:
    // a1 a2 | b2 (heavier) | a3 on top of a2 (heaviest): the node goes back to the a-branch
    val node: Node = started()
    val a1: Block = child(genesis, Seq(1 -> "a1"))
    val a2: Block = child(a1, Seq(3 -> "aOnly"))
    node.importEach(List(a1, a2))
    val b2: Block = child(a1, Seq(7 -> "bOnly"), heavy(12))
    phase("reorganising to b2")(node.importBatch(List(b2)) shouldBe a[SelectedNewBestBranch])
    val a3: Block = child(a2, Seq(8 -> "a3"), heavy(13))
    phase("reorganising back through a2")(node.importBatch(List(a3)) shouldBe a[SelectedNewBestBranch])
    node.reader.getBestBlock.map(_.hash) shouldBe Some(a3.hash)

    val tail: List[Block] = extendQuiet(a3, 5)
    phase("extending the a chain")(node.importEach(tail))

    val finalState: Map[Int, Option[ByteString]] =
      phase("reading the final state")(node.readWholeState(tail.last))
    finalState(3) shouldBe Some(value("aOnly"))
    finalState(8) shouldBe Some(value("a3"))
    finalState(7) shouldBe Some(value("g7"))
    finalState(1) shouldBe Some(value("a1"))

  "A failed p2p batch" should "never leave a block the Engine API would call known without its state" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new Setup:
    val node: Node = started()
    node.importEach(chain.take(3))
    val batch: List[Block] = chain.slice(3, 8)
    pendingFailure = Some(batch(2).hash.value -> MissingAfter(2))
    node.importBatch(batch) shouldBe a[ConsensusErrorDueToMissingNode]
    // newPayload answers VALID without executing for a block it already holds, and treats a parent with receipts as a
    // validated parent: so every held block must have state, and the failed block (and its descendants) must hold none
    // of block, receipts, weight or number mapping.
    node.assertStoredBlocksHaveState(chain)
    batch.drop(2).foreach(node.assertNothingOf)

  // A rewound fetcher serves blocks below the head again, in front of the one that extends it (or competes with it).
  // Block n writes slot n; the chain is 1 to 10, and the batch starts at 7.
  private class PrefixAgain extends Setup:
    val canonical: List[Block] =
      (1 to 11).scanLeft(genesis)((parent, n) => child(parent, Seq(n -> s"a$n"))).tail.toList
    val head: Block = canonical(9)
    val extension: Block = canonical(10)
    val prefix: List[Block] = canonical.slice(6, 10)
    val node: Node = started()
    node.importEach(canonical.take(10))

    def slots(at: Block, expected: Int => String): Unit =
      val state = node.readWholeState(at)
      (1 to 10).foreach(i => withClue(s"slot $i: ")(state(i) shouldBe Some(value(expected(i)))))

  "A PoW batch that presents the canonical prefix 7..10 again and extends the head with 11" should
    "extend the head, with the state of every block of the prefix still there" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in (new PrefixAgain:
      node.importBatch(prefix :+ extension) shouldBe a[SelectedNewBestBranch]
      node.reader.getBestBlockNumber shouldBe BigInt(11)
      slots(extension, i => s"a$i")
      prefix.foreach(b => slots(b, i => if i <= b.number.value then s"a$i" else s"g$i"))
      // and the chain goes on from there
      val tail: List[Block] = extendQuiet(extension, 5)
      node.importEach(tail)
      slots(tail.last, i => s"a$i")
    )

  it should "leave the head and its state as they were when the extension fails" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in new PrefixAgain:
    pendingFailure = Some(extension.hash.value -> InvalidAfterExecution)
    node.importBatch(prefix :+ extension) match
      case BranchExecutionFailure(toEnqueue, failingHash, _) =>
        failingHash shouldBe extension.hash.value
        toEnqueue.map(_.hash) shouldBe prefix.map(_.hash)
      case other => fail(s"expected BranchExecutionFailure, got $other")
    node.reader.getBestBlock.map(_.hash) shouldBe Some(head.hash)
    node.assertNothingOf(extension)
    slots(head, i => s"a$i")
    // the extension is valid after all: it is imported onto the head
    node.importBatch(List(extension)) shouldBe a[ExtendedCurrentBestBranch]
    slots(extension, i => s"a$i")

  "A PoW batch of the canonical prefix 7..9 and then a heavier sibling of the head" should
    "take out of the state what the block it displaces wrote, and only that" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in (new PrefixAgain:
      val b10: Block = child(canonical(8), Seq(35 -> "b10"), heavy(12))
      node.importBatch(canonical.slice(6, 9) :+ b10) shouldBe a[SelectedNewBestBranch]
      node.reader.getBestBlock.map(_.hash) shouldBe Some(b10.hash)
      slots(b10, i => if i == 10 then "g10" else s"a$i")
      node.readWholeState(b10)(35) shouldBe Some(value("b10"))
    )
