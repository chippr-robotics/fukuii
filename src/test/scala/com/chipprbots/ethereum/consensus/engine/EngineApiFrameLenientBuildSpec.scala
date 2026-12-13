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
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.Block.toBlock
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.FrameTestTxs
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 033 T007 P3 (review W3): the LENIENT engine payload build (`buildBlockOnParent(strict = false)`, what
  * engine_forkchoiceUpdated runs: retry, skip, prune) with frame transactions in the pool.
  * [[EngineApiFramePoolBuildSpec]] builds strictly, so it never reaches that path.
  *
  * The chain is a vendored tests-hegota-devnet@v0.1.0 Bogotá genesis (`eest-regression/bogota-frame-pool.json`, its
  * system contracts and the canonical expiry verifier), with three senders of this spec's own funded in it. The pool
  * holds, each admitted by the pool's local rules at the genesis (`TxAdmission.validateLocal`):
  *   - (a) a self-relay frame transaction the pool evaluates directly (secp256k1 proof, `self_verify`, a SENDER call);
  *   - (b) the same shape, whose `max_fee` is one wei under `required_max_fee` at the child block's base fee: the pool
  *     does not price it against a block, so it admits it; the proposer's selection must leave it out (review W1);
  *   - (c) one with an expiry verifier frame whose deadline is after the head's timestamp and before the built block's,
  *     so the pool admits it and its execution in the block fails; it pays the highest tip, so it runs first and the
  *     build must drop it and prune by the frame rule (review W2) before building again.
  *
  * The payload must hold (a) alone and be IMPORTED by a second node that shares nothing with the builder. Since slice
  * P6 the build tells the pool which frame transaction it found unpaid ((c), whose frames make it invalid in the
  * block), and on which parent (`PendingTransactionsManager.FrameBuildUnpaid`), and which frame transactions the
  * payload holds ((a): `FrameBuildPaid`), so the pool can bound the consecutive unpaid attempts.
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
    import env.{blockQueue, blockchain, blockchainReader, blockchainWriter, mining, storagesInstance}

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
      }.toMap ++ (Seq(keyA, keyB, keyC, keyTransfer) ++ keysFailing).map(key =>
        Hex.toHexString(Address(key).bytes.toArray) ->
          GenesisAccount(None, UInt256(BigInt(10).pow(21)), None, Some(UInt256.Zero), None)
      )
      new GenesisDataLoader(
        blockchainReader,
        blockchainWriter,
        storagesInstance.storages.evmCodeStorage,
        storagesInstance.storages.stateStorage
      ).loadGenesisData(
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
      ).get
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
      Some(poolProbe.ref)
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

    /** The engine payload build on the genesis: the pool selection, then the lenient build. */
    def buildPayload(pool: Seq[PendingTransaction]): Block =
      val (selected, _) =
        service.selectFromPool(PendingTransactionsResponse(pool), genesis.header, Timestamp(BlockTs), Some(Nil))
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

    /** Block import, as the fixture replays run it. */
    def importBlock(block: Block): Either[String, Unit] =
      val weight = blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      blockExecution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true) match
        case (List(_), None)  => Right(())
        case (_, Some(error)) => Left(error.describe)
        case (other, None)    => Left(s"imported ${other.size} blocks of one")

    def bestHash: BlockHash = blockchainReader.getBestBlock.get.header.hash

  "the lenient engine payload build with frame transactions in the pool" should {

    "build the payable, valid one alone, leave out the unpayable and the failing ones, and import" taggedAs (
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

      // (b) is admitted but cannot pay the child block, (c) runs first and fails at inclusion
      ProposerTxSelection.payable(b.tx, childBaseFee, Some(BigInt(1))) shouldBe false
      val (selected, _) =
        builder.service.selectFromPool(
          PendingTransactionsResponse(pool),
          builder.genesis.header,
          Timestamp(BlockTs),
          Some(Nil)
        )
      selected.map(_.hash) shouldBe Seq(c.hash, a.hash)

      val payload = builder.buildPayload(pool)
      payload.body.transactionList.map(_.hash) shouldBe Seq(a.hash)
      payload.header.gasUsed.value should be > BigInt(0)
      // the build told the pool that (c) went unpaid on the genesis and that the payload holds (a), and changed
      // nothing in it
      builder.poolProbe.expectMessage(FrameBuildUnpaid(c.hash.value, builder.genesis.header.hash.value))
      builder.poolProbe.expectMessage(FrameBuildPaid(Set(a.hash.value)))
      builder.poolProbe.expectNoMessage()

      val validator = new Node
      validator.genesis.header.hash shouldBe builder.genesis.header.hash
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

      // ten frame transactions whose deadline passes between the head and the built block: admitted, and each fails
      // at inclusion; they pay the highest tips, so they run first
      // the last of them pays less than the others, so it is the tenth: the one that goes untried
      val failing = keysFailing.zipWithIndex.map((key, i) =>
        SignedTransaction(
          FrameTestTxs.signed(
            key,
            chainId,
            Seq(FrameTestTxs.expiry(BlockTs / 2), FrameTestTxs.selfVerify(), FrameTestTxs.call()),
            tip = (if i == keysFailing.size - 1 then 9 else 10) * FrameTestTxs.Gwei
          )
        )
      )
      // the untried one's sender has a transfer at its next nonce, ranked before the other transfer: it cannot follow
      // the nonce the untried frame transaction leaves unused, and kept it would fail and cut the payload at itself
      val afterUntried = SignedTransaction.sign(
        TransactionWithDynamicFee(
          chainId,
          1,
          8 * FrameTestTxs.Gwei,
          FrameTestTxs.Gwei * 1_000_000,
          GasAmount(21000),
          Some(Address(0x42)),
          1,
          ByteString.empty,
          Nil
        ),
        keysFailing.last,
        Some(chainId)
      )
      val transfer = SignedTransaction.sign(
        TransactionWithDynamicFee(
          chainId,
          0,
          5 * FrameTestTxs.Gwei,
          FrameTestTxs.Gwei * 1_000_000,
          GasAmount(21000),
          Some(Address(0x42)),
          1,
          ByteString.empty,
          Nil
        ),
        keyTransfer,
        Some(chainId)
      )
      // a valid frame transaction behind them all: it goes untried in this build and stays in the pool
      val a = SignedTransaction(
        FrameTestTxs.signed(keyA, chainId, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()), tip = 1)
      )
      val pool = (failing ++ Seq(afterUntried, transfer, a)).map(stx =>
        builder.admit(stx).fold(why => fail(s"${stx.hash.toHex} refused: $why"), identity)
      )
      val (selected, _) =
        builder.service.selectFromPool(
          PendingTransactionsResponse(pool),
          builder.genesis.header,
          Timestamp(BlockTs),
          Some(Nil)
        )
      selected.take(9).map(_.hash).toSet shouldBe failing.init.map(_.hash).toSet
      selected.drop(9).map(_.hash) shouldBe Seq(failing.last.hash, afterUntried.hash, transfer.hash, a.hash)

      val payload = builder.buildPayload(pool)
      payload.body.transactionList.map(_.hash) shouldBe Seq(transfer.hash)
      // the nine that were tried went unpaid; the tenth and (a) were not tried, and nothing is said of them; the
      // tenth's sender's transfer is left out with it
      val unpaid = (1 to 9).map(_ => builder.poolProbe.expectMessageType[FrameBuildUnpaid])
      unpaid.map(_.parent).toSet shouldBe Set(builder.genesis.header.hash.value)
      unpaid.map(_.hash).toSet shouldBe selected.take(9).map(_.hash.value).toSet
      builder.poolProbe.expectNoMessage()

      val validator = new Node
      validator.importBlock(payload) shouldBe Right(())
      validator.bestHash shouldBe payload.header.hash
    }
  }
