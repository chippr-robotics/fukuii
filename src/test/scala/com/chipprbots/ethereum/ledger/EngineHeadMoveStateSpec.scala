package com.chipprbots.ethereum.ledger

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.Consensus
import com.chipprbots.ethereum.consensus.ConsensusImpl
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.*
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

// scalastyle:off magic.number
/** The state the chain ends with after the Engine API and the p2p import have moved the head between siblings: the real
  * position-keyed store, `EngineApiService`, `ForkChoiceManager` and `ConsensusImpl`; only the EVM is replaced by a
  * deterministic writer that persists the trie once per "transaction".
  *
  * Each case ends by extending the chain and then reading the WHOLE canonical state: what a block that is not canonical
  * wrote must not be in it, and what it replaced must be. (Written for the hash store's reference counts, #76 follow-up
  * F1; the outcomes are the same on this layout, spec 018 C8b.)
  */
class EngineHeadMoveStateSpec extends AnyFlatSpec with Matchers:

  implicit private val ioRuntime: IORuntime = IORuntime.global

  private val keyCount = 40

  private def key(i: Int): ByteString = kec256(ByteString(s"k$i"))
  private def value(tag: String): ByteString = ByteString(s"$tag-padding-to-force-a-hashed-leaf-node-xxxxxxxx")

  private def write(root: ByteString, on: MptStorage, slot: Int, tag: String): ByteString =
    ByteString(
      MerklePatriciaTrie[ByteString, ByteString](root.toArray, on.forOwner(None)).put(key(slot), value(tag)).getRootHash
    )

  private def genesisState(on: MptStorage): ByteString =
    (0 until keyCount).foldLeft(ByteString(MerklePatriciaTrie.EmptyRootHash))((root, i) => write(root, on, i, s"g$i"))

  private class Fixture extends EphemBlockchainTestSetup:
    val bs = storagesInstance.storages
    val state: PathStateStorage = bs.pathStateStorage.get
    val reader: BlockchainReader = BlockchainReader(bs)
    val writer: BlockchainWriter = BlockchainWriter(bs)

    /** Where the state root of each block is worked out: a block names it before it is executed. */
    private val scratch: MptStorage = StateStorage.getReadOnlyStorage(EphemDataSource())
    val plans: mutable.Map[ByteString, Seq[(Int, String)]] = mutable.Map.empty
    @volatile var onExecute: Block => Unit = _ => ()

    /** Told after each write of a block under execution, with how many it has made. */
    @volatile var onWritten: (Block, Int) => Unit = (_, _) => ()

    /** What each execution came to, kept here since the Engine API makes a status of it: the roots worked out, and what
      * left an execution as an exception or as an error. A hole in the state is reported for an `MPTException` or an
      * `MPTError`, and for nothing else.
      */
    val rootsWorkedOut = new ConcurrentLinkedQueue[(ByteString, ByteString)]
    val refusals = new ConcurrentLinkedQueue[Either[Throwable, BlockExecutionError]]

    class SimExecution(chain: BlockchainImpl)
        extends BlockExecution(chain, reader, writer, bs.evmCodeStorage, null, null):
      override def executeAndValidateBlockFull(
          block: Block,
          alreadyValidated: Boolean,
          suppliedBlockAccessList: Option[BlockAccessList]
      )(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
        val result =
          try super.executeAndValidateBlockFull(block, alreadyValidated, suppliedBlockAccessList)
          catch
            case t: Throwable =>
              refusals.add(Left(t))
              throw t
        result.left.foreach(error => refusals.add(Right(error)))
        result

      override protected[ledger] def executeAndValidateStaged(
          block: Block,
          alreadyValidated: Boolean,
          staged: StagedBlockState
      )(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
        onExecute(block)
        val before = reader.getBlockHeaderByHash(block.header.parentHash).get.stateRoot.value
        val root =
          plans.getOrElse(block.hash.value, Nil).zipWithIndex.foldLeft(before) { case (root, ((slot, tag), i)) =>
            val written = write(root, staged.storage, slot, tag)
            onWritten(block, i + 1)
            written
          }
        rootsWorkedOut.add(block.hash.value -> root)
        // the verdict of the real check: thrown instead, it would be taken for a fault of this node
        if root == block.header.stateRoot.value then Right((Nil, Nil, None))
        else Left(BlockExecutionError.ValidationAfterExecError(s"wrong state root of #${block.number}"))

    val chain: BlockchainImpl = BlockchainImpl(bs, reader)
    val execution = new SimExecution(chain)
    val fcm = new ForkChoiceManager(reader, writer, chain)
    val service = new EngineApiService(
      reader,
      writer,
      execution,
      fcm,
      None,
      reorgState = chain,
      stateHeldInPlace = Some(() => state.anchor.map(_.hash))
    )(using
      blockchainConfig,
      null
    )

    /** The p2p import. */
    def consensus(consensusLayerHead: Boolean = false): ConsensusImpl =
      new ConsensusImpl(
        reader,
        writer,
        execution,
        designatedHead =
          Option.when(consensusLayerHead)(DesignatedHead(() => Some(ByteString(Array.fill(32)(1.toByte))))),
        reorgState = chain
      )

    val genesis: Block =
      val g = BlockHelpers.genesis
      g.copy(header =
        g.header.copy(
          difficulty = Difficulty.Zero,
          stateRoot = TrieRoot(genesisState(scratch)),
          extraFields = HefPostShanghai(baseFee = BigInt(1000000000), withdrawalsRoot = BlockHeader.EmptyMpt)
        )
      )

    def initGenesis(): Unit =
      val layer = state.genesisLayer()
      genesisState(layer.storage) shouldBe genesis.header.stateRoot.value
      val records = writer.saveBatch(genesis, Nil, ChainWeight.zero.increase(genesis.header), saveAsBestBlock = true)
      state.commitGenesis(layer, BlockRef(genesis.hash.value, 0, genesis.header.stateRoot.value), Some(records))

    /** A post-merge block on `parent`; `salt` makes siblings differ. Header fields are exactly what `payloadToBlock`
      * rebuilds from the payload, so the payload's block hash is the header's own.
      */
    def mkBlock(parent: Block, salt: Int, writes: Seq[(Int, String)]): Block =
      val header = parent.header.copy(
        parentHash = parent.hash,
        ommersHash = BlockHash(BlockHeader.EmptyOmmers),
        beneficiary = Address(salt).bytes,
        stateRoot = TrieRoot(writes.foldLeft(parent.header.stateRoot.value) { case (root, (slot, tag)) =>
          write(root, scratch, slot, tag)
        }),
        transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
        receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
        difficulty = Difficulty.Zero,
        number = BlockNumber(parent.number.value + 1),
        gasUsed = GasAmount(0),
        unixTimestamp = parent.header.unixTimestamp + 12,
        extraData = ByteString.empty,
        mixHash = BlockHash(ByteString(Array.fill(32)(salt.toByte))),
        nonce = ByteString(new Array[Byte](8)),
        extraFields = HefPostShanghai(
          baseFee = BaseFeeCalculator.calcBaseFee(parent.header, blockchainConfig),
          withdrawalsRoot = BlockHeader.EmptyMpt
        )
      )
      val block = Block(header, BlockBody(Nil, Nil, Some(Nil)))
      plans(block.hash.value) = writes
      block

    private def payloadOf(b: Block): ExecutionPayload =
      val h = b.header
      ExecutionPayload(
        parentHash = h.parentHash.value,
        feeRecipient = Address(h.beneficiary),
        stateRoot = h.stateRoot.value,
        receiptsRoot = h.receiptsRoot.value,
        logsBloom = h.logsBloom.value,
        prevRandao = h.mixHash.value,
        blockNumber = h.number.value,
        gasLimit = h.gasLimit.value,
        gasUsed = h.gasUsed.value,
        timestamp = h.unixTimestamp.toLong,
        extraData = h.extraData,
        baseFeePerGas = h.baseFee.get,
        blockHash = h.hash.value,
        transactions = Nil,
        withdrawals = Some(Nil)
      )

    def newPayloadStatus(b: Block): PayloadStatus = service.newPayload(payloadOf(b)).unsafeRunSync().status

    def newPayload(b: Block): PayloadStatus =
      val status = service.newPayload(payloadOf(b)).unsafeRunSync()
      withClue(s"newPayload #${b.number}: ${status.validationError}")(status.status shouldBe PayloadStatus.Valid)
      status.status

    def forkchoice(b: Block): Unit =
      fcm.applyForkChoiceState(ForkChoiceState(b.hash.value, b.hash.value, genesis.hash.value)) shouldBe Right(())
      reader.getBestBlock.map(_.hash) shouldBe Some(b.hash)

    /** `count` quiet blocks (each writes a slot nobody else touches) imported the regular-sync way. */
    def extendQuiet(parent: Block, count: Int, consensusLayerHead: Boolean = false): Block =
      val node = consensus(consensusLayerHead)
      (1 to count).foldLeft(parent) { (p, i) =>
        val n = mkBlock(p, 100 + i, Seq((20 + p.number.value.toInt + 1) -> s"q${p.number + 1}"))
        node.evaluateBranch(NonEmptyList.one(n)).unsafeRunSync()
        reader.getBestBlock.map(_.hash) shouldBe Some(n.hash)
        n
      }

    def readWholeState(block: Block): Map[Int, Option[ByteString]] = ReadScope.run {
      val trie =
        MerklePatriciaTrie[ByteString, ByteString](
          block.header.stateRoot.value.toArray,
          reader.stateAt(block.header).forOwner(None)
        )
      (0 until keyCount).map(i => i -> trie.get(key(i))).toMap
    }

  // ---- scenarios --------------------------------------------------------------------------------------------------

  /** a2 changes slot 3; the sibling b2 changes slot 7 and is made canonical by forkchoiceUpdated. */
  private def headMovesToSibling(f: Fixture): Map[Int, Option[ByteString]] =
    import f.*
    initGenesis()
    val a1 = mkBlock(genesis, 1, Seq(1 -> "a1"))
    val a2 = mkBlock(a1, 2, Seq(3 -> "aOnly"))
    newPayload(a1); forkchoice(a1)
    newPayload(a2); forkchoice(a2)
    val b2 = mkBlock(a1, 3, Seq(7 -> "bOnly")) // sibling of a2: executed as a side payload
    newPayload(b2)
    forkchoice(b2) // the head moves to the sibling
    val tip = extendQuiet(b2, 5)
    readWholeState(tip)

  /** s2 (slot 3) is a side payload nobody ever makes canonical; the canonical chain is a1, a2 (slot 7) and onward. */
  private def sidePayloadNeverAdopted(f: Fixture): Map[Int, Option[ByteString]] =
    import f.*
    initGenesis()
    val a1 = mkBlock(genesis, 1, Seq(1 -> "a1"))
    val a2 = mkBlock(a1, 2, Seq(7 -> "aOnly"))
    newPayload(a1); forkchoice(a1)
    newPayload(a2); forkchoice(a2)
    val s2 = mkBlock(a1, 3, Seq(3 -> "sOnly"))
    newPayload(s2) // executed, never canonical
    val tip = extendQuiet(a2, 5)
    readWholeState(tip)

  /** a2 canonical, forkchoiceUpdated to the sibling b2, then back to a2. */
  private def headMovesAndBack(f: Fixture): Map[Int, Option[ByteString]] =
    import f.*
    initGenesis()
    val a1 = mkBlock(genesis, 1, Seq(1 -> "a1"))
    val a2 = mkBlock(a1, 2, Seq(3 -> "aOnly"))
    newPayload(a1); forkchoice(a1)
    newPayload(a2); forkchoice(a2)
    val b2 = mkBlock(a1, 3, Seq(7 -> "bOnly"))
    newPayload(b2)
    forkchoice(b2) // A -> B
    forkchoice(a2) // B -> A, no re-execution: a2's changes are put back, b2's taken out
    val tip = extendQuiet(a2, 5)
    readWholeState(tip)

  /** An Engine payload was executed on the head, and is kept beside the state; a different block imported at that
    * height by regular sync becomes the head.
    */
  private def payloadDisplacedByImport(f: Fixture): Map[Int, Option[ByteString]] =
    import f.*
    initGenesis()
    val a1 = mkBlock(genesis, 1, Seq(1 -> "a1"))
    val a2 = mkBlock(a1, 2, Seq(7 -> "a2"))
    newPayload(a1); forkchoice(a1)
    newPayload(a2); forkchoice(a2)
    val s3 = mkBlock(a2, 3, Seq(3 -> "sOnly"))
    newPayload(s3)
    reader.getBestBlock.map(_.hash) shouldBe Some(a2.hash) // a payload moves nothing
    reader.getCanonicalHashByNumber(3) shouldBe None // and writes no entry of the index
    val t3 = mkBlock(a2, 4, Seq(9 -> "t3"))
    val node = consensus(consensusLayerHead = true)
    node.evaluateBranch(NonEmptyList.one(t3)).unsafeRunSync()
    reader.getBestBlock.map(_.hash) shouldBe Some(t3.hash)
    val tip = extendQuiet(t3, 5, consensusLayerHead = true)
    readWholeState(tip)

  private def assertWholeState(state: Map[Int, Option[ByteString]], expect: Map[Int, String]): Unit =
    state.foreach { case (slot, v) =>
      v shouldBe Some(value(expect.getOrElse(slot, s"g$slot")))
    }

  "An Engine API head move to a sibling" should
    "leave nothing of the abandoned block in the canonical state" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in {
      assertWholeState(
        headMovesToSibling(new Fixture),
        Map(1 -> "a1", 3 -> "g3", 7 -> "bOnly") ++ (23 to 27).map(i => i -> s"q${i - 20}")
      )
    }

  "A side payload that is executed and never adopted" should
    "leave nothing of itself in the canonical state" taggedAs (UnitTest, DatabaseTest, ConsensusTest) in {
      assertWholeState(
        sidePayloadNeverAdopted(new Fixture),
        Map(1 -> "a1", 3 -> "g3", 7 -> "aOnly") ++ (23 to 27).map(i => i -> s"q${i - 20}")
      )
    }

  "forkchoiceUpdated A -> B -> A" should
    "put the first block's changes back, and leave nothing of the other's" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in {
      assertWholeState(
        headMovesAndBack(new Fixture),
        Map(1 -> "a1", 3 -> "aOnly", 7 -> "g7") ++ (23 to 27).map(i => i -> s"q${i - 20}")
      )
    }

  "An Engine payload that extended the head and is displaced by a regular-sync import" should
    "leave nothing of itself in the canonical state" taggedAs (UnitTest, DatabaseTest, ConsensusTest) in {
      assertWholeState(
        payloadDisplacedByImport(new Fixture),
        Map(1 -> "a1", 3 -> "g3", 7 -> "a2", 9 -> "t3") ++ (24 to 28).map(i => i -> s"q${i - 20}")
      )
    }

  /** a1 the head, a2's payload executed and held; `named` is what the consensus layer names when a peer's copy comes.
    */
  private class PeersCopy(named: PeersCopy => Option[ByteString]) extends Fixture:
    initGenesis()
    val a1: Block = mkBlock(genesis, 1, Seq(1 -> "a1"))
    val a2: Block = mkBlock(a1, 2, Seq(3 -> "a2"))
    val a3: Block = mkBlock(a2, 3, Seq(7 -> "a3"))
    val b2: Block = mkBlock(a1, 4, Seq(8 -> "b2"))
    newPayload(a1); forkchoice(a1)
    newPayload(a2)
    val node: ConsensusImpl = new ConsensusImpl(
      reader,
      writer,
      execution,
      designatedHead = Some(DesignatedHead(() => named(this))),
      reorgState = chain
    )
    def executionsOf(block: Block): Int = rootsWorkedOut.asScala.count(_._1 == block.hash.value)
    def imported(blocks: Block*): Consensus.ConsensusResult =
      node.evaluateBranch(NonEmptyList.fromListUnsafe(blocks.toList)).unsafeRunSync()
    def headIs(block: Block): Unit =
      reader.getBestBlock.map(_.hash) shouldBe Some(block.hash)
      reader.getCanonicalHashByNumber(block.number.value) shouldBe Some(block.hash)
      state.anchor shouldBe Some(BlockRef(block.hash.value, block.number.value, block.header.stateRoot.value))

  // B-1243: on Sepolia nearly half the blocks were executed twice
  "A peer's copy of a block whose payload was executed" should
    "not be executed again, and leave the head to the fork choice that names it" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in {
      val f = new PeersCopy(f => Some(f.a1.hash.value))
      import f.*
      imported(a2) shouldBe Consensus.HeldForTheForkChoice
      executionsOf(a2) shouldBe 1
      headIs(a1)
      reader.getCanonicalHashByNumber(2) shouldBe None

      forkchoice(a2)
      headIs(a2)
      executionsOf(a2) shouldBe 1
      assertWholeState(
        readWholeState(extendQuiet(a2, 5)),
        Map(1 -> "a1", 3 -> "a2") ++
          (23 to 27).map(i => i -> s"q${i - 20}")
      )
    }

  it should "be imported as before when the consensus layer names anything but the head, or nothing" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in
    Seq[(String, PeersCopy => Option[ByteString])](
      "the block itself" -> (f => Some(f.a2.hash.value)),
      "a block after it" -> (f => Some(f.a3.hash.value)),
      "a sibling" -> (f => Some(f.b2.hash.value)),
      "a block not held" -> (_ => Some(ByteString(Array.fill(32)(9.toByte)))),
      "nothing: no consensus layer" -> (_ => None)
    ).foreach { case (what, named) =>
      withClue(s"$what: ") {
        val f = new PeersCopy(named)
        f.imported(f.a2) shouldBe a[Consensus.ExtendedCurrentBestBranch]
        f.headIs(f.a2)
      }
    }

  it should "be executed when its state is held no more" taggedAs (UnitTest, DatabaseTest, ConsensusTest) in {
    val f = new PeersCopy(f => Some(f.a1.hash.value))
    import f.*
    writer.dropForwardLayer(a2.hash.value)
    imported(a2) shouldBe a[Consensus.ExtendedCurrentBestBranch]
    executionsOf(a2) shouldBe 2
    headIs(a2)
  }

  it should "be imported as before with the block after it, in one batch" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    val f = new PeersCopy(f => Some(f.a1.hash.value))
    import f.*
    imported(a2, a3) shouldBe a[Consensus.ExtendedCurrentBestBranch]
    headIs(a3)
    assertWholeState(readWholeState(a3), Map(1 -> "a1", 3 -> "a2", 7 -> "a3"))
  }

  "Another block on the head" should "be executed when a payload beside it is held" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in {
    val f = new PeersCopy(f => Some(f.a1.hash.value))
    import f.*
    imported(b2) shouldBe a[Consensus.ExtendedCurrentBestBranch]
    headIs(b2)
  }

  // B-511: c3 extends a2, the head, when the branch b2, b3 (from a1) starts; it no longer does once the branch is the
  // head. The payload is sent while b2 is executed, and is answered whether or not it waits for the branch.
  "A payload that extends the head while the consensus layer's branch is executed over p2p" should
    "be valid, and be stored as the side payload it is" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in {
      val f = new Fixture
      import f.*
      initGenesis()
      val a1 = mkBlock(genesis, 1, Seq(1 -> "a1"))
      val a2 = mkBlock(a1, 2, Seq(3 -> "a2"))
      newPayload(a1); forkchoice(a1)
      newPayload(a2); forkchoice(a2)
      val b2 = mkBlock(a1, 3, Seq(7 -> "b2"))
      val b3 = mkBlock(b2, 4, Seq(8 -> "b3"))
      val c3 = mkBlock(a2, 5, Seq(9 -> "c3"))
      val node = new ConsensusImpl(
        reader,
        writer,
        execution,
        designatedHead = Some(DesignatedHead(() => Some(b3.hash.value))),
        reorgState = chain
      )
      @volatile var payload: Option[Thread] = None
      @volatile var answered: Option[PayloadStatus] = None
      onExecute = block =>
        if block.hash == b2.hash then
          val thread = new Thread(() => answered = Some(newPayloadStatus(c3)))
          payload = Some(thread)
          thread.start()
          val deadline = System.nanoTime() + 30_000_000_000L
          // the payload is run on the IO runtime: it ends, or one of its threads waits for the head's lock
          while !CanonicalHeadLock.hasWaiters && thread.isAlive && System.nanoTime() < deadline do Thread.onSpinWait()
      node.evaluateBranch(NonEmptyList.fromListUnsafe(List(b2, b3))).unsafeRunSync() shouldBe a[
        com.chipprbots.ethereum.consensus.Consensus.SelectedNewBestBranch
      ]
      payload.foreach(_.join(30_000))
      answered shouldBe Some(PayloadStatus.Valid)
      reader.getBestBlock.map(_.hash) shouldBe Some(b3.hash)
      reader.getCanonicalHashByNumber(2) shouldBe Some(b2.hash)
      reader.getCanonicalHashByNumber(3) shouldBe Some(b3.hash)
      // stored by its hash, its state beside the head's: nothing of it is in the state of the chain
      reader.getBlockByHash(c3.hash).map(_.hash) shouldBe Some(c3.hash)
      state.anchor shouldBe Some(BlockRef(b3.hash.value, 3, b3.header.stateRoot.value))
      assertWholeState(readWholeState(b3), Map(1 -> "a1", 7 -> "b2", 8 -> "b3"))
    }

  // The other side of B-511: the payload is part of the way through its execution on a2 while the head moves from a2 to
  // b2, and ends after it. The latches hold it there: the move is whole before the payload goes on. The state of a2 is
  // held no more then, so the payload is not judged: it is kept, and ACCEPTED, as its parent is on no canonical chain.
  private def headMovesUnderAPayload(parkedAfter: Int, rootWorkedOut: Boolean): Unit =
    val f = new Fixture
    import f.*
    initGenesis()
    val a1 = mkBlock(genesis, 1, Seq(1 -> "a1"))
    val a2 = mkBlock(a1, 2, Seq(3 -> "a2"))
    newPayload(a1); forkchoice(a1)
    newPayload(a2); forkchoice(a2)
    val b2 = mkBlock(a1, 3, Seq(7 -> "b2"))
    newPayload(b2)
    val c3 = mkBlock(a2, 5, Seq(9 -> "c3", 3 -> "c3", 7 -> "c3"))
    refusals.asScala.toSeq shouldBe Nil

    val parked = new CountDownLatch(1)
    val moved = new CountDownLatch(1)
    def park(): Unit =
      parked.countDown()
      if !moved.await(30, TimeUnit.SECONDS) then throw new IllegalStateException("the head did not move")
    def parkAt(block: Block, writes: Int): Unit = if block.hash == c3.hash && writes == parkedAfter then park()
    onExecute = parkAt(_, 0)
    onWritten = parkAt(_, _)

    @volatile var answered: Option[scala.util.Try[PayloadStatus]] = None
    val payload = new Thread(() => answered = Some(scala.util.Try(newPayloadStatus(c3))))
    payload.start()
    try
      parked.await(30, TimeUnit.SECONDS) shouldBe true
      forkchoice(b2) // whole, with the payload's execution under way
      payload.isAlive shouldBe true
    finally moved.countDown()
    payload.join(30_000)
    payload.isAlive shouldBe false
    onExecute = _ => ()
    onWritten = (_, _) => ()

    // first, for these say what a status hides: the root is the header's if it came to one, and no hole is reported
    rootsWorkedOut.asScala.toSeq.collect { case (hash, root) if hash == c3.hash.value => root } shouldBe
      Seq(c3.header.stateRoot.value).filter(_ => rootWorkedOut)
    refusals.asScala.toSeq should matchPattern { case Seq(Left(_: StateUnavailable)) => }
    answered shouldBe Some(scala.util.Success(PayloadStatus.Accepted))
    reader.getBlockByHash(c3.hash).map(_.hash) shouldBe Some(c3.hash)
    reader.getBestBlock.map(_.hash) shouldBe Some(b2.hash)
    reader.getCanonicalHashByNumber(2) shouldBe Some(b2.hash)
    reader.getCanonicalHashByNumber(3) shouldBe None
    state.anchor shouldBe Some(BlockRef(b2.hash.value, 2, b2.header.stateRoot.value))
    assertWholeState(readWholeState(b2), Map(1 -> "a1", 7 -> "b2"))
    val tip = extendQuiet(b2, 5)
    assertWholeState(
      readWholeState(tip),
      Map(1 -> "a1", 7 -> "b2") ++ (23 to 27).map(i => i -> s"q${i - 20}")
    )

  "A payload whose parent stops being the head while it is executed" should
    "be accepted and not judged, and leave the state and the index the new head's, before it has read anything" taggedAs (
      UnitTest,
      DatabaseTest,
      ConsensusTest
    ) in headMovesUnderAPayload(parkedAfter = 0, rootWorkedOut = false)

  it should "be accepted and not judged, and leave the state and the index the new head's, between two of its writes" taggedAs (
    UnitTest,
    DatabaseTest,
    ConsensusTest
  ) in headMovesUnderAPayload(parkedAfter = 1, rootWorkedOut = true)
