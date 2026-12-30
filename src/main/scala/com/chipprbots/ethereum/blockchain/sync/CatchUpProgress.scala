package com.chipprbots.ethereum.blockchain.sync

import com.chipprbots.ethereum.db.storage.pathstate.BlockRef

/** Whether a node that refuses the heads its consensus client names, for blocks of their chain that are still to come,
  * is on its way to that chain (B-1299): regular sync imports the blocks below. Such a node is behind, and nothing says
  * that it cannot follow the chain with the state it has.
  *
  * A refusal names the chain's '''edge''': the lowest block known of it with all of the chain stored above. '''Progress
  * is a head higher than at any refusal before''', that is not known to be on another chain. A head that goes back and
  * forth has been as high before. Below the edge it cannot be known which chain the head is on; once it is as high as
  * an edge it is: the edge is a block of the node's chain, or the head's height is progress no longer. The edge the
  * head is on its way to is therefore kept until the head reaches it, though a later refusal may name a higher one (a
  * consensus client that missed some blocks).
  *
  * An edge the head reached on another chain may also be one the consensus client has left since (a block orphaned):
  * the next higher edge is taken for it, [[CatchUpProgress.MaxMissed]] times. An import of a wrong chain is so found
  * out at the last of a few edges, and puts off an escalation no longer than it takes to get there.
  *
  * Not safe for use from more than one thread.
  *
  * @param chain
  *   this node's chain
  */
final private[ethereum] class CatchUpProgress(chain: CatchUpProgress.Chain):

  // of the refusals since the head was last moved by a fork choice
  private var seen: Option[CatchUpProgress.Seen] = None

  /** A head was refused, and the edge of its chain is `edge`: whether the node came nearer since the refusal before. */
  def nearer(edge: BlockRef): Boolean =
    val head = chain.headNumber()
    def reached(block: BlockRef): Boolean = block.number <= head
    def onAnother(block: BlockRef): Boolean = reached(block) && !chain.hashAt(block.number).contains(block.hash)
    seen match
      case None =>
        seen = Some(CatchUpProgress.Seen(head, edge, missed = 0))
        false
      case Some(before) =>
        val now = before.copy(highest = before.highest.max(head))
        val missed = onAnother(before.towards)
        seen = Some(
          if onAnother(edge) then now
          else if edge.number <= before.towards.number then now.copy(towards = edge)
          else if missed && before.missed < CatchUpProgress.MaxMissed then
            now.copy(towards = edge, missed = before.missed + 1)
          // reached, on the node's chain: what is left is to the edge above it
          else if !missed && reached(before.towards) then now.copy(towards = edge)
          else now
        )
        head > before.highest && !missed && !onAnother(edge)

  /** The head was moved by a fork choice, or the state is another: what was seen is of a run that is over. */
  def reset(): Unit = seen = None

private[ethereum] object CatchUpProgress:

  /** How many edges the head may reach on another chain before its height is progress no longer. */
  val MaxMissed: Int = 3

  /** @param highest
    *   the highest the head was at a refusal
    * @param towards
    *   the edge it is on its way to
    * @param missed
    *   how many edges it reached on another chain and was given another for
    */
  final private case class Seen(highest: BigInt, towards: BlockRef, missed: Int)

  /** Where this node's chain is. */
  trait Chain:
    def headNumber(): BigInt
    def hashAt(number: BigInt): Option[org.apache.pekko.util.ByteString]
