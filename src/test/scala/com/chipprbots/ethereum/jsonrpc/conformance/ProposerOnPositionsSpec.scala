package com.chipprbots.ethereum.jsonrpc.conformance

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.consensus.engine.BuiltBlock
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.consensus.engine.PayloadStatus
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.ChangesetStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.db.storage.pathstate.undoOf
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.jsonrpc.BlobTxSidecar
import com.chipprbots.ethereum.jsonrpc.TestingService
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockResult
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.HeaderTrustingBlockExecution
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobSidecar
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 018 Track C, C3c (T102, T106, T111, T114): a block is BUILT on the unified state layout from its parent's state
  * under a layer of the build's own, and nothing of the build reaches the disk.
  *
  * The chain is the execution-apis test chain ([[RpcCompatNode]]), from the merge to Amsterdam: withdrawals, the system
  * calls of each fork, deposit and request contracts, block access lists. Each of its post-merge blocks is built again
  * on the unified layout by the node's one builder (`EngineApiService.buildBlockOnParent`), from the block's own
  * inputs, and must come out as that block: the same hash, so the same state root, receipts root, requests hash and
  * access-list hash. The block is then imported, which executes it once more on a staged layer and commits it; so the
  * builder is held to the fixture and to import at every height.
  *
  * Around each build the whole datadir is compared: no row of the position store, no node of the hash store, no
  * changeset record, no AppState key, no block. The one thing a build writes is contract code, which is kept by its
  * hash on both layouts and is the same bytes import writes.
  */
class ProposerOnPositionsSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit
  private given org.apache.pekko.actor.typed.Scheduler = system.scheduler

  private trait Shared(source: EphemDataSource) extends EphemDataSourceComponent:
    override val dataSource: EphemDataSource = source

  /** Block execution that counts what the builder asks of it, and throws what a test queued before it answers. */
  final private class Watched(node: RpcCompatNode)
      extends HeaderTrustingBlockExecution(
        node.blockchain,
        node.blockchainReader,
        node.blockchainWriter,
        node.storagesInstance.storages.evmCodeStorage,
        node.mining.blockPreparator,
        new BlockValidation(node.mining, node.blockchainReader, node.blockQueue)
      ):
    @volatile var proposerCalls = 0
    @volatile var faults: List[Throwable] = Nil

    /** Failures of an execution that no transaction explains, each answered once in place of the execution. */
    @volatile var refusals: List[BlockExecutionError] = Nil
    override def executeForProposer(
        block: Block
    )(implicit blockchainConfig: BlockchainConfig): Either[BlockExecutionError, BlockResult] =
      proposerCalls += 1
      faults match
        case next :: rest =>
          faults = rest
          throw next
        case Nil =>
          refusals match
            case refusal :: rest =>
              refusals = rest
              Left(refusal)
            case Nil => super.executeForProposer(block)

  private val chain: Seq[Block] = RpcCompatNode.blocks
  private def proofOfStake(block: Block): Boolean = block.header.difficulty.value == 0

  /** A node on the unified layout that holds the first `held` blocks of the chain, the last of them as its state. */
  final private class Rig(held: Int):
    val source: EphemDataSource = EphemDataSource()

    /** How many of the views of a parent's state the proposer's door hands out next are stale as they are read: the
      * disk moved on past what the log of moves reaches (B-451). Taken by the pool's filter and the build alike.
      */
    @volatile var staleViews = 0
    val viewsTaken = new java.util.concurrent.atomic.AtomicInteger

    /** What the pool answers a build with. */
    val poolContents = new java.util.concurrent.atomic.AtomicReference[Seq[SignedTransaction]](Nil)

    /** The sidecars the pool holds, in network form by transaction hash: none unless a test gives them. */
    val poolBlobBytes = new java.util.concurrent.atomic.AtomicReference[Map[ByteString, ByteString]](Map.empty)

    val node: RpcCompatNode = new RpcCompatNode:
      override lazy val storagesInstance
          : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
        new Shared(source) with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
          override protected def statePathLive: Boolean = true
      override lazy val blockchainReader: BlockchainReader =
        val s = storagesInstance.storages
        new BlockchainReader(
          s.blockHeadersStorage,
          s.blockBodiesStorage,
          s.blockNumberMappingStorage,
          s.stateStorage,
          s.receiptStorage,
          s.appStateStorage,
          s.chainWeightStorage,
          s.blockAccessListStorage,
          s.pathStateStorage
        ):
          override def proposerStateOn(parent: BlockHeader): Option[MptStorage] =
            val view = super.proposerStateOn(parent)
            viewsTaken.incrementAndGet()
            if staleViews > 0 then
              staleViews -= 1
              throw new StaleStateViewException(
                BlockRef(parent.hash.value, parent.number.value, parent.stateRoot.value),
                2L,
                40L,
                "the log of state moves no longer reaches back to it"
              )
            view
    given BlockchainConfig = node.blockchainConfig
    GenesisDataLoader
      .over(node.blockchainReader, node.blockchainWriter, node.storagesInstance.storages)
      .loadGenesisData()
    val execution = new Watched(node)
    def pathState = node.storagesInstance.storages.pathStateStorage.get
    private val pool = testKit.spawn(
      Behaviors.receiveMessage[PendingTransactionsManager.Command] {
        case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
          replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
            SignedTransactionWithSender
              .getSignedTransactions(poolContents.get(), com.chipprbots.ethereum.domain.Timestamp.Zero)
              .map(PendingTransactionsManager.PendingTransaction(_, 0L)),
            poolBlobBytes.get()
          )
          Behaviors.same
        case _ => Behaviors.same
      }
    )
    val engine = new EngineApiService(
      node.blockchainReader,
      node.blockchainWriter,
      execution,
      node.forkChoiceManager,
      Some(pool),
      stateHeldInPlace = Some(() => pathState.anchor.map(_.hash))
    )

    def importBlock(block: Block): Option[BlockExecutionError] =
      val weight = node.blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      execution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true)._2

    chain.take(held).foreach(block => importBlock(block) shouldBe None)

    def head: BlockHeader = node.blockchainReader.getBestBlockHeader.get
    def refOf(header: BlockHeader): BlockRef = BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

    /** Every key of the datadir with its value, but for contract code. */
    def allButCode: Map[ByteString, ByteString] = source.storage.collect {
      case (key, value) if key.array().head != Namespaces.CodeNamespace.head =>
        ByteString(key.array()) -> ByteString(value)
    }

    /** The one row a fork choice to the head the node is on writes: that a fork choice set that head (B-1177). */
    def setByForkChoice(head: BlockHeader): (ByteString, ByteString) =
      ByteString(Namespaces.AppStateNamespace.toArray ++ AppStateStorage.Keys.StateFollowedHead.getBytes) ->
        ByteString(Hex.toHexString(head.hash.value.toArray))

    def code: Map[ByteString, ByteString] = source.storage.collect {
      case (key, value) if key.array().head == Namespaces.CodeNamespace.head =>
        ByteString(key.array().drop(1)) -> ByteString(value)
    }

    /** `block`'s own inputs, as the consensus client would give them for a build on its parent. */
    def attributesOf(block: Block): PayloadAttributes =
      val h = block.header
      PayloadAttributes(
        timestamp = h.unixTimestamp.toLong,
        prevRandao = h.mixHash.value,
        suggestedFeeRecipient = Address(h.beneficiary),
        withdrawals = block.body.withdrawals,
        parentBeaconBlockRoot = h.parentBeaconBlockRoot.map(_.value),
        slotNumber = h.slotNumber
      )

    def build(block: Block, transactions: Seq[SignedTransaction], strict: Boolean): Either[String, BuiltBlock] =
      val parent = node.blockchainReader.getBlockByHash(block.header.parentHash).get
      engine.buildBlockOnParent(
        parent,
        attributesOf(block),
        transactions,
        block.header.extraData,
        block.header.gasLimit,
        strict
      )

  private val zero = ByteString(new Array[Byte](32))

  /** The sidecar of each blob transaction of `block`, in network form by transaction hash, as the pool holds it.
    *
    * chain.rlp carries no sidecars, but hive's chain generator gives every blob transaction one and the same blob,
    * `kzg4844.Blob{0x01}` (cmd/hivechain/mod_txinvoke.go): its first byte 0x01, the rest zero. The versioned hash each
    * transaction commits to is checked against that blob, so a chain made another way fails here and not in a build.
    */
  private def sidecarsOf(block: Block): Map[ByteString, ByteString] =
    KzgTestSetup.ensureLoaded()
    val blob = ByteString(Array.tabulate[Byte](131_072)(i => if i == 0 then 1 else 0))
    val commitment = ByteString(ethereum.ckzg4844.CKZG4844JNI.blobToKzgCommitment(blob.toArray))
    val cellProofs = KzgCellProofs.computeCellsAndKzgProofs(blob.toArray)._2.toList.map(ByteString(_))
    val sidecar = BlobTxSidecar(BlobTxSidecar.Version1, List(blob), List(commitment), cellProofs)
    block.body.transactionList.collect { case stx @ SignedTransaction(tx: BlobTransaction, _) =>
      tx.blobVersionedHashes shouldBe List(BlobTxSidecar.versionedHash(commitment))
      val networkForm = sidecar.networkEncoding(stx)
      BlobSidecar.fromNetworkForm(networkForm.toArray).map(_.commitments) shouldBe Right(List(commitment))
      stx.hash.value -> networkForm
    }.toMap

  // ─── T102: the builder is the fixture, and writes nothing ──────────────────────────────────────────────────────────

  "A block built on the unified layout" should "be the block the chain has, at every height, and leave the datadir as it was" taggedAs
    UnitTest in {
      val rig = new Rig(held = 0)
      var built = 0
      var withAccessList = 0
      var withWithdrawals = 0
      var lenientDrops = 0
      chain.zipWithIndex.foreach { (block, index) =>
        withClue(s"block ${block.header.number}: ") {
          if proofOfStake(block) then
            val before = rig.allButCode
            val codeBefore = rig.code
            val epoch = rig.pathState.clock.epoch
            val anchor = rig.pathState.anchor

            // the testing namespace's build: a transaction that cannot be applied is an error
            val strict = rig.build(block, block.body.transactionList, strict = true)
            strict.map(_.block.header.hash) shouldBe Right(block.header.hash)
            strict.toOption.get.block.header.blockAccessListHash shouldBe
              strict.toOption.get.blockAccessList.map(_.hash)

            // the engine's build: a transaction that cannot be applied is left out, and the list executed again.
            // One that an earlier block included is such a transaction, here and in a pool that is behind the head.
            val included = chain.take(index).flatMap(_.body.transactionList).lastOption
            val executions = rig.execution.proposerCalls
            val lenient = rig.build(block, block.body.transactionList ++ included, strict = false)
            lenient.map(_.block.header.hash) shouldBe Right(block.header.hash)
            // the execution that meets the transaction and fails, and the one of the list without it. Where the
            // block has transactions that is what the hash says: an empty payload would be another block.
            rig.execution.proposerCalls - executions shouldBe 1 + included.size
            if block.body.transactionList.nonEmpty then lenientDrops += included.size

            // nothing of either build is on disk, and the state on disk has not moved
            rig.allButCode shouldBe before
            rig.pathState.clock.epoch shouldBe epoch
            rig.pathState.anchor shouldBe anchor
            new ChangesetStorage(rig.source).undoOf(block.header.hash.value) shouldBe None
            PathStateTestKit.hashStoreRows(rig.source) shouldBe empty
            // but for contract code, which is kept by its hash
            (rig.code -- codeBefore.keys).foreach((hash, bytes) => ByteString(kec256(bytes)) shouldBe hash)
            codeBefore.foreach((hash, bytes) => rig.code.get(hash) shouldBe Some(bytes))

            built += 1
            if strict.toOption.get.blockAccessList.isDefined then withAccessList += 1
            if block.body.withdrawals.exists(_.nonEmpty) then withWithdrawals += 1
          // and import executes the block once more, on a staged layer, and commits it
          rig.importBlock(block) shouldBe None
          rig.pathState.anchor shouldBe Some(rig.refOf(block.header))
        }
      }
      // the chain has what the test says it covers
      built should be > 20
      withAccessList should be > 0
      withWithdrawals should be > 0
      lenientDrops should be > 0
    }

  // ─── T106: a view that goes stale, and a state that is not held ────────────────────────────────────────────────────

  private def stale(rig: Rig): StaleStateViewException =
    new StaleStateViewException(rig.refOf(rig.head), 2L, 40L, "the log of state moves no longer reaches back to it")

  "A build whose view went stale" should "be made again on a fresh view, with the list it had" taggedAs UnitTest in {
    val rig = new Rig(held = chain.size - 1)
    val block = chain.last
    rig.execution.faults = List(stale(rig))
    rig.build(block, block.body.transactionList, strict = false).map(_.block.header.hash) shouldBe
      Right(block.header.hash)
    rig.execution.proposerCalls shouldBe 2
  }

  it should "end as a fault of the state, and never as an empty payload, when no fresh view holds" taggedAs UnitTest in {
    val rig = new Rig(held = chain.size - 1)
    val block = chain.last
    val before = rig.allButCode
    rig.execution.faults = List.fill(20)(stale(rig))
    a[StaleStateViewException] should be thrownBy rig.build(block, block.body.transactionList, strict = false)
    // the first attempt, and three on fresh views: not one more, and no attempt at the empty payload
    rig.execution.proposerCalls shouldBe 4
    rig.allButCode shouldBe before
  }

  // A failure of the execution that no transaction explains (a system call, the layout of a deposit log) gives the
  // empty payload, on this layout as on the other: that is a block, built on the parent's state like any other.
  "A lenient build whose execution fails for no transaction's fault" should "be the empty payload, which import takes, and write nothing" taggedAs
    UnitTest in {
      val index = chain.lastIndexWhere(block => proofOfStake(block) && block.body.transactionList.nonEmpty)
      val rig = new Rig(held = index)
      val block = chain(index)
      val before = rig.allButCode
      rig.execution.refusals = List(BlockExecutionError.ValidationAfterExecError("a failure no transaction explains"))
      val built = rig.build(block, block.body.transactionList, strict = false).fold(why => fail(why), identity)
      built.block.body.transactionList shouldBe empty
      built.block.header.parentHash shouldBe block.header.parentHash
      // the list that failed, then the empty one, which was executed: its header is one import computes
      rig.execution.proposerCalls shouldBe 2
      rig.allButCode shouldBe before
      rig.importBlock(built.block) shouldBe None
      rig.pathState.anchor shouldBe Some(rig.refOf(built.block.header))
    }

  "A build on a block whose state is not held" should "be refused as that, strict or lenient" taggedAs UnitTest in {
    val rig = new Rig(held = chain.size - 1)
    val before = rig.allButCode
    // the parent of this block is one behind the block the disk holds
    val earlier = chain(chain.size - 2)
    a[StateUnavailable] should be thrownBy rig.build(earlier, earlier.body.transactionList, strict = false)
    a[StateUnavailable] should be thrownBy rig.build(earlier, earlier.body.transactionList, strict = true)
    a[StateUnavailable] should be thrownBy rig.build(earlier, Nil, strict = false)
    rig.allButCode shouldBe before
  }

  "forkchoiceUpdated with attributes, on the unified layout" should "build a payload on the block the disk holds, which import then takes" taggedAs
    UnitTest in {
      val rig = new Rig(held = chain.size - 1)
      val head = rig.head
      val before = rig.allButCode
      val answer = rig.engine
        .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero, zero), Some(rig.attributesOf(chain.last)))
        .unsafeRunSync()
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      val id = answer.toOption.flatMap(_.payloadId).getOrElse(fail("no payload id"))
      val payload = rig.engine.getPayload(id).unsafeRunSync().fold(why => fail(why), identity)
      payload.header.parentHash shouldBe head.hash
      payload.header.number.value shouldBe head.number.value + 1
      // nothing was written by the build, and the head is where it was
      rig.allButCode shouldBe before + rig.setByForkChoice(head)
      rig.head.hash shouldBe head.hash
      // the payload is a block import executes to the header the builder gave it
      rig.importBlock(payload) shouldBe None
      rig.pathState.anchor shouldBe Some(rig.refOf(payload.header))
    }

  it should "answer that no payload was built, with no id, when the state gives none" taggedAs UnitTest in {
    val rig = new Rig(held = chain.size - 1)
    val head = rig.head
    val before = rig.allButCode
    val ask = () =>
      rig.engine
        .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero, zero), Some(rig.attributesOf(chain.last)))
        .unsafeRunSync()

    // the parent's state stopped being held under the build: said once, with no retry
    rig.execution.faults = List(new StateUnavailable("the disk has moved on"))
    val unheld = ask()
    unheld.left.map(_.take(5)) shouldBe Left("ATTR:")
    unheld.left.toOption.get should include("no payload could be built")
    rig.execution.proposerCalls shouldBe 1

    // a view that stays stale: the same answer, after the bound
    rig.execution.faults = List.fill(20)(stale(rig))
    ask().left.map(_.take(5)) shouldBe Left("ATTR:")
    rig.execution.proposerCalls shouldBe 5

    // the head is set and stays set, nothing is on disk, and no sealed-over-its-parent block was kept
    rig.head.hash shouldBe head.hash
    rig.pathState.anchor shouldBe Some(rig.refOf(head))
    rig.allButCode shouldBe before + rig.setByForkChoice(head)

    // and with the state back, the same attributes get their payload
    rig.execution.faults = Nil
    val built = ask()
    built.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
    val payload = rig.engine.getPayload(built.toOption.flatMap(_.payloadId).get).unsafeRunSync().toOption.get
    payload.header.stateRoot should not be head.stateRoot
    rig.importBlock(payload) shouldBe None
  }

  // ─── T111: the pool is judged against the parent's state ───────────────────────────────────────────────────────────

  "The transactions offered to a build" should "be held to the parent's state as the unified layout holds it" taggedAs
    UnitTest in {
      // the last block of the chain that carries transactions, on a node that holds its parent
      val index = chain.lastIndexWhere(block => proofOfStake(block) && block.body.transactionList.nonEmpty)
      index should be > 0
      val rig = new Rig(held = index)
      val block = chain(index)
      val included = chain.take(index).flatMap(_.body.transactionList).last
      // what the block has is executable at its parent; what an earlier block included no longer is
      rig.engine.executableAtParent(rig.head, block.body.transactionList :+ included) shouldBe
        block.body.transactionList
      rig.engine.executableAtParent(rig.head, Seq(included)) shouldBe empty
      // and a state that is not held is the build's to answer, not a reason to take the pool as it is
      a[StateUnavailable] should be thrownBy
        rig.engine.executableAtParent(chain(index - 2).header, block.body.transactionList)
    }

  // B-239: a parent newPayload executed and no forkchoiceUpdated adopted is kept as a forward layer beside the disk.
  // The build reads it through the proposer's door, and the pool's filter must read it through the same one: the
  // anchor-chain door refuses it, and that refusal failed the whole build.
  it should "be held to the state of a parent that is kept beside the disk, as the build reads it" taggedAs
    UnitTest in {
      val index = chain.lastIndexWhere(block => proofOfStake(block) && block.body.transactionList.nonEmpty)
      index should be > 1
      // the disk holds the grandparent; the parent is executed apart, as newPayload executes it
      val rig = new Rig(held = index - 1)
      import rig.given
      val parent = chain(index - 1)
      val block = chain(index)
      val weight = rig.node.blockchainReader.getChainWeightByHash(parent.header.parentHash).get
      rig.execution.executeAndValidateBlocks(List(parent), weight, adoptEachBlock = false)._2 shouldBe None
      rig.pathState.anchor shouldBe Some(rig.refOf(chain(index - 2).header))
      rig.node.blockchainReader.isHeldInPlace(parent.header.hash.value) shouldBe false

      val included = chain.take(index).flatMap(_.body.transactionList).last
      val offered = block.body.transactionList :+ included
      val filtered = rig.engine.executableAtParent(parent.header, offered)
      filtered shouldBe block.body.transactionList
      // and the build on that parent, from what the filter kept, is the block the chain has
      val before = rig.allButCode
      rig.build(block, filtered, strict = false).map(_.block.header.hash) shouldBe Right(block.header.hash)
      rig.allButCode shouldBe before
    }

  // B-451: a view of the parent that goes stale under the pool's filter is made again on a fresh one, as the build's is
  // (three times at most), and not answered as a state that is not held
  it should "be held to the parent's state on a fresh view when the view went stale under the filter, as the build is" taggedAs
    UnitTest in {
      val index = chain.lastIndexWhere(block => proofOfStake(block) && block.body.transactionList.nonEmpty)
      val rig = new Rig(held = index)
      val block = chain(index)
      val included = chain.take(index).flatMap(_.body.transactionList).last
      val offered = block.body.transactionList :+ included
      // one view stale, then three: made again on a fresh view each time
      for stale <- Seq(1, 3) do
        withClue(s"$stale stale view(s): ") {
          rig.viewsTaken.set(0)
          rig.staleViews = stale
          rig.engine.executableAtParent(rig.head, offered) shouldBe block.body.transactionList
          rig.viewsTaken.get shouldBe stale + 1
        }
      // stale beyond the bound: the fault of the state, thrown as the build throws it, and never the pool unfiltered
      rig.viewsTaken.set(0)
      rig.staleViews = 20
      a[StaleStateViewException] should be thrownBy rig.engine.executableAtParent(rig.head, offered)
      rig.viewsTaken.get shouldBe 4
    }

  it should "leave forkchoiceUpdated a payload when the filter's view of the parent went stale, and none past the bound" taggedAs
    UnitTest in {
      val index = chain.lastIndexWhere(block => proofOfStake(block) && block.body.transactionList.nonEmpty)
      val rig = new Rig(held = index)
      val block = chain(index)
      val head = rig.head
      rig.poolContents.set(block.body.transactionList)
      // the block opens with a blob transaction its sender's others follow: the pool holds its sidecar, as
      // go-ethereum's blob pool holds every blob transaction's
      val sidecars = sidecarsOf(block)
      sidecars should not be empty
      rig.poolBlobBytes.set(sidecars)
      val ask = () =>
        rig.engine
          .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero, zero), Some(rig.attributesOf(block)))
          .unsafeRunSync()
      // the filter's first view went stale: made again, and the payload carries the block's transactions (those its
      // own gas limit takes, from the first)
      rig.staleViews = 1
      val built = ask()
      built.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      rig.execution.proposerCalls shouldBe 1
      val payload = rig.engine.getPayload(built.toOption.flatMap(_.payloadId).get).unsafeRunSync().toOption.get
      payload.body.transactionList should not be empty
      block.body.transactionList.take(payload.body.transactionList.size) shouldBe payload.body.transactionList
      // and the payload's blobs bundle is the sidecar's of each blob transaction it carries
      val carried = payload.body.transactionList.collect { case SignedTransaction(tx: BlobTransaction, _) => tx }
      carried should not be empty
      rig.engine
        .getPayloadBlobsBundle(built.toOption.flatMap(_.payloadId).get)
        .commitments
        .map(BlobTxSidecar.versionedHash) shouldBe carried.flatMap(_.blobVersionedHashes)
      // stale past the bound: no payload, and no build was made
      rig.staleViews = 20
      val unbuilt = rig.engine
        .forkchoiceUpdated(
          ForkChoiceState(head.hash.value, zero, zero),
          Some(rig.attributesOf(block).copy(timestamp = block.header.unixTimestamp.toLong + 1))
        )
        .unsafeRunSync()
      unbuilt.left.map(_.take(5)) shouldBe Left("ATTR:")
      rig.execution.proposerCalls shouldBe 1
      rig.head.hash shouldBe head.hash
    }

  // A blob transaction goes into a payload only with the sidecar the pool holds for it, and the nonce gap it leaves
  // ends its sender's run.
  it should "leave out a blob transaction the pool holds no sidecar for, and its sender's later ones" taggedAs
    UnitTest in {
      val index = chain.lastIndexWhere(block => proofOfStake(block) && block.body.transactionList.nonEmpty)
      val rig = new Rig(held = index)
      val block = chain(index)
      val head = rig.head
      // the block's transactions are one sender's, a blob transaction first
      given BlockchainConfig = rig.node.blockchainConfig
      block.body.transactionList.map(SignedTransaction.getSender(_)).distinct.size shouldBe 1
      block.body.transactionList.headOption.map(_.tx) should matchPattern { case Some(_: BlobTransaction) => }
      rig.poolContents.set(block.body.transactionList)
      val built = rig.engine
        .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero, zero), Some(rig.attributesOf(block)))
        .unsafeRunSync()
      built.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      val payloadId = built.toOption.flatMap(_.payloadId).get
      val payload = rig.engine.getPayload(payloadId).unsafeRunSync().toOption.get
      // none of the block's transactions: the blob one has no sidecar, and the others follow it in nonce
      payload.body.transactionList.map(_.hash) should contain noElementsOf block.body.transactionList.map(_.hash)
      payload.body.transactionList.map(_.tx).collect { case tx: BlobTransaction => tx } shouldBe empty
      rig.engine.getPayloadBlobsBundle(payloadId).blobs shouldBe empty
    }

  // ─── T114: testing_commitBlockV1 commits by importing ──────────────────────────────────────────────────────────────

  private def testing(rig: Rig, importInPlace: Block => Either[String, Unit]): TestingService =
    import rig.given
    new TestingService(
      rig.engine,
      rig.node.blockchainReader,
      rig.node.blockchainWriter,
      rig.node.forkChoiceManager,
      None,
      BigInt(60000000),
      Some(importInPlace)
    )

  "testing_commitBlockV1 on the unified layout" should "commit the block it built by importing it: one batch, the state with the block" taggedAs
    UnitTest in {
      val rig = new Rig(held = chain.size - 1)
      import rig.given
      val head = rig.head
      val service = testing(rig, TestingService.importInPlace(rig.node.blockchainReader, rig.execution))
      val request = TestingService.CommitBlockRequest(rig.attributesOf(chain.last), Some(Nil), None)
      val committed = service.commitBlock(request).unsafeRunSync().fold(error => fail(error.message), _.blockHash)
      val now = rig.head
      now.hash.value shouldBe committed
      now.parentHash shouldBe head.hash
      rig.pathState.anchor shouldBe Some(rig.refOf(now))
      new ChangesetStorage(rig.source).undoOf(committed).flatMap(_.toOption).map(_.parentHash) shouldBe
        Some(head.hash.value)
      PathStateTestKit.hashStoreRows(rig.source) shouldBe empty
    }

  it should "commit two in a row, the head moved with the state each time: the fork choice after a commit writes the head the state is at" taggedAs
    UnitTest in {
      val rig = new Rig(held = chain.size - 3)
      import rig.given
      val service = testing(rig, TestingService.importInPlace(rig.node.blockchainReader, rig.execution))
      chain.takeRight(2).foreach { block =>
        val head = rig.head
        val request = TestingService.CommitBlockRequest(rig.attributesOf(block), Some(Nil), None)
        val committed = service.commitBlock(request).unsafeRunSync().fold(error => fail(error.message), _.blockHash)
        val now = rig.head
        now.hash.value shouldBe committed
        now.parentHash shouldBe head.hash
        rig.pathState.anchor shouldBe Some(rig.refOf(now))
        rig.node.storagesInstance.storages.appStateStorage.getBestBlockInfo().hash shouldBe committed
        // with no beacon chain behind it, a commit names no finalized block, and so refuses no later rewind (C4d)
        rig.pathState.finalizedBlock shouldBe None
      }
    }

  it should "leave the head and the disk as they were when import refuses the block" taggedAs UnitTest in {
    val rig = new Rig(held = chain.size - 1)
    val head = rig.head
    val before = rig.allButCode
    val service = testing(rig, _ => Left("refused for the test"))
    val request = TestingService.CommitBlockRequest(rig.attributesOf(chain.last), Some(Nil), None)
    val refused = service.commitBlock(request).unsafeRunSync()
    refused.left.map(_.message) shouldBe Left("the block that was built was refused by import: refused for the test")
    rig.head.hash shouldBe head.hash
    rig.pathState.anchor shouldBe Some(rig.refOf(head))
    rig.allButCode shouldBe before
  }
