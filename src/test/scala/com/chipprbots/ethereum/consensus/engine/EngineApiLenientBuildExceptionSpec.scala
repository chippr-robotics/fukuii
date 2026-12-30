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

/** The lenient payload build when one transaction's execution throws instead of failing: the transaction is left out
  * with its sender's later transactions, as one execution rejects is, and the rest of the payload is built. A fault of
  * this node's own state is thrown through: no transaction explains it.
  *
  * The throw comes from a seam: block execution for the proposer throws while the block carries a marked transaction.
  * The harness is the one [[EngineApiSetCodeEmptyAuthorizationListSpec]] uses, with a second funded sender.
  */
// scalastyle:off magic.number
class EngineApiLenientBuildExceptionSpec extends AnyWordSpec with Matchers:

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

  private val otherKeyPair =
    crypto.keyPairFromPrvKey(BigInt("8a1f9a8f95be41cd7ccb6168179afb4504aefe388d1e14474d32c45c72ce7b7a", 16))
  private val other = Address(otherKeyPair)

  /** Ten more funded senders, for builds with more throwing transactions than the build has retries. */
  private val manyKeyPairs = (1 to 10).map(i => crypto.keyPairFromPrvKey(BigInt(0x1000 + i)))

  private def transfer(key: org.bouncycastle.crypto.AsymmetricCipherKeyPair, nonce: BigInt): SignedTransaction =
    SignedTransaction.sign(
      TransactionWithDynamicFee(
        ChainId,
        nonce = nonce,
        maxPriorityFeePerGas = 1_000_000_000,
        maxFeePerGas = 2_000_000_000,
        gasLimit = GasAmount(21_000),
        receivingAddress = Some(Recipient),
        value = 1,
        payload = ByteString.empty,
        accessList = Nil
      ),
      key,
      Some(ChainId)
    )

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
  /** @param throwWhile
    *   block execution for the proposer throws `fault` while the block carries a transaction with one of these hashes
    * @param throwsOnCall
    *   whether the n-th proposer execution (from 1) may throw at all: a throw that does not come again
    */
  private class Chain(
      throwWhile: Set[ByteString] = Set.empty,
      fault: () => Throwable = () => new ArithmeticException,
      throwsOnCall: Int => Boolean = _ => true
  ):
    /** Proposer executions so far. */
    val executions = new java.util.concurrent.atomic.AtomicInteger(0)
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
            hex(other) -> GenesisAccount(None, UInt256(BigInt(10).pow(19)), None, Some(UInt256.Zero), None)
          ) ++ manyKeyPairs.map(key =>
            hex(Address(key)) -> GenesisAccount(None, UInt256(BigInt(10).pow(19)), None, Some(UInt256.Zero), None)
          ) ++ Map(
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
    ):
      override def executeForProposer(block: Block)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[com.chipprbots.ethereum.ledger.BlockExecutionError, com.chipprbots.ethereum.ledger.BlockResult] =
        val call = executions.incrementAndGet()
        if throwsOnCall(call) && block.body.transactionList.exists(stx => throwWhile(stx.hash.value)) then throw fault()
        else super.executeForProposer(block)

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
        PendingTransaction(SignedTransactionWithSender(stx, SignedTransaction.getSender(stx).get), i.toLong)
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

  "the lenient engine payload build" should {

    "leave out a transaction whose execution throws, with its sender's later ones, and build the rest" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val kept = transfer(otherKeyPair, 0)
      val throwing = transfer(senderKeyPair, 0)
      val after = transfer(senderKeyPair, 1)
      val chain = new Chain(throwWhile = Set(throwing.hash.value))
      chain.buildPayload(PragueTs, Seq(kept, throwing, after)).body.transactionList.map(_.hash) shouldBe Seq(kept.hash)
    }

    "build the same payload when nothing throws (control)" taggedAs (UnitTest, ConsensusTest) in {
      val txs = Seq(transfer(otherKeyPair, 0), transfer(senderKeyPair, 0), transfer(senderKeyPair, 1))
      new Chain().buildPayload(PragueTs, txs).body.transactionList.map(_.hash).toSet shouldBe txs.map(_.hash).toSet
    }

    "leave out more throwing transactions than the build has retries, and skip them on a rebuild" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val throwing = manyKeyPairs.map(transfer(_, 0))
      val kept = transfer(otherKeyPair, 0)
      val chain = new Chain(throwWhile = throwing.map(_.hash.value).toSet)
      val pool = throwing :+ kept
      val first = chain.buildPayload(PragueTs, pool).body.transactionList.map(_.hash)
      first.intersect(throwing.map(_.hash)) shouldBe empty
      // the rebuild skips the nine the first build found and finds the tenth
      chain.buildPayload(PragueTs, pool).body.transactionList.map(_.hash) shouldBe Seq(kept.hash)
      // the third pays one execution: every thrower is known
      chain.executions.set(0)
      chain.buildPayload(PragueTs, pool).body.transactionList.map(_.hash) shouldBe Seq(kept.hash)
      chain.executions.get shouldBe 1
    }

    "keep every transaction when a throw does not come again" taggedAs (UnitTest, ConsensusTest) in {
      val txs = Seq(transfer(otherKeyPair, 0), transfer(senderKeyPair, 0), transfer(senderKeyPair, 1))
      val chain = new Chain(throwWhile = txs.map(_.hash.value).toSet, throwsOnCall = _ == 1)
      chain.buildPayload(PragueTs, txs).body.transactionList.map(_.hash).toSet shouldBe txs.map(_.hash).toSet
      chain.executions.get shouldBe 2
    }

    "throw a fault of this node's own state through" taggedAs (UnitTest, ConsensusTest) in {
      val throwing = transfer(senderKeyPair, 0)
      val dataSource = com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
      val faults: Seq[(String, () => Throwable, Class[?])] = Seq(
        (
          "StateUnavailable",
          () => new com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable("not held"),
          classOf[com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable]
        ),
        (
          "an MPTException only this transaction reaches",
          () => new com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException("corrupt node"),
          classOf[com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException]
        ),
        (
          "RocksDbDataSourceClosedException",
          () => dataSource.RocksDbDataSourceClosedException("closing"),
          classOf[dataSource.RocksDbDataSourceClosedException]
        ),
        (
          "RocksDbDataSourceClosedException as a cause",
          () => new RuntimeException("wrapped", dataSource.RocksDbDataSourceClosedException("closing")),
          classOf[RuntimeException]
        ),
        (
          "RocksDBException as a cause",
          () => new IllegalStateException("wrapped", new org.rocksdb.RocksDBException("io error")),
          classOf[IllegalStateException]
        ),
        (
          "an exception raised in the db package",
          () => com.chipprbots.ethereum.db.testing.StorageFaultProbe.raise(),
          classOf[IllegalArgumentException]
        )
      )
      faults.foreach { (label, fault, expected) =>
        withClue(s"$label: ") {
          val chain = new Chain(throwWhile = Set(throwing.hash.value), fault = fault)
          val thrown = the[Throwable] thrownBy chain.buildPayload(PragueTs, Seq(throwing, transfer(otherKeyPair, 0)))
          thrown.getClass shouldBe expected
        }
      }
    }
  }
