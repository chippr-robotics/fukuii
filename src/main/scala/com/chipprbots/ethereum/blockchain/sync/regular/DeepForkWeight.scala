package com.chipprbots.ethereum.blockchain.sync.regular

import cats.data.NonEmptyList

import com.chipprbots.ethereum.consensus.PowForkChoice
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight

/** What the weighing of a branch from a deep common block says of it (B-346). */
enum BeyondReachVerdict:
  /** Heavier than this node's chain, not refused by MESS, and every header valid. */
  case Heavier

  /** Not (yet) shown the heavier, by weight or by MESS: more of its headers may show it. */
  case NotHeavier

  /** Heavy enough, and a header of it is not valid: refused, whatever follows. */
  case Invalid(why: String)

/** The weighing of a proof-of-work branch whose common block with this node's chain lies deep below its head (B-346),
  * by stored weights: whether the branch is worth its fetch, and whether this node's state is to be given up for it.
  *
  * The rules of the import's fork choice (`BranchResolution.compareBranch`): heavier than this node's chain, and not
  * refused by MESS (ECBP-1100). Weighed from stored chain weights, as the escalation's feed weighs a branch out of
  * reach (`PowEscalationFeed`): this node's blocks above the common block may be thousands, and are not read. A heavier
  * branch's headers are then validated as an import validates them, the seal with them: a re-SNAP is not to be had for
  * headers no one mined.
  *
  * @param weightOf
  *   a stored chain weight, by block hash
  * @param headerOf
  *   a stored header, by block hash
  * @param onTheChain
  *   whether a header is the chain's block at its height
  * @param head
  *   this node's head and its weight, where the weight is exact; none otherwise, and no branch is then shown heavier
  * @param messActiveAt
  *   where the chain has MESS, whether it is active at a block number
  * @param messRefuses
  *   the MESS rule: from the time since the common block, this chain's difficulty above it and the branch's
  * @param firstInvalidHeader
  *   the first header of the branch that is not valid, with why
  * @param forkChoice
  *   the import's fork choice by weight, core-geth's `ReorgNeeded` with its tie rule (B-284), asked without its coin
  *   ([[PowForkChoice.verdict]]): a branch is the heavier only where the rule takes it, a tie lost or one a coin would
  *   decide is not. A node gives its consensus's. The default keeps the head on a tie, as this did before
  */
final class DeepForkWeight(
    weightOf: BlockHash => Option[ChainWeight],
    headerOf: BlockHash => Option[BlockHeader],
    onTheChain: BlockHeader => Boolean,
    head: () => Option[(BlockHeader, ChainWeight)],
    messActiveAt: Option[BigInt => Boolean],
    messRefuses: (Long, BigInt, BigInt) => Boolean,
    firstInvalidHeader: List[BlockHeader] => Option[(BlockHeader, String)],
    forkChoice: PowForkChoice = PowForkChoice.HeavierOnly
):

  /** [[outweighs]], and heavier than this node's chain by its total difficulty: a tie the fork choice's rule would take
    * is not. For what is spent on a branch before it is executed (T362). The headers are not validated.
    */
  def strictlyOutweighs(headers: NonEmptyList[BlockHeader]): Boolean =
    strictlyHeavier(headers).contains(true) && outweighs(headers)

  /** Whether the branch of `headers` has more total difficulty than this node's chain; None where a weight is not
    * known.
    */
  def strictlyHeavier(headers: NonEmptyList[BlockHeader]): Option[Boolean] = heavierBy(headers).map(_ > 0)

  /** By how many blocks of the head's difficulty the branch of `headers` outweighs this node's chain, 0 or below where
    * it does not: the difference in total difficulty, against that. None where a weight is not known.
    */
  def heavierByBlocks(headers: NonEmptyList[BlockHeader]): Option[BigInt] =
    for
      more <- heavierBy(headers)
      (header, _) <- head()
    yield more / header.difficulty.value.max(1)

  /** The total difficulty of the chain that ends with the branch of `headers`; None where it is not known. */
  def totalDifficultyOf(headers: NonEmptyList[BlockHeader]): Option[BigInt] =
    weightOf(headers.head.parentHash).map(headers.toList.foldLeft(_)(_.increase(_)).totalDifficulty.value)

  /** The head's total difficulty; None where it is not known exactly. */
  def totalDifficultyOfTheHead: Option[BigInt] = head().map(_._2.totalDifficulty.value)

  /** Whether the branch of `headers`, not yet the heavier, will be within `most` headers of it, if those to come have
    * the difficulty of its last one, or of its mean where that is more. False where a weight is not known: no number of
    * headers then shows it the heavier.
    */
  def onTrackWithin(most: Int, headers: NonEmptyList[BlockHeader]): Boolean =
    heavierBy(headers).exists { more =>
      val of = headers.toList.map(_.difficulty.value)
      val each = headers.last.difficulty.value.max(of.sum / of.size)
      more + each * (most - of.size).max(0) > 0
    }

  private def heavierBy(headers: NonEmptyList[BlockHeader]): Option[BigInt] =
    for
      commonWeight <- weightOf(headers.head.parentHash)
      (_, headWeight) <- head()
    yield headers.toList.foldLeft(commonWeight)(_.increase(_)).totalDifficulty.value - headWeight.totalDifficulty.value

  /** The verdict for the branch of `headers`, from the child of the common block up. */
  def verdict(headers: NonEmptyList[BlockHeader]): BeyondReachVerdict =
    if !outweighs(headers) then BeyondReachVerdict.NotHeavier
    else
      firstInvalidHeader(headers.toList) match
        case Some((header, why)) => BeyondReachVerdict.Invalid(s"the header of block ${header.number}: $why")
        case None                => BeyondReachVerdict.Heavier

  /** Whether the branch of `headers` is the one to follow by its weight, and by MESS: [[verdict]] with nothing of the
    * headers validated.
    */
  def outweighs(headers: NonEmptyList[BlockHeader]): Boolean =
    val weighed = for
      common <- headerOf(headers.head.parentHash)
      if onTheChain(common)
      commonWeight <- weightOf(common.hash)
      (headHeader, headWeight) <- head()
    yield (common, commonWeight, headHeader, headWeight, headers.toList.foldLeft(commonWeight)(_.increase(_)))
    weighed match
      case None => false
      // not the heavier by the import's rule: lighter, or a tie it does not win (B-284). Only the rule's own reorg
      // escalates: a tie a coin would decide gives no node's state up for a SNAP re-sync, and no coin is tossed on
      // headers not yet validated (forge B1, W1)
      case Some((_, _, headHeader, headWeight, branchWeight))
          if forkChoice.verdict(headHeader, headWeight, headers.last, branchWeight) != PowForkChoice.Verdict.Reorg =>
        false
      case Some((common, commonWeight, headHeader, headWeight, branchWeight))
          if messActiveAt.exists(_(headHeader.number.value)) && messRefuses(
            math.max(0L, headHeader.unixTimestamp - common.unixTimestamp),
            headWeight.totalDifficulty.value - commonWeight.totalDifficulty.value,
            branchWeight.totalDifficulty.value - commonWeight.totalDifficulty.value
          ) =>
        // a longer branch may yet carry the weight its depth asks for
        false
      case Some(_) => true
