package com.chipprbots.ethereum.jsonrpc

import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.SignedTransactionWithSender

/** Events published to ActorSystem.eventStream for WS subscription delivery.
  *
  * Besu reference: SubscriptionManager.java listens to BlockAddedObserver (block events) and
  * PendingTransactionAddedListener (pending tx events). We use ActorSystem.eventStream as the Pekko equivalent of
  * Vert.x EventBus — no Vert.x verticle dependency needed.
  */
sealed trait BlockchainEvent

/** A block made canonical. `head` is false for a block below the new head that the same move made canonical (an Engine
  * API fork choice that adopts several blocks at once, B-245): its logs are delivered, but `newHeads` announces the
  * head only, as go-ethereum's `SetCanonical` sends one `ChainEvent`, for the head, and its `reorg` sends the adopted
  * blocks' logs alone.
  *
  * `removed` (B-1060) is the blocks a reorganisation took off the canonical chain, told with the first block the same
  * move made canonical and oldest first, as go-ethereum's `reorg` emits them: a `logs` subscriber is sent their logs
  * with `removed: true` before the new blocks' logs. On a deep reorg the publisher bounds it to the blocks nearest the
  * old head (`OldBranchToldAtMost`, B-296). `newHeads` ignores it. Empty for a block that extends the chain.
  *
  * `madeCanonical` (B-1068) is false for a move that took blocks off the chain and made none canonical: a head moved
  * back to an ancestor. `block` is then the head it was left on, canonical already and told before, and `removed` the
  * blocks above it. A `logs` subscriber is sent the removed logs and not `block`'s again; `newHeads` announces it, as
  * go-ethereum's `SetCanonical` sends a `ChainEvent` for the head after its `reorg`. Every other subscriber takes it as
  * the new head it is.
  */
case class NewBlockImported(
    block: Block,
    head: Boolean = true,
    removed: Seq[Block] = Nil,
    madeCanonical: Boolean = true
) extends BlockchainEvent
case class NewPendingTransaction(stx: SignedTransactionWithSender) extends BlockchainEvent
