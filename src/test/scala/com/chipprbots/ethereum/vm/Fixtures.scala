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
    chainId = ChainId(0x3d)
  )

  /** ETC Fork 1 (B-760) on Spiral: TLOAD/TSTORE, MCOPY, CLZ, BASEFEE, EIP-6780, BLS12-381, P256VERIFY, the MODEXP bound
    * and repricing, and EIP-7702's delegation rules. The retired Olympia bundle's opcode table and precompile set, with
    * EIP-7702 and without EIP-7623 / EIP-7825 (ETC Fork 2's, which are not EVM rules).
    */
  lazy val etcFork1Config: EvmConfig = EvmConfig.Fork1Overlay(EvmConfig.SpiralConfigBuilder(blockchainConfig))
