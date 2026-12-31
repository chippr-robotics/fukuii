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
import com.chipprbots.ethereum.crypto.KzgCellProofs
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
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-4844 blob transaction rules on the Engine API path.
  *
  * newPayload: go-ethereum's `preCheck` refuses a blob transaction with no versioned hashes (ErrMissingBlobHashes) and,
  * from Osaka, one with more than `params.BlobTxMaxBlobs` = 6 (ErrTooManyBlobs). Neither is caught by the consensus
  * client's versioned-hash list: an empty transaction list matches an empty expected list, and seven hashes match seven
  * expected ones. The block is executed, the transaction fails validation, and the answer is INVALID with the parent as
  * the latest valid block (go-ethereum `api.invalid(err, parent.Header())`). Nothing of the block is kept.
  *
  * The payload build selects a blob transaction only when the pool holds its sidecar: the payload's blobs bundle is
  * built from those sidecars (go-ethereum's blob pool never holds a blob transaction without its sidecar).
  *
  * The harness (a Prague genesis on EEST's `PragueToOsakaAtTime15k` schedule) is the one
  * [[EngineApiSetCodeEmptyAuthorizationListSpec]] uses.
  */
// scalastyle:off magic.number
class EngineApiBlobTransactionRulesSpec extends AnyWordSpec with Matchers:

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

  private val OsakaTs = 15_000L
  private val AmsterdamTs = 15_000L
  private val AmsterdamSlot = BigInt(1)

  private def versioned(i: Int): BlobVersionedHash =
    BlobVersionedHash(ByteString(0x01.toByte +: Array.fill[Byte](31)(i.toByte)))

  /** A signed blob transaction from the funded sender to a plain account. */
  private def blobTx(hashes: List[BlobVersionedHash], nonce: BigInt = 0): SignedTransaction =
    SignedTransaction.sign(
      BlobTransaction(
        ChainId,
        nonce = nonce,
        maxPriorityFeePerGas = 1_000_000_000,
        maxFeePerGas = 2_000_000_000,
        gasLimit = GasAmount(100_000),
        receivingAddress = Some(Recipient),
        value = 0,
        payload = ByteString.empty,
        accessList = Nil,
        maxFeePerBlobGas = 1_000_000_000,
        blobVersionedHashes = hashes
      ),
      senderKeyPair,
      Some(ChainId)
    )

  /** An EIP-8141 frame transaction from the funded sender, carrying blobs when `hashes` is non-empty. */
  private def frameTx(hashes: List[BlobVersionedHash], nonce: BigInt = 0): SignedTransaction =
    SignedTransaction(
      FrameTransaction(
        chainId = ChainId,
        nonceKeys = Vector.empty,
        nonce = nonce,
        sender = sender,
        frames = Vector(Frame(Frame.ModeSender, 0, Some(Recipient), 50_000, 0, 0, ByteString.empty)),
        maxFee = BigInt(10).pow(17),
        maxPriorityFeePerGas = 1_000_000_000,
        blobVersionedHashes = hashes
      )
    )

  private def hashesOf(txs: Seq[SignedTransaction]): Seq[ByteString] =
    txs.flatMap(_.tx match
      case b: BlobTransaction => b.blobVersionedHashes.map(_.value)
      case _                  => Nil
    )

  private def blobGas(txs: Seq[SignedTransaction]): BigInt = BigInt(hashesOf(txs).size) * 131072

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
  /** @param network
    *   the EEST schedule: Prague to Osaka at 15,000 by default; `BPO2ToAmsterdamAtTime15k` for an Amsterdam block 1
    */
  private class Chain(network: String = "PragueToOsakaAtTime15k"):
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

    // The blob schedule of go-ethereum's defaults (Cancun 6, Prague 9, BPO1 15, BPO2 21 blobs a block), the one the
    // EEST fixtures carry: the test node's chain conf declares no blob schedule, and an empty one answers Cancun's
    // parameters at every fork.
    given config: BlockchainConfig = EestBlockchainReplay
      .configFor(env.blockchainConfig, network, ChainId)
      .fold(err => throw new IllegalStateException(err), identity)
      .copy(blobSchedule = com.chipprbots.ethereum.utils.BlobSchedule.GethDefaults)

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

    /** Records `hash` as invalid, `latestValid` the last valid block before it, as the import path reports one. */
    def reportInvalid(hash: ByteString, latestValid: ByteString): Unit =
      service.invalidChainReporter.reportInvalid(hash, latestValid)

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
        extraFields =
          if config.isAmsterdamTimestamp(Timestamp(timestamp)) then
            HefPostAmsterdam(
              BaseFeeCalculator.calcBaseFee(genesis, config),
              BlockHeader.EmptyMpt,
              blobGas(txs),
              BigInt(0),
              zero32,
              NoRequestsHash,
              BlockAccessList.EmptyHash,
              AmsterdamSlot
            )
          else if config.isPragueTimestamp(Timestamp(timestamp)) then
            HefPostPrague(
              BaseFeeCalculator.calcBaseFee(genesis, config),
              BlockHeader.EmptyMpt,
              blobGas(txs),
              BigInt(0),
              zero32,
              NoRequestsHash
            )
          else
            HefPostCancun(
              BaseFeeCalculator.calcBaseFee(genesis, config),
              BlockHeader.EmptyMpt,
              blobGas(txs),
              BigInt(0),
              zero32
            )
      )

    /** Block 1 with every execution-determined field filled in when it executes; otherwise [[unexecutedBlock1]]. */
    def executedOrNot(timestamp: Long, txs: Seq[SignedTransaction]): Block =
      scala.util.Try(block1(timestamp, txs)).getOrElse(unexecutedBlock1(timestamp, txs))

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
    def buildPayload(
        timestamp: Long,
        pool: Seq[SignedTransaction],
        sidecars: Map[ByteString, ByteString] = Map.empty
    ): Block =
      import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
      val response = PendingTransactionsResponse(
        pool.zipWithIndex.map((stx, i) => PendingTransaction(SignedTransactionWithSender(stx, sender), i.toLong)),
        sidecars
      )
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

    /** The pool selection alone (`selectFromPool`), for a pool holding `pool` with `sidecars`: no block is built. */
    def select(
        timestamp: Long,
        pool: Seq[SignedTransaction],
        sidecars: Map[ByteString, ByteString] = Map.empty,
        sampled: Set[ByteString] = Set.empty
    ): Seq[SignedTransaction] =
      import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
      val response = PendingTransactionsResponse(
        pool.zipWithIndex.map((stx, i) => PendingTransaction(SignedTransactionWithSender(stx, sender), i.toLong)),
        sidecars,
        sampled
      )
      service.selectFromPool(response, genesis, Timestamp(timestamp), Some(Nil))._1

    /** newPayload of `block`, its transactions as `transactions` when given (each the bytes the payload carries), their
      * canonical encoding otherwise.
      */
    def newPayload(
        block: Block,
        transactions: Option[Seq[ByteString]] = None,
        tweak: ExecutionPayload => ExecutionPayload = identity
    ): PayloadStatusV1 =
      service
        .newPayload(
          tweak(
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
              transactions = transactions.getOrElse(
                block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable)))
              ),
              withdrawals = Some(Nil),
              blobGasUsed = Some(blobGas(block.body.transactionList)),
              excessBlobGas = Some(BigInt(0)),
              parentBeaconBlockRoot = Some(zero32),
              expectedBlobVersionedHashes = Some(hashesOf(block.body.transactionList)),
              executionRequests = Option.when(config.isPragueTimestamp(block.header.unixTimestamp))(Nil),
              blockAccessList = Option.when(amsterdam(block))(ByteString(0xc0.toByte)),
              slotNumber = Option.when(amsterdam(block))(AmsterdamSlot)
            )
          )
        )
        .unsafeRunSync()

    private def amsterdam(block: Block): Boolean = config.isAmsterdamTimestamp(block.header.unixTimestamp)

  "engine_newPayload" should {

    "answer a block with a blob tx carrying no versioned hashes INVALID, the parent the latest valid block" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.executedOrNot(PragueTs, Seq(blobTx(Nil)))

      val status = chain.newPayload(block)

      withClue(s"validationError=${status.validationError}: ") {
        status.status shouldBe Invalid
        status.latestValidHash shouldBe Some(chain.genesis.hash.value)
        status.validationError.getOrElse("") should include("TYPE_3_TX_ZERO_BLOBS")
      }
      chain.isStored(block) shouldBe false
      chain.bestNumber shouldBe 0
      chain.invalidBlocks.get(block.header.hash.value) shouldBe Some(Some(chain.genesis.hash.value))
    }

    "answer an Osaka block with a seven-blob tx INVALID, the parent the latest valid block" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.executedOrNot(OsakaTs, Seq(blobTx(List.tabulate(7)(versioned))))

      val status = chain.newPayload(block)

      withClue(s"validationError=${status.validationError}: ") {
        status.status shouldBe Invalid
        status.latestValidHash shouldBe Some(chain.genesis.hash.value)
        status.validationError.getOrElse("") should include("TYPE_3_TX_BLOB_COUNT_EXCEEDED")
      }
      chain.isStored(block) shouldBe false
    }

    "answer an Amsterdam block with a seven-blob tx INVALID, the parent the latest valid block" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain("BPO2ToAmsterdamAtTime15k")
      val block = chain.unexecutedBlock1(AmsterdamTs, Seq(blobTx(List.tabulate(7)(versioned))))
      block.header.extraFields shouldBe a[HefPostAmsterdam]

      val status = chain.newPayload(block)

      withClue(s"validationError=${status.validationError}: ") {
        status.status shouldBe Invalid
        status.latestValidHash shouldBe Some(chain.genesis.hash.value)
        status.validationError.getOrElse("") should include("TYPE_3_TX_BLOB_COUNT_EXCEEDED")
      }
      chain.isStored(block) shouldBe false
    }

    "answer a Prague block with a seven-blob tx VALID (no per-transaction cap before Osaka)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val status = chain.newPayload(chain.block1(PragueTs, Seq(blobTx(List.tabulate(7)(versioned)))))
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)
    }

    "answer a block with a one-blob tx VALID (control)" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val status = chain.newPayload(chain.block1(PragueTs, Seq(blobTx(List(versioned(0))))))
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)
    }
  }

  /** Blob transactions from the funded sender carrying `counts` blobs each, nonces 0, 1, ..., every versioned hash
    * distinct.
    */
  private def blobTxs(counts: Int*): Seq[SignedTransaction] =
    val starts = counts.scanLeft(0)(_ + _)
    counts.zip(starts).zipWithIndex.map { case ((n, start), nonce) =>
      blobTx(List.tabulate(n)(i => versioned(start + i)), BigInt(nonce))
    }

  /** The payload is INVALID for its blob gas over the fork's maximum, the parent the latest valid block, and nothing of
    * it is kept.
    */
  private def overTheBlobGasMaximum(chain: Chain, block: Block, maxBlobs: Int): Unit =
    BlobGasUtils.maxBlobGasPerBlock(block.header.unixTimestamp, chain.config) shouldBe
      BlobGasUtils.GAS_PER_BLOB * maxBlobs
    val status = chain.newPayload(block)
    withClue(s"validationError=${status.validationError}: ") {
      status.status shouldBe Invalid
      status.latestValidHash shouldBe Some(chain.genesis.hash.value)
      status.validationError.getOrElse("") should include("TYPE_3_TX_MAX_BLOB_GAS_ALLOWANCE_EXCEEDED")
      status.validationError.getOrElse("") should include(
        s"exceeds maximum allowance ${BlobGasUtils.GAS_PER_BLOB * maxBlobs}"
      )
    }
    chain.isStored(block) shouldBe false
    chain.bestNumber shouldBe 0
    chain.invalidBlocks.get(block.header.hash.value) shouldBe Some(Some(chain.genesis.hash.value))

  /** The payload is VALID at exactly the fork's maximum. */
  private def atTheBlobGasMaximum(chain: Chain, block: Block, maxBlobs: Int): Unit =
    BlobGasUtils.maxBlobGasPerBlock(block.header.unixTimestamp, chain.config) shouldBe
      BlobGasUtils.GAS_PER_BLOB * maxBlobs
    block.header.blobGasUsed shouldBe Some(BlobGasUtils.GAS_PER_BLOB * maxBlobs)
    val status = chain.newPayload(block)
    withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)

  // B-1190. execution-apis cancun.md, engine_newPayloadV3: "Return {status: INVALID, latestValidHash: null,
  // validationError: errorMessage | null} if the expected and the actual arrays don't match. This validation MUST be
  // instantly run in all cases even during active sync process." go-ethereum (7d452b5f) compares them in
  // ExecutableDataToBlock, after extraData and before the access list and the block hash, and answers through
  // api.invalid(err, nil). fukuii answered the parent's hash, or 32 zero bytes when it did not know the parent, and
  // compared after the block hash.
  "engine_newPayload's expected blob versioned hashes" should {

    def hex(hash: ByteString): String = "0x" + Hex.toHexString(hash.toArray)
    def expecting(hashes: Seq[ByteString]): ExecutionPayload => ExecutionPayload =
      _.copy(expectedBlobVersionedHashes = Some(hashes))
    val one: Seq[ByteString] = Seq(versioned(9).value)

    "answer a list of another length INVALID with a null latestValidHash, on a known parent" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)

      val status = chain.newPayload(block, tweak = expecting(one))

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError shouldBe
        Some("INVALID_VERSIONED_HASHES: invalid number of versionedHashes: 1 blobHashes: 0")
      // a verdict on the call's arguments, not on the block: nothing is kept and nothing is marked
      chain.isStored(block) shouldBe false
      chain.invalidBlocks shouldBe empty
    }

    "answer null, not 32 zero bytes, when the parent is unknown" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val template = chain.unexecutedBlock1(PragueTs, Nil)
      val orphan =
        Block(template.header.copy(parentHash = BlockHash(ByteString(Array.fill[Byte](32)(0x77)))), template.body)

      val status = chain.newPayload(orphan, tweak = expecting(one))

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      // the control: with the list its transactions give, the same payload is not judged at all
      chain.newPayload(orphan).status shouldBe Accepted
    }

    "name the first index that differs when the lengths agree" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val tx = blobTx(List(versioned(0), versioned(1)))
      val block = chain.executedOrNot(PragueTs, Seq(tx))
      val swapped: Seq[ByteString] = Seq(versioned(1).value, versioned(0).value)
      val secondWrong: Seq[ByteString] = Seq(versioned(0).value, versioned(7).value)

      val first = chain.newPayload(block, tweak = expecting(swapped))
      first.status shouldBe Invalid
      first.latestValidHash shouldBe None
      first.validationError shouldBe Some(
        s"INVALID_VERSIONED_HASHES: invalid versionedHash at 0: ${hex(versioned(1).value)} blobHash: ${hex(versioned(0).value)}"
      )
      chain.newPayload(block, tweak = expecting(secondWrong)).validationError shouldBe Some(
        s"INVALID_VERSIONED_HASHES: invalid versionedHash at 1: ${hex(versioned(7).value)} blobHash: ${hex(versioned(1).value)}"
      )
      chain.invalidBlocks shouldBe empty
    }

    "report the versioned hashes before a block hash that does not match" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)
      val wrongHash: ByteString = ByteString(Array.fill[Byte](32)(0x13))

      val status =
        chain.newPayload(block, tweak = p => expecting(one)(p).copy(blockHash = wrongHash))

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include("invalid number of versionedHashes")
      // the control: with the right list it is the block hash that is reported
      chain.newPayload(block, tweak = _.copy(blockHash = wrongHash)).validationError shouldBe Some(
        "block hash mismatch"
      )
    }

    "report the versioned hashes before a block access list that does not decode" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)
      // the empty byte string is not the RLP of a list
      val broken: ExecutionPayload => ExecutionPayload = _.copy(blockAccessList = Some(ByteString.empty))

      val status = chain.newPayload(block, tweak = p => broken(expecting(one)(p)))

      status.status shouldBe Invalid
      status.validationError.getOrElse("") should include("invalid number of versionedHashes")
      chain.newPayload(block, tweak = broken).validationError.getOrElse("") should include("INVALID_BLOCK_ACCESS_LIST")
    }

    "report 33 bytes of extraData before the versioned hashes" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)

      val status = chain.newPayload(
        block,
        tweak = p => expecting(one)(p).copy(extraData = ByteString(Array.fill[Byte](33)(0x5a)))
      )

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include("invalid extradata length: 33")
    }

    "answer INVALID for a block it holds and has executed, and keep the block" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)
      chain.newPayload(block).status shouldBe Valid
      chain.isStored(block) shouldBe true

      val status = chain.newPayload(block, tweak = expecting(one))

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      chain.isStored(block) shouldBe true
      chain.invalidBlocks shouldBe empty
      // and the block is still VALID when it is sent with its own list
      chain.newPayload(block).status shouldBe Valid
    }

    "answer an empty list INVALID when the payload carries a blob transaction" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val block = chain.executedOrNot(PragueTs, Seq(blobTx(List(versioned(0)))))

      val status = chain.newPayload(block, tweak = expecting(Nil))

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError shouldBe
        Some("INVALID_VERSIONED_HASHES: invalid number of versionedHashes: 0 blobHashes: 1")
      chain.invalidBlocks shouldBe empty
    }

    "answer null on a parent known to be invalid, not the hash recorded for that parent" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)
      val lastValid: ByteString = ByteString(Array.fill[Byte](32)(0x44))
      chain.reportInvalid(chain.genesis.hash.value, lastValid)
      val before = chain.invalidBlocks

      val status = chain.newPayload(block, tweak = expecting(one))

      status.status shouldBe Invalid
      status.latestValidHash shouldBe None
      status.validationError.getOrElse("") should include("invalid number of versionedHashes")
      chain.invalidBlocks shouldBe before
      // the control: with its own list the payload inherits its parent's verdict
      val inherited = chain.newPayload(block)
      inherited.status shouldBe Invalid
      inherited.latestValidHash shouldBe Some(lastValid)
    }

    "accept the block afterwards when it comes with the right list" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, Nil)

      chain.newPayload(block, tweak = expecting(one)).status shouldBe Invalid
      chain.invalidBlocks shouldBe empty
      chain.isStored(block) shouldBe false

      val status = chain.newPayload(block)
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)
      status.latestValidHash shouldBe Some(block.header.hash.value)
    }
  }

  "engine_newPayload's per-block blob gas maximum" should {

    "answer a Cancun block of 7 blobs INVALID (maximum 6)" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain("CancunToPragueAtTime15k")
      overTheBlobGasMaximum(chain, chain.block1(PragueTs, blobTxs(7)), maxBlobs = 6)
    }

    "answer a Prague block whose one transaction carries 10 blobs INVALID (maximum 9)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      overTheBlobGasMaximum(chain, chain.block1(PragueTs, blobTxs(10)), maxBlobs = 9)
    }

    "answer an Osaka block of 6 + 4 blobs INVALID (maximum 9, each transaction within its cap of 6)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      overTheBlobGasMaximum(chain, chain.block1(OsakaTs, blobTxs(6, 4)), maxBlobs = 9)
    }

    "answer a BPO2 block of 22 blobs INVALID (maximum 21)" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain("BPO2ToAmsterdamAtTime15k")
      overTheBlobGasMaximum(chain, chain.block1(PragueTs, blobTxs(6, 6, 6, 4)), maxBlobs = 21)
    }

    "answer an Amsterdam block of 22 blobs INVALID (maximum 21)" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain("BPO2ToAmsterdamAtTime15k")
      val block = chain.unexecutedBlock1(AmsterdamTs, blobTxs(6, 6, 6, 4))
      block.header.extraFields shouldBe a[HefPostAmsterdam]
      overTheBlobGasMaximum(chain, block, maxBlobs = 21)
    }

    "answer a Prague block of exactly 9 blobs VALID" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      atTheBlobGasMaximum(chain, chain.block1(PragueTs, blobTxs(9)), maxBlobs = 9)
    }

    "answer an Osaka block of 6 + 3 blobs VALID" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      atTheBlobGasMaximum(chain, chain.block1(OsakaTs, blobTxs(6, 3)), maxBlobs = 9)
    }
  }

  "engine_newPayload's transaction encoding" should {

    /** `stx` in the EIP-4844 network form, `0x03 || rlp([tx_payload_body, blobs, commitments, proofs])`. */
    def networkForm(stx: SignedTransaction): ByteString =
      import com.chipprbots.ethereum.rlp.{PrefixedRLPEncodable, RLPList, RLPValue}
      val body = SignedTransactionEnc(stx).toRLPEncodable match
        case PrefixedRLPEncodable(_, body) => body
        case other                         => fail(s"not a typed transaction: $other")
      val one = RLPList(RLPValue(Array.fill[Byte](48)(0x0c.toByte)))
      ByteString(0x03.toByte +: rlpEncode(RLPList(body, RLPList(RLPValue(Array.fill[Byte](64)(0))), one, one)))

    "answer an executable block VALID with its blob transaction in canonical form (control)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val block = chain.block1(PragueTs, blobTxs(1))
      val canonical =
        block.body.transactionList.map(stx => ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable)))
      val status = chain.newPayload(block, Some(canonical))
      withClue(s"validationError=${status.validationError}: ")(status.status shouldBe Valid)
    }

    "answer the same block INVALID, latestValidHash null, with the transaction in its network form" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      // the block hash commits to the canonical transaction; the payload carries it with a sidecar
      val block = chain.block1(PragueTs, blobTxs(1))
      val status = chain.newPayload(block, Some(block.body.transactionList.map(networkForm)))
      withClue(s"validationError=${status.validationError}: ") {
        status.status shouldBe Invalid
        status.latestValidHash shouldBe None
        status.validationError.getOrElse("") should include("invalid transaction 0")
        status.validationError.getOrElse("") should include("TYPE_3_TX_WITH_FULL_BLOBS")
      }
      chain.isStored(block) shouldBe false
      chain.invalidBlocks shouldBe empty
    }
  }

  "the engine payload build" should {

    "leave out a blob tx whose sidecar the pool does not hold, and its sender's later txs" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val sidecarless = blobTx(List(versioned(0)))
      val (laterHashes, laterForm) = shapeOnlyV0(Transaction.Type03, 1)
      val later = blobTx(laterHashes, nonce = 1)
      // `later` has a sidecar, but follows a nonce the payload cannot take
      val sidecars = Map(later.hash.value -> laterForm)
      chain.buildPayload(PragueTs, Seq(sidecarless, later), sidecars).body.transactionList shouldBe empty
    }

    "leave out a blob tx the pool holds in part, and its sender's later txs" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val (hashes, form) = shapeOnlyV0(Transaction.Type03, 1)
      val (first, later) = (blobTx(hashes), blobTx(hashes, nonce = 1))
      val sidecars = Map(first.hash.value -> form, later.hash.value -> form)
      chain.select(PragueTs, Seq(first, later), sidecars).map(_.hash) shouldBe Seq(first.hash, later.hash)
      chain.select(PragueTs, Seq(first, later), sidecars - first.hash.value, Set(first.hash.value)) shouldBe empty
      chain.select(PragueTs, Seq(first, later), sidecars - later.hash.value, Set(later.hash.value)).map(_.hash) shouldBe
        Seq(first.hash)
    }

    "select a blob tx whose sidecar the pool holds (control)" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val (hashes, form) = shapeOnlyV0(Transaction.Type03, 1)
      val blob = blobTx(hashes)
      chain.buildPayload(PragueTs, Seq(blob), Map(blob.hash.value -> form)).body.transactionList.map(_.hash) shouldBe
        Seq(blob.hash)
    }

    // EIP-8141 (B-741): a frame tx with blob versioned hashes goes in only with its sidecar, as a type-3 tx does; the
    // selection is checked alone, since a frame tx does not execute on this Prague/Osaka schedule.

    "leave out a blob-carrying frame tx whose sidecar the pool does not hold" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      chain.select(PragueTs, Seq(frameTx(List(versioned(0))))) shouldBe empty
    }

    "select a blob-carrying frame tx whose sidecar the pool holds" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val (hashes, form) = shapeOnlyV1(FrameTransaction.Type, 1)
      val frame = frameTx(hashes)
      chain.select(PragueTs, Seq(frame), Map(frame.hash.value -> form)).map(_.hash) shouldBe Seq(frame.hash)
    }

    "select a frame tx with no blob versioned hashes without any sidecar" taggedAs (UnitTest, ConsensusTest) in {
      val chain = new Chain
      val frame = frameTx(Nil)
      chain.select(PragueTs, Seq(frame)).map(_.hash) shouldBe Seq(frame.hash)
    }

    "end the sender's nonce run at a sidecarless blob-carrying frame tx, as for type 3" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val (firstHashes, firstForm) = shapeOnlyV1(FrameTransaction.Type, 1, seed = 0)
      val (laterHashes, laterForm) = shapeOnlyV1(FrameTransaction.Type, 1, seed = 1)
      val sidecarless = frameTx(firstHashes)
      val later = frameTx(Nil, nonce = 1)
      val laterBlob = frameTx(laterHashes, nonce = 2)
      val sidecars = Map(laterBlob.hash.value -> laterForm)
      chain.select(PragueTs, Seq(sidecarless, later, laterBlob), sidecars) shouldBe empty
      // control: with the first one's sidecar, the whole run goes in, in nonce order
      val all = sidecars + (sidecarless.hash.value -> firstForm)
      chain.select(PragueTs, Seq(laterBlob, later, sidecarless), all).map(_.hash) shouldBe
        Seq(sidecarless.hash, later.hash, laterBlob.hash)
    }
  }

  // B-754: a pooled sidecar goes into a build only if a blobs bundle can be built from it, so buildBlobsBundle never
  // meets one it cannot use. The proofs are not verified again (the pool's admission did that), and the sidecar's
  // version is not held to the fork.
  "the engine payload build's sidecar check (B-754)" should {

    /** `tx` alone, with `form` as its pooled sidecar, at `timestamp`: whether the selection keeps it. */
    def kept(timestamp: Long, tx: SignedTransaction, form: ByteString): Boolean =
      new Chain().select(timestamp, Seq(tx), Map(tx.hash.value -> form)).map(_.hash) == Seq(tx.hash)

    "leave out a blob-carrying frame tx whose sidecar has a blob count other than one per hash" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val commitments = Seq(fakeCommitment(0), fakeCommitment(1))
      val frame = frameTx(commitments.map(versionedHash).toList)
      val proofs = Seq.fill(2 * KzgCellProofs.CELLS_PER_EXT_BLOB)(fakeProof(0))
      kept(OsakaTs, frame, v1Form(FrameTransaction.Type, Seq(blob(0), blob(0)), commitments, proofs)) shouldBe true
      kept(OsakaTs, frame, v1Form(FrameTransaction.Type, Seq(blob(0)), commitments, proofs)) shouldBe false
    }

    "leave out one whose cell-proof count is not 128 per blob" taggedAs (UnitTest, ConsensusTest) in {
      val c = Seq(fakeCommitment(0))
      val frame = frameTx(c.map(versionedHash).toList)
      val proofs = Seq.fill(KzgCellProofs.CELLS_PER_EXT_BLOB - 1)(fakeProof(0))
      kept(OsakaTs, frame, v1Form(FrameTransaction.Type, Seq(blob(0)), c, proofs)) shouldBe false
    }

    "leave out one over the payload's per-transaction blob cap" taggedAs (UnitTest, ConsensusTest) in {
      val (seven, sevenForm) = shapeOnlyV0(Transaction.Type03, 7)
      kept(OsakaTs, blobTx(seven), sevenForm) shouldBe false
      val (sevenFrame, sevenFrameForm) = shapeOnlyV1(FrameTransaction.Type, 7)
      kept(OsakaTs, frameTx(sevenFrame), sevenFrameForm) shouldBe false
      val (six, sixForm) = shapeOnlyV1(FrameTransaction.Type, 6)
      kept(OsakaTs, frameTx(six), sixForm) shouldBe true
    }

    "take that cap from the payload's fork: 6 from Osaka (EIP-7594), the block's blob limit before" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      // go-ethereum's default schedule: Prague's limit of 9 blobs a block, inherited by Osaka
      val cfg = new Chain().config.copy(blobSchedule = com.chipprbots.ethereum.utils.BlobSchedule.GethDefaults)
      BlobGasUtils.maxBlobGasPerBlock(Timestamp(PragueTs), cfg) shouldBe BlobGasUtils.GAS_PER_BLOB * 9
      BlobGasUtils.maxBlobsPerTx(Timestamp(PragueTs), cfg) shouldBe 9
      BlobGasUtils.maxBlobGasPerBlock(Timestamp(OsakaTs), cfg) shouldBe BlobGasUtils.GAS_PER_BLOB * 9
      BlobGasUtils.maxBlobsPerTx(Timestamp(OsakaTs), cfg) shouldBe 6
    }

    "leave out one whose commitment does not hash to its versioned hash" taggedAs (UnitTest, ConsensusTest) in {
      val (hashes, _) = shapeOnlyV1(FrameTransaction.Type, 1, seed = 0)
      val (_, otherForm) = shapeOnlyV1(FrameTransaction.Type, 1, seed = 1)
      kept(OsakaTs, frameTx(hashes), otherForm) shouldBe false
    }

    "leave out one whose sidecar is under another type byte, or does not decode" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val (hashes, _) = shapeOnlyV1(FrameTransaction.Type, 1)
      val (_, type3Form) = shapeOnlyV1(Transaction.Type03, 1)
      kept(OsakaTs, frameTx(hashes), type3Form) shouldBe false
      kept(OsakaTs, frameTx(hashes), ByteString(FrameTransaction.Type, 0xc0.toByte)) shouldBe false
    }

    "keep a version-0 sidecar held across Osaka, for type 3 and a frame tx alike" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val (hashes, form) = shapeOnlyV0(Transaction.Type03, 1)
      kept(OsakaTs, blobTx(hashes), form) shouldBe true
      val (frameHashes, frameForm) = shapeOnlyV0(FrameTransaction.Type, 1)
      kept(OsakaTs, frameTx(frameHashes), frameForm) shouldBe true
    }

    "not verify the proofs again" taggedAs (UnitTest, ConsensusTest) in {
      // shape-only: right counts and sizes, proofs that verify nothing
      val (hashes, form) = shapeOnlyV1(FrameTransaction.Type, 2)
      kept(OsakaTs, frameTx(hashes), form) shouldBe true
    }

    // T008: a frame tx's blob fee is paid from its one max_fee budget (EIP-8141 "Fee budget": required_max_fee =
    // max_gas * base_fee_per_gas + blob_gas * blob_base_fee), so the selection asks the budget at the child's fees.
    "leave out a blob-carrying frame tx the child block's blob base fee makes unpayable, and keep one that can pay" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chain = new Chain
      val parent = chain.genesis
      val ts = Timestamp(OsakaTs)
      val baseFee = BaseFeeCalculator.calcBaseFee(parent, chain.config)
      val blobBaseFee = BlobGasUtils.getBlobGasPrice(
        BlobGasUtils.expectedExcessBlobGas(
          parent.excessBlobGas.getOrElse(BigInt(0)),
          parent.blobGasUsed.getOrElse(BigInt(0)),
          parent.baseFee.getOrElse(BigInt(0)),
          ts,
          chain.config
        ),
        ts,
        chain.config
      )
      blobBaseFee should be > BigInt(0)
      val (hashes, form) = shapeOnlyV1(FrameTransaction.Type, 2)
      def withMaxFee(maxFee: BigInt): SignedTransaction =
        SignedTransaction(frameTx(hashes).tx.asInstanceOf[FrameTransaction].copy(maxFee = maxFee))
      val required =
        FrameTransaction.requiredMaxFee(withMaxFee(0).tx.asInstanceOf[FrameTransaction], baseFee, blobBaseFee)

      val short = withMaxFee(required - 1)
      // the blob fee is what it cannot pay: without it, the same max_fee covers the rest
      ProposerTxSelection.payable(short.tx, baseFee, Some(blobBaseFee)) shouldBe false
      ProposerTxSelection.payable(short.tx, baseFee, Some(BigInt(0))) shouldBe true
      chain.select(OsakaTs, Seq(short), Map(short.hash.value -> form)) shouldBe empty

      val enough = withMaxFee(required)
      chain.select(OsakaTs, Seq(enough), Map(enough.hash.value -> form)).map(_.hash) shouldBe Seq(enough.hash)
    }
  }
