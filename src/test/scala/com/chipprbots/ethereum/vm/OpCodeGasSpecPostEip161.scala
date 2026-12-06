package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256.*
import com.chipprbots.ethereum.vm.Generators.*
import com.chipprbots.ethereum.vm.PersistentStack.*

import Fixtures.blockchainConfig

class OpCodeGasSpecPostEip161 extends AnyFunSuite with OpCodeTesting with Matchers with ScalaCheckPropertyChecks:

  override val config: EvmConfig = EvmConfig.PostEIP161ConfigBuilder(blockchainConfig)

  import config.feeSchedule.*

  test(SELFDESTRUCT) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(elems = 1),
      evmConfig = config
    )

    // Sending refund to a non-existent account
    forAll(stateGen) { stateIn =>
      val (refund, _) = stateIn.stack.popped()
      whenever(stateIn.world.getAccount(Address(refund)).isEmpty && stateIn.ownBalance > 0) {
        val stateOut = op.execute(stateIn.withStack(stateIn.stack.snapshot()).withMemory(stateIn.memory.snapshot()))
        stateOut.gasRefund shouldEqual R_selfdestruct
        verifyGas(G_selfdestruct + G_newaccount, stateIn, stateOut)
      }
    }

    // Sending refund to an already existing account not dead account
    forAll(stateGen) { stateIn =>
      val (refund, _) = stateIn.stack.popped()
      val world = stateIn.world.saveAccount(Address(refund), Account.empty().increaseNonce())
      val updatedStateIn = stateIn.withWorld(world)
      val stateOut = op.execute(
        updatedStateIn.withStack(updatedStateIn.stack.snapshot()).withMemory(updatedStateIn.memory.snapshot())
      )
      verifyGas(G_selfdestruct, updatedStateIn, stateOut)
      stateOut.gasRefund shouldEqual R_selfdestruct
    }

    // Owner account was already selfdestructed
    forAll(stateGen) { stateIn =>
      val (refund, _) = stateIn.stack.popped()
      whenever(stateIn.world.getAccount(Address(refund)).isEmpty && stateIn.ownBalance > 0) {
        val updatedStateIn = stateIn.withAddressToDelete(stateIn.env.ownerAddr)
        val stateOut = op.execute(
          updatedStateIn.withStack(updatedStateIn.stack.snapshot()).withMemory(updatedStateIn.memory.snapshot())
        )
        verifyGas(G_selfdestruct + G_newaccount, updatedStateIn, stateOut)
        stateOut.gasRefund shouldEqual 0
      }
    }
  }
