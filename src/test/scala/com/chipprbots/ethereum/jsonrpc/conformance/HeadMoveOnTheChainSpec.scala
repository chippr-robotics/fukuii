package com.chipprbots.ethereum.jsonrpc.conformance

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import scala.util.chaining.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EveryStateReadable
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ExecutionPayload
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.consensus.engine.ForkchoiceUpdatedResponse
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.consensus.engine.PayloadStatus
import com.chipprbots.ethereum.consensus.engine.PayloadStatusV1
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.ChangesetStorage
import com.chipprbots.ethereum.db.storage.pathstate.FinalizedBlock
import com.chipprbots.ethereum.db.storage.pathstate.HeadMovePlan
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.ReorgRefusal
import com.chipprbots.ethereum.db.storage.pathstate.ReorgTooDeep
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.db.storage.pathstate.StateFaultMark
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.db.storage.pathstate.dropRedo
import com.chipprbots.ethereum.db.storage.pathstate.putRedo
import com.chipprbots.ethereum.db.storage.pathstate.redoOf
import com.chipprbots.ethereum.db.storage.pathstate.undoOf
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.StateReconciliation
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.HeaderTrustingBlockExecution
import com.chipprbots.ethereum.ledger.StateRecovery
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 018 Track C, C4b part 2b (T137): a move of the head on the unified layout writes the node's index of blocks by
  * number, its best-block pointer and its transaction lookups '''in the batch that moves the state''', as
  * [[com.chipprbots.ethereum.domain.BlockchainWriter.canonicalHeadUpdate]] builds them; and a batch that fails writes
  * none of them. The chain is the execution-apis test chain ([[RpcCompatNode]]), imported on the unified layout by the
  * node's own execution, with its real headers, bodies and transactions.
  */
class HeadMoveOnTheChainSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit

  private type Disk = (Map[ByteString, ByteString], Map[ByteString, ByteString])

  private def refOf(header: BlockHeader): BlockRef =
    BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  // The chain with every state readable: it says what each block's state is.
  private lazy val reference: RpcCompatNode & EveryStateReadable =
    val node = new RpcCompatNode with EveryStateReadable
    node.importChain()
    node

  private def stateOf(header: BlockHeader): Disk =
    val nodes = reference.scratchNodes
    val positions = RawTrieWalk.statePositions(
      header.stateRoot.value.toArray,
      hash => nodes.get(ByteString(hash)).getOrElse(throw new IllegalStateException("the reference lacks a node"))
    )
    (
      positions.getOrElse(None, Map.empty),
      positions.collect { case (Some(owner), trie) => trie.map((hp, node) => (owner ++ hp) -> node) }.flatten.toMap
    )

  /** An in-memory source whose writes fail when told to. (A subclass: the storages ask whether a source is the
    * in-memory one, to know the shape of its keys.)
    *
    * '''It also watches the writes of the head''' (beacon, C4b part 3b): a write of the best block's rows or of the
    * index of blocks by number, made while the state has an anchor by a thread that does not hold the state lock, is a
    * writer that moves the head without the state, whatever its name. Each is kept in `offTheLock`; nothing is refused,
    * so a flow runs as the node runs it and the test says what it found.
    */
  final private class Failing extends EphemDataSource(Map.empty):
    @volatile var fails = false
    @volatile var watching: Option[PathStateStorage] = None
    val offTheLock = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val writes = new java.util.concurrent.atomic.AtomicInteger(0)
    // how many more writes are made before the source fails, as one closed under a writer (B-1147)
    val writesLeft = new java.util.concurrent.atomic.AtomicInteger(Int.MaxValue)
    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      if fails then throw new java.io.IOException("the disk is full")
      if writesLeft.getAndDecrement() <= 0 then throw new java.io.IOException("the source is closed")
      writes.incrementAndGet()
      watching.filter(state => state.anchor.isDefined && !state.lock.isHeldByCurrentThread).foreach { _ =>
        dataSourceUpdates.flatMap(headWritten).foreach(offTheLock.add)
      }
      super.update(dataSourceUpdates)

  private val bestBlockKeys = Set(AppStateStorage.Keys.BestBlockNumber, AppStateStorage.Keys.BestBlockHash)

  /** What of the head an update writes: the index of blocks by number, and the best block's rows by their key. */
  private def headWritten(update: DataUpdate): Seq[String] =
    def of(namespace: IndexedSeq[Byte], keys: Seq[Array[Byte]]): Seq[String] =
      if keys.isEmpty then Nil
      else if namespace == Namespaces.HeightsNamespace then Seq("the index of blocks by number")
      else if namespace == Namespaces.AppStateNamespace then
        keys.map(key => new String(key, java.nio.charset.StandardCharsets.UTF_8)).filter(bestBlockKeys)
      else Nil
    update match
      case DataSourceUpdate(namespace, toRemove, toUpsert) =>
        of(namespace, (toRemove ++ toUpsert.map(_._1)).map(_.toArray))
      case DataSourceUpdateOptimized(namespace, toRemove, toUpsert) => of(namespace, toRemove ++ toUpsert.map(_._1))

  /** A node on the unified layout with its genesis committed: on a datadir of its own, or on `opened`, another node's,
    * as the node is started again after it stopped (C4d part 3). `overlay` changes the bounds of the executed blocks
    * kept beside the disk.
    */
  final private class Node(
      opened: Option[Failing] = None,
      overlay: StateConfig.Overlay => StateConfig.Overlay = identity,
      tuned: StateConfig => StateConfig = identity
  ):
    val source: Failing = opened.getOrElse(new Failing)
    private trait Own extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    val node: RpcCompatNode =
      reference
      new RpcCompatNode:
        override lazy val storagesInstance
            : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
          new Own with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
            override protected def statePathLive: Boolean = true
            override protected def stateConfig: StateConfig =
              val config = StateConfig(com.chipprbots.ethereum.utils.Config.config)
              tuned(config.copy(overlay = overlay(config.overlay)))
    given BlockchainConfig = node.blockchainConfig
    GenesisDataLoader
      .over(node.blockchainReader, node.blockchainWriter, node.storagesInstance.storages)
      .loadGenesisData()
    source.watching = node.storagesInstance.storages.pathStateStorage

    private val execution = new HeaderTrustingBlockExecution(
      node.blockchain,
      node.blockchainReader,
      node.blockchainWriter,
      node.storagesInstance.storages.evmCodeStorage,
      node.mining.blockPreparator,
      new BlockValidation(node.mining, node.blockchainReader, node.blockQueue)
    )

    /** The node's Engine API over this node, told the block whose state is held by `held`, as the node tells it. */
    def engine(
        held: () => Option[ByteString],
        choices: com.chipprbots.ethereum.consensus.engine.ForkChoiceManager = node.forkChoiceManager,
        recovery: Option[StateRecovery] = None,
        escalation: Option[com.chipprbots.ethereum.blockchain.sync.EscalationWatch] = None,
        pool: Option[
          org.apache.pekko.actor.typed.ActorRef[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command]
        ] = None,
        // B-1139: how long a fork choice waits for a short recovery; none by default, as before
        recoveryWait: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.Duration.Zero
    ): EngineApiService =
      given org.apache.pekko.actor.typed.Scheduler = system.scheduler
      new EngineApiService(
        reader,
        writer,
        execution,
        choices,
        pool,
        stateHeldInPlace = Some(held),
        stateRecovery = recovery,
        escalationWatch = escalation,
        forkChoiceRecoveryWait = recoveryWait
      )

    /** A recovery over this node's state, which keeps the tickets it hands out and the blocks it executes, in order, by
      * the thread they ran on (C4d part 3). `fails` fails a block's execution as its execution would, untouched.
      */
    final class Recovery(
        maxBlocks: Int,
        fails: Block => Option[BlockExecutionError] = _ => None,
        after: (Block, Seq[com.chipprbots.ethereum.domain.Receipt]) => Unit = (_, _) => (),
        // C4d part 4: before a block is committed in place, and whether it was
        adopting: Block => Unit = _ => (),
        // C5a part 8: how far a branch is adopted, how far an extension is caught up over, how many blocks at a time
        maxAdopted: Int = StateRecovery.DefaultMaxAdoptedBlocks,
        catchUp: Int = 0,
        chunk: Int = StateRecovery.CatchUpChunk,
        // B-1070: what it tells the block topic, in order
        val told: java.util.concurrent.ConcurrentLinkedQueue[com.chipprbots.ethereum.jsonrpc.NewBlockImported] =
          new java.util.concurrent.ConcurrentLinkedQueue[com.chipprbots.ethereum.jsonrpc.NewBlockImported](),
        // B-1299: once the head's chain was walked down, on the recovery's thread
        walked: () => Unit = () => ()
    ) extends StateRecovery(
          reader,
          writer,
          execution,
          pathState,
          maxBlocks,
          maxAdopted.max(maxBlocks),
          catchUp,
          chunk,
          onCanonical = event => told.add(event): Unit
        ):
      override protected def walkedDown(): Unit = walked()
      val adopted = new java.util.concurrent.ConcurrentLinkedQueue[BigInt]()
      override protected def adoptBlock(
          block: Block,
          parentWeight: ChainWeight,
          beforeCommit: () => Option[BlockExecutionError]
      ): Either[BlockExecutionError, Any] =
        adopting(block)
        fails(block)
          .fold(super.adoptBlock(block, parentWeight, beforeCommit))(Left(_))
          .tap(_.foreach(_ => adopted.add(block.header.number.value)))
      def adoptedBlocks: Seq[BigInt] = adopted.toArray(Array.empty[BigInt]).toSeq
      val tickets = new java.util.concurrent.ConcurrentLinkedQueue[StateRecovery.Ticket]()
      val executed = new java.util.concurrent.ConcurrentLinkedQueue[(BigInt, String, Boolean)]()
      override def requestFor(
          head: ByteString,
          sink: StateRecovery.Sink,
          why: String,
          authority: StateRecovery.Authority
      ): StateRecovery.Ticket =
        super.requestFor(head, sink, why, authority).tap(tickets.add)
      override protected def execute(
          block: Block,
          alreadyValidated: Boolean
      ): Either[BlockExecutionError, com.chipprbots.ethereum.ledger.BlockImportGate.Executed] =
        executed.add((block.header.number.value, Thread.currentThread.getName, alreadyValidated))
        fails(block).fold(super.execute(block, alreadyValidated))(Left(_)).tap(_.foreach(done => after(block, done._1)))

      /** What each recovery handed out so far came to. */
      def outcomes: Seq[StateRecovery.Outcome] =
        tickets
          .toArray(Array.empty[StateRecovery.Ticket])
          .toSeq
          .map(_.outcome.get(60, java.util.concurrent.TimeUnit.SECONDS))

      /** Once the recovery that ran is over on its thread: who waits for its outcome, the escalation's watch, was told.
        */
      def ended(): Unit = reset()(()) shouldBe true
      private def all = executed.toArray(Array.empty[(BigInt, String, Boolean)]).toSeq
      def executedBlocks: Seq[BigInt] = all.map(_._1)
      def threads: Set[String] = all.map(_._2).toSet

      /** Each block executed, and whether its execution took it as validated before: it was executed once already. */
      def validated: Seq[(BigInt, Boolean)] = all.map(e => (e._1, e._3))

    // C4b part 4: a datadir staged as a defect would leave it, and the reconciliation at start.
    def storages = node.storagesInstance.storages
    def reconcile(testMode: Boolean = false): StateReconciliation.Outcome =
      StateReconciliation.run(storages.appStateStorage, pathState, reader, writer, testMode)
    def putBest(hash: ByteString, number: BigInt): Unit =
      storages.appStateStorage.putBestBlockInfo(BlockInfo(hash, number)).commit()
    def putIndex(number: BigInt, hash: ByteString): Unit = storages.blockNumberMappingStorage.put(number, hash).commit()
    def dropIndex(number: BigInt): Unit = storages.blockNumberMappingStorage.remove(number).commit()
    def putAppState(key: String, value: String): Unit =
      source.update(
        Seq(
          DataSourceUpdate(
            Namespaces.AppStateNamespace,
            Nil,
            Seq(key.getBytes.toIndexedSeq -> value.getBytes.toIndexedSeq)
          )
        )
      )
    def dropAppState(key: String): Unit =
      source.update(Seq(DataSourceUpdate(Namespaces.AppStateNamespace, Seq(key.getBytes.toIndexedSeq), Nil)))

    /** The datadir but for the finalized block a fork choice names (C4d part 1), and the head it set (B-1177). */
    def withoutFinalized: Map[ByteString, ByteString] =
      everything -- Seq(AppStateStorage.Keys.StateFinalized, AppStateStorage.Keys.StateFollowedHead)
        .map(key => ByteString(Namespaces.AppStateNamespace.toArray ++ key.getBytes))

    /** The datadir but for what the reconciliation may write: the index, the transaction lookups, the best block. */
    def outsideTheHead: Map[ByteString, ByteString] =
      everything.filterNot { (key, _) =>
        key.head == Namespaces.HeightsNamespace.head || key.head == Namespaces.TransactionMappingNamespace.head ||
        (key.head == Namespaces.AppStateNamespace.head &&
          bestBlockKeys(new String(key.tail.toArray, java.nio.charset.StandardCharsets.UTF_8)))
      }

    /** `block` executed and committed in place as the head, as an import of it does. */
    def imports(block: Block): Unit =
      val weight = node.blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      execution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true) match
        case (List(_), None) => ()
        case other           => fail(s"block ${block.header.number.value} was not imported: $other")

    /** The same, by the offline import command, below the height it writes records from (B-1145). */
    def importsWithNoRecord(block: Block, recordsFrom: BigInt): Unit =
      val weight = node.blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      execution.executeAndAdoptBlockIf(block, weight, () => None, Some(recordsFrom)) match
        case Right(_)    => ()
        case Left(error) => fail(s"block ${block.header.number.value} was not imported: $error")

    def pathState: PathStateStorage = node.storagesInstance.storages.pathStateStorage.get
    def reader = node.blockchainReader
    def writer = node.blockchainWriter

    /** A block as its header gives it, by its hash: what a move is planned from. */
    def link(hash: ByteString): Option[HeadMovePlan.Link] =
      reader.getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(hash)).map { header =>
        HeadMovePlan.Link(refOf(header), header.parentHash.value)
      }

    def headerOf(ref: BlockRef): BlockHeader =
      reader.getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(ref.hash)).get

    /** The writer's rows for the batch that ends on a block: what makes it the canonical head. */
    def headRows(chunk: HeadMovePlan.Chunk): Option[DataSourceBatchUpdate] =
      Some(writer.canonicalHeadUpdate(headerOf(chunk.head), reader).batch)

    def move(target: BlockHeader, store: PathStateStorage = pathState): PathStateStorage.MoveOutcome =
      store.moveHead(refOf(target), link, headRows)

    def txsOf(block: Block): Seq[ByteString] = block.body.transactionList.map(_.hash.value)

    /** The canonical chain of the block the state is at, oldest first: its ancestry by parent hash, from block 1. */
    def ancestryOf(ref: BlockRef): Vector[BlockHeader] =
      Iterator
        .iterate(Option(headerOf(ref)))(_.flatMap(h => reader.getBlockHeaderByHash(h.parentHash)))
        .takeWhile(_.exists(_.number.value > 0))
        .flatten
        .toVector
        .reverse

    /** Every transaction of every block of `ancestry` is looked up in that block. */
    def lookedUpIn(ancestry: Seq[BlockHeader]): Unit =
      ancestry.foreach { header =>
        reader.getBlockBodyByHash(header.hash).toSeq.flatMap(_.transactionList.map(_.hash.value)).foreach { tx =>
          withClue(s"a transaction of block ${header.number.value}: ")(lookup(tx) shouldBe Some(header.hash.value))
        }
      }

    /** The block a transaction is looked up in. */
    def lookup(tx: ByteString): Option[ByteString] =
      node.storagesInstance.storages.transactionMappingStorage.get(tx).map(_.blockHash)

    def disk: Disk = PathStateTestKit.allRows(new PathNodeStorage(source))
    def everything: Map[ByteString, ByteString] =
      source.storage.map((key, value) => ByteString(key.array()) -> ByteString(value))
    val records = new ChangesetStorage(source)

    /** The index of blocks by number, from 1 up to where it has no entry. */
    def index: Vector[ByteString] =
      Iterator
        .from(1)
        .map(n => reader.getCanonicalHashByNumber(BigInt(n)))
        .takeWhile(_.isDefined)
        .map(_.get.value)
        .toVector

    /** The disk holds `header`'s state, it is the anchor and the best block, and the index is its ancestry. */
    def holds(header: BlockHeader, ancestry: Seq[Block]): Unit =
      withClue(s"block ${header.number.value}: ") {
        pathState.anchor shouldBe Some(refOf(header))
        node.storagesInstance.storages.appStateStorage.getStateAnchor() shouldBe Some(refOf(header))
        reader.getBestBlockNumber shouldBe header.number.value
        node.storagesInstance.storages.appStateStorage.getBestBlockInfo().hash shouldBe header.hash.value
        index shouldBe ancestry.map(_.header.hash.value).toVector
        disk shouldBe stateOf(header)
      }

  private lazy val blocks: Vector[Block] = RpcCompatNode.blocks.toVector

  /** Another block on `block`'s parent with `block`'s own transactions, and so its state: a competing head. */
  private def siblingOf(block: Block): Block =
    block.copy(header = block.header.copy(extraData = ByteString("a competing head".getBytes)))

  "A move of the head on the unified layout" should "make the target the canonical head in the batch that moves the state: index, best block, lookups, anchor" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      on.holds(chain.last.header, chain)

      // down to the second block: three reversed by their records
      on.move(chain(1).header) match
        case moved: PathStateStorage.MoveOutcome.Moved => (moved.reversed, moved.applied) shouldBe (3, 0)
        case other                                     => fail(s"not moved: $other")
      on.holds(chain(1).header, chain.take(2))
      // the transactions of the blocks it left are looked up nowhere
      val left = chain.drop(2).flatMap(on.txsOf)
      left should not be empty
      left.foreach(tx => on.lookup(tx) shouldBe None)

      // a competing third block, committed in place on it as an import would
      val competing = siblingOf(chain(2))
      on.imports(competing)
      on.holds(competing.header, chain.take(2) :+ competing)
      val txs = competing.body.transactionList.map(_.hash.value)
      txs should not be empty
      txs.foreach(tx => on.lookup(tx) shouldBe Some(competing.header.hash.value))

      // across to the old head: the competing block reversed, the three of the old chain applied from their records
      on.move(chain.last.header) match
        case moved: PathStateStorage.MoveOutcome.Moved =>
          (moved.fork, moved.reversed, moved.applied, moved.recorded) shouldBe (refOf(chain(1).header), 1, 3, 0)
        case other => fail(s"not moved: $other")
      on.holds(chain.last.header, chain)
      // the transactions the two third blocks share are found in the one that is canonical
      txs.foreach(tx => on.lookup(tx) shouldBe Some(chain(2).header.hash.value))
      // every block of both branches keeps its record
      (chain :+ competing).foreach(block =>
        on.records.undoOf(block.header.hash.value).map(_.isRight) shouldBe Some(true)
      )
    }

  it should "keep the index, the pointer and the lookups those of the state's block after each batch of a move across" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      on.move(chain(1).header)
      val competing = siblingOf(chain(2))
      on.imports(competing)
      on.imports(siblingOf(chain(3)).pipe(b => b.copy(header = b.header.copy(parentHash = competing.header.hash))))
      on.pathState.anchor.map(_.number) shouldBe Some(BigInt(4))
      // a store over the same disk that writes one block a batch
      val oneAtATime = new PathStateStorage(
        new PathNodeStorage(on.source),
        on.node.storagesInstance.storages.appStateStorage,
        settings = PathStateStorage.CommitSettings(maxBlocksPerMove = 1)
      )
      var seen = Vector.empty[BigInt]
      oneAtATime.moveHead(
        refOf(chain.last.header),
        on.link,
        chunk =>
          val at = oneAtATime.anchor.get
          seen :+= at.number
          val ancestry = on.ancestryOf(at)
          on.reader.getBestBlockNumber shouldBe at.number
          on.index shouldBe ancestry.map(_.hash.value)
          on.lookedUpIn(ancestry)
          on.disk shouldBe stateOf(on.headerOf(at))
          on.headRows(chunk)
      ) match
        case moved: PathStateStorage.MoveOutcome.Moved =>
          (moved.reversed, moved.applied, moved.batches) shouldBe (2, 3, 5)
        case other => fail(s"not moved: $other")
      // down the competing branch to the fork, then up the old chain
      seen shouldBe Vector(4, 3, 2, 3, 4).map(BigInt(_))
      on.index shouldBe chain.map(_.header.hash.value)
      on.lookedUpIn(chain.map(_.header))
      on.disk shouldBe stateOf(chain.last.header)
    }

  it should "write none of it when its batch fails: no index entry, no pointer, no anchor, no row" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      val before = on.everything
      on.source.fails = true
      an[java.io.IOException] should be thrownBy on.move(chain(1).header)
      on.source.fails = false
      on.everything shouldBe before
      on.holds(chain.last.header, chain)
      // and made again it is whole
      on.move(chain(1).header)
      on.holds(chain(1).header, chain.take(2))
    }

  it should "leave the index the ancestry of the block the state is at, after each of its batches" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(6)
      chain.foreach(on.imports)
      // a store over the same disk that writes one block a batch (the node's writes many)
      val oneAtATime = new PathStateStorage(
        new PathNodeStorage(on.source),
        on.node.storagesInstance.storages.appStateStorage,
        settings = PathStateStorage.CommitSettings(maxBlocksPerMove = 1)
      )
      var seen = Vector.empty[BigInt]
      oneAtATime.moveHead(
        refOf(chain.head.header),
        on.link,
        chunk =>
          // between two batches: the best block is the block the state is at, and the index is its ancestry
          val at = oneAtATime.anchor.get
          seen :+= at.number
          on.reader.getBestBlockNumber shouldBe at.number
          on.index shouldBe chain.take(at.number.toInt).map(_.header.hash.value)
          on.disk shouldBe stateOf(on.headerOf(at))
          on.headRows(chunk)
      ) match
        case moved: PathStateStorage.MoveOutcome.Moved => moved.batches shouldBe 5
        case other                                     => fail(s"not moved: $other")
      seen shouldBe Vector(6, 5, 4, 3, 2).map(BigInt(_))
      oneAtATime.anchor shouldBe Some(refOf(chain.head.header))
      on.reader.getBestBlockNumber shouldBe 1
      on.index shouldBe Vector(chain.head.header.hash.value)
      on.disk shouldBe stateOf(chain.head.header)
    }

  "A writer of the head" should "refuse on the unified layout to move the best block or the index without the state" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      val before = on.everything
      val refusals: Seq[(String, () => Unit)] = Seq(
        "saveBestKnownBlocks" -> (() =>
          on.writer.saveBestKnownBlocks(chain(1).header.hash, chain(1).header.number.value)
        ),
        "rewriteCanonicalIndex" -> (() =>
          on.writer.rewriteCanonicalIndex(Nil, Seq(chain.last.header.number.value), None, Nil, Nil, on.reader)
        ),
        "promoteToCanonicalHead" -> (() => on.writer.promoteToCanonicalHead(chain(1).header, on.reader)),
        "removeBlock" -> (() => on.node.blockchain.removeBlock(chain.last.header.hash)),
        // not in test mode: the chain is not removed for a new genesis either
        "removeChainForNewGenesis" -> (() => on.node.blockchain.removeChainForNewGenesis())
      )
      refusals.foreach { (named, write) =>
        withClue(s"$named: ") {
          an[IllegalStateException] should be thrownBy write()
          on.everything shouldBe before
        }
      }
      on.holds(chain.last.header, chain)
    }

  // C4b part 3b: the node's one way to move the head with the state.
  "The writer's move of the head" should "write each batch with the rows of the block it ends on, and stop where it is refused" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      on.move(chain(1).header)
      val competing = siblingOf(chain(2))
      on.imports(competing)
      val third = siblingOf(chain(3)).pipe(b => b.copy(header = b.header.copy(parentHash = competing.header.hash)))
      on.imports(third)
      // a writer over a store on the same disk that writes one block a batch
      val storages = on.node.storagesInstance.storages
      val oneAtATime = new PathStateStorage(
        new PathNodeStorage(on.source),
        storages.appStateStorage,
        settings = PathStateStorage.CommitSettings(maxBlocksPerMove = 1, checksBestBlock = true)
      )
      val writer = new BlockchainWriter(
        storages.blockHeadersStorage,
        storages.blockBodiesStorage,
        storages.blockNumberMappingStorage,
        storages.transactionMappingStorage,
        storages.receiptStorage,
        storages.chainWeightStorage,
        storages.appStateStorage,
        storages.blockAccessListStorage,
        pathState = Some(oneAtATime)
      )
      // what `holds` says, of the store that moved (the node's own store is not told of moves over its disk)
      def heldAt(header: BlockHeader, ancestry: Seq[Block]): Unit =
        withClue(s"block ${header.number.value}: ") {
          oneAtATime.anchor shouldBe Some(refOf(header))
          storages.appStateStorage.getStateAnchor() shouldBe Some(refOf(header))
          storages.appStateStorage.getBestBlockInfo().hash shouldBe header.hash.value
          on.reader.getBestBlockNumber shouldBe header.number.value
          on.index shouldBe ancestry.map(_.header.hash.value).toVector
          on.disk shouldBe stateOf(header)
        }
      val started = oneAtATime.movesStarted
      // refused at the first batch that applies a block: the two that reverse stand, down to the fork
      (the[StateUnavailable] thrownBy writer.moveHeadInPlace(
        chain.last.header,
        on.reader,
        chunk => Option.when(chunk.forward.nonEmpty)("no block is applied in this test")
      )).reason shouldBe "no block is applied in this test"
      heldAt(chain(1).header, chain.take(2))
      // and across: each batch carries its own block's rows, or the next batch would find the best block moved alone
      writer.moveHeadInPlace(chain.last.header, on.reader) match
        case moved: PathStateStorage.MoveOutcome.Moved => (moved.applied, moved.batches) shouldBe (3, 3)
        case other                                     => fail(s"not moved: $other")
      heldAt(chain.last.header, chain)
      // one move each, however many batches it wrote (B-249)
      oneAtATime.movesStarted shouldBe started + 2
    }

  // C4b part 3b: the fork choice moves the head through a move, under the state lock, or not at all.
  private def choiceOf(head: Block, chain: Seq[Block]): ForkChoiceState =
    ForkChoiceState(head.header.hash.value, chain.head.header.hash.value, chain.head.header.hash.value)

  "The fork choice on the unified layout" should "confirm the head the state is at, and change nothing" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      val choices = on.node.forkChoiceManager
      val before = on.withoutFinalized
      choices.applyForkChoiceState(choiceOf(chain.last, chain)) shouldBe Right(())
      choices.getHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      on.withoutFinalized shouldBe before; on.pathState.finalizedBlock.map(_.number) shouldBe Some(BigInt(1))
      on.holds(chain.last.header, chain)
      on.pathState.moveInProgress shouldBe false
    }

  // T145. The Engine API lets a fork choice through only for the block the state is at, and a block committed in place
  // after that look made the head move on. A fork choice written then as before 3b (promoteToCanonicalHead, outside
  // the state lock) moved the best block back to the old head and deleted the new head's index entry, under a state
  // that stayed the new head's: two heads, which the next commit then refused to write over.
  it should "not move the head back when a block was committed in place after the head was looked at" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.take(3).foreach(on.imports)
      val choices = on.node.forkChoiceManager
      val looked = choiceOf(chain(2), chain)
      on.reader.isHeldInPlace(looked.headBlockHash) shouldBe true
      // the next block, committed in place between the look and the write
      on.imports(chain(3))
      val before = on.everything
      choices.applyForkChoiceState(looked) shouldBe Left(ForkChoiceManager.Refusal.Syncing)
      on.everything shouldBe before
      on.holds(chain(3).header, chain)
      // not taken as a head that was applied
      choices.getHeadBlockHash shouldBe None
      // and the chain goes on from the head it has
      on.imports(blocks(4))
      on.holds(blocks(4).header, blocks.take(5))
    }

  // B-1061: the fork choice read the blocks it makes canonical from the index before its move, outside the state lock. A
  // block committed in place between that read and the move (the p2p import's, which BlockImporter tells the block topic
  // of itself) was told again by the fork choice: twice in all. What is told is now what the move did. The commit lands
  // there through the writer the fork choice moves the head with: on the first move asked of it, before the move.
  it should "tell each block it makes canonical once, when a block is committed in place between its read and its move" taggedAs
    (UnitTest, ConsensusTest) in {
      Seq(false, true).foreach { toTheCommitted =>
        withClue(s"a fork choice to the block committed in place $toTheCommitted: ") {
          val on = new Node
          val chain = blocks.take(39)
          chain.foreach(on.imports)
          given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
          val engine = on.engine(() => on.pathState.anchor.map(_.hash))
          val (forty, fortyOne) = (blocks(39), blocks(40))
          // both executed as layers by newPayload, stored by their hashes only
          Seq(forty, fortyOne).foreach(block =>
            engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe PayloadStatus.Valid
          )
          // (block, as the head, by whom), in the order told
          val told = new java.util.concurrent.ConcurrentLinkedQueue[(ByteString, Boolean, String)]()
          val committed = new java.util.concurrent.atomic.AtomicBoolean(false)
          val s = on.storages
          val racing = new BlockchainWriter(
            s.blockHeadersStorage,
            s.blockBodiesStorage,
            s.blockNumberMappingStorage,
            s.transactionMappingStorage,
            s.receiptStorage,
            s.chainWeightStorage,
            s.appStateStorage,
            s.blockAccessListStorage,
            pathState = s.pathStateStorage
          ):
            override def moveHeadInPlace(
                target: BlockHeader,
                reader: com.chipprbots.ethereum.domain.BlockchainReader,
                refuse: HeadMovePlan.Chunk => Option[String],
                finalized: Option[FinalizedBlock],
                admit: HeadMovePlan => Option[String],
                forkChoice: Boolean
            ): PathStateStorage.MoveOutcome =
              if !committed.getAndSet(true) then
                // block 40 committed in place, as the p2p import commits it, and told by its importer
                on.imports(forty)
                told.add((forty.header.hash.value, true, "importer"))
              super.moveHeadInPlace(target, reader, refuse, finalized, admit, forkChoice)
          val choices = new ForkChoiceManager(
            on.reader,
            racing,
            onNewCanonical = event => told.add((event.block.header.hash.value, event.head, "fork choice"))
          )
          val target = if toTheCommitted then forty else fortyOne
          choices.applyForkChoiceState(choiceOf(target, chain)) shouldBe Right(())
          committed.get shouldBe true
          on.holds(target.header, if toTheCommitted then chain :+ forty else chain :+ forty :+ fortyOne)
          val all = told.toArray(Array.empty[(ByteString, Boolean, String)]).toSeq
          // each block told once: block 40 by its importer only, and block 41 by the fork choice that moved to it
          all.map(_._1).distinct shouldBe all.map(_._1)
          all shouldBe (
            if toTheCommitted then Seq((forty.header.hash.value, true, "importer"))
            else Seq((forty.header.hash.value, true, "importer"), (fortyOne.header.hash.value, true, "fork choice"))
          )
          choices.getHeadBlockHash shouldBe Some(target.header.hash.value)
          on.source.offTheLock.toArray.toSeq shouldBe empty
        }
      }
    }

  // B-1060, B-1067: a move across a fork tells the blocks it took off the chain, oldest first, with the first block it
  // adopted, read from the move and not from the index.
  it should "tell the blocks a move across a fork takes off the chain, oldest first, with the first block it adopts" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      val (forty, fortyOne) = (blocks(39), blocks(40))
      val side = siblingOf(fortyOne)
      Seq(forty, fortyOne, side).foreach(block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe PayloadStatus.Valid
      )
      val told = new java.util.concurrent.ConcurrentLinkedQueue[(ByteString, Seq[ByteString])]()
      val choices = new ForkChoiceManager(
        on.reader,
        on.writer,
        onNewCanonical = event => told.add((event.block.header.hash.value, event.removed.map(_.header.hash.value)))
      )
      def toldNow(): Seq[(ByteString, Seq[ByteString])] =
        val all = told.toArray(Array.empty[(ByteString, Seq[ByteString])]).toSeq
        told.clear()
        all
      choices.applyForkChoiceState(choiceOf(fortyOne, chain)) shouldBe Right(())
      // up the chain: nothing taken off
      toldNow() shouldBe Seq((forty.header.hash.value, Nil), (fortyOne.header.hash.value, Nil))
      // across to the side block: block 41 is taken off, and told with the side block
      choices.applyForkChoiceState(choiceOf(side, chain :+ forty)) shouldBe Right(())
      toldNow() shouldBe Seq((side.header.hash.value, Seq(fortyOne.header.hash.value)))
    }

  /** A writer over `on`'s stores that runs `first` before the first move of the head asked of it, once: what another
    * writer does between a fork choice's read of the index and its move.
    */
  private def racingWriter(on: Node)(first: => Unit): BlockchainWriter = racingAt(on, 1)(first)

  /** The same, before the `nth` move asked of it. */
  private def racingAt(on: Node, nth: Int)(first: => Unit): BlockchainWriter =
    val asked = new java.util.concurrent.atomic.AtomicInteger(0)
    val s = on.storages
    new BlockchainWriter(
      s.blockHeadersStorage,
      s.blockBodiesStorage,
      s.blockNumberMappingStorage,
      s.transactionMappingStorage,
      s.receiptStorage,
      s.chainWeightStorage,
      s.appStateStorage,
      s.blockAccessListStorage,
      pathState = s.pathStateStorage
    ):
      override def moveHeadInPlace(
          target: BlockHeader,
          reader: com.chipprbots.ethereum.domain.BlockchainReader,
          refuse: HeadMovePlan.Chunk => Option[String],
          finalized: Option[FinalizedBlock],
          admit: HeadMovePlan => Option[String],
          forkChoice: Boolean
      ): PathStateStorage.MoveOutcome =
        if asked.incrementAndGet() == nth then first
        super.moveHeadInPlace(target, reader, refuse, finalized, admit, forkChoice)

  // B-1066: the fork choice re-derives the weights of the blocks it makes canonical from a read of the index made before
  // its move, outside the state lock. Another writer that takes the head down between the read and the move leaves
  // blocks of the head's chain off the index, which the move makes canonical again: their weights are re-derived too.
  it should "re-derive the weights of the blocks its move applies beyond what it read, when the head was moved down in between" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      val (forty, fortyOne) = (blocks(39), blocks(40))
      // 40 and 41 committed, then the head taken back to 39: the way up again is along their records
      (chain :+ forty :+ fortyOne).foreach(on.imports)
      val (thirtyEight, thirtyNine) = (chain(37).header, chain(38).header)
      on.writer.moveHeadInPlace(thirtyNine, on.reader)
      on.holds(thirtyNine, chain)
      // a weight block 39 should not have (a repair of an ancestor's that it missed, as B-126 describes)
      val stale = ChainWeight.totalDifficultyOnly(BigInt(1))
      val racing = racingWriter(on) {
        // the head taken down to block 38 after the fork choice read the index, and block 39's weight left stale
        on.writer.moveHeadInPlace(thirtyEight, on.reader)
        on.storages.chainWeightStorage.put(thirtyNine.hash.value, stale).commit()
      }
      val choices = new ForkChoiceManager(on.reader, racing)
      choices.applyForkChoiceState(choiceOf(fortyOne, chain)) shouldBe Right(())
      on.holds(fortyOne.header, chain :+ forty :+ fortyOne)
      // 39 was applied by the move, though the read before it found it canonical: each block's weight is its parent's
      // plus its difficulty, from block 38 up
      val base = on.reader.getChainWeightByHash(thirtyEight.hash).get
      val expected = Seq(thirtyNine, forty.header, fortyOne.header).scanLeft(base)(_.increase(_)).tail
      Seq(thirtyNine, forty.header, fortyOne.header).map(h => on.reader.getChainWeightByHash(h.hash)) shouldBe
        expected.map(Some(_))
    }

  // T145 end to end (beacon, part 3b's read): the commit lands where it can, between the Engine API's look at the head
  // and the fork choice's write. The head the fork choice names is then a VALID ancestor of the canonical head, and is
  // answered as one: VALID, no payload, nothing written.
  "The Engine API's fork choice on the unified layout" should "answer a head that a commit in place made an ancestor VALID, building nothing and writing nothing" taggedAs
    (UnitTest, ConsensusTest) in {
      Seq(false, true).foreach { withAttributes =>
        withClue(s"with payload attributes $withAttributes: ") {
          val on = new Node
          val chain = blocks.take(4)
          chain.take(3).foreach(on.imports)
          val looked = choiceOf(chain(2), chain)
          // the next block committed in place after every look the Engine API takes at the head, the gate's and its
          // own answer for an ancestor's, and before the fork choice is written
          val committing = new com.chipprbots.ethereum.consensus.engine.ForkChoiceManager(on.reader, on.writer):
            override def applyForkChoiceState(newState: ForkChoiceState): Either[ForkChoiceManager.Refusal, Unit] =
              on.imports(chain(3))
              super.applyForkChoiceState(newState)
          val engine = on.engine(() => on.pathState.anchor.map(_.hash), committing)
          val attributes = Option.when(withAttributes)(
            PayloadAttributes(
              chain(3).header.unixTimestamp.toLong + 12,
              ByteString(new Array[Byte](32)),
              com.chipprbots.ethereum.domain.Address(0x42),
              withdrawals = Some(Nil),
              parentBeaconBlockRoot = Some(ByteString(new Array[Byte](32)))
            )
          )
          val answer = engine
            .forkchoiceUpdated(looked, attributes)
            .unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
          answer shouldBe Right(
            ForkchoiceUpdatedResponse(
              PayloadStatusV1(PayloadStatus.Valid, Some(looked.headBlockHash)),
              None,
              updateSkipped = true
            )
          )
          on.holds(chain(3).header, chain)
          committing.getHeadBlockHash shouldBe None
          on.source.offTheLock.toArray.toSeq shouldBe empty
        }
      }
    }

  it should "confirm the head the state is at through the Engine API, under the state lock" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      val before = on.withoutFinalized
      val answer = on
        .engine(() => on.pathState.anchor.map(_.hash))
        .forkchoiceUpdated(choiceOf(chain.last, chain), None)
        .unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      on.withoutFinalized shouldBe before
      // the finalized block it names is the store's (C4d part 1)
      on.pathState.finalizedBlock shouldBe Some(FinalizedBlock(1, chain.head.header.hash.value))
      on.storages.appStateStorage.getStateFinalized() shouldBe on.pathState.finalizedBlock
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  // B-253: on the unified layout a block committed in place moves the head before any fork choice names it; the pool
  // is reset from the head it was last reset to, so those blocks leave it too
  it should "reset the tx pool over the blocks committed in place since the last fork choice" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.transactions.PendingTransactionsManager
      import scala.concurrent.duration.*
      val on = new Node
      val chain = blocks.take(10)
      chain.take(5).foreach(on.imports)
      val pool = createTestProbe[PendingTransactionsManager.Command]()
      val engine = on.engine(() => on.pathState.anchor.map(_.hash), pool = Some(pool.ref))
      def choose(head: Block, upTo: Seq[Block]) =
        engine
          .forkchoiceUpdated(choiceOf(head, upTo), None)
          .unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
          .map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      def told(onto: Seq[Block]): Unit =
        val included = onto.map(_.body.transactionList).filter(_.nonEmpty)
        if included.isEmpty then pool.expectNoMessage(200.millis)
        else pool.expectMessage(PendingTransactionsManager.HeadReset(included, Nil))
      choose(chain(4), chain.take(5))
      told(Seq(chain(4)))
      // five blocks committed in place: the head is at the last before the fork choice names it
      chain.slice(5, 10).foreach(on.imports)
      on.reader.getBestBlockNumber shouldBe chain.last.header.number.value
      choose(chain.last, chain)
      chain.slice(5, 10).exists(_.body.transactionList.nonEmpty) shouldBe true
      told(chain.slice(5, 10))
      pool.expectNoMessage(200.millis)
    }

  // C4d part 2b: the fork choice moves the head up, or across, as one move; and not down from a head that no fork choice
  // set. (Down from one that a fork choice set: B-1177, "A fork choice to an ancestor of the head".)
  "The fork choice on the unified layout" should "move the head up the chain it left, and never down from a head no fork choice set" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      on.move(chain(1).header)
      val choices = on.node.forkChoiceManager
      val before = on.everything
      val started = on.pathState.movesStarted
      // down to the first block, an ancestor of the head: not followed, nothing written, no move counted
      choices.applyForkChoiceState(choiceOf(chain.head, chain)) shouldBe Left(ForkChoiceManager.Refusal.Syncing)
      on.everything shouldBe before
      on.pathState.movesStarted shouldBe started
      choices.getHeadBlockHash shouldBe None
      // up the chain it left, along its records: followed, as one move, the head and the index with the state
      choices.applyForkChoiceState(choiceOf(chain.last, chain)) shouldBe Right(())
      on.holds(chain.last.header, chain)
      choices.getHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      on.pathState.movesStarted shouldBe started + 1
      on.source.offTheLock.toArray.toSeq shouldBe empty
      on.pathState.moveInProgress shouldBe false
    }

  // C4d part 0: a record that is not what it should be is this datadir's corruption: the state fails closed (no
  // further in-place write, no state given out) and the fork choice is answered as one not followed.
  it should "fail the state closed on a record that is not there, and answer the head as one not followed" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      // the record of the head lost: the way back from it is this datadir's corruption, not a fork choice to wait out
      on.source.update(
        Seq(
          DataSourceUpdateOptimized(
            Namespaces.StateChangesetNamespace,
            Seq(ChangesetStorage.undoKey(chain.last.header.number.value, chain.last.header.hash.value)),
            Nil
          )
        )
      )
      val before = on.everything
      // not followed, and said for what it is: a fault of this node, which counts towards giving the state up (C5a
      // part 6). The consensus client is answered SYNCING all the same
      val refused = on.node.forkChoiceManager.applyForkChoiceState(choiceOf(chain(2), chain))
      refused.left.toOption.exists(_.isInstanceOf[ForkChoiceManager.Refusal.LocalFault]) shouldBe true
      withClue("nothing is written but the record of the fault (B-252): ") {
        on.everything.filter((key, _) => before.contains(key)) shouldBe before
        (on.everything.keySet -- before.keySet).map(_.utf8String).toList match
          case List(added) => added should endWith(StateFaultMark.Key)
          case other       => fail(s"written beside the fault: $other")
        new AppStateStorage(on.source).getStateFault().get should include("changeset records are corrupt")
      }
      on.node.forkChoiceManager.getHeadBlockHash shouldBe None
      on.pathState.hasFailedClosed shouldBe true
      // and nothing more is written in place: not the next block, not a confirmation of the head
      an[org.scalatest.exceptions.TestFailedException] should be thrownBy on.imports(blocks(4))
      withClue("every fork choice refused while the state is closed says so: ") {
        on.node.forkChoiceManager
          .applyForkChoiceState(choiceOf(chain.last, chain))
          .left
          .toOption
          .exists(_.isInstanceOf[ForkChoiceManager.Refusal.LocalFault]) shouldBe true
      }
      on.holds(chain.last.header, chain)
      // closed until its state is cleared: the fault is recorded, and a restart opens the store closed (B-252)
      (the[StateUnavailable] thrownBy on.pathState.moveHead(
        refOf(chain.last.header),
        on.link,
        on.headRows
      )).reason should include("takes no write")
    }

  // C4d part 0 (B-249): a confirmation of the head moves nothing, and is no move to whoever builds on the head.
  it should "count a move that moves the head, and not a confirmation of it" taggedAs (UnitTest, ConsensusTest) in {
    val on = new Node
    val chain = blocks.take(4)
    chain.foreach(on.imports)
    val before = on.pathState.movesStarted
    on.node.forkChoiceManager.applyForkChoiceState(choiceOf(chain.last, chain)) shouldBe Right(())
    on.pathState.movesStarted shouldBe before
    // nor one that is refused before anything is written: the block below the finalized one it named
    val finalized =
      ForkChoiceState(chain.last.header.hash.value, chain(2).header.hash.value, chain(2).header.hash.value)
    on.node.forkChoiceManager.applyForkChoiceState(finalized) shouldBe Right(())
    on.node.forkChoiceManager
      .applyForkChoiceState(choiceOf(chain(1), chain))
      .left
      .toOption
      .exists(_.isInstanceOf[ForkChoiceManager.Refusal.FinalizedReversed]) shouldBe true
    on.pathState.movesStarted shouldBe before
    on.node.forkChoiceManager.applyForkChoiceState(choiceOf(chain(2), chain)) shouldBe Right(())
    on.pathState.movesStarted shouldBe before + 1
  }

  /** The payload a consensus client sends for `block`: the fields its header and body carry. */
  private def payloadOf(block: Block): ExecutionPayload =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
    import com.chipprbots.ethereum.rlp.encode as rlpEncode
    val h = block.header
    ExecutionPayload(
      parentHash = h.parentHash.value,
      feeRecipient = com.chipprbots.ethereum.domain.Address(h.beneficiary),
      stateRoot = h.stateRoot.value,
      receiptsRoot = h.receiptsRoot.value,
      logsBloom = h.logsBloom.value,
      prevRandao = h.mixHash.value,
      blockNumber = h.number.value,
      gasLimit = h.gasLimit.value,
      gasUsed = h.gasUsed.value,
      timestamp = h.unixTimestamp.toLong,
      extraData = h.extraData,
      baseFeePerGas = h.baseFee.getOrElse(BigInt(0)),
      blockHash = h.hash.value,
      transactions =
        block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable))),
      withdrawals = block.body.withdrawals,
      blobGasUsed = h.blobGasUsed,
      excessBlobGas = h.excessBlobGas,
      parentBeaconBlockRoot = h.parentBeaconBlockRoot.map(_.value),
      executionRequests = h.requestsHash.map(_ => Nil)
    )

  // C4d part 2a: a payload is executed as a forward layer beside the state the disk holds, and stored by its hash only.
  "A payload on the unified layout" should "be executed as a forward layer, VALID, stored by its hash only, and move nothing" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      // after the merge (block 36) and Shanghai (39): the blocks a consensus client sends as payloads
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      def newPayload(block: Block) =
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      val before = on.disk
      // one on the block whose state is held, and one on that: a layer on a layer
      Seq(blocks(39), blocks(40)).foreach { block =>
        withClue(s"block ${block.header.number.value}: ") {
          val status = newPayload(block)
          withClue(status.validationError.getOrElse(""))(status.status shouldBe PayloadStatus.Valid)
          // its state is held, beside the disk's
          on.pathState.view(refOf(block.header)).block shouldBe refOf(block.header)
          // stored by its hash, with its receipts, and named by no height of the index (I6: the index is the ancestry
          // of the block whose state is held)
          on.reader.getBlockHeaderByHash(block.header.hash) shouldBe Some(block.header)
          on.reader.getReceiptsByHash(block.header.hash) should not be empty
          on.reader.getCanonicalHashByNumber(block.header.number.value) shouldBe None
        }
      }
      // nothing moved: the disk, the anchor, the best block and the index are the held block's
      on.disk shouldBe before
      on.holds(chain.last.header, chain)
      on.source.offTheLock.toArray.toSeq shouldBe empty
      // and the fork choice to it is not followed before part 2b
      on.node.forkChoiceManager.getHeadBlockHash shouldBe None
    }

  it should "be followed by a fork choice: up two layers, across to a side branch, with a payload built on the new head, and refused where it would reverse the finalized block" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      def newPayload(block: Block) = engine.newPayload(payloadOf(block)).unsafeRunSync()
      def choose(head: Block, finalized: ByteString, attributes: Option[PayloadAttributes] = None) =
        engine
          .forkchoiceUpdated(ForkChoiceState(head.header.hash.value, finalized, finalized), attributes)
          .unsafeRunSync()
      val (forty, fortyOne) = (blocks(39), blocks(40))
      Seq(forty, fortyOne).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      // up two layers, as one move: the head, the index and the anchor follow, and the head names block 40 finalized.
      // Its attributes are refused (-38003) after the move, which stands (execution-apis: the fork choice is applied,
      // then the attributes are looked at)
      val zeroTime = PayloadAttributes(0, ByteString(new Array[Byte](32)), com.chipprbots.ethereum.domain.Address(0x42))
      choose(fortyOne, forty.header.hash.value, Some(zeroTime)).left.toOption.getOrElse("") should startWith("ATTR:")
      on.holds(fortyOne.header, chain :+ forty :+ fortyOne)
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(fortyOne.header.hash.value)
      // a side branch from block 40: across, along block 41's record and the side block's layer
      val side = siblingOf(fortyOne)
      newPayload(side).status shouldBe PayloadStatus.Valid
      val attributes = PayloadAttributes(
        side.header.unixTimestamp.toLong + 12,
        ByteString(new Array[Byte](32)),
        com.chipprbots.ethereum.domain.Address(0x42),
        withdrawals = Some(Nil),
        parentBeaconBlockRoot = side.header.parentBeaconBlockRoot.map(_.value)
      )
      val across = choose(side, forty.header.hash.value, Some(attributes))
      across.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      // a payload is built on the head it moved to, and the block built is VALID when it comes back as a payload: the
      // state it was built on is the state the move left
      val payloadId = across.toOption.flatMap(_.payloadId)
      payloadId should not be empty
      val built = engine.getPayload(payloadId.get).unsafeRunSync().fold(fail(_), identity)
      built.header.parentHash shouldBe side.header.hash
      newPayload(built).status shouldBe PayloadStatus.Valid
      on.holds(side.header, chain :+ forty :+ side)
      // a fork choice whose head is on the other side of the finalized block 40: refused -38002, nothing moved
      val below = siblingOf(forty)
      newPayload(below).status shouldBe PayloadStatus.Valid
      val before = on.everything
      choose(below, ForkChoiceManager.ZeroHash).left.toOption.getOrElse("") should startWith("invalid forkchoice state")
      on.everything shouldBe before
      // and the head the import path follows is the one followed last, not the one refused (B-297)
      on.node.forkChoiceManager.getRequestedHeadBlockHash shouldBe Some(side.header.hash.value)
      on.holds(side.header, chain :+ forty :+ side)
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  // B-126: every payload here is stored by its hash only, so ChainWeightReconcile's final step, which checks the
  // heights the index names, never sees one; a payload's weight is its parent's when newPayload ran. The fork choice
  // that moves the head to it re-derives it from the parent's weight as it is then.
  it should "have the weights of the blocks a fork choice moves the head to re-derived from their parents' (B-126)" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      val (forty, fortyOne) = (blocks(39), blocks(40))
      Seq(forty, fortyOne).foreach(block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe
          PayloadStatus.Valid
      )
      val held = on.reader.getChainWeightByHash(chain.last.header.hash).get
      on.reader.getChainWeightByHash(fortyOne.header.hash) shouldBe Some(
        held
          .increase(forty.header)
          .increase(
            fortyOne.header
          )
      )
      // a repair rewrites the held block's weight after the payloads took theirs from it
      val repaired = ChainWeight.totalDifficultyOnly(held.totalDifficulty.value + 1000)
      on.storages.chainWeightStorage.put(chain.last.header.hash.value, repaired).commit()

      engine
        .forkchoiceUpdated(
          ForkChoiceState(fortyOne.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
          None
        )
        .unsafeRunSync()
        .map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)

      on.holds(fortyOne.header, chain :+ forty :+ fortyOne)
      on.reader.getChainWeightByHash(forty.header.hash) shouldBe Some(repaired.increase(forty.header))
      on.reader.getChainWeightByHash(fortyOne.header.hash) shouldBe Some(
        repaired.increase(forty.header).increase(fortyOne.header)
      )
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  it should "be executed on a block behind the held one, as a side branch, and answer ACCEPTED on a parent it does not know" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(40)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      def newPayload(block: Block) =
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      // a sibling of the held block, on its parent, whose state the records hold
      val side = siblingOf(chain.last)
      val status = newPayload(side)
      withClue(status.validationError.getOrElse(""))(status.status shouldBe PayloadStatus.Valid)
      // its state is held: a payload on it executes, through its layer and the records that lead to its parent
      val onSide = blocks(40).pipe(b => b.copy(header = b.header.copy(parentHash = side.header.hash)))
      val next = newPayload(onSide)
      withClue(next.validationError.getOrElse(""))(next.status shouldBe PayloadStatus.Valid)
      on.reader.getCanonicalHashByNumber(side.header.number.value).map(_.value) shouldBe Some(
        chain.last.header.hash.value
      )
      on.holds(chain.last.header, chain)
      // a payload whose parent is not known: nothing executed, stored by its hash
      val orphan = blocks(41)
      newPayload(orphan).status shouldBe PayloadStatus.Accepted
      an[StateUnavailable] should be thrownBy on.pathState.view(refOf(orphan.header))
      on.holds(chain.last.header, chain)
      // a payload whose parent was executed and whose layer is not held any more: ACCEPTED, stored by its hash, and
      // nothing executed (its parent's state is executed again by whoever needs it, part 3)
      on.writer.dropForwardLayer(side.header.hash.value)
      val afterDrop = blocks(40).pipe(b =>
        b.copy(header = b.header.copy(parentHash = side.header.hash, extraData = ByteString("again".getBytes)))
      )
      newPayload(afterDrop).status shouldBe PayloadStatus.Accepted
      on.reader.getBlockHeaderByHash(afterDrop.header.hash) shouldBe Some(afterDrop.header)
      on.reader.getReceiptsByHash(afterDrop.header.hash) shouldBe None
      on.holds(chain.last.header, chain)
    }

  // C4d part 3 (T161, T169, T156): the stored blocks of a head whose state is no longer held are executed again, oldest
  // first, apart, on the recovery's own thread; the head is moved by the next fork choice, as for any executed payload.
  private def recoveringEngine(
      on: Node,
      recovery: StateRecovery,
      escalation: Option[com.chipprbots.ethereum.blockchain.sync.EscalationWatch] = None,
      choices: Option[ForkChoiceManager] = None,
      recoveryWait: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.Duration.Zero
  ) =
    val engine = on.engine(
      () => on.pathState.anchor.map(_.hash),
      choices = choices.getOrElse(on.node.forkChoiceManager),
      recovery = Some(recovery),
      escalation = escalation,
      recoveryWait = recoveryWait
    )
    given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
    (
      (block: Block) => engine.newPayload(payloadOf(block)).unsafeRunSync(),
      (head: Block) =>
        engine
          .forkchoiceUpdated(
            ForkChoiceState(head.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
            None
          )
          .unsafeRunSync()
    )

  private def statusOf(answer: Either[String, ForkchoiceUpdatedResponse]): Any =
    answer.map(_.payloadStatus.status).fold(identity, identity)

  "A state that is no longer held" should "be had again by executing its stored blocks, oldest first, on the recovery's thread, when a fork choice names a head above them" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 8)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val (forty, fortyOne) = (blocks(39), blocks(40))
      Seq(forty, fortyOne).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      // their layers go, as a restart takes them
      Seq(fortyOne, forty).foreach(block => on.writer.dropForwardLayer(block.header.hash.value))
      on.pathState.stateAvailable(refOf(fortyOne.header)) shouldBe false
      // the fork choice is answered SYNCING, and moves nothing; the two blocks are executed again
      val before = on.everything
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(2))
      recovery.executedBlocks shouldBe Seq(BigInt(40), BigInt(41))
      recovery.threads shouldBe Set(StateRecovery.ThreadName)
      on.holds(chain.last.header, chain)
      // the state is held again, beside the disk's, and the next fork choice follows the head
      on.pathState.stateAvailable(refOf(fortyOne.header)) shouldBe true
      on.everything.keySet shouldBe before.keySet
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Valid
      on.holds(fortyOne.header, chain :+ forty :+ fortyOne)
      on.source.offTheLock.toArray.toSeq shouldBe empty
      // a head whose state is held asks for nothing
      recovery.requestFor(fortyOne.header.hash.value, null, "a test").outcome.get() shouldBe
        StateRecovery.Outcome.AlreadyHeld
    }

  it should "be had again for a payload ACCEPTED on a parent whose state is not held, which a fork choice then follows" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 8)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val (forty, fortyOne, fortyTwo) = (blocks(39), blocks(40), blocks(41))
      newPayload(forty).status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      // its parent was executed and its state is not held: ACCEPTED, and the two are executed again, apart
      newPayload(fortyOne).status shouldBe PayloadStatus.Accepted
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(2))
      // each validated in full, the one executed before too
      recovery.validated shouldBe Seq((BigInt(40), false), (BigInt(41), false))
      // what newPayload keeps of an executed payload is kept of the one executed again: receipts, chain weight
      on.reader.getReceiptsByHash(fortyOne.header.hash) should not be empty
      on.reader.getChainWeightByHash(fortyOne.header.hash) should not be empty
      on.reader.getCanonicalHashByNumber(fortyOne.header.number.value) shouldBe None
      // a payload on it now executes, and a fork choice follows the head
      newPayload(fortyTwo).status shouldBe PayloadStatus.Valid
      statusOf(choose(fortyTwo)) shouldBe PayloadStatus.Valid
      on.holds(fortyTwo.header, chain :+ forty :+ fortyOne :+ fortyTwo)
      // a payload whose parent is not known asks for nothing
      newPayload(blocks(43)).status shouldBe PayloadStatus.Accepted
      recovery.tickets.size shouldBe 1
    }

  it should "be had again for a fork choice whose head was stored and never executed, on a parent that is stored" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      // a node that recovers nothing kept block 41 ACCEPTED, on block 40 whose layer went: stored, never executed
      val plain = on.engine(() => on.pathState.anchor.map(_.hash))
      def plainPayload(block: Block) =
        plain.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      val (forty, fortyOne) = (blocks(39), blocks(40))
      plainPayload(forty).status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      plainPayload(fortyOne).status shouldBe PayloadStatus.Accepted
      on.reader.getReceiptsByHash(fortyOne.header.hash) shouldBe None
      // the fork choice to it is SYNCING, and has the two executed again; the next is followed
      val recovery = new on.Recovery(maxBlocks = 8)
      val (_, choose) = recoveringEngine(on, recovery)
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(2))
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Valid
      on.holds(fortyOne.header, chain :+ forty :+ fortyOne)
    }

  it should "mark a block never executed before that fails invalid, with what stands on it, and execute nothing above it" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 8)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val forty = blocks(39)
      newPayload(forty).status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      // a block whose header names another state than its execution leaves, on a parent whose state is not held:
      // ACCEPTED, as it cannot be judged yet; and one on it
      val bad = blocks(40).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      val onBad = blocks(41).pipe(b => b.copy(header = b.header.copy(parentHash = bad.header.hash)))
      newPayload(bad).status shouldBe PayloadStatus.Accepted
      recovery.outcomes.head shouldBe a[StateRecovery.Outcome.Invalid]
      // its parent is invalid now: so is it, at once
      newPayload(onBad).status shouldBe PayloadStatus.Invalid
      // executed again: block 40 holds, and the bad block is invalid with block 40 its latest valid block
      val chosen = choose(bad).toOption.get.payloadStatus
      chosen.status shouldBe PayloadStatus.Invalid
      chosen.latestValidHash shouldBe Some(forty.header.hash.value)
      choose(onBad).toOption.get.payloadStatus.status shouldBe PayloadStatus.Invalid
      recovery.executedBlocks.count(_ == BigInt(41)) shouldBe 1
      on.reader.getBlockHeaderByHash(bad.header.hash) shouldBe None
      on.pathState.stateAvailable(refOf(forty.header)) shouldBe true
      on.holds(chain.last.header, chain)
    }

  it should "not mark invalid a block executed before that fails now: the fault is the node's" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val forty = blocks(39)
      val recovery = new on.Recovery(
        maxBlocks = 8,
        fails = block =>
          Option.when(block.header.hash == forty.header.hash)(
            BlockExecutionError.ValidationAfterExecError("a disk that returns another state")
          )
      )
      val (newPayload, choose) = recoveringEngine(on, recovery)
      // executed, VALID, and its layer gone; then it fails when it is executed again
      on.engine(() => on.pathState.anchor.map(_.hash))
        .newPayload(payloadOf(forty))
        .unsafeRunSync()(using
          cats.effect.unsafe.IORuntime.global
        )
        .status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      newPayload(blocks(40)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes.head shouldBe a[StateRecovery.Outcome.LocalFault]
      statusOf(choose(forty)) shouldBe PayloadStatus.Syncing
      on.reader.getBlockHeaderByHash(forty.header.hash) shouldBe Some(forty.header)
    }

  it should "mark the head's chain invalid above a block it rejects, after a restart that remembers no payload of theirs" taggedAs
    (UnitTest, ConsensusTest) in {
      val first = new Node
      val chain = blocks.take(39)
      chain.foreach(first.imports)
      val plain = first.engine(() => first.pathState.anchor.map(_.hash))
      def plainPayload(block: Block) =
        plain.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      val forty = blocks(39)
      val bad = blocks(40).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      val onBad = blocks(41).pipe(b => b.copy(header = b.header.copy(parentHash = bad.header.hash)))
      plainPayload(forty).status shouldBe PayloadStatus.Valid
      first.writer.dropForwardLayer(forty.header.hash.value)
      Seq(bad, onBad).foreach(block => plainPayload(block).status shouldBe PayloadStatus.Accepted)
      // started again: no layer is held, and no payload is remembered
      val again = new Node(opened = Some(first.source))
      val recovery = new again.Recovery(maxBlocks = 8)
      val (_, choose) = recoveringEngine(again, recovery)
      statusOf(choose(onBad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.head shouldBe a[StateRecovery.Outcome.Invalid]
      // the head is INVALID, with the bad block's parent its latest valid block, and so is the bad block
      Seq(onBad, bad).foreach { block =>
        val chosen = choose(block).toOption.get.payloadStatus
        chosen.status shouldBe PayloadStatus.Invalid
        chosen.latestValidHash shouldBe Some(forty.header.hash.value)
        again.reader.getBlockHeaderByHash(block.header.hash) shouldBe None
      }
      again.holds(chain.last.header, chain)
    }

  it should "go on past a block whose state a fork choice put behind the anchor while it was being had again" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val plain = on.engine(() => on.pathState.anchor.map(_.hash))
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      def plainPayload(block: Block) = plain.newPayload(payloadOf(block)).unsafeRunSync()
      val (forty, fortyOne, fortyTwo) = (blocks(39), blocks(40), blocks(41))
      plainPayload(forty).status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      plainPayload(fortyOne).status shouldBe PayloadStatus.Accepted
      // once block 41 is executed again (its receipts kept, as the sink keeps them), a payload on it and a fork choice to
      // that move the head past it: its layer is promoted, and its state is behind the anchor
      val moved = new java.util.concurrent.atomic.AtomicReference[Any]("not yet")
      val recovery = new on.Recovery(
        maxBlocks = 8,
        after = (block, receipts) =>
          if block.header.hash == fortyOne.header.hash then
            on.writer.storeReceipts(block.header.hash, receipts).commit()
            plainPayload(fortyTwo)
            moved.set(
              statusOf(
                plain
                  .forkchoiceUpdated(
                    ForkChoiceState(fortyTwo.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
                    None
                  )
                  .unsafeRunSync()
              )
            )
      )
      val sink = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
      recovery
        .requestFor(fortyOne.header.hash.value, sink, "a test")
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe
        StateRecovery.Outcome.Recovered(2)
      moved.get shouldBe PayloadStatus.Valid
      on.holds(fortyTwo.header, chain :+ forty :+ fortyOne :+ fortyTwo)
    }

  it should "find a block never executed whose requests are not those its header commits to invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      // block 45 is the chain's first with a requests hash (Prague)
      val chain = blocks.take(44)
      chain.foreach(on.imports)
      val prague = blocks(44)
      val tampered = prague.header.extraFields match
        case fields: com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostPrague =>
          prague.copy(header =
            prague.header.copy(extraFields = fields.copy(requestsHash = ByteString(Array.fill[Byte](32)(1))))
          )
        case other => fail(s"block 45 is not a Prague block: $other")
      // stored as a payload whose parent was not known is, and named by a fork choice
      on.writer.storeBlockByHashOnly(tampered).commit()
      val recovery = new on.Recovery(maxBlocks = 8)
      val (_, choose) = recoveringEngine(on, recovery)
      statusOf(choose(tampered)) shouldBe PayloadStatus.Syncing
      recovery.outcomes match
        case Seq(StateRecovery.Outcome.Invalid(block, reason)) =>
          block shouldBe refOf(tampered.header)
          reason should include("INVALID_REQUESTS")
        case other => fail(s"not rejected: $other")
      val chosen = choose(tampered).toOption.get.payloadStatus
      chosen.status shouldBe PayloadStatus.Invalid
      chosen.latestValidHash shouldBe Some(chain.last.header.hash.value)
      on.holds(chain.last.header, chain)
    }

  it should "have a side block's state again on a fork behind the anchor, which a fork choice then moves across to" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(40)
      chain.foreach(on.imports)
      val side = siblingOf(chain.last)
      on.engine(() => on.pathState.anchor.map(_.hash))
        .newPayload(payloadOf(side))
        .unsafeRunSync()(using
          cats.effect.unsafe.IORuntime.global
        )
        .status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(side.header.hash.value)
      val recovery = new on.Recovery(maxBlocks = 8)
      val (_, choose) = recoveringEngine(on, recovery)
      statusOf(choose(side)) shouldBe PayloadStatus.Syncing
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(1))
      statusOf(choose(side)) shouldBe PayloadStatus.Valid
      on.holds(side.header, chain.init :+ side)
    }

  // spec 018 C5a part 6: the Engine API tells the escalation's watch how each recovery a fork choice asked for ended.
  it should "count each fork choice that names a head it cannot move to for a fault of its own, and say when the count is reached" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
      val on = new Node
      blocks.take(39).foreach(on.imports)
      val told = new java.util.concurrent.LinkedBlockingQueue[EscalationKind]()
      val said = new java.util.concurrent.LinkedBlockingQueue[String]()
      // two refused fork choices in a row, whatever the time between them
      val watch = new EscalationWatch(
        new EscalationTrigger(refusals = 2),
        () => System.currentTimeMillis(),
        kind => told.put(kind),
        (_, why) => said.put(why)
      )
      // a block executed before fails now: the fault is the node's, never the block's
      val (forty, fortyOne) = (blocks(39), blocks(40))
      val recovery = new on.Recovery(
        maxBlocks = 1,
        fails = block =>
          Option.when(block.header.hash == forty.header.hash)(
            BlockExecutionError.ValidationAfterExecError("a disk that returns another state")
          )
      )
      val (newPayload, choose) = recoveringEngine(on, recovery, Some(watch))
      Seq(forty, fortyOne).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      Seq(fortyOne, forty).foreach(block => on.writer.dropForwardLayer(block.header.hash.value))

      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.LocalFault]
      withClue("the first refusal waits: ")(told.isEmpty shouldBe true)

      // a fork choice the node follows ends the run: the refusal after it is the first of a new one
      statusOf(choose(blocks(38))) shouldBe PayloadStatus.Valid
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      withClue("after a head that was followed: ")(told.isEmpty shouldBe true)
      // and so does one that names an ancestor of the head, which the head is moved back to (B-1177)
      statusOf(choose(blocks(37))) shouldBe PayloadStatus.Valid
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      withClue("after an ancestor of the head was named: ")(told.isEmpty shouldBe true)

      // named again, inside the recovery's cool-down: it ends at once as it ended, and counts as a fork choice refused
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      told.poll(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe EscalationKind.LocalFault
      Option(said.poll(60, java.util.concurrent.TimeUnit.SECONDS)).getOrElse("") should include("a fault of this node")
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      told.poll(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe EscalationKind.LocalFault
      withClue("said once for the run: ")(said.isEmpty shouldBe true)
    }

  // T358 (B-1149)
  it should "answer SYNCING while an archive waits for its operator, and end the wait with a head it follows" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.blockchain.sync.ArchiveHolds
      import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      import com.chipprbots.ethereum.db.storage.AppStateStorage
      val on = new Node
      blocks.take(39).foreach(on.imports)
      val holds = new ArchiveHolds(
        new AppStateStorage(EphemDataSource()),
        None,
        hash => blocks.find(_.header.hash.value == hash).map(_.header.number.value),
        () => System.currentTimeMillis(),
        _ => (),
        _ => (),
        chain = new ArchiveHolds.Chain:
          def headNumber(): BigInt = on.reader.getBestBlockNumber
          def hashAt(number: BigInt): Option[ByteString] = on.reader.getCanonicalHashByNumber(number).map(_.value)
          def headWeight(): Option[BigInt] = None
      )
      val handedOn = new java.util.concurrent.atomic.AtomicInteger(0)
      val told = new java.util.concurrent.LinkedBlockingQueue[Boolean]()
      val watch = new EscalationWatch(
        new EscalationTrigger(refusals = 1),
        () => System.currentTimeMillis(),
        _ => (),
        (_, _) => (),
        request =>
          if holds.onVerdict(request) then handedOn.incrementAndGet(): Unit
          told.put(true)
        ,
        holds.over
      )
      val (forty, fortyOne) = (blocks(39), blocks(40))
      val failing = new java.util.concurrent.atomic.AtomicBoolean(true)
      def recovering() = new on.Recovery(
        maxBlocks = 1,
        fails = block =>
          Option.when(failing.get && block.header.hash == forty.header.hash)(
            BlockExecutionError.ValidationAfterExecError("a disk that returns another state")
          )
      )
      val (newPayload, choose) = recoveringEngine(on, recovering(), Some(watch))
      Seq(forty, fortyOne).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      Seq(fortyOne, forty).foreach(block => on.writer.dropForwardLayer(block.header.hash.value))
      (1 to 3).foreach { _ =>
        statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
        told.poll(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
        holds.held.map(_.branch.hash) shouldBe Some(fortyOne.header.hash.value)
      }
      handedOn.get shouldBe 0
      // beacon B1: VALID, and no move toward the head that is refused: the head itself, and an ancestor of it (which
      // the head is moved back to, B-1177)
      Seq(38, 36).foreach { at =>
        statusOf(choose(blocks(at))) shouldBe PayloadStatus.Valid
        holds.held.map(_.branch.hash) shouldBe Some(fortyOne.header.hash.value)
      }
      // the fault mends: another recovery over the same datadir brings the head, which a fork choice then sets
      failing.set(false)
      val mended = recovering()
      val (_, chooseAgain) = recoveringEngine(on, mended, Some(watch))
      if statusOf(chooseAgain(fortyOne)) == PayloadStatus.Syncing then
        mended.outcomes
        statusOf(chooseAgain(fortyOne)) shouldBe PayloadStatus.Valid
      holds.held shouldBe None
      handedOn.get shouldBe 0
    }

  // B-1149 (beacon): the recovery the fork choice asks for ends TooLong, which is a verdict at once; it covers one block
  // here. Asked with and without the attributes of a payload
  it should "hold an archive at a head it cannot reach, and build no payload on it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val archive = new ArchiveAndASideChain(sideBlocks = 21)
    import archive.*
    Seq(false, true).foreach { attributes =>
      val answer = choose(head, attributes)
      (answer.payloadStatus.status, answer.payloadId) shouldBe ((PayloadStatus.Syncing, None))
      heldAt shouldBe Some(
        (com.chipprbots.ethereum.db.storage.pathstate.EscalationKind.Unreachable, head.header.hash.value)
      )
    }
    // its own head named again, and an ancestor of it, both below the head it refused: VALID, and it waits on
    Seq(38, 36).foreach { at =>
      choose(blocks(at), attributes = false).payloadStatus.status shouldBe PayloadStatus.Valid
      holds.held should not be empty
    }
    // a head like any other to build on (B-1177)
    val answer = choose(blocks(36), attributes = true)
    answer.payloadStatus.status shouldBe PayloadStatus.Valid
    answer.payloadId should not be empty
    holds.held should not be empty
    handedOn.isEmpty shouldBe true
    // moved back to that ancestor, which is where the consensus client has the head (B-1177)
    on.reader.getBestBlockNumber shouldBe BigInt(37)
    // what the consensus client is told of the sync meanwhile
    holds.syncing.map(status => (status.currentBlock, status.highestBlock)) shouldBe Some((BigInt(37), BigInt(41)))
  }

  // the consensus client is back on the chain this node is on, which goes higher than the one it could not reach
  it should "end the wait when its own head is named again, above every head it refused" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val archive = new ArchiveAndASideChain(sideBlocks = 10)
    import archive.*
    choose(head, attributes = false).payloadStatus.status shouldBe PayloadStatus.Syncing
    heldAt shouldBe Some(
      (com.chipprbots.ethereum.db.storage.pathstate.EscalationKind.Unreachable, head.header.hash.value)
    )
    // an ancestor of its head, though it is above the refused one, sets nothing: no fork choice set the head yet
    choose(blocks(36), attributes = false).payloadStatus.status shouldBe PayloadStatus.Valid
    holds.held should not be empty
    choose(blocks(38), attributes = false).payloadStatus.status shouldBe PayloadStatus.Valid
    holds.held shouldBe None
    handedOn.isEmpty shouldBe true
    on.reader.getBestBlockNumber shouldBe BigInt(39)
  }

  /** An archive at block 39 that keeps the records of 8 blocks, and a stored chain that leaves it at block 20. */
  private class ArchiveAndASideChain(sideBlocks: Int):
    import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
    val on = new Node(tuned =
      config =>
        config.copy(
          pruning = config.pruning.copy(mode = StateConfig.Mode.Archive, history = 8),
          archiveRecordBlocks = 8
        )
    )
    blocks.take(39).foreach(on.imports)
    val handedOn = new java.util.concurrent.ConcurrentLinkedQueue[EscalationWatch.Request]()
    on.node.escalationRequests.set(request => handedOn.add(request): Unit)
    val holds = on.node.archiveHolds.get
    private val side = (0 until sideBlocks).foldLeft(Vector(blocks(19))) { (made, _) =>
      val parent = made.last
      made :+ parent.copy(header =
        parent.header.copy(
          parentHash = parent.header.hash,
          number = parent.header.number + 1,
          extraData = ByteString("side".getBytes)
        )
      )
    }
    side.tail.foreach(block => on.writer.storeBlockByHashOnly(block).commit())
    val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 1)
    val engine: EngineApiService = on.engine(
      () => on.pathState.anchor.map(_.hash),
      recovery = Some(recovery),
      escalation = on.node.escalationWatch
    )
    given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
    def choose(head: Block, attributes: Boolean): ForkchoiceUpdatedResponse = engine
      .forkchoiceUpdated(
        ForkChoiceState(head.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
        Option.when(attributes)(
          com.chipprbots.ethereum.consensus.engine.PayloadAttributes(
            timestamp = head.header.unixTimestamp.toLong + 12,
            prevRandao = ByteString(new Array[Byte](32)),
            suggestedFeeRecipient = com.chipprbots.ethereum.domain.Address(0)
          )
        )
      )
      .unsafeRunSync()
      .toOption
      .get
    val head: Block = side.last

    /** What it waits at, once the recovery has ended: the watch is told on the recovery's thread. */
    def heldAt: Option[(com.chipprbots.ethereum.db.storage.pathstate.EscalationKind, ByteString)] =
      recovery.outcomes
      val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
      while holds.held.isEmpty && System.nanoTime() < deadline do Thread.onSpinWait()
      holds.held.map(hold => (hold.kind, hold.branch.hash))

  it should "execute nothing for a chain longer than it covers, a missing body, or a head below no held state, and not try such a head again at once" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val sink = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit =
          fail(s"block ${block.number} rejected")
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      Seq(blocks(39), blocks(40)).foreach { block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
        on.writer.dropForwardLayer(block.header.hash.value)
      }
      val head = blocks(40).header.hash.value
      def outcomeOf(recovery: on.Recovery): StateRecovery.Outcome =
        recovery.requestFor(head, sink, "a test").outcome.get(60, java.util.concurrent.TimeUnit.SECONDS)
      // two blocks have no state held, and it covers one
      val short = new on.Recovery(maxBlocks = 1)
      val tooLong = outcomeOf(short)
      tooLong shouldBe a[StateRecovery.Outcome.TooLong]
      short.executedBlocks shouldBe empty
      // asked again within the cool-down: the answer it had, and nothing walked again
      (outcomeOf(short) should be).theSameInstanceAs(tooLong)
      short.inFlight shouldBe 0
      // the header of a block on the way is not stored
      val missing = unknownHash(7)
      new on.Recovery(maxBlocks = 8).requestFor(missing, sink, "a test").outcome.get() shouldBe
        StateRecovery.Outcome.MissingHeader(missing)
      // nor the body of block 40: nothing is executed, not even block 40's
      on.storages.blockBodiesStorage.remove(blocks(39).header.hash.value).commit()
      val noBody = new on.Recovery(maxBlocks = 8)
      outcomeOf(noBody) shouldBe StateRecovery.Outcome.MissingBody(refOf(blocks(39).header))
      noBody.executedBlocks shouldBe empty
      on.holds(chain.last.header, chain)
    }

  it should "stop at a block whose state was not kept, and execute nothing above it" taggedAs
    (UnitTest, ConsensusTest) in {
      // no layer is kept: each is more than a layer may hold
      val on = new Node(overlay = _.copy(maxLayerBytes = 1))
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 8)
      val (newPayload, _) = recoveringEngine(on, recovery)
      // block 40 is executed, VALID, and not kept; block 41 on it is ACCEPTED, and recovered
      newPayload(blocks(39)).status shouldBe PayloadStatus.Valid
      on.pathState.stateAvailable(refOf(blocks(39).header)) shouldBe false
      newPayload(blocks(40)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.NotKept(refOf(blocks(39).header)))
      recovery.executedBlocks shouldBe Seq(BigInt(40))
    }

  it should "run one recovery per head, queue a few, answer Busy beyond them, and end those waiting when it closes" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      Seq(blocks(39), blocks(40)).foreach { block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
        on.writer.dropForwardLayer(block.header.hash.value)
      }
      val entered = new java.util.concurrent.CountDownLatch(1)
      val release = new java.util.concurrent.CountDownLatch(1)
      val recovery = new on.Recovery(
        maxBlocks = 8,
        fails = _ =>
          entered.countDown()
          release.await(60, java.util.concurrent.TimeUnit.SECONDS)
          None
      )
      val delivered = new java.util.concurrent.atomic.AtomicInteger(0)
      val sink = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit =
          delivered.incrementAndGet()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = ()
      val head = blocks(40).header.hash.value
      val running = recovery.requestFor(head, sink, "a test")
      entered.await(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      // the same head again: the recovery under way
      (recovery.requestFor(head, sink, "again") should be).theSameInstanceAs(running)
      // three more payloads' heads wait, and a fourth is not taken: the last place is a fork choice's (C4d part 4)
      val payloads = (1 until StateRecovery.QueueSize).map(n => recovery.requestFor(unknownHash(n), sink, "a test"))
      recovery.requestFor(unknownHash(99), sink, "a test").outcome.get() shouldBe StateRecovery.Outcome.Busy
      val choice =
        recovery.requestFor(unknownHash(98), sink, "a test", StateRecovery.Authority.ForkChoice)
      // and beyond it, nothing is taken
      recovery
        .requestFor(unknownHash(97), sink, "a test", StateRecovery.Authority.ForkChoice)
        .outcome
        .get() shouldBe StateRecovery.Outcome.Busy
      val waiting = payloads :+ choice
      recovery.inFlight shouldBe 1 + StateRecovery.QueueSize
      // closing ends those waiting, and the one under way after its block: block 41 is not executed
      val closing = new Thread(() => recovery.close())
      closing.start()
      waiting.foreach(_.outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Closed)
      release.countDown()
      closing.join(60000)
      running.outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Closed
      recovery.executedBlocks shouldBe Seq(BigInt(40))
      // and nothing of the block it finished was written: the data source closes after it
      delivered.get shouldBe 0
      recovery.requestFor(head, sink, "after").outcome.get() shouldBe StateRecovery.Outcome.Closed
      recovery.inFlight shouldBe 0
    }

  // B-307 (beacon, review of C5a part 7b): before the state is cleared for a sync from scratch
  it should "be reset around a clear: those waiting are ended, the one under way ends after its block, and it takes recoveries again" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(39).foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      Seq(blocks(39), blocks(40)).foreach { block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
        on.writer.dropForwardLayer(block.header.hash.value)
      }
      val entered = new java.util.concurrent.CountDownLatch(1)
      val release = new java.util.concurrent.CountDownLatch(1)
      val recovery = new on.Recovery(
        maxBlocks = 8,
        fails = _ =>
          entered.countDown()
          release.await(60, java.util.concurrent.TimeUnit.SECONDS)
          None
      )
      val sink = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = ()
      val head = blocks(40).header.hash.value
      val running = recovery.requestFor(head, sink, "a test")
      entered.await(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      val waiting = recovery.requestFor(unknownHash(1), sink, "a test")

      // the one under way does not end in the time given: nothing is run, and recoveries are taken as before
      var ran = 0
      recovery.reset(scala.concurrent.duration.DurationInt(200).millis)(ran += 1) shouldBe false
      ran shouldBe 0
      // those that waited were ended all the same
      waiting.outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Closed
      recovery.isClosed shouldBe false

      // with the time it needs: what is run inside sees no recovery running, and one asked for meanwhile is refused
      val inside = new java.util.concurrent.atomic.AtomicReference[(Int, StateRecovery.Outcome)]()
      val resetting = new Thread(() =>
        recovery.reset() {
          ran += 1
          inside.set((recovery.inFlight, recovery.requestFor(unknownHash(2), sink, "meanwhile").outcome.get()))
        }: Unit
      )
      resetting.start()
      // The recovery under way is released only once the reset has begun. Released before it, the recovery goes on to
      // block 41 and ends as recovered, which a slow machine showed (CI, 2026-11-16).
      val begun = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60)
      while !recovery.isResetting && System.nanoTime() < begun do Thread.onSpinWait()
      recovery.isResetting shouldBe true
      release.countDown()
      resetting.join(60000)
      running.outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Closed
      ran shouldBe 1
      inside.get() shouldBe ((0, StateRecovery.Outcome.Closed))
      // block 41 was not executed: the recovery ended after the block it was on
      recovery.executedBlocks shouldBe Seq(BigInt(40))
      // and it is not stopped: the same head is recovered now
      recovery.isClosed shouldBe false
      recovery.requestFor(head, sink, "after").outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) should not be
        StateRecovery.Outcome.Closed
    }

  it should "forget, at a reset, the heads whose recovery failed" taggedAs (UnitTest, ConsensusTest) in {
    val on = new Node
    blocks.take(39).foreach(on.imports)
    val recovery = new on.Recovery(maxBlocks = 8)
    val sink = new StateRecovery.Sink:
      def executed(
          block: Block,
          receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
          accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
      ): Unit = ()
      def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = ()
    // a head whose header is not stored yet: its recovery fails
    val head = blocks(40).header.hash.value
    recovery.requestFor(head, sink, "a test").outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe
      a[StateRecovery.Outcome.MissingHeader]
    // its blocks arrive; inside the cool-down the head is answered as it ended, without a look
    val engine = on.engine(() => on.pathState.anchor.map(_.hash))
    Seq(blocks(39), blocks(40)).foreach { block =>
      engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      on.writer.dropForwardLayer(block.header.hash.value)
    }
    recovery.requestFor(head, sink, "again").outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe
      a[StateRecovery.Outcome.MissingHeader]
    recovery.reset()(()) shouldBe true
    // after the reset it is looked at again, and recovered
    recovery.requestFor(head, sink, "after the reset").outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe
      a[StateRecovery.Outcome.Recovered]
  }

  it should "execute no further block once it is stopping, after the one it finished" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      Seq(blocks(39), blocks(40)).foreach { block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
        on.writer.dropForwardLayer(block.header.hash.value)
      }
      val recovery = new on.Recovery(maxBlocks = 8)
      // the node begins to stop once block 40 is kept, before block 41 is begun
      val sink = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit =
          new Thread(() => recovery.close()).start()
          val until = System.nanoTime() + 60_000_000_000L
          while !recovery.isClosed && System.nanoTime() < until do Thread.onSpinWait()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
      recovery
        .requestFor(blocks(40).header.hash.value, sink, "a test")
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe
        StateRecovery.Outcome.Closed
      recovery.executedBlocks shouldBe Seq(BigInt(40))
    }

  // Spec 023 S5b-3 (vault V2): a block executed again as the fence's drain begins keeps what any executed block keeps,
  // with its layer: a layer without its receipts and chain weight is walked as held and never executed again.
  it should "keep, when the fence drains it, what the block it just executed keeps, and end Closed" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val trigger = new java.util.concurrent.atomic.AtomicReference[Block => Unit](_ => ())
      val recovery = new on.Recovery(maxBlocks = 8, after = (block, _) => trigger.get()(block))
      val (newPayload, _) = recoveringEngine(on, recovery)
      val (forty, fortyOne) = (blocks(39), blocks(40))
      newPayload(forty).status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      val drained = new java.util.concurrent.atomic.AtomicReference[scala.concurrent.Future[Unit]]()
      // the drain begins once block 41, never executed before, is executed, before the recovery looks at it
      trigger.set { block =>
        if block.header.number.value == 41 then
          recovery.refuseNew()
          drained.set(
            recovery
              .drain(scala.concurrent.duration.Duration(60, "seconds"))
              .unsafeToFuture()(using cats.effect.unsafe.IORuntime.global)
          )
          val until = System.nanoTime() + 60_000_000_000L
          while !recovery.isClosed && System.nanoTime() < until do Thread.onSpinWait()
      }
      on.reader.getReceiptsByHash(fortyOne.header.hash) shouldBe None
      newPayload(fortyOne).status shouldBe PayloadStatus.Accepted
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Closed)
      scala.concurrent.Await.result(drained.get, scala.concurrent.duration.Duration(60, "seconds"))
      recovery.executedBlocks shouldBe Seq(BigInt(40), BigInt(41))
      // its layer is kept, and with it what an executed block keeps
      on.pathState.stateAvailable(refOf(fortyOne.header)) shouldBe true
      on.reader.getReceiptsByHash(fortyOne.header.hash) shouldBe defined
      on.reader.getChainWeightByHash(fortyOne.header.hash) shouldBe defined
      recovery.reopen()
    }

  // Spec 023 S5b-3 (vault V1): the move of the head an adoption begins with, refused because the fence drains the
  // recovery, is Closed: no verdict on the branch, no cool-down, nothing moved back. Reopened, the next fork choice
  // adopts the branch.
  it should "end an adoption whose move the fence's drain refuses as Closed, with nothing remembered against it" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node(overlay = _.copy(maxForwardLayers = 3))
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, _) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 44) // blocks 40 to 44: 40 to 42 kept as layers, 43 not, 44 ACCEPTED
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      val tip = branch(4).header.hash.value
      val drained = new java.util.concurrent.atomic.AtomicReference[scala.concurrent.Future[Unit]]()
      def sink(drainsFirst: Boolean): StateRecovery.Sink = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
        override def requestedHead: Option[ByteString] = Some(tip)
        // read by the adoption before it moves the head: the drain begins there
        override def followedHead: Option[ByteString] =
          if drainsFirst && drained.get == null then
            recovery.refuseNew()
            drained.set(
              recovery
                .drain(scala.concurrent.duration.Duration(60, "seconds"))
                .unsafeToFuture()(using cats.effect.unsafe.IORuntime.global)
            )
            val until = System.nanoTime() + 60_000_000_000L
            while !recovery.isClosed && System.nanoTime() < until do Thread.onSpinWait()
          None
      recovery
        .requestFor(tip, sink(drainsFirst = true), "a fork choice", StateRecovery.Authority.ForkChoice)
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Closed
      scala.concurrent.Await.result(drained.get, scala.concurrent.duration.Duration(60, "seconds"))
      recovery.adoptedBlocks shouldBe empty
      on.holds(chain.last.header, chain)
      recovery.reopen()
      recovery
        .requestFor(tip, sink(drainsFirst = false), "the next fork choice", StateRecovery.Authority.ForkChoice)
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Adopted(2)
      recovery.adoptedBlocks shouldBe Seq(BigInt(43), BigInt(44))
    }

  // B-1139 (hive engine "Multiple New Payloads Extending Canonical Chain, Set Head to First Payload Received", Paris
  // and Cancun): many sibling payloads on the block whose state is held, each VALID, then a fork choice to the first,
  // whose layer the later ones pushed out. go-ethereum executes it again inside the fork choice (`SetCanonical`'s
  // `recoverAncestors`) and answers VALID; so does fukuii now, the execution on the recovery's thread and the answer
  // waiting for it, bounded. The overlay keeps four layers here, and a recovery as layers covers two blocks.
  private val waitLong = scala.concurrent.duration.FiniteDuration(60, java.util.concurrent.TimeUnit.SECONDS)

  private def siblings(of: Block, n: Int): Vector[Block] =
    Vector.tabulate(n)(i => of.copy(header = of.header.copy(extraData = ByteString(s"sibling payload $i".getBytes))))

  "A fork choice to a payload whose layer was pushed out" should "have it executed again and be answered VALID, the head moved to it" taggedAs
    (UnitTest, ConsensusTest) in {
      def scene(wait: scala.concurrent.duration.FiniteDuration) =
        val on = new Node(overlay = _.copy(maxForwardLayers = 4))
        val chain = blocks.take(39)
        chain.foreach(on.imports)
        val recovery = new on.Recovery(maxBlocks = 2)
        val (newPayload, choose) = recoveringEngine(on, recovery, recoveryWait = wait)
        // more siblings on the held block than the overlay keeps layers: each VALID, executed on the anchor
        val payloads = siblings(blocks(39), 6)
        payloads.foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
        val first = payloads.head
        // the first one's layer was pushed out by those after it, least recently used first: the block is stored with
        // its receipts, and its parent is the block whose state the disk holds
        on.pathState.stateAvailable(refOf(first.header)) shouldBe false
        on.pathState.stateAvailable(refOf(payloads.last.header)) shouldBe true
        on.reader.getReceiptsByHash(first.header.hash) should not be empty
        on.pathState.anchor shouldBe Some(refOf(chain.last.header))
        (on, chain, recovery, first, choose(first))
      // as the node answered before: no wait, SYNCING, and the recovery under way (the hive failure)
      val (_, _, before, _, unwaited) = scene(scala.concurrent.duration.Duration.Zero)
      statusOf(unwaited) shouldBe PayloadStatus.Syncing
      before.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(1))
      // with the wait: the block is executed again, on the recovery's thread, and the head moves to it at once
      val (on, chain, recovery, first, answer) = scene(waitLong)
      val status = answer.toOption.get.payloadStatus
      status.status shouldBe PayloadStatus.Valid
      status.latestValidHash shouldBe Some(first.header.hash.value)
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(1))
      recovery.executedBlocks shouldBe Seq(BigInt(40))
      recovery.threads shouldBe Set(StateRecovery.ThreadName)
      on.holds(first.header, chain :+ first)
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(first.header.hash.value)
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  it should "answer INVALID, with the parent the latest valid block, when the block executed again fails a rule of consensus" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      // a block stored with its place in the index and never executed (no receipts), on the block whose state is held,
      // whose header names another state than its execution leaves: the fork choice is planned, and finds no state
      val bad = blocks(39).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      on.writer.storeBlock(bad).commit()
      on.reader.getReceiptsByHash(bad.header.hash) shouldBe None
      val recovery = new on.Recovery(maxBlocks = 2)
      val (_, choose) = recoveringEngine(on, recovery, recoveryWait = waitLong)
      val status = choose(bad).toOption.get.payloadStatus
      status.status shouldBe PayloadStatus.Invalid
      status.latestValidHash shouldBe Some(chain.last.header.hash.value)
      status.validationError should not be empty
      recovery.outcomes.head shouldBe a[StateRecovery.Outcome.Invalid]
      // an invalid head is not the head asked for: import's follow rule and the recovery read that (B-1221)
      on.node.forkChoiceManager.getRequestedHeadBlockHash should not be Some(bad.header.hash.value)
      // nothing moved (the index entry at its height is this test's own write, and is left to it), nothing of the bad
      // block kept; the next fork choice to it is INVALID too
      on.pathState.anchor shouldBe Some(refOf(chain.last.header))
      on.reader.getBestBlockNumber shouldBe chain.last.header.number.value
      on.disk shouldBe stateOf(chain.last.header)
      on.reader.getBlockHeaderByHash(bad.header.hash) shouldBe None
      choose(bad).toOption.get.payloadStatus.status shouldBe PayloadStatus.Invalid
    }

  it should "answer SYNCING, waiting for nothing, when more blocks than a recovery as layers covers have no state" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      // the recovery, which commits the branch in place, is held at its first block until the fork choice has answered:
      // an answer that waited for it would wait the whole minute, and find it not done
      val released = new java.util.concurrent.CountDownLatch(1)
      def held(): Unit =
        val _ = released.await(60, java.util.concurrent.TimeUnit.SECONDS)
      val holding = new java.util.concurrent.atomic.AtomicBoolean(false)
      val recovery = new on.Recovery(
        maxBlocks = 1,
        after = (_, _) => if holding.get then held(),
        adopting = _ => if holding.get then held()
      )
      val (newPayload, choose) = recoveringEngine(on, recovery, recoveryWait = waitLong)
      val (forty, fortyOne) = (blocks(39), blocks(40))
      Seq(forty, fortyOne).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      Seq(fortyOne, forty).foreach(block => on.writer.dropForwardLayer(block.header.hash.value))
      recovery.recoversAsLayers(fortyOne.header.hash.value) shouldBe None
      holding.set(true)
      // two blocks, over the bound of one: SYNCING as before, answered while the recovery it asked for is still held
      statusOf(choose(fortyOne)) shouldBe PayloadStatus.Syncing
      recovery.tickets.size shouldBe 1
      recovery.tickets.peek().outcome.isDone shouldBe false
      released.countDown()
      recovery.outcomes should have size 1
    }

  it should "not move the head back to the head it names once its recovery ends, when another fork choice moved the head meanwhile" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val (a, b) = (blocks(39), siblingOf(blocks(39)))
      val executing = new java.util.concurrent.CountDownLatch(1)
      val released = new java.util.concurrent.CountDownLatch(1)
      val holding = new java.util.concurrent.atomic.AtomicBoolean(false)
      // block A's execution again is held, after it has executed, until the test has had the head moved to B
      val recovery = new on.Recovery(
        maxBlocks = 2,
        after = (block, _) =>
          if holding.get && block.header.hash == a.header.hash then
            executing.countDown()
            val _ = released.await(60, java.util.concurrent.TimeUnit.SECONDS)
      )
      val engine =
        on.engine(() => on.pathState.anchor.map(_.hash), recovery = Some(recovery), recoveryWait = waitLong)
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      def choice(head: Block) =
        engine.forkchoiceUpdated(
          ForkChoiceState(head.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
          None
        )
      Seq(a, b).foreach { block =>
        engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe PayloadStatus.Valid
      }
      on.writer.dropForwardLayer(a.header.hash.value)
      holding.set(true)
      // the fork choice to A waits for its recovery; meanwhile the consensus client names B, whose layer is held
      val first = choice(a).unsafeToFuture()
      executing.await(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      statusOf(choice(b).unsafeRunSync()) shouldBe PayloadStatus.Valid
      on.holds(b.header, chain :+ b)
      released.countDown()
      // A's state is held again, and A is no longer the head named: SYNCING, and the head stays on B
      statusOf(scala.concurrent.Await.result(first, scala.concurrent.duration.Duration(60, "seconds"))) shouldBe
        PayloadStatus.Syncing
      recovery.outcomes should have size 1
      on.holds(b.header, chain :+ b)
      on.node.forkChoiceManager.getRequestedHeadBlockHash shouldBe Some(b.header.hash.value)
    }

  it should "answer SYNCING when the execution again does not end within the wait, and VALID at the next fork choice" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val forty = blocks(39)
      val released = new java.util.concurrent.CountDownLatch(1)
      val holding = new java.util.concurrent.atomic.AtomicBoolean(false)
      val recovery = new on.Recovery(
        maxBlocks = 2,
        // the block executed again waits for the test once the fork choice has asked for it: a block slower than the
        // wait, with no clock in the test
        after = (block, _) =>
          if holding.get && block.header.hash == forty.header.hash then
            val _ = released.await(60, java.util.concurrent.TimeUnit.SECONDS)
      )
      val (newPayload, choose) =
        recoveringEngine(
          on,
          recovery,
          recoveryWait = scala.concurrent.duration.FiniteDuration(50, java.util.concurrent.TimeUnit.MILLISECONDS)
        )
      newPayload(forty).status shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(forty.header.hash.value)
      holding.set(true)
      statusOf(choose(forty)) shouldBe PayloadStatus.Syncing
      on.holds(chain.last.header, chain)
      released.countDown()
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(1))
      statusOf(choose(forty)) shouldBe PayloadStatus.Valid
      on.holds(forty.header, chain :+ forty)
      // the second fork choice found the state held: no second recovery was asked for
      recovery.tickets.size shouldBe 1
    }

  // C4d part 4 (T159): a branch longer than the forward layers may hold is committed in place for a fork choice that
  // names its head, the head moved with it; a block found invalid on the way takes the head back to the last one
  // followed. The layers are three here, and a recovery as layers covers one block.
  private def tightNode = new Node(overlay = _.copy(maxForwardLayers = 3))

  private def choiceTo(head: Block, finalized: ByteString = ForkChoiceManager.ZeroHash) =
    ForkChoiceState(head.header.hash.value, finalized, finalized)

  "A branch longer than the forward layers may hold" should "be committed in place for a fork choice to its head, and followed by the next" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 44) // blocks 40 to 44
      // 40 to 42 are kept as layers; 43 does not fit, and is VALID; 44 stands on a state that is not held: ACCEPTED,
      // and a payload's recovery keeps layers, and moves no head
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      on.pathState.stateAvailable(refOf(branch(3).header)) shouldBe false
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.TooLong]
      recovery.adoptedBlocks shouldBe empty
      on.holds(chain.last.header, chain)
      // the fork choice to 44: SYNCING; the head is moved up the layers to 42, and 43 and 44 are committed in place
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(2)
      recovery.adoptedBlocks shouldBe Seq(BigInt(43), BigInt(44))
      on.holds(branch(4).header, chain ++ branch)
      // the fork choice it followed last is not the adoption's to change: the next one confirms the head
      on.node.forkChoiceManager.getHeadBlockHash shouldBe None
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Valid
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(branch(4).header.hash.value)
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  it should "take the head back to the last one a fork choice followed when a block of it is invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      // the consensus client followed 39; then block 40 was committed in place: the adoption starts at 40
      statusOf(choose(chain.last)) shouldBe PayloadStatus.Valid
      on.imports(blocks(39))
      blocks.slice(40, 44).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid) // 41 to 44
      on.pathState.stateAvailable(refOf(blocks(43).header)) shouldBe false
      // a block on 44 whose header names another state than its execution leaves, stored and never executed
      val bad = blocks(44).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      on.writer.storeBlockByHashOnly(bad).commit()
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      recovery.adoptedBlocks shouldBe Seq(BigInt(44))
      // back at 39, the head the consensus client followed, and not at 40, where the adoption began
      on.holds(chain.last.header, chain)
      val chosen = choose(bad).toOption.get.payloadStatus
      chosen.status shouldBe PayloadStatus.Invalid
      chosen.latestValidHash shouldBe Some(blocks(43).header.hash.value)
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(chain.last.header.hash.value)
    }

  /** B-1070: what a recovery told the block topic, as (block number, as the head, made canonical, numbers removed). */
  private def toldBy(recovery: Node#Recovery): Seq[(BigInt, Boolean, Boolean, Seq[BigInt])] =
    recovery.told
      .toArray(Array.empty[com.chipprbots.ethereum.jsonrpc.NewBlockImported])
      .toSeq
      .map(e => (e.block.number.value, e.head, e.madeCanonical, e.removed.map(_.number.value)))

  // B-1070: the blocks an adoption makes canonical were told to no one, so a later reorganisation sent `logs`
  // subscribers their logs as removed, never having sent them as added. The move up the layers is told as the fork
  // choice tells one, the head last; each block committed in place as the import tells it, as the head.
  it should "tell the block topic of the blocks its adoption moves the head over and commits" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 44) // blocks 40 to 44
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      toldBy(recovery) shouldBe empty
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(2)
      on.holds(branch(4).header, chain ++ branch)
      toldBy(recovery) shouldBe Seq(
        (BigInt(40), false, true, Nil),
        (BigInt(41), false, true, Nil),
        (BigInt(42), true, true, Nil),
        (BigInt(43), true, true, Nil),
        (BigInt(44), true, true, Nil)
      )
    }

  // B-1070, B-1068: the move back after a block of the branch is found invalid takes the head down to 39, dropping the
  // blocks above it and adopting none: told with 39 as the head, canonical already, and the dropped blocks as removed
  it should "tell the block topic of the blocks its move back takes off, with the head it leaves" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      statusOf(choose(chain.last)) shouldBe PayloadStatus.Valid
      on.imports(blocks(39))
      blocks.slice(40, 44).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid) // 41 to 44
      val bad = blocks(44).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      on.writer.storeBlockByHashOnly(bad).commit()
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      on.holds(chain.last.header, chain)
      toldBy(recovery) shouldBe Seq(
        (BigInt(41), false, true, Nil),
        (BigInt(42), false, true, Nil),
        (BigInt(43), true, true, Nil),
        (BigInt(44), true, true, Nil),
        (BigInt(39), true, false, (40 to 44).map(BigInt(_)))
      )
    }

  // B-464 (beacon): a fork choice to another head that has moved the head, and not yet recorded the head it followed,
  // when the adoption finds a block invalid. The head the fork choice followed last is still the old one: moved back to
  // it, the head would leave the block the consensus client is about to be told VALID for
  it should "leave the head where a fork choice in flight moved it when a block of it is invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node(overlay = _.copy(maxForwardLayers = 8))
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val branch = blocks.slice(39, 43) // blocks 40 to 43
      val bad = blocks(43).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      // a competing 40', on 39, which the consensus client goes on to as the adoption commits 44
      val side = siblingOf(branch.head)
      val inFlight = new java.util.concurrent.atomic.AtomicBoolean(false)
      val recovery = new on.Recovery(
        maxBlocks = 1,
        fails = block =>
          Option.when(block.header.hash == bad.header.hash) {
            // the fork choice to 40', on its own thread: the head it names is recorded as asked for, and the head is
            // moved to it, and nothing more yet (ForkChoiceManager records the head it followed after the move)
            val choice = new Thread(() =>
              on.node.forkChoiceManager.notifyBeaconHead(choiceTo(side))
              on.writer.moveHeadInPlace(side.header, on.reader, forkChoice = true)
              inFlight.set(true)
            )
            choice.start()
            choice.join()
            BlockExecutionError.ValidationAfterExecError("a state root that is not the block's")
          }
      )
      val (newPayload, choose) = recoveringEngine(on, recovery)
      statusOf(choose(chain.last)) shouldBe PayloadStatus.Valid
      branch.foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(side).status shouldBe PayloadStatus.Valid
      on.writer.storeBlockByHashOnly(bad).commit()
      // 44 stands on 43, a layer: more than the one block a recovery keeps as layers, so it is committed in place
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      inFlight.get() shouldBe true
      recovery.adoptedBlocks shouldBe empty
      // the head is on 40', where the fork choice moved it, and not back on 39, the head it followed before
      on.holds(side.header, chain :+ side)
      // the fork choice records the head it followed: 40', the block the head is at
      on.node.forkChoiceManager.applyForkChoiceState(choiceTo(side)) shouldBe Right(())
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(side.header.hash.value)
      on.holds(side.header, chain :+ side)
    }

  it should "stop before its next commit when the consensus client names another head" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val branch = blocks.slice(39, 44)
      // as block 44 is about to be committed, the consensus client names 42 instead
      val recovery = new on.Recovery(
        maxBlocks = 1,
        adopting = block =>
          if block.header.hash == branch(4).header.hash then
            on.node.forkChoiceManager.notifyBeaconHead(choiceTo(branch(2)))
      )
      val (newPayload, choose) = recoveringEngine(on, recovery)
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Superseded
      // 43 was committed; 44 was validated and not committed; the head is not moved back
      recovery.adoptedBlocks shouldBe Seq(BigInt(43))
      on.holds(branch(3).header, chain ++ branch.take(4))
      // named again at once: a recovery that was superseded is no failure to wait out. 44 alone is left, on the head:
      // executed as a layer, and the next fork choice moves the head up to it
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Recovered(1)
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Valid
      on.holds(branch(4).header, chain ++ branch)
    }

  // B-490: the blocks an adoption makes canonical, by its move up the layers and by its commits in place, took their
  // weights from their parents' when they were executed, or when the adoption read the parent's weight, before the
  // commit's lock. A chain-weight repair (ChainWeightReconcile) that rewrote the canonical weights in between, and whose
  // final step checked the index and set its marker before they were canonical, would leave them their parents' old
  // ones. The adoption re-derives them, as a fork choice does (B-126).
  it should "re-derive the weights of the blocks it makes canonical from their parents' as they are then (B-490)" taggedAs
    (UnitTest, ConsensusTest) in {
      for during <- Seq(false, true) do
        withClue(if during then "repaired as block 44 is committed: " else "repaired before the fork choice: ") {
          val on = tightNode
          val chain = blocks.take(39)
          chain.foreach(on.imports)
          val base = chain.last.header
          val branch = blocks.slice(39, 44) // blocks 40 to 44
          val repaired = repairedWeightOf(on, base)
          val recovery = new on.Recovery(
            maxBlocks = 1,
            // the commit of 44, whose parent's weight the adoption has read already
            adopting = block => if during && block.header.hash == branch(4).header.hash then repairCanonical(on, base)
          )
          val (newPayload, choose) = recoveringEngine(on, recovery)
          branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
          newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
          if !during then repairCanonical(on, base)
          // the head is moved up the layers to 42 (40 to 42 made canonical), and 43 and 44 are committed in place
          statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
          recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(2)
          on.holds(branch(4).header, chain ++ branch)
          weightsOf(on, branch) shouldBe weightsOn(repaired, branch)
          // the next fork choice confirms the head, and leaves them so
          statusOf(choose(branch(4))) shouldBe PayloadStatus.Valid
          weightsOf(on, branch) shouldBe weightsOn(repaired, branch)
        }
    }

  // B-510: an exception out of a commit in place (not a fault of the state: the recovery's run takes it as this node's
  // fault) ends the adoption with the blocks it moved the head up to, and those it committed before it, canonical.
  // Their weights are re-derived all the same, once the hold is let go: the next fork choice's walk stops at them.
  it should "re-derive the weights of the blocks it made canonical when a commit in place throws (B-510)" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val base = chain.last.header
      val branch = blocks.slice(39, 44) // blocks 40 to 44
      val repaired = repairedWeightOf(on, base)
      val recovery = new on.Recovery(
        maxBlocks = 1,
        // the commit of 44, after 43's
        adopting = block =>
          if block.header.hash == branch(4).header.hash then throw new IllegalStateException("the commit of 44 fails")
      )
      val (newPayload, choose) = recoveringEngine(on, recovery)
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      repairCanonical(on, base)
      // the head is moved up the layers to 42 (40 to 42 made canonical), 43 is committed in place, and 44's commit throws
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.LocalFault]
      on.reader.getBestBlockNumber shouldBe branch(3).header.number.value
      weightsOf(on, branch.take(4)) shouldBe weightsOn(repaired, branch.take(4))
    }

  /** An attempt that holds the records above the head, open on a thread of its own until what is returned is called: an
    * adoption on another thread, as an import's reverse-then-commit is (B-294).
    */
  private def anotherAttempt(on: Node): () => Unit =
    val opened = new java.util.concurrent.CountDownLatch(1)
    val done = new java.util.concurrent.CountDownLatch(1)
    val anchor = on.pathState.anchor.get
    val thread = new Thread(() =>
      on.pathState.withRecordsHeld(anchor, on.pathState.anchor) {
        opened.countDown()
        done.await()
      }
    )
    thread.start()
    opened.await()
    () =>
      done.countDown()
      thread.join()

  // B-294 (beacon W1): while another thread's adoption holds the records, the hold is refused, asking again. No fault
  // of this node and no verdict on the branch: superseded, so that it is asked for again at once and not counted
  it should "be superseded, not failed, while another thread's adoption is open, and committed in place once it ends" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 44)
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      val release = anotherAttempt(on)
      try
        statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
        recovery.outcomes.last shouldBe StateRecovery.Outcome.Superseded
        recovery.adoptedBlocks shouldBe empty
        on.holds(chain.last.header, chain)
      finally release()
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(2)
      on.holds(branch(4).header, chain ++ branch)
    }

  // B-504 (beacon, after B-463), at the Engine API: the consensus client's fork choice to a branch longer than the
  // layers is answered SYNCING, and its adoption runs on the recovery's thread. A fork choice's move of the head up the
  // layers lands between the adoption's read of the head and its hold of the records, and the consensus client names the
  // branch still. The hold is refused as busy: the adoption ends Superseded, which is no refusal the escalation's watch
  // counts, however low its threshold; nothing of the adoption is written; and the next fork choice to the branch adopts
  // it from the head as the move left it.
  it should "answer SYNCING and count nothing when a fork choice moves the head between the adoption's read of it and its hold, and be committed in place at the next" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val branch = blocks.slice(39, 44)
      // one refusal escalates: a Superseded that was counted would be told at once
      val told = new java.util.concurrent.LinkedBlockingQueue[EscalationKind]()
      val said = new java.util.concurrent.LinkedBlockingQueue[String]()
      val watch = new EscalationWatch(
        new EscalationTrigger(refusals = 1),
        () => System.currentTimeMillis(),
        kind => told.put(kind),
        (_, why) => said.put(why)
      )
      // The adoption asks for the head the node followed after it read the head it may move back to, and before it
      // holds the records: on the recovery's thread, once armed, the fork choice's move is made then. Through the
      // writer as `ForkChoiceManager.confirmHeldHead` makes it, so that the consensus client's last fork choice, and the
      // head it names, stay the branch's
      val armed = new java.util.concurrent.atomic.AtomicBoolean(false)
      val raced = new java.util.concurrent.atomic.AtomicBoolean(false)
      val racing = new ForkChoiceManager(on.reader, on.writer):
        override def getHeadBlockHash: Option[ByteString] =
          if armed.get && Thread.currentThread.getName == StateRecovery.ThreadName && !raced.getAndSet(true) then
            on.writer.moveHeadInPlace(branch(1).header, on.reader, forkChoice = true)
          super.getHeadBlockHash
      val (newPayload, choose) = recoveringEngine(on, recovery, Some(watch), Some(racing))
      // 40 to 42 are kept as layers; 43 does not fit, and is VALID; 44 is ACCEPTED
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.TooLong]
      armed.set(true)
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Superseded
      raced.get shouldBe true
      // nothing of the adoption: the head is where the fork choice's move took it, up two layers
      recovery.adoptedBlocks shouldBe empty
      on.holds(branch(1).header, chain ++ branch.take(2))
      on.pathState.headGeneration % 2 shouldBe 0
      on.pathState.recordsHeld shouldBe false
      // the next fork choice to the branch: from 41, up to 42 and 43 and 44 committed in place. Its recovery runs on the
      // same one thread as the first, after the first's end was told to the watch
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(2)
      recovery.adoptedBlocks shouldBe Seq(BigInt(43), BigInt(44))
      on.holds(branch(4).header, chain ++ branch)
      withClue("the escalation's watch: ") {
        told.isEmpty shouldBe true
        said.isEmpty shouldBe true
      }
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  /** A branch from block 39: 40' to 44', the chain's blocks but for their extra data (before Prague a block's state
    * does not depend on its parent's hash).
    */
  private def sideFrom39: Vector[Block] =
    blocks
      .slice(39, 44)
      .foldLeft(Vector.empty[Block]) { (made, block) =>
        val parent = made.lastOption.map(_.header.hash).getOrElse(block.header.parentHash)
        made :+ block
          .copy(header = block.header.copy(parentHash = parent, extraData = ByteString("a competing head".getBytes)))
      }

  it should "be committed across a fork, and the head taken back across it when its tip is invalid, along records only its hold keeps" taggedAs
    (UnitTest, ConsensusTest) in {
      // two blocks of records are kept: the way back across the fork is pruned by the branch's commits, but for the hold
      val on = new Node(
        overlay = _.copy(maxForwardLayers = 3),
        tuned = config =>
          config.copy(
            pruning = config.pruning.copy(history = 2),
            retention = config.retention.copy(finalityMargin = 0, maxBlocks = 2, withoutFinality = 2)
          )
      )
      val chain = blocks.take(41)
      chain.foreach(on.imports)
      // seen while 43' is committed: how far the adoption has got, and what the safe tag names
      val seen = new java.util.concurrent.ConcurrentLinkedQueue[(Option[StateRecovery.Progress], BigInt)]()
      lazy val tags = new com.chipprbots.ethereum.jsonrpc.ResolveBlock:
        def blockchain = on.node.blockchain
        def blockchainReader = on.reader
        def mining = on.node.mining
        def pendingSource = com.chipprbots.ethereum.jsonrpc.PendingSource.Unavailable
        override def forkChoiceManagerOpt: Option[ForkChoiceManager] = Some(on.node.forkChoiceManager)
      def safeNow: BigInt =
        tags
          .resolveBlock(com.chipprbots.ethereum.jsonrpc.BlockParam.Safe)
          .map(_.block.header.number.value)
          .getOrElse(BigInt(-1))
      lazy val recovery: on.Recovery = new on.Recovery(
        maxBlocks = 1,
        adopting = _ => seen.add((recovery.adoption, safeNow))
      )
      val (newPayload, choose) = recoveringEngine(on, recovery)
      // followed with 41 as its safe block and 39, the fork, finalized: a head on the branch holds it
      on.engine(() => on.pathState.anchor.map(_.hash), recovery = Some(recovery))
        .forkchoiceUpdated(
          ForkChoiceState(chain.last.header.hash.value, chain.last.header.hash.value, chain(38).header.hash.value),
          None
        )
        .unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
        .map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      safeNow shouldBe 41
      val side = sideFrom39
      side.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      on.pathState.stateAvailable(refOf(side(3).header)) shouldBe false
      val bad = side(4).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      on.writer.storeBlockByHashOnly(bad).commit()
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      // 43' was committed across the fork, 44' found invalid: the head is back on 41, the head followed
      recovery.adoptedBlocks shouldBe Seq(BigInt(43))
      // while the head was on the branch: the adoption from 41 to 44', at 42' then 43'; the safe block 41, which the
      // head had left, was named by where the two chains meet, 39 (part 4b)
      seen.toArray(Array.empty[(Option[StateRecovery.Progress], BigInt)]).toSeq shouldBe Seq(
        (Some(StateRecovery.Progress(39, 42, 44)), BigInt(39)),
        (Some(StateRecovery.Progress(39, 43, 44)), BigInt(39))
      )
      recovery.adoption shouldBe None
      safeNow shouldBe 41
      on.holds(chain.last.header, chain)
      val chosen = choose(bad).toOption.get.payloadStatus
      chosen.status shouldBe PayloadStatus.Invalid
      chosen.latestValidHash shouldBe Some(side(3).header.hash.value)
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  it should "move nothing when the consensus client names another head before it runs" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, _) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 44)
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes
      val elsewhere = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
        override def requestedHead: Option[ByteString] = Some(chain.last.header.hash.value)
      val before = on.everything
      recovery
        .requestFor(branch(4).header.hash.value, elsewhere, "a test", StateRecovery.Authority.ForkChoice)
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Superseded
      on.everything shouldBe before
      on.holds(chain.last.header, chain)
    }

  it should "take the head back on a block executed before that fails now, and mark nothing invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val branch = blocks.slice(39, 44)
      val recovery = new on.Recovery(
        maxBlocks = 1,
        fails = block =>
          Option.when(block.header.hash == branch(3).header.hash)(
            BlockExecutionError.ValidationAfterExecError("a disk that returns another state")
          )
      )
      val (newPayload, choose) = recoveringEngine(on, recovery)
      statusOf(choose(chain.last)) shouldBe PayloadStatus.Valid
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.LocalFault]
      on.holds(chain.last.header, chain)
      statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
      on.reader.getBlockHeaderByHash(branch(4).header.hash) shouldBe Some(branch(4).header)
    }

  it should "go on when the consensus client's new head extends the branch" taggedAs (UnitTest, ConsensusTest) in {
    val on = tightNode
    val chain = blocks.take(39)
    chain.foreach(on.imports)
    val branch = blocks.slice(39, 44)
    val next = blocks(44)
    val recovery = new on.Recovery(
      maxBlocks = 1,
      adopting = block =>
        if block.header.hash == branch(4).header.hash then
          // block 45 arrives, and the consensus client names it
          on.writer.storeBlockByHashOnly(next).commit()
          on.node.forkChoiceManager.notifyBeaconHead(choiceTo(next))
    )
    val (newPayload, choose) = recoveringEngine(on, recovery)
    branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
    newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
    statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
    recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(2)
    on.holds(branch(4).header, chain ++ branch)
  }

  it should "stop before its next commit when the node stops" taggedAs (UnitTest, ConsensusTest) in {
    val on = tightNode
    val chain = blocks.take(39)
    chain.foreach(on.imports)
    val branch = blocks.slice(39, 44)
    lazy val recovery: on.Recovery = new on.Recovery(
      maxBlocks = 1,
      adopting = block =>
        if block.header.hash == branch(4).header.hash then
          new Thread(() => recovery.close()).start()
          val until = System.nanoTime() + 60_000_000_000L
          while !recovery.isClosed && System.nanoTime() < until do Thread.onSpinWait()
    )
    val (newPayload, choose) = recoveringEngine(on, recovery)
    branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
    newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
    statusOf(choose(branch(4))) shouldBe PayloadStatus.Syncing
    recovery.outcomes.last shouldBe StateRecovery.Outcome.Closed
    recovery.adoptedBlocks shouldBe Seq(BigInt(43))
    on.holds(branch(3).header, chain ++ branch.take(4))
  }

  it should "be committed in place when the layers it stands on leave no room for it, though each would fit" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 42) // 40 to 42, each kept as a layer, then 42's dropped
      branch.foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      on.writer.dropForwardLayer(branch(2).header.hash.value)
      // one block to execute, on two layers: more than a recovery as layers covers
      statusOf(choose(branch(2))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(1)
      on.holds(branch(2).header, chain ++ branch)
    }

  it should "be committed in place when a fork choice's block does not fit as a layer" taggedAs
    (UnitTest, ConsensusTest) in {
      // no layer is kept
      val on = new Node(overlay = _.copy(maxLayerBytes = 1))
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 8)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      newPayload(blocks(39)).status shouldBe PayloadStatus.Valid
      on.pathState.stateAvailable(refOf(blocks(39).header)) shouldBe false
      statusOf(choose(blocks(39))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(1)
      statusOf(choose(blocks(39))) shouldBe PayloadStatus.Valid
      on.holds(blocks(39).header, chain :+ blocks(39))
    }

  it should "never be committed in place for a payload, however long it is with what it stands on" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      // a recovery of two blocks as layers, on two layers: within its reach, and long
      val recovery = new on.Recovery(maxBlocks = 2)
      val (newPayload, _) = recoveringEngine(on, recovery)
      blocks.slice(39, 42).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      on.writer.dropForwardLayer(blocks(41).header.hash.value)
      // even with the consensus client naming it as its head
      on.node.forkChoiceManager.notifyBeaconHead(choiceTo(blocks(42)))
      newPayload(blocks(42)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes.last should not be a[StateRecovery.Outcome.Adopted]
      recovery.adoptedBlocks shouldBe empty
      on.holds(chain.last.header, chain)
    }

  it should "move nothing when another head is named between its look and its move" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = tightNode
      val chain = blocks.take(39)
      chain.foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1)
      val (newPayload, _) = recoveringEngine(on, recovery)
      val branch = blocks.slice(39, 44)
      branch.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      newPayload(branch(4)).status shouldBe PayloadStatus.Accepted
      recovery.outcomes
      // the tip is named when the adoption looks, and another head from then on
      val asked = new java.util.concurrent.atomic.AtomicInteger(0)
      val flipping = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
        override def requestedHead: Option[ByteString] =
          Some(if asked.getAndIncrement() == 0 then branch(4).header.hash.value else chain.last.header.hash.value)
      val before = on.everything
      recovery
        .requestFor(branch(4).header.hash.value, flipping, "a test", StateRecovery.Authority.ForkChoice)
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Superseded
      on.everything shouldBe before
      on.holds(chain.last.header, chain)
    }

  // B-297 (beacon): another writer, the import path's move of the consensus layer's branch, takes the head up the
  // branch between the adoption's walk and its move. Moved to the block the walk found held, the head would go back down.
  it should "not move the head back down when another writer took it up the branch, or past its tip, after its walk" taggedAs
    (UnitTest, ConsensusTest) in {
      // block 42, of the chain above the block the walk finds held (41); block 44, above the tip (43). Block 45 is
      // Prague's, which these payloads do not carry
      for to <- Seq(42, 44) do
        val on = new Node
        val chain = blocks.take(38)
        chain.foreach(on.imports)
        val recovery = new on.Recovery(maxBlocks = 1)
        val (newPayload, _) = recoveringEngine(on, recovery)
        val branch = blocks.slice(38, 44)
        branch.take(3).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
        branch.drop(3).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
        recovery.outcomes
        val target = branch(to - 39)
        // as the adoption looks whether it is still asked for, the blocks up to the target are executed and the head
        // moved up to it
        val moved = new java.util.concurrent.atomic.AtomicBoolean(false)
        val racing = new StateRecovery.Sink:
          def executed(
              block: Block,
              receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
              accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
          ): Unit = ()
          def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
          override def requestedHead: Option[ByteString] =
            if !moved.getAndSet(true) then
              branch.slice(3, to - 38).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
              on.writer.moveHeadInPlace(target.header, on.reader)
            Some(branch(5).header.hash.value)
        withClue(s"the head moved to block $to: ") {
          recovery
            .requestFor(branch(4).header.hash.value, racing, "a test", StateRecovery.Authority.ForkChoice)
            .outcome
            .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Superseded
          // nothing was moved back or committed: the head is where the other writer took it
          recovery.adoptedBlocks shouldBe empty
          on.holds(target.header, chain ++ branch.take(to - 38))
        }
    }

  // C5a part 8 (the user's decision of 2026-11-15): after a sync hands off the head is the pivot, and the consensus
  // client's head is a straight extension of it, longer than a branch is adopted over

  /** A node at block 20, with blocks 21 to `upTo` stored by their hashes and never executed, as payloads the consensus
    * client sent while the node synced.
    */
  private def handedOff(upTo: Int = 44): Node =
    val on = new Node
    blocks.take(20).foreach(on.imports)
    blocks.slice(20, upTo).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
    on

  // B-1145: what a reversed block left is in its redo record. The way back to a branch by the records, through the fork
  // choice and the recovery it asks for, to its end.
  private def damagedRedo(on: Node, block: Block): Unit =
    val redo = on.records.redoOf(block.header.hash.value).flatMap(_.toOption).get
    val root = redo.nexts(PositionKey.AccountRoot).get
    val other = ByteString(root.toArray.updated(root.length - 1, (root.last ^ 1).toByte))
    on.records.putRedo(redo.copy(nexts = redo.nexts.updated(PositionKey.AccountRoot, Some(other))))

  /** INVALID, with the last valid block of the head's chain named, as execution-apis paris.md says. */
  private def answeredInvalid(answer: Either[String, ForkchoiceUpdatedResponse], lastValid: Block): Unit =
    val status = answer.fold(fail(_), _.payloadStatus)
    status.status shouldBe PayloadStatus.Invalid
    status.latestValidHash shouldBe Some(lastValid.header.hash.value)

  "A branch the head goes back to, longer than one is adopted over" should "have only the block executed whose redo record is damaged or gone, and be followed by the next fork choice" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 45) // 40 to 45
      val gone = (on: Node, block: Block) => on.records.dropRedo(block.header.number.value, block.header.hash.value)
      val ofAnother = (on: Node, block: Block) =>
        val redo = on.records.redoOf(block.header.hash.value).flatMap(_.toOption).get
        on.records.putRedo(redo.copy(parentHash = ByteString(Array.fill[Byte](32)(7))))
      val damages =
        Seq[(String, (Node, Block) => Unit)]("damaged" -> damagedRedo, "gone" -> gone, "of another" -> ofAnother)
      for
        (what, damage) <- damages
        at <- Seq(0, 2, 5)
      do
        withClue(s"the redo record of block ${40 + at}, $what: ") {
          val on = new Node
          (chain ++ ours).foreach(on.imports)
          val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
          val (newPayload, choose) = recoveringEngine(on, recovery)
          val theirs = siblingOf(ours.head)
          newPayload(theirs).status shouldBe PayloadStatus.Valid
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          on.holds(theirs.header, chain :+ theirs)
          damage(on, ours(at))
          statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
          recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(1))
          recovery.adoptedBlocks shouldBe Seq(BigInt(40 + at))
          recovery.executedBlocks shouldBe empty
          on.holds(ours(at).header, chain ++ ours.take(at + 1))
          statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
          on.holds(ours.last.header, chain ++ ours)
          recovery.adoptedBlocks should have size 1
          // and the way to the other branch is still there
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          on.holds(theirs.header, chain :+ theirs)
          on.source.offTheLock.toArray.toSeq shouldBe empty
        }
    }

  // The fork choice that goes back to a branch names, more often than not, a block the branch has got since. The
  // records lead to the block it stands on, so it alone is executed; an invalid one takes the head back.
  it should "have the blocks it got since it was left executed on what its records lead to, and the head taken back when one is invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 44) // 40 to 44, more than a branch is adopted over
      for valid <- Seq(true, false) do
        withClue(s"block 45 valid: $valid: ") {
          val on = new Node
          (chain ++ ours).foreach(on.imports)
          val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
          val (newPayload, choose) = recoveringEngine(on, recovery)
          val theirs = siblingOf(ours.head)
          newPayload(theirs).status shouldBe PayloadStatus.Valid
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          val since =
            if valid then blocks(44)
            else blocks(44).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
          on.writer.storeBlockByHashOnly(since).commit()
          statusOf(choose(since)) shouldBe PayloadStatus.Syncing
          if valid then
            recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(1)
            recovery.adoptedBlocks shouldBe Seq(BigInt(45))
            statusOf(choose(since)) shouldBe PayloadStatus.Valid
            on.holds(since.header, chain ++ ours :+ since)
          else
            recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
            recovery.adoptedBlocks shouldBe empty
            on.holds(theirs.header, chain :+ theirs)
            answeredInvalid(choose(since), lastValid = ours.last)
        }
    }

  // Two steps: the first leaves the head on the branch, at the block a gone redo record cost, and the second finds the
  // branch an extension of the head. It goes on by the records (nothing with a record is executed), and on an invalid
  // block the head is where the last fork choice answered VALID put it, not on the branch.
  it should "be gone on with by the records from the block a gone one cost, to the blocks it got since, and be left when one of those is invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 45) // 40 to 45
      for
        valid <- Seq(true, false)
        // found by the plan of the move, or as the record is applied
        (what, damage) <- Seq[(String, Node => Unit)](
          "gone" -> (_.records.dropRedo(41, ours(1).header.hash.value)),
          "damaged" -> (damagedRedo(_, ours(1)))
        )
      do
        withClue(s"block 46 valid: $valid, the redo record of 41 $what: ") {
          val on = new Node
          (chain ++ ours).foreach(on.imports)
          val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
          val (newPayload, choose) = recoveringEngine(on, recovery)
          val theirs = siblingOf(ours.head)
          newPayload(theirs).status shouldBe PayloadStatus.Valid
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          damage(on)
          val since =
            if valid then blocks(45)
            else blocks(45).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
          on.writer.storeBlockByHashOnly(since).commit()
          statusOf(choose(since)) shouldBe PayloadStatus.Syncing
          recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(1))
          on.holds(ours(1).header, chain ++ ours.take(2))
          statusOf(choose(since)) shouldBe PayloadStatus.Syncing
          if valid then
            recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(1)
            recovery.adoptedBlocks shouldBe Seq(BigInt(41), BigInt(46))
            statusOf(choose(since)) shouldBe PayloadStatus.Valid
            on.holds(since.header, chain ++ ours :+ since)
          else
            recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
            recovery.adoptedBlocks shouldBe Seq(BigInt(41))
            on.holds(theirs.header, chain :+ theirs)
            answeredInvalid(choose(since), lastValid = ours.last)
            on.holds(theirs.header, chain :+ theirs)
            on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(theirs.header.hash.value)
          recovery.executedBlocks shouldBe empty
          on.source.offTheLock.toArray.toSeq shouldBe empty
        }
    }

  // What is left above the first step is short enough to be executed as layers, or is caught up over: neither moves
  // the head back itself.
  it should "be left for the head followed last when an invalid block is found by an execution as layers or by a catch-up" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 41) // 40 and 41
      // the blocks above 41 were never executed, and the last of them is invalid
      for (what, above, maxBlocks, maxAdopted) <- Seq(("as layers", 1, 2, 2), ("by a catch-up", 4, 1, 3))
      do
        withClue(s"$what: ") {
          val on = new Node
          (chain ++ ours).foreach(on.imports)
          val theirs = siblingOf(ours.head)
          val recovery = new on.Recovery(maxBlocks = maxBlocks, maxAdopted = maxAdopted, catchUp = 30)
          val (newPayload, choose) = recoveringEngine(on, recovery)
          newPayload(theirs).status shouldBe PayloadStatus.Valid
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          // the head on the branch, as a step before left it, and no fork choice to it followed
          on.move(ours.last.header) shouldBe a[PathStateStorage.MoveOutcome.Moved]
          val valid = blocks.slice(41, 41 + above - 1)
          val bad = blocks(41 + above - 1).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
          (valid :+ bad).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
          statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
          recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
          on.holds(theirs.header, chain :+ theirs)
          answeredInvalid(choose(bad), lastValid = (ours ++ valid).last)
        }
    }

  // B-1147: the invalid block found by engine_newPayload, not by the recovery: no recovery is asked for a head that is
  // known to be invalid, and the fork choice itself takes the head back. Whether the consensus client named the block
  // before it sent it, or had named its parent last: the head named last is never the invalid one then.
  it should "be left for the head followed last by a fork choice to a head engine_newPayload found invalid" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(37)
      val ours = blocks.slice(37, 43) // 38 to 43
      for namedBefore <- Seq(true, false) do
        withClue(s"named before it was sent: $namedBefore: ") {
          val on = new Node
          (chain ++ ours).foreach(on.imports)
          val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
          val (newPayload, choose) = recoveringEngine(on, recovery)
          val theirs = siblingOf(ours.head)
          newPayload(theirs).status shouldBe PayloadStatus.Valid
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          on.records.dropRedo(43, ours.last.header.hash.value)
          val bad = blocks(43).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
          // the step that executes 43, whose record is gone, leaves the head on it
          statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
          recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(1))
          on.holds(ours.last.header, chain ++ ours)
          if namedBefore then statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
          val status = newPayload(bad)
          status.status shouldBe PayloadStatus.Invalid
          status.latestValidHash shouldBe Some(ours.last.header.hash.value)
          // a payload moves no head
          on.holds(ours.last.header, chain ++ ours)
          // nor does a fenced node
          recovery.refuseNew()
          answeredInvalid(choose(bad), lastValid = ours.last)
          on.holds(ours.last.header, chain ++ ours)
          recovery.reopen()
          for _ <- 1 to 2 do
            answeredInvalid(choose(bad), lastValid = ours.last)
            on.holds(theirs.header, chain :+ theirs)
          on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(theirs.header.hash.value)
          recovery.tickets should have size 1
          on.source.offTheLock.toArray.toSeq shouldBe empty
          // the last valid block can still be followed
          statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
          on.holds(ours.last.header, chain ++ ours)
        }
    }

  /** A node whose fork choice followed `theirs` last, with the head parked on the other branch, at its tip `ours.last`,
    * and `bad`, on that tip, found invalid by engine_newPayload (B-1147).
    */
  final private class Parked(
      tuned: StateConfig => StateConfig = identity,
      escalation: Option[com.chipprbots.ethereum.blockchain.sync.EscalationWatch] = None,
      finalized: Option[Block] = None
  ):
    val on = new Node(tuned = tuned)
    val chain: Vector[Block] = blocks.take(37)
    val ours: Vector[Block] = blocks.slice(37, 43) // 38 to 43
    val theirs: Block = siblingOf(ours.head)
    val bad: Block = blocks(43).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
    (chain ++ ours).foreach(on.imports)
    val onLayer = new java.util.concurrent.atomic.AtomicReference[() => Unit](() => ())
    val recovery = new on.Recovery(maxBlocks = 8, catchUp = 30, after = (_, _) => onLayer.get().apply())
    val (newPayload, choose) = recoveringEngine(on, recovery, escalation)
    newPayload(theirs).status shouldBe PayloadStatus.Valid
    statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
    on.writer.moveHeadInPlace(
      ours.last.header,
      on.reader,
      finalized = finalized.map(b => FinalizedBlock(b.header.number.value, b.header.hash.value))
    )
    newPayload(bad).status shouldBe PayloadStatus.Invalid
    def isParked(): Unit = on.holds(ours.last.header, chain ++ ours)
    def isBack(): Unit = on.holds(theirs.header, chain :+ theirs)
    def chooseBad(): Unit = answeredInvalid(choose(bad), lastValid = ours.last)

  /** What is logged of a refused return at ERROR while `body` runs. */
  private def refusalsSaid(body: => Unit): Seq[String] =
    import scala.jdk.CollectionConverters.*
    val root = org.slf4j.LoggerFactory
      .getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
    appender.start()
    root.addAppender(appender)
    try body
    finally root.detachAppender(appender): Unit
    appender.list.asScala.toSeq
      .filter(_.getLevel == ch.qos.logback.classic.Level.ERROR)
      .map(_.getFormattedMessage)
      .filter(_.contains("moved back"))

  it should "not be taken back by a known invalid head while another fork choice is applied or recovered for" taggedAs
    (UnitTest, ConsensusTest) in {
      val parked = new Parked
      import parked.*
      // executed as a layer on the parked head, which holds no records: only the guard keeps the head there
      val next = blocks(43)
      on.writer.storeBlockByHashOnly(next).commit()
      val seen = new java.util.concurrent.atomic.AtomicReference[Option[BlockRef]](None)
      onLayer.set { () =>
        chooseBad()
        seen.set(on.pathState.anchor)
      }
      statusOf(choose(next)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Recovered(1)
      seen.get() shouldBe Some(refOf(ours.last.header))
      onLayer.set(() => ())
      // a fork choice that is being applied: it may have moved the head and not said so yet
      val applying = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
        override def followedHead: Option[ByteString] = Some(theirs.header.hash.value)
        override def forkChoiceApplying: Boolean = true
      recovery.backFromInvalid(bad.header.hash.value, ours.last.header.hash.value, applying)
      isParked()
      on.node.forkChoiceManager.isApplying shouldBe false
      chooseBad()
      isBack()
    }

  it should "say it is being applied while the fork choice moves the head, and not after" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(39).foreach(on.imports)
      val seen = new java.util.concurrent.ConcurrentLinkedQueue[Boolean]()
      lazy val choices: ForkChoiceManager =
        new ForkChoiceManager(on.reader, on.writer, onNewCanonical = _ => seen.add(choices.isApplying): Unit)
      val (newPayload, choose) =
        recoveringEngine(on, new on.Recovery(maxBlocks = 8), choices = Some(choices))
      newPayload(blocks(39)).status shouldBe PayloadStatus.Valid
      statusOf(choose(blocks(39))) shouldBe PayloadStatus.Valid
      seen.toArray.toSeq shouldBe Seq(true)
      choices.isApplying shouldBe false
    }

  it should "never be taken back below the finalized block, and say so once for a head" taggedAs
    (UnitTest, ConsensusTest) in {
      val parked = new Parked(finalized = Some(blocks(38)))
      import parked.*
      val named = Some(FinalizedBlock(39, blocks(38).header.hash.value))
      on.pathState.finalizedBlock shouldBe named
      refusalsSaid((1 to 3).foreach(_ => chooseBad())) should have size 1
      isParked()
      on.pathState.finalizedBlock shouldBe named
    }

  it should "be taken back once what refused it is over, which is said once" taggedAs
    (UnitTest, ConsensusTest) in {
      val parked = new Parked
      import parked.*
      val end = anotherAttempt(on)
      try refusalsSaid((1 to 3).foreach(_ => chooseBad())) should have size 1
      finally end()
      isParked()
      chooseBad()
      isBack()
    }

  // The Engine API's stop waits for its calls up to a deadline, and the data source then closes under a move that is
  // still made.
  it should "be on a block of the way back, whole, when the node stops in the middle of it" taggedAs
    (UnitTest, ConsensusTest) in {
      val parked = new Parked(tuned = _.copy(maxBlocksPerMoveBatch = 1))
      import parked.*
      on.source.writesLeft.set(3)
      chooseBad()
      recovery.close()
      on.source.writesLeft.set(Int.MaxValue)
      val again = new Node(opened = Some(on.source))
      again.reconcile() shouldBe a[StateReconciliation.Outcome.Consistent]
      again.holds(ours(2).header, chain ++ ours.take(3))
    }

  it should "begin and end no wait of an archive for its operator when it is taken back" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.blockchain.sync.{ArchiveHolds, EscalationTrigger, EscalationWatch}
      for waiting <- Seq(false, true) do
        withClue(s"waiting: $waiting: ") {
          val reader = new java.util.concurrent.atomic.AtomicReference[Option[Node]](None)
          val holds = new ArchiveHolds(
            new AppStateStorage(EphemDataSource()),
            None,
            hash => blocks.find(_.header.hash.value == hash).map(_.header.number.value),
            () => System.currentTimeMillis(),
            _ => (),
            _ => (),
            chain = new ArchiveHolds.Chain:
              def headNumber(): BigInt = reader.get().get.reader.getBestBlockNumber
              def hashAt(number: BigInt): Option[ByteString] =
                reader.get().get.reader.getCanonicalHashByNumber(number).map(_.value)
              def headWeight(): Option[BigInt] = None
          )
          val asked = new java.util.concurrent.atomic.AtomicInteger(0)
          val watch = new EscalationWatch(
            new EscalationTrigger(refusals = 1),
            () => System.currentTimeMillis(),
            _ => (),
            (_, _) => (),
            request =>
              asked.incrementAndGet()
              holds.onVerdict(request): Unit
            ,
            holds.over
          )
          val parked = new Parked(escalation = Some(watch))
          import parked.*
          reader.set(Some(on))
          val refused = blocks(45).header.hash.value
          if waiting then watch.refusedUnreachable("a test", "a test", Some(refused))
          val before = holds.held
          before.map(_.branch.hash) shouldBe Option.when(waiting)(refused)
          val askedBefore = asked.get()
          chooseBad()
          isBack()
          holds.held shouldBe before
          asked.get() shouldBe askedBefore
        }
    }

  it should "be left where it is by a fork choice to a known invalid head of another chain" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 41)
      (chain ++ ours).foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val theirs = siblingOf(ours.head)
      newPayload(theirs).status shouldBe PayloadStatus.Valid
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      // invalid on the head followed last
      val bad = siblingOf(ours.last).pipe(b =>
        b.copy(header = b.header.copy(parentHash = theirs.header.hash, stateRoot = TrieRoot.Empty))
      )
      newPayload(bad).status shouldBe PayloadStatus.Invalid
      // the head on the way to a block of the other branch, as the import path leaves it
      on.move(ours.last.header) shouldBe a[PathStateStorage.MoveOutcome.Moved]
      answeredInvalid(choose(bad), lastValid = theirs)
      on.holds(ours.last.header, chain ++ ours)
    }

  // B-1147: this node's fault says nothing of the chain, and the answer stays SYNCING. The head stays too, on the last
  // block committed: taken back, more blocks than a branch is adopted over would be left with no record, on what is no
  // extension of the head any more, and the branch could not be reached once the fault is gone.
  it should "be stayed on when a catch-up ends in this node's own fault, and gone on with once the fault is gone" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 41)
      val above = blocks.slice(41, 46) // 42 to 46, never executed
      (chain ++ ours).foreach(on.imports)
      val failing = new on.Recovery(
        maxBlocks = 1,
        maxAdopted = 3,
        catchUp = 30,
        fails = block => Option.when(block.header.hash == above(1).header.hash)(BlockExecutionError.MissingParentError)
      )
      val (newPayload, choose) = recoveringEngine(on, failing)
      val theirs = siblingOf(ours.head)
      newPayload(theirs).status shouldBe PayloadStatus.Valid
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      on.move(ours.last.header) shouldBe a[PathStateStorage.MoveOutcome.Moved]
      above.foreach(block => on.writer.storeBlockByHashOnly(block).commit())
      statusOf(choose(above.last)) shouldBe PayloadStatus.Syncing
      failing.outcomes.last shouldBe a[StateRecovery.Outcome.LocalFault]
      on.holds(above.head.header, chain ++ ours :+ above.head)
      // a recovery that has no failure to remember: the cool-down is over
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 3, catchUp = 30)
      val (_, chooseAgain) = recoveringEngine(on, recovery)
      statusOf(chooseAgain(above.last)) shouldBe PayloadStatus.Syncing
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(4))
      statusOf(chooseAgain(above.last)) shouldBe PayloadStatus.Valid
      on.holds(above.last.header, chain ++ ours ++ above)
    }

  it should "be left for another head named between two steps, and gone back to" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 45)
      val theirs = siblingOf(ours.head)
      val other = siblingOf(ours(1)) // on 40, which is on the branch
      for (what, named, ancestry) <- Seq(
          ("the head it was left for", theirs, chain :+ theirs),
          ("a third", other, chain :+ ours.head :+ other)
        )
      do
        withClue(s"$what: ") {
          val on = new Node
          (chain ++ ours).foreach(on.imports)
          val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
          val (newPayload, choose) = recoveringEngine(on, recovery)
          newPayload(theirs).status shouldBe PayloadStatus.Valid
          statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
          on.records.dropRedo(42, ours(2).header.hash.value)
          statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
          recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(1))
          on.holds(ours(2).header, chain ++ ours.take(3))
          newPayload(named).status shouldBe PayloadStatus.Valid
          statusOf(choose(named)) shouldBe PayloadStatus.Valid
          on.holds(named.header, ancestry)
          // the branch has every record again
          statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
          on.holds(ours.last.header, chain ++ ours)
          recovery.adoptedBlocks shouldBe Seq(BigInt(42))
        }
    }

  it should "not be disturbed by a payload that comes while the block a gone record cost is committed" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 45)
      val next = blocks(45) // on the branch's tip, whose state is not held meanwhile
      val on = new Node
      (chain ++ ours).foreach(on.imports)
      val meanwhile = new java.util.concurrent.atomic.AtomicReference[() => Unit](() => ())
      val recovery =
        new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30, adopting = _ => meanwhile.get().apply())
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val theirs = siblingOf(ours.head)
      newPayload(theirs).status shouldBe PayloadStatus.Valid
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      on.records.dropRedo(42, ours(2).header.hash.value)
      val answered = new java.util.concurrent.atomic.AtomicReference[Option[PayloadStatusV1]](None)
      meanwhile.set(() => answered.set(Some(newPayload(next))))
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
      recovery.tickets.peek().outcome.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe
        StateRecovery.Outcome.Adopted(1)
      meanwhile.set(() => ())
      answered.get().map(_.status) should (be(Some(PayloadStatus.Accepted)).or(be(Some(PayloadStatus.Syncing))))
      // the recovery the payload asked for has ended, and moved nothing
      recovery.outcomes.size should be >= 1
      on.holds(ours(2).header, chain ++ ours.take(3))
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
      newPayload(next).status shouldBe PayloadStatus.Valid
      statusOf(choose(next)) shouldBe PayloadStatus.Valid
      on.holds(next.header, chain ++ ours :+ next)
    }

  it should "go on from the batches that were written when a damaged redo record is met in a later one" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node(tuned = _.copy(maxBlocksPerMoveBatch = 2))
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 45)
      (chain ++ ours).foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val theirs = siblingOf(ours.head)
      newPayload(theirs).status shouldBe PayloadStatus.Valid
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      damagedRedo(on, ours(3)) // block 43
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
      // the head was left on the branch, below 43: what is above it is a straight extension, and is not caught up over
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(1))
      recovery.adoptedBlocks shouldBe Seq(BigInt(43))
      on.holds(ours(3).header, chain ++ ours.take(4))
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
      on.holds(ours.last.header, chain ++ ours)
    }

  it should "still be a head that cannot be reached when more of its blocks have no records than a branch is adopted over" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(39)
      val ours = blocks.slice(39, 45)
      (chain ++ ours).foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val theirs = siblingOf(ours.head)
      newPayload(theirs).status shouldBe PayloadStatus.Valid
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      Seq(1, 3, 5).foreach(at => on.records.dropRedo(40 + at, ours(at).header.hash.value))
      val before = on.withoutFinalized
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.TooLong]
      on.withoutFinalized shouldBe before
    }

  it should "be gone back to beyond 64 blocks by the records alone, and over a damaged one with one block executed" taggedAs
    (UnitTest, ConsensusTest) in {
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      val on = new Node
      // in Osaka: each block writes its parent's hash and the time of its beacon root, so each changes the state
      val chain = blocks.take(49)
      chain.foreach(on.imports)
      // the bounds a node has
      val recovery = new on.Recovery(maxBlocks = 64, catchUp = 8192)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash), recovery = Some(recovery))
      def choose(head: Block, attributes: Option[PayloadAttributes] = None) =
        engine
          .forkchoiceUpdated(
            ForkChoiceState(head.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
            attributes
          )
          .unsafeRunSync()
      def built(on: Block): Block =
        val attributes = PayloadAttributes(
          on.header.unixTimestamp.toLong + 1,
          ByteString(new Array[Byte](32)),
          com.chipprbots.ethereum.domain.Address(0x42),
          withdrawals = Some(Nil),
          parentBeaconBlockRoot = Some(ByteString(new Array[Byte](32)))
        )
        val answer = choose(on, Some(attributes)).fold(fail(_), identity)
        val block = engine.getPayload(answer.payloadId.get).unsafeRunSync().fold(fail(_), identity)
        engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe PayloadStatus.Valid
        block
      val ours = Iterator.iterate(built(chain.last))(built).take(70).toVector
      ours.map(_.header.stateRoot).distinct should have size 70
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
      val rows = on.disk
      val theirs = siblingOf(ours.head)
      engine.newPayload(payloadOf(theirs)).unsafeRunSync().status shouldBe PayloadStatus.Valid
      def head = on.pathState.anchor.map(_.hash)
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      head shouldBe Some(theirs.header.hash.value)
      // A-B-A: nothing executed
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
      head shouldBe Some(ours.last.header.hash.value)
      on.disk shouldBe rows
      recovery.outcomes shouldBe empty
      // and with one damaged near the fork, 67 blocks below the head
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      damagedRedo(on, ours(2))
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Syncing
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Adopted(1))
      recovery.adoptedBlocks shouldBe Seq(ours(2).header.number.value)
      statusOf(choose(ours.last)) shouldBe PayloadStatus.Valid
      head shouldBe Some(ours.last.header.hash.value)
      on.disk shouldBe rows
      on.index shouldBe (chain ++ ours).map(_.header.hash.value).toVector

      // a block the branch got since it was left, valid or not, at the same bounds
      val since = built(ours.last)
      val bad = since.copy(header = since.header.copy(stateRoot = TrieRoot.Empty))
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      on.writer.dropForwardLayer(since.header.hash.value)
      statusOf(choose(since)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(1)
      recovery.adoptedBlocks shouldBe Seq(ours(2), since).map(_.header.number.value)
      statusOf(choose(since)) shouldBe PayloadStatus.Valid
      head shouldBe Some(since.header.hash.value)
      statusOf(choose(theirs)) shouldBe PayloadStatus.Valid
      val theirRows = on.disk
      on.records.dropRedo(ours(2).header.number.value, ours(2).header.hash.value)
      on.writer.storeBlockByHashOnly(bad).commit()
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(1)
      head shouldBe Some(ours(2).header.hash.value)
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      // the 67 blocks between were not executed
      recovery.adoptedBlocks shouldBe Seq(ours(2), since, ours(2)).map(_.header.number.value)
      head shouldBe Some(theirs.header.hash.value)
      on.disk shouldBe theirRows
      answeredInvalid(choose(bad), lastValid = ours.last)
    }

  "A straight extension of the head, longer than a branch is adopted over" should "be caught up over in place, a chunk at a time, for a fork choice to its tip" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = handedOff()
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
      val (_, choose) = recoveringEngine(on, recovery)
      // 24 blocks above the head: SYNCING, and committed in place one by one
      statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(24)
      recovery.adoptedBlocks shouldBe (21 to 44).map(BigInt(_))
      on.holds(blocks(43).header, blocks.take(44))
      // the next fork choice confirms the head
      statusOf(choose(blocks(43))) shouldBe PayloadStatus.Valid
    }

  // B-490: a catch-up makes canonical the blocks kept as layers above the head (by its move up to them) and the blocks
  // it commits in place, a chunk at a time. So does the p2p import path's hand-off of the consensus layer's branch
  // (`BranchHandOff`, `EngineApiService.handOffBranch`), which asks the same recovery. Their weights are re-derived
  // from their parents' as they are then, as a fork choice's are (B-126): a repair of the canonical weights between
  // their execution, or the read of a parent's weight, and their commit leaves none of them the old one.
  it should "re-derive the weights of the blocks it makes canonical from their parents' as they are then (B-490)" taggedAs
    (UnitTest, ConsensusTest) in {
      for
        byHandOff <- Seq(false, true)
        during <- Seq(false, true)
      do
        withClue(
          (if byHandOff then "handed off by the p2p import path, " else "for a fork choice, ") +
            (if during then "repaired as block 47 is committed: " else "repaired before: ")
        ) {
          val on = new Node
          blocks.take(39).foreach(on.imports)
          val base = blocks(38).header
          val repaired = repairedWeightOf(on, base)
          val recovery = new on.Recovery(
            maxBlocks = 1,
            maxAdopted = 4,
            catchUp = 30,
            chunk = 5,
            // the first block of the second chunk, whose parent's weight the catch-up has read already
            adopting = block => if during && block.header.hash == blocks(46).header.hash then repairCanonical(on, base)
          )
          val engine =
            on.engine(() => on.pathState.anchor.map(_.hash), recovery = Some(recovery))
          given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
          // 40 and 41 executed as layers on the head, with their weights; 42 to 60 stored by their hashes only
          blocks
            .slice(39, 41)
            .foreach(block => engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe PayloadStatus.Valid)
          blocks.slice(41, 60).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
          if !during then repairCanonical(on, base)
          val tip = blocks(59)
          if byHandOff then
            on.node.forkChoiceManager.notifyBeaconHead(choiceTo(tip))
            engine.handOffBranch(tip.header.hash.value, "a test") shouldBe true
          else
            statusOf(
              engine
                .forkchoiceUpdated(choiceTo(tip), None)
                .unsafeRunSync()
            ) shouldBe PayloadStatus.Syncing
          // the head is moved up the layers to 41, and 42 to 60 are committed in place
          recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(19)
          on.holds(tip.header, blocks.take(60))
          val above = blocks.slice(39, 60)
          weightsOf(on, above) shouldBe weightsOn(repaired, above)
        }
    }

  // B-510: an exception out of a commit in place of a catch-up's chunk leaves the blocks of the chunk committed before
  // it canonical; their weights are re-derived all the same. The repair lands as the first of them is committed, its
  // parent's weight read already: the chunk below, re-derived when it ended, gives no exact weight to stand on
  it should "re-derive the weights of the blocks a chunk committed before a commit throws (B-510)" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(39).foreach(on.imports)
      val base = blocks(38).header
      val repaired = repairedWeightOf(on, base)
      val recovery = new on.Recovery(
        maxBlocks = 1,
        maxAdopted = 4,
        catchUp = 30,
        chunk = 5,
        // the second chunk (47 to 51): repaired as 47 is committed, and 49's commit throws after 47 and 48
        adopting = block =>
          if block.header.hash == blocks(46).header.hash then repairCanonical(on, base)
          if block.header.hash == blocks(48).header.hash then throw new IllegalStateException("the commit of 49 fails")
      )
      val engine = on.engine(() => on.pathState.anchor.map(_.hash), recovery = Some(recovery))
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      blocks
        .slice(39, 41)
        .foreach(block => engine.newPayload(payloadOf(block)).unsafeRunSync().status shouldBe PayloadStatus.Valid)
      blocks.slice(41, 60).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
      statusOf(engine.forkchoiceUpdated(choiceTo(blocks(59)), None).unsafeRunSync()) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.LocalFault]
      // 40 and 41 moved up to, 42 to 46 the first chunk, 47 and 48 of the second
      on.reader.getBestBlockNumber shouldBe blocks(47).header.number.value
      val made = blocks.slice(39, 48)
      weightsOf(on, made) shouldBe weightsOn(repaired, made)
    }

  /** A weight for `base` that is not the one stored: what a chain-weight repair would write. */
  private def repairedWeightOf(on: Node, base: BlockHeader): ChainWeight =
    ChainWeight.totalDifficultyOnly(on.reader.getChainWeightByHash(base.hash).get.totalDifficulty.value + 1000)

  /** What a chain-weight repair (ChainWeightReconcile) writes: `base`'s weight repaired, and every canonical block
    * above it (those the index names, up to the best block) re-derived from it. Blocks the index does not name it never
    * sees.
    */
  private def repairCanonical(on: Node, base: BlockHeader): Unit =
    val to = repairedWeightOf(on, base)
    on.storages.chainWeightStorage.put(base.hash.value, to).commit()
    (base.number.value + 1 to on.reader.getBestBlockNumber)
      .map(n => on.reader.getBlockHeaderByNumber(n))
      .takeWhile(_.isDefined)
      .flatten
      .foldLeft(to) { (weight, header) =>
        val next = weight.increase(header)
        on.storages.chainWeightStorage.put(header.hash.value, next).commit()
        next
      }

  /** The stored weight of each of `chain`. */
  private def weightsOf(on: Node, chain: Seq[Block]): Seq[Option[ChainWeight]] =
    chain.map(block => on.reader.getChainWeightByHash(block.header.hash))

  /** Each of `chain`'s exact weight, `chain` standing on a block of weight `from`. */
  private def weightsOn(from: ChainWeight, chain: Seq[Block]): Seq[Option[ChainWeight]] =
    chain.scanLeft(from)((weight, block) => weight.increase(block.header)).tail.map(Some(_))

  // B-316/B-480 (beacon): after a hand-off the index of blocks by number runs ahead of the anchor, over blocks whose
  // state no view reaches. A fork choice's walk stops by the records only where the head's chain leaves the index
  // BEHIND the anchor: a block of the index above it is reached by no record, and a stop there would refuse every
  // catch-up after a hand-off whose head is not the index's own chain
  it should "be caught up over in place when the index runs ahead of the head over it, as after a hand-off" taggedAs
    (UnitTest, ConsensusTest) in {
      // the head's chain as the index names it (21 to 44), and a branch of it that leaves it at block 30 (31' to 35')
      val side = blocks
        .slice(30, 35)
        .foldLeft(Vector.empty[Block]) { (made, block) =>
          val parent = made.lastOption.map(_.header.hash).getOrElse(block.header.parentHash)
          made :+ block
            .copy(header = block.header.copy(parentHash = parent, extraData = ByteString("a competing head".getBytes)))
        }
      for (tip, chainTo, adopted) <- Seq((blocks(43), blocks.take(44), 24), (side.last, blocks.take(30) ++ side, 15))
      do
        withClue(s"to block ${tip.header.number.value}: ") {
          val on = handedOff()
          side.foreach(block => on.writer.storeBlockByHashOnly(block).commit())
          // the index names blocks 21 to 44, and the lookups of their transactions name them, as a sync leaves them;
          // the head and the state are at block 20
          (21 to 44).foreach(n => on.writer.storeBlock(blocks(n - 1)).commit())
          on.pathState.anchor.map(_.number) shouldBe Some(BigInt(20))
          on.pathState.stateAvailable(refOf(blocks(29).header)) shouldBe false
          // B-482 (beacon): the index above each block committed, and the lookups of the transactions of the old
          // blocks above it, as the disk holds them right after its commit, read before the next block is committed:
          // what a node killed between the two would keep
          val afterEach = scala.collection.mutable.Map.empty[Int, (Seq[Option[ByteString]], Seq[Option[ByteString]])]
          val recovery = new on.Recovery(
            maxBlocks = 1,
            maxAdopted = 4,
            catchUp = 30,
            chunk = 5,
            adopting = block =>
              val below = block.header.number.value.toInt - 1
              afterEach(below) = (
                (below + 1 to 44).map(h => on.reader.getCanonicalHashByNumber(h).map(_.value)),
                blocks.slice(below, 44).flatMap(on.txsOf).map(on.lookup)
              )
          )
          val (_, choose) = recoveringEngine(on, recovery)
          statusOf(choose(tip)) shouldBe PayloadStatus.Syncing
          // walked down to the anchor, and not stopped on the index above it: caught up over, every block
          recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(adopted)
          on.pathState.anchor shouldBe Some(refOf(tip.header))
          on.reader.getBestBlockNumber shouldBe tip.header.number.value
          on.disk shouldBe stateOf(tip.header)
          chainTo.foreach(block =>
            on.reader.getCanonicalHashByNumber(block.header.number.value) shouldBe Some(block.header.hash)
          )
          // every transaction of the head's chain above the anchor is looked up in its block there
          on.lookedUpIn(chainTo.drop(20).map(_.header))
          // B-482: the chain left the index at block 31'. The old chain's entries above the head are gone, and so are
          // the lookups of the transactions only those blocks hold (go-ethereum's reorg deletes both)
          val left = blocks.slice(chainTo.size, 44)
          if tip eq side.last then
            left.map(_.header.number.value) shouldBe (36 to 44).map(BigInt(_))
            left.flatMap(on.txsOf) should not be empty
          left.foreach(block => on.reader.getCanonicalHashByNumber(block.header.number.value) shouldBe None)
          left.flatMap(on.txsOf).foreach(tx => on.lookup(tx) shouldBe None)
          // and so right after the very commit that leaves the index, in its batch: no kill leaves them behind. Where
          // the chain is the index's own, its entries above the head stay until they are committed over
          (21 until tip.header.number.value.toInt).foreach { n =>
            val (above, lookups) = afterEach(n)
            withClue(s"after block $n: ") {
              if n <= 30 || (tip eq blocks(43)) then
                above shouldBe (n + 1 to 44).map(h => Some(blocks(h - 1).header.hash.value))
                lookups.foreach(_ should not be empty)
              else
                above.foreach(_ shouldBe None)
                lookups.foreach(_ shouldBe None)
            }
          }
        }
    }

  // B-482: the clean-up is the block's own commit's, whoever commits it. A block imported onto the head, stored by
  // nothing before its commit, keeps the lookups of the transactions it shares with the block it replaces
  "A block committed as the head where the index names another block at its height" should "clear the index above it and the lookups only the blocks it drops hold, in its own batch, and keep its own" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(20).foreach(on.imports)
      // the index names blocks 21 to 25 above the head, with their lookups, as a sync leaves them
      (21 to 25).foreach(n => on.writer.storeBlock(blocks(n - 1)).commit())
      val competing = siblingOf(blocks(20))
      on.reader.getBlockHeaderByHash(competing.header.hash) shouldBe None
      val writesBefore = on.source.writes.get
      on.imports(competing)
      // one batch: the block, its state, and the clean-up
      on.source.writes.get - writesBefore shouldBe 1
      on.holds(competing.header, blocks.take(20) :+ competing)
      (22 to 25).foreach(n => on.reader.getCanonicalHashByNumber(n) shouldBe None)
      val own = on.txsOf(competing)
      own should not be empty
      own.foreach(tx => on.lookup(tx) shouldBe Some(competing.header.hash.value))
      val dropped = blocks.slice(21, 25).flatMap(on.txsOf)
      dropped should not be empty
      dropped.foreach(tx => on.lookup(tx) shouldBe None)
    }

  // B-492 (vault): a gap at the block's height, left by a removal that stopped at the first height with no entry, with
  // another chain's entries above it
  it should "clear the index above it where the index names nothing at its height and names a block above it" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(20).foreach(on.imports)
      (21 to 25).foreach(n => on.writer.storeBlock(blocks(n - 1)).commit())
      on.dropIndex(21)
      val competing = siblingOf(blocks(20))
      val writesBefore = on.source.writes.get
      on.imports(competing)
      on.source.writes.get - writesBefore shouldBe 1
      on.holds(competing.header, blocks.take(20) :+ competing)
      (22 to 25).foreach(n => on.reader.getCanonicalHashByNumber(n) shouldBe None)
      on.txsOf(competing).foreach(tx => on.lookup(tx) shouldBe Some(competing.header.hash.value))
      val dropped = blocks.slice(21, 25).flatMap(on.txsOf)
      dropped should not be empty
      dropped.foreach(tx => on.lookup(tx) shouldBe None)
    }

  it should "leave the index above it where the index names the block itself: its own chain, committed over in turn" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(20).foreach(on.imports)
      (21 to 25).foreach(n => on.writer.storeBlock(blocks(n - 1)).commit())
      on.imports(blocks(20))
      on.pathState.anchor shouldBe Some(refOf(blocks(20).header))
      on.index shouldBe blocks.take(25).map(_.header.hash.value)
      on.lookedUpIn(blocks.take(25).map(_.header))
    }

  "A straight extension of the head, longer than a branch is adopted over" should "be a head that cannot be reached when it is longer than the catch-up covers" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val on = handedOff()
    val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 10)
    val (_, choose) = recoveringEngine(on, recovery)
    val before = on.everything
    statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
    recovery.outcomes.last shouldBe a[StateRecovery.Outcome.TooLong]
    recovery.adoptedBlocks shouldBe empty
    on.everything shouldBe before
    // and as far as a branch is adopted when no catch-up is configured: the bound of before
    val none = handedOff()
    val asBefore = new none.Recovery(maxBlocks = 1, maxAdopted = 4)
    asBefore.maxCatchUp shouldBe 4
    val (_, chooseNone) = recoveringEngine(none, asBefore)
    statusOf(chooseNone(blocks(43))) shouldBe PayloadStatus.Syncing
    asBefore.outcomes.last shouldBe a[StateRecovery.Outcome.TooLong]
  }

  it should "leave the head at the last valid block when a block of it is invalid: there is no head to go back to" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = handedOff(upTo = 30)
      // block 31 names another state than its execution leaves; 32 stands on it
      val bad = blocks(30).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      on.writer.storeBlockByHashOnly(bad).commit()
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
      val (_, choose) = recoveringEngine(on, recovery)
      statusOf(choose(bad)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      // blocks 21 to 30 are the head's chain now, and stay: nothing is moved back
      recovery.adoptedBlocks shouldBe (21 to 30).map(BigInt(_))
      on.holds(blocks(29).header, blocks.take(30))
      val chosen = choose(bad).toOption.get.payloadStatus
      chosen.status shouldBe PayloadStatus.Invalid
      // block 30, the latest valid block here, is a proof-of-work block of this chain: named as 32 zero bytes
      // (execution-apis paris.md, payload validation point 3; go-ethereum's `invalid`; B-1197)
      blocks(29).header.difficulty.value should be > BigInt(0)
      chosen.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))
    }

  // B-294 (beacon W1): the move up the executed blocks kept, which a catch-up makes first, is refused, asking again,
  // while another thread's adoption is open: superseded, as a commit refused on the way up is, and not a fault
  it should "be superseded, not failed, when its first move is refused while another thread's adoption is open" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      blocks.take(39).foreach(on.imports)
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30, chunk = 5)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      // 40 and 41 are kept as layers above the head, and 42 to 44 are stored and never executed: more than a branch is
      // adopted over, so they are caught up over, and the head is moved up to 41 first
      blocks.slice(39, 41).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      blocks.slice(41, 44).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
      val release = anotherAttempt(on)
      try
        statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
        recovery.outcomes.last shouldBe StateRecovery.Outcome.Superseded
        recovery.adoptedBlocks shouldBe empty
        on.holds(blocks(38).header, blocks.take(39))
      finally release()
      statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(3)
      on.holds(blocks(43).header, blocks.take(44))
    }

  // spec 018 C5a part 10 (beacon C6): told as the move of the head it made, not as the body it stopped at, so that the
  // escalation does not count a catch-up that committed blocks as a refusal
  it should "stop at a block whose body is not stored, keep what it committed, and say it moved the head" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val on = handedOff(upTo = 30)
    // block 31 has its header and no body; 32 to 44 are whole
    on.writer.storeBlockHeaderByHashOnly(blocks(30).header).commit()
    blocks.slice(31, 44).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
    val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
    val (_, choose) = recoveringEngine(on, recovery)
    statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
    recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(10)
    // two chunks of five were committed; the third was not begun
    recovery.adoptedBlocks shouldBe (21 to 30).map(BigInt(_))
    on.holds(blocks(29).header, blocks.take(30))
  }

  it should "stop before its next commit when the consensus client names a head its chain does not lead to" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = handedOff()
      // a block of another chain, stored: one whose header is not stored yet would not stop a catch-up
      val beside = blocks(20).pipe(b => b.copy(header = b.header.copy(extraData = ByteString("beside".getBytes))))
      on.writer.storeBlockByHashOnly(beside).commit()
      val elsewhere = new java.util.concurrent.atomic.AtomicBoolean(false)
      val recovery = new on.Recovery(
        maxBlocks = 1,
        maxAdopted = 4,
        catchUp = 30,
        chunk = 5,
        // once block 27 is to be committed, the consensus client is on another chain
        adopting = block => if block.header.number.value == 27 then elsewhere.set(true)
      )
      val named = new StateRecovery.Sink:
        def executed(
            block: Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
        override def requestedHead: Option[ByteString] =
          Some(if elsewhere.get() then beside.header.hash.value else blocks(43).header.hash.value)
      recovery
        .requestFor(blocks(43).header.hash.value, named, "a test", StateRecovery.Authority.ForkChoice)
        .outcome
        .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Superseded
      // block 27 was committed (it was already asked for when the head changed); the blocks above it were not
      on.pathState.anchor.map(_.number) should (be(Some(BigInt(27))).or(be(Some(BigInt(26)))))
      recovery.adoptedBlocks.max should be <= BigInt(27)
    }

  it should "go on from the head at the fork choice that follows a stop" taggedAs (UnitTest, ConsensusTest) in {
    val on = handedOff(upTo = 30)
    on.writer.storeBlockHeaderByHashOnly(blocks(30).header).commit()
    blocks.slice(31, 44).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
    val first = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
    statusOf(recoveringEngine(on, first)._2(blocks(43))) shouldBe PayloadStatus.Syncing
    first.outcomes.last shouldBe StateRecovery.Outcome.Adopted(10)
    // the body arrives; as after a restart, another recovery over the same datadir
    on.writer.storeBlockByHashOnly(blocks(30)).commit()
    val second = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
    statusOf(recoveringEngine(on, second)._2(blocks(43))) shouldBe PayloadStatus.Syncing
    second.outcomes.last shouldBe StateRecovery.Outcome.Adopted(14)
    on.holds(blocks(43).header, blocks.take(44))
  }

  // spec 018 C5a part 10 (beacon C5): while a sync from scratch runs no state is held, and a walk from no anchor would
  // end as a fault or as a chain that cannot be reached, and be counted
  it should "ask for no recovery, and count nothing, while no state is held" taggedAs (UnitTest, ConsensusTest) in {
    val on = handedOff()
    val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
    val watch = new com.chipprbots.ethereum.blockchain.sync.EscalationWatch(
      new com.chipprbots.ethereum.blockchain.sync.EscalationTrigger(1),
      () => 0L,
      _ => fail("escalated"),
      (_, _) => ()
    )
    val run = watch.currentRun
    val engine = on.engine(() => None, recovery = Some(recovery), escalation = Some(watch))
    given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
    val answer = engine
      .forkchoiceUpdated(
        ForkChoiceState(blocks(43).header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
        None
      )
      .unsafeRunSync()
    statusOf(answer) shouldBe PayloadStatus.Syncing
    recovery.tickets shouldBe empty
    recovery.executedBlocks shouldBe empty
    watch.currentRun shouldBe run
  }

  // beacon, after code: the blocks of the chunks not read yet stand on the invalid block too
  it should "answer INVALID for the head when a block far below it is invalid, with the last valid block" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = handedOff(upTo = 30)
      // block 31 names another state than its execution leaves; the blocks above it, to 44, stand on it
      val bad = blocks(30).pipe(b => b.copy(header = b.header.copy(stateRoot = TrieRoot.Empty)))
      val above = blocks.slice(31, 44).foldLeft(Vector(bad)) { (made, block) =>
        made :+ block.copy(header = block.header.copy(parentHash = made.last.header.hash))
      }
      above.foreach(block => on.writer.storeBlockByHashOnly(block).commit())
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = 30, chunk = 5)
      val (_, choose) = recoveringEngine(on, recovery)
      val head = above.last
      statusOf(choose(head)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.Invalid]
      on.holds(blocks(29).header, blocks.take(30))
      // the head is ten blocks above the invalid one, in a chunk that was never read: it is known invalid all the same
      val chosen = choose(head).toOption.get.payloadStatus
      chosen.status shouldBe PayloadStatus.Invalid
      // block 30, the latest valid block here, is a proof-of-work block of this chain: named as 32 zero bytes
      // (execution-apis paris.md, payload validation point 3; go-ethereum's `invalid`; B-1197)
      blocks(29).header.difficulty.value should be > BigInt(0)
      chosen.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))
    }

  it should "go on when the consensus client names a head that stands on its tip, and one it has not sent the block of" taggedAs
    (UnitTest, ConsensusTest) in {
      Seq[(String, Node => ByteString)](
        (
          "a head on its tip",
          on =>
            on.writer.storeBlockByHashOnly(blocks(44)).commit(); blocks(44).header.hash.value
        ),
        ("a head whose header is not stored", _ => unknownHash(6))
      ).foreach { (what, later) =>
        withClue(s"$what: ") {
          val on = handedOff()
          val next = later(on)
          val moved = new java.util.concurrent.atomic.AtomicBoolean(false)
          val recovery = new on.Recovery(
            maxBlocks = 1,
            maxAdopted = 4,
            catchUp = 30,
            chunk = 5,
            adopting = block => if block.header.number.value == 27 then moved.set(true)
          )
          val named = new StateRecovery.Sink:
            def executed(
                block: Block,
                receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
                accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
            ): Unit = ()
            def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
            override def requestedHead: Option[ByteString] =
              Some(if moved.get() then next else blocks(43).header.hash.value)
          recovery
            .requestFor(blocks(43).header.hash.value, named, "a test", StateRecovery.Authority.ForkChoice)
            .outcome
            .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe StateRecovery.Outcome.Adopted(24)
          on.holds(blocks(43).header, blocks.take(44))
        }
      }
    }

  it should "begin from an executed block kept beside the disk, made the head first" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val on = new Node
    blocks.take(39).foreach(on.imports)
    val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30, chunk = 3)
    val (newPayload, choose) = recoveringEngine(on, recovery)
    // block 40 is executed and kept as a layer; 41 to 44 are stored and never executed: more than a branch is adopted
    // over, and a straight extension of the head by way of the layer
    newPayload(blocks(39)).status shouldBe PayloadStatus.Valid
    on.pathState.isApplied(blocks(39).header.hash.value) shouldBe false
    blocks.slice(40, 44).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
    statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
    recovery.outcomes.last shouldBe StateRecovery.Outcome.Adopted(4)
    recovery.adoptedBlocks shouldBe (41 to 44).map(BigInt(_))
    on.holds(blocks(43).header, blocks.take(44))
  }

  // B-1299: the block the chain was found to stand on is then no longer the head
  it should "not be taken for a branch when the import goes on beside it" taggedAs (UnitTest, ConsensusTest) in {
    import com.chipprbots.ethereum.blockchain.sync.{EscalationTrigger, EscalationWatch}
    // the import commits one block of the chain meanwhile, or all of it
    Seq(1, 14).foreach { imported =>
      withClue(s"$imported imported: ") {
        val on = new Node
        blocks.take(30).foreach(on.imports)
        blocks.slice(30, 44).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
        val raced = new java.util.concurrent.atomic.AtomicBoolean(false)
        val recovery = new on.Recovery(
          maxBlocks = 1,
          maxAdopted = 4,
          catchUp = 30,
          chunk = 5,
          walked = () => if raced.compareAndSet(false, true) then blocks.slice(30, 30 + imported).foreach(on.imports)
        )
        val escalated = new java.util.concurrent.ConcurrentLinkedQueue[Any]()
        val watch =
          new EscalationWatch(new EscalationTrigger(refusals = 1), () => 0L, escalated.add(_): Unit, (_, _) => ())
        val (_, choose) = recoveringEngine(on, recovery, Some(watch))
        statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
        recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Superseded)
        // the next fork choice goes on from where the import is
        choose(blocks(43))
        recovery.outcomes.last should (be(StateRecovery.Outcome.Superseded).or(be(StateRecovery.Outcome.Adopted(13))))
        on.holds(blocks(43).header, blocks.take(44))
        recovery.ended()
        escalated shouldBe empty
      }
    }
  }

  // B-1299: the head of the state stays where it was, on the very chain, and the state of no block is given out
  it should "be counted as out of reach, not as overtaken or still to come, once the state has failed closed" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import com.chipprbots.ethereum.blockchain.sync.{EscalationTrigger, EscalationWatch}
    // no peer is connected: what is refused for blocks still to come is not counted
    def escalates(on: Node, catchUp: Int, walked: () => Unit = () => ()): Boolean =
      val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 4, catchUp = catchUp, chunk = 5, walked = walked)
      val escalated = new java.util.concurrent.atomic.AtomicBoolean(false)
      val watch = new EscalationWatch(
        new EscalationTrigger(refusals = 1),
        () => 0L,
        _ => escalated.set(true),
        (_, _) => (),
        hasPeers = () => false
      )
      val (_, choose) = recoveringEngine(on, recovery, Some(watch))
      statusOf(choose(blocks(43))) shouldBe PayloadStatus.Syncing
      recovery.outcomes should have size 1
      recovery.ended()
      escalated.get()

    // from which block the chain above the head is stored, how far a catch-up reaches, and when the state fails
    val cases = Seq(
      ("the whole chain stored", 31, 100, false),
      ("a catch-up that ends below the head of the state", 31, 20, false),
      ("more blocks than a catch-up covers", 31, 7, false),
      ("the same, failed beside the walk", 31, 7, true),
      ("a header missing", 36, 100, false)
    )
    val found = cases.map { (what, storedFrom, catchUp, besideTheWalk) =>
      val on = new Node
      blocks.take(30).foreach(on.imports)
      blocks.slice(storedFrom - 1, 44).foreach(block => on.writer.storeBlockByHashOnly(block).commit())
      def fails(): Unit = on.writer.failStateClosed("a test")
      if !besideTheWalk then fails()
      val atOnce = escalates(on, catchUp, () => if besideTheWalk then fails())
      // the fault is on disk: the node started again is as it was
      val again = new Node(opened = Some(on.source))
      again.writer.stateFailedClosed shouldBe true
      (what, atOnce, escalates(again, catchUp))
    }
    found shouldBe cases.map((what, _, _, _) => (what, true, true))
  }

  // the 64 stays the bound of a branch (the user's decision): only a straight extension is caught up over
  it should "not be taken for a branch that leaves the chain, however far a catch-up covers" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val on = new Node
    blocks.take(39).foreach(on.imports)
    // five blocks beside the chain, from block 38: stored, never executed, and longer than a branch is adopted over
    val first = blocks(38).pipe(b => b.copy(header = b.header.copy(extraData = ByteString("beside".getBytes))))
    val side = blocks.slice(39, 43).foldLeft(Vector(first)) { (made, block) =>
      made :+ block.copy(header = block.header.copy(parentHash = made.last.header.hash))
    }
    side.foreach(block => on.writer.storeBlockByHashOnly(block).commit())
    val recovery = new on.Recovery(maxBlocks = 1, maxAdopted = 2, catchUp = 30, chunk = 3)
    val (_, choose) = recoveringEngine(on, recovery)
    val before = on.everything
    statusOf(choose(side.last)) shouldBe PayloadStatus.Syncing
    recovery.outcomes.last match
      case StateRecovery.Outcome.TooLong(why, None) => why should include("no extension")
      case other                                    => fail(s"not a head that cannot be reached: $other")
    recovery.adoptedBlocks shouldBe empty
    on.everything shouldBe before
  }

  it should "move nothing when it would reverse the finalized block" taggedAs (UnitTest, ConsensusTest) in {
    val on = tightNode
    val chain = blocks.take(41)
    chain.foreach(on.imports)
    val recovery = new on.Recovery(maxBlocks = 1)
    val (newPayload, choose) = recoveringEngine(on, recovery)
    // the consensus client followed 41 with 40 finalized
    val engine = on.engine(() => on.pathState.anchor.map(_.hash), recovery = Some(recovery))
    engine
      .forkchoiceUpdated(choiceTo(chain.last, chain(39).header.hash.value), None)
      .unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      .map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
    // a branch from 39: 40' to 44', whose blocks are the chain's but for their extra data
    val side = sideFrom39
    side.take(4).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
    newPayload(side(4)).status shouldBe PayloadStatus.Accepted
    // the payload's own recovery is over
    recovery.outcomes
    val before = on.everything
    val asked = recovery.tickets.size
    // a fork choice that named it before, answered SYNCING, left it the head the import path follows
    on.node.forkChoiceManager.notifyBeaconHead(choiceTo(side(4)))
    // the fork choice to its tip, a head never executed, is not consistent with the finalized block: -38002, and no
    // adoption is asked for (part 4b, the user's decision)
    choose(side(4)).left.toOption.getOrElse("") should startWith("invalid forkchoice state")
    recovery.tickets.size shouldBe asked
    // which it is no longer (B-297): the import path follows the head followed last
    on.node.forkChoiceManager.getRequestedHeadBlockHash shouldBe Some(chain.last.header.hash.value)
    // asked all the same, the adoption refuses before anything moves
    val named = new StateRecovery.Sink:
      def executed(
          block: Block,
          receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
          accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
      ): Unit = ()
      def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = fail("rejected")
      override def requestedHead: Option[ByteString] = Some(side(4).header.hash.value)
    recovery
      .requestFor(side(4).header.hash.value, named, "a test", StateRecovery.Authority.ForkChoice)
      .outcome
      .get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe a[StateRecovery.Outcome.NotAdopted]
    recovery.adoptedBlocks shouldBe empty
    on.everything shouldBe before
    on.holds(chain.last.header, chain)
  }

  // B-1145: a node started on an unfinished offline import (`state.import.accept-incomplete`): no record leads back
  "A fork choice to a sibling of the head of an unfinished offline import" should "be answered SYNCING, move nothing and leave the state open" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node(tuned = config => config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Basic)))
      val chain = blocks.take(40)
      chain.foreach(on.importsWithNoRecord(_, recordsFrom = 100))
      on.holds(chain.last.header, chain)
      on.storages.appStateStorage.getStateImportIncomplete() should not be empty
      val recovery = new on.Recovery(maxBlocks = 8)
      val (newPayload, choose) = recoveringEngine(on, recovery)
      val side = siblingOf(chain.last)
      // its parent is on the chain, and its state cannot be had: no record leads back to it
      newPayload(side).status shouldBe PayloadStatus.Syncing
      statusOf(choose(side)) shouldBe PayloadStatus.Syncing
      recovery.outcomes.last shouldBe a[StateRecovery.Outcome.NotAdopted]
      recovery.adoptedBlocks shouldBe empty
      on.holds(chain.last.header, chain)
      on.pathState.hasFailedClosed shouldBe false
      on.storages.appStateStorage.getStateFault() shouldBe None
      // and the head goes on: the next block is followed
      newPayload(blocks(40)).status shouldBe PayloadStatus.Valid
      statusOf(choose(blocks(40))) shouldBe PayloadStatus.Valid
      on.holds(blocks(40).header, blocks.take(41))
    }

  // ─── B-1177: a fork choice to an ancestor of the head ──────────────────────────────────────────────────────────────
  //
  // execution-apis paris.md engine_forkchoiceUpdatedV1 point 2 lets a client skip an update to a VALID ancestor of the
  // latest known FINALIZED block, and go-ethereum skips no other. A consensus client that takes a late block off the
  // chain names its parent, with the attributes of the payload it proposes there: skipped, the proposal is missed.

  /** A node at block 39 driven as a consensus client drives it, whose pool holds what a fork choice puts back in it; or
    * started again on `opened`, another's datadir. `writing` is the writer its fork choices are made with.
    */
  private class Proposing(
      tuning: StateConfig => StateConfig = identity,
      opened: Option[Failing] = None,
      writing: Node => BlockchainWriter = _.writer,
      escalation: Option[com.chipprbots.ethereum.blockchain.sync.EscalationWatch] = None
  ):
    import com.chipprbots.ethereum.jsonrpc.NewBlockImported
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager
    val on = new Node(opened, tuned = tuning)
    private given BlockchainConfig = on.node.blockchainConfig
    val base: Vector[Block] = blocks.take(39)
    if opened.isEmpty then base.foreach(on.imports)
    else on.reconcile() shouldBe a[StateReconciliation.Outcome.Consistent]
    val told = new java.util.concurrent.ConcurrentLinkedQueue[NewBlockImported]()
    val choices = new ForkChoiceManager(on.reader, writing(on), onNewCanonical = event => told.add(event): Unit)
    val pooled =
      new java.util.concurrent.atomic.AtomicReference[Seq[com.chipprbots.ethereum.domain.SignedTransaction]](Nil)
    private val pool = testKit.spawn(
      org.apache.pekko.actor.typed.scaladsl.Behaviors.receiveMessage[PendingTransactionsManager.Command] {
        case PendingTransactionsManager.HeadReset(_, reinject) =>
          pooled.set(reinject)
          org.apache.pekko.actor.typed.scaladsl.Behaviors.same
        case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
          replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
            com.chipprbots.ethereum.domain.SignedTransactionWithSender
              .getSignedTransactions(pooled.get(), com.chipprbots.ethereum.domain.Timestamp.Zero)
              .map(PendingTransactionsManager.PendingTransaction(_, 0L))
          )
          org.apache.pekko.actor.typed.scaladsl.Behaviors.same
        case _ => org.apache.pekko.actor.typed.scaladsl.Behaviors.same
      }
    )
    val recovery = new on.Recovery(maxBlocks = 8)
    val engine: EngineApiService =
      on.engine(
        () => on.pathState.anchor.map(_.hash),
        choices,
        recovery = Some(recovery),
        escalation = escalation,
        pool = Some(pool)
      )
    given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
    def newPayload(block: Block): PayloadStatusV1 = engine.newPayload(payloadOf(block)).unsafeRunSync()
    def choose(
        head: Block,
        finalized: ByteString = ForkChoiceManager.ZeroHash,
        attributes: Option[PayloadAttributes] = None
    ): Either[String, ForkchoiceUpdatedResponse] =
      engine
        .forkchoiceUpdated(ForkChoiceState(head.header.hash.value, finalized, finalized), attributes)
        .unsafeRunSync()
    // a head the node moves to, or is on: the update was applied, so `updateSkipped` is false (B-1208)
    def followed(head: Block, finalized: ByteString = ForkChoiceManager.ZeroHash): Unit =
      choose(head, finalized) shouldBe Right(
        ForkchoiceUpdatedResponse(PayloadStatusV1(PayloadStatus.Valid, Some(head.header.hash.value)), None)
      )
    def toldNow(): Seq[NewBlockImported] =
      val all = told.toArray(Array.empty[NewBlockImported]).toSeq
      told.clear()
      all

    def builtFor(id: ByteString): Block = engine.getPayload(id).unsafeRunSync().fold(fail(_), identity)

    /** Another block in the place of `block`: its attributes, with another randao. */
    def insteadOf(block: Block): PayloadAttributes =
      PayloadAttributes(
        block.header.unixTimestamp.toLong,
        ByteString(Array.fill[Byte](32)(0x11)),
        com.chipprbots.ethereum.domain.Address(0x42),
        withdrawals = block.body.withdrawals,
        parentBeaconBlockRoot = block.header.parentBeaconBlockRoot.map(_.value),
        slotNumber = block.header.slotNumber
      )

  /** The index of the first block a consensus client sends that carries a transaction the pool takes back (one with no
    * blobs), two blocks or more above the merge chain's end: the late block.
    */
  private lazy val lateIndex: Int = blocks.indexWhere(
    _.body.transactionList.exists(stx =>
      com.chipprbots.ethereum.domain.Transaction.blobVersionedHashes(stx.tx).isEmpty
    ),
    40
  )

  "A fork choice to an ancestor of the head" should "take a late block off the chain and build a payload on its parent, which is followed, and the late block again after" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing
      import proposing.*
      lateIndex should be > 39
      val chain = blocks.take(lateIndex)
      val late = blocks(lateIndex)
      (chain.drop(39) :+ late).foreach { block =>
        newPayload(block).status shouldBe PayloadStatus.Valid
        followed(block)
      }
      on.holds(late.header, chain :+ late)
      toldNow()
      val answer = choose(chain.last, attributes = Some(insteadOf(late)))
      answer.map(_.payloadStatus) shouldBe
        Right(PayloadStatusV1(PayloadStatus.Valid, Some(chain.last.header.hash.value)))
      // the head, the state, the best block, the index and the lookups are the parent's
      on.holds(chain.last.header, chain)
      choices.getHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      on.reader.getBlockHeaderByNumber(late.header.number.value) shouldBe None
      on.txsOf(late).foreach(on.lookup(_) shouldBe None)
      // the subscribers: the new head, once, and the late block's logs as removed
      toldNow().map(e => (e.block.header.hash, e.head, e.removed.map(_.header.hash), e.madeCanonical)) shouldBe
        Seq((chain.last.header.hash, true, Seq(late.header.hash), false))
      // the late block's transactions are in the pool again, and in the payload
      pooled.get() should not be empty
      val id = answer.toOption.flatMap(_.payloadId)
      id should not be empty
      val built = builtFor(id.get)
      built.header.parentHash shouldBe chain.last.header.hash
      built.header.number shouldBe late.header.number
      built.header.hash should not be late.header.hash
      built.body.transactionList.map(_.hash.value).toSet.intersect(on.txsOf(late).toSet) should not be empty
      newPayload(built).status shouldBe PayloadStatus.Valid
      followed(built)
      on.reader.getBestBlockHeader.map(_.hash) shouldBe Some(built.header.hash)
      // and the consensus client may go back to the late block all the same
      followed(late)
      on.holds(late.header, chain :+ late)
      on.source.offTheLock.toArray.toSeq shouldBe empty
      on.pathState.hasFailedClosed shouldBe false
    }

  it should "move the head down with no attributes, and up again to the block it left, by its records after a restart" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing
      import proposing.*
      val above = blocks.slice(39, 42)
      above.foreach { block =>
        newPayload(block).status shouldBe PayloadStatus.Valid
        followed(block)
      }
      toldNow()
      // two blocks down, one move
      val started = on.pathState.movesStarted
      followed(above.head)
      on.pathState.movesStarted shouldBe started + 1
      on.holds(above.head.header, base :+ above.head)
      toldNow().map(e => (e.block.header.hash, e.head, e.removed.map(_.header.hash), e.madeCanonical)) shouldBe
        Seq((above.head.header.hash, true, above.tail.map(_.header.hash), false))
      // the same head named again moves nothing, and tells nothing
      followed(above.head)
      on.pathState.movesStarted shouldBe started + 1
      toldNow() shouldBe empty
      // up again in the same process
      followed(above.last)
      on.holds(above.last.header, blocks.take(42))
      followed(above.head)
      // started again on the datadir a move down left: whole, and nothing to mend
      val again = new Node(opened = Some(on.source))
      again.reconcile() shouldBe a[StateReconciliation.Outcome.Consistent]
      again.holds(above.head.header, base :+ above.head)
      val second = new again.Recovery(maxBlocks = 8)
      val (_, chooseAgain) = recoveringEngine(again, second)
      // up to the block it had left, by the records: nothing is executed for it
      statusOf(chooseAgain(above.last)) shouldBe PayloadStatus.Valid
      second.executedBlocks shouldBe empty
      again.holds(above.last.header, blocks.take(42))
      statusOf(chooseAgain(above.head)) shouldBe PayloadStatus.Valid
      again.holds(above.head.header, base :+ above.head)
    }

  // go-ethereum: `block.NumberU64() < finalized.Number.Uint64()` is skipped, and the finalized block itself is not
  it should "be skipped below the finalized block, VALID with no payload, and move the head back to the finalized block itself" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing
      import proposing.*
      val above = blocks.slice(39, 42)
      above.foreach(newPayload(_).status shouldBe PayloadStatus.Valid)
      val finalized = above.head
      followed(above.last, finalized.header.hash.value)
      toldNow()
      val before = on.everything
      Seq(None, Some(insteadOf(finalized))).foreach { attributes =>
        choose(base.last, finalized = base.head.header.hash.value, attributes) shouldBe Right(
          ForkchoiceUpdatedResponse(
            PayloadStatusV1(PayloadStatus.Valid, Some(base.last.header.hash.value)),
            None,
            updateSkipped = true
          )
        )
      }
      on.everything shouldBe before
      toldNow() shouldBe empty
      choices.getHeadBlockHash shouldBe Some(above.last.header.hash.value)
      choices.getRequestedHeadBlockHash shouldBe Some(above.last.header.hash.value)
      // a safe or finalized block above the head it names is still inconsistent, and moves nothing (point 5)
      choose(finalized, finalized = above.last.header.hash.value).left.toOption.getOrElse("") should
        startWith("invalid forkchoice state")
      on.everything shouldBe before
      val answer = choose(finalized, finalized.header.hash.value, Some(insteadOf(above(1))))
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      answer.toOption.flatMap(_.payloadId) should not be empty
      on.holds(finalized.header, base :+ finalized)
    }

  it should "be answered too deep a reorg beyond 32 blocks, moving nothing, and be followed at 32" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing
      import proposing.*
      followed(base.last)
      val before = on.everything
      // whether or not it asks for a payload; and as go-ethereum answers it: the message, and the reason in the data
      Seq(None, Some(insteadOf(base(6)))).foreach { attributes =>
        choose(base(5), attributes = attributes) shouldBe
          Left(EngineApiService.TooDeepReorgPrefix + "reorg depth 33 exceeds limit 32")
      }
      import org.json4s.*
      val zero = JString("0x" + "00" * 32)
      val refused = new com.chipprbots.ethereum.consensus.engine.EngineApiController(
        engine,
        None,
        on.node.blockchainConfig
      ).handleRequest(
        com.chipprbots.ethereum.jsonrpc.JsonRpcRequest(
          "2.0",
          "engine_forkchoiceUpdatedV1",
          Some(
            JArray(
              List(
                JObject(
                  "headBlockHash" -> JString("0x" + base(5).header.hash.value.toArray.map("%02x".format(_)).mkString),
                  "safeBlockHash" -> zero,
                  "finalizedBlockHash" -> zero
                )
              )
            )
          ),
          Some(JInt(1))
        )
      ).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      refused.error shouldBe Some(
        com.chipprbots.ethereum.jsonrpc.JsonRpcError(
          -38006,
          "Too deep reorg",
          Some(JObject("err" -> JString("reorg depth 33 exceeds limit 32")))
        )
      )
      refused.result shouldBe None
      on.everything shouldBe before
      choices.getRequestedHeadBlockHash shouldBe Some(base.last.header.hash.value)
      followed(base(6))
      on.holds(base(6).header, base.take(7))
    }

  it should "be answered too deep a reorg where no record leads back to it, and count nothing against the state" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      val on = new Node(tuned = config => config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Basic)))
      val chain = blocks.take(39)
      chain.foreach(on.importsWithNoRecord(_, recordsFrom = 38))
      val told = new java.util.concurrent.atomic.AtomicInteger(0)
      val watch = new EscalationWatch(
        new EscalationTrigger(refusals = 1),
        () => System.currentTimeMillis(),
        _ => told.incrementAndGet(): Unit,
        (_, _) => ()
      )
      val (_, choose) = recoveringEngine(on, new on.Recovery(maxBlocks = 8), Some(watch))
      statusOf(choose(chain.last)) shouldBe PayloadStatus.Valid
      val before = on.everything
      choose(chain(30)).left.toOption.getOrElse("") should startWith(EngineApiService.TooDeepReorgPrefix)
      on.everything shouldBe before
      told.get shouldBe 0
      on.pathState.hasFailedClosed shouldBe false
      on.node.forkChoiceManager.getRequestedHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      // as far as the records go, it is followed
      statusOf(choose(chain(36))) shouldBe PayloadStatus.Valid
      on.holds(chain(36).header, chain.take(37))
    }

  // The p2p import commits blocks past the head a consensus client that is behind has named: it is not pulled down
  it should "be skipped while the head is one an import has taken past the last fork choice" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing
      import proposing.*
      followed(base.last)
      on.imports(blocks(39))
      val before = on.everything
      Seq(base(37), base.last).foreach { head =>
        choose(head, attributes = Some(insteadOf(blocks(39)))) shouldBe Right(
          ForkchoiceUpdatedResponse(
            PayloadStatusV1(PayloadStatus.Valid, Some(head.header.hash.value)),
            None,
            updateSkipped = true
          )
        )
        on.everything shouldBe before
      }
      // named by the consensus client, it is a head like any other
      followed(blocks(39))
      followed(base(37))
      on.holds(base(37).header, base.take(38))
    }

  // The first fork choice of a process may be the one that takes the late block off: the proposal is not missed for it
  it should "take a late block off and build on its parent when it is the first fork choice after a restart" taggedAs
    (UnitTest, ConsensusTest) in {
      val before = new Proposing
      val late = blocks(40)
      Seq(blocks(39), late).foreach { block =>
        before.newPayload(block).status shouldBe PayloadStatus.Valid
        before.followed(block)
      }
      val proposing = new Proposing(opened = Some(before.on.source))
      import proposing.*
      val answer = choose(blocks(39), attributes = Some(insteadOf(late)))
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      on.holds(blocks(39).header, blocks.take(40))
      val id = answer.toOption.flatMap(_.payloadId)
      id should not be empty
      val built = builtFor(id.get)
      built.header.parentHash shouldBe blocks(39).header.hash
      newPayload(built).status shouldBe PayloadStatus.Valid
      followed(built)
    }

  // A head an import made is not the consensus client's after a restart either
  it should "be skipped after a restart on a head that an import made" taggedAs
    (UnitTest, ConsensusTest) in {
      val before = new Proposing
      before.followed(before.base.last)
      before.on.imports(blocks(39))
      val proposing = new Proposing(opened = Some(before.on.source))
      import proposing.*
      choose(base.last, attributes = Some(insteadOf(blocks(39)))).map(_.payloadId) shouldBe Right(None)
      on.holds(blocks(39).header, blocks.take(40))
    }

  // One block a batch, killed after each of its writes: whole wherever it stopped, and made again by the retry
  it should "be whole after a kill at any write of it, and be followed when it is made again" taggedAs
    (UnitTest, ConsensusTest) in {
      val tuning = (config: StateConfig) => config.copy(maxBlocksPerMoveBatch = 1)
      val first = new Proposing(tuning)
      first.followed(first.base.last)
      val source = first.on.source
      val target = blocks(35)
      val stoppedAt = scala.collection.mutable.Set.empty[BigInt]
      def killedAfter(writes: Int, running: Proposing): Unit =
        source.writesLeft.set(writes)
        val answer = scala.util.Try(running.choose(target)).toOption.flatMap(_.toOption)
        val whole = source.writesLeft.get() >= 0
        source.writesLeft.set(Int.MaxValue)
        withClue(s"killed after $writes writes: ") {
          val again = new Proposing(tuning, opened = Some(source))
          val at = again.on.reader.getBestBlockNumber
          stoppedAt += at
          again.on.holds(blocks(at.toInt - 1).header, blocks.take(at.toInt))
          val made = again.choose(target, attributes = Some(again.insteadOf(blocks(36))))
          made.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
          made.toOption.flatMap(_.payloadId) should not be empty
          again.on.holds(target.header, blocks.take(36))
          if whole then answer.map(_.payloadStatus.status) shouldBe Some(PayloadStatus.Valid)
          else
            again.followed(again.base.last)
            killedAfter(writes + 1, again)
        }
      killedAfter(0, first)
      // before the move, between any two of its batches, and after it
      stoppedAt.toSet shouldBe Set(39, 38, 37, 36).map(BigInt(_))
    }

  it should "be refused as this node's fault when a record it needs is lost, and counted as one" taggedAs
    (UnitTest, ConsensusTest) in {
      import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
      import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
      val asked =
        new java.util.concurrent.ConcurrentLinkedQueue[com.chipprbots.ethereum.db.storage.pathstate.EscalationKind]()
      val watch = new EscalationWatch(
        new EscalationTrigger(refusals = 2),
        () => System.currentTimeMillis(),
        kind => asked.add(kind): Unit,
        (_, _) => ()
      )
      val proposing = new Proposing(escalation = Some(watch))
      import proposing.*
      followed(base.last)
      on.source.update(
        Seq(
          DataSourceUpdateOptimized(
            Namespaces.StateChangesetNamespace,
            Seq(ChangesetStorage.undoKey(base.last.header.number.value, base.last.header.hash.value)),
            Nil
          )
        )
      )
      // the first finds the record gone, and closes the state; the second finds it closed
      (1 to 2).foreach { _ =>
        choose(base(36)).map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Syncing)
        on.pathState.hasFailedClosed shouldBe true
        on.reader.getBestBlockNumber shouldBe BigInt(39)
      }
      asked.toArray.toSeq shouldBe Seq(com.chipprbots.ethereum.db.storage.pathstate.EscalationKind.LocalFault)
    }

  // A node that synced with SNAP has no state below its pivot
  it should "be answered too deep a reorg below the block a SNAP sync began the state at, and be followed down to it" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing
      import proposing.*
      followed(base.last)
      on.putAppState(
        AppStateStorage.Keys.StateOrigin,
        com.chipprbots.ethereum.db.storage.pathstate.StateAnchor.encode(refOf(base(30).header))
      )
      val before = on.everything
      choose(base(29)).left.toOption.getOrElse("") should startWith(EngineApiService.TooDeepReorgPrefix)
      on.everything shouldBe before
      on.pathState.hasFailedClosed shouldBe false
      followed(base(30))
      on.holds(base(30).header, base.take(31))
    }

  // Between the Engine API's look and the move, which it does under the locks of the state
  it should "leave the head on a block an import commits just before the move" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing(writing = on => racingAt(on, 2)(on.imports(blocks(39))))
      import proposing.*
      followed(base.last)
      choose(base(36), attributes = Some(insteadOf(base(37)))) shouldBe Right(
        ForkchoiceUpdatedResponse(
          PayloadStatusV1(PayloadStatus.Valid, Some(base(36).header.hash.value)),
          None,
          updateSkipped = true
        )
      )
      on.holds(blocks(39).header, blocks.take(40))
      on.pathState.hasFailedClosed shouldBe false
      // the head that was skipped is not left as the one asked for: import follows the head asked for, and this one
      // is behind the chain the node is on (B-1218)
      choices.getRequestedHeadBlockHash shouldBe Some(base.last.header.hash.value)
    }

  it should "go back while the next payload is executed, which is followed after" taggedAs
    (UnitTest, ConsensusTest) in {
      lazy val proposing: Proposing =
        new Proposing(writing =
          on => racingAt(on, 2)(proposing.newPayload(blocks(39)).status shouldBe PayloadStatus.Valid)
        )
      import proposing.*
      followed(base.last)
      followed(base(36))
      on.holds(base(36).header, base.take(37))
      // its layer stood on the head that was left, and went with it: it is executed again when it is named (C4d part 3;
      // the node waits for a recovery this short before it answers, B-1139)
      choose(blocks(39)).map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Syncing)
      recovery.outcomes should have size 1
      followed(blocks(39))
      on.holds(blocks(39).header, blocks.take(40))
    }

  // The depth is that of the move, not of the look before it: block 5 is 28 below the head when the fork choice is
  // looked at, and 33 below once another fork choice has taken the head up to block 38 just before the move. Until
  // B-1208 this test never reached its race: the head had not been set by a fork choice, so both of its calls were
  // answered at the first look (beacon).
  it should "be held to 32 blocks of the move itself, when the head goes up just before it" taggedAs
    (UnitTest, ConsensusTest) in {
      val raced = new java.util.concurrent.atomic.AtomicBoolean(false)
      val proposing = new Proposing(writing =
        on =>
          // the third move: after the two below, which put the head on block 33 by fork choices
          racingAt(on, 3) {
            val up = blocks(38).header.hash.value
            new ForkChoiceManager(on.reader, on.writer)
              .applyForkChoiceState(
                ForkChoiceState(up, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash)
              ) shouldBe
              Right(())
            raced.set(true)
          }
      )
      import proposing.*
      followed(base.last)
      followed(base(33))
      choose(base(5)) shouldBe Left(EngineApiService.TooDeepReorgPrefix + "reorg depth 33 exceeds limit 32")
      raced.get shouldBe true
      on.holds(base.last.header, base)
    }

  // go-ethereum's forkchoiceLock: one made while another moves the head is made after it, not skipped
  it should "be made after the fork choice under way, and both be followed" taggedAs
    (UnitTest, ConsensusTest) in {
      val second = new java.util.concurrent.atomic.AtomicReference[java.util.concurrent.Future[Any]]()
      val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
      lazy val proposing: Proposing =
        new Proposing(writing =
          on =>
            racingAt(on, 2) {
              second.set(pool.submit(() => proposing.choose(blocks(35)): Any))
              // it has begun, and waits for this one
              while !proposing.choices.hasWaiting do Thread.onSpinWait()
            }
        )
      import proposing.*
      try
        followed(base.last)
        followed(base(37))
        second.get().get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe Right(
          ForkchoiceUpdatedResponse(PayloadStatusV1(PayloadStatus.Valid, Some(blocks(35).header.hash.value)), None)
        )
        on.holds(blocks(35).header, blocks.take(36))
        choices.getHeadBlockHash shouldBe Some(blocks(35).header.hash.value)
      finally pool.shutdownNow(): Unit
    }

  it should "neither begin nor end a wait of an archive for its operator" taggedAs
    (UnitTest, ConsensusTest) in {
      val archive = new ArchiveAndASideChain(sideBlocks = 1)
      import archive.*
      Seq(38, 34).foreach(at =>
        choose(blocks(at), attributes = false).payloadStatus.status shouldBe PayloadStatus.Valid
      )
      on.holds(blocks(34).header, blocks.take(35))
      holds.held shouldBe None
      handedOn.isEmpty shouldBe true
    }

  it should "move the head down, and up again, on an archive" taggedAs
    (UnitTest, ConsensusTest) in {
      val proposing = new Proposing(config =>
        config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Archive), archiveViewReach = 4)
      )
      import proposing.*
      val above = blocks.slice(39, 41)
      above.foreach(newPayload(_).status shouldBe PayloadStatus.Valid)
      followed(above.last)
      followed(base(35))
      on.holds(base(35).header, base.take(36))
      followed(above.last)
      on.holds(above.last.header, blocks.take(41))
    }

  "A fork choice to a head never executed" should "be -38002 when its chain names another block below the finalized one, and not when its chain is not known there" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(41)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      given cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
      def choose(head: Block) = engine.forkchoiceUpdated(choiceTo(head), None).unsafeRunSync()
      engine
        .forkchoiceUpdated(choiceTo(chain.last, chain(39).header.hash.value), None)
        .unsafeRunSync()
        .map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      // a block at 39, below the finalized 40, beside the 39 the index names: stored and never executed
      val beside = siblingOf(chain(38))
      on.writer.storeBlockByHashOnly(beside).commit()
      choose(beside).left.toOption.getOrElse("") should startWith("invalid forkchoice state")
      // a block whose parent is not known: its chain says nothing of the finalized block
      val unknown = blocks(44).pipe(b =>
        b.copy(header = b.header.copy(parentHash = com.chipprbots.ethereum.domain.BlockHash(unknownHash(5))))
      )
      on.writer.storeBlockByHashOnly(unknown).commit()
      statusOf(choose(unknown)) shouldBe PayloadStatus.Syncing
      // with nothing named at 39 (a resync from an older checkpoint), the block beside it says nothing either
      on.dropIndex(39)
      statusOf(choose(beside)) shouldBe PayloadStatus.Syncing
    }

  "Whether a state is held" should "say so of the anchor, a block behind it, an executed block and one on it, a side block behind the anchor, and of nothing else" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(40)
      chain.foreach(on.imports)
      val engine = on.engine(() => on.pathState.anchor.map(_.hash))
      def newPayload(block: Block) =
        engine.newPayload(payloadOf(block)).unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      val side = siblingOf(chain.last)
      Seq(blocks(40), blocks(41), side).foreach(block => newPayload(block).status shouldBe PayloadStatus.Valid)
      Seq(chain.last, chain(37), chain(20), blocks(40), blocks(41), side).foreach { block =>
        withClue(s"block ${block.header.number.value}: ")(
          on.pathState.stateAvailable(refOf(block.header)) shouldBe true
        )
      }
      // a layer gone, and what stood on it; a block never executed; a block of no chain
      on.writer.dropForwardLayer(blocks(40).header.hash.value)
      on.pathState.stateAvailable(refOf(blocks(40).header)) shouldBe false
      on.pathState.stateAvailable(refOf(blocks(41).header)) shouldBe false
      on.pathState.stateAvailable(refOf(blocks(44).header)) shouldBe false
      on.pathState.stateAvailable(BlockRef(unknownHash(3), 40, unknownHash(4))) shouldBe false
      // asked under the state lock: refused, as it reads records
      an[IllegalStateException] should be thrownBy on.pathState.lock.locked("a test")(
        on.pathState.stateAvailable(refOf(chain.last.header))
      )
      // a state that failed closed holds nothing
      on.writer.failStateClosed("a test")
      on.pathState.stateAvailable(refOf(chain.last.header)) shouldBe false
    }

  // T156, in process: the node stops between newPayload(B) and forkchoiceUpdated(B), and starts again with no peers
  // on the same datadir. The layer of B went with it; B is executed again, and the consensus client reaches VALID.
  "A node started again between a payload and its fork choice" should "execute the payload again and follow the fork choice, with no sync" taggedAs
    (UnitTest, ConsensusTest) in {
      val first = new Node
      val chain = blocks.take(39)
      chain.foreach(first.imports)
      val (forty, fortyOne) = (blocks(39), blocks(40))
      first
        .engine(() => first.pathState.anchor.map(_.hash))
        .newPayload(payloadOf(forty))
        .unsafeRunSync()(using
          cats.effect.unsafe.IORuntime.global
        )
        .status shouldBe PayloadStatus.Valid
      // started again on the same datadir: what was on disk is as the first node left it
      val again = new Node(opened = Some(first.source))
      again.reconcile() shouldBe a[StateReconciliation.Outcome.Consistent]
      again.pathState.stateAvailable(refOf(forty.header)) shouldBe false
      val recovery = new again.Recovery(maxBlocks = 8)
      val (newPayload, choose) = recoveringEngine(again, recovery)
      // the fork choice to B: SYNCING, and B executed again; then VALID
      statusOf(choose(forty)) shouldBe PayloadStatus.Syncing
      recovery.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(1))
      statusOf(choose(forty)) shouldBe PayloadStatus.Valid
      again.holds(forty.header, chain :+ forty)
      // and the variant: the next payload comes first, ACCEPTED (neither VALID nor INVALID), and its fork choice VALID
      val third = new Node(opened = Some(again.source))
      val more = new third.Recovery(maxBlocks = 8)
      val (thirdPayload, thirdChoice) = recoveringEngine(third, more)
      newPayload(fortyOne).status shouldBe PayloadStatus.Valid
      third.pathState.stateAvailable(refOf(fortyOne.header)) shouldBe false
      thirdPayload(blocks(41)).status shouldBe PayloadStatus.Accepted
      more.outcomes shouldBe Seq(StateRecovery.Outcome.Recovered(2))
      statusOf(thirdChoice(blocks(41))) shouldBe PayloadStatus.Valid
      third.holds(blocks(41).header, chain :+ forty :+ fortyOne :+ blocks(41))
    }

  // C4d part 1 (T160, T171): the finalized block a fork choice names, kept with the move that followed it.
  "The finalized block" should "be the fork choice's once its head is followed, kept across a restart, and held to by a move" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      on.pathState.finalizedBlock shouldBe None
      // a fork choice refused names nothing: the next block committed in place since the look at the head
      on.imports(blocks(4))
      val withFinality =
        ForkChoiceState(chain.last.header.hash.value, chain(1).header.hash.value, chain(1).header.hash.value)
      on.node.forkChoiceManager.applyForkChoiceState(withFinality) shouldBe Left(ForkChoiceManager.Refusal.Syncing)
      on.pathState.finalizedBlock shouldBe None
      on.storages.appStateStorage.getStateFinalized() shouldBe None
      // one followed names it, in the batch that confirmed the head
      val head = blocks(4)
      val followed = ForkChoiceState(head.header.hash.value, chain(1).header.hash.value, chain(1).header.hash.value)
      on.node.forkChoiceManager.applyForkChoiceState(followed) shouldBe Right(())
      val named = FinalizedBlock(chain(1).header.number.value, chain(1).header.hash.value)
      on.pathState.finalizedBlock shouldBe Some(named)
      on.storages.appStateStorage.getStateFinalized() shouldBe Some(named)
      on.source.offTheLock.toArray.toSeq shouldBe empty
      // the zero hash names none, and leaves it
      on.node.forkChoiceManager.applyForkChoiceState(
        ForkChoiceState(head.header.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash)
      ) shouldBe Right(())
      on.pathState.finalizedBlock shouldBe Some(named)
      // one below it is taken, as go-ethereum takes it (logged): on the held state's chain it only loosens what is kept
      val lower = ForkChoiceState(head.header.hash.value, chain.head.header.hash.value, chain.head.header.hash.value)
      on.node.forkChoiceManager.applyForkChoiceState(lower) shouldBe Right(())
      on.pathState.finalizedBlock shouldBe Some(FinalizedBlock(1, chain.head.header.hash.value))
      on.node.forkChoiceManager.applyForkChoiceState(followed) shouldBe Right(())
      on.pathState.finalizedBlock shouldBe Some(named)
      // a store opened again on the datadir holds it, and a move does not reverse it
      val reopened = new PathStateStorage(new PathNodeStorage(on.source), on.storages.appStateStorage)
      reopened.finalizedBlock shouldBe Some(named)
      // a row it cannot read is no absent block: a store is not opened over it
      val unreadable = new Failing
      unreadable.update(
        Seq(
          DataSourceUpdate(
            Namespaces.AppStateNamespace,
            Nil,
            Seq(AppStateStorage.Keys.StateFinalized.getBytes.toIndexedSeq -> "v1:not-a-block".getBytes.toIndexedSeq)
          )
        )
      )
      an[IllegalStateException] should be thrownBy new PathStateStorage(
        new PathNodeStorage(unreadable),
        new AppStateStorage(unreadable)
      )
      val before = on.everything
      (the[ReorgTooDeep] thrownBy on.move(chain.head.header)).reason shouldBe ReorgRefusal.Finalized
      on.everything shouldBe before
      // and above it a move goes as before
      on.move(chain(1).header) shouldBe a[PathStateStorage.MoveOutcome.Moved]
      on.holds(chain(1).header, chain.take(2))
    }

  // C4b part 4 (T150): the reconciliation at start. The block whose state is held wins, always (vault, forge): the
  // best block and the index are made its own, and nothing else is written.
  private def unknownHash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))

  "The reconciliation at start" should "make the best block and the index the held block's when the best block is above it, and the chain go on" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      on.move(chain(1).header)
      // a best block left above the state, with the index up to it and the lookups of its blocks' transactions
      chain.drop(2).foreach(b => on.putIndex(b.header.number.value, b.header.hash.value))
      val above = chain.drop(2).flatMap { b =>
        b.body.transactionList.zipWithIndex.map { (tx, i) =>
          on.storages.transactionMappingStorage
            .put(
              tx.hash.value,
              com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation(b.header.hash.value, i)
            )
            .commit()
          tx.hash.value
        }
      }
      above should not be empty
      on.putBest(chain.last.header.hash.value, chain.last.header.number.value)
      val before = on.outsideTheHead
      // what was staged above was written off the lock on purpose: the watch is of the reconciliation's own writes
      on.source.offTheLock.clear()
      on.reconcile() match
        case StateReconciliation.Outcome.Reconciled(anchor, from, _, removed, _) =>
          (anchor, from.number, removed) shouldBe (refOf(chain(1).header), chain.last.header.number.value, 3)
        case other => fail(s"not reconciled: $other")
      on.holds(chain(1).header, chain.take(2))
      on.outsideTheHead shouldBe before
      on.source.offTheLock.toArray.toSeq shouldBe empty
      // a transaction of a block above the state is looked up in no block
      above.foreach(tx => on.lookup(tx) shouldBe None)
      // once: a second start writes nothing
      val writes = on.source.writes.get
      on.reconcile() shouldBe StateReconciliation.Outcome.Consistent(refOf(chain(1).header))
      on.source.writes.get shouldBe writes
      // and the blocks above come back as blocks to execute, not as blocks already there
      chain.drop(2).foreach(on.imports)
      on.holds(chain.last.header, chain)
      on.node.forkChoiceManager.applyForkChoiceState(choiceOf(chain.last, chain)) shouldBe Right(())
    }

  it should "make them the held block's whatever the best block was: below it, on another branch, with no hash, unknown" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(4)
      val shapes: Seq[(String, Node => Unit)] = Seq(
        "below" -> { on =>
          on.putBest(chain(1).header.hash.value, 2)
          Seq(3, 4).foreach(n => on.dropIndex(n))
        },
        "on another branch" -> { on =>
          val side = siblingOf(chain(2))
          on.storages.blockHeadersStorage.put(side.header.hash.value, side.header).commit()
          on.putIndex(3, side.header.hash.value)
          on.dropIndex(4)
          on.putBest(side.header.hash.value, 3)
        },
        "with no hash" -> (_.putBest(ByteString.empty, 7)),
        "unknown" -> { on =>
          on.putIndex(9, unknownHash(9))
          on.putBest(unknownHash(9), 9)
        }
      )
      shapes.foreach { (shape, stage) =>
        withClue(s"a best block $shape: ") {
          val on = new Node
          chain.foreach(on.imports)
          stage(on)
          val before = on.outsideTheHead
          on.reconcile() shouldBe a[StateReconciliation.Outcome.Reconciled]
          on.holds(chain.last.header, chain)
          on.outsideTheHead shouldBe before
          on.reconcile() shouldBe StateReconciliation.Outcome.Consistent(refOf(chain.last.header))
        }
      }
    }

  // I6: the walk does not stop at the first entry that matches, and entries above a gap are found
  it should "hold the index to the held block's ancestry with the best block in place: a side entry under matching ones, a hole, an entry above a gap" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      // a side block at height 2 that holds the transactions the chain includes at height 3 (beacon)
      val side = siblingOf(chain(1)).copy(body = chain(2).body)
      on.storages.blockHeadersStorage.put(side.header.hash.value, side.header).commit()
      on.storages.blockBodiesStorage.put(side.header.hash.value, side.body).commit()
      on.putIndex(2, side.header.hash.value)
      on.dropIndex(4)
      on.putIndex(8, unknownHash(8))
      val before = on.outsideTheHead
      on.reconcile() match
        case StateReconciliation.Outcome.Reconciled(_, from, rewritten, removed, _) =>
          (from.number, rewritten, removed) shouldBe (chain.last.header.number.value, 2, 1)
        case other => fail(s"not reconciled: $other")
      on.holds(chain.last.header, chain)
      on.outsideTheHead shouldBe before
      // a transaction of the side block that the chain includes higher up is looked up in the block that includes it
      val shared = on.txsOf(chain(2))
      shared should not be empty
      shared.foreach(tx => on.lookup(tx) shouldBe Some(chain(2).header.hash.value))
    }

  it should "leave what lies past its window and its cap, as it says" taggedAs (UnitTest, ConsensusTest) in {
    val on = new Node
    val chain = blocks.take(5)
    chain.foreach(on.imports)
    val side = siblingOf(chain(0))
    on.storages.blockHeadersStorage.put(side.header.hash.value, side.header).commit()
    on.putIndex(1, side.header.hash.value) // four blocks below the held one: past a window of two
    on.putIndex(6, unknownHash(6)) // the first height above: within a cap of two
    on.putIndex(8, unknownHash(8)) // three above: past it
    StateReconciliation.run(
      on.storages.appStateStorage,
      on.pathState,
      on.reader,
      on.writer,
      testMode = false,
      window = 2,
      scanAbove = 2
    ) match
      case StateReconciliation.Outcome.Reconciled(_, _, rewritten, removed, _) => (rewritten, removed) shouldBe (0, 1)
      case other                                                               => fail(s"not reconciled: $other")
    on.reader.getCanonicalHashByNumber(1).map(_.value) shouldBe Some(side.header.hash.value)
    on.reader.getCanonicalHashByNumber(6) shouldBe None
    on.reader.getCanonicalHashByNumber(8).map(_.value) shouldBe Some(unknownHash(8))
  }

  // Beacon, part 4's read: after the head is lowered at start, the consensus layer's head is above it. Its fork choice is
  // answered SYNCING with nothing written, and its head is recorded as the one asked for.
  it should "leave the Engine API following the consensus layer's head above it, along the records kept" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      on.move(chain(1).header)
      chain.drop(2).foreach(b => on.putIndex(b.header.number.value, b.header.hash.value))
      on.putBest(chain.last.header.hash.value, chain.last.header.number.value)
      on.reconcile() shouldBe a[StateReconciliation.Outcome.Reconciled]
      // what was staged above was written off the lock on purpose: the watch is of what follows
      on.source.offTheLock.clear()
      val answer = on
        .engine(() => on.pathState.anchor.map(_.hash))
        .forkchoiceUpdated(choiceOf(chain.last, chain), None)
        .unsafeRunSync()(using cats.effect.unsafe.IORuntime.global)
      // the blocks above the head it was lowered to kept their records: the fork choice moves the head back up along
      // them (C4d part 2b)
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      on.node.forkChoiceManager.getRequestedHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      on.node.forkChoiceManager.getHeadBlockHash shouldBe Some(chain.last.header.hash.value)
      on.holds(chain.last.header, chain)
      on.source.offTheLock.toArray.toSeq shouldBe empty
    }

  it should "refuse what it cannot mend, writing nothing, and leave test mode's reset residue to the next reset" taggedAs
    (UnitTest, ConsensusTest) in {
      val chain = blocks.take(3)
      def staged(stage: Node => Unit): Node =
        val on = new Node
        chain.foreach(on.imports)
        stage(on)
        on
      // the held block's header gone: refused; in test mode, a reset that stopped between its two writes
      val noHeader = staged(on => on.storages.blockHeadersStorage.remove(chain.last.header.hash.value).commit())
      val writes = noHeader.source.writes.get
      val everything = noHeader.everything
      (the[IllegalStateException] thrownBy noHeader.reconcile()).getMessage should include("is not stored")
      noHeader.reconcile(testMode = true) shouldBe
        StateReconciliation.Outcome.LeftForTheReset(refOf(chain.last.header))
      noHeader.source.writes.get shouldBe writes
      noHeader.everything shouldBe everything
      // the anchor's row naming another state root than its header
      val contradicted = staged(on =>
        on.putAppState(
          com.chipprbots.ethereum.db.storage.pathstate.StateAnchor.Key,
          com.chipprbots.ethereum.db.storage.pathstate.StateAnchor
            .encode(refOf(chain.last.header).copy(stateRoot = unknownHash(1)))
        )
      )
      val beforeContradicted = contradicted.everything
      (the[IllegalStateException] thrownBy contradicted.reconcile()).getMessage should include("its header says")
      contradicted.everything shouldBe beforeContradicted
      // the held block's weight gone
      val noWeight = staged(on => on.storages.chainWeightStorage.remove(chain.last.header.hash.value).commit())
      (the[IllegalStateException] thrownBy noWeight.reconcile()).getMessage should include("chain weight")
      // no anchor: nothing to do, unless the datadir says it was synced
      val noAnchor = staged(on => on.dropAppState(com.chipprbots.ethereum.db.storage.pathstate.StateAnchor.Key))
      noAnchor.reconcile() shouldBe StateReconciliation.Outcome.NoAnchor
      noAnchor.storages.appStateStorage.snapSyncDone().commit()
      (the[IllegalStateException] thrownBy noAnchor.reconcile()).getMessage should include("SNAP")
      // no stamp: not this layout's datadir, the loader's to judge
      val noStamp = staged(on => on.dropAppState(com.chipprbots.ethereum.db.storage.pathstate.StateLayout.Key))
      noStamp.reconcile() shouldBe StateReconciliation.Outcome.NotOnTheUnifiedLayout
    }

  it should "write nothing when its batch fails, and mend the datadir at the next start" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      on.putBest(chain(1).header.hash.value, 2)
      val before = on.everything
      on.source.fails = true
      an[java.io.IOException] should be thrownBy on.reconcile()
      on.source.fails = false
      on.everything shouldBe before
      on.reconcile() shouldBe a[StateReconciliation.Outcome.Reconciled]
      on.holds(chain.last.header, chain)
    }

  // Beacon 5b: behind the source ratchet and the refusals, the writes themselves. Every flow that is reached on the
  // unified layout writes the best block and the index under the state lock, or not at all.
  "Every write of the head on the unified layout" should "be made under the state lock: commits, moves, the fork choice" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.take(4).foreach(on.imports)
      val choices = on.node.forkChoiceManager
      choices.applyForkChoiceState(choiceOf(chain(3), chain)) shouldBe Right(())
      on.move(chain(1).header)
      val competing = siblingOf(chain(2))
      on.imports(competing)
      // across the fork, along the competing block's record and the old chain's records (C4d part 2b)
      choices.applyForkChoiceState(choiceOf(chain(3), chain)) shouldBe Right(())
      on.move(chain(3).header)
      on.imports(chain(4))
      choices.applyForkChoiceState(choiceOf(chain(4), chain)) shouldBe Right(())
      on.holds(chain(4).header, chain)
      on.source.offTheLock.toArray.toSeq shouldBe empty

      // and the watch sees a write that is not: the best block's rows written alone
      val appState = on.node.storagesInstance.storages.appStateStorage
      appState.putBestBlockInfo(appState.getBestBlockInfo()).commit()
      on.source.offTheLock.toArray.toSeq.toSet shouldBe bestBlockKeys
    }

  "A batch that moves the head" should "not be written over a best block that another writer moved alone" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.take(4).foreach(on.imports)
      // a writer that moves the best block without the state (a defect the guards above are there to stop)
      val appState = on.node.storagesInstance.storages.appStateStorage
      appState
        .putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(chain(1).header.hash.value, 2))
        .commit()
      val before = on.everything
      // neither a block's commit nor a move is written over it
      (the[IllegalStateException] thrownBy on.imports(chain(4))).getMessage should
        include("is not the block the state is held at")
      // (contract code is kept by its hash as a block is executed, outside its batch, on either layout: nothing of the
      // head is in it)
      val code = com.chipprbots.ethereum.db.storage.Namespaces.CodeNamespace.head
      val after = on.everything
      val changed = (after.keySet ++ before.keySet).filter(key => after.get(key) != before.get(key))
      changed.filterNot(_.head == code) shouldBe empty
      val beforeMove = on.everything
      (the[IllegalStateException] thrownBy on.move(chain(1).header)).getMessage should
        include("is not the block the state is held at")
      on.everything shouldBe beforeMove
      on.pathState.moveInProgress shouldBe false
      // nor the caller's rows for the head as it is: a move to the block the state is at
      (the[IllegalStateException] thrownBy on.move(on.headerOf(on.pathState.anchor.get))).getMessage should
        include("is not the block the state is held at")
      on.everything shouldBe beforeMove
      // the best block's own hash with another number is no less a best block moved alone
      val anchor = on.pathState.anchor.get
      appState
        .putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(anchor.hash, anchor.number + 1))
        .commit()
      val beforeAgain = on.everything
      an[IllegalStateException] should be thrownBy on.move(chain(1).header)
      on.everything shouldBe beforeAgain
    }

  "A move in the node" should "not be written without the rows that move the best block with the state" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(4)
      chain.foreach(on.imports)
      val before = on.everything
      (the[IllegalStateException] thrownBy on.pathState.moveHead(
        refOf(chain(1).header),
        on.link,
        _ => None
      )).getMessage should
        include("without the rows that move the best block")
      on.everything shouldBe before
      on.holds(chain.last.header, chain)
    }

  "The link a move is planned from" should "be the header stored under a hash, and never a row of the index of blocks by number" taggedAs
    (UnitTest, ConsensusTest) in {
      val on = new Node
      val chain = blocks.take(5)
      chain.foreach(on.imports)
      val storages = on.node.storagesInstance.storages
      // a reader whose index of blocks by number throws at every read
      val numbers = new com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage(on.source):
        override def get(key: BigInt): Option[com.chipprbots.ethereum.db.storage.BlockHeadersStorage.BlockHeaderHash] =
          throw new IllegalStateException(s"the index of blocks by number was read, at $key")
      val byHashOnly = new com.chipprbots.ethereum.domain.BlockchainReader(
        storages.blockHeadersStorage,
        storages.blockBodiesStorage,
        numbers,
        storages.receiptStorage,
        storages.appStateStorage,
        storages.chainWeightStorage,
        storages.blockAccessListStorage,
        storages.pathStateStorage
      )
      val head = chain.last.header
      byHashOnly.headerLink(head.hash.value) shouldBe Some(HeadMovePlan.Link(refOf(head), head.parentHash.value))
      byHashOnly.headerLink(ByteString(new Array[Byte](32))) shouldBe None
      byHashOnly.ancestorAt(head, 2).map(_.hash) shouldBe Some(chain(1).header.hash)
      byHashOnly.ancestorAt(head, head.number.value).map(_.hash) shouldBe Some(head.hash)
      byHashOnly.ancestorAt(chain(1).header, 4) shouldBe None
      // a move down planned and made by that link alone
      on.pathState.moveHead(
        refOf(chain(1).header),
        byHashOnly.headerLink,
        c => Some(on.writer.canonicalHeadUpdate(on.headerOf(c.head), on.reader).batch)
      )
      on.holds(chain(1).header, chain.take(2))

      // a header stored under a hash that is not its own is no link, and no ancestor is found through one
      val headers = storages.blockHeadersStorage
      val elsewhere = ByteString(Array.fill[Byte](32)(7))
      headers.put(elsewhere, chain(1).header).commit()
      byHashOnly.headerLink(elsewhere) shouldBe None
      headers.put(chain(1).header.hash.value, chain(2).header).commit()
      byHashOnly.ancestorAt(head, 1) shouldBe None
    }
