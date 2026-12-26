package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.mpt.HexPrefix
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingRootNodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** A block that calls a contract whose bytecode this node does not hold is a MISSING-DATA case, not an invalid block.
  *
  * Devnet-8 block 318074: SNAP healing delivered a contract with a codeHash and no bytecode, execution ran the call as
  * a call to an EOA, the block was reported INVALID, and the node then answered `parent block was previously
  * invalidated` for every descendant until restarted. `getCode` now throws `MissingCodeException`, which must reach the
  * CL as ACCEPTED/SYNCING with NOTHING recorded in the invalid-block registry, and the same block must execute and come
  * back VALID once the code is present.
  */
// scalastyle:off magic.number
class EngineApiMissingCodeSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val code = ByteString(Array[Byte](0x00)) // STOP
  private val codeHash = CodeHash(kec256(code))
  private val contract = Address(ByteString(Array.fill[Byte](20)(0x16)))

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

    lazy val blockExec = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )
    lazy val forkChoiceManager = new ForkChoiceManager(blockchainReader, blockchainWriter)

    val poolContents: AtomicReference[Seq[SignedTransaction]] = new AtomicReference(Nil)

    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
      classicSystem.spawn(
        Behaviors.receiveMessage[PendingTransactionsManager.Command] {
          case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            val entries = poolContents.get().flatMap { stx =>
              SignedTransactionWithSender.getSignedTransactions(Seq(stx), Timestamp.Zero).map { withSender =>
                PendingTransactionsManager.PendingTransaction(withSender, 0L)
              }
            }
            replyTo ! PendingTransactionsManager.PendingTransactionsResponse(entries)
            Behaviors.same
          case _ => Behaviors.same
        },
        s"ptm-missing-code-${java.util.UUID.randomUUID()}"
      )

    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler

    lazy val engineApi = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExec,
      forkChoiceManager,
      Some(pendingTxManager),
      stateHeldInPlace = stateHeldAt
    )(using blockchainConfig, typedScheduler)

    /** The call's gas limit. 21000 leaves the contract no gas to run on, so its code changes nothing the block commits
      * to; a test that needs the code to matter gives it more.
      */
    def callGas: BigInt = 21000

    val callTx: SignedTransaction =
      SignedTransaction.sign(
        LegacyTransaction(
          nonce = 0,
          gasPrice = GasPrice(BigInt("30000000000")),
          gasLimit = GasAmount(callGas),
          receivingAddress = Some(contract),
          value = 0,
          payload = ByteString.empty
        ),
        BlockHelpers.keyPair,
        Some(blockchainConfig.chainId.value)
      )
    val sender: Address = SignedTransaction.getSender(callTx).get

    private val evmCodes = storagesInstance.storages.evmCodeStorage
    // The code is present while genesis and the block are built...
    evmCodes.put(codeHash.value, code).commit()

    private val genesisStateRoot =
      val world = InMemoryWorldStateProxy(
        evmCodes,
        scratchState,
        (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      InMemoryWorldStateProxy
        .persistState(
          world
            .saveAccount(sender, Account(balance = UInt256(BigInt("1000000000000000000"))))
            .saveAccount(contract, Account(nonce = UInt256(1), codeHash = codeHash))
        )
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

    /** The sender's account leaf in the genesis' state, and the position of its row: the nibbles above it. */
    lazy val accountRows = new PathNodeStorage(storagesInstance.dataSource)
    lazy val senderLeaf: LeafNode =
      MerklePatriciaTrie[Address, Account](genesisHeader.stateRoot.value.toArray, scratchState)(using
        Address.hashedAddressEncoder,
        Account.accountSerializer
      ).getProof(sender).flatMap(_.lastOption) match
        case Some(leaf: LeafNode) => leaf
        case other                => fail(s"no account leaf for the sender: $other")
    lazy val senderPosition: Array[Byte] =
      HexPrefix.bytesToNibbles(Address.hashedAddressEncoder.toBytes(sender)).dropRight(senderLeaf.key.size)

    private val zero32 = ByteString(new Array[Byte](32))

    /** Block 1 carrying `callTx`, built by the engine producer while the code is present. */
    def buildBlock1(): Block =
      poolContents.set(Seq(callTx))
      val attrs = PayloadAttributes(
        timestamp = genesisHeader.unixTimestamp.toLong + 1,
        prevRandao = ByteString(Array.fill(32)(0x42.toByte)),
        suggestedFeeRecipient = Address(ByteString(new Array[Byte](20)))
      )
      val response = engineApi
        .forkchoiceUpdated(ForkChoiceState(genesisHeader.hash.value, zero32, zero32), Some(attrs))
        .unsafeRunSync()
      val payloadId =
        response.getOrElse(fail(s"forkchoiceUpdated failed: $response")).payloadId.getOrElse(fail("no id"))
      val block = engineApi.getPayload(payloadId).unsafeRunSync().getOrElse(fail("getPayload failed"))
      block.body.transactionList shouldBe Seq(callTx)
      block

    /** The same block, built by a node that holds the genesis' state in a store of its own ([[sealer]]): this node has
      * not read the state, so what execution reads are the rows as they are, and no row it verified before.
      */
    def block1OfAnotherNode(): Block =
      val attrs = PayloadAttributes(
        timestamp = genesisHeader.unixTimestamp.toLong + 1,
        prevRandao = ByteString(Array.fill(32)(0x42.toByte)),
        suggestedFeeRecipient = Address(ByteString(new Array[Byte](20)))
      )
      val builder = new EngineApiService(
        blockchainReader,
        blockchainWriter,
        sealer,
        new ForkChoiceManager(blockchainReader, blockchainWriter),
        None,
        stateHeldInPlace = stateHeldAt
      )(using blockchainConfig, typedScheduler)
      val block = builder
        .buildBlockOnParent(
          Block(genesisHeader, BlockBody(Nil, Nil)),
          attrs,
          Seq(callTx),
          ByteString.empty,
          genesisHeader.gasLimit,
          strict = true
        )
        .getOrElse(fail("build failed"))
        .block
      block.body.transactionList shouldBe Seq(callTx)
      block

    def dropCode(): Unit = evmCodes.remove(codeHash.value).commit()
    def holesOf(kind: String): Double =
      Option(Metrics.get().registry.find("engine.state.hole").tag("kind", kind).counter()).fold(0d)(_.count())
    def restoreCode(): Unit = evmCodes.put(codeHash.value, code).commit()
    // Bytes that are not the code under its hash; dropCode first, which evicts the execution cache's copy.
    def corruptCode(bytes: ByteString): Unit = evmCodes.put(codeHash.value, bytes).commit()

    def toPayload(block: Block): ExecutionPayload =
      import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
      import com.chipprbots.ethereum.rlp.encode as rlpEncode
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
          block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable))),
        withdrawals = block.header.withdrawalsRoot.flatMap(_ => block.body.withdrawals),
        blobGasUsed = block.header.blobGasUsed,
        excessBlobGas = block.header.excessBlobGas,
        parentBeaconBlockRoot = block.header.parentBeaconBlockRoot.map(_.value),
        executionRequests = block.header.requestsHash.map(_ => Nil)
      )

  "engine_newPayload for a block that calls a contract whose bytecode is missing" should {

    "answer ACCEPTED/SYNCING, never INVALID, and record nothing in the invalid-block registry" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val block1: Block = buildBlock1()
      dropCode()

      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()

      withClue(s"status=${status.status} validationError=${status.validationError}: ") {
        (status.status == Accepted || status.status == Syncing) shouldBe true
      }
      status.latestValidHash shouldBe None
      engineApi.invalidBlocksSnapshot shouldBe empty

    // spec 022 FR-014: execution's own report of the hole. Removing the service's call leaves every other test here green.
    "count the hole as engine_state_hole_total{kind}, once however often the consensus client retries" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val block1: Block = buildBlock1()
      dropCode()
      val before: Double = holesOf("code")
      engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      holesOf("code") shouldBe before + 1d

    // The other call site: a hole that reaches the service as an exception. It sits in a `catch`, which is why the
    // reporter must not throw.
    "count a hole that arrives as an exception too, and still answer" taggedAs (UnitTest, ConsensusTest) in new Setup:
      override lazy val blockExec: BlockExecution = new BlockExecution(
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
          throw new MissingRootNodeException(ByteString(Array.fill[Byte](32)(0x44)))
      val block1: Block = buildBlock1()
      val before: Double = holesOf("node")
      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      (status.status == Accepted || status.status == Syncing) shouldBe true
      holesOf("node") shouldBe before + 1d

    // beacon: the store throws MissingRootNodeException for any node it does not hold, so only the parent's root says this
    // one is the root. Both call sites have to pass it, for the label T063 reads to mean anything.
    "call a hole the root where it is the parent's state root, however execution reports it" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      override lazy val blockExec: BlockExecution = new BlockExecution(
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
          throw new MissingRootNodeException(genesisHeader.stateRoot.value)
      val block1: Block = buildBlock1()
      val before: Double = holesOf("root")
      engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      holesOf("root") shouldBe before + 1d

    "call it the root when execution returns the error too" taggedAs (UnitTest, ConsensusTest) in new Setup:
      override lazy val blockExec: BlockExecution = new BlockExecution(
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
          Left(BlockExecutionError.MPTError(new MissingRootNodeException(genesisHeader.stateRoot.value)))
      val block1: Block = buildBlock1()
      val before: Double = holesOf("root")
      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      (status.status == Accepted || status.status == Syncing) shouldBe true
      holesOf("root") shouldBe before + 1d

    "execute the same block and answer VALID once the bytecode is present (no verdict was cached)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val block1: Block = buildBlock1()
      dropCode()
      engineApi.newPayload(toPayload(block1)).unsafeRunSync().status should not be Invalid

      restoreCode()
      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)
      engineApi.invalidBlocksSnapshot shouldBe empty

    "not poison a descendant: forkchoiceUpdated on the block is not answered 'previously invalidated'" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val block1: Block = buildBlock1()
      dropCode()
      engineApi.newPayload(toPayload(block1)).unsafeRunSync()

      val fcu: Either[String, ForkchoiceUpdatedResponse] = engineApi
        .forkchoiceUpdated(
          ForkChoiceState(block1.hash.value, ByteString(new Array[Byte](32)), ByteString(new Array[Byte](32))),
          None
        )
        .unsafeRunSync()
      fcu.toOption.map(_.payloadStatus.status) should not be Some(Invalid)
  }

  // H3, review beacon: bytecode stored under the contract's code hash that is not that code (PUSH1 0 under STOP's hash)
  // ran as it was: the call used 3 gas more than the block says, and the engine answered INVALID for a valid block.
  // Checked against its hash on a cache miss, it is missing code: the block waits for it.
  "engine_newPayload for a block that calls a contract whose stored bytecode is not its code" should {

    "answer ACCEPTED/SYNCING, never INVALID, and VALID once the code is repaired (H3)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      override def callGas: BigInt = 50_000 // gas to run on, so the code that runs shows in the gas used
      val block1: Block = buildBlock1()
      dropCode()
      corruptCode(ByteString(Array[Byte](0x60, 0x00)))

      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()

      withClue(s"status=${status.status} validationError=${status.validationError}: ") {
        (status.status == Accepted || status.status == Syncing) shouldBe true
      }
      status.latestValidHash shouldBe None
      engineApi.invalidBlocksSnapshot shouldBe empty

      dropCode()
      restoreCode()
      val repaired: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      withClue(s"validationError=${repaired.validationError}: ")(repaired.status shouldBe Valid)
      engineApi.invalidBlocksSnapshot shouldBe empty
  }

  // spec 022 T062, beacon: the sender's account leaf in the parent state holds 0x80, which decodes to an empty value.
  // It read as "no account" before, so newPayload executed this valid block against a sender with no balance, found it
  // invalid, removed it and recorded the verdict. A stored entry that is not its node is a missing node now: the block
  // waits for its state. Nothing is stubbed: the engine's own producer builds the block, on another node, and
  // execution reads the row the corrupt bytes are planted in.
  "engine_newPayload over a stored account node that is not that node" should {

    "answer ACCEPTED/SYNCING, never INVALID, keep the block, and answer VALID once the node is repaired" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val block1: Block = block1OfAnotherNode()
      val good: Array[Byte] =
        accountRows.readAccountNode(senderPosition).getOrElse(fail("the sender's leaf has no row"))
      accountRows.writeAccountNode(senderPosition, Array(0x80.toByte))

      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()

      withClue(s"status=${status.status} validationError=${status.validationError}: ") {
        (status.status == Accepted || status.status == Syncing) shouldBe true
      }
      status.latestValidHash shouldBe None
      engineApi.invalidBlocksSnapshot shouldBe empty
      withClue("the block is kept, by hash: ") {
        blockchainReader.getBlockHeaderByHash(block1.hash) shouldBe defined
      }

      accountRows.writeAccountNode(senderPosition, good)
      val repaired: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      withClue(s"validationError=${repaired.validationError}: ")(repaired.status shouldBe Valid)
      engineApi.invalidBlocksSnapshot shouldBe empty

    // H3 case (c), review beacon N3: the sender's leaf stored again with a smaller balance, a valid node under the wrong
    // hash. It decoded and was believed: execution ran this valid block against a sender who could not pay, and the
    // engine answered INVALID. Read keccak first, it is a missing node: the block waits for its state.
    "answer ACCEPTED/SYNCING for a valid node under the wrong hash, and VALID once repaired (H3)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val block1: Block = block1OfAnotherNode()
      val good: Array[Byte] =
        accountRows.readAccountNode(senderPosition).getOrElse(fail("the sender's leaf has no row"))
      val poor: Account = Account(senderLeaf.value).get.copy(balance = UInt256.Zero)
      accountRows.writeAccountNode(
        senderPosition,
        com.chipprbots.ethereum.mpt.MptTraversals
          .encodeNode(LeafNode(senderLeaf.key, ByteString(Account.accountSerializer.toBytes(poor))))
      )

      val status: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()

      withClue(s"status=${status.status} validationError=${status.validationError}: ") {
        (status.status == Accepted || status.status == Syncing) shouldBe true
      }
      engineApi.invalidBlocksSnapshot shouldBe empty

      accountRows.writeAccountNode(senderPosition, good)
      val repaired: PayloadStatusV1 = engineApi.newPayload(toPayload(block1)).unsafeRunSync()
      withClue(s"validationError=${repaired.validationError}: ")(repaired.status shouldBe Valid)
      engineApi.invalidBlocksSnapshot shouldBe empty
  }
