package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.domain.ChainId
import com.chipprbots.ethereum.testing.Tags.*

class EvmConfigEtcForkSelectionSpec extends AnyFunSuite:

  val allMaxCfg: BlockchainConfigForEvm = BlockchainConfigForEvm(
    frontierBlockNumber = Long.MaxValue,
    homesteadBlockNumber = Long.MaxValue,
    eip150BlockNumber = Long.MaxValue,
    eip160BlockNumber = Long.MaxValue,
    eip161BlockNumber = Long.MaxValue,
    byzantiumBlockNumber = Long.MaxValue,
    constantinopleBlockNumber = Long.MaxValue,
    istanbulBlockNumber = Long.MaxValue,
    maxCodeSize = None,
    accountStartNonce = 0,
    atlantisBlockNumber = Long.MaxValue,
    aghartaBlockNumber = Long.MaxValue,
    petersburgBlockNumber = Long.MaxValue,
    phoenixBlockNumber = Long.MaxValue,
    magnetoBlockNumber = Long.MaxValue,
    berlinBlockNumber = Long.MaxValue,
    mystiqueBlockNumber = Long.MaxValue,
    spiralBlockNumber = Long.MaxValue,
    olympiaBlockNumber = Long.MaxValue,
    chainId = ChainId(0x3f)
  )

  test("EvmConfig.forBlock prefers Atlantis over Byzantium when activated at same height", UnitTest, VMTest) {
    val cfg = allMaxCfg.copy(byzantiumBlockNumber = 0, atlantisBlockNumber = 0)

    val evmConfig = EvmConfig.forBlock(0, cfg)

    assert(evmConfig.feeSchedule.isInstanceOf[FeeSchedule.AtlantisFeeSchedule])
    assert(evmConfig.opCodeList == EvmConfig.AtlantisOpCodes)
  }

  // Spec 032 slice 6: the ETC ladder ends at Spiral. Olympia, which held the slot after it at olympia-block-number, is
  // retired; ETC's later forks (Bastion, Olympia Zero, Frames) are overlays on the (number, timestamp) forBlock
  // (EvmConfigPerEipFlagsSpec, BastionOlympiaZeroMatrixSpec).
  test("EvmConfig selects SpiralConfigBuilder at every block from Spiral on", UnitTest, VMTest) {
    // Every fork at 0: a fork left at Long.MaxValue would itself be selected at that block.
    val cfg = allMaxCfg.copy(
      frontierBlockNumber = 0,
      homesteadBlockNumber = 0,
      eip150BlockNumber = 0,
      eip160BlockNumber = 0,
      eip161BlockNumber = 0,
      byzantiumBlockNumber = 0,
      atlantisBlockNumber = 0,
      aghartaBlockNumber = 0,
      constantinopleBlockNumber = 0,
      petersburgBlockNumber = 0,
      phoenixBlockNumber = 0,
      istanbulBlockNumber = 0,
      magnetoBlockNumber = 0,
      berlinBlockNumber = 0,
      mystiqueBlockNumber = 0,
      spiralBlockNumber = 0
    )

    for block <- Seq(BigInt(0), BigInt(100), BigInt("1000000000000000000"), BigInt(Long.MaxValue)) do
      val evmConfig = EvmConfig.forBlock(block, cfg)
      assert(evmConfig.feeSchedule.getClass == classOf[FeeSchedule.MystiqueFeeSchedule], s"block $block")
      assert(evmConfig.opCodeList == EvmConfig.SpiralOpCodes, s"block $block")
      assert(!evmConfig.eip7702Enabled && !evmConfig.eip2537Enabled && !evmConfig.eip6780Enabled, s"block $block")
  }

  test("EtcForks.Spiral is the highest enum value", UnitTest, VMTest) {
    assert(BlockchainConfigForEvm.EtcForks.values.max == BlockchainConfigForEvm.EtcForks.Spiral)
  }
