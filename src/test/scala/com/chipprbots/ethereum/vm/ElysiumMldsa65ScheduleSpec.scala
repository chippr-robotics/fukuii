package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65Verify
import com.chipprbots.ethereum.vm.PrecompiledContracts.Mldsa65VerifyAddr

/** Elysium combined with the rest of the ETC schedule: Fork 1's precompile set, and the fork id over a real ladder. */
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

  test("Fork 1 and Elysium together: the Fork 1 set plus 0x13, nothing dropped", UnitTest, VMTest) {
    val spiral = mordor.forkBlockNumbers.spiralBlockNumber
    val fork1 = spiral + 1000
    Seq(fork1 - 1, fork1, fork1 + 1).foreach { elysium =>
      withClue(s"Elysium at ${elysium - fork1} from Fork 1: ") {
        val both = withSchedule(s"etc-fork-1-block-number = $fork1\nelysium-block-number = $elysium")
        val head = fork1.max(elysium)
        contractsAt(both, head) shouldBe (PrecompiledContracts.etcFork1Contracts + (Mldsa65VerifyAddr -> Mldsa65Verify))
        val bls = (0x0b to 0x11).map(Address(_))
        val atFork1Only = contractsAt(both, fork1)
        bls.foreach(atFork1Only.contains(_) shouldBe true)
        atFork1Only.contains(PrecompiledContracts.P256VerifyAddr) shouldBe true
        atFork1Only.contains(Mldsa65VerifyAddr) shouldBe (elysium <= fork1)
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
