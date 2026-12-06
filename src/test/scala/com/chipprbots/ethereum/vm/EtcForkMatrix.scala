package com.chipprbots.ethereum.vm

import com.typesafe.config.ConfigFactory

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** Spec 021 C14: the ETC (config, block) matrix.
  *
  * The ETC chain config exactly as shipped (`etc-chain.conf`), with one block in each era, and Bastion and Olympia Zero
  * activated together at a test block because mainnet has scheduled neither (spec 032 slice 6: the era was Olympia's
  * until Olympia was retired; Bastion plus Zero is Olympia's opcode table and precompile set, without EIP-7702).
  * SSTORE's path and the EIP-2929 access costs are chosen from the HEADER's block number (`etcForkForBlockNumber`), not
  * from the `EvmConfig` builder, so a pin that must hold on ETC runs each era as a pair: the config `forBlock` selects
  * there, and a header at that number. The builders alone (`Fixtures.blockchainConfig`) never reach the pre-Phoenix
  * SSTORE path or the pre-Magneto access costs.
  *
  * Used by F03 to F05 (EtcOpCodeEdgeRowsSpec), F07 (OpCodeContractSpec), and from S3 on by W04 to W06.
  */
// scalastyle:off magic.number
object EtcForkMatrix:

  /** ETC mainnet as shipped: chain id 61, nothing scheduled after Spiral. */
  val shipped: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.etc"))

  /** Above Spiral (19,250,000). Any block past Spiral selects the same Bastion + Zero rules; only a test value. */
  val BastionZeroTestBlock: BigInt = 20_000_000

  /** The shipped config with Bastion and Olympia Zero at [[BastionZeroTestBlock]]. Every fork number is the shipped
    * one.
    */
  val etcConfig: BlockchainConfig = shipped.copy(etcForkSchedule =
    EtcForkSchedule(
      bastion = Some(ForkActivation.AtBlock(BastionZeroTestBlock)),
      olympiaZero = Some(ForkActivation.AtBlock(BastionZeroTestBlock))
    )
  )

  /** The ladder's part of [[etcConfig]]: the block forks, for `EvmConfig.forBlock(number, BlockchainConfigForEvm)`,
    * which applies no ETC fork overlay (Bastion, Zero).
    */
  val blockchainConfig: BlockchainConfigForEvm = BlockchainConfigForEvm(shipped)

  /** A base fee in the test header, so BASEFEE has something to push. A real Olympia Zero header carries 0
    * (BastionOlympiaZeroMatrixSpec); the opcode reads whatever the header holds.
    */
  val TestHeaderBaseFee: BigInt = BigInt(1_000_000_000)

  /** One era: the config `forBlock` selects at `block` (with the ETC fork overlays), and a header at that number. */
  final case class Era(name: String, block: BigInt):
    val header: BlockHeader =
      BlockFixtures.ValidBlock.header.copy(
        number = BlockNumber(block),
        extraFields = if block >= BastionZeroTestBlock then HefPostOlympia(TestHeaderBaseFee) else HefEmpty
      )
    val evmConfig: EvmConfig = EvmConfig.forBlock(block, header.unixTimestamp, etcConfig)
    override def toString: String = s"ETC $name (block $block)"

  private val forks = shipped.forkBlockNumbers

  val Frontier: Era = Era("Frontier", 1_000_000) // below Homestead, 1,150,000
  val Homestead: Era = Era("Homestead", 2_000_000) // 1,150,000 to 2,500,000: pre-EIP-150
  val PostEip150: Era = Era("EIP-150/EIP-160", 5_000_000) // 2,500,000 to 8,772,000
  val Atlantis: Era = Era("Atlantis", forks.atlantisBlockNumber)
  val Agharta: Era = Era("Agharta", forks.aghartaBlockNumber)
  val Phoenix: Era = Era("Phoenix", forks.phoenixBlockNumber)
  val Magneto: Era = Era("Magneto", forks.magnetoBlockNumber)
  val Mystique: Era = Era("Mystique", forks.mystiqueBlockNumber)
  val Spiral: Era = Era("Spiral", forks.spiralBlockNumber)
  val BastionZero: Era = Era("Bastion + Olympia Zero", BastionZeroTestBlock)

  /** Every era, oldest first. */
  val eras: Seq[Era] =
    Seq(Frontier, Homestead, PostEip150, Atlantis, Agharta, Phoenix, Magneto, Mystique, Spiral, BastionZero)

  // The within-era picks above are literals; fail loudly if the shipped config ever moves a boundary past them.
  require(
    shipped.chainId.value == 61 &&
      Frontier.block < forks.homesteadBlockNumber &&
      Homestead.block >= forks.homesteadBlockNumber && Homestead.block < forks.eip150BlockNumber &&
      PostEip150.block >= forks.eip160BlockNumber && PostEip150.block < forks.atlantisBlockNumber &&
      forks.spiralBlockNumber < BastionZeroTestBlock && shipped.etcForkSchedule.isEmpty,
    "EtcForkMatrix: the shipped ETC config no longer matches the matrix's era picks"
  )
