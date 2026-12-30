package com.chipprbots.ethereum.blockchain.sync

import com.chipprbots.ethereum.db.storage.pathstate.BlockRef

/** Whether a node that refuses the heads its consensus client names, for a block of their chain that is not stored, is
  * on its way to that chain (B-1299): regular sync imports the blocks below, or their headers are being fetched. Such a
  * node is behind, and nothing says that it cannot follow the chain with the state it has.
  *
  * A refusal names the chain's '''edge''': its lowest block with all of the chain stored above it. Two things are
  * progress towards the chain, and each can be so only a bounded number of times, so that neither puts off an
  * escalation for ever:
  *   - '''the head is higher than it was at any refusal before''', and is not known to be on another chain. A head that
  *     goes back and forth has been as high before. Below the edge it cannot be known which chain the head is on; once
  *     it is as high as an edge it is: the edge is a block of the node's chain, or no height of the head is progress
  *     any more. The edge the head is on its way to is therefore kept until the head reaches it, though a later refusal
  *     may name a higher one (a consensus client that missed some blocks);
  *   - '''the edge is lower than any before''': headers were fetched downwards. It ends at the genesis.
  *
  * Not safe for use from more than one thread.
  *
  * @param chain
  *   this node's chain
  */
final private[ethereum] class CatchUpProgress(chain: CatchUpProgress.Chain):

  // of the refusals since the head was last moved by a fork choice: the highest head, the lowest edge, and the edge the
  // head is on its way to
  private var seen: Option[(BigInt, BigInt, BlockRef)] = None

  /** A head was refused, and the edge of its chain is `edge`: whether the node came nearer since the refusal before. */
  def nearer(edge: BlockRef): Boolean =
    val head = chain.headNumber()
    def reached(block: BlockRef): Boolean = block.number <= head
    def onAnother(block: BlockRef): Boolean = reached(block) && !chain.hashAt(block.number).contains(block.hash)
    seen match
      case None =>
        seen = Some((head, edge.number, edge))
        false
      case Some((highest, lowest, towards)) =>
        val risen = head > highest && !onAnother(edge) && !onAnother(towards)
        val next =
          if onAnother(edge) then towards
          else if edge.number <= towards.number then edge
          // reached, on the node's chain: what is left is to the edge above it
          else if reached(towards) && !onAnother(towards) then edge
          else towards
        seen = Some((highest.max(head), lowest.min(edge.number), next))
        risen || edge.number < lowest

  /** The head was moved by a fork choice, or the state is another: what was seen is of a run that is over. */
  def reset(): Unit = seen = None

private[ethereum] object CatchUpProgress:

  /** Where this node's chain is. */
  trait Chain:
    def headNumber(): BigInt
    def hashAt(number: BigInt): Option[org.apache.pekko.util.ByteString]
