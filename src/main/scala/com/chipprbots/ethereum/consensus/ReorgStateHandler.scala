package com.chipprbots.ethereum.consensus

import org.apache.pekko.util.ByteString

/** What a reorganisation tells the state storage about the blocks it moves in and out of the canonical chain, as
  * `(height, block hash)` pairs.
  *
  * A node wires it (`NodeBuilder` hands its `BlockchainImpl` to the Engine API and to the fork choices), and it does
  * nothing there: it corrected the reference counts of the hash store, which is gone, and the state now moves with the
  * head by its own records. The calls stay until T283 (spec 018): specs of the head's lock follow the order of a head
  * move through them (B-511).
  */
trait ReorgStateHandler:

  /** Blocks that were executed and committed and then stopped being canonical. */
  def abandonBlockStates(blocks: Seq[(BigInt, ByteString)]): Unit

  /** Blocks that became canonical again without being executed again. */
  def readoptBlockStates(blocks: Seq[(BigInt, ByteString)]): Unit

object ReorgStateHandler:
  /** For callers that have no reference-counted state to correct (test doubles with no storage). */
  val NoOp: ReorgStateHandler = new ReorgStateHandler:
    override def abandonBlockStates(blocks: Seq[(BigInt, ByteString)]): Unit = ()
    override def readoptBlockStates(blocks: Seq[(BigInt, ByteString)]): Unit = ()
