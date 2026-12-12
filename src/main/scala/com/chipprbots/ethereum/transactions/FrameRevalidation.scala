package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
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
  * dependency set its last simulation recorded, into ONE [[Batch]] tagged with the head and a generation, and hands it
  * to [[run]] on a thread of the revalidation's own (`txPool.frame-evaluation.revalidation-parallelism`), apart from
  * the threads that verify peers' claims: a peer's flood does not delay a head's revalidation, and a head's
  * revalidation does not starve peers' jobs.
  *
  * [[run]] reads every piece of state the revalidation needs, inside one [[ReadScope.run]] of its own thread, at the
  * batch's head: each sender's account, the type gate and the prefix's state checks
  * ([[FramePoolAdmission.stateRejection]]), whether the head changed what a dependency set records
  * ([[FramePrefixSimulator.unchangedAt]]), the simulation of a prefix that runs code and whose set changed or is
  * missing, and each payer's account. It returns values only ([[Result]]): the actor applies them, if the batch is
  * still the latest one it sent, in the order of the synchronous revalidation it replaces (evict the invalid, rebuild
  * the dependency sets, then each payer's accounting, then the EIP-8151 signer tallies).
  *
  * The proposer view this leaves (accepted by the coordinator for the owner, 2026-12-12): until a head's batch is
  * applied, a payload build may select a pooled frame transaction that the head has made invalid, for at most that
  * head, as go-ethereum's `FramePool.Pending` does while `Reset` re-simulates off its lock
  * (`core/txpool/framepool/reset.go` `Reset`, hegota-devnet-0 @ 94a7e8fa). The build drops it by import's own frame
  * execution.
  */
object FrameRevalidation:

  /** One pooled frame transaction as the actor holds it at the reset: its dependency set, if a simulation recorded one.
    */
  final case class Pooled(
      stx: SignedTransactionWithSender,
      tx: FrameTransaction,
      dependencies: Option[FramePrefixSimulator.Dependencies]
  ):
    def hash: ByteString = stx.tx.hash.value

  /** The pool's frame transactions at the reset to `head`, the `generation`-th the actor sent. */
  final case class Batch(head: BlockHeader, generation: Long, txs: Seq[Pooled])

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

  /** The batch's decisions, in the batch's order, the account of each payer at the head (the empty account for one with
    * none), and how many prefixes it simulated.
    */
  final case class Result(
      head: BlockHeader,
      generation: Long,
      decisions: Seq[(ByteString, Decision)],
      payers: Map[Address, Account],
      simulated: Int
  )

  /** The batch, read at its head on the calling thread inside one read scope. `None` when `latest` says a newer reset
    * has superseded it before it started: nothing is read for a head the pool has left.
    *
    * @throws StateUnavailable
    *   when the head's state cannot be read, by any of its reads: the batch decides nothing, and the next head's batch
    *   reads every transaction again (a dependency set is compared by value, so nothing that changed meanwhile is
    *   missed)
    */
  def run(
      batch: Batch,
      reader: BlockchainReader,
      simulator: Option[FramePrefixSimulator],
      latest: () => Long
  )(using cfg: BlockchainConfig): Option[Result] =
    if latest() != batch.generation then None
    else
      Some(ReadScope.run {
        val head = batch.head
        // through the reader's accessors (spec 018's state-accessor list), one view for every read
        val state = reader.stateAt(head)
        def accountAt(address: Address): Option[Account] = reader.accountIn(state, head, address)
        val empty = Account.empty(cfg.accountStartNonce)
        var simulated = 0
        val decisions = batch.txs.map { p =>
          val account = accountAt(p.tx.sender).getOrElse(empty)
          val decision = TxAdmission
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
          p.hash -> decision
        }
        val payers = batch.txs.iterator
          .flatMap(p => FramePoolAdmission.PayerUse.of(p.tx).map(_.payer))
          .distinct
          .map(payer => payer -> accountAt(payer).getOrElse(empty))
          .toMap
        Result(head, batch.generation, decisions, payers, simulated)
      })

  /** Whether the head changed nothing `p`'s dependency set records. A set that cannot be compared counts as changed,
    * and the prefix is simulated again; a state fault is the batch's, not the transaction's.
    */
  private def unchanged(p: Pooled, head: BlockHeader, simulator: Option[FramePrefixSimulator])(using
      BlockchainConfig
  ): Boolean =
    p.dependencies.exists { deps =>
      try simulator.exists(_.unchangedAt(deps, head))
      catch
        case unavailable: StateUnavailable  => throw unavailable
        case scala.util.control.NonFatal(_) => false
    }

  /** `p`'s prefix simulated at `head`. A simulation that throws (a VM fault) makes this transaction invalid and no
    * other, as the synchronous revalidation did; a state fault fails the batch.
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
          case unavailable: StateUnavailable => throw unavailable
          case scala.util.control.NonFatal(e) =>
            Decision.Invalid(
              TxAdmission.Rejection.FramePrefixInvalid("the prefix could not be simulated at the head"),
              Some(e.toString)
            )

  /** [[run]] as a task on `ec`, which the pool pipes back to itself. Anything it throws fails the future. */
  def onExecutor(
      ec: ExecutionContext,
      batch: Batch,
      reader: BlockchainReader,
      simulator: Option[FramePrefixSimulator],
      latest: () => Long
  )(using BlockchainConfig): Future[Option[Result]] =
    Future(run(batch, reader, simulator, latest))(using ec)

  /** `threads` daemon threads named `fukuii-frame-revalidation-<n>`. One batch runs on one thread; with more than one,
    * a superseded batch still running does not hold up the next head's.
    */
  def newExecutor(threads: Int): java.util.concurrent.ExecutorService =
    val count = new java.util.concurrent.atomic.AtomicInteger(0)
    java.util.concurrent.Executors.newFixedThreadPool(
      threads,
      (r: Runnable) =>
        val t = new Thread(r, s"fukuii-frame-revalidation-${count.incrementAndGet()}")
        t.setDaemon(true)
        t
    )
