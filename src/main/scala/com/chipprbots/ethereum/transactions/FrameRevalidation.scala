package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-8141 @ 2a8d5a46 "Revalidation" of the pool's frame transactions at a new head, off the pool actor (B-858 slice
  * S5). At a [[PendingTransactionsManager.HeadReset]] the actor snapshots its pooled frame transactions, each with the
  * dependency set its last simulation recorded, into ONE [[Batch]] tagged with the head, and hands it to [[run]] on a
  * thread of the revalidation's own (one: batches are serialised), apart from the threads that verify peers' claims: a
  * peer's flood does not delay a head's revalidation, and a head's revalidation does not starve peers' jobs.
  *
  * Batches are serialised, as go-ethereum's `Reset` is (`core/txpool/framepool/reset.go`, hegota-devnet-0 @ 94a7e8fa):
  * at most one runs, at most one waits (the latest head's; a newer head replaces it, counted as coalesced), and the
  * waiting one is snapshotted only when it starts. A batch that finishes is applied even if a newer head has arrived,
  * when its head is on the chain of the pool's head; one decided at a head a reorganisation abandoned is dropped, and
  * the waiting batch, at the pool's head, decides.
  *
  * [[run]] reads every piece of state the revalidation needs, inside one [[ReadScope.run]] of its own thread, at the
  * batch's head: each sender's account, the type gate and the prefix's state checks
  * ([[FramePoolAdmission.stateRejection]]), whether the head changed what a dependency set records
  * ([[FramePrefixSimulator.unchangedAt]]), the simulation of a prefix that runs code and whose set changed or is
  * missing, and each payer's account. It returns values only ([[Result]]); the actor applies them in the order of the
  * synchronous revalidation it replaces (evict the invalid, rebuild the dependency sets, then each payer's accounting,
  * then the EIP-8151 signer tallies), to the transactions still pooled as they were snapshotted.
  *
  * The proposer view this leaves (accepted by the coordinator for the owner, 2026-12-12): until a head's batch is
  * applied, a payload build may select a pooled frame transaction that the head has made invalid, as go-ethereum's
  * `FramePool.Pending` does while `Reset` re-simulates off its lock. The build drops it by import's own frame
  * execution.
  */
object FrameRevalidation:

  /** One pooled frame transaction as the actor holds it at the snapshot: its dependency set, if a simulation recorded
    * one, and the pool's entry for it, by which the actor recognises at apply that it is the same pooling (not removed,
    * replaced, mined, or pooled again since). The batch's thread reads `stx`, `tx` and `dependencies` only.
    */
  final case class Pooled(
      stx: SignedTransactionWithSender,
      tx: FrameTransaction,
      dependencies: Option[FramePrefixSimulator.Dependencies],
      entry: AnyRef
  ):
    def hash: ByteString = stx.tx.hash.value

  /** The pool's frame transactions at the snapshot for `head`, the batch `id`. */
  final case class Batch(head: BlockHeader, id: Long, txs: Seq[Pooled])

  /** What the head made of one transaction. */
  enum Decision:
    /** Invalid at the head: evicted, for `why`. `crash`: the simulation threw on it (not a state fault). */
    case Invalid(why: TxAdmission.Rejection, crash: Option[String])

    /** Valid; its prefix runs no code (direct evaluation decides it): its dependency set, if any, is forgotten. */
    case RunsNoCode

    /** Valid; the head changed nothing its dependency set records: the set stands, not simulated again. */
    case Unchanged

    /** Valid; simulated again at the head, which recorded `dependencies`. */
    case Simulated(dependencies: Option[FramePrefixSimulator.Dependencies])

    /** Not decided: a read of this transaction's part of the head's state failed for a reason of the node's (a missing
      * node of its sender's or payer's storage, code or path; B-858 review K1), `fault`. The transaction is kept as it
      * was, its dependency set and signer uses with it; not evicted, not remembered, nobody charged. The pool evicts
      * it, unremembered, after `txPool.frame-unpaid-builds` applied batches in a row.
      */
    case Undecided(fault: String)

  /** The batch's decisions, in the batch's order, the account of each payer at the head (the empty account for one with
    * none), how many prefixes it simulated, and how long it took on its thread.
    */
  final case class Result(
      head: BlockHeader,
      id: Long,
      decisions: Seq[(ByteString, Decision)],
      payers: Map[Address, Account],
      simulated: Int,
      durationNanos: Long = 0L
  )

  /** The batch, read at its head on the calling thread inside one read scope.
    *
    * A state-read fault ([[FrameNodeFault]]) in one transaction's reads (its sender's account, the expiry verifier, its
    * payer, its dependency set, its simulation) leaves that transaction [[Decision.Undecided]] and the rest of the
    * batch decided, as go-ethereum's `Reset` treats a simulation error as the transaction's (B-858 review K1). A payer
    * whose account cannot be read is left out of the payers (its transactions' accounting is not checked at this head).
    *
    * @throws Throwable
    *   when the head's state as a whole cannot be read ([[FrameNodeFault.ofView]]: the view cannot be opened, is not
    *   held, went stale, or the head's root is missing): the batch decides nothing, and the pool stays unreconciled
    *   until a later batch applies; the next head's batch reads every transaction again
    */
  def run(
      batch: Batch,
      reader: BlockchainReader,
      simulator: Option[FramePrefixSimulator],
      nanoTime: () => Long = () => System.nanoTime()
  )(using cfg: BlockchainConfig): Result =
    val start = nanoTime()
    ReadScope.run {
      val head = batch.head
      // through the reader's accessors (spec 018's state-accessor list), one view for every read
      val state = reader.stateAt(head)
      def accountAt(address: Address): Option[Account] = reader.accountIn(state, head, address)
      val empty = Account.empty(cfg.accountStartNonce)
      var simulated = 0
      // a fault of one transaction's reads is that transaction's; one of the head's whole state is rethrown (the guard)
      def oneTxs(fault: Throwable): Boolean = !FrameNodeFault.ofView(fault, head.stateRoot.value)
      val decisions = batch.txs.map { p =>
        val decision =
          try
            val account = accountAt(p.tx.sender).getOrElse(empty)
            TxAdmission
              .typeRejection(p.tx, head)
              .orElse(FramePoolAdmission.stateRejection(p.tx, account, head, accountAt))
              .map(Decision.Invalid(_, None))
              .getOrElse {
                if !FramePoolAdmission.runsCode(p.tx, account) then Decision.RunsNoCode
                else if unchanged(p, head, simulator) then Decision.Unchanged
                else
                  simulated += 1
                  simulate(p, account, head, simulator)
              }
          catch case FrameNodeFault(fault) if oneTxs(fault) => Decision.Undecided(fault.toString)
        p.hash -> decision
      }
      val payers = batch.txs.iterator
        .flatMap(p => FramePoolAdmission.PayerUse.of(p.tx).map(_.payer))
        .distinct
        .flatMap { payer =>
          try Some(payer -> accountAt(payer).getOrElse(empty))
          catch case FrameNodeFault(fault) if oneTxs(fault) => None
        }
        .toMap
      Result(head, batch.id, decisions, payers, simulated, nanoTime() - start)
    }

  /** Whether the head changed nothing `p`'s dependency set records. A set that cannot be compared counts as changed,
    * and the prefix is simulated again; a state-read fault is rethrown to [[run]], which decides whose it is.
    */
  private def unchanged(p: Pooled, head: BlockHeader, simulator: Option[FramePrefixSimulator])(using
      BlockchainConfig
  ): Boolean =
    p.dependencies.exists { deps =>
      try simulator.exists(_.unchangedAt(deps, head))
      catch
        case fault @ FrameNodeFault(_)      => throw fault
        case scala.util.control.NonFatal(_) => false
    }

  /** `p`'s prefix simulated at `head`. A simulation that throws on the transaction (a VM fault, or a prefix whose
    * simulation overflows the stack, B-858 review C1) makes this transaction invalid and no other, so that one pooled
    * transaction cannot stall every batch; a state-read fault is rethrown to [[run]], which decides whose it is.
    */
  private def simulate(p: Pooled, account: Account, head: BlockHeader, simulator: Option[FramePrefixSimulator])(using
      BlockchainConfig
  ): Decision =
    FramePoolAdmission.classify(p.tx) match
      case Left(rejection) => Decision.Invalid(rejection, None)
      case Right(prefix) =>
        try
          FramePoolAdmission.simulationRejection(p.tx, prefix, account, head, simulator) match
            case Left(rejection) => Decision.Invalid(rejection, None)
            case Right(deps)     => Decision.Simulated(deps)
        catch
          case fault @ FrameNodeFault(_) => throw fault
          case overflow: StackOverflowError =>
            Decision.Invalid(
              TxAdmission.Rejection.FramePrefixInvalid("the prefix's simulation overflowed the stack"),
              Some(overflow.toString)
            )
          case scala.util.control.NonFatal(e) =>
            Decision.Invalid(
              TxAdmission.Rejection.FramePrefixInvalid("the prefix could not be simulated at the head"),
              Some(e.toString)
            )

  /** [[run]] as a task on `ec`, which the pool pipes back to itself. The future always completes, as
    * [[FrameClaimEvaluator.onExecutor]]'s does (`Future.apply` would leave it incomplete on a fatal throwable, and the
    * pool would wait for the batch forever): a non-fatal throwable fails it; any other fails it and is rethrown, so the
    * thread's uncaught-exception handler still reports it; an executor that refuses the task fails it.
    */
  def onExecutor(
      ec: ExecutionContext,
      batch: Batch,
      reader: BlockchainReader,
      simulator: Option[FramePrefixSimulator]
  )(using BlockchainConfig): Future[Result] =
    val promise = Promise[Result]()
    val task: Runnable = () =>
      try promise.success(run(batch, reader, simulator))
      catch
        case scala.util.control.NonFatal(e) => promise.tryFailure(e)
        case t: Throwable =>
          promise.tryFailure(t)
          throw t
      finally
        if !promise.isCompleted then
          promise.tryFailure(new IllegalStateException("frame revalidation batch exited without a result"))
    try ec.execute(task)
    catch case scala.util.control.NonFatal(e) => promise.tryFailure(e)
    promise.future

  /** One daemon thread named `fukuii-frame-revalidation-<n>` (a new one replaces a thread a fatal error ended). One,
    * since batches are serialised (B-858 review): the `revalidation-parallelism` key, which a second thread never
    * served, was removed. A split of batches (B-863) would bring a key back.
    */
  def newExecutor(): java.util.concurrent.ExecutorService =
    val count = new java.util.concurrent.atomic.AtomicInteger(0)
    java.util.concurrent.Executors.newFixedThreadPool(
      1,
      // an EVM thread: the prefixes it simulates run the EVM without a hop (B-1054)
      (r: Runnable) =>
        com.chipprbots.ethereum.vm.EvmThreads.newThread(r, s"fukuii-frame-revalidation-${count.incrementAndGet()}")
    )
