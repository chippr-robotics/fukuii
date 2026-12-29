package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.util.ByteString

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
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.Block.toBlock
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobSidecar
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures
import com.chipprbots.ethereum.transactions.FrameTestTxs
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 033 T007 P3 (review W3): the LENIENT engine payload build (`buildBlockOnParent(strict = false)`, what
  * engine_forkchoiceUpdated runs: retry, skip, prune) with frame transactions in the pool.
  * [[EngineApiFramePoolBuildSpec]] builds strictly, so it never reaches that path.
  *
  * The chain is a vendored tests-hegota-devnet@v1.0.0 Bogotá genesis (`eest-regression/bogota-frame-pool.json`, its
  * system contracts and the canonical expiry verifier), with three senders of this spec's own funded in it. The pool
  * holds, each admitted by the pool's local rules at the genesis (`TxAdmission.validateLocal`):
  *   - (a) a self-relay frame transaction the pool evaluates directly (secp256k1 proof, `self_verify`, a SENDER call);
  *   - (b) the same shape, whose `max_fee` is one wei under `required_max_fee` at the child block's base fee: the pool
  *     does not price it against a block, so it admits it; the proposer's selection must leave it out (review W1);
  *   - (c) one with an expiry verifier frame whose deadline is after the head's timestamp and before the built block's,
  *     so the pool admits it and it cannot be in that block: the selection leaves it out by its deadline (B-904), and
  *     the build never tries it;
  *   - (d) one a default-code sponsor pays for, pooled as the pool would hold it, with the sponsor's own transfer,
  *     which pays more and so runs first and leaves the sponsor with nothing: (d)'s execution in the block fails, and
  *     the build must drop it and prune by the frame rule (review W2) before building again.
  *
  * The payload must hold the sponsor's transfer and (a), and be IMPORTED by a second node that shares nothing with the
  * builder. Since slice P6 the build tells the pool which frame transaction it found unpaid ((d), whose frames make it
  * invalid in the block), and on which parent (`PendingTransactionsManager.FrameBuildUnpaid`), and which frame
  * transactions the payload holds ((a): `FrameBuildPaid`), so the pool can bound the consecutive unpaid attempts.
  */
class EngineApiFrameLenientBuildSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private val testKit = ActorTestKit()
  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  private val BlockTs = 1_000L
  private val zero32 = ByteString(new Array[Byte](32))

  private val keyA = crypto.keyPairFromPrvKey(BigInt(0xa11ce))
  private val keyB = crypto.keyPairFromPrvKey(BigInt(0xb0b))
  private val keyC = crypto.keyPairFromPrvKey(BigInt(0xca401))
  // B-891: the senders of the frame transactions that all fail in one block, and of the transfer that must stay
  private val keysFailing = (1 to 10).map(i => crypto.keyPairFromPrvKey(BigInt(0xd000 + i)))
  private val keyTransfer = crypto.keyPairFromPrvKey(BigInt(0xe001))
  // the default-code sponsor whose own transfer, earlier in the block, leaves it unable to pay for the frame
  // transactions it sponsors: valid at the head, failing in the block, and nothing static says so (EIP-8141
  // "Replacement and Eviction": "a prefix reading state that a preceding transaction changes")
  private val keySponsor = crypto.keyPairFromPrvKey(BigInt(0xf001))
  private val Funded = BigInt(10).pow(21)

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

  /** A node on the fixture's Bogotá genesis, with the three senders funded, its pool a probe. */
  private class Node:
    val poolProbe: TestProbe[PendingTransactionsManager.Command] =
      testKit.createTestProbe[PendingTransactionsManager.Command]()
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
      }.toMap ++ (Seq(keyA, keyB, keyC, keyTransfer, keySponsor) ++ keysFailing).map(key =>
        Hex.toHexString(Address(key).bytes.toArray) ->
          GenesisAccount(None, UInt256(Funded), None, Some(UInt256.Zero), None)
      )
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
      // The fixture's Bogotá genesis header over the state with the three senders added.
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

    val service = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExecution,
      new ForkChoiceManager(blockchainReader, blockchainWriter),
      Some(poolProbe.ref),
      stateHeldInPlace = stateHeldAt
    )(using config, null)

    /** The pool's local admission at the genesis, as eth_sendRawTransaction runs it (tip floor 0, as for fixtures). */
    def admit(stx: SignedTransaction): Either[String, PendingTransaction] =
      TxAdmission
        .validateLocal(stx, None, genesis.header, blockchainReader.accountAt(genesis.header, _), _ => None)(using
          config.copy(minTip = 0)
        )
        .left
        .map(_.message)
        .map((sender, _) => PendingTransaction(SignedTransactionWithSender(stx, sender), 0L))

    /** [[admit]] for one submitted in its network form to a node that takes blob-carrying frame transactions (B-901).
      */
    def admitWithSidecar(stx: SignedTransaction, form: ByteString): Either[String, PendingTransaction] =
      BlobSidecar.fromNetworkForm(form.toArray).flatMap { sidecar =>
        TxAdmission
          .validateLocal(
            stx,
            Some(sidecar),
            genesis.header,
            blockchainReader.accountAt(genesis.header, _),
            _ => None,
            localBlobFrames = true
          )(using config.copy(minTip = 0))
          .left
          .map(_.message)
          .map((sender, _) => PendingTransaction(SignedTransactionWithSender(stx, sender), 0L))
      }

    /** The engine payload build on the genesis: the pool selection, then the lenient build. `forms`: the sidecars the
      * pool holds.
      */
    def buildPayload(pool: Seq[PendingTransaction], forms: Map[ByteString, ByteString] = Map.empty): Block =
      val (selected, _) =
        service.selectFromPool(PendingTransactionsResponse(pool, forms), genesis.header, Timestamp(BlockTs), Some(Nil))
      val attrs = PayloadAttributes(
        timestamp = BlockTs,
        prevRandao = zero32,
        suggestedFeeRecipient = Address(0),
        withdrawals = Some(Nil),
        parentBeaconBlockRoot = Some(zero32),
        slotNumber = Some(BigInt(1))
      )
      service
        .buildBlockOnParent(genesis, attrs, selected, ByteString.empty, genesis.header.gasLimit, strict = false)
        .fold(err => fail(s"build failed: $err"), _.block)

    /** The transactions `BlockPreparator.prepareBlock` keeps of `block`'s, on the genesis. */
    def prepare(block: Block): Seq[SignedTransaction] =
      mining.blockPreparator
        .prepareBlock(storagesInstance.storages.evmCodeStorage, block, genesis.header, None)
        .block
        .body
        .transactionList

    /** Block import, as the fixture replays run it. */
    def importBlock(block: Block): Either[String, Unit] =
      val weight = blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      blockExecution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true) match
        case (List(_), None)  => Right(())
        case (_, Some(error)) => Left(error.describe)
        case (other, None)    => Left(s"imported ${other.size} blocks of one")

    def bestHash: BlockHash = blockchainReader.getBestBlock.get.header.hash

  private def transferOf(
      key: org.bouncycastle.crypto.AsymmetricCipherKeyPair,
      chainId: BigInt,
      nonce: BigInt,
      tip: BigInt,
      value: BigInt = 1,
      maxFeePerGas: BigInt = 1000 * FrameTestTxs.Gwei
  ): SignedTransaction =
    SignedTransaction.sign(
      TransactionWithDynamicFee(
        chainId,
        nonce,
        tip,
        maxFeePerGas,
        GasAmount(21000),
        Some(Address(keyA)),
        value,
        ByteString.empty,
        Nil
      ),
      key,
      Some(chainId)
    )

  /** The sponsor sends away all but its transfer's fee reserve, and its tip cap is its fee cap, so it pays the whole
    * cap per gas used: what it keeps is at most the reserve for the gas the transfer does not use, far below one
    * sponsored `max_fee`. It pays the highest tip, so it runs first. The recipient exists and has no code, so the value
    * arrives for the intrinsic gas alone (a new account costs state gas the limit does not cover).
    */
  private def drain(chainId: BigInt): SignedTransaction =
    val feeCap = 1000 * FrameTestTxs.Gwei
    transferOf(keySponsor, chainId, 0, feeCap, Funded - 21000 * feeCap, feeCap)

  /** A frame transaction of `key`'s that the sponsor pays for (default code: `only_verify`, then `pay`). */
  private def sponsored(
      key: org.bouncycastle.crypto.AsymmetricCipherKeyPair,
      chainId: BigInt,
      tip: BigInt
  ): SignedTransaction =
    SignedTransaction(
      FrameTestTxs.signedBy(
        Seq(key, keySponsor),
        chainId,
        FrameTestTxs.onlyVerifyThenPay(Address(keySponsor)) :+ FrameTestTxs.call(),
        maxFee = BigInt(10).pow(18),
        tip = tip
      )
    )

  /** Pooled as the pool would hold it, without its admission: these prefixes are ones the pool simulates. What the
    * build is handed is the subject here, not whether the pool would hold these together: the ETH pool takes no other
    * transaction from a sender with a pooled frame transaction (`afterUntried` below is the builder's own guard).
    */
  private def pooled(stx: SignedTransaction, key: org.bouncycastle.crypto.AsymmetricCipherKeyPair): PendingTransaction =
    PendingTransaction(SignedTransactionWithSender(stx, Address(key)), 0L)

  "the lenient engine payload build with frame transactions in the pool" should {

    "build the payable, valid one, leave out the unpayable, the expired and the failing ones, and import" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val builder = new Node
      val chainId = builder.config.chainId.value
      val childBaseFee = BaseFeeCalculator.calcBaseFee(builder.genesis.header, builder.config)

      val a = SignedTransaction(
        FrameTestTxs.signed(keyA, chainId, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()), tip = 1)
      )
      val b =
        def build(maxFee: BigInt) =
          FrameTestTxs.signed(keyB, chainId, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()), maxFee = maxFee)
        // no blobs: the blob base fee plays no part
        SignedTransaction(build(FrameTransaction.requiredMaxFee(build(0), childBaseFee, 0) - 1))
      val c = SignedTransaction(
        FrameTestTxs.signed(
          keyC,
          chainId,
          Seq(FrameTestTxs.expiry(BlockTs / 2), FrameTestTxs.selfVerify(), FrameTestTxs.call()),
          tip = 10 * FrameTestTxs.Gwei
        )
      )
      val pool =
        Seq(a, b, c).map(stx => builder.admit(stx).fold(why => fail(s"${stx.hash.toHex} refused: $why"), identity))

      // (b) is admitted but cannot pay the child block; (c)'s deadline is before the built block's timestamp, so it
      // is left out at selection (B-904) and costs the build nothing; (d) fails in the block, after the sponsor's
      // own transfer has run
      val sweep = drain(chainId)
      val d = sponsored(keysFailing.head, chainId, tip = 5 * FrameTestTxs.Gwei)
      ProposerTxSelection.payable(b.tx, childBaseFee, Some(BigInt(1))) shouldBe false
      val all = pool ++ Seq(pooled(sweep, keySponsor), pooled(d, keysFailing.head))
      val (selected, _) =
        builder.service.selectFromPool(
          PendingTransactionsResponse(all),
          builder.genesis.header,
          Timestamp(BlockTs),
          Some(Nil)
        )
      selected.map(_.hash) shouldBe Seq(sweep.hash, d.hash, a.hash)
      // at a timestamp that is not past (c)'s deadline it is selected, first for its tip
      builder.service
        .selectFromPool(PendingTransactionsResponse(all), builder.genesis.header, Timestamp(BlockTs / 2), Some(Nil))
        ._1
        .map(_.hash) shouldBe Seq(sweep.hash, c.hash, d.hash, a.hash)

      val payload = builder.buildPayload(all)
      payload.body.transactionList.map(_.hash) shouldBe Seq(sweep.hash, a.hash)
      payload.header.gasUsed.value should be > BigInt(0)
      // the build told the pool that (d) went unpaid on the genesis and that the payload holds (a), said nothing of
      // (c), which it never tried, and changed nothing in the pool
      builder.poolProbe.expectMessage(FrameBuildUnpaid(d.payloadHash.value, builder.genesis.header.hash.value))
      builder.poolProbe.expectMessage(FrameBuildPaid(Set(a.payloadHash.value)))
      builder.poolProbe.expectNoMessage()

      val validator = new Node
      validator.genesis.header.hash shouldBe builder.genesis.header.hash
      validator.importBlock(payload) shouldBe Right(())
      validator.bestHash shouldBe payload.header.hash
    }

    // B-901: the pool takes one submitted to this node with its sidecar, so that it reaches this node's payloads. The
    // block counts its blobs, and the bundle the consensus client gets holds exactly the blobs the block names.
    "build a blob-carrying frame transaction admitted from this node, its blobs counted and bundled, and import" taggedAs (
      UnitTest,
      ConsensusTest,
      CryptoTest
    ) in {
      KzgTestSetup.ensureLoaded()
      val builder = new Node
      val chainId = builder.config.chainId.value
      def carrying(key: org.bouncycastle.crypto.AsymmetricCipherKeyPair, blobs: Seq[Array[Byte]], tip: BigInt) =
        val commitments = blobs.map(BlobSidecarFixtures.commitment)
        val stx = SignedTransaction(
          FrameTestTxs.signed(
            key,
            chainId,
            Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()),
            tip = tip,
            blobs = commitments.map(BlobSidecarFixtures.versionedHash).toList
          )
        )
        val form = BlobSidecarFixtures.v1Form(
          FrameTransaction.Type,
          blobs,
          commitments,
          blobs.flatMap(BlobSidecarFixtures.cellProofs)
        )
        (stx, form)
      val (two, formOfTwo) =
        carrying(keyA, Seq(BlobSidecarFixtures.blob(1), BlobSidecarFixtures.blob(2)), 3 * FrameTestTxs.Gwei)
      val (one, formOfOne) = carrying(keyB, Seq(BlobSidecarFixtures.blob(3)), 2 * FrameTestTxs.Gwei)
      val plain = SignedTransaction(
        FrameTestTxs.signed(keyC, chainId, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()), tip = 1)
      )
      val pool =
        Seq(builder.admitWithSidecar(two, formOfTwo), builder.admitWithSidecar(one, formOfOne), builder.admit(plain))
          .map(_.fold(why => fail(s"refused: $why"), identity))
      val forms = Map(two.hash.value -> formOfTwo, one.hash.value -> formOfOne)

      val payload = builder.buildPayload(pool, forms)
      payload.body.transactionList.map(_.hash) shouldBe Seq(two.hash, one.hash, plain.hash)
      payload.header.blobGasUsed shouldBe Some(BlobGasUtils.GAS_PER_BLOB * 3)

      // the bundle as the engine build makes it: each transaction's share, joined in the block's order
      val shares = pool.map(_.stx.tx).map(t => t.hash -> builder.service.blobsBundlePart(t, forms, true)).toMap
      val bundle = builder.service.blobsBundleOf(payload.body.transactionList, shares)
      bundle.blobs shouldBe Seq(1, 2, 3).map(i => ByteString(BlobSidecarFixtures.blob(i)))
      bundle.commitments.map(c => BlobSidecarFixtures.versionedHash(c.toArray).value) shouldBe
        payload.body.transactionList.flatMap(t => Transaction.blobVersionedHashes(t.tx).map(_.value))
      bundle.cellProofsPerBlob shouldBe
        Seq(1, 2, 3).map(i => BlobSidecarFixtures.cellProofs(BlobSidecarFixtures.blob(i)).map(ByteString(_)))

      // a pool that held one without its sidecar would not have it built
      builder.buildPayload(pool, forms - two.hash.value).body.transactionList.map(_.hash) shouldBe
        Seq(one.hash, plain.hash)

      val validator = new Node
      validator.importBlock(payload) shouldBe Right(())
      validator.bestHash shouldBe payload.header.hash
    }

    // B-891: the build drops a failed transaction and executes again, eight times; the ninth failure kept only what
    // ran before it. One block can make many pooled frame transactions invalid together, and nine of them ranked
    // first then emptied the payload of every valid transaction behind them.
    "keep the transactions that are not frame transactions when more frame transactions fail than it retries" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val builder = new Node
      val chainId = builder.config.chainId.value

      // the sponsor's transfer runs first and leaves it unable to pay; the ten frame transactions it sponsors pay the
      // next highest tips, so they run next and each fails. The last of them pays less than the others, so it is the
      // tenth: the one that goes untried
      val sweep = drain(chainId)
      val failing = keysFailing.zipWithIndex.map((key, i) =>
        sponsored(key, chainId, tip = (if i == keysFailing.size - 1 then 9 else 10) * FrameTestTxs.Gwei)
      )
      // the untried one's sender has a transfer at its next nonce, ranked before the other transfer: it cannot follow
      // the nonce the untried frame transaction leaves unused, and kept it would fail and cut the payload at itself
      val afterUntried = transferOf(keysFailing.last, chainId, 1, 8 * FrameTestTxs.Gwei)
      val transfer = transferOf(keyTransfer, chainId, 0, 5 * FrameTestTxs.Gwei)
      // a valid frame transaction behind them all: it goes untried in this build and stays in the pool
      val a = SignedTransaction(
        FrameTestTxs.signed(keyA, chainId, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()), tip = 1)
      )
      val pool = pooled(sweep, keySponsor) +: failing.zip(keysFailing).map(pooled) ++: Seq(
        pooled(afterUntried, keysFailing.last),
        pooled(transfer, keyTransfer),
        pooled(a, keyA)
      )
      val (selected, _) =
        builder.service.selectFromPool(
          PendingTransactionsResponse(pool),
          builder.genesis.header,
          Timestamp(BlockTs),
          Some(Nil)
        )
      selected.head.hash shouldBe sweep.hash
      selected.slice(1, 10).map(_.hash).toSet shouldBe failing.init.map(_.hash).toSet
      selected.drop(10).map(_.hash) shouldBe Seq(failing.last.hash, afterUntried.hash, transfer.hash, a.hash)

      val payload = builder.buildPayload(pool)
      payload.body.transactionList.map(_.hash) shouldBe Seq(sweep.hash, transfer.hash)
      // the nine that were tried went unpaid; the tenth and (a) were not tried, and nothing is said of them; the
      // tenth's sender's transfer is left out with it
      val unpaid = (1 to 9).map(_ => builder.poolProbe.expectMessageType[FrameBuildUnpaid])
      unpaid.map(_.parent).toSet shouldBe Set(builder.genesis.header.hash.value)
      unpaid.map(_.payload).toSet shouldBe selected.slice(1, 10).map(_.payloadHash.value).toSet
      builder.poolProbe.expectNoMessage()

      val validator = new Node
      validator.importBlock(payload) shouldBe Right(())
      validator.bestHash shouldBe payload.header.hash
    }

    "keep a frame transaction and leave out only a variant of it that shares its hash (B-1010)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val builder = new Node
      val chainId = builder.config.chainId.value
      val good = SignedTransaction(
        FrameTestTxs.signed(keyA, chainId, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()), tip = 1)
      )
      val tx = good.tx.asInstanceOf[FrameTransaction]
      val data = tx.frames.head.data.toArray
      data(data.length - 10) = (data(data.length - 10) ^ 1).toByte
      val variant = SignedTransaction(
        tx.copy(frames = tx.frames.updated(0, tx.frames.head.copy(data = ByteString(data))))
      )
      variant.hash shouldBe good.hash

      // the lenient payload build
      val payload = builder.buildPayload(Seq(pooled(good, keyA), pooled(variant, keyA)))
      payload.body.transactionList shouldBe Seq(good)
      // and BlockPreparator.prepareBlock, which the miner calls
      val prepared = builder.prepare(payload.copy(body = payload.body.copy(transactionList = Seq(good, variant))))
      prepared shouldBe Seq(good)
    }
  }
