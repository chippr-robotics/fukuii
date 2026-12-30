package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-8565 (ETH Bogotá): the VOUCH instruction (0xa5, 100 gas) and the vouch storage ECRECOVER reads. Run whole
  * through the VM: a contract CALLs the vouching account (whose code runs VOUCH) and then STATICCALLs ECRECOVER with
  * the signature the vouch is for, and returns what ECRECOVER gave (word 0) and RETURNDATASIZE (word 1).
  *
  * The frame-transaction rules (a vouch lasting across frames, undone by a failed frame and an unrolled atomic batch)
  * are in `FrameTxExecutionSpec`.
  */
// scalastyle:off magic.number
class Eip8565VouchSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(50, 500)
  private val amsterdamHeader0: BlockHeader = amsterdamHeader(50, 380)
  private def evm(header: BlockHeader): EvmConfig =
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota)

  private val Origin = Address(0xca11)
  private val Contract = Address(0xc0de)
  private val Library = Address(0x11b)

  private val keyPair: AsymmetricCipherKeyPair = keyPairFromPrvKey(BigInt(0x8565))
  private val Signer: Address = Address(keyPair)
  private val digest: ByteString = kec256(ByteString("EIP-8565 unit test".getBytes("UTF-8")))
  private val signature: ECDSASignature = ECDSASignature.sign(digest.toArray, keyPair)
  private def word(n: BigInt): ByteString = UInt256(n).bytes
  private val input: ByteString =
    digest ++ word(BigInt(signature.v.toInt)) ++ word(signature.r) ++ word(signature.s)
  private val SignerWord: ByteString = ByteString(new Array[Byte](12)) ++ Signer.bytes
  private val Zero: ByteString = ByteString(new Array[Byte](32))

  private def hex(b: ByteString): String = Hex.toHexString(b.toArray)
  private def code(h: String): ByteString = ByteString(Hex.decode(h))

  // ── the programs ─────────────────────────────────────────────────────────────────────────────────────────────────

  /** VOUCH(keccak256(input), calldata word 0), then `tail`. */
  private def vouchee(tail: String): ByteString =
    code("600035" + "7f" + hex(kec256(input)) + "a5" + tail)

  private val Vouching = vouchee("00")
  private val VouchThenRevert = vouchee("60006000fd")

  /** VOUCH(keccak256(input), w) where w is the calldata word, or 0 when it is 2, and then revert when it is 2: the call
    * with 2 clears the vouch and is rolled back, so an earlier vouch must come back.
    */
  private val ClearsThenReverts = code(
    "600035" + "80" + "6002" + "14" + "15" + "02" + "7f" + hex(kec256(input)) + "a5" +
      "600035" + "6002" + "14" + "6035" + "57" + "00" + "5b" + "60006000fd"
  )

  /** CALLDATACOPY(0, 0, 32), DELEGATECALL(Library) with it, STOP. */
  private val Delegating = code(
    "602060006000" + "37" + "6000600060206000" + "73" + hex(Library.bytes) + "620f4240" + "f4" + "00"
  )

  /** MSTORE(0x100, value), then CALL or STATICCALL of the vouchee with those 32 bytes, success dropped. */
  private def callVouchee(value: Int, call: Int): String =
    val args = f"60$value%02x" + "610100" + "52" + "6000" + "6000" + "6020" + "610100"
    val target = "73" + hex(Signer.bytes) + "620f4240"
    if call == 0xf1 then args + "6000" + target + "f1" + "50" else args + target + "fa" + "50"

  /** The four input words at 0, STATICCALL(ECRECOVER, 0..128, 128..160), then return (output, RETURNDATASIZE). */
  private val recover: String =
    input.grouped(32).zipWithIndex.map { case (w, i) => "7f" + hex(w) + f"60${i * 32}%02x52" }.mkString +
      "6020" + "6080" + "6080" + "6000" + "6001" + "620f4240" + "fa" + "50" + "3d" + "60a0" + "52" + "6040" + "6080" + "f3"

  /** The same ECRECOVER call, its output left in memory and dropped: a precompile frame between the vouch and the
    * recovery that is returned.
    */
  private val recoverAndDrop: String =
    input.grouped(32).zipWithIndex.map { case (w, i) => "7f" + hex(w) + f"60${i * 32}%02x52" }.mkString +
      "6020" + "6080" + "6080" + "6000" + "6001" + "620f4240" + "fa" + "50"

  private def contract(steps: String*): ByteString = code(steps.mkString + recover)

  private def runCode(
      program: ByteString,
      header: BlockHeader = bogotaHeader,
      gas: BigInt = 2_000_000,
      static: Boolean = false,
      extra: Map[Address, ByteString] = Map.empty
  ): ProgramResult[MockWorldState, MockStorage] =
    val accounts = Map(Contract -> program) ++ extra
    val world = accounts.foldLeft(MockWorldState().saveAccount(Origin, Account(nonce = 1))) { case (w, (a, c)) =>
      w.saveAccount(a, Account(nonce = 1)).saveCode(a, c)
    }
    new VM[MockWorldState, MockStorage].run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Origin,
        originAddr = Origin,
        recipientAddr = Some(Contract),
        gasPrice = 1,
        startGas = gas,
        inputData = ByteString.empty,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = false,
        blockHeader = header,
        callDepth = 0,
        world = world,
        initialAddressesToDelete = Set(),
        evmConfig = evm(header),
        staticCtx = static,
        originalWorld = world,
        warmAddresses = Set(Contract),
        warmStorage = Set.empty
      )
    )

  /** Runs `steps` then the recovery in a contract, with the vouchee's code `signerCode` at the signer's address. */
  private def recovered(signerCode: ByteString, steps: String*): (ByteString, ByteString) =
    val r = runCode(contract(steps*), extra = Map(Signer -> signerCode, Library -> Vouching))
    r.error shouldBe None
    (r.returnData.take(32), r.returnData.drop(32))

  private val Vouched = (SignerWord, word(32))
  private val Unvouched = (Zero, Zero)

  // ── the instruction ──────────────────────────────────────────────────────────────────────────────────────────────

  "VOUCH" should "be in the Bogotá table at 0xa5 and in no earlier one" taggedAs (UnitTest, ConsensusTest) in {
    evm(bogotaHeader).opCodeFor(0xa5.toByte) shouldBe Some(VOUCH)
    evm(amsterdamHeader0).opCodeFor(0xa5.toByte) shouldBe None
    EvmConfig.BogotaOpCodes.opCodes.count(o => (o.code & 0xff) == 0xa5) shouldBe 1
    EvmConfig.AmsterdamOpCodes.opCodes.exists(o => (o.code & 0xff) == 0xa5) shouldBe false
  }

  it should "cost exactly 100 gas and set the vouch of the executing account, key on top and value below" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // PUSH1 7 (value), PUSH1 3 (key), VOUCH, STOP: 3 + 3 + 100
    val program = code("6007" + "6003" + "a5" + "00")
    val r = runCode(program, gas = 106)
    (r.error, r.gasRemaining) shouldBe (None, BigInt(0))
    r.vouchStorage shouldBe Map((Contract, StorageKey(BigInt(3))) -> BigInt(7))
    runCode(program, gas = 105).error shouldBe Some(OutOfGas)
  }

  it should "write a zero value as a clear, with no refund" taggedAs (VMTest, ConsensusTest) in {
    val program = code("6001" + "6003" + "a5" + "6000" + "6003" + "a5" + "00")
    val r = runCode(program)
    r.error shouldBe None
    r.vouchStorage shouldBe Map((Contract, StorageKey(BigInt(3))) -> BigInt(0))
    r.gasRefund shouldBe BigInt(0)
  }

  it should "halt on a stack of fewer than two items" taggedAs (VMTest, ConsensusTest) in {
    for program <- Seq("a5", "6001a5") do
      val r = runCode(code(program))
      r.error.exists(_.isInstanceOf[StackUnderflow]) shouldBe true
  }

  it should "halt in a static context, and as an undefined instruction before Bogotá" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val program = code("6007" + "6003" + "a5" + "00")
    runCode(program, static = true).error shouldBe
      Some(OpCodeNotAvailableInStaticContext(0xa5.toByte))
    runCode(program, header = amsterdamHeader0).error shouldBe
      Some(InvalidOpCode(0xa5.toByte))
  }

  it should "be separate from transient storage: TLOAD does not see it" taggedAs (VMTest, ConsensusTest) in {
    // VOUCH(3, 7); MSTORE(0, TLOAD(3)); RETURN(0, 32)
    val program = code("6007" + "6003" + "a5" + "6003" + "5c" + "6000" + "52" + "6020" + "6000" + "f3")
    val r = runCode(program)
    r.error shouldBe None
    r.returnData shouldBe Zero
    r.transientStorage shouldBe empty
  }

  // ── what ECRECOVER sees ──────────────────────────────────────────────────────────────────────────────────────────

  "A vouch" should "make ECRECOVER return the signer whose code the check rejects, in a later call of the same tx" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    recovered(Vouching) shouldBe Unvouched // no call to the vouchee: nothing vouched
    recovered(Vouching, callVouchee(1, 0xf1)) shouldBe Vouched
  }

  it should "survive ECRECOVER calls: a precompile frame hands the vouch storage back" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    recovered(Vouching, callVouchee(1, 0xf1), recoverAndDrop, recoverAndDrop) shouldBe Vouched
  }

  it should "be cleared by a VOUCH of zero" taggedAs (VMTest, ConsensusTest) in {
    recovered(Vouching, callVouchee(1, 0xf1), callVouchee(0, 0xf1)) shouldBe Unvouched
  }

  it should "be rolled back with a call that reverts, and kept from an earlier call" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    recovered(VouchThenRevert, callVouchee(1, 0xf1)) shouldBe Unvouched
    // the call that reverts undoes its own write only: it cleared the vouch, and the earlier vouch (value 1) is back
    recovered(ClearsThenReverts, callVouchee(1, 0xf1)) shouldBe Vouched
    recovered(ClearsThenReverts, callVouchee(1, 0xf1), callVouchee(2, 0xf1)) shouldBe Vouched
    recovered(ClearsThenReverts, callVouchee(1, 0xf1), callVouchee(0, 0xf1)) shouldBe Unvouched
  }

  it should "be kept from initcode that succeeds, for the created account" taggedAs (VMTest, ConsensusTest) in {
    // PUSH6 (PUSH1 7, PUSH1 3, VOUCH, STOP), MSTORE at 0, CREATE(0, 26, 6), STOP
    val r = runCode(code("65" + "60076003a500" + "600052" + "6006601a6000f0" + "00"))
    r.error shouldBe None
    r.vouchStorage.toSeq.map { case ((account, key), value) => (account == Contract, key.value, value) } shouldBe
      Seq((false, BigInt(3), BigInt(7)))
  }

  it should "not be made by a STATICCALL: VOUCH halts there" taggedAs (VMTest, ConsensusTest) in {
    recovered(Vouching, callVouchee(1, 0xfa)) shouldBe Unvouched
  }

  it should "be written for the DELEGATECALLing account, not the library" taggedAs (VMTest, ConsensusTest) in {
    // the signer runs the library's VOUCH under DELEGATECALL: the vouch is the signer's
    recovered(Delegating, callVouchee(1, 0xf1)) shouldBe Vouched
  }

  it should "not outlive the transaction: a new top-level run starts empty" taggedAs (VMTest, ConsensusTest) in {
    val first = runCode(contract(callVouchee(1, 0xf1)), extra = Map(Signer -> Vouching))
    first.returnData shouldBe (SignerWord ++ word(32))
    first.vouchStorage should not be empty
    val second = runCode(contract(), extra = Map(Signer -> Vouching))
    second.returnData shouldBe (Zero ++ Zero)
    second.vouchStorage shouldBe empty
  }
