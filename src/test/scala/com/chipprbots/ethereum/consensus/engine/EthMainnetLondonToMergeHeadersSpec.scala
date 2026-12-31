package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.PosHeaderFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures.pairs
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderBaseFeeError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderDifficultyError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderGasLimitError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderPoWError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Real Ethereum mainnet headers from London to the merge through the validator mainnet's import uses
  * ([[TransitionBlockHeaderValidator]]) on the shipped config, Ethash seals included (B-1316).
  *
  * These headers stand for a whole-range run made by hand on 2026-12-31: all 2,572,394 headers from 12,965,000 to
  * 15,537,393 passed every rule but the seal, and the seals of 181 headers passed, at least two in each of the 86
  * epochs.
  */
class EthMainnetLondonToMergeHeadersSpec extends AnyFlatSpec with Matchers:

  implicit private val eth: BlockchainConfig = PosHeaderFixtures.mainnetConfig

  private val forks = PosHeaderFixtures.mainnetLondonToMerge

  private def check(child: BlockHeader, parent: BlockHeader)(implicit
      config: BlockchainConfig
  ): Either[BlockHeaderError, BlockHeaderValid] =
    TransitionBlockHeaderValidator.validate(child, hash => Option.when(hash == parent.hash.value)(parent))

  private def at(number: Int): (BlockHeader, BlockHeader) =
    (PosHeaderFixtures.at(forks, number), PosHeaderFixtures.at(forks, number - 1))

  "Mainnet's import validator" should "accept the real headers at London and both glacier forks, seals checked" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val linked = pairs(forks)
    linked.map(_._2.number.value.toInt) shouldBe
      Seq(12_965_000, 12_965_001, 13_773_000, 13_773_001, 15_050_000, 15_050_001)
    linked.foreach { case (parent, child) =>
      withClue(s"block ${child.number}: ")(check(child, parent) shouldBe Right(BlockHeaderValid))
    }
  }

  it should "accept the terminal proof-of-work block and the first proof-of-stake block" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val merge = PosHeaderFixtures.mainnet
    Seq(15_537_393, 15_537_394).foreach { n =>
      withClue(s"block $n: ") {
        check(PosHeaderFixtures.at(merge, n), PosHeaderFixtures.at(merge, n - 1)) shouldBe Right(BlockHeaderValid)
      }
    }
  }

  it should "need London's one-time doubling of the gas limit" taggedAs (UnitTest, ConsensusTest) in {
    val (london, parent) = at(12_965_000)
    val undoubled = eth.copy(forkBlockNumbers = eth.forkBlockNumbers.copy(olympiaGasLimitElasticity = None))
    check(london, parent)(using undoubled) shouldBe Left(HeaderGasLimitError)
  }

  it should "refuse a real header with its difficulty, base fee, nonce or mix hash altered" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // The terminal block: its Ethash cache is the one the test before last built.
    val child = PosHeaderFixtures.at(PosHeaderFixtures.mainnet, 15_537_393)
    val parent = PosHeaderFixtures.at(PosHeaderFixtures.mainnet, 15_537_392)
    val baseFee = child.baseFee.get
    check(child.copy(difficulty = child.difficulty + Difficulty(1)), parent) shouldBe Left(HeaderDifficultyError)
    check(child.copy(extraFields = HefPostOlympia(baseFee + 1)), parent) should matchPattern {
      case Left(HeaderBaseFeeError(_)) =>
    }
    check(child.copy(nonce = ByteString(new Array[Byte](8))), parent) shouldBe Left(HeaderPoWError)
    check(child.copy(mixHash = parent.mixHash), parent) shouldBe Left(HeaderPoWError)
  }
