package com.chipprbots.ethereum.ledger

import java.security.MessageDigest

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockExecution.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Config.SyncConfig
import com.chipprbots.ethereum.vm.BlockAccessRecorder

/** EIP-8483 (spec 033 FR-019, T020), execution-layer half: the two checked end-of-block system calls at Bogotá.
  *
  * The reference is execution-specs `forks/bogota/fork.py` `process_general_purpose_requests` at the hegota-devnet-0
  * commit (58942c65): after the EIP-8282 builder exit call, `process_checked_system_transaction` to
  * `VALIDATOR_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS` and then `BUILDER_PQ_REGISTRATION_REQUEST_PREDEPLOY_ADDRESS`;
  * a non-empty return becomes `0x05 || data` / `0x06 || data`; no code, or a failed call, makes the block invalid.
  *
  * The queue contracts here are stubs that return one marker byte (or nothing, or revert), so the ORDER and the TYPE of
  * every request is visible without the real queues' storage layouts; the real 8483 bytecode is exercised by the
  * execution-specs fixtures (`EestFixtureCorpusSpec`, for_bogota/bogota/eip8483_pq_material_registration).
  */
// scalastyle:off magic.number
class Eip8483PqRegistrationRequestsSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  /** Bogotá at 400, on the Amsterdam fixture schedule (Amsterdam 360). */
  private val BogotaTs: Long = 400L

  private val bogotaConfig: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(BogotaTs)))

  private val DefaultValidatorPq = Address("0x0000A087e18201ADFAb5f03b33Cb571F7E158344")
  private val DefaultBuilderPq = Address("0x00001d225e8c1148b8f9C412a514727f9808ee20")

  private class Chain(config: BlockchainConfig) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = config

    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, SyncConfig(Config.config))

    override lazy val blockValidation: BlockValidation = new BlockValidation(
      mining.withValidators(com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed),
      blockchainReader,
      blockQueue
    )

    lazy val exec: BlockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )

    val emptyWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

  // ---- Stub contracts ----

  /** MSTORE8(0, marker), RETURN(0, 1): one byte of return data. */
  private def returnsMarker(marker: Int): ByteString =
    ByteString(Hex.decode(f"60$marker%02x60005360016000f3"))

  /** STOP: an empty queue. */
  private val ReturnsNothing = ByteString(Hex.decode("00"))

  /** REVERT(0, 0): a failed system call. */
  private val Reverts = ByteString(Hex.decode("60006000fd"))

  private def predeploy(world: InMemoryWorldStateProxy, address: Address, code: ByteString): InMemoryWorldStateProxy =
    world
      .saveAccount(address, Account(nonce = UInt256(0), balance = UInt256(0), codeHash = CodeHash(kec256(code))))
      .saveCode(address, code)

  /** The four Amsterdam queues, each returning its own type byte as a marker (0xa1..0xa4). */
  private def amsterdamQueues(world: InMemoryWorldStateProxy): InMemoryWorldStateProxy =
    Seq(
      WithdrawalQueueAddress -> returnsMarker(0xa1),
      ConsolidationQueueAddress -> returnsMarker(0xa2),
      BuilderDepositQueueAddress -> returnsMarker(0xa3),
      BuilderExitQueueAddress -> returnsMarker(0xa4)
    ).foldLeft(world) { case (w, (a, c)) => predeploy(w, a, c) }

  private def withPq(
      world: InMemoryWorldStateProxy,
      validatorCode: ByteString = returnsMarker(0xa5),
      builderCode: ByteString = returnsMarker(0xa6),
      validator: Address = DefaultValidatorPq,
      builder: Address = DefaultBuilderPq
  ): InMemoryWorldStateProxy =
    predeploy(predeploy(world, validator, validatorCode), builder, builderCode)

  private def blockAt(timestamp: Long): Block = Block(amsterdamHeader(46, timestamp), BlockBody(Nil, Nil))

  private def bytes(hex: String): ByteString = ByteString(Hex.decode(hex))

  /** Import's request phase on `world`: the empty-code check, then the checked calls with a block-access recorder. */
  private def requestPhase(
      chain: Chain,
      block: Block,
      world: InMemoryWorldStateProxy
  ): (
      Either[BlockExecutionError, Unit],
      Either[String, (InMemoryWorldStateProxy, Seq[ByteString])],
      BlockAccessRecorder
  ) =
    given BlockchainConfig = chain.blockchainConfig
    val recorder = new BlockAccessRecorder
    val present = chain.exec.requireRequestPredeploysPresent(block, world)
    val calls = chain.exec.processPragueSystemCallsChecked(block, world, Some(recorder))
    (present, calls, recorder)

  // ---- The target list ----

  "systemCallTargets at Bogota" should "append the validator (0x05) and builder (0x06) PQ registration contracts after the EIP-8282 pair" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = bogotaConfig
    BlockExecution.systemCallTargets(Timestamp(BogotaTs)) shouldBe Seq(
      (WithdrawalQueueAddress, 0x01),
      (ConsolidationQueueAddress, 0x02),
      (BuilderDepositQueueAddress, 0x03),
      (BuilderExitQueueAddress, 0x04),
      (DefaultValidatorPq, 0x05),
      (DefaultBuilderPq, 0x06)
    )
    ValidatorPqRegistrationAddress shouldBe DefaultValidatorPq
    BuilderPqRegistrationAddress shouldBe DefaultBuilderPq
  }

  it should "add nothing at Amsterdam, before Bogota or on a chain that schedules no Bogota" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val amsterdamFour = Seq(0x01, 0x02, 0x03, 0x04)
    BlockExecution.systemCallTargets(Timestamp(BogotaTs - 1))(using bogotaConfig).map(_._2) shouldBe amsterdamFour
    BlockExecution.systemCallTargets(Timestamp(BogotaTs))(using amsterdamConfig).map(_._2) shouldBe amsterdamFour
    BlockExecution.systemCallTargets(Timestamp(10_000L))(using amsterdamConfig).map(_._2) shouldBe amsterdamFour
    bogotaConfig.isEip8483Active(Timestamp(BogotaTs - 1)) shouldBe false
    bogotaConfig.isEip8483Active(Timestamp(BogotaTs)) shouldBe true
    amsterdamConfig.isEip8483Active(Timestamp(Long.MaxValue)) shouldBe false
  }

  it should "call the chain's own addresses when the chain conf overrides them" taggedAs (UnitTest, ConsensusTest) in {
    val validator = Address("0x00000000000000000000000000000000000a8483")
    val builder = Address("0x00000000000000000000000000000000000b8483")
    given BlockchainConfig =
      bogotaConfig.copy(validatorPqRegistrationAddress = Some(validator), builderPqRegistrationAddress = Some(builder))
    BlockExecution.systemCallTargets(Timestamp(BogotaTs)).drop(4) shouldBe Seq((validator, 0x05), (builder, 0x06))
  }

  // ---- The chain conf keys ----

  private lazy val sepoliaRaw =
    ConfigFactory
      .parseResources("conf/base/blockchains.conf")
      .atPath("fukuii")
      .resolve()
      .getConfig(
        "fukuii.blockchains.sepolia"
      )

  "The EIP-8483 chain conf keys" should "be absent on a shipped chain, so the defaults apply" taggedAs UnitTest in {
    val sepolia = BlockchainConfig.fromRawConfig(sepoliaRaw)
    sepolia.validatorPqRegistrationAddress shouldBe None
    sepolia.builderPqRegistrationAddress shouldBe None
    BlockExecution.validatorPqRegistrationAddressFor(sepolia) shouldBe DefaultValidatorPq
    BlockExecution.builderPqRegistrationAddressFor(sepolia) shouldBe DefaultBuilderPq
  }

  it should "be read when declared" taggedAs UnitTest in {
    val raw = sepoliaRaw
      .withValue(
        "validator-pq-registration-request-predeploy-address",
        ConfigValueFactory.fromAnyRef("0x00000000000000000000000000000000000a8483")
      )
      .withValue(
        "builder-pq-registration-request-predeploy-address",
        ConfigValueFactory.fromAnyRef("0X00000000000000000000000000000000000B8483")
      )
    val config = BlockchainConfig.fromRawConfig(raw)
    config.validatorPqRegistrationAddress shouldBe Some(Address("0x00000000000000000000000000000000000a8483"))
    config.builderPqRegistrationAddress shouldBe Some(Address("0x00000000000000000000000000000000000b8483"))
  }

  it should "refuse to load a declared value that is not a 20-byte address" taggedAs UnitTest in {
    Seq("0x1234", "not-an-address", "0x" + "zz" * 20).foreach { bad =>
      val raw = sepoliaRaw.withValue(
        "builder-pq-registration-request-predeploy-address",
        ConfigValueFactory.fromAnyRef(bad)
      )
      val thrown = the[IllegalArgumentException] thrownBy BlockchainConfig.fromRawConfig(raw)
      thrown.getMessage should include("builder-pq-registration-request-predeploy-address")
    }
  }

  // ---- Block execution ----

  "The request phase of a Bogota block" should "call all six contracts in type order and emit 0x05 and 0x06 last" taggedAs (
    UnitTest,
    StateTest,
    ConsensusTest
  ) in {
    val chain = new Chain(bogotaConfig)
    val (present, calls, recorder) = requestPhase(chain, blockAt(460), withPq(amsterdamQueues(chain.emptyWorld)))
    present shouldBe Right(())
    val (_, requests) = calls.fold(e => fail(e), identity)
    requests shouldBe Seq(bytes("01a1"), bytes("02a2"), bytes("03a3"), bytes("04a4"), bytes("05a5"), bytes("06a6"))
    // EIP-7928: both checked calls read their target, so both contracts are in the block access list.
    (recorder.addresses should contain).allOf(DefaultValidatorPq, DefaultBuilderPq)
  }

  it should "fold the six requests into requestsHash in ascending type order" taggedAs (UnitTest, ConsensusTest) in {
    val chain = new Chain(bogotaConfig)
    val (_, calls, _) = requestPhase(chain, blockAt(460), withPq(amsterdamQueues(chain.emptyWorld)))
    val (_, requests) = calls.fold(e => fail(e), identity)
    // execution-specs requests.py compute_requests_hash: sha256(sha256(r_0) ++ ... ++ sha256(r_n)).
    def sha256(b: Array[Byte]): Array[Byte] = MessageDigest.getInstance("SHA-256").digest(b)
    val expected =
      sha256(Seq("01a1", "02a2", "03a3", "04a4", "05a5", "06a6").flatMap(r => sha256(Hex.decode(r))).toArray)
    Hex.toHexString(BlockExecution.computeRequestsHash(requests).toArray) shouldBe Hex.toHexString(expected)
    // Moving the PQ pair anywhere else changes the commitment.
    val reordered = requests.takeRight(2) ++ requests.dropRight(2)
    BlockExecution.computeRequestsHash(reordered) should not be BlockExecution.computeRequestsHash(requests)
  }

  it should "add no request for a PQ contract that returns nothing, and still call it" taggedAs (
    UnitTest,
    StateTest,
    ConsensusTest
  ) in {
    val chain = new Chain(bogotaConfig)
    val world = withPq(amsterdamQueues(chain.emptyWorld), validatorCode = ReturnsNothing, builderCode = ReturnsNothing)
    val (present, calls, recorder) = requestPhase(chain, blockAt(460), world)
    present shouldBe Right(())
    calls.fold(e => fail(e), identity)._2.map(_.head.toInt) shouldBe Seq(0x01, 0x02, 0x03, 0x04)
    (recorder.addresses should contain).allOf(DefaultValidatorPq, DefaultBuilderPq)
  }

  it should "be invalid when either PQ registration contract has no code" taggedAs (
    UnitTest,
    StateTest,
    ConsensusTest
  ) in {
    val chain = new Chain(bogotaConfig)
    given BlockchainConfig = chain.blockchainConfig
    val noValidator = predeploy(amsterdamQueues(chain.emptyWorld), DefaultBuilderPq, returnsMarker(0xa6))
    val noBuilder = predeploy(amsterdamQueues(chain.emptyWorld), DefaultValidatorPq, returnsMarker(0xa5))
    Seq(noValidator -> DefaultValidatorPq, noBuilder -> DefaultBuilderPq).foreach { (world, missing) =>
      chain.exec.requireRequestPredeploysPresent(blockAt(460), world) match
        case Left(BlockExecutionError.ValidationAfterExecError(reason)) =>
          reason should include("SYSTEM_CONTRACT_EMPTY")
          reason should include(missing.toString)
        case other => fail(s"expected SYSTEM_CONTRACT_EMPTY for $missing, got $other")
    }
  }

  it should "be invalid when either PQ registration call fails" taggedAs (UnitTest, StateTest, ConsensusTest) in {
    val chain = new Chain(bogotaConfig)
    Seq(
      withPq(amsterdamQueues(chain.emptyWorld), validatorCode = Reverts) -> DefaultValidatorPq,
      withPq(amsterdamQueues(chain.emptyWorld), builderCode = Reverts) -> DefaultBuilderPq
    ).foreach { (world, failing) =>
      val (_, calls, _) = requestPhase(chain, blockAt(460), world)
      calls match
        case Left(reason) =>
          reason should include("SYSTEM_CONTRACT_CALL_FAILED")
          reason should include(failing.toString)
        case Right(other) => fail(s"expected the block to be invalid, got requests ${other._2}")
    }
  }

  "The request phase of an Amsterdam block" should "neither require nor call the PQ registration contracts" taggedAs (
    UnitTest,
    StateTest,
    ConsensusTest
  ) in {
    // Bogotá scheduled, block before it; and a chain with no Bogotá at all. The contracts are deployed (so a call would
    // show), and also absent (so a requirement would show).
    Seq(bogotaConfig -> 380L, amsterdamConfig -> 460L).foreach { (config, ts) =>
      val chain = new Chain(config)
      val (_, calls, recorder) = requestPhase(chain, blockAt(ts), withPq(amsterdamQueues(chain.emptyWorld)))
      calls.fold(e => fail(e), identity)._2.map(_.head.toInt) shouldBe Seq(0x01, 0x02, 0x03, 0x04)
      recorder.addresses should contain noneOf (DefaultValidatorPq, DefaultBuilderPq)
      val (present, _, _) = requestPhase(chain, blockAt(ts), amsterdamQueues(chain.emptyWorld))
      present shouldBe Right(())
    }
  }

  // ---- Deposits (EIP-6110) out of frame transactions ----

  /** A canonical 576-byte `DepositEvent` payload whose five fields are filled with `fill`. */
  private def depositEventData(fill: Byte): ByteString =
    def word(n: Int): Array[Byte] = BigInt(n).toByteArray.reverse.padTo(32, 0.toByte).reverse.takeRight(32)
    def field(size: Int): Array[Byte] =
      word(size) ++ Array.fill(size)(fill) ++ Array.fill((32 - size % 32) % 32)(0.toByte)
    ByteString(
      Seq(160, 256, 320, 384, 512).flatMap(word).toArray ++
        field(48) ++ field(32) ++ field(8) ++ field(96) ++ field(8)
    )

  "Deposit requests at Bogota" should "be read out of a frame transaction's frames, in frame order" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = bogotaConfig
    def depositLog(fill: Byte) =
      TxLogEntry(depositContractFor(bogotaConfig), Seq(DepositEventSignature), depositEventData(fill))
    val receipt = FrameTxReceipt(
      cumulativeGasUsed = 0,
      payer = Address(1),
      frames = Vector(
        FrameReceipt(FrameReceipt.Success, 0, 0, Seq(depositLog(1))),
        FrameReceipt(FrameReceipt.Failure, 0, 0, Nil),
        FrameReceipt(FrameReceipt.Success, 0, 0, Seq(depositLog(2)))
      )
    )
    val one = extractDepositData(depositEventData(1)).fold(e => fail(e), identity)
    val two = extractDepositData(depositEventData(2)).fold(e => fail(e), identity)
    one.length shouldBe 192
    BlockExecution.depositRequests(Seq(receipt)) shouldBe Right(
      Some(ByteString(Array(DepositRequestType.toByte)) ++ one ++ two)
    )
  }
