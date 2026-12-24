package com.chipprbots.ethereum.ledger

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.utils.BlockchainConfig

/** A block of one transaction, as import runs it, for a spec outside this package. */
object OneTxBlock:
  def run(
      preparator: BlockPreparator,
      stx: SignedTransaction,
      world: InMemoryWorldStateProxy,
      header: BlockHeader
  )(using BlockchainConfig): Either[String, BlockResult] =
    preparator.executeTransactions(Seq(stx), world, header).left.map(_.reason)
