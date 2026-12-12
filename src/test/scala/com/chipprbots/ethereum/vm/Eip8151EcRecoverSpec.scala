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

/** EIP-8151 (ETH Bogotá): ECRECOVER restricted by the recovered account's code, with vouching. The figures are EELS
  * `forks/bogota/vm/precompiled_contracts/ecrecover.py` at devnets/hegota/0 (58942c65): 3,000 base; on a successful
  * recovery COLD_ACCOUNT_ACCESS (3,000 at EIP-8038) or WARM_ACCESS (100), plus WARM_ACCESS for the code read, so 6,100
  * cold and 3,200 warm in all.
  *
  * The known answers for the vouch prefix and slot come from an independent Keccak-256 (a stand-alone Python
  * implementation checked against keccak256("") and against the EIP's stated VOUCH_PREFIX), not from fukuii's `kec256`.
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
        accessRecorder = recorder
      )
    )

  "The Bogotá overlay" should "turn EIP-8151 on, and nothing earlier has it" taggedAs (UnitTest, ConsensusTest) in {
    evm(bogotaHeader).eip8151Enabled shouldBe true
    evm(amsterdamOnlyHeader).eip8151Enabled shouldBe false
  }

  "VOUCH_PREFIX" should "be keccak256(\"EIP-8151 vouch\"), the EIP's constant" taggedAs (UnitTest, ConsensusTest) in {
    Hex.toHexString(PrecompiledContracts.EllipticCurveRecovery.VouchPrefix.toArray) shouldBe
      "0a49df071b52ad385cf3b868cfb9a22dcb15cf05316eb181a1c94a3b7ef68e19"
  }

  "The vouch slot" should "be keccak256(VOUCH_PREFIX ++ hash ++ v ++ r ++ s) over the words recovery read" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val words = ByteString(Array.fill[Byte](32)(0xaa.toByte)) ++ word(27) ++ word(1) ++ word(2)
    val expected = StorageKey(BigInt("cd0da48182b76656d12aaa3a942acfa77660e944418ce56e125b66fdac96339b", 16))
    PrecompiledContracts.EllipticCurveRecovery.vouchSlot(words) shouldBe expected
    // Longer call data is truncated to the four words; shorter is zero-padded (EELS `buffer_read`).
    PrecompiledContracts.EllipticCurveRecovery.vouchSlot(words ++ ByteString(1, 2, 3)) shouldBe expected
    PrecompiledContracts.EllipticCurveRecovery.vouchSlot(words.take(97)) shouldBe
      PrecompiledContracts.EllipticCurveRecovery.vouchSlot(words.take(97) ++ ByteString(new Array[Byte](31)))
  }

  "ECRECOVER at Bogotá" should "charge 6,100 for a cold signer and 3,200 for a warm one, and warm it" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val cold = run(bogotaHeader)
    cold.error shouldBe None
    cold.returnData shouldBe SignerWord
    (100_000 - cold.gasRemaining) shouldBe 6100
    cold.accessedAddresses should contain(Signer)

    val warm = run(bogotaHeader, warm = Set(Signer))
    warm.error shouldBe None
    warm.returnData shouldBe SignerWord
    (100_000 - warm.gasRemaining) shouldBe 3200
  }

  it should "run out of gas one short of either charge, warming and recording nothing" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val exact = run(bogotaHeader, gas = 6100)
    (exact.error, exact.gasRemaining, exact.returnData) shouldBe (None, BigInt(0), SignerWord)

    val recorder = new BlockAccessRecorder
    val short = run(bogotaHeader, gas = 6099, recorder = Some(recorder))
    (short.error, short.gasRemaining, short.returnData) shouldBe (Some(OutOfGas), BigInt(0), ByteString.empty)
    short.accessedAddresses should not contain Signer
    recorder.isEmpty shouldBe true

    run(bogotaHeader, gas = 2999).error shouldBe Some(OutOfGas)
  }

  it should "charge only 3,000 for a failed recovery, and read no account" taggedAs (VMTest, ConsensusTest) in {
    val recorder = new BlockAccessRecorder
    val failed = run(bogotaHeader, data = badV, gas = 3000, recorder = Some(recorder))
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
      (100_000 - r.gasRemaining) shouldBe 6100
  }

  it should "return a rejected signer that vouches for exactly this input, for no extra gas" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val slot = PrecompiledContracts.EllipticCurveRecovery.vouchSlot(input)
    val vouched = run(bogotaHeader, code = Some(ContractCode), transient = Map((Signer, slot) -> BigInt(1)))
    (vouched.error, vouched.returnData, 100_000 - vouched.gasRemaining) shouldBe (None, SignerWord, BigInt(6100))

    // A zero value, another account's storage or another input's slot is no vouch.
    val misses = Seq(
      Map((Signer, slot) -> BigInt(0)),
      Map((Caller, slot) -> BigInt(1)),
      Map((Signer, PrecompiledContracts.EllipticCurveRecovery.vouchSlot(badV)) -> BigInt(1))
    )
    for transient <- misses do
      run(bogotaHeader, code = Some(ContractCode), transient = transient).returnData shouldBe ByteString.empty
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
    (asOrigin.returnData, 100_000 - asOrigin.gasRemaining) shouldBe (SignerWord, BigInt(3200))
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
  }
