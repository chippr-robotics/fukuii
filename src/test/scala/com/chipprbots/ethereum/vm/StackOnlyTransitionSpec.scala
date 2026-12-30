package com.chipprbots.ethereum.vm

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Generators.*

import Fixtures.blockchainConfig

/** The in-place transitions that the stack-only instructions and JUMP/JUMPI use, against the two-step composition they
  * replace (`step`/`goto`, then `spendGas`). Since spec 021 S3 the stack changes in place, so the transitions do not
  * carry it; since spec 039 S1 they build no state either: they advance `pc` and `gas` on the state they are given and
  * return it (specs/039-evm-frame-hot-path/contracts/live-pc-gas.md). So each test works out what it expects, and takes
  * its copy, BEFORE the transition, and then checks three things: the result is the same object, it equals the
  * composition, and a copy taken before kept its own `pc` and `gas`.
  *
  * The per-instruction results themselves are pinned by OpCodeFunSpec (every field but gas) and OpCodeGasSpec (gas),
  * which predate the one-copy path and run unchanged against it.
  */
class StackOnlyTransitionSpec extends AnyFunSuite with Matchers with ScalaCheckPropertyChecks:

  private val gasGen: Gen[BigInt] = getBigIntGen(0, BigInt(Long.MaxValue))

  test("advanceInPlace is step, then spendGas, on the same state", UnitTest, VMTest) {
    forAll(getProgramStateGen(), Gen.choose(0, 33), gasGen) { (state, pcIncrement, gas) =>
      val snapshot = state.copy()
      val expected = state.step(pcIncrement).spendGas(gas)
      val out = state.advanceInPlace(pcIncrement, gas)
      (out eq state) shouldBe true
      out shouldEqual expected
      (snapshot.pc, snapshot.gas) shouldEqual ((expected.pc - pcIncrement, expected.gas + gas))
    }
  }

  // Spec 039 S3: the same transition with the cost already a 64-bit value. `execute` only calls it with
  // 0 <= cost <= gas; the generator's gas is in that range and the cost is drawn below it.
  test("advanceInPlaceConst is step, then spendGas, on the same state", UnitTest, VMTest) {
    forAll(getProgramStateGen(), Gen.choose(0, 33), Gen.choose(0L, 1_000_000L)) { (state0, pcIncrement, cost) =>
      val state = state0.copy(gas = math.max(state0.gas, cost))
      val snapshot = state.copy()
      val expected = state.step(pcIncrement).spendGas(BigInt(cost))
      val out = state.advanceInPlaceConst(pcIncrement, cost)
      (out eq state) shouldBe true
      out shouldEqual expected
      (snapshot.pc, snapshot.gas) shouldEqual ((expected.pc - pcIncrement, expected.gas + cost))
    }
  }

  test("jumpInPlace is goto, then spendGas, on the same state", UnitTest, VMTest) {
    forAll(getProgramStateGen(), Gen.choose(0, 1 << 20), gasGen) { (state, dest, gas) =>
      val snapshot = state.copy()
      val pcBefore = state.pc
      val expected = state.goto(dest).spendGas(gas)
      val out = state.jumpInPlace(dest, gas)
      (out eq state) shouldBe true
      out shouldEqual expected
      (snapshot.pc, snapshot.gas) shouldEqual ((pcBefore, expected.gas + gas))
    }
  }

  test(
    "step, goto and spendGas still return a new state and leave the one they were called on alone",
    UnitTest,
    VMTest
  ) {
    forAll(getProgramStateGen(), Gen.choose(0, 33), gasGen) { (state, n, gas) =>
      val (pc, left) = (state.pc, state.gas)
      for out <- Seq(state.step(n), state.goto(n), state.spendGas(gas)) do (out eq state) shouldBe false
      (state.pc, state.gas) shouldEqual ((pc, left))
    }
  }

  // The widest opcode set of each chain: every instruction the one-copy path can be reached with.
  private val configs = Seq(
    "Osaka" -> EvmConfig.PhoenixConfigBuilder(blockchainConfig).copy(opCodeList = EvmConfig.OsakaOpCodes),
    "ETC Bastion + Olympia Zero" -> EvmConfig
      .PhoenixConfigBuilder(blockchainConfig)
      .copy(opCodeList = EvmConfig.WaspOpCodes)
  )

  for (fork, config) <- configs do
    val stackOnly = config.opCodes.collect { case op: StackOnlyOp => op }

    test(s"$fork: a stack-only instruction changes nothing but the stack, the pc and the gas", UnitTest, VMTest) {
      stackOnly should not be empty
      val stateGen = getProgramStateGen(
        // 17 to 30 of a 1,024-slot stack: deep enough for DUP16/SWAP16, never full, so no instruction here fails
        stackGen = getStackGen(minElems = 17, maxElems = 30, maxSize = Stack.DefaultMaxSize),
        codeGen = getByteStringGen(0, 40),
        evmConfig = config
      )
      for op <- stackOnly do
        forAll(stateGen) { stateIn =>
          // snapshot-before-execute: the step changes the stack and memory in place; `before` keeps both, so the
          // comparison below also shows a stack-only instruction leaves memory as it was
          val before = MemoryTestOps.frozen(stateIn)
          val stateOut = op.execute(stateIn)
          stateOut.error shouldBe None
          val pcIncrement = op match
            case push: PushOp => push.i + 2
            case _            => 1
          // spec 039 S1: the step advanced `stateIn` itself; `before` is a copy and kept the pc and gas it started with
          (stateOut eq stateIn) shouldBe true
          stateOut.pc shouldEqual before.pc + pcIncrement
          stateOut shouldEqual before.withStack(stateOut.stack).step(pcIncrement).spendGas(before.gas - stateOut.gas)
        }
    }
