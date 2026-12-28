package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.*
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.engine.BlobsBundleData
import com.chipprbots.ethereum.consensus.engine.BlobsBundleFault
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.Block.toBlock
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures.*
import com.chipprbots.ethereum.transactions.FrameTestTxs
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 033 T008 and B-754: a block built with a blob-carrying EIP-8141 frame transaction (EIP-8141 @ 2a8d5a46 "Blob
  * handling"), through `testing_buildBlockV1` with the transaction in its EIP-7594 network form (EIP-8141
  * "Networking"), and the checks a caller's sidecar meets first.
  *
  * By default the pool does not take a blob-carrying frame transaction (go-ethereum hegota-devnet-0 @ 94a7e8fa refuses
  * it, core/txpool/validation.go:90-95; `txPool.local-blob-frame-transactions`, B-901, takes one submitted to this
  * node: `EngineApiFrameLenientBuildSpec` builds it), so `testing_*` is how such a transaction reaches a build here,
  * with the sidecar the caller wraps it in. The selection's fee rule for one is in `EngineApiBlobTransactionRulesSpec`,
  * on `selectFromPool` with the pool's response built by hand.
  *
  * The chain is the vendored tests-hegota-devnet@v0.1.0 Bogotá genesis (`eest-regression/bogota-frame-pool.json`), with
  * one sender of this spec's own funded in it, as in `EngineApiFrameLenientBuildSpec`.
  */
// scalastyle:off magic.number
class TestingServiceFrameBlobsSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  implicit val ioRuntime: IORuntime = IORuntime.global

  override def beforeAll(): Unit = KzgTestSetup.ensureLoaded()

  private val BlockTs = 1_000L
  private val zero32 = ByteString(new Array[Byte](32))
  private val sender = crypto.keyPairFromPrvKey(BigInt(0xb10b))

  private val fixture: JValue =
    val source = Source.fromResource("eest-regression/bogota-frame-pool.json")
    try
      parse(source.mkString) match
        case JObject(tests) =>
          tests.collectFirst { case (name, t) if name.contains("test_default_code_gas") => t }.get
        case other => fail(s"not a fixture file: ${other.getClass}")
    finally source.close()

  private def str(v: JValue): String = v.values.toString
  private def hx(s: String): Array[Byte] = Hex.decode(s.stripPrefix("0x"))
  private def bi(s: String): BigInt = if s.stripPrefix("0x").isEmpty then 0 else BigInt(s.stripPrefix("0x"), 16)

  private class Env extends EphemBlockchainTestSetup:
    override lazy val validators: Validators = ValidatorsExecutor(Protocol.EngineApi)
    override lazy val vm: VMImpl = new VMImpl

  /** A node on the fixture's Bogotá genesis with `key` funded. `bundleFault` makes every testing_* bundle fail. */
  private class Node(bundleFault: Boolean = false):
    private val env = new Env
    import env.{blockQueue, blockchain, blockchainReader, blockchainWriter, stateHeldAt, mining, storagesInstance}

    given config: BlockchainConfig = EestBlockchainReplay
      .configFor(env.blockchainConfig, str(fixture \ "network"), bi(str(fixture \ "config" \ "chainid")))
      .flatMap(EestBlockchainReplay.withFixtureBlobSchedule(_, fixture))
      .fold(err => throw new IllegalStateException(err), identity)

    val genesis: Block =
      val fixtureGenesis = hx(str(fixture \ "genesisRLP")).toBlock
      val gh = fixtureGenesis.header
      val JObject(pre) = fixture \ "pre": @unchecked
      val alloc = pre.map { case (address, acc) =>
        val code = ByteString(hx(str(acc \ "code")))
        val JObject(storage) = acc \ "storage": @unchecked
        address.stripPrefix("0x") -> GenesisAccount(
          precompiled = None,
          balance = UInt256(bi(str(acc \ "balance"))),
          code = Option.when(code.nonEmpty)(code),
          nonce = Some(UInt256(bi(str(acc \ "nonce")))),
          storage = Option.when(storage.nonEmpty)(storage.map { case (k, v) =>
            UInt256(bi(k)) -> UInt256(bi(str(v)))
          }.toMap)
        )
      }.toMap + (Hex.toHexString(Address(sender).bytes.toArray) ->
        GenesisAccount(None, UInt256(BigInt(10).pow(21)), None, Some(UInt256.Zero), None))
      GenesisDataLoader
        .over(blockchainReader, blockchainWriter, storagesInstance.storages)
        .loadGenesisData(
          GenesisData(
            nonce = gh.nonce,
            mixHash = Some(gh.mixHash.value),
            difficulty = gh.difficulty.value.toString,
            extraData = gh.extraData,
            gasLimit = gh.gasLimit.value.toString,
            coinbase = gh.beneficiary,
            timestamp = gh.unixTimestamp.toString,
            alloc = alloc,
            baseFeePerGas = gh.baseFee.map(_.toString),
            excessBlobGas = gh.excessBlobGas.map(_.toString),
            blobGasUsed = gh.blobGasUsed.map(_.toString)
          )
        )
        .get
      val header = gh.copy(stateRoot = blockchainReader.getBlockHeaderByNumber(0).get.stateRoot)
      val block = fixtureGenesis.copy(header = header)
      blockchainWriter.save(block, Nil, ChainWeight.zero.increase(header), saveAsBestBlock = true)
      block

    private val blockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      new BlockValidation(mining, blockchainReader, blockQueue)
    )

    private val forkChoice = new ForkChoiceManager(blockchainReader, blockchainWriter)

    val engine: EngineApiService =
      if bundleFault then
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExecution,
          forkChoice,
          None,
          stateHeldInPlace = stateHeldAt
        )(using config, null):
          override def blobsBundleFor(
              txs: Seq[SignedTransaction],
              blobTxRawBytes: Map[ByteString, ByteString]
          ): BlobsBundleData = throw BlobsBundleFault("blob tx 0xab: injected", null)
      else
        new EngineApiService(
          blockchainReader,
          blockchainWriter,
          blockExecution,
          forkChoice,
          None,
          stateHeldInPlace = stateHeldAt
        )(using config, null)

    val testing =
      new TestingService(
        engine,
        blockchainReader,
        blockchainWriter,
        forkChoice,
        None,
        genesis.header.gasLimit.value,
        // the fixture's state is in the unified layout: a commit is the import, as on a node
        importInPlace = Some(TestingService.importInPlace(blockchainReader, blockExecution))
      )

    val attrs: PayloadAttributes = PayloadAttributes(
      timestamp = BlockTs,
      prevRandao = zero32,
      suggestedFeeRecipient = Address(0),
      withdrawals = Some(Nil),
      parentBeaconBlockRoot = Some(zero32),
      slotNumber = Some(BigInt(1))
    )

    /** testing_buildBlockV1 on the genesis with exactly `raws`. */
    def build(raws: ByteString*): Either[JsonRpcError, TestingService.BuildBlockResponse] =
      testing
        .buildBlock(TestingService.BuildBlockRequest(genesis.header.hash.value, attrs, Some(raws), None))
        .unsafeRunSync()

    /** testing_commitBlockV1 on the head with exactly `raws`. */
    def commit(raws: ByteString*): Either[JsonRpcError, TestingService.CommitBlockResponse] =
      testing.commitBlock(TestingService.CommitBlockRequest(attrs, Some(raws), None)).unsafeRunSync()

    def blockOne: Option[BlockHeader] = blockchainReader.getBlockHeaderByNumber(BigInt(1))

    /** Block import, as the fixture replays run it. */
    def importBlock(block: Block): Either[String, Unit] =
      val weight = blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      blockExecution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true) match
        case (List(_), None)  => Right(())
        case (_, Some(error)) => Left(error.describe)
        case (other, None)    => Left(s"imported ${other.size} blocks of one")

  /** A frame tx from `key` carrying `hashes`: a secp256k1 proof, `self_verify`, a SENDER call. */
  private def frameTx(
      node: Node,
      hashes: List[BlobVersionedHash],
      maxFee: BigInt = FrameTestTxs.Gwei * 1_000_000,
      nonce: BigInt = 0
  ) =
    SignedTransaction(
      FrameTestTxs.signed(
        sender,
        node.config.chainId.value,
        Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()),
        nonce = nonce,
        maxFee = maxFee,
        blobs = hashes
      )
    )

  /** `stx`'s canonical form, `0x06 || rlp(payload)`. */
  private def canonical(stx: SignedTransaction): ByteString = ByteString(
    rlp.encode(SignedTransactionEnc(stx).toRLPEncodable)
  )

  /** `stx` in its EIP-7594 network form with this sidecar. */
  private def wrapped(
      stx: SignedTransaction,
      blobs: Seq[Array[Byte]],
      commitments: Seq[Array[Byte]],
      proofs: Seq[Array[Byte]]
  ): ByteString =
    v1Form(FrameTransaction.Type, blobs, commitments, proofs, tx = rlp.rawDecode(canonical(stx).toArray.tail))

  private lazy val blobs = Seq(blob(3), blob(4))
  private lazy val commitments = blobs.map(commitment)
  private lazy val proofs = blobs.flatMap(cellProofs)
  private lazy val hashes = commitments.map(versionedHash).toList

  /** A type-3 transaction from `key` carrying `hashes`, in its canonical form. */
  private def blobTx(node: Node, nonce: BigInt, hashes: List[BlobVersionedHash]): ByteString =
    val tx = BlobTransaction(
      chainId = node.config.chainId.value,
      nonce = nonce,
      maxPriorityFeePerGas = 2 * FrameTestTxs.Gwei,
      maxFeePerGas = FrameTestTxs.Gwei * 1_000,
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(0x42)),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = FrameTestTxs.Gwei,
      blobVersionedHashes = hashes
    )
    canonical(SignedTransaction.sign(tx, sender, Some(node.config.chainId.value)))

  /** `count` versioned hashes, of commitments nothing was committed to: enough for a transaction in canonical form. */
  private def fakeHashes(count: Int): List[BlobVersionedHash] =
    (0 until count).map(i => versionedHash(fakeCommitment(i))).toList

  /** Four transactions, each within the 6 blobs one may carry, types 6 and 3 in turn, `last` blobs in the fourth. */
  private def fourCarrying(node: Node, last: Int): Seq[ByteString] = Seq(
    canonical(frameTx(node, fakeHashes(6))),
    blobTx(node, 1, fakeHashes(6)),
    canonical(frameTx(node, fakeHashes(6), nonce = 2)),
    blobTx(node, 3, fakeHashes(last))
  )

  private def refusal(result: Either[JsonRpcError, ?]): JsonRpcError =
    result.left.getOrElse(fail(s"built a block: $result"))

  "testing_buildBlockV1 with a blob-carrying frame tx in its network form (T008)" should {

    "build a block whose blobGasUsed, versioned hashes and blobs bundle agree, 128 cell proofs a blob, and import" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in {
      val node = new Node
      val stx = frameTx(node, hashes)
      val response = node.build(wrapped(stx, blobs, commitments, proofs)).fold(e => fail(s"refused: $e"), identity)

      val block = response.block
      block.body.transactionList.map(_.hash) shouldBe Seq(stx.hash)
      block.header.blobGasUsed shouldBe Some(BlobGasUtils.GAS_PER_BLOB * 2)
      val bundle = response.blobsBundle
      bundle.blobs shouldBe blobs.map(ByteString(_))
      bundle.commitments.map(c => versionedHash(c.toArray).value) shouldBe
        block.body.transactionList.flatMap(t => Transaction.blobVersionedHashes(t.tx).map(_.value))
      bundle.cellProofsPerBlob.map(_.size) shouldBe Seq.fill(2)(KzgCellProofs.CELLS_PER_EXT_BLOB)
      bundle.cellProofsPerBlob.flatten shouldBe proofs.map(ByteString(_))
      bundle.proofs shouldBe empty

      // a node that shares nothing with the builder imports it
      val validator = new Node
      validator.importBlock(block) shouldBe Right(())
    }

    "build one handed in its canonical form, with nothing in the bundle for it, as for type 3" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node
      val stx = frameTx(node, hashes)
      val response = node.build(canonical(stx)).fold(e => fail(s"refused: $e"), identity)
      response.block.body.transactionList.map(_.hash) shouldBe Seq(stx.hash)
      response.blobsBundle shouldBe BlobsBundleData(Nil, Nil, Nil, Nil)
    }

    "refuse (-32602) a sidecar whose blob count is not one per versioned hash" taggedAs (UnitTest, CryptoTest) in {
      val node = new Node
      val error = refusal(node.build(wrapped(frameTx(node, hashes), blobs.take(1), commitments, proofs)))
      error.code shouldBe -32602
      error.message should include("invalid number of 1 blobs compared to 2 blob hashes")
    }

    "refuse (-32602) a sidecar whose cell-proof count is not 128 per blob" taggedAs (UnitTest, CryptoTest) in {
      val node = new Node
      val error = refusal(node.build(wrapped(frameTx(node, hashes), blobs, commitments, proofs.drop(1))))
      error.code shouldBe -32602
      error.message should include("invalid number of 255 blob proofs expected 256")
    }

    "refuse (-32602) a tx over the per-transaction blob cap" taggedAs (UnitTest, CryptoTest) in {
      val node = new Node
      val seven = (0 until 7).map(fakeCommitment)
      val stx = frameTx(node, seven.map(versionedHash).toList)
      val error = refusal(
        node.build(wrapped(stx, Seq.fill(7)(blob(0)), seven, Seq.fill(7 * 128)(fakeProof(0))))
      )
      error.code shouldBe -32602
      error.message should include("transaction blob limit exceeded: blob count 7, limit 6")
    }

    "refuse (-32602) a commitment that does not match its versioned hash" taggedAs (UnitTest, CryptoTest) in {
      // the decoder refuses it first (ETHPackets.validateBlobCommitments): the caller's input, -32602 either way
      val node = new Node
      val error = refusal(node.build(wrapped(frameTx(node, hashes), blobs, commitments.reverse, proofs)))
      error.code shouldBe -32602
    }

    "refuse (-32602) a cell proof that does not verify" taggedAs (UnitTest, CryptoTest) in {
      val node = new Node
      val swapped = proofs.drop(128) ++ proofs.take(128)
      val error = refusal(node.build(wrapped(frameTx(node, hashes), blobs, commitments, swapped)))
      error.code shouldBe -32602
      error.message should include("KZG verification error")
    }

    "answer -32603 when the bundle cannot be built after the check passed: this node's fault" taggedAs (
      UnitTest,
      CryptoTest
    ) in {
      val node = new Node(bundleFault = true)
      val error = refusal(node.build(wrapped(frameTx(node, hashes), blobs, commitments, proofs)))
      error.code shouldBe -32603
      error.message should include("injected")
    }
  }

  // B-1211. The fixture's schedule gives a Bogotá block 21 blobs. go-ethereum's miner refuses an explicit list over
  // the limit ("max data blobs reached", miner/worker.go), counting type-3 sidecars; this node counts as import does,
  // so type 6 and the canonical form are counted too. Only the pool's selection did, so the block was built, and the
  // hash layout's commit stored it.
  "testing_* with an explicit list of blob transactions" should {

    "build and commit a list that meets the block's blob limit exactly" taggedAs (UnitTest, ConsensusTest) in {
      val node = new Node
      val atTheLimit = fourCarrying(node, last = 3)
      val built = node.build(atTheLimit*).fold(e => fail(s"refused: $e"), _.block)
      built.header.blobGasUsed shouldBe Some(BigInt(21) * BlobGasUtils.GAS_PER_BLOB)
      BlobGasUtils.maxBlobGasPerBlock(built.header.unixTimestamp, node.config) shouldBe
        BigInt(21) * BlobGasUtils.GAS_PER_BLOB
      node.commit(atTheLimit*).map(_.blockHash) shouldBe Right(built.header.hash.value)
      // and import takes a block of exactly 21 blobs: the limit refused above is import's
      new Node().importBlock(built) shouldBe Right(())
    }

    "refuse (-32000) a list one blob over it, each transaction within its own limit, on build and on commit" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node
      val oneOver = fourCarrying(node, last = 4)
      val built = refusal(node.build(oneOver*))
      (built.code, built.message) shouldBe (-32000, "max data blobs reached")
      val committed = refusal(node.commit(oneOver*))
      (committed.code, committed.message) shouldBe (-32000, "max data blobs reached")
      node.blockOne shouldBe None
    }
  }
