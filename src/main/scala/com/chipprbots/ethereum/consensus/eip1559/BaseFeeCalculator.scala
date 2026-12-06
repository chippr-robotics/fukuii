package com.chipprbots.ethereum.consensus.eip1559

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-1559 baseFee calculation, ported from core-geth consensus/misc/eip1559/eip1559.go.
  *
  * Calculates the baseFee for a block given its parent header. The baseFee adjusts dynamically based on how full the
  * parent block was relative to the gas target (gasLimit / elasticityMultiplier).
  */
object BaseFeeCalculator:
  val InitialBaseFee: BigInt = 1000000000 // 1 gwei
  val ElasticityMultiplier: Int = 2
  val BaseFeeChangeDenominator: Int = 8

  /** Calculate the expected baseFee for a block given its parent.
    *
    * @param parent
    *   the parent block header
    * @param blockchainConfig
    *   blockchain configuration (for fork activation blocks)
    * @return
    *   the expected baseFee for the child block
    */
  def calcBaseFee(parent: BlockHeader, blockchainConfig: BlockchainConfig): BigInt =
    // Olympia Zero (ECIPs PR #592 draft 1 at 60de16d, rule 1): the base fee of every block from the fork block on is
    // PINNED to 0. Not computed from the parent: no InitialBaseFee at the fork block, and none of the update below, whose
    // increase branch would lift a parent at 0 with gasUsed above target to 1 wei (the draft's test case 2, "the one
    // that separates a correct implementation from a floor of zero"). Nor the base-fee floor. A caller asks only for a
    // block the fee market is active in (header shape, validation, miner, RPC all gate on isFeeMarketActive), and on a
    // Zero chain that is Zero's (the retired Olympia bundle is refused at load), so the child's timestamp is not needed here even when
    // Zero activates by timestamp.
    if blockchainConfig.isPinnedZeroBaseFee then PinnedZeroBaseFee
    else computedBaseFee(parent, blockchainConfig)

  /** Olympia Zero's `PINNED_BASE_FEE`. */
  val PinnedZeroBaseFee: BigInt = BigInt(0)

  private def computedBaseFee(parent: BlockHeader, blockchainConfig: BlockchainConfig): BigInt =
    // The parent before the fee market (London on ETH, Olympia Zero on ETC): the activation block's base fee is the initial
    // one (go-ethereum CalcBaseFee: `if !config.IsLondon(parent.Number) { return InitialBaseFee }`).
    val isParentFeeMarket = blockchainConfig.isFeeMarketActive(parent.number.value, parent.unixTimestamp)
    if !isParentFeeMarket then InitialBaseFee
    else
      val parentBaseFee = parent.baseFee.getOrElse(InitialBaseFee)
      val parentGasTarget = parent.gasLimit / ElasticityMultiplier

      if parent.gasUsed == parentGasTarget then parentBaseFee
      else if parent.gasUsed > parentGasTarget then
        // Parent used more gas than target — baseFee increases
        // max(1, parentBaseFee * gasUsedDelta / parentGasTarget / baseFeeChangeDenominator)
        val gasUsedDelta = parent.gasUsed - parentGasTarget
        val baseFeeDelta =
          (parentBaseFee * gasUsedDelta.value / parentGasTarget.value / BaseFeeChangeDenominator).max(1)
        parentBaseFee + baseFeeDelta
      else
        // Parent used less gas than target — baseFee decreases.
        // go-ethereum CalcBaseFee applies NO min-1 floor to the decrease delta: the raw
        // 1/8 step is used as-is and may integer-floor to 0, which HOLDS the base fee constant
        // (e.g. parentBaseFee=7, delta=7/8=0 -> result stays 7, NOT 6). Only the increase branch
        // gets max(1). Only the FINAL result is floored — to baseFeeFloor from chain config
        // (Big0 for ETH; 1 gwei for ETC/Mordor per ECIP-1111). Do NOT add .max(1) here: that
        // off-by-one over-decrements small base fees and forks the ETH chain (INVALID_BASE_FEE).
        // EngineApiService and EthSimulateService call this method; neither carries a copy of it.
        val gasUsedDelta = parentGasTarget - parent.gasUsed
        val baseFeeDelta = parentBaseFee * gasUsedDelta.value / parentGasTarget.value / BaseFeeChangeDenominator
        (parentBaseFee - baseFeeDelta).max(blockchainConfig.baseFeeFloor)
