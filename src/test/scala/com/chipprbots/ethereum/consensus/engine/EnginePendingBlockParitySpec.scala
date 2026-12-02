package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.Block.BlockEnc
import com.chipprbots.ethereum.jsonrpc.EnginePendingSource
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockResult
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.ledger.QueuePredeploys
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
import com.chipprbots.ethereum.rlp.encode as rlpEncode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The node's pending block (B-624) against the Engine API's payloads and block import (B-643, B-628):
  *   - a pending read between engine_forkchoiceUpdated and engine_getPayload changes nothing of the payload: its RLP
  *     and its engine_getPayload envelope are those of a node no one asked "pending", with transactions that raise in
  *     one build and not the other (the two records of raising transactions are apart);
  *   - the pending block imports: engine_newPayload answers VALID for it, so its state root, receipts root and
  *     withdrawals root are import's, on the hash layout and the unified one;
  *   - the EIP-4788 call is not made for it, as go-ethereum's `getPending` passes no beacon root (B-628); the EIP-2935
  *     call is;
  *   - an Amsterdam pending block names its slot and carries the access list its execution built;
  *   - the source writes nothing to the datadir on either layout.
  *
  * The chain is hive's post-merge ETH shape ([[EestBlockchainReplay.configFor]]): every fork named by the network at
  * genesis, chain id 1.
  */
// scalastyle:off magic.number
class EnginePendingBlockParitySpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val ChainId = BigInt(1)
  private val zero32 = ByteString(new Array[Byte](32))
  private val feeRecipient = Address(ByteString(Array.fill(20)(0x77.toByte)))
  private val Recipient = Address(0xbeef)

  private val keys: Seq[AsymmetricCipherKeyPair] = (1 to 3).map(i => crypto.keyPairFromPrvKey(BigInt(0x2000 + i)))
  private def address(key: AsymmetricCipherKeyPair): Address = Address(key)

  private def transfer(
      key: AsymmetricCipherKeyPair,
      nonce: BigInt,
      to: Address = Recipient,
      gasLimit: BigInt = 21_000
  ): SignedTransaction =
    SignedTransaction.sign(
      TransactionWithDynamicFee(
        ChainId,
        nonce = nonce,
        maxPriorityFeePerGas = 1_000_000_000,
        maxFeePerGas = 2_000_000_000,
        gasLimit = GasAmount(gasLimit),
        receivingAddress = Some(to),
        value = 1,
        payload = ByteString.empty,
        accessList = Nil
      ),
      key,
      Some(ChainId)
    )

  private class Env(val pathLive: Boolean) extends EphemOnLayout:
    override lazy val validators: Validators = ValidatorsExecutor(Protocol.EngineApi)
    override lazy val vm: VMImpl = new VMImpl

  /** A node at genesis on `network`, its pool holding what the test sets.
    *
    * @param withBeaconRoots
    *   the EIP-4788 contract is in the genesis
    * @param raiseInPending
    *   the pending block's execution throws while the block carries one of these transactions
    * @param raiseInPayload
    *   a payload's execution throws while the block carries one of these transactions
    */
  private class Chain(
      network: String,
      pathLive: Boolean = false,
      withBeaconRoots: Boolean = false,
      raiseInPending: Set[ByteString] = Set.empty,
      raiseInPayload: Set[ByteString] = Set.empty,
      // the node's mining.header-extra-data, as NodeBuilder passes it (B-666); None: the service's default
      builderExtraData: Option[ByteString] = None
  ):
    private val env = new Env(pathLive)
    import env.{blockQueue, blockchain, blockchainReader, blockchainWriter, mining, storagesInstance}

    given config: BlockchainConfig = EestBlockchainReplay
      .configFor(env.blockchainConfig, network, ChainId)
      .fold(err => throw new IllegalStateException(err), identity)

    private def hex(address: Address): String = Hex.toHexString(address.bytes.toArray)
    private def predeploy(code: ByteString) = GenesisAccount(None, UInt256.Zero, Some(code), Some(UInt256(1)), None)
    private def funded = GenesisAccount(None, UInt256(BigInt(10).pow(19)), None, Some(UInt256.Zero), None)

    private val amsterdam = config.isAmsterdamTimestamp(Timestamp(0))
    private val cancun = config.isCancunTimestamp(Timestamp(0))
    private val systemContracts: Map[String, GenesisAccount] =
      Map(
        hex(BlockExecution.WithdrawalQueueAddress) -> predeploy(QueuePredeploys.WithdrawalQueueCode),
        hex(BlockExecution.ConsolidationQueueAddress) -> predeploy(QueuePredeploys.ConsolidationQueueCode),
        hex(BlockExecution.HistoryStorageAddress) -> predeploy(BlockExecution.HistoryStorageCode)
      ) ++ (if amsterdam then
              Map(
                hex(BlockExecution.BuilderDepositQueueAddress) -> predeploy(QueuePredeploys.BuilderDepositQueueCode),
                hex(BlockExecution.BuilderExitQueueAddress) -> predeploy(QueuePredeploys.BuilderExitQueueCode)
              )
            else Map.empty) ++
        (if withBeaconRoots then
           Map(hex(BlockExecution.BeaconRootContractAddress) -> predeploy(BlockExecution.BeaconRootsCode))
         else Map.empty)

    GenesisDataLoader
      .over(blockchainReader, blockchainWriter, storagesInstance.storages)
      .loadGenesisData(
        GenesisData(
          nonce = ByteString(new Array[Byte](8)),
          mixHash = Some(zero32),
          difficulty = "0x0",
          extraData = ByteString.empty,
          gasLimit = "0x5f5e100", // 100,000,000
          coinbase = ByteString(new Array[Byte](20)),
          timestamp = "0x0",
          alloc = keys.map(key => hex(address(key)) -> funded).toMap ++ systemContracts,
          baseFeePerGas = Some("0x7"),
          excessBlobGas = Option.when(cancun)("0x0"),
          blobGasUsed = Option.when(cancun)("0x0")
        )
      )
      .get

    val genesis: Block = blockchainReader.getBestBlock.getOrElse(fail("no genesis"))

    private def raises(block: Block, hashes: Set[ByteString]): Boolean =
      block.body.transactionList.exists(stx => hashes(stx.hash.value))

    private val blockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      new BlockValidation(mining, blockchainReader, blockQueue)
    ):
      override def executeForProposer(block: Block)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, BlockResult] =
        if raises(block, raiseInPayload) then throw new ArithmeticException("payload seam")
        else super.executeForProposer(block)
      override def executeForPending(block: Block)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, BlockResult] =
        if raises(block, raiseInPending) then throw new ArithmeticException("pending seam")
        else super.executeForPending(block)

    val pool: AtomicReference[Seq[SignedTransaction]] = new AtomicReference(Nil)

    private val poolActor = env.classicSystem.spawn(
      Behaviors.receiveMessage[PendingTransactionsManager.Command] {
        case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
          replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
            SignedTransactionWithSender
              .getSignedTransactions(pool.get(), Timestamp.Zero)(using config)
              .map(PendingTransactionsManager.PendingTransaction(_, 0L))
          )
          Behaviors.same
        case _ => Behaviors.same
      },
      s"ptm-pending-parity-${java.util.UUID.randomUUID()}"
    )

    given typedScheduler: org.apache.pekko.actor.typed.Scheduler = env.classicSystem.toTyped.scheduler

    val engine = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExecution,
      new ForkChoiceManager(blockchainReader, blockchainWriter),
      Some(poolActor),
      stateHeldInPlace =
        Option.when(pathLive)(() => storagesInstance.storages.pathStateStorage.flatMap(_.anchor).map(_.hash)),
      builderExtraData = builderExtraData.getOrElse(EngineApiService.DefaultBuilderExtraData)
    )(using config, typedScheduler)

    /** The node's pending block on genesis at the clock's second `now`, as the source builds it. */
    def pendingAt(now: Long, extraData: ByteString = EnginePendingSource.DefaultExtraData): BuiltBlock =
      engine
        .buildPendingBlock(genesis, EnginePendingSource.attributesOn(genesis.header, now, feeRecipient), extraData)
        .unsafeRunSync()

    /** A source over this node, its clock at `now`. */
    def source(now: Long): EnginePendingSource =
      new EnginePendingSource(blockchainReader, engine, () => feeRecipient, config, ioRuntime, epochSecond = () => now)

    /** The attributes a consensus client sends for a payload on genesis at `timestamp`. */
    def clAttributes(timestamp: Long): PayloadAttributes =
      val ts = Timestamp(timestamp)
      PayloadAttributes(
        timestamp = timestamp,
        prevRandao = ByteString(Array.fill(32)(0x42.toByte)),
        suggestedFeeRecipient = Address(ByteString(Array.fill(20)(0x11.toByte))),
        withdrawals = Option.when(config.isShanghaiTimestamp(ts))(Nil),
        parentBeaconBlockRoot = Option.when(config.isCancunTimestamp(ts))(ByteString(Array.fill(32)(0x07.toByte))),
        slotNumber = Option.when(config.isAmsterdamTimestamp(ts))(BigInt(1))
      )

    /** engine_forkchoiceUpdated on genesis with `attrs`: the payload id. */
    def forkchoiceUpdated(attrs: PayloadAttributes): ByteString =
      engine
        .forkchoiceUpdated(ForkChoiceState(genesis.hash.value, zero32, zero32), Some(attrs))
        .unsafeRunSync()
        .fold(err => fail(s"forkchoiceUpdated failed: $err"), identity)
        .payloadId
        .getOrElse(fail("forkchoiceUpdated returned no payload id"))

    private lazy val controller = new EngineApiController(engine, None, config)

    /** engine_getPayloadV`version` as a consensus client sends it, through the controller: the envelope. */
    def getPayloadCall(version: Int, payloadId: ByteString): JsonRpcResponse =
      val idHex = "0x" + Hex.toHexString(payloadId.toArray)
      val params = Some(JArray(List(JString(idHex))))
      val request = JsonRpcRequest("2.0", s"engine_getPayloadV$version", params, Some(JInt(1)))
      controller.handleRequest(request).unsafeRunSync()

    def served(payloadId: ByteString): ServedPayload =
      engine.resolvePayload(payloadId).unsafeRunSync().fold(err => fail(s"no payload: $err"), identity)

    /** engine_newPayload of `block`, as a consensus client would send it. */
    def newPayload(block: Block): PayloadStatusV1 =
      val h = block.header
      engine
        .newPayload(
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
            baseFeePerGas = h.baseFee.getOrElse(BigInt(0)),
            blockHash = h.hash.value,
            transactions =
              block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable))),
            withdrawals = h.withdrawalsRoot.flatMap(_ => block.body.withdrawals),
            blobGasUsed = h.blobGasUsed,
            excessBlobGas = h.excessBlobGas,
            parentBeaconBlockRoot = h.parentBeaconBlockRoot.map(_.value),
            expectedBlobVersionedHashes = h.parentBeaconBlockRoot.map(_ => Nil),
            executionRequests = h.requestsHash.map(_ => Nil)
          )
        )
        .unsafeRunSync()

    /** Every key of the datadir with its value. */
    def datadir: Map[ByteString, ByteString] =
      storagesInstance.dataSource.storage.map((key, value) => ByteString(key.array()) -> ByteString(value))

  private def hashesOf(block: Block): Seq[ByteString] = block.body.transactionList.map(_.hash.value)

  "A pending read between engine_forkchoiceUpdated and engine_getPayload" should {

    "leave the payload's RLP and its engine_getPayload envelope as a node no one asked 'pending' serves them" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val kept = transfer(keys(0), 0)
      // raises in a pending build only, and in a payload build only
      val pendingRaises = transfer(keys(1), 0)
      val payloadRaises = transfer(keys(2), 0)
      def node(): Chain =
        val chain = new Chain(
          "Prague",
          raiseInPending = Set(pendingRaises.hash.value),
          raiseInPayload = Set(payloadRaises.hash.value)
        )
        chain.pool.set(Seq(kept, pendingRaises, payloadRaises))
        chain
      val read = node()
      val control = node()
      val attrs = read.clAttributes(12)

      // the pending build first: it finds `pendingRaises` raising, in its own record
      hashesOf(read.pendingAt(12).block) should contain theSameElementsAs Seq(kept.hash.value, payloadRaises.hash.value)
      val id = read.forkchoiceUpdated(attrs)
      // a pending read between the build and engine_getPayload, which finds `payloadRaises` raising in the payload's
      // record no more than the first did
      hashesOf(read.pendingAt(12).block) should contain theSameElementsAs Seq(kept.hash.value, payloadRaises.hash.value)
      val envelope = read.getPayloadCall(4, id)

      val controlId = control.forkchoiceUpdated(attrs)
      val controlEnvelope = control.getPayloadCall(4, controlId)

      id shouldBe controlId
      envelope.error shouldBe None
      envelope.result shouldBe controlEnvelope.result
      val payload = read.served(id)
      val controlPayload = control.served(controlId)
      val rlp: ByteString = payload.block.toBytes
      val controlRlp: ByteString = controlPayload.block.toBytes
      rlp shouldBe controlRlp
      payload.receipts shouldBe controlPayload.receipts
      payload.executionRequests shouldBe controlPayload.executionRequests
      payload.blobsBundle shouldBe controlPayload.blobsBundle
      payload.blockAccessList shouldBe controlPayload.blockAccessList
      // the payload left out what raised in its own builds, and only that
      hashesOf(payload.block) should contain theSameElementsAs Seq(kept.hash.value, pendingRaises.hash.value)
    }
  }

  "An engine payload's extra data (B-666)" should {

    "be the shipped mining.header-extra-data by default: the bytes payloads always carried" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      // what conf/base/mining.conf ships, read as MiningConfig reads it, is the service's default
      val shipped = com.typesafe.config.ConfigFactory
        .parseResources("conf/base/mining.conf")
        .getString("mining.header-extra-data")
      shipped shouldBe "fukuii"
      ByteString(shipped.getBytes) shouldBe EngineApiService.DefaultBuilderExtraData

      val chain = new Chain("Prague")
      val payload = chain.served(chain.forkchoiceUpdated(chain.clAttributes(12))).block
      payload.header.extraData shouldBe ByteString("fukuii".getBytes)
    }

    "be the configured value, as go-ethereum's miner.ExtraData, in engine_getPayload and to newPayload" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val configured = ByteString("my-pool/v1".getBytes)
      val chain = new Chain("Prague", builderExtraData = Some(configured))
      chain.pool.set(Seq(transfer(keys(0), 0)))
      val id = chain.forkchoiceUpdated(chain.clAttributes(12))
      val envelope = chain.getPayloadCall(4, id)
      envelope.error shouldBe None
      val extraData = envelope.result.map(_ \ "executionPayload" \ "extraData")
      extraData shouldBe Some(JString("0x" + Hex.toHexString(configured.toArray)))
      val payload = chain.served(id).block
      payload.header.extraData shouldBe configured
      // and the payload is one this node validates
      val other = new Chain("Prague", builderExtraData = Some(configured))
      val status = other.newPayload(payload)
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe PayloadStatus.Valid)
    }
  }

  "The pending block" should {

    for pathLive <- EphemOnLayout.Both do
      val layout = EphemOnLayout.name(pathLive)
      for network <- Seq("Shanghai", "Prague") do
        s"be one engine_newPayload answers VALID: import's state, receipts and withdrawals roots ($network) $layout" taggedAs (
          UnitTest,
          ConsensusTest
        ) in {
          val chain = new Chain(network, pathLive = pathLive)
          chain.pool.set(Seq(transfer(keys(0), 0), transfer(keys(0), 1), transfer(keys(1), 0)))
          val built = chain.pendingAt(12)
          built.block.body.transactionList should have size 3
          built.world.map(_.stateRootHash) shouldBe Some(built.block.header.stateRoot.value)
          built.block.header.withdrawalsRoot shouldBe Some(BlockHeader.EmptyMpt)
          val status = chain.newPayload(built.block)
          withClue(s"validationError=${status.validationError}: ")(status.status shouldBe PayloadStatus.Valid)
        }

    for pathLive <- EphemOnLayout.Both do
      s"be built by its source and leave the datadir as it was ${EphemOnLayout.name(pathLive)}" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        val chain = new Chain("Prague", pathLive = pathLive)
        chain.pool.set(Seq(transfer(keys(0), 0)))
        val before = chain.datadir
        val pending = chain.source(12).pending().getOrElse(fail("no pending block"))
        pending.pendingBlock.block.header.number shouldBe BlockNumber(1)
        pending.pendingBlock.block.body.transactionList should have size 1
        pending.worldState.getAccount(Recipient).map(_.balance) shouldBe Some(UInt256(1))
        pending.worldState.stateRootHash shouldBe pending.pendingBlock.block.header.stateRoot.value
        chain.datadir shouldBe before
      }

    "make no EIP-4788 call (go-ethereum passes no beacon root), and make the EIP-2935 call (B-628)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain("Prague", withBeaconRoots = true)
      val timestamp = 12L
      val pending = chain.pendingAt(timestamp, extraData = ByteString("fukuii".getBytes))
      val world = pending.world.getOrElse(fail("no world"))
      val ring = BigInt(timestamp) % BlockExecution.BeaconRootHistoryBufferLength
      world.getStorage(BlockExecution.BeaconRootContractAddress).load(ring) shouldBe BigInt(0)
      world.getStorage(BlockExecution.HistoryStorageAddress).load(BigInt(0)) shouldBe
        BigInt(1, chain.genesis.hash.value.toArray)
      // the header still carries the zero hash: this node's Cancun header cannot leave the field out
      pending.block.header.parentBeaconBlockRoot.map(_.value) shouldBe Some(zero32)

      // the payload built at the same second with the same header makes the call: one state apart, and only that
      val sameHeader = PayloadAttributes(
        timestamp = timestamp,
        prevRandao = zero32,
        suggestedFeeRecipient = feeRecipient,
        withdrawals = Some(Nil),
        parentBeaconBlockRoot = Some(zero32)
      )
      val payload = chain.served(chain.forkchoiceUpdated(sameHeader)).block
      payload.header.copy(stateRoot = pending.block.header.stateRoot) shouldBe pending.block.header
      payload.header.stateRoot should not be pending.block.header.stateRoot
    }

    "be an Amsterdam block that names its slot and carries the access list its execution built" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain("Amsterdam")
      // to an account that exists, with room for whatever an Amsterdam transfer is charged beyond 21,000
      val to = address(keys(1))
      chain.pool.set(Seq(transfer(keys(0), 0, to = to, gasLimit = 100_000)))
      val built = chain.pendingAt(12)
      val header = built.block.header
      // the genesis' slot is 0: the parent's + 1
      header.slotNumber shouldBe Some(BigInt(1))
      built.block.body.transactionList should have size 1
      val accessList = built.blockAccessList.getOrElse(fail("no block access list"))
      header.blockAccessListHash shouldBe Some(accessList.hash)
      built.world.map(_.stateRootHash) shouldBe Some(header.stateRoot.value)
      // go-ethereum's `PreExecution` with no beacon root: the history call at index 0, no beacon roots call
      val touched = accessList.accounts.map(_.address).toSet
      touched should contain(BlockExecution.HistoryStorageAddress)
      touched should not contain BlockExecution.BeaconRootContractAddress
      touched should contain(to)
    }
  }
