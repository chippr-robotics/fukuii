package com.chipprbots.ethereum.consensus

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.*
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 018 T338 (C9a PR3; beacon's note on decision 7): blocks from below the history cutoff arriving at the node.
  *
  * `engine_newPayload` for a block below the cutoff, its header held and its receipts not kept, answers SYNCING or
  * ACCEPTED, never INVALID, and stores nothing: on staging it was executed again from the held state and its body and
  * receipts written back below the floor (the defect this records, fixed here). A block below the cutoff and above the
  * head is still executed (a head under the cutoff moves on, F-W3). `engine_getPayloadBodiesBy*` answer a `null` entry
  * for a block below the cutoff, cutoff first, V1 and V2.
  *
  * A real EngineApiService over ephemeral storage, the chain built through newPayload and forkchoiceUpdated.
  */
// scalastyle:off magic.number
class BelowCutoffArrivalSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  /** On the hash layout the chain is built and executed here. On the unified layout (`pathLive`) it is the chain a hash
    * node built, copied in (headers, bodies, receipts, weights, the head): this fixture makes its genesis state on the
    * hash store, and the cases below the cutoff read no state. The engine is given the held state as the node gives it.
    */
  private class Setup(val pathLive: Boolean) extends EphemOnLayout:

    implicit override def blockchainConfig: BlockchainConfig =
      initBlockchainConfig.withUpdatedForkBlocks(
        _.copy(
          olympiaBlockNumber = BigInt(1),
          olympiaGasLimitElasticity = Some(BaseFeeCalculator.ElasticityMultiplier)
        )
      )

    override lazy val vm: VMImpl = new VMImpl
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
    override lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)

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

    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
      classicSystem.spawn(
        Behaviors.receiveMessage[PendingTransactionsManager.Command] {
          case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
            Behaviors.same
          case _ => Behaviors.same
        },
        s"ptm-below-cutoff-${java.util.UUID.randomUUID()}"
      )

    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler

    lazy val engineApi = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExec,
      forkChoiceManager,
      Some(pendingTxManager),
      stateHeldInPlace =
        Option.when(pathLive)(() => storagesInstance.storages.pathStateStorage.flatMap(_.anchor).map(_.hash))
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

    private val sender: Address = SignedTransaction.getSender(transfer(0)).get

    private lazy val genesisStateRoot =
      val world = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        blockchain.getBackingMptStorage(0),
        (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      InMemoryWorldStateProxy
        .persistState(world.saveAccount(sender, Account(balance = UInt256(BigInt("1000000000000000000")))))
        .stateRootHash

    lazy val genesisHeader: BlockHeader = BlockHeader(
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

    if !pathLive then
      blockchainWriter.storeBlock(Block(genesisHeader, BlockBody(Nil, Nil))).commit()
      blockchainWriter.storeReceipts(genesisHeader.hash, Nil).commit()
      blockchainWriter.storeChainWeight(genesisHeader.hash, ChainWeight.zero).commit()
      storagesInstance.storages.appStateStorage.putBestBlockNumber(0).commit()

    private val zero32 = ByteString(new Array[Byte](32))

    def payloadOn(parent: Block, nonce: BigInt, randao: Byte): Block =
      engineApi
        .buildBlockOnParent(
          parent,
          PayloadAttributes(
            timestamp = parent.header.unixTimestamp.toLong + 1,
            prevRandao = ByteString(Array.fill(32)(randao)),
            suggestedFeeRecipient = Address(ByteString(new Array[Byte](20)))
          ),
          Seq(transfer(nonce)),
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
      val _ = engineApi
        .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero32, zero32), None)
        .unsafeRunSync()
        .getOrElse(fail("forkchoiceUpdated failed"))

    /** Canonical genesis -> b1 -> b2 -> b3, each executed by newPayload and made head by forkchoiceUpdated. */
    lazy val chain: Vector[Block] =
      if !pathLive then
        (1 to 3).foldLeft(Vector(Block(genesisHeader, BlockBody(Nil, Nil)))) { (built, n) =>
          val b = payloadOn(built.last, n - 1, n.toByte)
          newPayload(b).status shouldBe Valid
          forkchoice(b)
          built :+ b
        }
      else
        val builder = new Setup(false)
        val blocks = builder.chain
        blocks.foreach { b =>
          blockchainWriter
            .storeBlock(b)
            .and(
              blockchainWriter
                .storeReceipts(b.header.hash, builder.blockchainReader.getReceiptsByHash(b.header.hash).get)
            )
            .and(
              blockchainWriter
                .storeChainWeight(b.header.hash, builder.blockchainReader.getChainWeightByHash(b.header.hash).get)
            )
            .commit()
        }
        storagesInstance.storages.appStateStorage
          .putBestBlockInfo(
            com.chipprbots.ethereum.domain.appstate.BlockInfo(blocks.last.hash.value, blocks.last.number.value)
          )
          .commit()
        blocks

    /** The cutoff at block `n` of the chain, as the start-up check records it. */
    def cutAt(n: Int): Unit = cutAt(n, chain(n).hash.value)

    def cutAt(n: Int, hash: ByteString): Unit =
      val appState = storagesInstance.storages.appStateStorage
      appState.recordHistoryCutoff(HistoryCutoff(n, hash)).commit()
      appState.historyRange.refresh()

    /** What the backfill never fetched below the cutoff (or the prune deleted): the body and the receipts. */
    def notKept(b: Block): Unit =
      blockchainWriter.removeBlockBody(b.header.hash).commit()
      storagesInstance.storages.receiptStorage.remove(b.header.hash.value).commit()

  "engine_newPayload for a block below the history cutoff" should {
    for pathLive <- EphemOnLayout.Both do

      s"answer SYNCING or ACCEPTED, never INVALID, and neither execute it nor store its body or receipts ${EphemOnLayout.name(pathLive)}" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new Setup(pathLive):
        val b1: Block = chain(1)
        cutAt(2)
        notKept(b1)
        val ran: Int = executions.get()
        val status: PayloadStatus = newPayload(b1).status
        Seq(Syncing, Accepted) should contain(status)
        executions.get() shouldBe ran
        blockchainReader.getBlockBodyByHash(b1.header.hash) shouldBe None
        blockchainReader.getReceiptsByHash(b1.header.hash) shouldBe None
        // the head did not move, and the header is still the canonical one
        blockchainReader.getBestBlockNumber shouldBe BigInt(3)
        blockchainReader.getBlockHeaderByNumber(1).map(_.hash) shouldBe Some(b1.header.hash)

      s"answer VALID for one whose receipts are still stored (rows the prune has not reached): known, not re-run ${EphemOnLayout.name(pathLive)}" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new Setup(pathLive):
        val b1: Block = chain(1)
        cutAt(2)
        val ran: Int = executions.get()
        newPayload(b1).status shouldBe Valid
        executions.get() shouldBe ran

      // Hash layout only: it executes a new payload, and on the unified layout this fixture holds no state to run it
      // on (its genesis state is made on the hash store). The check it pins reads no state: headers, the best block
      // number and the cutoff, the same on both layouts.
      if !pathLive then
        s"execute a block below the cutoff above the head: a head under the cutoff moves on (F-W3) ${EphemOnLayout.name(pathLive)}" taggedAs (
          UnitTest,
          ConsensusTest
        ) in new Setup(pathLive):
          val b2: Block = chain(2)
          // a cutoff at block 10, which this node has not reached: the blocks up to it are executed to get there
          cutAt(10, ByteString(Array.fill(32)(0x5c.toByte)))
          val b4: Block = payloadOn(chain(3), 3, 4)
          // its header already held, by hash (as an earlier optimistic newPayload stores it): above the head, it is still run
          blockchainWriter.storeBlockHeaderByHashOnly(b4.header).commit()
          val ran: Int = executions.get()
          newPayload(b4).status shouldBe Valid
          executions.get() shouldBe ran + 1
          blockchainReader.getReceiptsByHash(b4.header.hash) should not be empty
          b2.header.number.value should be < BigInt(10)
  }

  "engine_getPayloadBodiesBy*" should {
    for pathLive <- EphemOnLayout.Both do

      s"answer a null entry for a block below the cutoff, cutoff first, by hash and by number, V1 and V2 ${EphemOnLayout.name(pathLive)}" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new Setup(pathLive):
        val (b1, b2) = (chain(1), chain(2))
        // with none, every body is served
        engineApi.getPayloadBodyByHash(b1.hash.value) should not be empty
        cutAt(2)
        // block 1's body is still stored: it is null all the same
        blockchainReader.getBlockBodyByHash(b1.header.hash) should not be empty
        engineApi.getPayloadBodyByHash(b1.hash.value) shouldBe None
        engineApi.getPayloadBodyByNumber(1) shouldBe None
        engineApi.getPayloadBodyV2ByHash(b1.hash.value) shouldBe None
        engineApi.getPayloadBodyV2ByNumber(1) shouldBe None
        engineApi.getPayloadBodyByHash(b2.hash.value).map(_._1.size) shouldBe Some(1)
        engineApi.getPayloadBodyByNumber(2).map(_._1.size) shouldBe Some(1)
        engineApi.getPayloadBodyV2ByNumber(3) should not be empty
  }

  "A proof-of-work block gossiped from below the history cutoff" should {

    "not be imported again, nor its body or receipts stored, on either state layout" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      // ConsensusAdapter takes a block whose body is not stored for an unknown one (isBlockADuplicate reads the body):
      // below the cutoff it is refused by the import's own checks, and nothing of it is written back
      val oracle = new EtcPowReorgMatrixSpec.Oracle
      val chain: List[Block] = oracle.extend(oracle.genesis, 12, difficulty = 1000)
      Seq(false, true).foreach { guard =>
        withClue(s"guard $guard: ") {
          val node = new EtcPowReorgMatrixSpec.Node(
            s"guard $guard",
            guard,
            identity,
            new PowForkChoice(_ => false, PowForkChoiceSpec.NoCoin)
          )
          node.importAll(chain) shouldBe a[com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop]
          val appState = node.storagesInstance.storages.appStateStorage
          appState.recordHistoryCutoff(HistoryCutoff(8, chain(7).hash.value)).commit()
          appState.historyRange.refresh()
          val old = chain(2) // block 3, below the cutoff: its body and receipts not kept
          node.blockchainWriter.removeBlockBody(old.header.hash).commit()
          node.storagesInstance.storages.receiptStorage.remove(old.header.hash.value).commit()

          val result = node.importOne(old)
          result should not be a[com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop]
          result should not be a[com.chipprbots.ethereum.blockchain.sync.regular.ChainReorganised]
          node.blockchainReader.getBlockBodyByHash(old.header.hash) shouldBe None
          node.blockchainReader.getReceiptsByHash(old.header.hash) shouldBe None
          node.bestHash shouldBe chain.last.hash
          info(s"guard $guard: $result")
        }
      }
    }
  }
