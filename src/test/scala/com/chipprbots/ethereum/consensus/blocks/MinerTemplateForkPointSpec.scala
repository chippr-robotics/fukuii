package com.chipprbots.ethereum.consensus.blocks

import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.blocks.Ommers
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** Spec 032 slice 5 (T051): the miner's template header and its transaction filter are judged at one point, the block's
  * own (number, timestamp), chosen before either gate runs. The ECIP-1122 tip filter prices transactions against the
  * template header's own base fee, the value import recomputes and BASEFEE reads (proposer-import-parity Rule 1), and
  * applies exactly where the header carries one, on ETH. On ETC the template carries Olympia Zero's pinned base fee
  * from the fork block and no tip floor applies (spec 032 T060: `min-tip` is unread on ETC; the retired Olympia applied
  * it).
  */
// scalastyle:off magic.number
class MinerTemplateForkPointSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private val OlympiaAt: BigInt = 30_000_000

  private lazy val mordor: BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig("fukuii.blockchains.mordor"))

  /** Mordor with Olympia Zero at `OlympiaAt`. */
  given cfg: BlockchainConfig =
    mordor.copy(etcForkSchedule = EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(OlympiaAt))))

  /** The contrast: an ETH-family config with London at `OlympiaAt` and Mordor's 1 gwei `min-tip`. */
  private lazy val london: BlockchainConfig =
    mordor
      .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
      .withUpdatedForkBlocks(_.copy(londonBlockNumber = OlympiaAt))

  private class Generator
      extends BlockGeneratorSkeleton(
        MiningConfig(
          protocol = Protocol.PoW,
          coinbase = Address(42),
          headerExtraData = ByteString.empty,
          blockCacheSize = 1,
          miningEnabled = false,
          gasLimitTarget = 8_000_000,
          notifyUrls = Seq.empty,
          staleThreshold = 7,
          recommitInterval = 0.seconds
        ),
        new DifficultyCalculator:
          def calculateDifficulty(blockNumber: BigInt, blockTimestamp: Timestamp, parent: BlockHeader)(implicit
              blockchainConfig: BlockchainConfig
          ): Difficulty = Difficulty(BigInt(1))
      ):
    type X = Ommers
    override protected def newBlockBody(transactions: Seq[SignedTransaction], x: Ommers): BlockBody =
      BlockBody(transactions, Nil)
    override protected def prepareHeader(
        blockNumber: BigInt,
        parent: Block,
        beneficiary: Address,
        blockTimestamp: Timestamp,
        x: Ommers
    )(implicit blockchainConfig: BlockchainConfig): BlockHeader =
      defaultPrepareHeader(blockNumber, parent, beneficiary, blockTimestamp, x)
    def emptyX: Ommers = Nil
    def generateBlock(
        parent: Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        x: Ommers,
        initialWorldStateBeforeExecution: Option[com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy]
    )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =
      throw new UnsupportedOperationException("not needed")
    def withBlockTimestampProvider(btp: BlockTimestampProvider): TestBlockGenerator =
      throw new UnsupportedOperationException("not needed")

    /** The template header and the transactions the miner would put under it, as `prepareBlock` derives them. */
    def template(parent: Block, txs: Seq[SignedTransaction], ts: Timestamp)(using
        c: BlockchainConfig
    ): (BlockHeader, Seq[SignedTransaction]) =
      val header = prepareHeader(parent.header.number.value + 1, parent, Address(42), ts, Nil)
      val baseFee = header.baseFee.getOrElse(BigInt(0))
      (header, prepareTransactions(txs, header.gasLimit, baseFee, header.number.value, header.unixTimestamp))

  private val keyPair = crypto.generateKeyPair(new SecureRandom())

  private def legacy(nonce: BigInt, gasPrice: BigInt): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(nonce, GasPrice(gasPrice), GasAmount(21000), Some(Address(1)), 0, ByteString.empty),
      keyPair,
      Some(cfg.chainId.value)
    )

  private def parentAt(number: BigInt): Block =
    val block = Fixtures.Blocks.ValidBlock.block
    block.copy(header = block.header.copy(number = BlockNumber(number), gasLimit = GasAmount(8_000_000)))

  "The miner's template" should "carry the base fee and apply the tip floor against it from the fork block (ETH London)" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    val parent = parentAt(OlympiaAt - 1)
    val expected = BaseFeeCalculator.calcBaseFee(parent.header, london)
    val paysTip = legacy(0, expected + london.minTip)
    val paysNoTip = legacy(0, expected)

    val (header, kept) = new Generator().template(parent, Seq(paysNoTip, paysTip), Timestamp(1_000))(using london)
    header.baseFee shouldBe Some(expected)
    kept shouldBe Seq(paysTip)
  }

  it should "carry Olympia Zero's pinned base fee from the fork block, and apply no tip floor on ETC" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    val parent = parentAt(OlympiaAt - 1)
    val paysOneWei = legacy(0, BigInt(1))
    val (header, kept) = new Generator().template(parent, Seq(paysOneWei), Timestamp(1_000))
    header.baseFee shouldBe Some(BaseFeeCalculator.PinnedZeroBaseFee)
    cfg.minTip should be > BigInt(1) // Mordor's 1 gwei, configured and unread on ETC
    kept shouldBe Seq(paysOneWei)
  }

  it should "carry no base fee and apply no tip floor the block before" taggedAs (UnitTest, OlympiaTest) in {
    val parent = parentAt(OlympiaAt - 2)
    val tx = legacy(0, BigInt(1))
    val (header, kept) = new Generator().template(parent, Seq(tx), Timestamp(1_000))
    header.baseFee shouldBe None
    kept shouldBe Seq(tx)
  }
