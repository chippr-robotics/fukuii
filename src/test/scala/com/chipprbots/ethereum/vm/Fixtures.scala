package com.chipprbots.ethereum.vm

import com.chipprbots.ethereum.domain.ChainId

object Fixtures:

  val ConstantinopleBlockNumber = 200
  val PetersburgBlockNumber = 400
  val PhoenixBlockNumber = 600
  val IstanbulBlockNumber = 600
  val MagnetoBlockNumber = 700
  val BerlinBlockNumber = 700
  val MystiqueBlockNumber = 800
  val SpiralBlockNumber = 900

  /** A block past Spiral, for the configs built with the ETC fork overlays below (spec 032; it was Olympia's block
    * until slice 6 retired Olympia).
    */
  val PostSpiralBlockNumber = 1000
  val OlympiaBlockNumber = PostSpiralBlockNumber

  val blockchainConfig: BlockchainConfigForEvm = BlockchainConfigForEvm(
    // block numbers are irrelevant
    frontierBlockNumber = 0,
    homesteadBlockNumber = 0,
    eip150BlockNumber = 0,
    eip160BlockNumber = 0,
    eip161BlockNumber = 0,
    byzantiumBlockNumber = 0,
    constantinopleBlockNumber = ConstantinopleBlockNumber,
    istanbulBlockNumber = IstanbulBlockNumber,
    maxCodeSize = Some(24576),
    accountStartNonce = 0,
    atlantisBlockNumber = 0,
    aghartaBlockNumber = 0,
    petersburgBlockNumber = PetersburgBlockNumber,
    phoenixBlockNumber = PhoenixBlockNumber,
    magnetoBlockNumber = MagnetoBlockNumber,
    berlinBlockNumber = BerlinBlockNumber,
    mystiqueBlockNumber = MystiqueBlockNumber,
    spiralBlockNumber = SpiralBlockNumber,
    olympiaBlockNumber = OlympiaBlockNumber,
    chainId = ChainId(0x3d)
  )

  /** Bastion (ECIP-1130) on Spiral: TLOAD/TSTORE, MCOPY, CLZ, EIP-6780, BLS12-381, P256VERIFY, the MODEXP bound and
    * repricing.
    */
  lazy val bastionConfig: EvmConfig = EvmConfig.BastionOverlay(EvmConfig.SpiralConfigBuilder(blockchainConfig))

  /** Olympia Zero (ECIPs PR #592) on Spiral: BASEFEE. */
  lazy val olympiaZeroConfig: EvmConfig = EvmConfig.OlympiaZeroOverlay(EvmConfig.SpiralConfigBuilder(blockchainConfig))

  /** Bastion and Olympia Zero on Spiral: the retired Olympia bundle's opcode table and precompile set, without EIP-7702
    * (Frames', spec 032 Q2) and without EIP-7623 / EIP-7825.
    */
  lazy val bastionZeroConfig: EvmConfig = EvmConfig.OlympiaZeroOverlay(bastionConfig)
