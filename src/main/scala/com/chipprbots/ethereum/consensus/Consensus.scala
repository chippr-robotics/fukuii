package com.chipprbots.ethereum.consensus

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.unsafe.IORuntime

import com.chipprbots.ethereum.consensus.Consensus.ConsensusResult
import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockAccessList
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.ledger.BlockData
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.utils.BlockchainConfig

/** This file documents the original interface that was designed at ETCM-1018 but implements a different one to be used
  * as a stepping stone to the new architecture still in progress
  */
trait Consensus:
  def evaluateBranch(
      block: NonEmptyList[Block]
  )(implicit blockExecutionScheduler: IORuntime, blockchainConfig: BlockchainConfig): IO[ConsensusResult]

  /** [[evaluateBranch]] with peer-supplied EIP-7928 lists keyed by block hash, used as execution prefetch hints only.
    * The default ignores them, which is always correct.
    */
  def evaluateBranchWithAccessLists(
      block: NonEmptyList[Block],
      accessLists: Map[ByteString, BlockAccessList]
  )(implicit blockExecutionScheduler: IORuntime, blockchainConfig: BlockchainConfig): IO[ConsensusResult] =
    val _ = accessLists
    evaluateBranch(block)

  /** Whether `blocks` hang from the consensus layer's branch that was refused while the head is where it is (spec 018
    * C5a, B-297): they are then refused with it, and remembered so that what stands on them is too. A batch that hangs
    * from a refused block would otherwise read as an unknown branch, and send the fetcher back to fetch the refused
    * branch again, without end. False by default, and always on a chain that follows no consensus layer.
    */
  def refusedWithTheirParent(blocks: NonEmptyList[Block]): Boolean =
    val _ = blocks
    false

  /** The proof-of-work fork choice this consensus weighs branches by (B-284): the one instance every other weighing of
    * the node shares (`BranchResolution`, the fork recovery's guard, the escalation's), so that a tie a coin decides is
    * decided once. [[ConsensusImpl]] holds the node's; any other consensus keeps a tie's head.
    */
  def powForkChoice: PowForkChoice = PowForkChoice.HeavierOnly

object Consensus:
  /* This return type for consensus is probably overcomplicated for now because some information is needed
   * to keep the compatibility with the current code (particularly for the block queue handling), and be able
   * to translate the values to BlockImportResult.
   * In particular:
   *  - `blockToEnqueue` fields won't be needed if the block are already stored in memory
   *  - The distinction between ExtendedCurrentBestBranch and SelectedNewBestBranch won't really be useful
   *  because there will be no need to put back the old branch into the block queue in case of reorganisation
   *  - `ConsensusErrorDueToMissingNode` and  `ConsensusError` would mean that the application is in an
   *  inconsistent state. Unless there is a reason to think that fukuii would self heal when that happens, I
   *  don't think there is a reason to add them here.
   */

  sealed trait ConsensusResult

  /** The new branch was selected and it extended the best branch. */
  case class ExtendedCurrentBestBranch(blockImportData: List[BlockData]) extends ConsensusResult

  /** The new branch was selected and it extended the best branch, but it did not execute completely. */
  case class ExtendedCurrentBestBranchPartially(blockImportData: List[BlockData], failureBranch: BranchExecutionFailure)
      extends ConsensusResult

  /** The new branch was selected but was not an extension of the best branch. `oldBranch` is the blocks it moved the
    * head off, ascending: all of them, or the nearest the old head of a reorganisation deeper than the bound
    * (`ConsensusImpl.OldBranchToldAtMost`; B-296). `newBranch` is the blocks it moved the head onto, ascending, the new
    * head last: all of them, or the nearest the new head under the same bound (B-344), one to one with `weights`. Its
    * last `branchBlocks` are blocks of the branch evaluated, executed in this call; the ones before them are side
    * blocks stored earlier that the branch stands on (B-297), which no new-head event is sent for (B-344; core-geth).
    */
  case class SelectedNewBestBranch(
      oldBranch: List[Block],
      newBranch: List[Block],
      weights: List[ChainWeight],
      branchBlocks: Int
  ) extends ConsensusResult

  /** The new branch was selected, was not an extension of the best branch, and did not execute completely: what of it
    * was executed outweighed the best branch and replaced it, and a later block of it failed (B-291).
    */
  case class SelectedNewBestBranchPartially(
      oldBranch: List[Block],
      newBranch: List[Block],
      weights: List[ChainWeight],
      failureBranch: BranchExecutionFailure
  ) extends ConsensusResult

  /** The proposed new branch was not better than the current best one. */
  case object KeptCurrentBestBranch extends ConsensusResult

  /** The one block of the branch extends the head, the consensus layer's payload of it was executed already and its
    * state is held beside the head's, and the consensus layer still names the head as it is: nothing was executed and
    * nothing written, and the head moves to the block when a fork choice names it (B-1243).
    */
  case object HeldForTheForkChoice extends ConsensusResult

  /** A block in the branch cannot be executed. */
  case class BranchExecutionFailure(blockToEnqueue: List[Block], failingBlockHash: ByteString, error: String)
      extends ConsensusResult

  /** What a [[BranchExecutionFailure]]'s `error` starts with when the branch was a reorganisation, ahead of the
    * execution error's own text. One constant for the text written and the text read (spec 022 T062): the importer
    * tells this node's own state faults from the block's by it, so a reworded copy would put the blame back on peers.
    */
  val ReorganiseFailurePrefix: String = "Error while trying to reorganise chain: "

  /** How a block execution's `MPTError` reads in a [[BranchExecutionFailure]]:
    * `BlockExecutionError.MPTError(e).toString` as it is when the branch extends the head, and after
    * [[ReorganiseFailurePrefix]] when it reorganises.
    */
  private val MptErrorText: String = "MPTError("

  /** True when a branch failed on a trie error that is not a missing node: this node's own state is bad (spec 022
    * T062), and neither the block nor the peer that sent it is. A missing node never arrives as text: it is a
    * [[ConsensusErrorDueToMissingNode]], and a stored entry that is not its node is one (`CorruptNodeException`).
    */
  def isLocalStateFault(error: String): Boolean =
    error.startsWith(MptErrorText) || error.startsWith(ReorganiseFailurePrefix + MptErrorText)

  /** What a [[ConsensusError]] starts with when the branch hangs from a block whose weight is not stored, that is, a
    * block this node does not have (B-007, #1683). One constant for the text written
    * (`ConsensusImpl.importToNewBranch`) and the text read ([[isUnknownParent]]), as [[ReorganiseFailurePrefix]] is, so
    * that a reworded copy cannot put the blame for it back on a peer.
    */
  val UnknownParentErrorPrefix: String = "Could not get weight for parent block "

  /** True when a branch failed for want of its parent: a gap on this node's side. Nothing is wrong with the blocks, nor
    * with the peer that sent them, and the branch is to be fetched, not penalised.
    */
  def isUnknownParent(error: String): Boolean = error.startsWith(UnknownParentErrorPrefix)

  /** An error external the the blocks in the branch occured, which prevents the branch from being executed. Usually
    * this is due to an inconsistency in the database.
    */
  case class ConsensusError(blockToEnqueue: List[Block], err: String) extends ConsensusResult

  /** This node's own state could not take a block of the branch (spec 018 Track C, C4b): the state the block is to be
    * executed on is not held, or is no longer, or the head could not be moved to it. '''Nothing is wrong with the
    * block, nor with the peer that sent it''': no block is reported invalid for it and no peer is penalised, and the
    * blocks that were not executed are tried again.
    *
    * `imported` is the prefix of the batch that was adopted before the fault, as for
    * [[ConsensusErrorDueToMissingNode]]: those blocks are the node's head already. `blocksToEnqueue` are the blocks
    * that were not executed, the one the fault was met at first.
    */
  case class ConsensusStateFault(
      fault: StateFault,
      imported: List[BlockData] = Nil,
      blocksToEnqueue: List[Block] = Nil
  ) extends ConsensusResult

  /** A [[ConsensusStateFault]] after which the head was left, by a move back that failed, on side blocks the branch
    * stands on (`fork.parentSideChain`) and on no block of the branch (B-461). `headOn` are those of them the head's
    * chain holds, oldest first, the head last, each with its weight (at most as many as a reorganisation tells of a new
    * branch). They are no part of the batch: `imported` is empty, and the importer counts none of them as imported.
    * They are told as the head, as a reorganisation tells the side blocks it stands on.
    *
    * Equal to, and matched exactly like, the [[ConsensusStateFault]] it extends: only [[headLeftOn]] reads `headOn`.
    */
  final class HeadLeftOnSideBlocks(fault: StateFault, blocksToEnqueue: List[Block], val headOn: List[BlockData])
      extends ConsensusStateFault(fault, Nil, blocksToEnqueue)

  /** The side blocks a result tells as the head ([[HeadLeftOnSideBlocks]]), or none. */
  def headLeftOn(result: ConsensusResult): List[BlockData] = result match
    case left: HeadLeftOnSideBlocks => left.headOn
    case _                          => Nil

  /** A [[ConsensusErrorDueToMissingNode]] of a branch beside the head, on the unified layout (B-1184): the state the
    * branch is executed on, which stands on the state the disk holds, misses a node the disk is to have, at the
    * position `reason` names. No block was judged and the head did not move: the node is fetched and the whole of
    * `branch` is tried again. Matched exactly like the result it extends: only the adapter tells the two apart.
    * `stateRoot` is of the state the block that met the hole was executed on, by which a peer is asked for the node.
    * The state right under `branch` may not name it: a side block below may leave another node at the position. Missing
    * contract code is told the same way, by its hash alone (B-1219).
    */
  final class MissingNodeUnderABranch(
      reason: MissingNodeException,
      val branch: List[Block],
      val stateRoot: Option[ByteString]
  ) extends ConsensusErrorDueToMissingNode(branch, reason, Nil)

  /** A block hit a missing state node. `imported` is the prefix of the batch that executed and validated BEFORE it:
    * those blocks are already adopted (state and best block), exactly as a successful shorter batch would have left
    * them, so the caller must account for them and retry from the failing block, not from the head of the batch.
    */
  case class ConsensusErrorDueToMissingNode(
      blockToEnqueue: List[Block],
      reason: MissingNodeException,
      imported: List[BlockData] = Nil
  ) extends ConsensusResult
