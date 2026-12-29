package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The pool's evaluation of a peer's EIP-8141 frame transactions off its own thread, and the per-peer debt that bounds
  * the work a peer can make it do (B-871; spec 033 T007). EIP-8141 @ 2a8d5a46 "Mempool" bounds the work per transaction
  * (`MAX_VERIFY_GAS`) and says nothing per peer: the per-peer bound is go-ethereum's design (hegota-devnet-0 @
  * 94a7e8fa, `eth/fetcher/tx_fetcher.go`: `frameDebtCeiling`, `chargeFrameDebt`, charged by `Enqueue` for each
  * rejection `handleAddErrors` counts as `txpool.ErrValidationExecuted`).
  *
  * Since slice P4 the pool verified a peer's proof claims on the pool actor and charged nobody. 32 secp256k1 claims fit
  * in `MAX_VERIFY_GAS`: about 45-50 ms a transaction before B-870 (#2306), about 23 ms after it (B-865 host). The
  * claims can be replayed (a claim's message is literal unless it is 32 or 40 zero bytes), so such a transaction costs
  * its sender nothing to make. A `PooledTransactions` reply this node fetched is held to 128 KiB of announced
  * transactions, about 24 of these; an unsolicited `Transactions` broadcast is bounded only by the message size. Now,
  * in go-ethereum's order, cheapest first (`framepool/admission.go:122-133`):
  *
  *   1. on the pool actor, uncharged, everything that verifies no signature: a hash already pooled, refused or queued;
  *      the pending-nonce gate, tip, type gate, static constraints, prefix and caps; the sender's state and the direct
  *      evaluation of its prefix at the head (the default code's approval reads which claims the proof frames ASSERT,
  *      not whether they hold, so a prefix without its sender's claim is refused here); the expiry margin (B-858 S3);
  *      and the pool's own rules as a dry run (replacement, one pending per sender, the payer's exposure, the paymaster
  *      cap, the frame capacity). At most `maxQueuedPerPeer` new frame transactions of one message are taken; a peer
  *      with a transaction of a sender already queued gets no second one of it queued;
  *   1. queued ([[FrameEvaluationQueue]]), bounded by count, bytes and a per-peer share;
  *   1. when it starts, a job that waited across a head is read again at the pool's head (B-858 S3); the claims are
  *      verified, and a prefix that runs code simulated, on a small executor of the pool's own
  *      ([[FrameClaimEvaluator]]); the verdict comes back to the actor as a message;
  *   1. a claim that does not hold (or a verifier that throws on the transaction's bytes), or a prefix its simulation
  *      refuses, refuses the transaction and charges the peer ([[FrameDebt]], [[FrameEvaluationConfig.verdictCharge]]).
  *      A verdict of a head that moved during the job runs once more at the new head (B-858 S3). Otherwise the actor
  *      applies every rule again at the job's head, and a refusal there is charged by its kind
  *      ([[FrameEvaluationConfig.admissionCharge]]); an expired transaction a peer sent with little time left charges
  *      that peer once ([[FrameEvaluationConfig.expiryCharge]]);
  *   1. a peer above the debt ceiling, or any peer while the node as a whole is, has its frame transactions withheld:
  *      neither fetched nor verified, never disconnected.
  *
  * go-ethereum `hegota-devnet-0` @ 94a7e8fa keeps the same debt in its tx fetcher (`eth/fetcher/tx_fetcher.go:86-130,
  * 451-464, 568-603`). Two differences, both fukuii policy, accepted by the owner for now (2026-12-12): go-ethereum
  * charges only a rejection reached after a prefix was simulated (`framepool/admission.go` `rejected`) and never
  * charges claims, where fukuii charges a claim failure; and go-ethereum charges a flat 40 ms, where fukuii charges the
  * measured time times a factor, with go-ethereum's 40 ms as the least. See [[FrameEvaluationConfig]].
  */
object FrameEvaluation:

  /** A peer's frame transaction waiting for, or under, claim verification.
    *
    * @param debtor
    *   whom the work is charged to: the peer's node id, or its connection id when the node id is not known
    * @param bytes
    *   its encoded size, counted against the queue's byte bound
    * @param rules
    *   the fork rules its claims are verified under, read at the head the pool held when it queued it
    * @param head
    *   the head the pool checked it against when it queued it: a prefix that runs code is simulated over this head's
    *   state (B-858)
    * @param account
    *   its sender's account at `head`, as the pool read it (the empty account for a sender with none)
    * @param attempt
    *   1 for the job made at delivery; 2 for the one made again at a new head because the head moved while the first
    *   ran (B-858 S3, go-ethereum `framepool` `admitAttempts = 2`). There is no third
    * @param claimsHeld
    *   the claims were verified by the first attempt under the same [[rules]]: only the simulation runs (go-ethereum
    *   verifies the protocol claims once, before its attempts loop)
    * @param priorNanos
    *   the measured time of the earlier attempt, if any: with this attempt's, what the transaction cost to evaluate,
    *   the basis of the charge on an unmined expiry (B-858 S3)
    * @param alternates
    *   other peers that announced it, at most `ParkedAlternates`, read when it was delivered (B-858 S3, herald W2): one
    *   is asked if the job ends with the transaction neither pooled nor remembered
    * @param replaces
    *   the hash of the pooled frame transaction at its sender and nonce that it replaces, as the pool's rules last read
    *   it (B-889: at delivery, and again at each re-stamp and re-dispatch); None for a transaction that replaces none.
    *   A job whose target is no longer the one pooled at its sender and nonce when it starts meets the pool's rules
    *   again before it runs; at the verdict the pool's rules read the pool as it is then (go-ethereum `commit`)
    */
  final case class Job(
      stx: SignedTransactionWithSender,
      tx: FrameTransaction,
      peer: PeerId,
      debtor: String,
      bytes: Long,
      rules: FramePoolAdmission.ClaimRules,
      head: BlockHeader,
      account: Account,
      attempt: Int = 1,
      claimsHeld: Boolean = false,
      priorNanos: Long = 0L,
      alternates: Seq[PendingAnnouncements.Announcement] = Nil,
      replaces: Option[ByteString] = None
  ):
    /** What the job is held and matched under: these exact bytes (EIP-8141 "Networking"). */
    def payloadHash: ByteString = stx.tx.payloadHash.value
    def sender: Address = tx.sender

  /** What claim verification decided, and how long it took.
    *
    * @param rejection
    *   the first claim that does not hold ([[FramePoolAdmission.claimRejection]]), if any
    * @param elapsedNanos
    *   the wall time of the verification, on the evaluator's ticker
    * @param crash
    *   the verifier or the simulation threw (a non-fatal exception) on the transaction's bytes: what it threw. It
    *   refuses the transaction ([[rejection]] is set), and is charged like a claim that does not hold
    * @param dependencies
    *   for a prefix that runs code and passed its simulation (B-858): the dependency set the simulation recorded at the
    *   job's head (EIP-8141 "Acceptance Algorithm" step 7; EIP-8151 signer dependencies)
    * @param nodeFault
    *   the job could not be decided for a reason of this node's, not the transaction's: a read of the head's state
    *   failed ([[FrameNodeFault]]: a `StateFault` on the unified layout, a missing node on the hash scheme). No
    *   [[rejection]], nothing charged, nothing remembered: the transaction is neither pooled nor refused, and can be
    *   fetched again
    * @param simulated
    *   the [[rejection]] is the simulation's (a refusal of the prefix at `head`, or a simulation that threw), not the
    *   claims': it holds for the job's head only, and is decided again when the head has moved (B-858 S3)
    */
  final case class Verdict(
      rejection: Option[TxAdmission.Rejection],
      elapsedNanos: Long,
      crash: Option[String] = None,
      dependencies: Option[FramePrefixSimulator.Dependencies] = None,
      nodeFault: Option[String] = None,
      simulated: Boolean = false
  )

/** The work a peer's frame transaction costs, off the pool actor. */
trait FrameClaimEvaluator:
  /** Verify `job`'s proof claims. The future completes with the verdict, or fails if the evaluator itself could not run
    * it (the pool drops the transaction then, uncharged: the fault is the node's). It always completes.
    */
  def evaluate(job: FrameEvaluation.Job): Future[FrameEvaluation.Verdict]

object FrameClaimEvaluator:

  /** On `ec`, timed with `nanoTime` (`System.nanoTime` in the node; a spec's own ticker, so that the charge is a number
    * the spec chose). `verify` is [[FramePoolAdmission.claimRejection]]; a spec passes one that throws.
    *
    * The future always completes, so the pool's verification slot is always released:
    *   - a verification that throws a non-fatal exception is a refusal ([[FrameEvaluation.Verdict.crash]]), as a
    *     simulation that throws refuses its transaction (`PendingTransactionsManager` `frameSimulationRejection`);
    *   - any other throwable fails the future (the library boxes it in an `ExecutionException`) and is rethrown, so
    *     that the thread's uncaught-exception handler still reports it. `Future.apply` would not do this: the library's
    *     `Promise.Transformation.handleFailure` completes the promise only for `NonFatal` and `InterruptedException`,
    *     and rethrows anything else with the promise left incomplete (scala-library 3.9.0, read in its bytecode,
    *     2026-12-12).
    *   - a ticker that throws, or a throwable while the crash verdict is built, fails the future (non-fatal) or fails
    *     it and is rethrown (fatal); whatever way the task exits, the promise is completed;
    *   - an executor that refuses the task (shut down) fails the future.
    *
    * Once the claims hold, `simulate` runs on the same thread, in the same task (B-858): `None` for a prefix that runs
    * no code, otherwise the simulation's refusal or its dependency set ([[simulation]]). The verdict's time is the
    * claims' and the simulation's together. A state-read fault ([[FrameNodeFault]], on either scheme) is the node's
    * fault ([[FrameEvaluation.Verdict.nodeFault]]), never a refusal; any other non-fatal throwable is a crash verdict,
    * as a verifier's is, and so is a `StackOverflowError` thrown by the simulation (the prefix's call depth, not the
    * node's fault).
    *
    * Nothing is logged here: the pool logs on its own thread.
    */
  def onExecutor(
      ec: ExecutionContext,
      nanoTime: () => Long = () => System.nanoTime(),
      verify: FrameEvaluation.Job => Option[TxAdmission.Rejection] = job =>
        FramePoolAdmission.claimRejection(job.tx, job.rules.warmAccess),
      simulate: FrameEvaluation.Job => Option[Either[TxAdmission.Rejection, FramePrefixSimulator.Dependencies]] =
        noSimulation
  ): FrameClaimEvaluator =
    new FrameClaimEvaluator:
      def evaluate(job: FrameEvaluation.Job): Future[FrameEvaluation.Verdict] =
        val promise = Promise[FrameEvaluation.Verdict]()
        val task: Runnable = () =>
          try
            val start = nanoTime()
            // what a crash is said to have stopped: the claims until they hold, the simulation after
            var simulating = false
            try
              val verdict = (if job.claimsHeld then None else verify(job)) match
                case Some(refused) => FrameEvaluation.Verdict(Some(refused), nanoTime() - start)
                case None =>
                  simulating = true
                  simulate(job) match
                    case None => FrameEvaluation.Verdict(None, nanoTime() - start)
                    case Some(Left(refused)) =>
                      FrameEvaluation.Verdict(Some(refused), nanoTime() - start, simulated = true)
                    case Some(Right(deps)) =>
                      FrameEvaluation.Verdict(None, nanoTime() - start, dependencies = Some(deps))
              promise.success(verdict)
            catch
              case FrameNodeFault(fault) =>
                promise.trySuccess(
                  FrameEvaluation.Verdict(None, nanoTime() - start, nodeFault = Some(fault.toString))
                )
              // a prefix whose simulation overflows this thread's stack: the transaction's, as in the revalidation
              // ([[FrameRevalidation]]). A crash verdict, charged as one, and the thread lives; left to the fatal arm
              // below it was remembered but never charged, one free simulation for every new hash
              case _: StackOverflowError if simulating =>
                promise.trySuccess(
                  FrameEvaluation.Verdict(
                    Some(TxAdmission.Rejection.FramePrefixInvalid("the prefix's simulation overflowed the stack")),
                    nanoTime() - start,
                    Some("java.lang.StackOverflowError"),
                    simulated = true
                  )
                )
              case scala.util.control.NonFatal(e) =>
                val what =
                  if simulating then "the validation prefix could not be simulated"
                  else "the proof claims could not be verified"
                promise.trySuccess(
                  FrameEvaluation.Verdict(
                    Some(TxAdmission.Rejection.FramePrefixInvalid(what)),
                    nanoTime() - start,
                    Some(e.toString),
                    simulated = simulating
                  )
                )
          catch
            // the ticker threw, or building the crash verdict did: no verdict, the evaluator's fault
            case scala.util.control.NonFatal(e) => promise.tryFailure(e)
            case t: Throwable =>
              promise.tryFailure(t)
              throw t
          finally
            if !promise.isCompleted then
              promise.tryFailure(new IllegalStateException("frame evaluator exited without a verdict"))
        try ec.execute(task)
        catch case scala.util.control.NonFatal(e) => promise.tryFailure(e)
        promise.future

  /** No simulation: a pool without a prefix simulator verifies claims only. */
  val noSimulation: FrameEvaluation.Job => Option[Either[TxAdmission.Rejection, FramePrefixSimulator.Dependencies]] =
    _ => None

  /** The simulation an evaluation job runs once its claims hold (B-858): `None` for a prefix that runs no code at the
    * job's head ([[FramePoolAdmission.runsCode]]); otherwise the prefix simulated over the state of `job.head`
    * ([[FramePrefixSimulator]], a scratch world of its own), inside a [[ReadScope]] opened and closed on the calling
    * thread, so that a state behind the head is held for exactly as long as the simulation reads it. It reads nothing
    * the pool actor owns: only the job, the simulator and the chain's state.
    *
    * The proof frames' protocol-verifier claims are verified again inside the simulation (`FrameTxExecutor` runs the
    * proof frames as a block does); accepted for now, so that execution is not changed here.
    */
  def simulation(simulator: FramePrefixSimulator)(using
      BlockchainConfig
  ): FrameEvaluation.Job => Option[Either[TxAdmission.Rejection, FramePrefixSimulator.Dependencies]] = job =>
    Option.when(FramePoolAdmission.runsCode(job.tx, job.account)) {
      FramePoolAdmission.classify(job.tx).flatMap { prefix =>
        ReadScope
          .run(FramePoolAdmission.simulationRejection(job.tx, prefix, job.account, job.head, Some(simulator)))
          .flatMap(
            _.toRight(TxAdmission.Rejection.FramePrefixInvalid("the prefix that runs code was not simulated"))
          )
      }
    }

  /** Make, on the calling thread, the objects the evaluator's threads would otherwise make on first use (protocol TL3):
    * the metrics object an unexplained precompile failure records into, and the state-read cache sizes the VM and the
    * scratch world read. The node calls it as it builds the pool, before any evaluator thread exists.
    */
  def prepare(): Unit =
    val _ = com.chipprbots.ethereum.vm.PrecompileDivergence.UnexplainedCounter
    val sizes = Seq(
      com.chipprbots.ethereum.utils.StateReadCacheConfig.jumpDestCacheBytes,
      com.chipprbots.ethereum.utils.StateReadCacheConfig.jumpDestBlockMemoBytes,
      com.chipprbots.ethereum.utils.StateReadCacheConfig.codeCacheBytes,
      com.chipprbots.ethereum.utils.StateReadCacheConfig.codeSizeCacheBytes,
      com.chipprbots.ethereum.utils.StateReadCacheConfig.prefetchedNodeBytes,
      com.chipprbots.ethereum.utils.StateReadCacheConfig.worldReadMemoEntries.toLong
    )
    require(sizes.forall(_ >= 0), s"a state-read cache size is negative: $sizes")

  /** The pool's own executor: `threads` daemon threads, `fukuii-frame-evaluation-N`. */
  def newExecutor(threads: Int): java.util.concurrent.ExecutorService =
    val count = new java.util.concurrent.atomic.AtomicInteger(0)
    java.util.concurrent.Executors.newFixedThreadPool(
      threads,
      // an EVM thread: the prefixes it simulates run the EVM without a hop (B-1054)
      (r: Runnable) =>
        com.chipprbots.ethereum.vm.EvmThreads.newThread(r, s"fukuii-frame-evaluation-${count.incrementAndGet()}")
    )

/** The pool's numbers for [[FrameEvaluation]]: `txPool.frame-evaluation` in the configuration. Every one is policy,
  * accepted by the owner for now (2026-12-12, B-871); where go-ethereum has the same knob its value is the default.
  *
  * @param debtCeiling
  *   go-ethereum `frameDebtCeiling` (tx_fetcher.go:103): debt above it withholds the peer's frame transactions
  * @param maxDebtors
  *   go-ethereum `maxFrameDebtors` (tx_fetcher.go:109): the peers whose debt is remembered, least recently charged
  *   forgotten first
  * @param nodeShare
  *   go-ethereum `frameNodeRejectThrottle / frameRejectThrottle` = 1/8 (tx_fetcher.go:118): the part of every charge
  *   the node as a whole also owes, under the same ceiling
  * @param chargeFloor
  *   the least any charge is (claim failures, refused simulations, the moved-pool and signer-cap refusals at the
  *   verdict, a third node fault at one head, an unmined expiry: [[verdictCharge]], [[admissionCharge]]). The number is
  *   go-ethereum's `frameRejectThrottle`, 40 ms (tx_fetcher.go:92), but not the same charge: go-ethereum charges it
  *   flat for a rejection after a prefix simulation and charges nothing for claims. FUKUII POLICY, accepted by the
  *   owner for now: the B-865 proposal had a 1 ms floor
  * @param chargeFactor
  *   how many times its measured time a refusal any relayer could have found on its own is charged, when that is above
  *   the floor: a claim that does not hold, and a simulation's refusal for a trace rule that forbids an operation
  *   ([[StaticTraceRules]]). Every other simulated refusal is charged its measured time once ([[verdictCharge]]).
  *   FUKUII POLICY, accepted by the owner for now (B-865 proposal, 10); go-ethereum charges no measured time
  * @param parallelism
  *   how many verifications run at once, each on a thread of its own. FUKUII POLICY, accepted by the owner for now
  * @param maxQueued
  *   the most transactions waiting, all peers together. FUKUII POLICY, accepted by the owner for now (go-ethereum has
  *   no queue: it evaluates on the delivering peer's goroutine)
  * @param maxQueuedBytes
  *   the most bytes of transactions waiting. FUKUII POLICY, accepted by the owner for now
  * @param maxQueuedPerPeer
  *   the most transactions one debtor may have waiting or under verification, and the most frame transactions of one
  *   message the pool takes on its own thread (the rest of the message's are dropped unprocessed): one full
  *   `PooledTransactions` request (`MaxTxRetrievals`). FUKUII POLICY, accepted by the owner for now
  * @param chargeMovedPool
  *   whether a refusal at the verdict that the dry run before the job did not make, because the pool moved while the
  *   job ran (the payer's exposure, the paymaster cap, the frame capacity, the sender's pending transaction, a
  *   replacement's price bump, the delegation and reservation rules), is charged the floor ([[movedPoolCharge]]).
  *   go-ethereum charges every rejection after a prefix simulation its flat `frameRejectThrottle`. FUKUII POLICY,
  *   accepted by the coordinator for the owner for now (2026-12-12)
  * @param peerExpiryMargin
  *   FUKUII POLICY, the owner's decision (B-858 S3): a peer's frame transaction whose expiry verifier frame's deadline
  *   is below the head's timestamp plus this is refused ([[TxAdmission.Rejection.FrameExpiresSoon]]), in the dry run
  *   before its job, at its verdict and in the dry run before a re-dispatch. Whole seconds (a fraction is dropped);
  *   zero disables it. The default is one slot of a 12-second chain; a chain with another slot length sets it. A
  *   transaction without an expiry verifier frame has no deadline (EIP-8141 @ 2a8d5a46 "Expiry Verifier Frame": "A node
  *   MUST drop a frame transaction from the public mempool if it contains an `expiry_verify` frame whose deadline is
  *   less than the node's view of the current block timestamp") and is not touched by it
  * @param expiryChargeWindow
  *   FUKUII POLICY, the owner's decision (B-858 S3): a peer's frame transaction pooled with a lifetime (its deadline
  *   less the admission head's timestamp) of at most this, then evicted as expired at a head, unmined, charges the
  *   debtor whose delivery pooled it once [[expiryCharge]]. Zero disables it
  * @param jobTimeout
  *   FUKUII POLICY (B-892): a job under verification for longer than this, on the pool's clock, is given up on the
  *   pool's fetch-timeout tick: its slot released, its transaction remembered as refused (bytes that hang the evaluator
  *   are not replayed for free) but neither charged nor counted, no other announcer asked, said at ERROR, and a
  *   completion that comes back later ignored. It recovers a job whose result never comes back because the
  *   `OutOfMemoryError` was thrown again inside the evaluator's own handlers (the executor replaces the dead worker).
  *   It does not un-wedge a thread of the fixed pool that hangs: that thread stays taken, later jobs queue behind it on
  *   the executor and are given up in turn, so at `parallelism` 1 every peer's frame evaluation stops until restart. A
  *   real job is bounded by `MAX_VERIFY_GAS` and takes well under a second; go-ethereum has no such knob (it evaluates
  *   on the delivering peer's goroutine)
  */
final case class FrameEvaluationConfig(
    debtCeiling: FiniteDuration,
    maxDebtors: Int,
    nodeShare: Double,
    chargeFloor: FiniteDuration,
    chargeFactor: Double,
    parallelism: Int,
    maxQueued: Int,
    maxQueuedBytes: Long,
    maxQueuedPerPeer: Int,
    chargeMovedPool: Boolean = true,
    peerExpiryMargin: FiniteDuration = 12.seconds,
    expiryChargeWindow: FiniteDuration = 96.seconds,
    jobTimeout: FiniteDuration = 30.seconds
):
  require(debtCeiling >= Duration.Zero, "frame-evaluation.debt-ceiling must not be negative")
  require(maxDebtors >= 1, "frame-evaluation.max-debtors must be at least 1")
  require(nodeShare >= 0 && nodeShare <= 1, "frame-evaluation.node-share must be within [0, 1]")
  require(chargeFloor >= Duration.Zero, "frame-evaluation.charge-floor must not be negative")
  require(peerExpiryMargin >= Duration.Zero, "frame-evaluation.peer-expiry-margin must not be negative")
  require(expiryChargeWindow >= Duration.Zero, "frame-evaluation.expiry-charge-window must not be negative")
  require(jobTimeout >= 1.second, "frame-evaluation.job-timeout must be at least 1 second")
  require(chargeFactor >= 0, "frame-evaluation.charge-factor must not be negative")
  require(parallelism >= 1, "frame-evaluation.parallelism must be at least 1")
  require(maxQueued >= 1, "frame-evaluation.max-queued must be at least 1")
  require(maxQueuedBytes >= 1, "frame-evaluation.max-queued-bytes must be at least 1")
  require(maxQueuedPerPeer >= 1, "frame-evaluation.max-queued-per-peer must be at least 1")

  /** What one claim failure whose verification took `elapsedNanos` is charged, in nanoseconds. */
  def charge(elapsedNanos: Long): Long =
    math.max(chargeFloor.toNanos, math.min(Long.MaxValue.toDouble, chargeFactor * elapsedNanos.max(0L)).toLong)

  /** What a refusal at the verdict that the pool's move made is charged, in nanoseconds: the floor, or nothing with
    * `charge-moved-pool` off.
    */
  def movedPoolCharge: Long = if chargeMovedPool then chargeFloor.toNanos else 0L

  /** What a peer's frame transaction refused for `why` when the pool decides it again at the verdict (the claims, and a
    * prefix that runs code its simulation, held; B-858 S4) is charged, in nanoseconds, the job having taken
    * `elapsedNanos`:
    *
    *   - the head moved during the job's second attempt too (`headMoved`, "second move only", B-858 S3; a first move
    *     re-dispatches the job at the new head, where it is decided and charged by the rows below): nothing, and the
    *     refusal ([[TxAdmission.Rejection.FrameRetry]]) is neither counted by flood control nor remembered (the pool
    *     decides on it again when it is fetched again). A deliberate deviation from go-ethereum, whose framepool
    *     charges a head change: `core/txpool/framepool/ admission.go` `add` returns `rejected(ErrHeadChanged,
    *     executed)` after its second attempt (hegota-devnet-0 @ 94a7e8fa, line 209), and `eth/fetcher/tx_fetcher.go`
    *     `Enqueue` charges every `ErrValidationExecuted` its flat `frameRejectThrottle`. The peer chose neither the
    *     head nor when it moved. What a prefix could gain from a move is closed twice: a job is stamped with the pool's
    *     head when it starts, not when it was queued (a job that waited across a head is re-read at the new head by the
    *     same dry run, without counting an attempt), and a re-dispatched job goes ahead of every waiting one. So a job
    *     is free only if a head lands during its own run, twice. A refusal by the dry run at the new head before the
    *     re-dispatch is free, uncounted and unremembered too (FUKUII POLICY: go-ethereum's `precheckState` refusal in
    *     its second attempt is `rejected(err, executed = true)`, so charged the throttle);
    *   - the EIP-8151 signer cap ([[TxAdmission.Rejection.FrameSignerCap]]): the measured time at factor 1, with the
    *     floor ([[measuredCharge]]), not `charge-factor`. The factor penalises what any honest peer could have checked
    *     before relaying (a claim that does not hold, a prefix that breaks the trace rules); a peer cannot know this
    *     node's signer tallies, so it pays for the work it caused and no more;
    *   - a pool rule the dry run before the job passed and the pool's move since fails (the payer's exposure, the
    *     paymaster cap, the frame capacity, the sender's pending transaction, a replacement's price bump, a delegated
    *     sender's in-flight limit, another subpool's reservation): [[movedPoolCharge]];
    *   - anything else (a rule of the node's own, a refusal the dry run made already): nothing. That includes the
    *     expiry margin ([[TxAdmission.Rejection.FrameExpiresSoon]], B-858 S3), which is not counted by flood control
    *     either, but is remembered.
    *
    * Outside this table, a transaction this pool took from a peer with at most [[expiryChargeWindow]] to live, and then
    * evicted at a head as expired unmined, charges that peer once [[expiryCharge]] (B-858 S3); a mined, replaced,
    * cleared, local or reinjected one never does.
    *
    * `AlreadyKnown` is not in the table: the verdict of a transaction pooled meanwhile returns before any rule is
    * applied.
    */
  def admissionCharge(why: TxAdmission.Rejection, elapsedNanos: Long, headMoved: Boolean): Long =
    import TxAdmission.Rejection
    if headMoved then 0L
    else
      why match
        case _: Rejection.FrameSignerCap                                          => measuredCharge(elapsedNanos)
        case _: Rejection.FramePayerExposure | _: Rejection.FramePaymasterCap     => movedPoolCharge
        case Rejection.FrameCapacityUnderpriced | Rejection.FrameSenderPending    => movedPoolCharge
        case Rejection.ReplaceUnderpriced | _: Rejection.ReplaceUnderpricedDetail => movedPoolCharge
        case Rejection.InflightTxLimitReached | Rejection.AlreadyReserved         => movedPoolCharge
        case _                                                                    => 0L

  /** What a refusal in a job's own verdict is charged, in nanoseconds (B-858 S3, the coordinator's decision, FUKUII
    * POLICY): split by what the relaying peer could have found on its own.
    *
    *   - a claim that does not hold, or a verifier that threw on the bytes (`simulated` false): [[charge]], `charge-
    *     factor` times the measured time with the floor. Claims read no state: any relayer checks them for free;
    *   - a simulation's refusal for a trace rule that forbids an operation ([[StaticTraceRules]]: a banned opcode, a
    *     write, a foreign read, a creation or a value-bearing call outside its place, `GAS` not before a call,
    *     `TIMESTAMP` outside the canonical expiry verifier, a read of the frame's gas used): [[charge]]. These do not
    *     turn on what a read returned; only on whether the path reaches the operation, and a validation path that
    *     reaches a forbidden operation in any state is not an honest wallet's;
    *   - every other simulated refusal, and a simulation that threw (`crashed`): [[measuredCharge]], the measured time
    *     once, with the floor. The prefix reverted, did not approve, ran out of gas, met a nested target without code
    *     or with a delegation, or a deploy met code that a block may have changed: what a peer one block behind relays
    *     honestly. A throw inside the simulator is more likely this node's fault or a state it cannot read than
    *     anything a relayer could check; the transaction still pays what it cost. go-ethereum charges a flat 40 ms for
    *     every rejection after a simulation (`tx_fetcher.go:92`, `:543`), and nothing for claims.
    */
  def verdictCharge(
      why: TxAdmission.Rejection,
      elapsedNanos: Long,
      simulated: Boolean,
      crashed: Boolean
  ): Long =
    if !simulated then charge(elapsedNanos)
    else
      why match
        case TxAdmission.Rejection.FrameTrace(rule) if !crashed && FrameEvaluationConfig.staticTraceRule(rule) =>
          charge(elapsedNanos)
        case _ => measuredCharge(elapsedNanos)

  /** The margin [[peerExpiryMargin]] in whole seconds, the unit of a deadline and a block timestamp. */
  def peerExpiryMarginSeconds: BigInt = BigInt(peerExpiryMargin.toSeconds)

  /** Whether a peer's transaction pooled with `lifetime` seconds left (deadline less the admission head's timestamp)
    * charges its debtor when it expires in the pool unmined ([[expiryChargeWindow]]).
    */
  def chargesExpiry(lifetime: BigInt): Boolean =
    expiryChargeWindow > Duration.Zero && lifetime <= BigInt(expiryChargeWindow.toSeconds)

  /** What an unmined expiry charges (B-858 S3): the transaction's measured evaluation time, every attempt's, at factor
    * 1, with the floor.
    */
  def expiryCharge(measuredNanos: Long): Long = measuredCharge(measuredNanos)

  /** The measured time at factor 1, with the floor, in nanoseconds. */
  def measuredCharge(elapsedNanos: Long): Long = math.max(chargeFloor.toNanos, elapsedNanos.max(0L))

object FrameEvaluationConfig:

  val Default: FrameEvaluationConfig = FrameEvaluationConfig(
    debtCeiling = 10.seconds,
    maxDebtors = 4096,
    nodeShare = 1.0 / 8,
    chargeFloor = 40.millis,
    chargeFactor = 10.0,
    parallelism = 1,
    maxQueued = 1024,
    maxQueuedBytes = 16L * 1024 * 1024,
    maxQueuedPerPeer = PendingAnnouncements.MaxTxRetrievals,
    chargeMovedPool = true,
    peerExpiryMargin = 12.seconds,
    expiryChargeWindow = 96.seconds,
    jobTimeout = 30.seconds
  )

  /** The trace rules (`vm.ValidationPrefixTracer` and `ledger.FramePrefixSimulator` reasons, read 2026-12-12) that
    * forbid an operation in any state; charged `charge-factor` ([[FrameEvaluationConfig.verdictCharge]]). Whether a
    * path reaches the operation can turn on the sender's own storage, so a relayer at another head may not have seen
    * it; the policy is that a validation path able to reach a forbidden operation in some state is not a compliant
    * wallet's (EIP-8141 "Mempool"), and relaying it is charged as such. Left out on purpose, as their outcome turns on
    * state: "delegated nested target" and "empty nested target" (the target's code), "keyed paymaster" (the paymaster's
    * code, which a mined set-key changes), "out of gas in nested call" (gas read from state: cold or warm, storage),
    * the deploy rules "deploy sender already has code", "delegated deploy factory" and "deploy installed no sender
    * code" (code a block can change), and "unpaired call exit" (the tracer's own fault). A rule not named here is
    * charged its measured time once: a new tracer reason fails safe.
    */
  val StaticTraceRules: Set[String] = Set(
    "timestamp outside canonical expiry verifier",
    "gas not followed by call",
    "value-bearing call or creation",
    "creation outside deploy frame",
    "creation outside sender deploy",
    "storage write outside sender deploy",
    "foreign storage read",
    "frame gas usage read"
  )

  def staticTraceRule(rule: String): Boolean = rule.startsWith("banned opcode ") || StaticTraceRules.contains(rule)

  /** `txPool.frame-evaluation`, each key optional: a key left out takes its [[Default]]. */
  def apply(txPool: com.typesafe.config.Config): FrameEvaluationConfig =
    if !txPool.hasPath("frame-evaluation") then Default
    else
      val c = txPool.getConfig("frame-evaluation")
      def duration(key: String, default: FiniteDuration) =
        if c.hasPath(key) then c.getDuration(key).toNanos.nanos else default
      def int(key: String, default: Int) = if c.hasPath(key) then c.getInt(key) else default
      def double(key: String, default: Double) = if c.hasPath(key) then c.getDouble(key) else default
      FrameEvaluationConfig(
        debtCeiling = duration("debt-ceiling", Default.debtCeiling),
        maxDebtors = int("max-debtors", Default.maxDebtors),
        nodeShare = double("node-share", Default.nodeShare),
        chargeFloor = duration("charge-floor", Default.chargeFloor),
        chargeFactor = double("charge-factor", Default.chargeFactor),
        parallelism = int("parallelism", Default.parallelism),
        maxQueued = int("max-queued", Default.maxQueued),
        maxQueuedBytes =
          if c.hasPath("max-queued-bytes") then c.getBytes("max-queued-bytes").longValue else Default.maxQueuedBytes,
        maxQueuedPerPeer = int("max-queued-per-peer", Default.maxQueuedPerPeer),
        chargeMovedPool =
          if c.hasPath("charge-moved-pool") then c.getBoolean("charge-moved-pool") else Default.chargeMovedPool,
        peerExpiryMargin = duration("peer-expiry-margin", Default.peerExpiryMargin),
        expiryChargeWindow = duration("expiry-charge-window", Default.expiryChargeWindow),
        jobTimeout = duration("job-timeout", Default.jobTimeout)
      )

/** Each peer's unpaid frame-validation debt, and the node's, decaying one for one with the pool's clock (go-ethereum
  * `frameDebt`, `chargeFrameDebt`, tx_fetcher.go:121-130, 568-603). Debt is keyed by debtor (the peer's node id), so it
  * outlives a disconnect until it has decayed; at most `config.maxDebtors` are remembered, the least recently charged
  * forgotten first, and a debtor whose debt has decayed to nothing is forgotten.
  *
  * Not thread-safe: the pool actor owns it. Time is the pool's clock (epoch milliseconds), so a spec moves it.
  */
final class FrameDebt(config: FrameEvaluationConfig, clock: () => Long):

  final private class Owed(var nanos: Long, var at: Long):
    def remaining(now: Long): Long =
      val elapsed = math.max(0L, now - at)
      if elapsed >= Long.MaxValue / 1_000_000L then 0L else math.max(0L, nanos - elapsed * 1_000_000L)

  /** Insertion order is charge order: re-inserted on every charge, so the head is the least recently charged. */
  private val debts = mutable.LinkedHashMap.empty[String, Owed]
  private val node = new Owed(0L, clock())

  /** Charge `debtor` `nanos`, and the node its share of it. */
  def charge(debtor: String, nanos: Long): Unit =
    if nanos > 0 then
      val now = clock()
      forgetDecayed(now)
      val owed = debts.remove(debtor).getOrElse(new Owed(0L, now))
      owed.nanos = saturatingAdd(owed.remaining(now), nanos)
      owed.at = now
      debts.update(debtor, owed)
      while debts.size > config.maxDebtors do debts.remove(debts.head._1)
      node.nanos = saturatingAdd(node.remaining(now), (nanos * config.nodeShare).toLong)
      node.at = now

  /** What `debtor` owes now, in nanoseconds. */
  def owedBy(debtor: String): Long = debts.get(debtor).fold(0L)(_.remaining(clock()))

  /** What the node as a whole owes now, in nanoseconds. */
  def owedByNode: Long = node.remaining(clock())

  /** Whether `debtor`'s frame transactions are withheld now: its debt, or the node's, is above the ceiling. */
  def withholds(debtor: String): Boolean =
    val ceiling = config.debtCeiling.toNanos
    owedBy(debtor) > ceiling || owedByNode > ceiling

  /** How many debtors are remembered. */
  def size: Int = debts.size

  private def forgetDecayed(now: Long): Unit =
    while debts.nonEmpty && debts.head._2.remaining(now) == 0L do debts.remove(debts.head._1)

  private def saturatingAdd(a: Long, b: Long): Long = if a > Long.MaxValue - b then Long.MaxValue else a + b

/** The peers' frame transactions waiting for claim verification, and those under it. Bounded by count, bytes and a
  * per-debtor share, and one job per sender per debtor (waiting or running): one peer cannot buy k verifications for
  * the one pool slot a sender may hold. The rule is the debtor's, not the sender's: were it global, a peer could queue
  * a transaction naming someone else's sender with claims that fail, and turn away that sender's real transaction from
  * every other peer while it waited (beacon's review). n peers can still buy n verifications for one sender's slot,
  * bounded by the number of peers and each one's share, and each failed one is charged to its peer. Taken one debtor at
  * a time, round robin, so that one peer's full reply does not stand ahead of every other peer's transactions. Not
  * thread-safe: the pool actor owns it.
  */
final class FrameEvaluationQueue(config: FrameEvaluationConfig):
  import FrameEvaluation.Job

  /** Why a job was not queued. */
  enum Refusal:
    case Full, PeerShareFull, SenderQueued

  /** A job under verification: the ticket its start was given, and when it started, on the pool's clock. */
  final private case class Running(job: Job, ticket: Long, startedAt: Long)

  private val waiting = mutable.LinkedHashMap.empty[String, mutable.Queue[Job]]
  private val queuedHashes = mutable.HashSet.empty[ByteString]
  private val running = mutable.HashMap.empty[ByteString, Running]
  private val perDebtor = mutable.HashMap.empty[String, Int]
  // (debtor, sender): one job a sender per debtor, waiting or running
  private val senders = mutable.HashSet.empty[(String, Address)]
  private var queuedBytes: Long = 0L
  private var queuedCount: Int = 0

  /** Whether the transaction with payload hash `hash` is waiting or under verification. */
  def holds(hash: ByteString): Boolean = queuedHashes.contains(hash) || running.contains(hash)

  /** Whether a transaction of `sender` from `debtor` is waiting or under verification. */
  def holdsSender(debtor: String, sender: Address): Boolean = senders.contains(debtor -> sender)

  def queued: Int = queuedCount
  def bytes: Long = queuedBytes
  def inFlight: Int = running.size

  /** How many jobs of `debtor` are waiting or under verification. */
  def heldFor(debtor: String): Int = perDebtor.getOrElse(debtor, 0)

  /** Queue `job`, or say why not. The caller has checked that its hash is not already held. */
  def offer(job: Job): Either[Refusal, Unit] =
    if senders.contains(job.debtor -> job.sender) then Left(Refusal.SenderQueued)
    else if heldFor(job.debtor) >= config.maxQueuedPerPeer then Left(Refusal.PeerShareFull)
    else if queuedCount >= config.maxQueued || queuedBytes + job.bytes > config.maxQueuedBytes then Left(Refusal.Full)
    else
      waiting.getOrElseUpdate(job.debtor, mutable.Queue.empty).enqueue(job)
      queuedHashes += job.payloadHash
      senders += (job.debtor -> job.sender)
      perDebtor.update(job.debtor, heldFor(job.debtor) + 1)
      queuedBytes += job.bytes
      queuedCount += 1
      Right(())

  /** Queue `job`, a re-dispatched second attempt (B-858 S3), ahead of every waiting job: first in its debtor's queue,
    * and its debtor first in the round robin, so that it starts at the next free slot. The debtor then goes to the back
    * as after any turn: it gains one turn per re-dispatch, at most one per job of its own that was running when a head
    * landed. The same bounds as [[offer]].
    */
  def offerFirst(job: Job): Either[Refusal, Unit] =
    offer(job).map { _ =>
      val jobs = waiting(job.debtor)
      jobs.removeLast()
      jobs.prepend(job)
      val others = waiting.toVector.filterNot(_._1 == job.debtor)
      waiting.clear()
      waiting.update(job.debtor, jobs)
      others.foreach((d, q) => waiting.update(d, q))
    }

  /** The next job to verify, if fewer than `config.parallelism` are under verification: the oldest of the debtor that
    * has waited longest, which then goes to the back. The job leaves the queue; the caller either [[start]]s it or
    * [[discard]]s it.
    */
  def next(): Option[Job] =
    if running.size >= config.parallelism || waiting.isEmpty then None
    else
      val (debtor, jobs) = waiting.head
      val job = jobs.dequeue()
      waiting.remove(debtor)
      if jobs.nonEmpty then waiting.update(debtor, jobs)
      queuedHashes -= job.payloadHash
      queuedBytes -= job.bytes
      queuedCount -= 1
      Some(job)

  /** `job`, just taken by [[next]], is under verification until [[finish]], under `ticket` (a number the caller gives
    * each start, so that a late completion of a job [[overdue]] made it finish is told from a later job of the same
    * hash), from `startedAt` on the pool's clock.
    */
  def start(job: Job, ticket: Long, startedAt: Long): Unit =
    running.update(job.payloadHash, Running(job, ticket, startedAt))

  /** `job`, just taken by [[next]], will not be verified. */
  def discard(job: Job): Unit = release(job)

  /** `job`'s verification under `ticket` came back, or is given up: its slot is released. False, and nothing released,
    * when `job` is not under verification under that ticket (it was finished already: a completion that came back after
    * the watchdog gave it up, B-892).
    */
  def finish(job: Job, ticket: Long): Boolean =
    running.get(job.payloadHash) match
      case Some(r) if r.ticket == ticket =>
        running.remove(job.payloadHash)
        release(r.job)
        true
      case _ => false

  /** The jobs under verification that started at or before `startedBy` on the pool's clock, with their tickets: those
    * the watchdog gives up (B-892).
    */
  def overdue(startedBy: Long): Seq[(Job, Long)] =
    running.valuesIterator.filter(_.startedAt <= startedBy).map(r => r.job -> r.ticket).toSeq

  /** Forget every waiting job; those under verification stay counted until they come back. Returns how many went. */
  def clearWaiting(): Int =
    val dropped = queuedCount
    waiting.valuesIterator.flatMap(_.iterator).foreach(release)
    waiting.clear()
    queuedHashes.clear()
    queuedBytes = 0L
    queuedCount = 0
    dropped

  /** Forget the waiting jobs that `peer` (a connection, not a debtor) delivered: it has disconnected. Its jobs under
    * verification finish and are decided as usual. Returns how many went.
    */
  def removePeer(peer: PeerId): Int =
    var dropped = 0
    waiting.toVector.foreach { case (debtor, jobs) =>
      val (gone, kept) = jobs.partition(_.peer == peer)
      gone.foreach { job =>
        queuedHashes -= job.payloadHash
        queuedBytes -= job.bytes
        queuedCount -= 1
        release(job)
      }
      dropped += gone.size
      if kept.isEmpty then waiting.remove(debtor)
      else waiting.update(debtor, kept)
    }
    dropped

  private def release(job: Job): Unit =
    senders -= (job.debtor -> job.sender)
    perDebtor.get(job.debtor) match
      case Some(n) if n > 1 => perDebtor.update(job.debtor, n - 1)
      case _                => perDebtor.remove(job.debtor)

/** A read of the chain's state that failed for a reason of this node's, not of the transaction being judged (B-858
  * review W2), the same on both state schemes: a [[StateFault]] on the unified layout (a state not held, a stale view,
  * a busy head), and a missing node on the hash scheme as the node ships it (`MissingNodeException`, which a missing
  * root, a missing code entry and a corrupt node also are). Searched for along the cause chain, so a fault a reader
  * wraps is still found. One classifier for the evaluation job ([[FrameClaimEvaluator]]) and the head's revalidation
  * ([[FrameRevalidation]]): a node fault is never charged, never evicts and is never remembered.
  */
object FrameNodeFault:
  def unapply(t: Throwable): Option[Throwable] = find(t, 0)

  @scala.annotation.tailrec
  private def find(t: Throwable, depth: Int): Option[Throwable] = t match
    case fault: StateFault                                                            => Some(fault)
    case missing: com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException => Some(missing)
    case _ if depth < 8 && t.getCause != null && (t.getCause ne t)                    => find(t.getCause, depth + 1)
    case _                                                                            => None

  /** Whether `fault` (one [[unapply]] found) says the head's state as a whole cannot be read, rather than one
    * transaction's part of it (B-858 review K1): a [[StateFault]] (the unified layout's view of the head is not held,
    * stale or busy, which no transaction's reads cause), or the head's own root missing (`MissingRootNodeException` for
    * `stateRoot`; the store throws that type for any node it does not hold, so only the hash says it is the root, as
    * [[com.chipprbots.ethereum.consensus.engine.EngineStateHoles]] reads it). Any other missing node is a hole in one
    * account's storage, code or path: one transaction's, as go-ethereum's per-transaction simulation error is.
    */
  def ofView(fault: Throwable, stateRoot: ByteString): Boolean = fault match
    case _: StateFault                                                                 => true
    case root: com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingRootNodeException => root.hash == stateRoot
    case _                                                                             => false
