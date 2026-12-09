package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** Spec 021 W06 (T062; RP-4 §3, beacon 1, forge-3, forge-5): the tracers' `prevState.stack` is the stack before the
  * step, for every instruction a tracer reads it for: SLOAD, SSTORE, BALANCE, EXTCODESIZE, EXTCODECOPY, EXTCODEHASH,
  * SELFDESTRUCT, MSTORE, MSTORE8, and the CALL family, whose callee AccessListTracer reads at depth 1 of `prevState`.
  *
  * Each case is a small program (its operands pushed, the instruction, STOP) run through the VM with five tracers at
  * once: a probe, and AccessListTracer (`eth_createAccessList`, which has no trace golden), StructLogTracer with
  * storage capture, VmTracer, CallTracer and PrestateTracer. The probe checks, for every step of every frame, that
  * `onStep`'s `prevState.stack` holds the words `onStepStart` saw; each real tracer's output must name the operand it
  * reads from `prevState`: the slot, the address, the callee, the memory offset, the stored key and value.
  *
  * Run on ETH Cancun, Osaka and Amsterdam, and on every ETC era where the instruction is defined. On ETH Osaka the CALL
  * family also calls an EIP-7702-delegated account, and SELFDESTRUCT runs both for a contract that existed before the
  * transaction and for one created in it (EIP-6780). TLOAD, TSTORE and MCOPY are not here: no tracer reads their
  * operands from `prevState` (rp4-stack-tables.md §6.5).
  *
  * Pins: green on S2's tip, where states cannot share a stack; it is S3's in-place stack, and its pre-step snapshot,
  * that they guard.
  */
// scalastyle:off magic.number
class TracerPreStepStackSpec extends AnyFunSuite with Matchers:
  import PinHarness.{Caller, Eoa, Owner, OwnerBalance}

  private def u(n: BigInt): UInt256 = UInt256(n)
  private val Max: UInt256 = UInt256.MaxValue
  private val S: UInt256 = u(0x5e) // a word below the operands

  private val Slot: UInt256 = u(BigInt(2).pow(255) + 7)
  private val SlotValue: UInt256 = u(0xabcdef)
  private val Delegated = Address(0xde1e)
  private val DelegationTarget = Address(0x7a29)
  private val Beneficiary = Address(0xbe4e)

  private def world(code: ByteString): MockWorldState =
    PinHarness
      .world(code)
      .saveStorage(Owner, MockStorage.Empty.store(Slot.toBigInt, SlotValue.toBigInt))
      .saveAccount(Delegated, Account.empty())
      .saveCode(Delegated, SetCodeTransaction.addressToDelegation(DelegationTarget))
      .saveAccount(DelegationTarget, Account.empty())

  // ── Tracers ──────────────────────────────────────────────────────────────────────────────────────────────────────

  /** Fans every hook out to `tracers`, in order. */
  final private class Fanout(tracers: ExecutionTracer*) extends ExecutionTracer:
    override def onStepStart[W <: WorldStateProxy[W, S1], S1 <: Storage[S1]](
        opCode: OpCode,
        state: ProgramState[W, S1]
    ): Unit = tracers.foreach(_.onStepStart(opCode, state))
    override def onStep[W <: WorldStateProxy[W, S1], S1 <: Storage[S1]](
        opCode: OpCode,
        prevState: ProgramState[W, S1],
        nextState: ProgramState[W, S1]
    ): Unit = tracers.foreach(_.onStep(opCode, prevState, nextState))
    override def onTxStart(from: Address, to: Option[Address], gas: BigInt, value: BigInt, input: ByteString): Unit =
      tracers.foreach(_.onTxStart(from, to, gas, value, input))
    override def onTxEnd(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
      tracers.foreach(_.onTxEnd(gasUsed, output, error))
    override def onCallEnter(
        opCode: String,
        from: Address,
        to: Address,
        gas: BigInt,
        value: BigInt,
        input: ByteString
    ): Unit = tracers.foreach(_.onCallEnter(opCode, from, to, gas, value, input))
    override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
      tracers.foreach(_.onCallExit(gasUsed, output, error))
    override def getResult: JValue = JNothing

  /** Per step, in order, at any depth: the words `onStepStart` saw and the words of `onStep`'s `prevState`. */
  final private class Probe extends ExecutionTracer:
    private val open = mutable.Stack[(OpCode, List[UInt256])]()
    val steps: mutable.ArrayBuffer[(OpCode, List[UInt256], List[UInt256])] = mutable.ArrayBuffer.empty
    override def onStepStart[W <: WorldStateProxy[W, S1], S1 <: Storage[S1]](
        opCode: OpCode,
        state: ProgramState[W, S1]
    ): Unit = open.push((opCode, state.stack.toSeq.toList))
    override def onStep[W <: WorldStateProxy[W, S1], S1 <: Storage[S1]](
        opCode: OpCode,
        prevState: ProgramState[W, S1],
        nextState: ProgramState[W, S1]
    ): Unit =
      val (started, atStart) = open.pop()
      started shouldBe opCode
      steps += ((opCode, atStart, prevState.stack.toSeq.toList))
    override def getResult: JValue = JNothing

  // ── Running a case ───────────────────────────────────────────────────────────────────────────────────────────────

  final private case class Chain(name: String, config: EvmConfig, header: BlockHeader):
    override def toString: String = name

  private val ethChains: Seq[Chain] = Seq(
    Chain("ETH Cancun", PinHarness.ethCancun._1, PinHarness.ethCancun._2),
    Chain("ETH Osaka", PinHarness.ethOsaka._1, PinHarness.ethOsaka._2),
    Chain("ETH Amsterdam (Sepolia)", PinHarness.sepoliaAmsterdam._1, PinHarness.sepoliaAmsterdam._2)
  )
  private val etcChains: Seq[Chain] = EtcForkMatrix.eras.map(e => Chain(e.toString, e.evmConfig, e.header))
  private val allChains = ethChains ++ etcChains

  /** The program: the sentinel and the operands pushed (bottom first), the instruction, STOP. */
  private def program(op: OpCode, operands: Seq[UInt256]): ByteString =
    val pushes: Seq[ByteCode] = (S +: operands.reverse).flatMap(w => Seq[ByteCode](PUSH32, w.bytes))
    Assembly((pushes ++ Seq[ByteCode](op, STOP))*).code

  final private case class Traced(
      probe: Probe,
      accessList: AccessListTracer,
      structLog: StructLogTracer,
      vmTrace: VmTracer,
      callTracer: CallTracer,
      prestate: PrestateTracer[MockWorldState, MockStorage],
      result: PR
  ):
    def json(t: ExecutionTracer): String = compact(render(t.getResult))

  private def runTraced(c: Chain, op: OpCode, operands: Seq[UInt256], createdInTx: Boolean = false): Traced =
    val code = program(op, operands)
    val w = world(code)
    val probe = new Probe
    val accessList = new AccessListTracer(Seq.empty, Set(Caller, Owner))
    val structLog = new StructLogTracer(enableStorage = true)
    val vmTrace = new VmTracer
    val callTracer = new CallTracer
    val prestate = new PrestateTracer[MockWorldState, MockStorage](w)
    val fanout = new Fanout(probe, accessList, structLog, vmTrace, callTracer, prestate)
    val gas = BigInt(1_000_000)
    val context: PC = ProgramContext(
      callerAddr = Caller,
      originAddr = Caller,
      recipientAddr = Some(Owner),
      gasPrice = UInt256.One,
      startGas = gas,
      inputData = ByteString.empty,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = true,
      blockHeader = c.header,
      callDepth = 0,
      world = w,
      initialAddressesToDelete = Set(),
      evmConfig = c.config,
      originalWorld = w,
      warmAddresses = Set.empty,
      warmStorage = Set.empty,
      createdAddresses = if createdInTx then Set(Owner) else Set.empty
    )
    fanout.onTxStart(Caller, Some(Owner), gas, 0, ByteString.empty)
    val result = new VM[MockWorldState, MockStorage](Some(fanout)).run(context)
    fanout.onTxEnd(gas - result.gasRemaining, result.returnData, result.error.map(_.toString))
    Traced(probe, accessList, structLog, vmTrace, callTracer, prestate, result)

  /** The probe's check, on every step, and the step of `op` at depth 0 saw `operands` and the sentinel. */
  private def assertPreStep(t: Traced, op: OpCode, operands: Seq[UInt256]): Unit =
    t.probe.steps should not be empty
    for (o, atStart, prev) <- t.probe.steps do withClue(s"$o: prevState.stack: ")(prev shouldBe atStart)
    val own = t.probe.steps.filter(_._1 == op)
    own should not be empty
    own.head._3 shouldBe (operands :+ S).toList

  private def hex(a: Address): String = Hex.toHexString(a.bytes.toArray)
  private def word64(w: UInt256): String = Hex.toHexString(w.bytes.toArray)

  private def forChains(op: OpCode)(body: Chain => Unit): Unit =
    for c <- allChains if c.config.opCodeFor(op.code).contains(op) do withClue(s"$c, $op: ")(body(c))

  // ── Storage ──────────────────────────────────────────────────────────────────────────────────────────────────────

  test("W06 SLOAD and SSTORE: the tracers read the slot (and SSTORE's value) before the step", UnitTest, VMTest) {
    forChains(SLOAD) { c =>
      val t = runTraced(c, SLOAD, Seq(Slot))
      t.result.error shouldBe None
      assertPreStep(t, SLOAD, Seq(Slot))
      t.accessList.touchedSet(Owner) should contain(Slot.toBigInt)
      t.json(t.structLog) should include(word64(Slot))
      t.json(t.prestate) should include(hex(Owner))
    }
    val newValue = u(BigInt(2).pow(200) + 3)
    forChains(SSTORE) { c =>
      val t = runTraced(c, SSTORE, Seq(Slot, newValue))
      t.result.error shouldBe None
      assertPreStep(t, SSTORE, Seq(Slot, newValue))
      t.accessList.touchedSet(Owner) should contain(Slot.toBigInt)
      t.json(t.structLog) should include(word64(Slot))
      t.json(t.structLog) should include(word64(newValue))
      val vm = t.json(t.vmTrace)
      vm should include("\"key\":\"0x" + Slot.toBigInt.toString(16) + "\"")
      vm should include("\"val\":\"0x" + newValue.toBigInt.toString(16) + "\"")
    }
  }

  // ── Accounts ─────────────────────────────────────────────────────────────────────────────────────────────────────

  test("W06 BALANCE and EXTCODE*: the tracers read the address before the step", UnitTest, VMTest) {
    val eoa = UInt256(Eoa.bytes)
    val cases: Seq[(OpCode, Seq[UInt256])] = Seq(
      BALANCE -> Seq(eoa),
      EXTCODESIZE -> Seq(eoa),
      EXTCODEHASH -> Seq(eoa),
      EXTCODECOPY -> Seq(eoa, UInt256.Zero, UInt256.Zero, u(32))
    )
    for (op, operands) <- cases do
      forChains(op) { c =>
        val t = runTraced(c, op, operands)
        t.result.error shouldBe None
        assertPreStep(t, op, operands)
        t.accessList.touchedSet.keySet should contain(Eoa)
        t.json(t.prestate) should include(hex(Eoa))
      }
  }

  test("W06 SELFDESTRUCT: the beneficiary is read before the step; EIP-6780 both ways (forge-3)", UnitTest, VMTest) {
    val beneficiary = UInt256(Beneficiary.bytes)
    for createdInTx <- Seq(false, true) do
      forChains(SELFDESTRUCT) { c =>
        withClue(s"created in this transaction: $createdInTx: ") {
          val t = runTraced(c, SELFDESTRUCT, Seq(beneficiary), createdInTx)
          t.result.error shouldBe None
          assertPreStep(t, SELFDESTRUCT, Seq(beneficiary))
          t.accessList.touchedSet.keySet should contain(Beneficiary)
          t.json(t.callTracer) should include(hex(Beneficiary))
          t.json(t.callTracer) should include("SELFDESTRUCT")
          // EIP-6780 (ETH Cancun on, ETC Bastion): a pre-existing contract keeps its account
          if c.config.eip6780Enabled && !createdInTx then t.result.addressesToDelete should not contain Owner
          else t.result.addressesToDelete should contain(Owner)
        }
      }
  }

  // ── Memory ───────────────────────────────────────────────────────────────────────────────────────────────────────

  test("W06 MSTORE and MSTORE8: VmTracer reads the offset before the step", UnitTest, VMTest) {
    val value = u(BigInt(2).pow(255) + 0x99)
    for (op, offset) <- Seq(MSTORE -> 64, MSTORE8 -> 33) do
      forChains(op) { c =>
        val t = runTraced(c, op, Seq(u(offset), value))
        t.result.error shouldBe None
        assertPreStep(t, op, Seq(u(offset), value))
        t.json(t.vmTrace) should include("\"off\":" + offset)
      }
  }

  // ── The CALL family: AccessListTracer reads the callee at depth 1 (beacon 1) ────────────────────────────────────

  test(
    "W06 CALL, CALLCODE, DELEGATECALL, STATICCALL: AccessListTracer reads the callee before the step",
    UnitTest,
    VMTest
  ) {
    for
      op <- Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL)
      callee <- Seq(Eoa, Delegated)
    do
      forChains(op) { c =>
        // the delegated callee only where EIP-7702 is on (ETH Prague on; ETC Fork 1 on, B-760)
        if callee == Eoa || c.config.eip7702Enabled then
          withClue(s"callee $callee: ") {
            val to = UInt256(callee.bytes)
            val operands =
              if op == DELEGATECALL || op == STATICCALL then
                Seq(u(0xffff), to, UInt256.Zero, UInt256.Zero, u(32), u(32))
              else Seq(u(0xffff), to, UInt256.Zero, UInt256.Zero, UInt256.Zero, u(32), u(32))
            val t = runTraced(c, op, operands)
            t.result.error shouldBe None
            assertPreStep(t, op, operands)
            t.accessList.touchedSet.keySet should contain(callee)
          }
      }
  }

  test("W06 the cases cover every ETC era and the ETH chains", UnitTest, VMTest) {
    etcChains.size shouldBe 10
    // B-760: EIP-7702 is in ETC Fork 1, the last ETC era here; no era before it delegates
    EtcForkMatrix.eras.init.map(_.evmConfig.eip7702Enabled).toSet shouldBe Set(false)
    EtcForkMatrix.BastionZero.evmConfig.eip7702Enabled shouldBe true
    EtcForkMatrix.BastionZero.evmConfig.eip6780Enabled shouldBe true
    PinHarness.ethOsaka._1.eip7702Enabled shouldBe true
    OwnerBalance should be > UInt256.Zero
    Max should not be UInt256.Zero
  }
