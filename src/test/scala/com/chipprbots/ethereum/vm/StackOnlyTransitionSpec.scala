package com.chipprbots.ethereum.vm

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Generators.*

import Fixtures.blockchainConfig

/** The one-copy transitions that the stack-only instructions and JUMP/JUMPI use, against the two-step composition they
  * replace (`step`/`goto`, then `spendGas`). Since spec 021 S3 the stack changes in place, so the transitions no longer
  * carry it. In the two transition tests both sides share the input's stack, so their equality says nothing about the
  * stack: the substantive check there is the `eq` one, that the transition keeps the same live stack object rather than
  * copying it.
  *
  * The per-instruction results themselves are pinned by OpCodeFunSpec (every field but gas) and OpCodeGasSpec (gas),
  * which predate the one-copy path and run unchanged against it.
  */
class StackOnlyTransitionSpec extends AnyFunSuite with Matchers with ScalaCheckPropertyChecks:

  private val gasGen: Gen[BigInt] = getBigIntGen(0, UInt256.MaxValue.toBigInt)

  test("stepAndSpendGas is step, then spendGas, sharing the stack", UnitTest, VMTest) {
    forAll(getProgramStateGen(), Gen.choose(0, 33), gasGen) { (state, pcIncrement, gas) =>
      val out = state.stepAndSpendGas(pcIncrement, gas)
      out shouldEqual state.step(pcIncrement).spendGas(gas)
      (out.stack eq state.stack) shouldBe true
    }
  }

  test("jumpAndSpendGas is goto, then spendGas, sharing the stack", UnitTest, VMTest) {
    forAll(getProgramStateGen(), Gen.choose(0, 1 << 20), gasGen) { (state, dest, gas) =>
      val out = state.jumpAndSpendGas(dest, gas)
      out shouldEqual state.goto(dest).spendGas(gas)
      (out.stack eq state.stack) shouldBe true
    }
  }

  // The widest opcode set of each chain: every instruction the one-copy path can be reached with.
  private val configs = Seq(
    "Osaka" -> EvmConfig.PhoenixConfigBuilder(blockchainConfig).copy(opCodeList = EvmConfig.OsakaOpCodes),
    "ETC Bastion + Olympia Zero" -> EvmConfig
      .PhoenixConfigBuilder(blockchainConfig)
      .copy(opCodeList = EvmConfig.EtcBastionZeroOpCodes)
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
          stateOut.pc shouldEqual stateIn.pc + pcIncrement
          stateOut shouldEqual before.withStack(stateOut.stack).stepAndSpendGas(pcIncrement, before.gas - stateOut.gas)
        }
    }
