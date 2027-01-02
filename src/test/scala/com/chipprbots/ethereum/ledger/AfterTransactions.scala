package com.chipprbots.ethereum.ledger

import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.BlockchainConfig

/** What a block does to the state after its last transaction, for a test that starts from a replay's state. */
object AfterTransactions:

  def apply(block: Block, preparator: BlockPreparator, world: InMemoryWorldStateProxy)(using
      BlockchainConfig
  ): InMemoryWorldStateProxy =
    val rewarded = preparator.payBlockReward(block, world)
    val withdrawn = block.body.withdrawals.getOrElse(Nil).filter(_.amount > 0).foldLeft(rewarded) { (w, withdrawal) =>
      val account = w.getAccount(withdrawal.address).getOrElse(w.getEmptyAccount)
      w.saveAccount(withdrawal.address, account.increaseBalance(UInt256(withdrawal.amount * 1_000_000_000)))
    }
    BlockExecution
      .requestSystemCalls(block.header, withdrawn, None)
      .fold(e => throw new IllegalStateException(e), _._1)
