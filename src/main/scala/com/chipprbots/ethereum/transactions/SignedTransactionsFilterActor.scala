package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.network.PeerEventBusActor.Command as PeerEventBusCommand
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.AnnounceTransactions
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.ProperSignedTransactions
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

object SignedTransactionsFilterActor:

  /** A tx that may travel only in PooledTransactions, with its sidecar: every type-3 blob tx (as before EIP-8141), and
    * a type-6 frame tx with blob versioned hashes (EIP-8141 "Networking").
    */
  private[transactions] def carriesBlobs(tx: Transaction): Boolean =
    tx.isInstanceOf[BlobTransaction] || Transaction.blobVersionedHashes(tx).nonEmpty

  sealed trait Command

  // Inbound: a signed-transactions wire message from a peer, translated from PeerEvent by the message adapter
  private[transactions] case class PeerSignedTransactions(txs: SignedTransactions, peerId: PeerId) extends Command

  /** A small batch judged by the stateless filter off the actor thread (B-873): what passed, and what the rest were
    * refused as, by flood outcome.
    */
  private[transactions] case class SmallBatchJudged(
      peerId: PeerId,
      valid: Seq[SignedTransaction],
      outcomes: Map[TxFloodControl.Outcome, Int]
  ) extends Command

  // Self-sends for chunked async recovery
  private[transactions] case class RecoveredChunk(
      recoveryId: Long,
      chunkIndex: Int,
      transactions: Set[SignedTransactionWithSender]
  ) extends Command

  private[transactions] case class RecoveryFailed(
      recoveryId: Long,
      chunkIndex: Int,
      reason: Throwable
  ) extends Command

  case class RecoveryState(
      peerId: PeerId,
      nextChunkToEmit: Int,
      totalChunks: Int,
      bufferedChunks: Map[Int, Set[SignedTransactionWithSender]],
      // how many transactions went in, and how many came out with a sender: the rest failed sender recovery (B-873)
      expected: Int = 0,
      recovered: Int = 0
  )

  /** @param headTimestamp
    *   the chain head's timestamp: the stateless filter admits a transaction under the rules of the fork active there.
    *   Read only on ETH-family chains, and at most once per inbound message.
    * @param disconnectPeer
    *   drops a peer that broke the protocol: a blob transaction in a Transactions message
    * @param acceptTxs
    *   whether the node takes peer transactions at all ([[TxGossipGate.acceptTxs]]). When it does not, a Transactions
    *   message is dropped before any sender recovery, as go-ethereum's handleTransactions returns at once while
    *   `AcceptTxs()` is false.
    * @param chainConfig
    *   the chain the stateless filter admits for: the pool manager's
    * @param flood
    *   the per-peer flood control (B-873), shared with the pool actor. A Transactions message from a throttled peer is
    *   dropped before the blob check and before any sender recovery; the transactions the stateless filter drops are
    *   reported before sender recovery (the first one malformed on every fork disconnects the peer, and then no sender
    *   of the message is recovered), and those whose sender fails to recover after it.
    */
  def apply(
      pendingTransactionsManager: ActorRef[PendingTransactionsManager.Command],
      peerEventBus: ActorRef[PeerEventBusCommand],
      headTimestamp: () => Timestamp,
      disconnectPeer: PeerId => Unit,
      acceptTxs: () => Boolean = () => true,
      chainConfig: BlockchainConfig = Config.blockchains.blockchainConfig,
      flood: TxFloodEnforcer = TxFloodEnforcer.disabled()
  ): Behavior[Command] = Behaviors.setup { context =>

    given blockchainConfig: BlockchainConfig = chainConfig
    given ioRuntime: IORuntime = IORuntime.global

    val chunkedRecoveryThreshold = 256
    val recoveryChunkSize = SignedTransaction.batchSize

    var nextRecoveryId: Long = 0L
    var recoveries: Map[Long, RecoveryState] = Map.empty

    // Message adapter: bridges PeerEvent.MessageFromPeer → Typed Command.
    // The Typed peerEventBus registers the subscriber as a TypedActorRef[PeerEvent].
    val peerMsgAdapter: ActorRef[PeerEvent] =
      context.messageAdapter[PeerEvent] {
        case msg: MessageFromPeer =>
          msg.message match
            case txs: SignedTransactions => PeerSignedTransactions(txs, msg.peerId)
            case _                       => PeerSignedTransactions(SignedTransactions(Nil), msg.peerId)
        case e => throw new MatchError(s"unexpected PeerEvent from bus: $e")
      }

    peerEventBus ! SubscribeCmd(
      MessageClassifier(Set(Codes.SignedTransactionsCode), PeerSelector.AllPeers),
      peerMsgAdapter
    )

    /** The stateless filter once for a batch: the transactions it passes, and the ones it drops counted by flood
      * outcome (the rules are read once for the batch, and each transaction is judged once).
      */
    def judge(
        transactions: Seq[SignedTransaction],
        head: => Timestamp
    ): (Seq[SignedTransaction], Map[TxFloodControl.Outcome, Int]) =
      val rules = SignedTransactionWithSender.admissionRules(head)
      val verdicts = transactions.map(stx => stx -> SignedTransactionWithSender.statelessRejection(stx, rules))
      val valid = verdicts.collect { case (stx, None) => stx }
      val outcomes =
        if !flood.enabled then Map.empty[TxFloodControl.Outcome, Int]
        else
          verdicts
            .collect { case (_, Some(why)) => TxFloodControl.outcome(TxAdmission.fromStateless(why)) }
            .groupMapReduce(identity)(_ => 1)(_ + _)
      (valid, outcomes)

    /** Report what the stateless filter dropped, the malformed first. True when the peer is to be disconnected, in
      * which case the rest of its message is not recovered and nothing more is reported for it (one disconnect a
      * message).
      */
    def reportJudged(peerId: PeerId, outcomes: Map[TxFloodControl.Outcome, Int]): Boolean =
      val ordered =
        outcomes.toSeq.sortBy((outcome, _) => if outcome == TxFloodControl.Outcome.Invalid then 0 else 1).iterator
      var gone = false
      while !gone && ordered.hasNext do
        val (outcome, n) = ordered.next()
        gone = flood.disconnects(flood.report(peerId, outcome, n))
      gone

    def judgeSmallBatch(newTransactions: Seq[SignedTransaction], peerId: PeerId): Unit =
      IO(judge(newTransactions, headTimestamp())).attempt
        .map {
          case Right((valid, outcomes)) => context.self ! SmallBatchJudged(peerId, valid, outcomes)
          case Left(reason) =>
            context.log.debug(
              "Failed to filter {} signed transactions from peer {}: {}",
              newTransactions.size,
              peerId,
              reason.toString
            )
        }
        .unsafeRunAndForget()

    def recoverSmallBatch(valid: Seq[SignedTransaction], peerId: PeerId): Unit =
      IO {
        // in parallel from 16 transactions, as before the filter and the recovery were split (B-873)
        SignedTransactionWithSender.recoverAll(valid).toSet
      }.attempt
        .map {
          case Right(correctTransactions) =>
            // what passed the stateless filter and has no sender was refused by sender recovery
            flood.report(peerId, TxFloodControl.Outcome.Counted, valid.size - correctTransactions.size)
            if correctTransactions.nonEmpty then
              pendingTransactionsManager ! ProperSignedTransactions(correctTransactions, peerId)
          case Left(reason) =>
            context.log.debug(
              "Failed to recover {} signed transactions from peer {}: {}",
              valid.size,
              peerId,
              reason.toString
            )
        }
        .unsafeRunAndForget()

    def recoverLargeBatch(newTransactions: Seq[SignedTransaction], peerId: PeerId): Unit =
      val chunks = newTransactions
        .grouped(recoveryChunkSize)
        .zipWithIndex
        .map { case (chunk, index) =>
          index -> chunk.toVector
        }
        .toVector
      val recoveryId = nextRecoveryId
      nextRecoveryId += 1
      recoveries = recoveries.updated(
        recoveryId,
        RecoveryState(
          peerId,
          nextChunkToEmit = 0,
          totalChunks = chunks.size,
          Map.empty,
          expected = newTransactions.size
        )
      )

      val parallelism = math.min(Runtime.getRuntime.availableProcessors, chunks.size).max(1)
      IO.parTraverseN(parallelism)(chunks) { case (chunkIndex, chunk) =>
        IO {
          val recovered = SignedTransactionWithSender.recoverSenders(chunk).toSet
          context.self ! RecoveredChunk(recoveryId, chunkIndex, recovered)
        }.handleErrorWith { reason =>
          IO(context.self ! RecoveryFailed(recoveryId, chunkIndex, reason))
        }
      }.void
        .unsafeRunAndForget()

    def flushRecoveredChunks(recoveryId: Long): Unit =
      recoveries.get(recoveryId).foreach { initialState =>
        var state = initialState
        var keepGoing = true
        while keepGoing do
          state.bufferedChunks.get(state.nextChunkToEmit) match
            case Some(transactions) =>
              if transactions.nonEmpty then
                pendingTransactionsManager ! ProperSignedTransactions(transactions, state.peerId)
              state = state.copy(
                nextChunkToEmit = state.nextChunkToEmit + 1,
                bufferedChunks = state.bufferedChunks - state.nextChunkToEmit,
                recovered = state.recovered + transactions.size
              )
            case None =>
              keepGoing = false

        if state.nextChunkToEmit >= state.totalChunks then
          recoveries -= recoveryId
          flood.report(state.peerId, TxFloodControl.Outcome.Counted, state.expected - state.recovered)
        else recoveries = recoveries.updated(recoveryId, state)
      }

    Behaviors.receiveMessage {
      case PeerSignedTransactions(_, _) if !acceptTxs() =>
        Behaviors.same

      // a throttled peer's message is dropped unread: no blob check, no stateless filter, no sender recovery (B-873)
      case PeerSignedTransactions(_, peerId) if !flood.allowed(peerId, "transactions") =>
        Behaviors.same

      // A blob transaction travels only in PooledTransactions, with its sidecar. In a Transactions message it is a
      // protocol violation: the whole message is dropped and so is the peer (go-ethereum eth/handler_eth.go
      // handleTransactions, "disallowed broadcast blob transaction"). EIP-8141 "Networking" applies the same rule to a
      // frame transaction with blob versioned hashes; one without them is a plain transaction. Checked before any
      // sender recovery.
      case PeerSignedTransactions(SignedTransactions(newTransactions), peerId)
          if newTransactions.exists(stx => SignedTransactionsFilterActor.carriesBlobs(stx.tx)) =>
        context.log.info(
          "Peer {} sent a blob transaction in a Transactions message; dropping the message ({} txs) and the peer",
          peerId,
          newTransactions.size
        )
        disconnectPeer(peerId)
        Behaviors.same

      case PeerSignedTransactions(SignedTransactions(newTransactions), peerId) =>
        if newTransactions.size >= chunkedRecoveryThreshold then
          // One head for the whole message, so every chunk is filtered under the same fork. Lazy: ETC never reads it.
          lazy val head = headTimestamp()
          val (statelessValid, outcomes) = judge(newTransactions, head)
          // the first transaction malformed on every fork disconnects the peer, and then none of the rest of its
          // message is recovered (B-873)
          if !reportJudged(peerId, outcomes) then
            if statelessValid.nonEmpty then pendingTransactionsManager ! AnnounceTransactions(statelessValid, peerId)
            recoverLargeBatch(statelessValid, peerId)
        else judgeSmallBatch(newTransactions, peerId)
        Behaviors.same

      case SmallBatchJudged(peerId, valid, outcomes) =>
        if !reportJudged(peerId, outcomes) then recoverSmallBatch(valid, peerId)
        Behaviors.same

      case RecoveredChunk(recoveryId, chunkIndex, transactions) =>
        val updated = recoveries.get(recoveryId).map { state =>
          state.copy(bufferedChunks = state.bufferedChunks.updated(chunkIndex, transactions))
        }
        updated.foreach { state =>
          recoveries = recoveries.updated(recoveryId, state)
          flushRecoveredChunks(recoveryId)
        }
        Behaviors.same

      case RecoveryFailed(recoveryId, chunkIndex, reason) =>
        context.log.debug("Failed to recover sender batch {} chunk {}: {}", recoveryId, chunkIndex, reason.toString)
        context.self ! RecoveredChunk(recoveryId, chunkIndex, Set.empty)
        Behaviors.same
    }
  }
