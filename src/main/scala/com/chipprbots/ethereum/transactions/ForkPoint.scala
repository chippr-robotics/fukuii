package com.chipprbots.ethereum.transactions

import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** The coordinates a fork predicate reads: a block's number and its timestamp (spec 032 FR-005). An ETC fork from
  * Bastion on may activate by either, so a decision about a block needs both, whichever kind the chain configured.
  */
final case class ForkPoint(number: BigInt, timestamp: Timestamp)

object ForkPoint:

  /** A block's own coordinates: for a decision about a block that exists, or is being built with its header in hand (a
    * call's block, a simulated block, a block being executed).
    */
  def of(header: BlockHeader): ForkPoint = ForkPoint(header.number.value, header.unixTimestamp)

  /** The pending-block proxy (spec 032 D6, forge § 1): the block after `head`, before it is built. Its number is known,
    * `head.number + 1`; its timestamp is not, and the head's stands in for it. That is a lower bound (a child's
    * timestamp is above its parent's), so a timestamp fork counts as active once the head has reached it, the first
    * block a transaction sent now can certainly enter under it, and a block fork exactly from the block it activates
    * in.
    */
  def pending(head: BlockHeader): ForkPoint = ForkPoint(head.number.value + 1, head.unixTimestamp)

  /** Where the pool's admission rules and the RPCs that build a transaction for the chain head (send, sign, fill) read
    * the fork rules, for a chain head `head`.
    *
    *   - ETC: [[pending]]. A transaction admitted now is for the next block, and from Bastion on that block's fork may
    *     be decided by its number or by its timestamp, so both are read, at the pending block (spec 032 D6).
    *   - ETH: the head's own ([[of]]), unchanged by spec 032: go-ethereum's pool judges a transaction by the head's
    *     rules (`txpool.ValidateTransaction`: `Config.Rules(head.Number, ..., head.Time)`), and `setFeeDefaults` by
    *     `IsLondon(head.Number)`.
    */
  def admission(head: BlockHeader)(using cfg: BlockchainConfig): ForkPoint =
    if cfg.networkType == NetworkType.ETH then of(head) else pending(head)

  /** The base fee a transaction is priced against at [[admission]]: the head's, as before; and where the head is before
    * the fee market but the admission point is not (ETC, the head one block before a fee-market activation), the base
    * fee the fork block will carry, by the function import's header validation recomputes it with
    * (`BaseFeeCalculator.calcBaseFee`, from the head as its parent). `None` where neither has a fee market.
    *
    * On ETH the admission point is the head, so the second case never arises and this is `head.baseFee`.
    */
  def admissionBaseFee(head: BlockHeader)(using cfg: BlockchainConfig): Option[BigInt] =
    head.baseFee.orElse {
      val at = admission(head)
      val activatesNext =
        !cfg.isFeeMarketActive(head.number.value, head.unixTimestamp) && cfg.isFeeMarketActive(at.number, at.timestamp)
      Option.when(activatesNext)(BaseFeeCalculator.calcBaseFee(head, cfg))
    }
