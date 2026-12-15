package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-7851 (ETH Bogotá) in the VM: the `0xef0101` indicator as a delegation, SETSELFDELEGATE, and the pending
  * indicators a top-level frame writes when it ends. The rules and figures are execution-specs `forks/bogota` at
  * devnets/hegota/0 (58942c65): `vm/eoa_delegation.py`, `vm/instructions/system.py` `setselfdelegate` (WARM_ACCESS 100,
  * plus ACCOUNT_WRITE 9,000 when the indicator changes), `state_tracker.py` (pending indicators snapshotted and
  * restored with every frame, as transient storage is) and `vm/interpreter.py` `process_top_level` (written on
  * success).
  */
// scalastyle:off magic.number
class Eip7851SetSelfDelegateSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(50, 500)
  private val amsterdamOnlyHeader: BlockHeader = amsterdamHeader(50, 380)
  private def evm(header: BlockHeader): EvmConfig =
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota)

  private val Origin = Address(0x0a11)
  private val Outer = Address(0x0c01) // the transaction's recipient in the nested cases
  private val Middle = Address(0x0c02)
  private val Wallet = Address(0x0ee1) // an account with a delegation indicator
  private val Impl = Address(0x0d01) // its delegate's code
  private val Lib = Address(0x0d02)
  private val NewDelegate = Address(0x0d03)
  private val Other = Address(0x0d04)

  // ── bytecode ──
  private def bytes(b: Int*): ByteString = ByteString(b.map(_.toByte).toArray)
  private def push20(a: Address): ByteString = bytes(0x73) ++ a.bytes
  private val SetSelf: ByteString = bytes(SelfDelegateOpCode.Code)

  /** SETSELFDELEGATE(a): PUSH20 a, SETSELFDELEGATE (3 + the instruction). */
  private def setSelf(a: Address): ByteString = push20(a) ++ SetSelf

  /** CALL(gas, a, 0, 0, 0, 0, 0), result popped. */
  private def call(a: Address, value: Int = 0): ByteString =
    bytes(0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0, 0x60, value) ++ push20(a) ++ bytes(0x5a, 0xf1, 0x50)
  private def delegateCall(a: Address): ByteString =
    bytes(0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0) ++ push20(a) ++ bytes(0x5a, 0xf4, 0x50)
  private def staticCall(a: Address): ByteString =
    bytes(0x60, 0, 0x60, 0, 0x60, 0, 0x60, 0) ++ push20(a) ++ bytes(0x5a, 0xfa)

  /** The call's success flag as 32 bytes of return data: MSTORE(0, flag), RETURN(0, 32). */
  private val ReturnTop: ByteString = bytes(0x60, 0, 0x52, 0x60, 32, 0x60, 0, 0xf3)
  private val Revert: ByteString = bytes(0x60, 0, 0x60, 0, 0xfd)
  private val Stop: ByteString = bytes(0x00)

  private def ef0100(a: Address): ByteString = SetCodeTransaction.addressToDelegation(a)
  private def ef0101(a: Address): ByteString = SetCodeTransaction.addressToEcdsaDisabledDelegation(a)

  private def world(codes: (Address, ByteString)*): MockWorldState =
    val funded = MockWorldState().saveAccount(Origin, Account(nonce = 1, balance = UInt256(1_000_000)))
    codes.foldLeft(funded) { case (w, (a, c)) =>
      w.saveAccount(a, Account(nonce = 1, codeHash = CodeHash(kec256(c))))
        .saveCode(a, c)
    }

  private def run(
      to: Option[Address],
      w: MockWorldState,
      header: BlockHeader = bogotaHeader,
      gas: BigInt = 1_000_000,
      static: Boolean = false,
      input: ByteString = ByteString.empty
  ): ProgramResult[MockWorldState, MockStorage] =
    new VM[MockWorldState, MockStorage].run(
      ProgramContext[MockWorldState, MockStorage](
        callerAddr = Origin,
        originAddr = Origin,
        recipientAddr = to,
        gasPrice = 1,
        startGas = gas,
        inputData = input,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = to.isEmpty,
        blockHeader = header,
        callDepth = 0,
        world = w,
        initialAddressesToDelete = Set(),
        evmConfig = evm(header),
        staticCtx = static,
        originalWorld = w,
        warmAddresses = Set.empty,
        warmStorage = Set.empty
      )
    )

  private def used(r: ProgramResult[?, ?], gas: BigInt = 1_000_000): BigInt = gas - r.gasRemaining

  // ── 1. recognition ─────────────────────────────────────────────────────────────────────────────────────────────

  "The Bogotá overlay" should "turn EIP-7851 on, and nothing earlier has it" taggedAs (UnitTest, ConsensusTest) in {
    evm(bogotaHeader).eip7851Enabled shouldBe true
    evm(amsterdamOnlyHeader).eip7851Enabled shouldBe false
    evm(bogotaHeader).opCodeFor(SelfDelegateOpCode.Code.toByte) shouldBe Some(SETSELFDELEGATE)
    evm(amsterdamOnlyHeader).opCodeFor(SelfDelegateOpCode.Code.toByte) shouldBe None
  }

  "EvmConfig.delegationTarget" should "read 0xef0101 as a delegation at Bogotá only, and no near miss ever" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (b, a) = (evm(bogotaHeader), evm(amsterdamOnlyHeader))
    b.delegationTarget(ef0100(Impl)) shouldBe Some(Impl)
    b.delegationTarget(ef0101(Impl)) shouldBe Some(Impl)
    a.delegationTarget(ef0100(Impl)) shouldBe Some(Impl)
    a.delegationTarget(ef0101(Impl)) shouldBe None
    val nearMisses = Seq(
      bytes(0xef, 0x01, 0x02) ++ Impl.bytes,
      ef0101(Impl) ++ bytes(0),
      ef0101(Impl).dropRight(1),
      bytes(0xef, 0x01, 0x01)
    )
    nearMisses.foreach { c =>
      b.delegationTarget(c) shouldBe None
      b.isDelegationIndicator(c) shouldBe false
    }
    SetCodeTransaction.isEcdsaDisabledDelegation(ef0101(Impl)) shouldBe true
    SetCodeTransaction.isEcdsaDisabledDelegation(ef0100(Impl)) shouldBe false
    // EIP-8151 and EIP-3607 keep the strict EIP-7702 predicate.
    SetCodeTransaction.isDelegation(ef0101(Impl)) shouldBe false
  }

  "A call to an account with a 0xef0101 indicator" should "run its delegate's code at Bogotá" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val w = world(Wallet -> ef0101(Impl), Impl -> (bytes(0x60, 7) ++ ReturnTop))
    val r = run(Some(Wallet), w)
    r.error shouldBe None
    r.returnData shouldBe UInt256(7).bytes
  }

  it should "run the indicator bytes themselves, an undefined 0xef, before Bogotá" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Wallet -> ef0101(Impl), Impl -> (bytes(0x60, 7) ++ ReturnTop))
    run(Some(Wallet), w, amsterdamOnlyHeader).error shouldBe Some(InvalidOpCode(0xef.toByte))
  }

  "A CALL to a 0xef0101 account" should "cost what a CALL to an 0xef0100 one costs: the delegate's access too" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    def cost(indicator: ByteString): BigInt =
      val w = world(Outer -> (call(Wallet) ++ Stop), Wallet -> indicator, Impl -> Stop)
      used(run(Some(Outer), w))
    cost(ef0101(Impl)) shouldBe cost(ef0100(Impl))
    // and more than a CALL to the same account whose code does not delegate, by the delegate's cold access
    val plain = used(run(Some(Outer), world(Outer -> (call(Wallet) ++ Stop), Wallet -> Stop)))
    cost(ef0101(Impl)) - plain shouldBe evm(bogotaHeader).feeSchedule.G_cold_account_access
  }

  // ── 4. SETSELFDELEGATE ─────────────────────────────────────────────────────────────────────────────────────────

  "SETSELFDELEGATE" should "record the indicator, end the frame, and have it written when the top frame succeeds" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // The account's code is reached through its own indicator: `ownAddress` is the account, not the delegate.
    val w = world(Wallet -> ef0100(Impl), Impl -> (setSelf(NewDelegate) ++ bytes(0x60, 1) ++ ReturnTop))
    val r = run(Some(Wallet), w)
    r.error shouldBe None
    r.returnData shouldBe ByteString.empty // it ends the frame: nothing after it runs
    r.world.getCode(Wallet) shouldBe ef0101(NewDelegate)
    r.pendingDelegations shouldBe empty
    used(r) shouldBe 3 + 100 + 9000
  }

  it should "charge only the access when the indicator does not change" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Wallet -> ef0101(Impl), Impl -> setSelf(Impl))
    val r = run(Some(Wallet), w)
    r.error shouldBe None
    r.world.getCode(Wallet) shouldBe ef0101(Impl)
    used(r) shouldBe 3 + 100
    // ef0100 || x to ef0101 || x is a change.
    used(run(Some(Wallet), world(Wallet -> ef0100(Impl), Impl -> setSelf(Impl)))) shouldBe 3 + 100 + 9000
  }

  it should "compare with the pending indicator, not the code, once one is recorded" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // Outer calls the wallet twice; the wallet's delegate reads the new delegate from the call data.
    val impl = bytes(0x60, 0, 0x35, 0xa7) // CALLDATALOAD(0), SETSELFDELEGATE
    def callWith(arg: Address): ByteString =
      // MSTORE(0, arg); CALL(gas, Wallet, 0, 0, 32, 0, 0)
      push20(arg) ++ bytes(0x60, 0, 0x52) ++
        bytes(0x60, 0, 0x60, 0, 0x60, 32, 0x60, 0, 0x60, 0) ++ push20(Wallet) ++ bytes(0x5a, 0xf1, 0x50)
    def twice(first: Address, second: Address) =
      run(
        Some(Outer),
        world(Outer -> (callWith(first) ++ callWith(second) ++ Stop), Wallet -> ef0100(Impl), Impl -> impl)
      )
    val same = twice(NewDelegate, NewDelegate)
    val other = twice(NewDelegate, Other)
    same.world.getCode(Wallet) shouldBe ef0101(NewDelegate)
    other.world.getCode(Wallet) shouldBe ef0101(Other)
    used(other) - used(same) shouldBe 9000
  }

  it should "halt, consuming the frame's gas, on an account whose raw code is not an indicator" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    val r = run(Some(Wallet), world(Wallet -> setSelf(NewDelegate)))
    r.error.map(_.getClass) shouldBe Some(classOf[SelfDelegateHalt])
    r.gasRemaining shouldBe 0
    r.world.getCode(Wallet) shouldBe setSelf(NewDelegate)
  }

  it should "halt on a zero delegate" taggedAs (VMTest, ConsensusTest) in {
    val r = run(Some(Wallet), world(Wallet -> ef0100(Impl), Impl -> setSelf(Address(0))))
    r.error shouldBe Some(SelfDelegateOpCode.ToZeroAddress)
    r.gasRemaining shouldBe 0
    r.world.getCode(Wallet) shouldBe ef0100(Impl)
  }

  it should "halt in a static context, in a STATICCALL too" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Wallet -> ef0100(Impl), Impl -> setSelf(NewDelegate))
    run(Some(Wallet), w, static = true).error shouldBe Some(OpCodeNotAvailableInStaticContext(0xa7.toByte))
    val viaStatic =
      run(Some(Outer), w.saveAccount(Outer, Account(nonce = 1)).saveCode(Outer, staticCall(Wallet) ++ ReturnTop))
    viaStatic.error shouldBe None
    viaStatic.returnData shouldBe UInt256.Zero.bytes // the STATICCALL failed
    viaStatic.world.getCode(Wallet) shouldBe ef0100(Impl)
  }

  it should "halt in initcode: an account under construction has no code" taggedAs (VMTest, ConsensusTest) in {
    val r = run(None, world(), input = setSelf(NewDelegate))
    r.error.map(_.getClass) shouldBe Some(classOf[SelfDelegateHalt])
  }

  it should "be an undefined instruction before Bogotá" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Wallet -> ef0100(Impl), Impl -> setSelf(NewDelegate))
    run(Some(Wallet), w, amsterdamOnlyHeader).error shouldBe Some(InvalidOpCode(0xa7.toByte))
  }

  it should "update the calling account under DELEGATECALL" taggedAs (VMTest, ConsensusTest) in {
    // The wallet's delegate DELEGATECALLs a library that runs SETSELFDELEGATE: the current account is the wallet.
    val w = world(Wallet -> ef0100(Impl), Impl -> (delegateCall(Lib) ++ Stop), Lib -> setSelf(NewDelegate))
    val r = run(Some(Wallet), w)
    r.error shouldBe None
    r.world.getCode(Wallet) shouldBe ef0101(NewDelegate)
    r.world.getCode(Lib) shouldBe setSelf(NewDelegate)
  }

  "SETSELFDELEGATE's opcode number" should "be the provisional 0xa7, banned in a validation prefix" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    SelfDelegateOpCode.Code shouldBe 0xa7
    SelfDelegateOpCode.bannedInValidationPrefix(SETSELFDELEGATE) shouldBe true
    SelfDelegateOpCode.bannedInValidationPrefix(STOP) shouldBe false
  }

  // ── 5. pending indicators: carried like transient storage, written at the end of the top-level frame ───────────

  "A pending indicator" should "not be visible before the top frame ends: calls and EXTCODEHASH see the old code" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // Outer: CALL Wallet (records), then EXTCODEHASH(Wallet) returned.
    val outer = call(Wallet) ++ push20(Wallet) ++ bytes(0x3f) ++ ReturnTop
    val w = world(Outer -> outer, Wallet -> ef0100(Impl), Impl -> setSelf(NewDelegate))
    val r = run(Some(Outer), w)
    r.error shouldBe None
    r.returnData shouldBe kec256(ef0100(Impl))
    r.world.getCode(Wallet) shouldBe ef0101(NewDelegate)
  }

  it should "be dropped when the frame that recorded it is reverted by its caller's revert" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // Outer -> Middle -> Wallet (records); Middle reverts; Outer succeeds.
    val w = world(
      Outer -> (call(Middle) ++ Stop),
      Middle -> (call(Wallet) ++ Revert),
      Wallet -> ef0100(Impl),
      Impl -> setSelf(NewDelegate)
    )
    val r = run(Some(Outer), w)
    r.error shouldBe None
    r.world.getCode(Wallet) shouldBe ef0100(Impl)
  }

  it should "be dropped when the top frame fails" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Outer -> (call(Wallet) ++ Revert), Wallet -> ef0100(Impl), Impl -> setSelf(NewDelegate))
    val r = run(Some(Outer), w)
    r.error shouldBe Some(RevertOccurs)
    r.world.getCode(Wallet) shouldBe ef0100(Impl)
    r.pendingDelegations shouldBe empty
  }

  it should "survive a successful precompile call (the #1439 class)" taggedAs (VMTest, ConsensusTest) in {
    val identity = Address(4)
    val w =
      world(Outer -> (call(Wallet) ++ call(identity) ++ Stop), Wallet -> ef0100(Impl), Impl -> setSelf(NewDelegate))
    run(Some(Outer), w).world.getCode(Wallet) shouldBe ef0101(NewDelegate)
  }

  it should "survive a call refused before it starts, and a later failing sibling call" taggedAs (
    VMTest,
    ConsensusTest
  ) in {
    // A CALL with more value than Outer holds is refused (InvalidCall); a CALL to a reverting contract fails.
    val failing = Address(0x0bad)
    val w = world(
      Outer -> (call(Wallet) ++ call(Middle, value = 5) ++ call(failing) ++ Stop),
      Wallet -> ef0100(Impl),
      Impl -> setSelf(NewDelegate),
      failing -> Revert
    )
    run(Some(Outer), w).world.getCode(Wallet) shouldBe ef0101(NewDelegate)
  }

  it should "be written when a creation transaction succeeds" taggedAs (VMTest, ConsensusTest) in {
    val w = world(Wallet -> ef0100(Impl), Impl -> setSelf(NewDelegate))
    val r = run(None, w, input = call(Wallet) ++ Stop)
    r.error shouldBe None
    r.world.getCode(Wallet) shouldBe ef0101(NewDelegate)
  }
