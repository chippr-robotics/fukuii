package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-8151 (ETH Bogotá) at EIPs fd8ac9a1: ECRECOVER restricted by the recovered account's code, vouching per EIP-8565
  * (the VOUCH instruction, whose own semantics are in `Eip8565VouchSpec`). Base 2,800 (PR-12854: 3,000 - 2 *
  * WARM_ACCESS); on a successful recovery COLD_ACCOUNT_ACCESS (3,000 at EIP-8038) or WARM_ACCESS (100), plus
  * WARM_ACCESS for the code read, so 5,900 cold and 3,000 warm in all.
  *
  * The known answer for the vouch key comes from an independent Keccak-256 (a stand-alone Python implementation checked
  * against keccak256("")), not from fukuii's `kec256`.
  */
// scalastyle:off magic.number
class Eip8151EcRecoverSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(50, 500)
  private val amsterdamOnlyHeader: BlockHeader = amsterdamHeader(50, 380)
  private def evm(header: BlockHeader): EvmConfig =
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota)

  private val Caller = Address(0xca11)

  private val keyPair = keyPairFromPrvKey(BigInt(0x8151))
  private val Signer: Address = Address(keyPair)
  private val messageHash: ByteString = kec256(ByteString("EIP-8151 unit test".getBytes("UTF-8")))
  private val signature: ECDSASignature = ECDSASignature.sign(messageHash.toArray, keyPair)
  private def word(n: BigInt): ByteString = UInt256(n).bytes
  private val input: ByteString = messageHash ++ word(signature.v) ++ word(signature.r) ++ word(signature.s)
  private val badV: ByteString = messageHash ++ word(29) ++ word(signature.r) ++ word(signature.s)
  private val SignerWord: ByteString = ByteString(new Array[Byte](12)) ++ Signer.bytes

  private val ContractCode = ByteString(Hex.decode("5f5ffd"))
  private val Delegation = SetCodeTransaction.addressToDelegation(Address(0xde1e))
  private val DisabledIndicator = ByteString(Hex.decode("ef0101")) ++ Address(0xde1e).bytes

  private def run(
      header: BlockHeader,
      code: Option[ByteString] = None,
      warm: Set[Address] = Set.empty,
      vouch: Map[(Address, StorageKey), BigInt] = Map.empty,
      transient: Map[(Address, StorageKey), BigInt] = Map.empty,
      gas: BigInt = 100_000,
      data: ByteString = input,
      recorder: Option[BlockAccessRecorder] = None,
      callDepth: Int = 1
  ): ProgramResult[MockWorldState, MockStorage] =
    val base = MockWorldState().saveAccount(Caller, Account(nonce = 1))
    val world = code.fold(base)(c => base.saveAccount(Signer, Account(nonce = 1)).saveCode(Signer, c))
    PrecompiledContracts.run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Caller,
        originAddr = Caller,
        recipientAddr = Some(PrecompiledContracts.EcDsaRecAddr),
        gasPrice = 1,
        startGas = gas,
        inputData = data,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = header,
        callDepth = callDepth,
        world = world,
        initialAddressesToDelete = Set(),
        evmConfig = evm(header),
        originalWorld = world,
        warmAddresses = warm,
        warmStorage = Set.empty,
        transientStorage = transient,
        vouchStorage = vouch,
        accessRecorder = recorder
      )
    )

  "The Bogotá overlay" should "turn EIP-8151 on, and nothing earlier has it" taggedAs (UnitTest, ConsensusTest) in {
    evm(bogotaHeader).eip8151Enabled shouldBe true
    evm(amsterdamOnlyHeader).eip8151Enabled shouldBe false
  }

  "The vouch key" should "be keccak256(hash ++ v ++ r ++ s) over the words recovery read, with no prefix" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val words = ByteString(Array.fill[Byte](32)(0xaa.toByte)) ++ word(27) ++ word(1) ++ word(2)
    val expected = StorageKey(BigInt("361895ede363d4b76e0b06f71b1f836dae8a7a89de9229ae547d82ed1ac34da2", 16))
    PrecompiledContracts.EllipticCurveRecovery.vouchKey(words) shouldBe expected
    // Longer call data is truncated to the four words; shorter is zero-padded (EELS `buffer_read`).
    PrecompiledContracts.EllipticCurveRecovery.vouchKey(words ++ ByteString(1, 2, 3)) shouldBe expected
    PrecompiledContracts.EllipticCurveRecovery.vouchKey(words.take(97)) shouldBe
      PrecompiledContracts.EllipticCurveRecovery.vouchKey(words.take(97) ++ ByteString(new Array[Byte](31)))
  }

  "ECRECOVER at Bogotá" should "charge 5,900 for a cold signer and 3,000 for a warm one, and warm it" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val cold = run(bogotaHeader)
    cold.error shouldBe None
    cold.returnData shouldBe SignerWord
    (100_000 - cold.gasRemaining) shouldBe 5900
    cold.accessedAddresses should contain(Signer)

    val warm = run(bogotaHeader, warm = Set(Signer))
    warm.error shouldBe None
    warm.returnData shouldBe SignerWord
    (100_000 - warm.gasRemaining) shouldBe 3000
  }

  it should "run out of gas one short of either charge, warming and recording nothing" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val exact = run(bogotaHeader, gas = 5900)
    (exact.error, exact.gasRemaining, exact.returnData) shouldBe (None, BigInt(0), SignerWord)

    val recorder = new BlockAccessRecorder
    val short = run(bogotaHeader, gas = 5899, recorder = Some(recorder))
    (short.error, short.gasRemaining, short.returnData) shouldBe (Some(OutOfGas), BigInt(0), ByteString.empty)
    short.accessedAddresses should not contain Signer
    recorder.isEmpty shouldBe true

    run(bogotaHeader, gas = 2799).error shouldBe Some(OutOfGas)
  }

  it should "charge only 2,800 for a failed recovery, and read no account" taggedAs (VMTest, ConsensusTest) in {
    val recorder = new BlockAccessRecorder
    val failed = run(bogotaHeader, data = badV, gas = 2800, recorder = Some(recorder))
    (failed.error, failed.gasRemaining, failed.returnData) shouldBe (None, BigInt(0), ByteString.empty)
    recorder.isEmpty shouldBe true
  }

  it should "record the recovered signer in the block access list, whatever its code" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    for code <- Seq(None, Some(ContractCode)) do
      val recorder = new BlockAccessRecorder
      run(bogotaHeader, code = code, recorder = Some(recorder)).error shouldBe None
      recorder.addresses.toSet shouldBe Set(Signer)
      recorder.slots shouldBe empty
  }

  it should "return the signer for empty code or an exact 0xef0100 indicator, and empty output otherwise" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    run(bogotaHeader, code = Some(Delegation)).returnData shouldBe SignerWord
    for rejected <- Seq(ContractCode, DisabledIndicator, Delegation ++ ByteString(0), Delegation.dropRight(1)) do
      val r = run(bogotaHeader, code = Some(rejected))
      (r.error, r.returnData) shouldBe (None, ByteString.empty)
      // A rejection does not waive the code check.
      (100_000 - r.gasRemaining) shouldBe 5900
  }

  it should "return a rejected signer that vouches for exactly this input, for no extra gas" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val key = PrecompiledContracts.EllipticCurveRecovery.vouchKey(input)
    val vouched = run(bogotaHeader, code = Some(ContractCode), vouch = Map((Signer, key) -> BigInt(1)))
    (vouched.error, vouched.returnData, 100_000 - vouched.gasRemaining) shouldBe (None, SignerWord, BigInt(5900))

    // A zero value, another account's vouch or another input's key is no vouch.
    val misses = Seq(
      Map((Signer, key) -> BigInt(0)),
      Map((Caller, key) -> BigInt(1)),
      Map((Signer, PrecompiledContracts.EllipticCurveRecovery.vouchKey(badV)) -> BigInt(1))
    )
    for vouch <- misses do
      run(bogotaHeader, code = Some(ContractCode), vouch = vouch).returnData shouldBe ByteString.empty
  }

  it should "read no transient storage: the TSTORE vouch of EIP-8151, prefixed or not, no longer applies" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val key = PrecompiledContracts.EllipticCurveRecovery.vouchKey(input)
    val prefixed = StorageKey(
      BigInt(1, kec256(kec256(ByteString("EIP-8151 vouch".getBytes("UTF-8"))) ++ input).toArray)
    )
    for slot <- Seq(key, prefixed) do
      run(bogotaHeader, code = Some(ContractCode), transient = Map((Signer, slot) -> BigInt(1))).returnData shouldBe
        ByteString.empty
  }

  it should "warm a top-level call's ORIGIN and precompiles as a code frame would" taggedAs (VMTest, ConsensusTest) in {
    // callDepth 0: the warm set the caller hands down holds only the access list; the frame adds the rest.
    val asOrigin = PrecompiledContracts.run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Signer,
        originAddr = Signer,
        recipientAddr = Some(PrecompiledContracts.EcDsaRecAddr),
        gasPrice = 1,
        startGas = 100_000,
        inputData = input,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = bogotaHeader,
        callDepth = 0,
        world = MockWorldState(),
        initialAddressesToDelete = Set(),
        evmConfig = evm(bogotaHeader),
        originalWorld = MockWorldState(),
        warmAddresses = Set.empty,
        warmStorage = Set.empty
      )
    )
    (asOrigin.returnData, 100_000 - asOrigin.gasRemaining) shouldBe (SignerWord, BigInt(3000))
  }

  "ECRECOVER at Amsterdam" should "be unchanged: 3,000, the signer whatever its code, no access" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val recorder = new BlockAccessRecorder
    val r = run(amsterdamOnlyHeader, code = Some(ContractCode), recorder = Some(recorder))
    (r.error, r.returnData, 100_000 - r.gasRemaining) shouldBe (None, SignerWord, BigInt(3000))
    r.accessedAddresses shouldBe empty
    recorder.isEmpty shouldBe true
    run(amsterdamOnlyHeader, gas = 3000).returnData shouldBe SignerWord
    // The base is 3,000 before Bogotá and 2,800 from it; a failed recovery pays the base alone.
    (100_000 - run(amsterdamOnlyHeader, data = badV).gasRemaining) shouldBe 3000
    (100_000 - run(bogotaHeader, data = badV).gasRemaining) shouldBe 2800
    run(amsterdamOnlyHeader, gas = 2999, data = badV).error shouldBe Some(OutOfGas)
    run(bogotaHeader, gas = 2800, data = badV).error shouldBe None
  }
