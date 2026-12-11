package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65Verify
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65VerifyAddr

/** Elysium combined with the rest of the ETC schedule: Wasp's rules, and the fork id over a real ladder. */
class ElysiumMldsa65ScheduleSpec extends AnyFunSuite with Matchers:
  private lazy val shipped = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private lazy val mordor: BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig("fukuii.blockchains.mordor"))
  private def withSchedule(text: String): BlockchainConfig =
    mordor.copy(etcForkSchedule = EtcForkSchedule.fromConfig(ConfigFactory.parseString(text), NetworkType.ETC))
  private val genesis = ByteString(Array.fill[Byte](32)(7))
  private def forkId(config: BlockchainConfig, head: BigInt) = ForkId.create(genesis, 0L, config)(head)

  private def contractsAt(config: BlockchainConfig, number: BigInt) =
    PrecompiledContracts.getContracts(EvmConfig.forBlock(number, Timestamp(0L), config), number)

  test("Wasp and Elysium together, in any order: Elysium adds only 0x13 to the set", UnitTest, VMTest) {
    val spiral = mordor.forkBlockNumbers.spiralBlockNumber
    val wasp = spiral + 1000
    Seq(wasp - 1, wasp, wasp + 1).foreach { elysium =>
      withClue(s"Elysium at ${elysium - wasp} from Wasp: ") {
        val both = withSchedule(s"wasp-block-number = $wasp\nelysium-block-number = $elysium")
        val head = wasp.max(elysium)
        // Wasp adds no precompile (B-924), so the set is Phoenix's plus Elysium's.
        contractsAt(both, head) shouldBe
          (PrecompiledContracts.istanbulPhoenixContracts + (Mldsa65VerifyAddr -> Mldsa65Verify))
        contractsAt(both, wasp).contains(Mldsa65VerifyAddr) shouldBe (elysium <= wasp)
        // Each fork brings only its own rules: Wasp's are not switched on by Elysium, nor the reverse.
        def evm(n: BigInt) = EvmConfig.forBlock(n, Timestamp(0L), both)
        evm(wasp - 1).eip1153Enabled shouldBe false
        evm(head).eip1153Enabled shouldBe true
      }
    }
  }

  test("Elysium alone after Spiral adds only 0x13 to the Spiral set", UnitTest, VMTest) {
    val spiral = mordor.forkBlockNumbers.spiralBlockNumber
    val config = withSchedule(s"elysium-block-number = ${spiral + 10}")
    val before = contractsAt(config, spiral + 9)
    before.contains(Mldsa65VerifyAddr) shouldBe false
    contractsAt(config, spiral + 10) shouldBe (before + (Mldsa65VerifyAddr -> Mldsa65Verify))
  }

  test(
    "over the Mordor ladder, an Elysium block on an existing fork block does not change the fork id",
    UnitTest,
    VMTest
  ) {
    val spiral = mordor.forkBlockNumbers.spiralBlockNumber
    val shared = withSchedule(s"elysium-block-number = $spiral")
    Seq(BigInt(0), spiral - 1, spiral, spiral + 1).foreach { head =>
      withClue(s"head $head: ")(forkId(shared, head) shouldBe forkId(mordor, head))
    }
  }

  test("over the Mordor ladder, an Elysium block after Spiral is the next fork, then folds in", UnitTest, VMTest) {
    val spiral = mordor.forkBlockNumbers.spiralBlockNumber
    val elysium = spiral + 12345
    val config = withSchedule(s"elysium-block-number = $elysium")
    // Before Spiral nothing changes except what the next-fork field can see; after Spiral, Elysium is announced.
    forkId(config, spiral - 1) shouldBe forkId(mordor, spiral - 1)
    forkId(config, spiral) shouldBe forkId(mordor, spiral).copy(next = Some(elysium))
    forkId(config, elysium - 1) shouldBe forkId(mordor, spiral).copy(next = Some(elysium))
    val after = forkId(config, elysium)
    after.next shouldBe None
    after.hash should not be forkId(mordor, elysium).hash
  }

  test("an Elysium block before Spiral is inserted into the ladder in order", UnitTest, VMTest) {
    val spiral = mordor.forkBlockNumbers.spiralBlockNumber
    val elysium = spiral - 1
    val config = withSchedule(s"elysium-block-number = $elysium")
    forkId(config, elysium - 1).next shouldBe Some(elysium)
    forkId(config, elysium).next shouldBe Some(spiral)
    forkId(config, spiral).hash should not be forkId(mordor, spiral).hash
  }

  test("Elysium by block cannot be scheduled through a ForkActivation timestamp either", UnitTest, VMTest) {
    intercept[IllegalArgumentException] {
      EtcForkSchedule.validate(EtcForkSchedule(elysium = Some(ForkActivation.AtTimestamp(1L))), NetworkType.ETC)
    }
  }
