package com.chipprbots.ethereum.consensus.validators

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PoSBlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderExtraFieldsError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.UnexpectedWithdrawalsRootError
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostCancun
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

/** B-711: an ETH header before Shanghai must not carry a withdrawals root, on the import path's header validators
  * (go-ethereum v1.17.11 consensus/beacon verifyHeader: "invalid withdrawalsHash: have %x, expected nil";
  * consensus/ethash verifyHeader refuses any withdrawalsHash). The body side (withdrawals without a header root) is
  * StdBlockValidator's, go-ethereum core/block_validator.go ValidateBody.
  *
  * London at block 1, merged at genesis (terminal total difficulty 0), Shanghai at timestamp 5000.
  */
// scalastyle:off magic.number
class PreShanghaiWithdrawalsHeaderSpec
    extends AnyWordSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val ShanghaiTs: Long = 5000L

  implicit val config: BlockchainConfig = blockchainConfig
    .copy(
      networkType = NetworkType.ETH,
      terminalTotalDifficulty = Some(BigInt(0)),
      forkTimestamps = ForkTimestamps(shanghaiTimestamp = Some(ShanghaiTs))
    )
    .withUpdatedForkBlocks(_.copy(londonBlockNumber = BigInt(1), olympiaGasLimitElasticity = None))

  private val withdrawalsRoot: ByteString = Fixtures.Blocks.ValidBlock.header.stateRoot.value
  private val GasLimit: BigInt = BigInt(8_000_000)
  private val ParentBaseFee: BigInt = BaseFeeCalculator.InitialBaseFee

  private val parent: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(BigInt(10)),
      gasLimit = GasAmount(GasLimit),
      gasUsed = GasAmount.Zero,
      unixTimestamp = Timestamp(1000L),
      difficulty = Difficulty.Zero,
      nonce = ByteString(Array.fill[Byte](8)(0)),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      extraData = ByteString("test".getBytes),
      extraFields = HefPostOlympia(ParentBaseFee)
    )

  /** The parent of a header at `timestamp`: one second earlier, so the child is a valid timestamp successor. */
  private def parentAt(timestamp: Long): BlockHeader = parent.copy(unixTimestamp = Timestamp(timestamp - 1))

  /** A child of [[parentAt]] with the given extra-fields shape, at the base fee EIP-1559 derives from the parent. */
  private def child(timestamp: Long, shape: BigInt => HeaderExtraFields): BlockHeader =
    val p = parentAt(timestamp)
    p.copy(
      parentHash = p.hash,
      number = BlockNumber(p.number.value + 1),
      unixTimestamp = Timestamp(timestamp),
      extraFields = shape(BaseFeeCalculator.calcBaseFee(p, config))
    )

  private def validate(header: BlockHeader) =
    DifficultyAgnosticValidator.validate(header, parentAt(header.unixTimestamp.toLong))

  "an ETH header before Shanghai" should {
    "be refused when it carries a withdrawals root (17-field shape)" taggedAs (UnitTest, ConsensusTest) in {
      val header = child(2000L, HefPostShanghai(_, withdrawalsRoot))
      validate(header) shouldBe Left(UnexpectedWithdrawalsRootError(withdrawalsRoot))
      UnexpectedWithdrawalsRootError(withdrawalsRoot).toString shouldBe
        s"invalid withdrawalsHash: have ${Hex.toHexString(withdrawalsRoot.toArray)}, expected nil"
    }

    "be refused when a later shape carries the withdrawals root (20-field Cancun shape)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val header = child(2000L, HefPostCancun(_, withdrawalsRoot, BigInt(0), BigInt(0), withdrawalsRoot))
      validate(header) shouldBe Left(UnexpectedWithdrawalsRootError(withdrawalsRoot))
    }

    "be refused by the post-merge validator as well" taggedAs (UnitTest, ConsensusTest) in {
      val header = child(2000L, HefPostShanghai(_, withdrawalsRoot))
      PoSBlockHeaderValidator.validate(header, parentAt(2000L)) shouldBe
        Left(UnexpectedWithdrawalsRootError(withdrawalsRoot))
    }

    "be accepted without a withdrawals root (the London shape, as pre-merge PoW blocks have)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      validate(child(2000L, HefPostOlympia(_))) shouldBe Right(BlockHeaderValid)
    }
  }

  "an ETH header from Shanghai on" should {
    "be accepted with a withdrawals root" taggedAs (UnitTest, ConsensusTest) in {
      validate(child(ShanghaiTs, HefPostShanghai(_, withdrawalsRoot))) shouldBe Right(BlockHeaderValid)
      val header = child(ShanghaiTs, HefPostShanghai(_, withdrawalsRoot))
      PoSBlockHeaderValidator.validate(header, parentAt(ShanghaiTs)) shouldBe Right(BlockHeaderValid)
    }
  }

  "an ETC header" should {
    "keep the ETC arm's refusal of the 17-field shape (no withdrawals on ETC)" taggedAs (UnitTest, ConsensusTest) in {
      val etc = config.copy(networkType = NetworkType.ETC)
      val header = child(2000L, HefPostShanghai(_, withdrawalsRoot))
      DifficultyAgnosticValidator.validate(header, parentAt(2000L))(using etc).left.toOption.get shouldBe
        a[HeaderExtraFieldsError]
    }
  }
// scalastyle:on magic.number
