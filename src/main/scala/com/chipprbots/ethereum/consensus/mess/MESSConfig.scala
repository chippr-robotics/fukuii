package com.chipprbots.ethereum.consensus.mess

/** Configuration for MESS (Modified Exponential Subjective Scoring).
  *
  * ECBP-1100 defines block-based activation windows per network:
  *   - Mordor: activate=2,380,000 deactivate=10,400,000
  *   - ETC Mainnet: activate=11,380,000 deactivate=19,250,000
  *
  * A second window opens only where a chain sets `mess.ecbp1100-reactivate-block-number`: no fork reactivates MESS (spec
  * 032 Q3), and the key no longer falls back to `olympia-block-number`.
  *
  * @param enabled
  *   Master switch for MESS scoring. Both enabled=true AND the block must be within an active window for MESS to apply.
  * @param activationBlock
  *   Block at which the first MESS window opens (inclusive). None means open from block 0.
  * @param deactivationBlock
  *   Block at which the first MESS window closes (exclusive). None means never closes.
  * @param reactivationBlock
  *   Block at which MESS re-opens (inclusive), from `ecbp1100-reactivate-block-number`. None means no second window.
  */
case class MESSConfig(
    enabled: Boolean = false,
    activationBlock: Option[BigInt] = None,
    deactivationBlock: Option[BigInt] = None,
    reactivationBlock: Option[BigInt] = None
):

  /** True when MESS is active at `blockNumber`.
    *
    * Active in the first window [activationBlock, deactivationBlock) OR in the second window
    * [reactivationBlock, ∞).
    */
  def isActiveAtBlock(blockNumber: BigInt): Boolean =
    enabled && (firstWindowActive(blockNumber) || reactivationBlock.exists(blockNumber >= _))

  private def firstWindowActive(blockNumber: BigInt): Boolean =
    activationBlock.forall(blockNumber >= _) && deactivationBlock.forall(blockNumber < _)
