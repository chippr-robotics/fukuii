package com.chipprbots.ethereum.consensus.engine

import java.security.MessageDigest

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator.intByteArraySerializable
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.ledger.QueuePredeploys
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.mpt.ByteArraySerializable
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
import com.chipprbots.ethereum.rlp.encode as rlpEncode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-7702 on the Engine API path: a set-code transaction with an empty authorization list makes its block invalid
  * (go-ethereum `preCheck` -> `CheckSetCodeTx` -> ErrEmptyAuthList). newPayload executes the block, the transaction
  * fails validation, and the answer is INVALID with the parent as the latest valid block, as for any execution failure
  * (go-ethereum `api.invalid(err, parent.Header())`). Nothing of the block is kept. The payload build never includes
  * such a transaction. A control with one authorization keeps the empty list the only variable.
  *
  * The harness (a Prague genesis on EEST's `PragueToOsakaAtTime15k` schedule) is the one [[EngineApiBlockRlpSizeSpec]]
  * uses.
  */
// scalastyle:off magic.number
class EngineApiSetCodeEmptyAuthorizationListSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val ChainId = BigInt(1)
  private val PragueTs = 12L

  private val senderKeyPair =
    crypto.keyPairFromPrvKey(BigInt("45a915e4d060149eb4365960e6a7a45f334393093061116b197e3240065ff2d8", 16))
  private val sender = Address(senderKeyPair)
  private val Recipient = Address(0xbeef)
  private val zero32 = ByteString(new Array[Byte](32))

  /** EIP-7685 requestsHash of a block with no requests: sha256 of nothing. */
  private val NoRequestsHash = ByteString(MessageDigest.getInstance("SHA-256").digest())

  /** A signed set-code transaction from the funded sender. An authorization whose signature does not recover is skipped
    * at execution and leaves the transaction valid, so one is enough for the control.
    */
  private def setCodeTx(auths: List[SetCodeAuthorization]): SignedTransaction =
    SignedTransaction.sign(
      SetCodeTransaction(
        ChainId,
        nonce = 0,
        maxPriorityFeePerGas = 1_000_000_000,
        maxFeePerGas = 2_000_000_000,
        gasLimit = GasAmount(100_000),
        receivingAddress = Some(Recipient),
        value = 0,
        payload = ByteString.empty,
        accessList = Nil,
        authorizationList = auths
      ),
      senderKeyPair,
      Some(ChainId)
    )

  private val emptyList = setCodeTx(Nil)
  private val oneAuthorization = setCodeTx(List(SetCodeAuthorization(ChainId, Address(0xde1e), 0, 0, 1, 1)))

  private def mptRoot[T](items: Seq[T], ser: ByteArraySerializable[T]): ByteString =
    val storage = new SerializingMptStorage(new ArchiveNodeStorage(new NodeStorage(EphemDataSource())))
    val trie = items.zipWithIndex.foldLeft(MerklePatriciaTrie[Int, T](storage)(using intByteArraySerializable, ser)) {
      case (t, (item, index)) => t.put(index, item)
    }
    ByteString(trie.getRootHash)

  private class Env extends EphemBlockchainTestSetup:
    override lazy val validators: Validators = ValidatorsExecutor(Protocol.EngineApi)
    override lazy val vm: VMImpl = new VMImpl

  /** A real EngineApiService over a genesis that funds the sender and carries the Prague request-queue predeploys (a
    * Prague block without them is invalid).
    */
  private class Chain:
    private val env = new Env
    import env.{
      blockQueue,
      blockchain,
      blockchainReader,
      blockchainWriter,
      stateHeldAt,
      mining,
      scratchTheHeldState,
      sealer
    }
    import env.storagesInstance

    given config: BlockchainConfig = EestBlockchainReplay
      .configFor(env.blockchainConfig, "PragueToOsakaAtTime15k", ChainId)
      .fold(err => throw new IllegalStateException(err), identity)

    private def hex(address: Address): String = Hex.toHexString(address.bytes.toArray)
    private def predeploy(code: ByteString) =
      GenesisAccount(None, UInt256.Zero, Some(code), Some(UInt256(1)), None)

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
          alloc = Map(
            hex(sender) -> GenesisAccount(None, UInt256(BigInt(10).pow(19)), None, Some(UInt256.Zero), None),
            hex(BlockExecution.WithdrawalQueueAddress) -> predeploy(QueuePredeploys.WithdrawalQueueCode),
            hex(BlockExecution.ConsolidationQueueAddress) -> predeploy(QueuePredeploys.ConsolidationQueueCode)
          ),
          baseFeePerGas = Some("0x7"),
          excessBlobGas = Some("0x0"),
          blobGasUsed = Some("0x0")
        )
      )
      .get
    scratchTheHeldState()

    val genesis: BlockHeader = blockchainReader.getBlockHeaderByNumber(0).get

    private val blockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      new BlockValidation(mining, blockchainReader, blockQueue)
    )

    private val service = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExecution,
      new ForkChoiceManager(blockchainReader, blockchainWriter),
      None,
      stateHeldInPlace = stateHeldAt
    )(using config, null)

    /** Block 1 at `timestamp` carrying `txs`, its execution-determined fields left as the parent's: for a block that
      * fails a transaction before any of them is compared.
      */
    def unexecutedBlock1(timestamp: Long, txs: Seq[SignedTransaction]): Block =
      Block(template(timestamp, txs).copy(stateRoot = genesis.stateRoot), BlockBody(txs, Nil, withdrawals = Some(Nil)))

    def isStored(block: Block): Boolean = blockchainReader.getBlockHeaderByHash(block.header.hash).isDefined
    def bestNumber: BigInt = blockchainReader.getBestBlockNumber
    def invalidBlocks: Map[ByteString, Option[ByteString]] = service.invalidBlocksSnapshot

    private def template(timestamp: Long, txs: Seq[SignedTransaction]): BlockHeader =
      BlockHeader(
        parentHash = genesis.hash,
        ommersHash = BlockHash(BlockHeader.EmptyOmmers),
        beneficiary = ByteString(new Array[Byte](20)),
        stateRoot = TrieRoot(ByteString.empty),
        transactionsRoot = TrieRoot(mptRoot(txs, SignedTransaction.byteArraySerializable)),
        receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
        logsBloom = BloomFilter.Empty,
        difficulty = Difficulty.Zero,
        number = BlockNumber(1),
        gasLimit = genesis.gasLimit,
        gasUsed = GasAmount.Zero,
        unixTimestamp = Timestamp(timestamp),
        extraData = ByteString.empty,
        mixHash = BlockHash(zero32),
        nonce = ByteString(new Array[Byte](8)),
        extraFields = HefPostPrague(
          BaseFeeCalculator.calcBaseFee(genesis, config),
          BlockHeader.EmptyMpt,
          BigInt(0),
          BigInt(0),
          zero32,
          NoRequestsHash
        )
      )

    /** Block 1 at `timestamp` carrying `txs`, with every header field execution determines filled in. */
    def block1(timestamp: Long, txs: Seq[SignedTransaction]): Block =
      val template = this.template(timestamp, txs)
      val body = BlockBody(txs, Nil, withdrawals = Some(Nil))
      sealer.executeBlockNoValidationWithRequests(Block(template, body)) match
        case Right((receipts, gasUsed, stateRoot, requests, _)) =>
          requests shouldBe empty
          Block(
            template.copy(
              stateRoot = TrieRoot(stateRoot),
              gasUsed = GasAmount(gasUsed),
              receiptsRoot = TrieRoot(mptRoot(receipts, Receipt.byteArraySerializable))
            ),
            body
          )
        case Left(error) => fail(s"block 1 does not execute: ${error.describe}")

    /** The engine payload build on genesis at `timestamp` from a pool holding `pool`: the pool selection
      * (`selectFromPool`) and the lenient build forkchoiceUpdated runs, under the genesis's 100M gas limit.
      */
    def buildPayload(timestamp: Long, pool: Seq[SignedTransaction]): Block =
      import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
      val response = PendingTransactionsResponse(pool.zipWithIndex.map { (stx, i) =>
        PendingTransaction(SignedTransactionWithSender(stx, sender), i.toLong)
      })
      val (selected, _) = service.selectFromPool(response, genesis, Timestamp(timestamp), Some(Nil))
      val attrs = PayloadAttributes(
        timestamp = timestamp,
        prevRandao = zero32,
        suggestedFeeRecipient = Address(0),
        withdrawals = Some(Nil),
        parentBeaconBlockRoot = Some(zero32)
      )
      val genesisBlock = blockchainReader.getBlockByHash(genesis.hash).get
      service
        .buildBlockOnParent(genesisBlock, attrs, selected, ByteString.empty, genesis.gasLimit, strict = false)
        .fold(err => fail(s"build failed: $err"), _.block)

    def newPayload(block: Block): PayloadStatusV1 =
      service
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
              block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable))),
            withdrawals = Some(Nil),
            blobGasUsed = Some(BigInt(0)),
            excessBlobGas = Some(BigInt(0)),
            parentBeaconBlockRoot = Some(zero32),
            expectedBlobVersionedHashes = Some(Nil),
            executionRequests = Some(Nil)
          )
        )
        .unsafeRunSync()

  "engine_newPayload at Prague" should {

    "answer a block with an empty-authorization-list set-code tx INVALID, the parent the latest valid block" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.unexecutedBlock1(PragueTs, Seq(emptyList))

      val status = chain.newPayload(block)

      status.status shouldBe Invalid
      status.latestValidHash shouldBe Some(chain.genesis.hash.value)
      status.validationError.getOrElse("") should include("TYPE_4_EMPTY_AUTHORIZATION_LIST")
      chain.isStored(block) shouldBe false
      chain.bestNumber shouldBe 0
      chain.invalidBlocks.get(block.header.hash.value) shouldBe Some(Some(chain.genesis.hash.value))
    }

    "answer the same block with one authorization VALID" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val status = chain.newPayload(chain.block1(PragueTs, Seq(oneAuthorization)))
      withClue(s"validationError=${status.validationError}: ") {
        status.status shouldBe Valid
      }
    }
  }

  "the engine payload build at Prague" should {

    "leave out a set-code tx with an empty authorization list, and keep one with an authorization" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      chain.buildPayload(PragueTs, Seq(emptyList)).body.transactionList shouldBe empty
      chain.buildPayload(PragueTs, Seq(oneAuthorization)).body.transactionList.map(_.hash) shouldBe
        Seq(oneAuthorization.hash)
    }
  }
