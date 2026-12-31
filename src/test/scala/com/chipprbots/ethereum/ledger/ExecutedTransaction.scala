package com.chipprbots.ethereum.ledger

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.utils.BlockchainConfig

/** One transaction run as block import runs it, for the specs of what other packages tell of its receipt. */
object ExecutedTransaction:
  /** The receipt it left, and the state after it, before any block reward. */
  def run(
      preparator: BlockPreparator,
      stx: SignedTransaction,
      world: InMemoryWorldStateProxy,
      header: BlockHeader
  )(using BlockchainConfig): Either[String, (Receipt, InMemoryWorldStateProxy)] =
    preparator
      .executeTransactions(Seq(stx), world, header)
      .left
      .map(_.reason)
      .map(result => (result.receipts.head, result.worldState))
