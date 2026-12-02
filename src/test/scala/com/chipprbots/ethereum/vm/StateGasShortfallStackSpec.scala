package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.MockWorldState.PS

/** Spec 021 W07 (T063; RP-4 §2 site 5, beacon 5, forge-2): the one failure that follows a mutating `exec`.
  *
  * `OpCode.execute` runs `exec` and only then charges EIP-8037 state gas; when the charge cannot be met it returns
  * `state.copy(gas = 0).withError(OutOfGas)`, the stack from before the instruction. Today that holds because states
  * are immutable; under the word stack `exec` has already popped the operands, so `execute` checkpoints them when the
  * state-gas delta is positive and rolls back on this arm only. Only SSTORE (creating a slot) and SELFDESTRUCT (funding
  * a dead beneficiary) have a positive delta and the base `execute`, so they are the two rows. Each also runs with
  * enough gas, where the same step must consume its operands: the checkpoint must not leak into the success arm.
  *
  * On ETC no checkpoint can be armed: every era's state-gas delta is zero, which F07 (OpCodeContractSpec) proves over
  * the ETC (config, header) matrix and which runs again at S3's tip.
  */
// scalastyle:off magic.number
class StateGasShortfallStackSpec extends AnyFunSuite with Matchers:
  import PinHarness.*

  private val (amsterdam, amsterdamHeader) = sepoliaAmsterdam
  private val S: UInt256 = UInt256(0x5e) // a word below the operands

  private def at(stack: Stack, gas: BigInt): PS = state(amsterdam, amsterdamHeader, stack, gas = gas)

  /** Runs `op` with exactly its execution gas plus one, so the state charge after `exec` is short. */
  private def shortfall(op: OpCode, pre: Seq[UInt256]): Unit =
    val gas = op.calcGas(at(operands(pre*), 1_000_000))
    val st = at(operands(pre*), gas + 1)
    op.stateGasDelta(st) should be > BigInt(0)
    val out = op.execute(st)
    out.error shouldBe Some(OutOfGas)
    out.gas shouldBe 0
    out.opcodeGasCost shouldBe gas
    words(out.stack) shouldBe pre

  /** Runs `op` with ample gas: the step completes and its operands are consumed. */
  private def ample(op: OpCode, pre: Seq[UInt256]): Unit =
    val out = op.execute(at(operands(pre*), 10_000_000))
    out.error shouldBe None
    words(out.stack) shouldBe pre.drop(op.delta)

  test("W07 SSTORE creating a slot, short of GAS_STORAGE_SET after exec: the pre stack", UnitTest, VMTest) {
    amsterdam.amsterdamEnabled shouldBe true
    val pre = Seq(UInt256(7), UInt256(1), S)
    shortfall(SSTORE, pre)
    ample(SSTORE, pre)
  }

  test("W07 SELFDESTRUCT funding a dead beneficiary, short of its state charge: the pre stack", UnitTest, VMTest) {
    val pre = Seq(UInt256(0xdead), S)
    shortfall(SELFDESTRUCT, pre)
    ample(SELFDESTRUCT, pre)
  }

  test("W07 the shortfall arm is reached only by SSTORE and SELFDESTRUCT of the base execute", UnitTest, VMTest) {
    // Every other opcode with a non-zero delta overrides `execute` (CREATE, CREATE2, the CALL family) and has its
    // own shortfall exit before any mutation (W05 sites 15 and 20).
    val pre = Seq(UInt256(7), UInt256(1), UInt256(2), UInt256(3), UInt256(4), UInt256(5), UInt256(6), S)
    val st = at(operands(pre*), 10_000_000)
    val positive = amsterdam.opCodeList.opCodes.filter(op => op.stateGasDelta(st) > 0)
    positive should contain(SSTORE)
    positive.toSet.subsetOf(Set(SSTORE, SELFDESTRUCT)) shouldBe true
    val sd = at(operands(UInt256(0xdead), S), 10_000_000)
    SELFDESTRUCT.stateGasDelta(sd) should be > BigInt(0)
  }
