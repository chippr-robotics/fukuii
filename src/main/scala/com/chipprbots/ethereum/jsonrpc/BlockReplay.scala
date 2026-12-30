package com.chipprbots.ethereum.jsonrpc

import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.utils.BlockchainConfig

/** A stored block run again for a trace of all of it: its preamble once, then each transaction once, on the state the
  * one before it left (go-ethereum and core-geth `traceBlock`, which step one `statedb` through the block). Asking
  * `StxLedger.advanceWorldToTx` for each transaction in turn would run the block's transactions n(n+1)/2 times.
  */
private[jsonrpc] object BlockReplay:

  /** @param run
    *   runs one transaction (`StxLedger.replayTransaction`), given its index and the state just before it, and hands
    *   back what is wanted of it and the state it left, on which the next one runs
    */
  def apply[A](stxLedger: StxLedger, block: Block, parentHeader: BlockHeader)(
      run: (SignedTransactionWithSender, Int, InMemoryWorldStateProxy) => (A, InMemoryWorldStateProxy)
  )(using BlockchainConfig): Vector[A] =
    val stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)
    if stxs.isEmpty then Vector.empty
    else
      val before = stxLedger.advanceWorldToTx(block.header, stxs, 0, parentHeader)
      stxs.zipWithIndex
        .foldLeft((Vector.empty[A], before)) { case ((done, world), (stx, index)) =>
          val (answer, after) = run(stx, index, world)
          (done :+ answer, after)
        }
        ._1
