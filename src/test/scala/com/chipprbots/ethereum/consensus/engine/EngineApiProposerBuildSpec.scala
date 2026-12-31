package com.chipprbots.ethereum.consensus.engine

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.TestingService.BuildBlockResponse
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.testing.EngineTestChain
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobSidecar
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The engine producer path end to end — forkchoiceUpdated(head, attrs) -> getPayload -> newPayload — for the pool
  * transactions go-ethereum's miner leaves out, and for a transaction the execution itself rejects.
  *
  * The invariant under test: every payload we hand the CL is one we (and every other client) validate. Before, a
  * transaction the child block could not pay for went into the payload anyway, the lenient build's execution failed on
  * it, and the payload came back sealed over the PARENT's state root with every transaction still in its body — hive
  * `Blob Transactions On Block 1, * (Cancun)` saw its 6 blobs where it expected none.
  */
// scalastyle:off magic.number
class EngineApiProposerBuildSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val CancunTs: Long = 9999999995L // test application.conf: Cancun, not Prague
  private val PragueTs: Long = 9999999998L // test application.conf: Prague, not Osaka
  private val OsakaTs: Long = 9999999999L // test application.conf: Osaka

  /** @param genesisContracts
    *   code deployed at genesis (balance 1 wei, as go-ethereum's genesis allocs deploy predeploys)
    */
  abstract private class Setup(
      genesisTimestamp: Long,
      genesisExtraFields: HeaderExtraFields,
      genesisContracts: Seq[(Address, ByteString)] = Nil
  ) extends EphemBlockchainTestSetup:

    implicit override def blockchainConfig: BlockchainConfig =
      EngineTestChain
        .withEthForks(initBlockchainConfig)
        // a chain past its merge: without a terminal total difficulty import refuses a header of difficulty 0
        .copy(
          networkType = com.chipprbots.ethereum.utils.NetworkType.ETH,
          terminalTotalDifficulty = Some(BigInt(0))
        )
        .withUpdatedForkBlocks(
          _.copy(
            londonBlockNumber = BigInt(1),
            olympiaGasLimitElasticity = Some(BaseFeeCalculator.ElasticityMultiplier)
          )
        )

    override lazy val vm: VMImpl = new VMImpl
    // The REAL transaction validator (fee caps, balance, nonce, blob fee), not ScenarioSetup's always-succeed mock:
    // the point is that what the selection keeps is what execution accepts, and that what execution rejects is left
    // out of the payload.
    override lazy val validators: com.chipprbots.ethereum.consensus.validators.Validators =
      com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor(
        com.chipprbots.ethereum.consensus.mining.Protocol.EngineApi
      )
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

    /** (transaction, arrival millis) — what the stub pool answers. */
    val poolContents: AtomicReference[Seq[(SignedTransaction, Long)]] = new AtomicReference(Nil)
    val poolSampled: AtomicReference[Set[ByteString]] = new AtomicReference(Set.empty)

    /** The EIP-4844 network form the pool captured for its blob transactions (tx hash -> raw bytes). */
    val poolBlobBytes: AtomicReference[Map[ByteString, ByteString]] = new AtomicReference(Map.empty)

    /** Everything else the stub pool is told, in order; it changes nothing. */
    val poolTold: java.util.concurrent.LinkedBlockingQueue[PendingTransactionsManager.Command] =
      new java.util.concurrent.LinkedBlockingQueue()

    /** The next thing the stub pool is told: a tell arrives on the pool's own thread, so it is waited for. */
    def nextTold(): PendingTransactionsManager.Command =
      Option(poolTold.poll(10, java.util.concurrent.TimeUnit.SECONDS)).getOrElse(fail("the pool was told nothing"))

    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
      classicSystem.spawn(
        Behaviors.receiveMessage[PendingTransactionsManager.Command] {
          case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            val entries = poolContents.get().flatMap { case (stx, arrival) =>
              SignedTransactionWithSender.getSignedTransactions(Seq(stx), Timestamp.Zero).map { withSender =>
                PendingTransactionsManager.PendingTransaction(withSender, arrival)
              }
            }
            replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
              entries,
              poolBlobBytes.get(),
              poolSampled.get()
            )
            Behaviors.same
          case other =>
            // a removal is applied, as the pool applies it, before it is seen told
            other match
              case PendingTransactionsManager.RemoveTransactions(gone) =>
                val hashes = gone.map(_.hash).toSet
                poolContents.updateAndGet(_.filterNot((stx, _) => hashes(stx.hash)))
              case _ => ()
            poolTold.add(other)
            Behaviors.same
        },
        s"ptm-proposer-build-${java.util.UUID.randomUUID()}"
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

    private val random = new SecureRandom()
    private val to = Address(ByteString(Array.fill(20)(0x16.toByte)))
    private val chainId: BigInt = blockchainConfig.chainId.value

    val alice: AsymmetricCipherKeyPair = crypto.generateKeyPair(random)
    val bob: AsymmetricCipherKeyPair = crypto.generateKeyPair(random)
    val broke: AsymmetricCipherKeyPair = crypto.generateKeyPair(random) // never funded
    val carol: AsymmetricCipherKeyPair = crypto.generateKeyPair(random)

    private def address(key: AsymmetricCipherKeyPair): Address =
      Address(crypto.kec256(crypto.pubKeyFromKeyPair(key)))

    // Unprotected (pre-EIP-155) signature: the test config is ETC-shaped and activates EIP-155 far above block 1,
    // where the real validator rejects a chain-id-protected legacy signature.
    def legacy(key: AsymmetricCipherKeyPair, nonce: BigInt): SignedTransaction =
      SignedTransaction.sign(
        LegacyTransaction(nonce, GasPrice(BigInt("30000000000")), GasAmount(21000), Some(to), 1, ByteString.empty),
        key,
        None
      )

    def dynamic(key: AsymmetricCipherKeyPair, nonce: BigInt, maxFeePerGas: BigInt): SignedTransaction =
      SignedTransaction.sign(
        TransactionWithDynamicFee(
          chainId,
          nonce,
          BigInt(1),
          maxFeePerGas,
          GasAmount(21000),
          Some(to),
          1,
          ByteString.empty,
          Nil
        ),
        key,
        Some(chainId)
      )

    def blob(key: AsymmetricCipherKeyPair, nonce: BigInt, blobs: Int, maxFeePerBlobGas: BigInt): SignedTransaction =
      SignedTransaction.sign(
        BlobTransaction(
          chainId,
          nonce,
          BigInt(1000000000),
          BigInt("30000000000"),
          GasAmount(100000),
          Some(to),
          0,
          ByteString.empty,
          Nil,
          maxFeePerBlobGas,
          // the hashes of BlobSidecarFixtures' shape-only commitments, so that blobForm(blobs) is their sidecar
          List.tabulate(blobs)(i => BlobSidecarFixtures.versionedHash(BlobSidecarFixtures.fakeCommitment(i)))
        ),
        key,
        Some(chainId)
      )

    /** The version-0 sidecar of a `blob(_, _, blobs, _)` transaction, as the pool holds it: what the build's sidecar
      * check reads (B-754), its proofs verifying nothing.
      */
    def blobForm(blobs: Int): ByteString = BlobSidecarFixtures.shapeOnlyV0(Transaction.Type03, blobs)._2

    /** An EIP-7002 withdrawal request: 1 wei (the fee while the queue is empty) and pubkey48 || amount8 to the queue
      * predeploy. The block's end-of-block system call turns it into a 0x01 execution request.
      */
    def withdrawalRequest(key: AsymmetricCipherKeyPair, nonce: BigInt): SignedTransaction =
      SignedTransaction.sign(
        TransactionWithDynamicFee(
          chainId,
          nonce,
          BigInt(1),
          BigInt("30000000000"),
          GasAmount(1_000_000),
          Some(BlockExecution.WithdrawalQueueAddress),
          1,
          QueuePredeploys.WithdrawalRequestCalldata,
          Nil
        ),
        key,
        Some(chainId)
      )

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
      val funded = Seq(alice, bob, carol).foldLeft(world) { (w, key) =>
        w.saveAccount(address(key), Account(balance = UInt256(BigInt("1000000000000000000"))))
      }
      val deployed = genesisContracts.foldLeft(funded) { case (w, (contract, code)) =>
        w.saveAccount(contract, Account(balance = UInt256(1), codeHash = CodeHash(crypto.kec256(code))))
          .saveCode(contract, code)
      }
      InMemoryWorldStateProxy.persistStateAndWriteCode(deployed).stateRootHash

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
      unixTimestamp = Timestamp(genesisTimestamp),
      extraData = ByteString.empty,
      mixHash = BlockHash(ByteString(new Array[Byte](32))),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = genesisExtraFields
    )

    holdState(Block(genesisHeader, BlockBody(Nil, Nil)))

    private val zero32 = ByteString(new Array[Byte](32))

    def attrsFor(head: BlockHeader): PayloadAttributes =
      val ts = head.unixTimestamp.toLong + 1
      val cancun = blockchainConfig.isCancunTimestamp(Timestamp(ts))
      PayloadAttributes(
        timestamp = ts,
        prevRandao = ByteString(Array.fill(32)(0x42.toByte)),
        suggestedFeeRecipient = Address(ByteString(new Array[Byte](20))),
        withdrawals = Option.when(blockchainConfig.isShanghaiTimestamp(Timestamp(ts)))(Nil),
        parentBeaconBlockRoot = Option.when(cancun)(ByteString(Array.fill(32)(0x07.toByte)))
      )

    /** forkchoiceUpdated(head, attrs) -> (payloadId, getPayload). */
    def buildOnWithId(head: BlockHeader): (ByteString, Block) =
      val response =
        engineApi
          .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero32, zero32), Some(attrsFor(head)))
          .unsafeRunSync()
      val payloadId = response
        .getOrElse(fail(s"forkchoiceUpdated failed: $response"))
        .payloadId
        .getOrElse(fail("forkchoiceUpdated returned no payloadId"))
      (payloadId, engineApi.getPayload(payloadId).unsafeRunSync().getOrElse(fail("getPayload failed")))

    def buildOn(head: BlockHeader): Block = buildOnWithId(head)._2

    def newPayloadStatus(block: Block): PayloadStatusV1 =
      import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
      import com.chipprbots.ethereum.rlp.encode as rlpEncode
      val payload = ExecutionPayload(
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
      engineApi.newPayload(payload).unsafeRunSync()

    def expectValid(block: Block): Unit =
      val status = newPayloadStatus(block)
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)

    lazy val controller = new EngineApiController(engineApi, None, blockchainConfig)

    /** The `testing_*` namespace over this node's [[engineApi]], building toward the genesis gas limit. */
    lazy val testingService = new com.chipprbots.ethereum.jsonrpc.TestingService(
      engineApi,
      blockchainReader,
      blockchainWriter,
      forkChoiceManager,
      blockTopic = None,
      gasLimitTarget = genesisHeader.gasLimit.value,
      importInPlace = Some(
        com.chipprbots.ethereum.jsonrpc.TestingService.importInPlace(blockchainReader, blockExec)(using
          blockchainConfig
        )
      )
    )(using blockchainConfig)

    /** testing_buildBlockV1 on `parent` from the mempool (`transactions: null`). */
    def buildFromMempool(
        parent: BlockHeader
    ): Either[com.chipprbots.ethereum.jsonrpc.JsonRpcError, BuildBlockResponse] =
      testingService
        .buildBlock(
          com.chipprbots.ethereum.jsonrpc.TestingService
            .BuildBlockRequest(parent.hash.value, attrsFor(parent), None, None)
        )
        .unsafeRunSync()

    /** forkchoiceUpdated(head, attrs) — the payloadId only; nothing is fetched. */
    def requestPayload(head: BlockHeader): ByteString =
      engineApi
        .forkchoiceUpdated(ForkChoiceState(head.hash.value, zero32, zero32), Some(attrsFor(head)))
        .unsafeRunSync()
        .getOrElse(fail("forkchoiceUpdated failed"))
        .payloadId
        .getOrElse(fail("forkchoiceUpdated returned no payloadId"))

    /** engine_getPayloadV{version} exactly as the CL sends it, through the controller. */
    def getPayloadCall(version: Int, payloadId: ByteString): com.chipprbots.ethereum.jsonrpc.JsonRpcResponse =
      import org.json4s.JsonAST.{JArray, JInt, JString}
      val idHex = "0x" + payloadId.toArray.map("%02x".format(_)).mkString
      controller
        .handleRequest(
          com.chipprbots.ethereum.jsonrpc
            .JsonRpcRequest("2.0", s"engine_getPayloadV$version", Some(JArray(List(JString(idHex)))), Some(JInt(1)))
        )
        .unsafeRunSync()

    /** (blockHash, number of transactions) of the payload an engine_getPayloadV1 answer carries. */
    def servedV1(response: com.chipprbots.ethereum.jsonrpc.JsonRpcResponse): (String, Int) =
      import org.json4s.JsonAST.{JArray, JObject, JString}
      response.result match
        case Some(JObject(fields)) =>
          val payload = fields.toMap
          val hash = payload.get("blockHash").collect { case JString(h) => h }.getOrElse(fail("no blockHash"))
          val txs = payload.get("transactions").collect { case JArray(items) => items.size }.getOrElse(fail("no txs"))
          (hash, txs)
        case other => fail(s"getPayloadV1 answered $other, error ${response.error}")

    /** What the service currently holds for `payloadId`. */
    def stored(payloadId: ByteString): Block =
      engineApi.getPayload(payloadId).unsafeRunSync().getOrElse(fail("payload not available"))

    def hexOf(block: Block): String = "0x" + block.hash.value.toArray.map("%02x".format(_)).mkString

    /** What an engine_getPayloadV2+ envelope carries: the payload's blockHash, blockValue, executionRequests (V4/V5;
      * empty when the field is absent) and the blobsBundle, verbatim.
      */
    def envelope(response: com.chipprbots.ethereum.jsonrpc.JsonRpcResponse): (String, String, List[String], String) =
      import org.json4s.JsonAST.{JArray, JObject, JString}
      response.result match
        case Some(JObject(fields)) =>
          val env = fields.toMap
          val hash = env.get("executionPayload").collect { case JObject(p) => p.toMap.get("blockHash") }.flatten match
            case Some(JString(h)) => h
            case other            => fail(s"no executionPayload.blockHash: $other")
          val value = env.get("blockValue").collect { case JString(v) => v }.getOrElse(fail("no blockValue"))
          val requests = env.get("executionRequests").collect { case JArray(rs) => rs.collect { case JString(r) => r } }
          (hash, value, requests.getOrElse(Nil), env.get("blobsBundle").toString)
        case other => fail(s"getPayload answered $other, error ${response.error}")

  /** Paris-era genesis (the test config activates Shanghai and later far in the future). */
  private class ParisSetup extends Setup(1000L, HefPostOlympia(BaseFeeCalculator.InitialBaseFee))

  /** The two Prague request-queue predeploys, as a Prague block needs them. */
  private val queuePredeploys: Seq[(Address, ByteString)] = Seq(
    BlockExecution.WithdrawalQueueAddress -> QueuePredeploys.WithdrawalQueueCode,
    BlockExecution.ConsolidationQueueAddress -> QueuePredeploys.ConsolidationQueueCode
  )

  /** Cancun genesis one second before Prague, queue predeploys deployed: block 1 is a Prague block
    * (engine_getPayloadV4).
    */
  private class PragueSetup
      extends Setup(
        PragueTs - 1,
        HefPostCancun(
          baseFee = BaseFeeCalculator.InitialBaseFee,
          withdrawalsRoot = BlockHeader.EmptyMpt,
          blobGasUsed = BigInt(0),
          excessBlobGas = BigInt(0),
          parentBeaconBlockRoot = ByteString(new Array[Byte](32))
        ),
        queuePredeploys
      )

  /** Prague genesis one second before Osaka, queue predeploys deployed: block 1 is an Osaka block
    * (engine_getPayloadV5).
    */
  private class OsakaSetup
      extends Setup(
        OsakaTs - 1,
        HefPostPrague(
          baseFee = BaseFeeCalculator.InitialBaseFee,
          withdrawalsRoot = BlockHeader.EmptyMpt,
          blobGasUsed = BigInt(0),
          excessBlobGas = BigInt(0),
          parentBeaconBlockRoot = ByteString(new Array[Byte](32)),
          requestsHash = ByteString(new Array[Byte](32))
        ),
        queuePredeploys
      )

  /** Cancun genesis whose blob gas makes block 1's blob base fee exactly 2 wei: excess 15 blobs + used 6 blobs - target
    * 3 blobs = 18 blobs of excess, and fake_exponential(1, 18 * 131072, 3338477) = 2.
    */
  private class CancunSetup
      extends Setup(
        CancunTs,
        HefPostCancun(
          baseFee = BaseFeeCalculator.InitialBaseFee,
          withdrawalsRoot = BlockHeader.EmptyMpt,
          blobGasUsed = BlobGasUtils.GAS_PER_BLOB * 6,
          excessBlobGas = BlobGasUtils.GAS_PER_BLOB * 15,
          parentBeaconBlockRoot = ByteString(new Array[Byte](32))
        )
      )

  "The engine payload builder" should {

    "leave out a transaction whose fee cap is below the child's base fee, and keep the rest" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new ParisSetup:
      val childBaseFee: BigInt = BaseFeeCalculator.calcBaseFee(genesisHeader, blockchainConfig)
      val underpriced: SignedTransaction = dynamic(alice, 0, maxFeePerGas = childBaseFee - 1)
      val transfer: SignedTransaction = legacy(bob, 0)
      poolContents.set(Seq(underpriced -> 1L, transfer -> 2L))

      val block1: Block = buildOn(genesisHeader)
      block1.body.transactionList shouldBe Seq(transfer)
      expectValid(block1)

    "leave out a transaction whose execution fails, and still hand the CL a VALID payload" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new ParisSetup:
      // Unfunded sender: nothing in selection can see it (no balance check there), execution rejects it.
      val unpayable: SignedTransaction = legacy(broke, 0)
      val transfer: SignedTransaction = legacy(bob, 0)
      poolContents.set(Seq(unpayable -> 1L, transfer -> 2L))

      val block1: Block = buildOn(genesisHeader)
      block1.body.transactionList shouldBe Seq(transfer)
      expectValid(block1)

    "leave out a blob transaction the child block's blob base fee has priced out" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new CancunSetup:
      // hive `Blob Transactions On Block 1, * (Cancun)` step 6: blob base fee 2, maxFeePerBlobGas 1.
      val pricedOut: SignedTransaction = blob(alice, 0, blobs = 6, maxFeePerBlobGas = 1)
      val transfer: SignedTransaction = legacy(bob, 0)
      poolContents.set(Seq(pricedOut -> 1L, transfer -> 2L))
      // a sidecar is held, so the blob base fee is what leaves it out
      poolBlobBytes.set(Map(pricedOut.hash.value -> blobForm(6)))

      val block1: Block = buildOn(genesisHeader)
      block1.body.transactionList shouldBe Seq(transfer)
      block1.header.blobGasUsed shouldBe Some(BigInt(0))
      expectValid(block1)

    "carry a Cancun payload's blob sidecars in its bundle, without EIP-7594 cell proofs" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new CancunSetup:
      // Cell proofs are for BlobsBundleV2 (engine_getPayloadV5, Osaka onwards) only. Computing them here, one c-kzg call
      // per blob, made each 6-blob Cancun build take ~4.3 s (hive `In-Order Consecutive Payload Execution (Cancun)`).
      val payable: SignedTransaction = blob(alice, 0, blobs = 6, maxFeePerBlobGas = 2)
      poolContents.set(Seq(payable -> 1L))
      poolBlobBytes.set(Map(payable.hash.value -> blobForm(6)))

      val (payloadId, block1) = buildOnWithId(genesisHeader)
      block1.body.transactionList shouldBe Seq(payable)
      val bundle: BlobsBundleData = engineApi.getPayloadBlobsBundle(payloadId)
      bundle.blobs.size shouldBe 6
      bundle.commitments.size shouldBe 6
      bundle.proofs.size shouldBe 6
      bundle.cellProofsPerBlob shouldBe empty

    "include the same blob transaction once it can pay the blob base fee" taggedAs (UnitTest, ConsensusTest) in
      (new CancunSetup:
        val payable: SignedTransaction = blob(alice, 0, blobs = 6, maxFeePerBlobGas = 2)
        poolContents.set(Seq(payable -> 1L))
        poolBlobBytes.set(Map(payable.hash.value -> blobForm(6)))

        val block1: Block = buildOn(genesisHeader)
        block1.body.transactionList shouldBe Seq(payable)
        block1.header.blobGasUsed shouldBe Some(BlobGasUtils.GAS_PER_BLOB * 6)
        expectValid(block1)
      )

    // B-230: a build writes no contract code. The proposer's own block becomes the chain through engine_newPayload,
    // which executes it again and writes its code before its state; the next build, on that block, runs the contract.
    "leave a contract its own block deploys in the code store once newPayload accepts the block, for the next build" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new ParisSetup:
      // runtime: PUSH1 1 PUSH1 0 SSTORE STOP; init code returns those 6 bytes
      val runtime: ByteString = ByteString(org.bouncycastle.util.encoders.Hex.decode("600160005500"))
      val initCode: ByteString = ByteString(org.bouncycastle.util.encoders.Hex.decode("656001600055006000526006601af3"))
      val codeHash: ByteString = crypto.kec256(runtime)
      val codeStore: com.chipprbots.ethereum.db.storage.EvmCodeStorage = storagesInstance.storages.evmCodeStorage
      val aliceAddress: Address = Address(crypto.kec256(crypto.pubKeyFromKeyPair(alice)))
      val contract: Address = com.chipprbots.ethereum.jsonrpc.CallErrors.createAddress(aliceAddress, 0)
      def tx(nonce: BigInt, to: Option[Address], data: ByteString): SignedTransaction =
        SignedTransaction.sign(
          LegacyTransaction(nonce, GasPrice(BigInt("30000000000")), GasAmount(200_000), to, 0, data),
          alice,
          None
        )

      poolContents.set(Seq(tx(0, None, initCode) -> 1L))
      val block1: Block = buildOn(genesisHeader)
      block1.body.transactionList should have size 1
      // the build deployed it and wrote it nowhere
      codeStore.get(codeHash) shouldBe None
      expectValid(block1)
      // newPayload executed the block and wrote its code
      codeStore.get(codeHash) shouldBe Some(runtime)

      // the next build, on block 1 (forkchoiceUpdated makes it the head), calls the contract: its code is read
      val call: SignedTransaction = tx(1, Some(contract), ByteString.empty)
      poolContents.set(Seq(call -> 2L))
      val block2: Block = buildOn(block1.header)
      block2.body.transactionList shouldBe Seq(call)
      expectValid(block2)
    )
  }

  /** execution-apis paris.md, engine_getPayloadV1: "MUST return the most recent version of the payload that is
    * available in the corresponding build process at the time of receiving the call", and "Payload building" point 3:
    * the default strategy keeps the transaction set up to date with the local mempool until getPayload.
    *
    * The build ran once, inside forkchoiceUpdated, so a transaction that reached the pool between forkchoiceUpdated and
    * getPayload was left out: hive `Blob Transaction Ordering, Multiple Clients (Cancun)` failed with "expected 6 blob,
    * got 5" when client B's gossiped 1-blob transaction arrived after client A's forkchoiceUpdated.
    *
    * These drive getPayload through the controller, as the CL does. The pool is the stub's; nothing sleeps.
    */
  "engine_getPayload" should {

    "include a transaction that reached the pool after forkchoiceUpdated" taggedAs (UnitTest, ConsensusTest) in
      (new ParisSetup:
        val payloadId: ByteString = requestPayload(genesisHeader)
        stored(payloadId).body.transactionList shouldBe empty

        val transfer: SignedTransaction = legacy(bob, 0)
        poolContents.set(Seq(transfer -> 1L))
        val (servedHash, servedTxs) = servedV1(getPayloadCall(1, payloadId))

        servedTxs shouldBe 1
        val served: Block = stored(payloadId)
        servedHash shouldBe hexOf(served)
        served.body.transactionList shouldBe Seq(transfer)
        expectValid(served)
      )

    "answer exactly the payload it built when the pool has not changed" taggedAs (UnitTest, ConsensusTest) in
      (new ParisSetup:
        poolContents.set(Seq(legacy(bob, 0) -> 1L))
        val payloadId: ByteString = requestPayload(genesisHeader)
        val built: Block = stored(payloadId)

        servedV1(getPayloadCall(1, payloadId)) shouldBe ((hexOf(built), 1))
      )

    "keep answering the payload it served, even after the pool changes" taggedAs (UnitTest, ConsensusTest) in
      (new ParisSetup:
        // "Client software MAY stop the corresponding build process after serving this call"; go-ethereum does
        // (Payload.Resolve), and hive's withdrawals tests ask V1 then V2 for one id and expect the same payload.
        val payloadId: ByteString = requestPayload(genesisHeader)
        val first: (String, Int) = servedV1(getPayloadCall(1, payloadId))

        poolContents.set(Seq(legacy(bob, 0) -> 1L))
        servedV1(getPayloadCall(1, payloadId)) shouldBe first
        first._2 shouldBe 0
      )

    "not restart a build for attributes it is already building" taggedAs (UnitTest, ConsensusTest) in new ParisSetup:
      // "Payload building" point 6: "If a build process with given payloadAttributes already exists, client software
      // SHOULD NOT restart it" (go-ethereum: `localBlocks.has(id)`). Restarting replaced a payload already served.
      val payloadId: ByteString = requestPayload(genesisHeader)
      val served: (String, Int) = servedV1(getPayloadCall(1, payloadId))

      poolContents.set(Seq(legacy(bob, 0) -> 1L))
      requestPayload(genesisHeader) shouldBe payloadId
      servedV1(getPayloadCall(1, payloadId)) shouldBe served

    "bring the payload up to date on the call that returns it, not on one refused for its version" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new ParisSetup:
      val payloadId: ByteString = requestPayload(genesisHeader)
      val transfer: SignedTransaction = legacy(bob, 0)
      poolContents.set(Seq(transfer -> 1L))

      getPayloadCall(3, payloadId).error.map(_.code) shouldBe Some(-38005) // a Paris payload asked for as V3
      servedV1(getPayloadCall(1, payloadId))._2 shouldBe 1
      stored(payloadId).body.transactionList shouldBe Seq(transfer)
  }

  /** B-902: a forkchoiceUpdated build that fails keeps the empty block under the id, as go-ethereum's `buildPayload`
    * starts from (miner/payload_building.go), and hands out no id when the empty block fails too. Before, the id was
    * handed out with nothing stored for it, and engine_getPayload answered "unknown payload": a missed slot.
    *
    * The full build is made to fail by a fault no transaction explains: the blobs bundle of a pooled Osaka blob
    * transaction faults as c-kzg does when it cannot run at all (no trusted setup), which names no culprit
    * ([[BlobsBundleFault.culprit]]). (A fault a transaction's own sidecar explains leaves that transaction out instead,
    * B-903, below.) Both builds are made to fail by a service whose builder always throws.
    */
  "forkchoiceUpdated, when its build fails" should {

    /** An Osaka setup whose every blob-carrying transaction's bundle share faults for no transaction's sake. */
    class CKzgDownSetup extends OsakaSetup:
      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          override def blobsBundlePart(
              stx: SignedTransaction,
              blobTxRawBytes: Map[ByteString, ByteString],
              withCellProofs: Boolean,
              sidecarless: Boolean
          ): BlobsBundleData =
            if Transaction.blobVersionedHashes(stx.tx).isEmpty then
              super.blobsBundlePart(stx, blobTxRawBytes, withCellProofs, sidecarless)
            else
              throw BlobsBundleFault(
                s"blob tx ${stx.hash.toHex}: EIP-7594 cell-proof computation failed: injected",
                new RuntimeException("Trusted Setup is not loaded.")
              )

      val pooledBlobTx: SignedTransaction = blob(alice, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      poolContents.set(Seq(pooledBlobTx -> 1L))
      poolBlobBytes.set(Map(pooledBlobTx.hash.value -> blobForm(1)))

    "keep the empty block under the id, which engine_getPayload serves and a node validates" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new CKzgDownSetup:
      val payloadId: ByteString = requestPayload(genesisHeader)

      val (servedHash, _, requests, bundle) = envelope(getPayloadCall(5, payloadId))
      val served: Block = stored(payloadId)
      servedHash shouldBe hexOf(served)
      served.body.transactionList shouldBe empty
      requests shouldBe Nil
      bundle should include("(blobs,JArray(List()))")
      // what a build from an empty pool gives: the attributes' withdrawals and beacon root, an Osaka header
      val attrs: PayloadAttributes = attrsFor(genesisHeader)
      served.body.withdrawals shouldBe Some(Nil)
      served.header.parentBeaconBlockRoot.map(_.value) shouldBe attrs.parentBeaconBlockRoot
      served.header.blobGasUsed shouldBe Some(BigInt(0))
      served.header.requestsHash shouldBe defined
      expectValid(served)
      // no transaction is blamed for it: the pool is told nothing
      poolTold.isEmpty shouldBe true

    "serve the full block once a rebuild at engine_getPayload succeeds" taggedAs (
      UnitTest,
      ConsensusTest
    ) in
      (new CKzgDownSetup:
        val payloadId: ByteString = requestPayload(genesisHeader)
        stored(payloadId).body.transactionList shouldBe empty

        // the transaction that made the build fail leaves the pool, another arrives
        val transfer: SignedTransaction = dynamic(bob, 0, maxFeePerGas = BigInt("30000000000"))
        poolContents.set(Seq(transfer -> 1L))
        poolBlobBytes.set(Map.empty)

        val (servedHash, _, _, _) = envelope(getPayloadCall(5, payloadId))
        val served: Block = stored(payloadId)
        servedHash shouldBe hexOf(served)
        served.body.transactionList shouldBe Seq(transfer)
        expectValid(served)
      )

    "answer invalid payload attributes with no id when the empty block fails too" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new OsakaSetup:
      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          // every build, the full one and the empty block alike
          override def buildBlockOnParent(
              parent: Block,
              attrs: PayloadAttributes,
              transactions: Seq[SignedTransaction],
              extraData: ByteString,
              gasLimit: GasAmount,
              strict: Boolean
          ): Either[String, BuiltBlock] = throw new IllegalStateException(s"injected (${transactions.size} txs)")

      val zero: ByteString = ByteString(new Array[Byte](32))
      val attrs: PayloadAttributes = attrsFor(genesisHeader)
      val response: Either[String, ForkchoiceUpdatedResponse] = engineApi
        .forkchoiceUpdated(ForkChoiceState(genesisHeader.hash.value, zero, zero), Some(attrs))
        .unsafeRunSync()
      response match
        case Left(reason) =>
          reason should startWith("ATTR:")
          reason should include("injected (0 txs)")
        case Right(answer) => fail(s"answered $answer, with an id getPayload could not serve")
      // nothing either build may have left is kept under the id the attributes name
      engineApi
        .getPayload(EngineApiService.payloadId(genesisHeader.hash.value, attrs))
        .unsafeRunSync() shouldBe a[Left[?, ?]]
    )

    // B-902 review: nothing else serialises forkchoiceUpdated, and two calls for one id each built. The later store
    // replaced a payload engine_getPayload may have served, and a call whose builds both failed removed what the other
    // had stored under the id it had answered with.
    "run one build for two calls that name the same id at once, and answer both with it" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new OsakaSetup:
      val builds = new java.util.concurrent.atomic.AtomicInteger(0)
      val aSecondBuild = new java.util.concurrent.CountDownLatch(1)
      val second = new java.util.concurrent.atomic.AtomicReference[
        scala.concurrent.Future[Either[String, ForkchoiceUpdatedResponse]]
      ]()
      val zero: ByteString = ByteString(new Array[Byte](32))
      val attrs: PayloadAttributes = attrsFor(genesisHeader)
      def call: cats.effect.IO[Either[String, ForkchoiceUpdatedResponse]] =
        engineApi.forkchoiceUpdated(ForkChoiceState(genesisHeader.hash.value, zero, zero), Some(attrs))

      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          override def buildBlockOnParent(
              parent: Block,
              attrs: PayloadAttributes,
              transactions: Seq[SignedTransaction],
              extraData: ByteString,
              gasLimit: GasAmount,
              strict: Boolean
          ): Either[String, BuiltBlock] =
            if builds.incrementAndGet() == 1 then
              // the second call arrives while the first is building, and is given the time to start a build of its
              // own: it must not, so the wait runs out
              second.set(call.unsafeToFuture())
              aSecondBuild.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            else aSecondBuild.countDown()
            super.buildBlockOnParent(parent, attrs, transactions, extraData, gasLimit, strict)

      val first: Either[String, ForkchoiceUpdatedResponse] = call.unsafeRunSync()
      val other: Either[String, ForkchoiceUpdatedResponse] =
        scala.concurrent.Await.result(second.get(), scala.concurrent.duration.Duration(30, "s"))
      builds.get() shouldBe 1
      val id: ByteString = EngineApiService.payloadId(genesisHeader.hash.value, attrs)
      first.map(_.payloadId) shouldBe Right(Some(id))
      other.map(_.payloadId) shouldBe Right(Some(id))
      engineApi.getPayload(id).unsafeRunSync() shouldBe a[Right[?, ?]]
    )

    "store what it built, and nothing else, when the build succeeds" taggedAs (UnitTest, ConsensusTest) in
      (new OsakaSetup:
        val transfer: SignedTransaction = dynamic(bob, 0, maxFeePerGas = BigInt("30000000000"))
        poolContents.set(Seq(transfer -> 1L))
        val payloadId: ByteString = requestPayload(genesisHeader)

        val built: Block = stored(payloadId)
        built.body.transactionList shouldBe Seq(transfer)
        envelope(getPayloadCall(5, payloadId))._1 shouldBe hexOf(built)
      )
  }

  /** B-903: a pooled blob transaction whose share of the blobs bundle cannot be built for its own sidecar's sake. It
    * failed the whole build once the block was built, so forkchoiceUpdated kept the empty block and every rebuild at
    * engine_getPayload failed the same way: the node proposed empty blocks until the transaction left the pool.
    * go-ethereum's miner leaves such a sender out (miner/worker.go `commitTransactions`). Now it is left out, with its
    * sender's later transactions, before the block is built, and the pool is told to drop it.
    *
    * The sidecar passes the selection's shape check (B-754), and its blob is no field element, so c-kzg refuses it as
    * an argument (C_KZG_BADARGS) and no cell proof can be computed: what a pool bug would hand the build.
    */
  "a payload build, with a pooled blob transaction whose bundle cannot be built (B-903)" should {

    /** Alice's blob transaction (nonce 0) with an unprovable sidecar, her transfer after it (nonce 1), and Bob's valid
      * blob transaction and transfer. The handed lists each build is given are recorded.
      */
    class UnbundleableSetup extends OsakaSetup:
      crypto.KzgTestSetup.ensureLoaded() // the cell proofs are computed by c-kzg

      val handed: java.util.concurrent.ConcurrentLinkedQueue[Seq[SignedTransaction]] =
        new java.util.concurrent.ConcurrentLinkedQueue()

      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          override def buildBlockOnParent(
              parent: Block,
              attrs: PayloadAttributes,
              transactions: Seq[SignedTransaction],
              extraData: ByteString,
              gasLimit: GasAmount,
              strict: Boolean
          ): Either[String, BuiltBlock] =
            handed.add(transactions)
            super.buildBlockOnParent(parent, attrs, transactions, extraData, gasLimit, strict)

      val unprovable: SignedTransaction = blob(alice, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val aliceLater: SignedTransaction = dynamic(alice, 1, maxFeePerGas = BigInt("30000000000"))
      val bobBlob: SignedTransaction = blob(bob, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val bobTransfer: SignedTransaction = dynamic(bob, 1, maxFeePerGas = BigInt("30000000000"))

      def poolAll(): Unit =
        poolContents.set(Seq(unprovable -> 1L, aliceLater -> 2L, bobBlob -> 3L, bobTransfer -> 4L))
        poolBlobBytes.set(
          Map(
            unprovable.hash.value -> BlobSidecarFixtures.v0Form(
              Transaction.Type03,
              Seq(BlobSidecarFixtures.invalidBlob),
              Seq(BlobSidecarFixtures.fakeCommitment(0)),
              Seq(BlobSidecarFixtures.fakeProof(0))
            ),
            bobBlob.hash.value -> blobForm(1)
          )
        )

      /** The pool was told to drop the unprovable transaction, and only it. */
      def poolToldToDropIt(): Unit =
        nextTold() shouldBe PendingTransactionsManager.RemoveTransactions(Seq(unprovable))

      /** The served payload holds Bob's two transactions, its bundle Bob's one blob, and a node validates it. */
      def servesBobs(payloadId: ByteString): Unit =
        val (servedHash, _, _, _) = envelope(getPayloadCall(5, payloadId))
        val served: Block = stored(payloadId)
        servedHash shouldBe hexOf(served)
        served.body.transactionList shouldBe Seq(bobBlob, bobTransfer)
        served.header.blobGasUsed shouldBe Some(BlobGasUtils.GAS_PER_BLOB)
        val bundle: BlobsBundleData = engineApi.getPayloadBlobsBundle(payloadId)
        bundle.blobs shouldBe Seq(ByteString(BlobSidecarFixtures.blob(0)))
        bundle.cellProofsPerBlob.map(_.size) shouldBe Seq(
          com.chipprbots.ethereum.crypto.KzgCellProofs.CELLS_PER_EXT_BLOB
        )
        expectValid(served)

    "leave it out of forkchoiceUpdated's build, with its sender's later transaction, keep the rest, and tell the pool" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in new UnbundleableSetup:
      poolAll()
      val payloadId: ByteString = requestPayload(genesisHeader)

      // one build, handed neither Alice's blob transaction nor the transfer that cannot follow its nonce
      handed.toArray.toSeq shouldBe Seq(Seq(bobBlob, bobTransfer))
      poolToldToDropIt()
      servesBobs(payloadId)

    // B-903 review N3: what the build blamed leaves the pool, and that is no change in the pool to rebuild for
    "not rebuild at engine_getPayload for the transaction it told the pool to drop" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in new UnbundleableSetup:
      poolAll()
      val payloadId: ByteString = requestPayload(genesisHeader)
      poolToldToDropIt()
      servesBobs(payloadId)
      handed.size shouldBe 1

    "leave it out of the rebuild at engine_getPayload, keep the rest, and tell the pool" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in new UnbundleableSetup:
      val payloadId: ByteString = requestPayload(genesisHeader)
      stored(payloadId).body.transactionList shouldBe empty

      // they reach the pool after forkchoiceUpdated, and engine_getPayload rebuilds with them
      poolAll()
      servesBobs(payloadId)
      poolToldToDropIt()

    "take a transaction made whole after forkchoiceUpdated into the rebuild at engine_getPayload" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in new UnbundleableSetup:
      poolContents.set(Seq(bobBlob -> 3L, bobTransfer -> 4L))
      poolSampled.set(Set(bobBlob.hash.value))
      val payloadId: ByteString = requestPayload(genesisHeader)
      stored(payloadId).body.transactionList shouldBe empty

      poolBlobBytes.set(Map(bobBlob.hash.value -> blobForm(1)))
      poolSampled.set(Set.empty)
      servesBobs(payloadId)

    // B-915: testing_buildBlockV1 from the mempool shares the Engine API build's leave-out; it answered -32603 before
    "leave it out of testing_buildBlockV1's build from the mempool, keep the rest, and tell the pool" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in new UnbundleableSetup:
      poolAll()
      val response: BuildBlockResponse = buildFromMempool(genesisHeader)
        .fold(e => fail(s"testing_buildBlockV1 answered ${e.code}: ${e.message}"), identity)

      // one strict build, handed neither Alice's blob transaction nor the transfer that cannot follow its nonce
      handed.toArray.toSeq shouldBe Seq(Seq(bobBlob, bobTransfer))
      response.block.body.transactionList shouldBe Seq(bobBlob, bobTransfer)
      response.blobsBundle.blobs shouldBe Seq(ByteString(BlobSidecarFixtures.blob(0)))
      response.blobsBundle.commitments shouldBe Seq(ByteString(BlobSidecarFixtures.fakeCommitment(0)))
      response.blobsBundle.cellProofsPerBlob.map(_.size) shouldBe Seq(
        com.chipprbots.ethereum.crypto.KzgCellProofs.CELLS_PER_EXT_BLOB
      )
      poolToldToDropIt()

    // B-915: testing_commitBlockV1 shares the mempool arm (TestingService.buildOn)
    "leave it out of testing_commitBlockV1's build from the mempool, and commit the rest" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in new UnbundleableSetup:
      // testing_commitBlockV1 builds on the head: the genesis, by hash
      poolAll()
      val committed: ByteString = testingService
        .commitBlock(
          com.chipprbots.ethereum.jsonrpc.TestingService.CommitBlockRequest(attrsFor(genesisHeader), None, None)
        )
        .unsafeRunSync()
        .fold(e => fail(s"testing_commitBlockV1 answered ${e.code}: ${e.message}"), _.blockHash)

      handed.toArray.toSeq shouldBe Seq(Seq(bobBlob, bobTransfer))
      poolToldToDropIt()
      blockchainReader.getBestBlock.map(_.header.hash.value) shouldBe Some(committed)
      blockchainReader.getBlockByHash(BlockHash(committed)).map(_.body.transactionList) shouldBe
        Some(Seq(bobBlob, bobTransfer))
  }

  /** B-903 review: the bundle is the BLOCK's, and blame is bounded. */
  "a payload build's blobs bundle (B-903 review)" should {

    // N5(a): a blob transaction selected and given its share, which the lenient build then leaves out (its sender cannot
    // pay), must be in neither the block nor the bundle
    "hold the shares of the block's blob transactions only, when execution leaves one out" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new OsakaSetup:
      val unfunded: SignedTransaction = blob(broke, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val funded: SignedTransaction = blob(bob, 0, blobs = 2, maxFeePerBlobGas = 1_000_000)
      val fundedToo: SignedTransaction = blob(alice, 0, blobs = 3, maxFeePerBlobGas = 1_000_000)
      poolContents.set(Seq(unfunded -> 1L, funded -> 2L, fundedToo -> 3L))
      poolBlobBytes.set(
        Map(
          unfunded.hash.value -> BlobSidecarFixtures.shapeOnlyV1(Transaction.Type03, 1)._2,
          funded.hash.value -> BlobSidecarFixtures.shapeOnlyV1(Transaction.Type03, 2)._2,
          fundedToo.hash.value -> BlobSidecarFixtures.shapeOnlyV1(Transaction.Type03, 3)._2
        )
      )
      val payloadId: ByteString = requestPayload(genesisHeader)

      val served: Block = stored(payloadId)
      served.body.transactionList.toSet shouldBe Set(funded, fundedToo)
      val bundle: BlobsBundleData = engineApi.getPayloadBlobsBundle(payloadId)
      // in block order: each commitment hashes to the versioned hash it stands at in the block (2 and 3 blobs)
      bundle.commitments.map(c => BlobSidecarFixtures.versionedHash(c.toArray)) shouldBe
        served.body.transactionList.flatMap(stx => Transaction.blobVersionedHashes(stx.tx))
      bundle.cellProofsPerBlob.map(_.size) shouldBe Seq.fill(5)(128)
      expectValid(served)

    /** Past the selection's decode (B-754), which refuses an undecodable sidecar first from the pool. */
    class DecodeSetup extends OsakaSetup:
      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          override def unbundleable(
              stx: SignedTransaction,
              forms: Map[ByteString, ByteString],
              timestamp: Timestamp
          ): Option[String] = None
          override def buildBlockOnParent(
              parent: Block,
              attrs: PayloadAttributes,
              transactions: Seq[SignedTransaction],
              extraData: ByteString,
              gasLimit: GasAmount,
              strict: Boolean
          ): Either[String, BuiltBlock] =
            builds.incrementAndGet()
            super.buildBlockOnParent(parent, attrs, transactions, extraData, gasLimit, strict)
      val builds = new java.util.concurrent.atomic.AtomicInteger(0)
      val undecodable: ByteString = ByteString(Transaction.Type03, 0xc0.toByte)

    // N1: the pool's admission decoded each one, so every one failing to decode is the decoder's fault; N-B: the
    // payload is built from the rest, and engine_getPayload does not rebuild for the blob transactions still pooled
    "blame no transaction when every blob transaction it tries fails to decode, and build the rest" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new DecodeSetup:
      val a: SignedTransaction = blob(alice, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val aLater: SignedTransaction = dynamic(alice, 1, maxFeePerGas = BigInt("30000000000"))
      val b: SignedTransaction = blob(bob, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val transfer: SignedTransaction = dynamic(carol, 0, maxFeePerGas = BigInt("30000000000"))
      poolContents.set(Seq(a -> 1L, aLater -> 2L, b -> 3L, transfer -> 4L))
      poolBlobBytes.set(Map(a.hash.value -> undecodable, b.hash.value -> undecodable))
      val payloadId: ByteString = requestPayload(genesisHeader)

      stored(payloadId).body.transactionList shouldBe Seq(transfer)
      engineApi.getPayloadBlobsBundle(payloadId).blobs shouldBe empty
      builds.get shouldBe 1
      // asked of the pool after anything the build told it; the same pool: no rebuild
      envelope(getPayloadCall(5, payloadId))._1 shouldBe hexOf(stored(payloadId))
      builds.get shouldBe 1
      poolTold.isEmpty shouldBe true
      poolContents.get().map(_._1) shouldBe Seq(a, aLater, b, transfer)
      expectValid(stored(payloadId))

    "still blame the one blob transaction it tries when its sidecar alone fails to decode" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new DecodeSetup:
      val a: SignedTransaction = blob(alice, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val transfer: SignedTransaction = dynamic(bob, 0, maxFeePerGas = BigInt("30000000000"))
      poolContents.set(Seq(a -> 1L, transfer -> 2L))
      poolBlobBytes.set(Map(a.hash.value -> undecodable))
      val payloadId: ByteString = requestPayload(genesisHeader)

      nextTold() shouldBe PendingTransactionsManager.RemoveTransactions(Seq(a))
      stored(payloadId).body.transactionList shouldBe Seq(transfer)
  }

  /** B-910: an Osaka payload's bundle serves a version-1 sidecar's own cell proofs, verified by the pool's admission,
    * instead of computing them (~340 ms a blob). Pinned with a service on which every c-kzg proof computation fails as
    * it does without its trusted setup: a version-1 sidecar still builds the full payload.
    */
  "an Osaka payload build with a version-1 sidecar (B-910)" should {

    class NoKzgSetup extends OsakaSetup:
      val computed = new java.util.concurrent.atomic.AtomicInteger(0)
      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          override def computeCellProofs(blob: ByteString): Seq[ByteString] =
            computed.incrementAndGet()
            throw new RuntimeException("Trusted Setup is not loaded.")
          override def computeBlobProof(blob: ByteString, commitment: ByteString): ByteString =
            computed.incrementAndGet()
            throw new RuntimeException("Trusted Setup is not loaded.")

      val v1Blob: SignedTransaction = blob(alice, 0, blobs = 2, maxFeePerBlobGas = 1_000_000)
      val v1Form: ByteString = BlobSidecarFixtures.shapeOnlyV1(Transaction.Type03, 2)._2

    // B-915 review N1: a fault no tx explains is thrown by the mempool selection, before the build; it keeps the answer
    // it had when the bundle was built after the block, not the controller's generic internal error
    "answer testing_buildBlockV1 from the mempool with the bundle's -32603 when c-kzg cannot compute a version-0 sidecar's proofs" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new NoKzgSetup:
      val v0Blob: SignedTransaction = blob(alice, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      poolContents.set(Seq(v0Blob -> 1L))
      poolBlobBytes.set(Map(v0Blob.hash.value -> blobForm(1)))

      val error: JsonRpcError = buildFromMempool(genesisHeader).swap.getOrElse(fail("built a block"))
      error.code shouldBe -32603
      error.message should startWith("the blobs bundle could not be built: ")
      error.message should include("Trusted Setup is not loaded.")
      computed.get shouldBe 1
      // no tx is blamed
      poolTold.isEmpty shouldBe true

    "serve its cell proofs as held, computing none, and build the full payload" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new NoKzgSetup:
      val transfer: SignedTransaction = dynamic(bob, 0, maxFeePerGas = BigInt("30000000000"))
      poolContents.set(Seq(v1Blob -> 1L, transfer -> 2L))
      poolBlobBytes.set(Map(v1Blob.hash.value -> v1Form))
      val payloadId: ByteString = requestPayload(genesisHeader)

      val served: Block = stored(payloadId)
      served.body.transactionList.toSet shouldBe Set(v1Blob, transfer)
      val held: BlobSidecar =
        com.chipprbots.ethereum.transactions.BlobSidecar.fromNetworkForm(v1Form.toArray).toOption.get
      engineApi.getPayloadBlobsBundle(payloadId).cellProofsPerBlob.flatten shouldBe held.proofs
      computed.get shouldBe 0
      poolTold.isEmpty shouldBe true
      expectValid(served)

    "leave out one whose cell-proof count is wrong, keep the rest, and tell the pool" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new OsakaSetup:
      // past the selection's shape check (B-754), which refuses that count first from the pool: the build's own check
      override lazy val engineApi: EngineApiService =
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExec,
          forkChoiceManager,
          Some(pendingTxManager),
          stateHeldInPlace = stateHeldAt
        )(using
          blockchainConfig,
          typedScheduler
        ):
          override def unbundleable(
              stx: SignedTransaction,
              forms: Map[ByteString, ByteString],
              timestamp: Timestamp
          ): Option[String] = None

      val short: SignedTransaction = blob(alice, 0, blobs = 1, maxFeePerBlobGas = 1_000_000)
      val transfer: SignedTransaction = dynamic(bob, 0, maxFeePerGas = BigInt("30000000000"))
      poolContents.set(Seq(short -> 1L, transfer -> 2L))
      poolBlobBytes.set(
        Map(
          short.hash.value -> BlobSidecarFixtures.v1Form(
            Transaction.Type03,
            Seq(BlobSidecarFixtures.blob(0)),
            Seq(BlobSidecarFixtures.fakeCommitment(0)),
            Seq.fill(127)(BlobSidecarFixtures.fakeProof(0))
          )
        )
      )
      val payloadId: ByteString = requestPayload(genesisHeader)

      stored(payloadId).body.transactionList shouldBe Seq(transfer)
      nextTold() shouldBe PendingTransactionsManager.RemoveTransactions(Seq(short))
      expectValid(stored(payloadId))
    )
  }

  /** The EIP-7685 execution requests are part of the served payload: the header's requestsHash commits to them, so a CL
    * that fetches the payload again and proposes it with a different list proposes a block no client validates.
    * getPayloadExecutionRequests REMOVED the entry on the first read, so every later engine_getPayloadV4/V5 for the id
    * answered `executionRequests: []`.
    *
    * V4 and V5 cannot both be answered for one payload — V4 is refused for an Osaka payload and V5 for a Prague one
    * (-38005) — so each is repeated on the fork it serves, and a refused call is checked not to take anything.
    */
  "engine_getPayload's executionRequests" should {

    "be the same on every engine_getPayloadV4 for one payload" taggedAs (UnitTest, ConsensusTest) in new PragueSetup:
      poolContents.set(Seq(withdrawalRequest(alice, 0) -> 1L))
      val payloadId: ByteString = requestPayload(genesisHeader)

      val first: (String, String, List[String], String) = envelope(getPayloadCall(4, payloadId))
      withClue("the payload must carry a request, or the comparison is vacuous: ") {
        first._3.map(_.take(4)) shouldBe List("0x01")
      }
      envelope(getPayloadCall(4, payloadId)) shouldBe first
      envelope(getPayloadCall(4, payloadId)) shouldBe first

    "be the same on every engine_getPayloadV5 for one payload" taggedAs (UnitTest, ConsensusTest) in new OsakaSetup:
      poolContents.set(Seq(withdrawalRequest(alice, 0) -> 1L))
      val payloadId: ByteString = requestPayload(genesisHeader)

      val first: (String, String, List[String], String) = envelope(getPayloadCall(5, payloadId))
      withClue("the payload must carry a request, or the comparison is vacuous: ") {
        first._3.map(_.take(4)) shouldBe List("0x01")
      }
      envelope(getPayloadCall(5, payloadId)) shouldBe first

    "not be taken by a call refused for its version" taggedAs (UnitTest, ConsensusTest) in new PragueSetup:
      poolContents.set(Seq(withdrawalRequest(alice, 0) -> 1L))
      val payloadId: ByteString = requestPayload(genesisHeader)

      getPayloadCall(5, payloadId).error.map(_.code) shouldBe Some(-38005) // a Prague payload asked for as V5
      envelope(getPayloadCall(4, payloadId))._3.map(_.take(4)) shouldBe List("0x01")

    "not be taken, or the payload frozen, by a getPayloadV3 refused for a Prague payload" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new PragueSetup:
      // getPayloadV3 serves Cancun payloads only (cancun.md; go-ethereum checkFork(Cancun)). It used to serve a Prague
      // payload — resolving and freezing it, in the V3 envelope, which has no executionRequests at all.
      poolContents.set(Seq(withdrawalRequest(alice, 0) -> 1L))
      val payloadId: ByteString = requestPayload(genesisHeader)

      getPayloadCall(3, payloadId).error.map(_.code) shouldBe Some(-38005)
      envelope(getPayloadCall(4, payloadId))._3.map(_.take(4)) shouldBe List("0x01")
  }
