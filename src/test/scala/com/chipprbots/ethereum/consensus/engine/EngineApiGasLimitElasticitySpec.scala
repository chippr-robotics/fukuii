package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Engine-path twin of `OlympiaGasLimitElasticitySpec`.
  *
  * `EngineApiService.newPayload` does NOT route through `BlockHeaderValidatorSkeleton` — it carries its own inline
  * pre-execution gas-limit check. That duplicate must apply the same EIP-1559 one-shot elasticity scaling at the
  * fork-activation block, or the engine path rejects exactly the payloads the block-import path accepts.
  *
  * Producer/validator asymmetry on this rule is the failure mode that caused the original removal, so the payload
  * builder is covered by the same field (`ForkBlockNumbers.olympiaGasLimitElasticity`).
  *
  * The harness also carries the other header rules that `newPayload` has to apply itself: the maximum gas limit
  * (B-1174) and the length of extraData (B-1175).
  */
// scalastyle:off magic.number
class EngineApiGasLimitElasticitySpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val GenesisGasLimit: BigInt = 3_000_000
  private val DoubledGasLimit: BigInt = GenesisGasLimit * 2
  private val GasLimitErrorFragment = "invalid gas limit change"
  private val MaxGasLimit: BigInt = BigInt(Long.MaxValue)

  /** Harness modelled on EngineApiServiceSpec.EngineApiTestSetup: real VM, real validators, ephemeral storage, genesis
    * at block 0 and a single executed block 1. Olympia (EIP-1559) activates at block 1, so block 1 IS the activation
    * block and its parent (genesis) is the last pre-fork block — the exact crossing the scaling rule governs.
    */
  private trait Setup extends EphemBlockchainTestSetup:

    /** Some(2) = ETH/London regime, None = ETC regime. */
    def elasticity: Option[Int]

    /** The parent's gas limit. */
    def genesisGasLimit: BigInt = GenesisGasLimit

    /** The genesis block's difficulty: 0 on a chain born proof-of-stake (hive, Sepolia's shadow forks), 1 on Hoodi. */
    def genesisDifficulty: BigInt = 0

    implicit override def blockchainConfig: BlockchainConfig =
      initBlockchainConfig
        .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
        .withUpdatedForkBlocks(
          _.copy(londonBlockNumber = BigInt(1), olympiaGasLimitElasticity = elasticity)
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
    // Replies immediately with an empty tx pool. Behaviors.ignore would work but costs a 3s ask
    // timeout per payload build, which is wall-clock noise in a consensus suite.
    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[
      com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
    ] = classicSystem.spawn(
      org.apache.pekko.actor.typed.scaladsl.Behaviors
        .receiveMessage[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command] {
          case com.chipprbots.ethereum.transactions.PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            replyTo ! com.chipprbots.ethereum.transactions.PendingTransactionsManager
              .PendingTransactionsResponse(Nil)
            org.apache.pekko.actor.typed.scaladsl.Behaviors.same
          case _ => org.apache.pekko.actor.typed.scaladsl.Behaviors.same
        },
      s"ptm-stub-gaslimit-elasticity-${java.util.UUID.randomUUID()}"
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
      val funded = world.saveAccount(
        Address(ByteString(Array.fill(20)(0x01.toByte))),
        Account(balance = UInt256(BigInt("1000000000000000000")))
      )
      InMemoryWorldStateProxy.persistState(funded).stateRootHash

    val genesisHeader: BlockHeader = BlockHeader(
      parentHash = BlockHash(ByteString(new Array[Byte](32))),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(new Array[Byte](20)),
      stateRoot = TrieRoot(genesisStateRoot),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = Difficulty(genesisDifficulty),
      number = BlockNumber(0),
      gasLimit = GasAmount(genesisGasLimit),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(1000),
      extraData = ByteString.empty,
      mixHash = BlockHash(ByteString(new Array[Byte](32))),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = HefPostOlympia(BaseFeeCalculator.InitialBaseFee)
    )

    holdState(Block(genesisHeader, BlockBody(Nil, Nil)))

    /** Build a fully valid, executed block 1 with the requested gas limit. */
    def buildBlock1(gasLimit: BigInt, extraData: ByteString = ByteString("fukuii".getBytes)): Block =
      val template = BlockHeader(
        parentHash = genesisHeader.hash,
        ommersHash = BlockHash(BlockHeader.EmptyOmmers),
        beneficiary = ByteString(new Array[Byte](20)),
        stateRoot = TrieRoot(ByteString.empty),
        transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
        receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
        logsBloom = BloomFilter.Empty,
        difficulty = Difficulty.Zero,
        number = BlockNumber(1),
        gasLimit = GasAmount(gasLimit),
        gasUsed = GasAmount(0),
        unixTimestamp = Timestamp(1001),
        extraData = extraData,
        mixHash = BlockHash(ByteString(Array.fill(32)(0x42.toByte))),
        nonce = ByteString(new Array[Byte](8)),
        extraFields = HefPostShanghai(
          baseFee = BaseFeeCalculator.InitialBaseFee,
          withdrawalsRoot = BlockHeader.EmptyMpt
        )
      )
      val block = Block(template, BlockBody(Nil, Nil, withdrawals = Some(Nil)))
      sealer.executeBlockNoValidation(block)(using blockchainConfig) match
        case Right((_, gasUsed, computedStateRoot)) =>
          Block(
            template.copy(stateRoot = TrieRoot(computedStateRoot), gasUsed = GasAmount(gasUsed)),
            block.body
          )
        case Left(error) => throw new RuntimeException(s"Failed to execute block: ${error.describe}")

    def blockToPayload(block: Block): ExecutionPayload =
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
        withdrawals = block.body.withdrawals
      )

    def newPayloadStatus(gasLimit: BigInt): PayloadStatusV1 =
      engineApi.newPayload(blockToPayload(buildBlock1(gasLimit))).unsafeRunSync()

    /** Drive the PRODUCER side: forkchoiceUpdated(head = genesis, attrs) then getPayload. Returns the gas limit the
      * payload builder chose for the activation block.
      */
    def producedActivationGasLimit(): BigInt =
      val fcs = ForkChoiceState(
        headBlockHash = genesisHeader.hash.value,
        safeBlockHash = genesisHeader.hash.value,
        finalizedBlockHash = genesisHeader.hash.value
      )
      val attrs = PayloadAttributes(
        timestamp = 1001L,
        prevRandao = ByteString(Array.fill(32)(0x42.toByte)),
        suggestedFeeRecipient = Address(ByteString(new Array[Byte](20))),
        withdrawals = Some(Nil)
      )
      val response = engineApi.forkchoiceUpdated(fcs, Some(attrs)).unsafeRunSync()
      val payloadId = response
        .getOrElse(throw new RuntimeException(s"forkchoiceUpdated failed: $response"))
        .payloadId
        .getOrElse(throw new RuntimeException("forkchoiceUpdated returned no payloadId"))
      engineApi
        .getPayload(payloadId)
        .unsafeRunSync()
        .getOrElse(throw new RuntimeException("getPayload failed"))
        .header
        .gasLimit
        .value

  private trait EthSetup extends Setup:
    override def elasticity: Option[Int] = Some(BaseFeeCalculator.ElasticityMultiplier)

  private trait EtcSetup extends Setup:
    override def elasticity: Option[Int] = None

  /** A parent at the protocol's maximum gas limit, 2^63 - 1, with no one-shot scaling: one more is inside the 1/1024
    * window, so only the maximum can refuse it.
    */
  private trait MaxGasLimitSetup extends Setup:
    override def elasticity: Option[Int] = None
    override def genesisGasLimit: BigInt = MaxGasLimit

  "EngineApiService.newPayload pre-execution gas limit check" should {

    "accept a doubled gas limit at the EIP-1559 activation block when elasticity is Some(2)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EthSetup:
      val status: PayloadStatusV1 = newPayloadStatus(DoubledGasLimit)
      withClue(s"validationError=${status.validationError}: ") {
        (status.validationError.getOrElse("") should not).include(GasLimitErrorFragment)
      }
      status.status shouldBe Valid

    "reject a doubled gas limit at the Olympia activation block when elasticity is None (ETC)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val status: PayloadStatusV1 = newPayloadStatus(DoubledGasLimit)
      status.status shouldBe Invalid
      status.validationError.getOrElse("") should include(GasLimitErrorFragment)

    // Under London, go-ethereum refuses an activation block that keeps the parent's gas limit: 3_000_000 is 3_000_000
    // away from the scaled parent (6_000_000), far outside the 5_859 bound. BlockHeaderValidatorSkeleton.validateGasLimit
    // refuses it too (OlympiaGasLimitElasticitySpec, "reject an unchanged gas limit at the activation block"). The
    // engine path used to let it through: its inline check had a clause go-ethereum does not have, "and the gas limit
    // differs from the parent's", so engine and import disagreed on this one header shape (B-1191).
    "refuse an unchanged gas limit at the activation block under Some(2), as import does" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EthSetup:
      val status: PayloadStatusV1 = newPayloadStatus(GenesisGasLimit)
      status.status shouldBe Invalid
      status.validationError.getOrElse("") should include(GasLimitErrorFragment)
      status.latestValidHash shouldBe Some(genesisHeader.hash.value)

    "accept an unchanged gas limit at the Olympia activation block when elasticity is None (ETC)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val status: PayloadStatusV1 = newPayloadStatus(GenesisGasLimit)
      withClue(s"validationError=${status.validationError}: ") {
        (status.validationError.getOrElse("") should not).include(GasLimitErrorFragment)
      }
      status.status shouldBe Valid

    "take BOTH the diff and the divisor from the scaled parent under Some(2)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EthSetup:
      //   raw-parent bound = 3_000_000 / 1024 = 2_929
      //   scaled bound     = 6_000_000 / 1024 = 5_859
      // 2P + 4_000 sits inside 5_859 but outside 2_929, so it only passes when the DIVISOR
      // is taken from the scaled parent too — not just the diff.
      val status: PayloadStatusV1 = newPayloadStatus(DoubledGasLimit + 4_000)
      withClue(s"validationError=${status.validationError}: ") {
        (status.validationError.getOrElse("") should not).include(GasLimitErrorFragment)
      }
      status.status shouldBe Valid
  }

  // B-1174. BlockHeaderValidatorSkeleton.validateGasLimit refuses a gas limit above 2^63 - 1 before its other gas-limit
  // rules; go-ethereum's beacon engine also refuses it before its gas-limit window (consensus/beacon, verifyHeader:
  // "invalid gasLimit: have %v, max %v", params.MaxGasLimit = 0x7fffffffffffffff). The inline check had a minimum and
  // the window, and no maximum.
  "EngineApiService.newPayload maximum gas limit" should {

    "reject a gas limit of 2^63, one above the maximum and inside the window" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new MaxGasLimitSetup:
      val status: PayloadStatusV1 = newPayloadStatus(MaxGasLimit + 1)
      status.status shouldBe Invalid
      status.latestValidHash shouldBe Some(genesisHeader.hash.value)
      status.validationError.getOrElse("") should include("invalid gasLimit")
      status.validationError.getOrElse("") should include(s"max $MaxGasLimit")

    "accept a gas limit of exactly 2^63 - 1" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new MaxGasLimitSetup:
      val status: PayloadStatusV1 = newPayloadStatus(MaxGasLimit)
      withClue(s"validationError=${status.validationError}: ") {
        status.status shouldBe Valid
      }
  }

  // B-1175. BlockHeaderValidatorSkeleton refuses extraData above 32 bytes (HeaderExtraDataError); newPayload runs with
  // alreadyValidated = true and had no such rule, so a payload with 33 bytes and a matching hash was executed and
  // answered VALID. go-ethereum refuses it in ExecutableDataToBlock (beacon/engine/types.go, "invalid extradata
  // length: %v"), after the transactions decode and before the block-hash check, and answers through
  // api.invalid(err, nil): INVALID, latestValidHash null, nothing recorded (eth/catalyst/api.go, at 7d452b5f).
  "EngineApiService.newPayload extraData length" should {

    def extra(length: Int): ByteString = ByteString(Array.fill(length)(0x5a.toByte))
    val TooLong = "invalid extradata length: 33"

    "refuse 33 bytes with INVALID and a null latestValidHash, and record nothing" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val block: Block = buildBlock1(GenesisGasLimit, extra(33))
      val status: PayloadStatusV1 = engineApi.newPayload(blockToPayload(block)).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include(TooLong)
      status.validationError.getOrElse("") should startWith("EXTRA_DATA_TOO_BIG")
      // a verdict on the envelope: the claimed hash is not marked invalid, and nothing is stored under it
      engineApi.invalidBlocksSnapshot shouldBe empty
      blockchainReader.getBlockHeaderByHash(block.header.hash) shouldBe None

    "accept exactly 32 bytes, and none" taggedAs (UnitTest, ConsensusTest) in new EtcSetup:
      for length <- Seq(32, 0) do
        val status: PayloadStatusV1 =
          engineApi.newPayload(blockToPayload(buildBlock1(GenesisGasLimit, extra(length)))).unsafeRunSync()
        withClue(s"$length bytes, validationError=${status.validationError}: ")(status.status shouldBe Valid)

    "refuse 33 bytes on an unknown parent too, where a well-formed payload is not judged" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val orphanParent: BlockHash = BlockHash(ByteString(Array.fill(32)(0x77.toByte)))
      def onUnknownParent(extraData: ByteString): PayloadStatusV1 =
        // not executed here (its parent's state is not held): a template with the claimed hash is all newPayload reads
        val header: BlockHeader = buildBlock1(GenesisGasLimit, extraData).header.copy(parentHash = orphanParent)
        engineApi
          .newPayload(blockToPayload(Block(header, BlockBody(Nil, Nil, withdrawals = Some(Nil)))))
          .unsafeRunSync()
      val refused: PayloadStatusV1 = onUnknownParent(extra(33))
      refused.status shouldBe Invalid
      refused.latestValidHash shouldBe None
      refused.validationError.getOrElse("") should include(TooLong)
      // the control: the same payload with 32 bytes is kept for later, not judged
      onUnknownParent(extra(32)).status shouldBe Accepted

    "report the extraData before a block hash that does not match" taggedAs (UnitTest, ConsensusTest) in new EtcSetup:
      val payload: ExecutionPayload = blockToPayload(buildBlock1(GenesisGasLimit, extra(33)))
        .copy(blockHash = ByteString(Array.fill(32)(0x13.toByte)))
      val status: PayloadStatusV1 = engineApi.newPayload(payload).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include(TooLong)

    "refuse 33 bytes for a block already stored with its receipts, and leave that block alone" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      // however it got here: the short-circuit for a block this node has executed must not answer VALID for it
      val block: Block = buildBlock1(GenesisGasLimit, extra(33))
      blockchainWriter.storeBlock(block).and(blockchainWriter.storeReceipts(block.header.hash, Nil)).commit()
      val status: PayloadStatusV1 = engineApi.newPayload(blockToPayload(block)).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include(TooLong)
      blockchainReader.getBlockHeaderByHash(block.header.hash) shouldBe Some(block.header)
      engineApi.invalidBlocksSnapshot shouldBe empty

    "refuse 33 bytes on a parent known to be invalid without the parent's verdict or its side effects" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      // The invalid-ancestor branch answers the ancestor's latestValidHash, removes the block stored under the claimed
      // hash and marks it invalid. A payload refused for its envelope gets none of that.
      val lastValid: ByteString = ByteString(Array.fill(32)(0x31.toByte))
      engineApi.invalidChainReporter.reportInvalid(genesisHeader.hash.value, lastValid)
      val recorded: Map[ByteString, Option[ByteString]] = engineApi.invalidBlocksSnapshot
      recorded.keySet shouldBe Set(genesisHeader.hash.value)

      val tooLong: Block = buildBlock1(GenesisGasLimit, extra(33))
      val status: PayloadStatusV1 = engineApi.newPayload(blockToPayload(tooLong)).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include(TooLong)
      engineApi.invalidBlocksSnapshot shouldBe recorded

      // the control: 32 bytes on the same parent takes the invalid-ancestor branch
      val wellFormed: Block = buildBlock1(GenesisGasLimit, extra(32))
      val inherited: PayloadStatusV1 = engineApi.newPayload(blockToPayload(wellFormed)).unsafeRunSync()
      inherited.status shouldBe Invalid
      inherited.latestValidHash shouldBe Some(lastValid)
      engineApi.invalidBlocksSnapshot.keySet shouldBe Set(genesisHeader.hash.value, wellFormed.header.hash.value)

    "report the extraData before a block access list that does not decode" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      // the empty byte string is not the RLP of a list (the empty list is 0xc0)
      def withBrokenAccessList(extraData: ByteString): PayloadStatusV1 =
        val payload =
          blockToPayload(buildBlock1(GenesisGasLimit, extraData)).copy(blockAccessList = Some(ByteString.empty))
        engineApi.newPayload(payload).unsafeRunSync()
      val status: PayloadStatusV1 = withBrokenAccessList(extra(33))
      status.status shouldBe Invalid
      status.validationError.getOrElse("") should include(TooLong)
      // the control: with 32 bytes the access list is what is reported
      withBrokenAccessList(extra(32)).validationError.getOrElse("") should include("INVALID_BLOCK_ACCESS_LIST")

    "report a transaction that does not decode before the extraData" taggedAs (UnitTest, ConsensusTest) in new EtcSetup:
      val payload: ExecutionPayload = blockToPayload(buildBlock1(GenesisGasLimit, extra(33)))
        .copy(transactions = Seq(ByteString(0xff.toByte)))
      val status: PayloadStatusV1 = engineApi.newPayload(payload).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include("invalid transaction 0")
      (status.validationError.getOrElse("") should not).include("extradata")
  }

  // B-1189. go-ethereum's ExecutableDataToBlock: "invalid logsBloom length: %v", checked right after extraData and
  // before the versioned hashes, answered through api.invalid(err, nil).
  "EngineApiService.newPayload logsBloom length" should {

    def bloom(length: Int): ByteString = ByteString(new Array[Byte](length))

    "refuse a bloom that is not 256 bytes with INVALID and a null latestValidHash, and record nothing" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val block: Block = buildBlock1(GenesisGasLimit)
      for length <- Seq(255, 257, 0) do
        val status: PayloadStatusV1 =
          engineApi.newPayload(blockToPayload(block).copy(logsBloom = bloom(length))).unsafeRunSync()
        withClue(s"$length bytes: ") {
          status.status shouldBe Invalid
          status.latestValidHash shouldBe None
          status.validationError shouldBe Some(s"invalid logsBloom length: $length")
        }
      engineApi.invalidBlocksSnapshot shouldBe empty
      blockchainReader.getBlockHeaderByHash(block.header.hash) shouldBe None
      // the control: the same payload with its own bloom
      engineApi.newPayload(blockToPayload(block)).unsafeRunSync().status shouldBe Valid

    "report extraData before the bloom, and the bloom before the versioned hashes" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val payload: ExecutionPayload = blockToPayload(buildBlock1(GenesisGasLimit)).copy(logsBloom = bloom(255))
      val both: PayloadStatusV1 =
        engineApi.newPayload(payload.copy(extraData = ByteString(new Array[Byte](33)))).unsafeRunSync()
      both.validationError.getOrElse("") should include("invalid extradata length: 33")
      val withHashes: PayloadStatusV1 = engineApi
        .newPayload(payload.copy(expectedBlobVersionedHashes = Some(Seq(ByteString(new Array[Byte](32))))))
        .unsafeRunSync()
      withHashes.validationError shouldBe Some("invalid logsBloom length: 255")
  }

  // The producer half. Shipping the validator half alone is the asymmetry that caused the
  // original removal: a builder that kept the raw parent gas limit at the activation block
  // would emit payloads its own newPayload round-trip rejects.
  "EngineApiService payload builder" should {

    "double the parent gas limit at the EIP-1559 activation block when elasticity is Some(2), then step toward the gas ceiling" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EthSetup:
      // go-ethereum at the London activation block (miner/worker.go:316-321 at 920c077):
      // CalcGasLimit(parent.GasLimit * ElasticityMultiplier, GasCeil) = CalcGasLimit(6,000,000, 60,000,000), one step of
      // 6,000,000 / 1024 - 1 = 5,858 above the doubled parent. Every engine payload moves toward the gas ceiling.
      producedActivationGasLimit() shouldBe DoubledGasLimit + 5_858

    "not double the parent gas limit at the Olympia activation block when elasticity is None (ETC-shaped config)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      // No one-shot scale: one CalcGasLimit step from the RAW parent toward the 60,000,000 gas ceiling,
      // 3,000,000 / 1024 - 1 = 2,928. (The engine builder is ETH-only; ETC's PoW miner does not come through here.)
      producedActivationGasLimit() shouldBe GenesisGasLimit + 2_928

    "produce a payload its own newPayload accepts (producer/validator round-trip)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EthSetup:
      val produced: BigInt = producedActivationGasLimit()
      val status: PayloadStatusV1 = newPayloadStatus(produced)
      withClue(s"validationError=${status.validationError}: ") {
        (status.validationError.getOrElse("") should not).include(GasLimitErrorFragment)
      }
      status.status shouldBe Valid
  }

  // B-1176. From Amsterdam the consensus client names the gas limit to build toward, a uint64. A target above the
  // protocol's maximum (2^63 - 1) took the built block's limit past it, one step of parent/1024 at a time, and
  // engine_newPayload refuses such a block (B-1174). go-ethereum's CalcGasLimit has no maximum either; no real chain
  // is near it.
  "EngineApiService.proposerGasLimit" should {

    "not step past the maximum gas limit, whatever the target" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new MaxGasLimitSetup:
      val uint64Max: BigInt = (BigInt(1) << 64) - 1
      engineApi.proposerGasLimit(genesisHeader, 1, Timestamp(1001), Some(uint64Max)).value shouldBe MaxGasLimit
      // a parent a few gas below the maximum reaches it and stops there
      val below: BlockHeader = genesisHeader.copy(gasLimit = GasAmount(MaxGasLimit - 5))
      engineApi.proposerGasLimit(below, 1, Timestamp(1001), Some(uint64Max)).value shouldBe MaxGasLimit
      // and a target at the maximum is reached exactly, as any other target
      engineApi.proposerGasLimit(below, 1, Timestamp(1001), Some(MaxGasLimit)).value shouldBe MaxGasLimit
  }

  // execution-apis paris.md, payload validation point 3: latestValidHash is "the hash of the most recent valid block
  // in the branch defined by payload and its ancestors", a block that was fully validated; 32 zero bytes when that
  // block is a proof-of-work block; null when it is not known. go-ethereum's `invalid` (eth/catalyst/api.go) returns
  // the zero hash for a parent with a non-zero difficulty.
  "EngineApiService: the latestValidHash of an INVALID payload" should {

    def fcuTo(engineApi: EngineApiService, head: ByteString, genesis: ByteString): PayloadStatusV1 =
      engineApi
        .forkchoiceUpdated(ForkChoiceState(head, genesis, genesis), None)
        .unsafeRunSync()
        .getOrElse(throw new RuntimeException("forkchoiceUpdated failed"))
        .payloadStatus

    "be null when a header rule fails on a parent that was never executed, and for what stands on it (B-1196)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      // A: stored by hash only (its parent is unknown), never executed
      val orphanParent: BlockHash = BlockHash(ByteString(Array.fill(32)(0x77.toByte)))
      val a: Block = Block(
        buildBlock1(GenesisGasLimit).header.copy(parentHash = orphanParent),
        BlockBody(Nil, Nil, withdrawals = Some(Nil))
      )
      engineApi.newPayload(blockToPayload(a)).unsafeRunSync().status shouldBe Accepted

      // B stands on A and breaks a header rule: its timestamp is its parent's
      val b: Block = Block(
        a.header.copy(parentHash = a.header.hash, number = BlockNumber(2)),
        BlockBody(Nil, Nil, withdrawals = Some(Nil))
      )
      val refused: PayloadStatusV1 = engineApi.newPayload(blockToPayload(b)).unsafeRunSync()
      refused.status shouldBe Invalid
      refused.validationError.getOrElse("") should include("invalid timestamp")
      // A was never validated: it is not "the most recent valid block" of anything
      refused.latestValidHash shouldBe None
      engineApi.invalidBlocksSnapshot shouldBe Map(b.header.hash.value -> None)

      // what stands on B inherits the verdict, with the same answer
      val c: Block = Block(
        b.header.copy(parentHash = b.header.hash, number = BlockNumber(3), unixTimestamp = Timestamp(1003)),
        BlockBody(Nil, Nil, withdrawals = Some(Nil))
      )
      val inherited: PayloadStatusV1 = engineApi.newPayload(blockToPayload(c)).unsafeRunSync()
      inherited.status shouldBe Invalid
      inherited.latestValidHash shouldBe None

      val asHead: PayloadStatusV1 = fcuTo(engineApi, b.header.hash.value, genesisHeader.hash.value)
      asHead.status shouldBe Invalid
      asHead.latestValidHash shouldBe None

    // "Not known" is not a verdict: it gives way to a block that becomes known (paris.md allows null only when the
    // ancestor cannot be determined).
    "name the parent once it has been executed, for a payload first refused on it unexecuted (B-1196)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val empty: BlockBody = BlockBody(Nil, Nil, withdrawals = Some(Nil))
      def emptyChild(parent: BlockHeader, timestamp: Long): Block =
        // no transaction, no withdrawal, no reward: the state is the parent's
        Block(
          parent.copy(
            parentHash = parent.hash,
            number = parent.number + 1,
            unixTimestamp = Timestamp(timestamp),
            extraFields = HefPostShanghai(
              baseFee = BaseFeeCalculator.calcBaseFee(parent, blockchainConfig),
              withdrawalsRoot = BlockHeader.EmptyMpt
            )
          ),
          empty
        )
      val one: Block = buildBlock1(GenesisGasLimit)
      val a: Block = emptyChild(one.header, 1002)
      // B stands on A and keeps A's timestamp
      val b: Block = emptyChild(a.header, 1002)

      // A arrives before its parent: kept, not executed. B is refused on it, and no valid block of its chain is known
      engineApi.newPayload(blockToPayload(a)).unsafeRunSync().status shouldBe Accepted
      val first: PayloadStatusV1 = engineApi.newPayload(blockToPayload(b)).unsafeRunSync()
      first.status shouldBe Invalid
      first.latestValidHash shouldBe None

      // the chain below arrives and is executed: A is valid now
      engineApi.newPayload(blockToPayload(one)).unsafeRunSync().status shouldBe Valid
      engineApi.newPayload(blockToPayload(a)).unsafeRunSync().status shouldBe Valid
      val again: PayloadStatusV1 = engineApi.newPayload(blockToPayload(b)).unsafeRunSync()
      again.status shouldBe Invalid
      again.validationError.getOrElse("") should include("invalid timestamp")
      again.latestValidHash shouldBe Some(a.header.hash.value)
      engineApi.invalidBlocksSnapshot shouldBe Map(b.header.hash.value -> Some(a.header.hash.value))

    "take its parent's latest valid block once the parent is found invalid, for a payload first refused on it unexecuted" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val orphanParent: BlockHash = BlockHash(ByteString(Array.fill(32)(0x77.toByte)))
      val a: Block = Block(
        buildBlock1(GenesisGasLimit).header.copy(parentHash = orphanParent),
        BlockBody(Nil, Nil, withdrawals = Some(Nil))
      )
      val b: Block = Block(
        a.header.copy(parentHash = a.header.hash, number = BlockNumber(2)),
        BlockBody(Nil, Nil, withdrawals = Some(Nil))
      )
      engineApi.newPayload(blockToPayload(a)).unsafeRunSync().status shouldBe Accepted
      engineApi.newPayload(blockToPayload(b)).unsafeRunSync().latestValidHash shouldBe None

      // block import finds A invalid, with the genesis block the latest valid one
      engineApi.invalidChainReporter.reportInvalid(a.header.hash.value, genesisHeader.hash.value)
      val again: PayloadStatusV1 = engineApi.newPayload(blockToPayload(b)).unsafeRunSync()
      again.status shouldBe Invalid
      again.latestValidHash shouldBe Some(genesisHeader.hash.value)

    "keep the first block named when a second report names another" taggedAs (UnitTest, ConsensusTest) in new EtcSetup:
      val invalid: ByteString = ByteString(Array.fill(32)(0x21.toByte))
      val right: ByteString = ByteString(Array.fill(32)(0x22.toByte))
      val wrong: ByteString = ByteString(Array.fill(32)(0x23.toByte))
      engineApi.invalidChainReporter.reportInvalid(invalid, right)
      engineApi.invalidChainReporter.reportInvalid(invalid, wrong)
      engineApi.invalidBlocksSnapshot shouldBe Map(invalid -> Some(right))

    "name the parent when a header rule fails on an executed proof-of-stake parent" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val status: PayloadStatusV1 = newPayloadStatus(DoubledGasLimit)
      status.status shouldBe Invalid
      status.latestValidHash shouldBe Some(genesisHeader.hash.value)

    "be 32 zero bytes when the latest valid block is a proof-of-work block: a header rule (B-1197)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      override def genesisDifficulty: BigInt = 1
      val bad: Block = buildBlock1(DoubledGasLimit)
      val status: PayloadStatusV1 = engineApi.newPayload(blockToPayload(bad)).unsafeRunSync()
      status.status shouldBe Invalid
      status.validationError.getOrElse("") should include(GasLimitErrorFragment)
      status.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))
      // the fork choice gives the same answer for it
      val asHead: PayloadStatusV1 = fcuTo(engineApi, bad.header.hash.value, genesisHeader.hash.value)
      asHead.status shouldBe Invalid
      asHead.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))

    "be 32 zero bytes when the latest valid block is a proof-of-work block: execution (B-1197)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      override def genesisDifficulty: BigInt = 1
      // the control: the block as built is VALID on the proof-of-work genesis
      val good: Block = buildBlock1(GenesisGasLimit)
      // the same block claiming another state root: executed, and refused
      val bad: Block = Block(
        good.header.copy(stateRoot = TrieRoot(ByteString(Array.fill(32)(0x5c.toByte)))),
        good.body
      )
      val status: PayloadStatusV1 = engineApi.newPayload(blockToPayload(bad)).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))
      // what stands on it inherits the answer
      val child: Block = Block(
        bad.header.copy(parentHash = bad.header.hash, number = BlockNumber(2), unixTimestamp = Timestamp(1002)),
        bad.body
      )
      val inherited: PayloadStatusV1 = engineApi.newPayload(blockToPayload(child)).unsafeRunSync()
      inherited.status shouldBe Invalid
      inherited.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))
      val asHead: PayloadStatusV1 = fcuTo(engineApi, bad.header.hash.value, genesisHeader.hash.value)
      asHead.status shouldBe Invalid
      asHead.latestValidHash shouldBe Some(ByteString(new Array[Byte](32)))
      engineApi.newPayload(blockToPayload(good)).unsafeRunSync().status shouldBe Valid

    "name the parent when execution fails on a proof-of-stake parent" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new EtcSetup:
      val good: Block = buildBlock1(GenesisGasLimit)
      val bad: Block = Block(
        good.header.copy(stateRoot = TrieRoot(ByteString(Array.fill(32)(0x5c.toByte)))),
        good.body
      )
      val status: PayloadStatusV1 = engineApi.newPayload(blockToPayload(bad)).unsafeRunSync()
      status.status shouldBe Invalid
      status.latestValidHash shouldBe Some(genesisHeader.hash.value)
  }
// scalastyle:on magic.number
