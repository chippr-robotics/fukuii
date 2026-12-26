package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.jdk.CollectionConverters.*

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EphemOnTheHashLayout
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** engine_newPayload must not move the canonical chain: only engine_forkchoiceUpdated does.
  *
  * hive `GetPayloadBodiesByRange (Sidechain) (Paris)` sends, with no forkchoiceUpdated, a sibling of the canonical head
  * (same parent, withdrawals shuffled) and a child of that sibling, then asks for the bodies of the canonical range. We
  * answered with the SIBLING's body ("withdrawal 1 not equal"): newPayload wrote the number->hash entry of any block
  * whose parent was canonical, so the sibling silently replaced the canonical block at its height.
  */
// scalastyle:off magic.number
class EngineApiSidechainNewPayloadSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private trait Setup extends EphemBlockchainTestSetup:

    implicit override def blockchainConfig: BlockchainConfig =
      initBlockchainConfig
        .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
        .withUpdatedForkBlocks(
          _.copy(
            // London from genesis, as on hive and every live chain: were block 1 the block that activates the fee
            // market, its gas limit would have to move to twice the parent's (B-1191), and these blocks keep it
            londonBlockNumber = BigInt(0),
            olympiaGasLimitElasticity = Some(BaseFeeCalculator.ElasticityMultiplier)
          )
        )

    override lazy val vm: VMImpl = new VMImpl
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
    override lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)

    /** Block executions the engine API has run: a payload it already executed must not run again. */
    val executions = new java.util.concurrent.atomic.AtomicInteger(0)

    lazy val blockExec: BlockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    ):
      override def executeAndValidateBlockFull(
          block: Block,
          alreadyValidated: Boolean,
          suppliedBlockAccessList: Option[BlockAccessList]
      )(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
        executions.incrementAndGet()
        super.executeAndValidateBlockFull(block, alreadyValidated, suppliedBlockAccessList)
    lazy val forkChoiceManager = new ForkChoiceManager(blockchainReader, blockchainWriter)

    val poolContents: AtomicReference[Seq[SignedTransaction]] = new AtomicReference(Nil)

    /** Reads of the pool. Every payload build begins with one. */
    val poolQueries = new java.util.concurrent.atomic.AtomicInteger(0)

    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
      classicSystem.spawn(
        Behaviors.receiveMessage[PendingTransactionsManager.Command] {
          case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            poolQueries.incrementAndGet()
            val entries = poolContents.get().flatMap { stx =>
              SignedTransactionWithSender.getSignedTransactions(Seq(stx), Timestamp.Zero).map { withSender =>
                PendingTransactionsManager.PendingTransaction(withSender, 0L)
              }
            }
            replyTo ! PendingTransactionsManager.PendingTransactionsResponse(entries)
            Behaviors.same
          case _ => Behaviors.same
        },
        s"ptm-sidechain-${java.util.UUID.randomUUID()}"
      )

    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler

    /** What executes a stored chain again whose state is not held; none unless a case gives one. */
    lazy val stateRecovery: Option[StateRecovery] = None

    lazy val engineApi = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExec,
      forkChoiceManager,
      Some(pendingTxManager),
      stateHeldInPlace = stateHeldAt,
      stateRecovery = stateRecovery
    )(using blockchainConfig, typedScheduler)

    /** The node the CL gets its other payloads from: it holds the state of every block it built ([[sealer]]). */
    private lazy val otherNode = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      sealer,
      new ForkChoiceManager(blockchainReader, blockchainWriter),
      None,
      stateHeldInPlace = stateHeldAt
    )(using blockchainConfig, typedScheduler)

    private def transfer(nonce: BigInt): SignedTransaction =
      SignedTransaction.sign(
        LegacyTransaction(
          nonce = nonce,
          gasPrice = GasPrice(BigInt("30000000000")),
          gasLimit = GasAmount(21000),
          receivingAddress = Some(Address(ByteString(Array.fill(20)(0x16.toByte)))),
          value = 1,
          payload = ByteString.empty
        ),
        BlockHelpers.keyPair,
        Some(blockchainConfig.chainId.value)
      )

    val tx0: SignedTransaction = transfer(0)
    val tx1: SignedTransaction = transfer(1)
    val sender: Address = SignedTransaction.getSender(tx0).get

    private val genesisStateRoot =
      val world = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      InMemoryWorldStateProxy
        .persistState(world.saveAccount(sender, Account(balance = UInt256(BigInt("1000000000000000000")))))
        .stateRootHash

    val genesisHeader: BlockHeader = BlockHeader(
      parentHash = BlockHash(ByteString(new Array[Byte](32))),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(new Array[Byte](20)),
      stateRoot = TrieRoot(genesisStateRoot),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = Difficulty.Zero,
      number = BlockNumber(0),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(1000),
      extraData = ByteString.empty,
      mixHash = BlockHash(ByteString(new Array[Byte](32))),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = HefPostOlympia(BaseFeeCalculator.InitialBaseFee)
    )

    holdState(Block(genesisHeader, BlockBody(Nil, Nil)))

    private val zero32 = ByteString(new Array[Byte](32))

    def attrs(parent: BlockHeader, randao: Byte): PayloadAttributes =
      PayloadAttributes(
        timestamp = parent.unixTimestamp.toLong + 1,
        prevRandao = ByteString(Array.fill(32)(randao)),
        suggestedFeeRecipient = Address(ByteString(new Array[Byte](20)))
      )

    /** A payload on `parent` from exactly `txs`, built without touching the head (what a CL gets from another node). */
    def payloadOn(parent: Block, txs: Seq[SignedTransaction], randao: Byte): Block =
      otherNode
        .buildBlockOnParent(
          parent,
          attrs(parent.header, randao),
          txs,
          ByteString.empty,
          parent.header.gasLimit,
          strict = true
        )
        .getOrElse(fail("build failed"))
        .block

    def newPayload(block: Block): PayloadStatusV1 =
      import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
      import com.chipprbots.ethereum.rlp.encode as rlpEncode
      engineApi
        .newPayload(
          ExecutionPayload(
            parentHash = block.header.parentHash.value,
            feeRecipient = Address(block.header.beneficiary),
            stateRoot = block.header.stateRoot.value,
            receiptsRoot = block.header.receiptsRoot.value,
            logsBloom = block.header.logsBloom.value,
            prevRandao = block.header.mixHash.value,
            blockNumber = block.header.number.value,
            gasLimit = block.header.gasLimit.value,
            gasUsed = block.header.gasUsed.value,
            timestamp = block.header.unixTimestamp.toLong,
            extraData = block.header.extraData,
            baseFeePerGas = block.header.baseFee.getOrElse(BigInt(0)),
            blockHash = block.header.hash.value,
            transactions =
              block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable)))
          )
        )
        .unsafeRunSync()

    def forkchoice(head: Block): Unit =
      engineApi
        .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero32, zero32), None)
        .unsafeRunSync()
        .getOrElse(fail("forkchoiceUpdated failed"))
        .payloadStatus
        .status shouldBe Valid

    /** engine_forkchoiceUpdated(head), with payload attributes for a child of `head` when asked; the answer. */
    def fcu(head: Block, withAttributes: Boolean, finalized: ByteString = zero32): ForkchoiceUpdatedResponse =
      engineApi
        .forkchoiceUpdated(
          ForkChoiceState(head.hash.value, finalized, finalized),
          Option.when(withAttributes)(attrs(head.header, randao = 0x0d))
        )
        .unsafeRunSync()
        .getOrElse(fail("forkchoiceUpdated answered an error"))

    /** The canonical-head write itself: what forkchoiceUpdated calls once it adopts a head. */
    def makeHead(head: Block): Unit =
      forkChoiceManager.applyForkChoiceState(ForkChoiceState(head.hash.value, zero32, zero32)) shouldBe Right(())

    def canonicalAt(number: Int): Option[BlockHash] = blockchainReader.getBlockHeaderByNumber(number).map(_.hash)

    /** eth_getTransactionByHash, as the JSON-RPC server answers it, over the same storage and the same (stub) pool. */
    lazy val ethTx = new com.chipprbots.ethereum.jsonrpc.EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxManager,
      scala.concurrent.duration.FiniteDuration(3, java.util.concurrent.TimeUnit.SECONDS),
      storagesInstance.storages.transactionMappingStorage,
      typedScheduler
    )

    /** The block eth_getTransactionByHash reports `stx` as included in; None when it reports no such transaction. */
    def reportedBlockOf(stx: SignedTransaction): Option[ByteString] =
      ethTx
        .getTransactionByHash(com.chipprbots.ethereum.jsonrpc.EthTxService.GetTransactionByHashRequest(stx.hash.value))
        .unsafeRunSync()
        .toOption
        .flatMap(_.txResponse)
        .flatMap(_.blockHash)

    /** The transaction-lookup entry itself: which block the node records `stx` as included in. */
    def lookupOf(stx: SignedTransaction): Option[ByteString] =
      storagesInstance.storages.transactionMappingStorage.get(stx.hash.value).map(_.blockHash)

    /** Canonical genesis -> block1 -> block2 (block2 carries tx1), made head through forkchoiceUpdated. */
    lazy val canonicalChain: (Block, Block) =
      val b1 = payloadOn(Block(genesisHeader, BlockBody(Nil, Nil)), Seq(tx0), randao = 0x01)
      newPayload(b1).status shouldBe Valid
      forkchoice(b1)
      val b2 = payloadOn(b1, Seq(tx1), randao = 0x02)
      newPayload(b2).status shouldBe Valid
      forkchoice(b2)
      (b1, b2)
    def block1: Block = canonicalChain._1
    def block2: Block = canonicalChain._2

  "engine_newPayload" should {

    "keep the canonical block at its height when a VALID sibling arrives without a forkchoiceUpdated" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val sibling: Block = payloadOn(block1, Nil, randao = 0x0b) // same parent and height as block2, empty body
      sibling.header.number shouldBe block2.header.number
      newPayload(sibling).status shouldBe Valid

      canonicalAt(2) shouldBe Some(block2.hash)
      blockchainReader.getBestBlockNumber shouldBe BigInt(2)
      // engine_getPayloadBodiesByRangeV1 reads the canonical index: it must still see block2's transaction.
      engineApi.getPayloadBodyByNumber(2).map(_._1.size) shouldBe Some(1)
      // Still a known, executed side-chain block, reachable by hash.
      engineApi.getPayloadBodyByHash(sibling.hash.value).map(_._1.size) shouldBe Some(0)

    "keep a child of that sibling off the canonical index too" taggedAs (UnitTest, ConsensusTest) in new Setup:
      val sibling: Block = payloadOn(block1, Nil, randao = 0x0b)
      newPayload(sibling).status shouldBe Valid
      val child: Block = payloadOn(sibling, Seq(tx1), randao = 0x0c)
      newPayload(child).status shouldBe Valid

      canonicalAt(2) shouldBe Some(block2.hash)
      canonicalAt(3) shouldBe None

    "let forkchoiceUpdated move the index to the side chain, and back" taggedAs (UnitTest, ConsensusTest) in
      (new Setup:
        val sibling: Block = payloadOn(block1, Nil, randao = 0x0b)
        newPayload(sibling).status shouldBe Valid
        val child: Block = payloadOn(sibling, Seq(tx1), randao = 0x0c)
        newPayload(child).status shouldBe Valid

        forkchoice(child)
        canonicalAt(2) shouldBe Some(sibling.hash)
        canonicalAt(3) shouldBe Some(child.hash)

        forkchoice(block2)
        canonicalAt(2) shouldBe Some(block2.hash)
      )

    "answer VALID without executing again for a side payload it already executed" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      // A CL whose newPayload call timed out re-sends the same payload. A side payload (stored by hash, no canonical
      // entry) used to be re-executed every time; on Platåberget that never finished inside the CL's 8 s timeout.
      val sibling: Block = payloadOn(block1, Nil, randao = 0x0b)
      val before = executions.get
      newPayload(sibling).status shouldBe Valid
      executions.get shouldBe (before + 1)
      canonicalAt(2) shouldBe Some(block2.hash) // it is a side payload: block2 keeps the height

      val again: PayloadStatusV1 = newPayload(sibling)
      again shouldBe PayloadStatusV1(Valid, latestValidHash = Some(sibling.hash.value))
      executions.get shouldBe (before + 1)
      canonicalAt(2) shouldBe Some(block2.hash)

      // Its child still builds on it (the side payload counts as an executed parent) and is itself not re-executed.
      val child: Block = payloadOn(sibling, Seq(tx1), randao = 0x0c)
      newPayload(child).status shouldBe Valid
      executions.get shouldBe (before + 2)
      newPayload(child).status shouldBe Valid
      executions.get shouldBe (before + 2)

    "keep a deduped side payload adoptable: forkchoiceUpdated to it, then a child executes on its state" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val sibling: Block = payloadOn(block1, Nil, randao = 0x0b)
      newPayload(sibling).status shouldBe Valid
      val child: Block = payloadOn(sibling, Seq(tx1), randao = 0x0c)
      newPayload(child).status shouldBe Valid
      val before = executions.get
      newPayload(sibling).status shouldBe Valid // deduped re-send
      newPayload(child).status shouldBe Valid // deduped re-send
      executions.get shouldBe before

      forkchoice(child) // adopts the side chain whose payloads were only ever executed once
      canonicalAt(2) shouldBe Some(sibling.hash)
      canonicalAt(3) shouldBe Some(child.hash)
      val grandchild: Block = payloadOn(child, Nil, randao = 0x0d) // needs the adopted state to be readable
      newPayload(grandchild).status shouldBe Valid
      forkchoice(grandchild)
      canonicalAt(4) shouldBe Some(grandchild.hash)

    // The hash layout's: on the unified layout a payload is stored by its hash only, and the index names it when a fork
    // choice makes it the head
    "still write the canonical entry of a payload that extends the head" taggedAs (UnitTest, ConsensusTest) in
      (new Setup with EphemOnTheHashLayout:
        val block3: Block = payloadOn(block2, Nil, randao = 0x03)
        newPayload(block3).status shouldBe Valid
        canonicalAt(3) shouldBe Some(block3.hash)
      )
  }

  /** After engine_forkchoiceUpdated the canonical index is exactly the head's ancestry: every height up to the head
    * names the head's ancestor and no height above it has an entry. go-ethereum's `SetCanonical` (core/blockchain.go
    * `reorg`: "Delete all hash markers that are not part of the new canonical chain", then `writeHeadBlock`).
    *
    * The defect: a head that moved DOWN left the old chain's entries above it, and the branch walk that promotes a new
    * head stopped at the first entry naming the walked block, wherever it was. So a later forkchoiceUpdated back onto
    * the old chain stopped at a leftover entry, and the heights below it kept the other branch.
    */
  "engine_forkchoiceUpdated to a lower head" should {

    "delete the index entries above an ancestor made the head" taggedAs (UnitTest, ConsensusTest) in new Setup:
      block2 // canonical genesis <- block1 <- block2, head block2
      makeHead(block1)

      blockchainReader.getBestBlockNumber shouldBe BigInt(1)
      canonicalAt(1) shouldBe Some(block1.hash)
      canonicalAt(2) shouldBe None

      forkchoice(block2)
      canonicalAt(2) shouldBe Some(block2.hash)

    "delete the index entries above a shorter side chain it reorganises to" taggedAs (UnitTest, ConsensusTest) in
      (new Setup:
        block2
        val side1: Block = payloadOn(Block(genesisHeader, BlockBody(Nil, Nil)), Nil, randao = 0x0a) // sibling of block1
        newPayload(side1).status shouldBe Valid
        forkchoice(side1)

        blockchainReader.getBestBlockNumber shouldBe BigInt(1)
        canonicalAt(1) shouldBe Some(side1.hash)
        canonicalAt(2) shouldBe None
      )

    // The hash layout's: on the unified layout block2's state is given up when the head leaves it (the next case)
    "leave the index exactly the ancestry of a head reached back across a shorter side chain" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup with EphemOnTheHashLayout:
      // hive `Re-org to Previously Validated Sidechain Payload`: forkchoiceUpdated to a side block below the head, then
      // the CL carries on from the old chain. The leftover entry at height 2 made block3's newPayload write height 3,
      // and the forkchoiceUpdated to block3 then stopped its walk at height 3 — height 1 still named side1.
      block2
      val side1: Block = payloadOn(Block(genesisHeader, BlockBody(Nil, Nil)), Nil, randao = 0x0a)
      newPayload(side1).status shouldBe Valid
      forkchoice(side1)

      val block3: Block = payloadOn(block2, Nil, randao = 0x03)
      newPayload(block3).status shouldBe Valid
      forkchoice(block3)

      canonicalAt(1) shouldBe Some(block1.hash)
      canonicalAt(2) shouldBe Some(block2.hash)
      canonicalAt(3) shouldBe Some(block3.hash)
      // What eth_getBlockByNumber serves for height 1 while block3 is the head.
      blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, 1).map(_.hash) shouldBe Some(block1.hash)
      // block1's transaction is back on block1.
      engineApi.getPayloadBodyByNumber(1).map(_._1.size) shouldBe Some(1)

    // The same on the unified layout. The state of block2 was given up when the head left it, so block3 is stored and not
    // executed (ACCEPTED), a forkchoiceUpdated to it is answered SYNCING while the chain up to it is executed again
    // (EngineApiService.recoverStateOf), and the one after that makes it the head.
    "leave the index exactly the ancestry of a head reached back once its chain's state is recovered" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      // the recovery waits here until the fork choice that comes too early for it has been answered
      private val answered = new CountDownLatch(1)
      private val tickets = new ConcurrentLinkedQueue[StateRecovery.Ticket]()
      private lazy val recovery: StateRecovery =
        new StateRecovery(
          blockchainReader,
          blockchainWriter,
          blockExec,
          storagesInstance.storages.pathStateStorage.get,
          maxBlocks = 16
        ):
          override def requestFor(
              head: ByteString,
              sink: StateRecovery.Sink,
              why: String,
              authority: StateRecovery.Authority
          ): StateRecovery.Ticket =
            val ticket = super.requestFor(head, sink, why, authority)
            tickets.add(ticket)
            ticket
          override protected def execute(
              block: Block,
              alreadyValidated: Boolean
          ): Either[BlockExecutionError, BlockImportGate.Executed] =
            answered.await(30, TimeUnit.SECONDS) shouldBe true
            super.execute(block, alreadyValidated)
      override lazy val stateRecovery: Option[StateRecovery] = Some(recovery)

      try
        block2
        val side1: Block = payloadOn(Block(genesisHeader, BlockBody(Nil, Nil)), Nil, randao = 0x0a)
        newPayload(side1).status shouldBe Valid
        forkchoice(side1)

        val block3: Block = payloadOn(block2, Nil, randao = 0x03)
        newPayload(block3).status shouldBe Accepted
        fcu(block3, withAttributes = false).payloadStatus.status shouldBe Syncing
        withClue("nothing moved on the way: ") {
          blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(side1.hash)
          canonicalAt(1) shouldBe Some(side1.hash)
          canonicalAt(2) shouldBe None
          canonicalAt(3) shouldBe None
        }

        answered.countDown()
        tickets.asScala.toSeq.map(_.outcome.get(60, TimeUnit.SECONDS)) shouldBe
          Seq(StateRecovery.Outcome.Recovered(3), StateRecovery.Outcome.AlreadyHeld)
        withClue("a recovery never moves the head: ")(canonicalAt(1) shouldBe Some(side1.hash))

        forkchoice(block3)

        canonicalAt(1) shouldBe Some(block1.hash)
        canonicalAt(2) shouldBe Some(block2.hash)
        canonicalAt(3) shouldBe Some(block3.hash)
        canonicalAt(4) shouldBe None
        blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, 1).map(_.hash) shouldBe Some(block1.hash)
        engineApi.getPayloadBodyByNumber(1).map(_._1.size) shouldBe Some(1)
      finally
        answered.countDown()
        recovery.close()

    // The hash layout's: on the unified layout the best block moves only in the batch that moves the state
    "not stop its walk at an entry above the best block that another writer left" taggedAs (UnitTest, ConsensusTest) in
      (new Setup with EphemOnTheHashLayout:
        // The p2p import path's designated-head arm (ConsensusImpl.settleHead, `!selectedByWeight`) moves the best
        // block exactly like this: BlockExecution saves the executed block with its number->hash entry, then the best
        // block moves to the branch tip. Nothing clears what lies above the tip, so height 2 keeps block2.
        block2
        val side1: Block = payloadOn(Block(genesisHeader, BlockBody(Nil, Nil)), Nil, randao = 0x0a)
        newPayload(side1).status shouldBe Valid
        blockchainWriter.save(side1, Nil, ChainWeight.zero, saveAsBestBlock = false)
        bestBlockIs(side1.hash, side1.header.number.value)
        canonicalAt(2) shouldBe Some(block2.hash)

        forkchoice(block2)

        blockchainReader.getBestBlockNumber shouldBe BigInt(2)
        canonicalAt(1) shouldBe Some(block1.hash)
        canonicalAt(2) shouldBe Some(block2.hash)
      )
  }

  /** The transaction lookup follows the canonical chain too. eth_getTransactionByHash (EthTxService
    * `getTransactionDataByHash`) reads the lookup, then the block BY HASH, and never asks whether that block is still
    * canonical — so a transaction that only a dropped block carried was still reported as included in it, with that
    * block's hash, number and index. go-ethereum's `reorg` deletes the lookups of the dropped blocks' transactions that
    * the new chain does not re-include (`types.HashDifference(deletedTxs, rebirthTxs)`, core/blockchain.go).
    *
    * The stub pool is empty, so "not included" answers null here rather than as a pending transaction.
    */
  "engine_forkchoiceUpdated and the transaction lookup" should {

    "stop reporting a transaction as included once the only block carrying it leaves the chain" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val head = block2 // builds the chain first: the lookup below must see block2 already imported
      reportedBlockOf(tx1) shouldBe Some(head.hash.value)

      // Rewind: block2, the only block carrying tx1, is dropped. A reorganisation to a sibling drops it the same way
      // (next case).
      makeHead(block1)

      lookupOf(tx1) shouldBe None
      reportedBlockOf(tx1) shouldBe None
      reportedBlockOf(tx0) shouldBe Some(block1.hash.value)

      forkchoice(block2) // and back: tx1 is included again
      reportedBlockOf(tx1) shouldBe Some(block2.hash.value)

    "drop it on a reorganisation to a sibling that leaves the transaction out" taggedAs (UnitTest, ConsensusTest) in
      (new Setup:
        val emptySibling: Block = payloadOn(block1, Nil, randao = 0x0b)
        newPayload(emptySibling).status shouldBe Valid

        forkchoice(emptySibling)

        lookupOf(tx1) shouldBe None
        reportedBlockOf(tx1) shouldBe None
      )

    "point it at the new block when the new branch re-includes the transaction" taggedAs (UnitTest, ConsensusTest) in
      (new Setup:
        val sameTxSibling: Block = payloadOn(block1, Seq(tx1), randao = 0x0c)
        sameTxSibling.hash should not be block2.hash
        newPayload(sameTxSibling).status shouldBe Valid

        forkchoice(sameTxSibling)

        reportedBlockOf(tx1) shouldBe Some(sameTxSibling.hash.value)
      )
  }

  /** execution-apis paris.md engine_forkchoiceUpdatedV1 point 2 lets a client skip an update, and begin no payload
    * build, only for a VALID ancestor of the latest known FINALIZED block; go-ethereum skips no other. A consensus
    * client that takes a late block off the chain names its parent, with the attributes of the payload it proposes
    * there (B-1177). The rest of the rule (the 32-block bound, a head no fork choice set, a restart) is in
    * `HeadMoveOnTheChainSpec`.
    */
  "engine_forkchoiceUpdated to an ancestor of the canonical head" should {

    "make it the head, and leave the index and the lookups exactly its ancestry's" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      block2 // canonical genesis <- block1 <- block2, head block2
      val response: ForkchoiceUpdatedResponse = fcu(block1, withAttributes = false)

      response.payloadStatus shouldBe PayloadStatusV1(Valid, latestValidHash = Some(block1.hash.value))
      response.payloadId shouldBe None
      blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(block1.hash)
      canonicalAt(1) shouldBe Some(block1.hash)
      canonicalAt(2) shouldBe None
      lookupOf(tx0) shouldBe Some(block1.hash.value)
      lookupOf(tx1) shouldBe None

    "build a payload on it with payload attributes" taggedAs (UnitTest, ConsensusTest) in new Setup:
      block2
      val response: ForkchoiceUpdatedResponse = fcu(block1, withAttributes = true)

      response.payloadStatus shouldBe PayloadStatusV1(Valid, latestValidHash = Some(block1.hash.value))
      response.payloadId should not be empty
      val built: Block = engineApi.getPayload(response.payloadId.get).unsafeRunSync().fold(fail(_), identity)
      built.header.parentHash shouldBe block1.hash
      built.header.number shouldBe block2.header.number
      blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(block1.hash)

    // With no block finalized genesis is an ancestor like any other, as in go-ethereum, within the 32-block bound
    "treat genesis as such an ancestor too" taggedAs (UnitTest, ConsensusTest) in new Setup:
      block2
      val response: ForkchoiceUpdatedResponse = fcu(Block(genesisHeader, BlockBody(Nil, Nil)), withAttributes = true)

      response.payloadStatus shouldBe PayloadStatusV1(Valid, latestValidHash = Some(genesisHeader.hash.value))
      response.payloadId should not be empty
      blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(genesisHeader.hash)
      canonicalAt(1) shouldBe None
      canonicalAt(2) shouldBe None

    "answer VALID below the finalized block with no payloadId, begin no build, and leave the head, the index and the lookups alone" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      fcu(block2, withAttributes = false, finalized = block1.hash.value).payloadStatus.status shouldBe Valid
      val poolReadsBefore = poolQueries.get
      val response: ForkchoiceUpdatedResponse = fcu(Block(genesisHeader, BlockBody(Nil, Nil)), withAttributes = true)

      response.payloadStatus shouldBe PayloadStatusV1(Valid, latestValidHash = Some(genesisHeader.hash.value))
      response.payloadId shouldBe None
      withClue("a payload build begins by reading the pool: ")(poolQueries.get shouldBe poolReadsBefore)
      blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(block2.hash)
      canonicalAt(1) shouldBe Some(block1.hash)
      canonicalAt(2) shouldBe Some(block2.hash)
      lookupOf(tx1) shouldBe Some(block2.hash.value)

    "still build on the canonical head itself" taggedAs (UnitTest, ConsensusTest) in new Setup:
      block2
      fcu(block2, withAttributes = true).payloadId should not be empty
  }
