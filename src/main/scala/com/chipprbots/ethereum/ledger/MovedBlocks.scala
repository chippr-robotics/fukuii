package com.chipprbots.ethereum.ledger

import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.utils.Logger

/** '''What a move of the head on the unified layout changed''', as the block topic is told of it (B-1061, B-1060,
  * B-1068, B-1070): read from the move's outcome, never from the index, which another writer may have moved since. For
  * every writer that moves the head there: the fork choice (`ForkChoiceManager`) and the recovery's adoption, catch-up
  * and move back (`StateRecovery`).
  */
object MovedBlocks extends Logger:

  /** The blocks `moved` made canonical, by hash, lowest first, the head last: the head's chain above the fork of the
    * plan the move was written by, which it checked against the anchor under the state lock; and the blocks it took off
    * the chain, oldest first: the `reversed` blocks below the old anchor (`from`), walked down by parent hash. Each at
    * most the newest [[AdoptedChainWeights.MaxWalk]], said at WARN. A move to the head already held tells nothing.
    *
    * @param by
    *   what moved the head, for the WARN line
    */
  def of(
      moved: PathStateStorage.MoveOutcome,
      head: BlockHeader,
      reader: BlockchainReader,
      by: String
  ): (Seq[BlockHash], Seq[Block]) =
    moved match
      case PathStateStorage.MoveOutcome.AlreadyThere => (Nil, Nil)
      case move: PathStateStorage.MoveOutcome.Moved =>
        val told = move.applied.min(AdoptedChainWeights.MaxWalk)
        if move.applied > told then
          log.warn(
            s"$by to block ${head.number.value} made ${move.applied} blocks canonical: new-head notifications " +
              s"for the oldest ${move.applied - told} are skipped"
          )
        val adopted = Iterator
          .iterate(Option(head))(_.flatMap(at => reader.getBlockHeaderByHash(at.parentHash)))
          .take(told)
          .flatten
          .map(_.hash)
          .toVector
          .reverse
        val left = Iterator
          .iterate(reader.getBlockByHash(BlockHash(move.from.hash)))(
            _.flatMap(at => reader.getBlockByHash(BlockHash(at.header.parentHash.value)))
          )
          .take(move.reversed.min(AdoptedChainWeights.MaxWalk))
          .flatten
          .toVector
          .reverse
        (adopted, left)

  /** The block topic's events for a move that made `adopted` canonical (ascending) and took `dropped` off (ascending):
    * one per adopted block, the last as the head, the first with the dropped blocks (B-1060). A move that took blocks
    * off and made none canonical (B-1068) is told with the block the head was left on, `leftOn`, as canonical already.
    */
  def events(adopted: Seq[Block], dropped: Seq[Block], leftOn: => Option[Block]): Seq[NewBlockImported] =
    if adopted.isEmpty then
      if dropped.isEmpty then Nil
      else leftOn.toSeq.map(head => NewBlockImported(head, head = true, removed = dropped, madeCanonical = false))
    else
      adopted.zipWithIndex.map { (block, i) =>
        NewBlockImported(block, head = i == adopted.size - 1, removed = if i == 0 then dropped else Nil)
      }
