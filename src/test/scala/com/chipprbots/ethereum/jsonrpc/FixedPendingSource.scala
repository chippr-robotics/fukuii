package com.chipprbots.ethereum.jsonrpc

import cats.effect.IO

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState

/** A [[PendingSource]] that answers one fixed pending block, or none: for the specs of the readers of the `pending` tag
  * (B-624), which test what a reader makes of a pending block and not how the block is built.
  */
final class FixedPendingSource(block: Option[PendingBlockAndState]) extends PendingSource:
  def peek(): Option[PendingBlock] = block.map(_.pendingBlock)
  def pending(): Option[PendingBlockAndState] = block
  def template: IO[Either[String, PendingBlockAndState]] = IO.pure(block.toRight("no pending block"))

object FixedPendingSource:
  def apply(block: PendingBlockAndState): FixedPendingSource = new FixedPendingSource(Some(block))
