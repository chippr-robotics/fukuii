package com.chipprbots.ethereum.jsonrpc

import cats.effect.IO
import cats.effect.SyncIO
import cats.effect.std.Semaphore

import scala.annotation.tailrec

import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.db.storage.pathstate.UnavailableCause
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.EvmThreads

/** A read of a block's state from behind an RPC (spec 018 Track C, C2b).
  *
  * On the unified layout the state on disk moves under a reader. A view that the disk has moved away from does not
  * answer with another block's node: it says so. The read is then run again, all of it, on a fresh view of the same
  * block, so that nothing built on the stale view (a world, an account already read) outlives it. A state that is not
  * held, one that is not handed out right now, and a read that is still stale after [[Attempts]] views are each
  * answered with an error that says which ([[unavailable]]).
  *
  * The state of a block '''behind the head''' is made from the changeset records, and is handed out only to a caller
  * that reads inside a scope ([[scoped]]), which is how the node counts and bounds such reads in flight. A read made
  * through [[at]], [[scratchAt]] or [[retrying]] is in one. A method that executes on a state (`eth_call`, a trace)
  * wraps the synchronous stretch in which it takes the state and reads through it: [[reading]]. A method that does
  * neither reads the head's state and no other, as every method did.
  *
  * With the in-development guard off neither can be thrown, and a read is `read(reader.stateAt(header))`. A
  * `MissingNodeException` is not handled here: each method keeps the answer it gives for one today.
  */
object StateRead extends Logger:

  /** How many views of the same block a read is given. */
  val Attempts: Int = 3

  /** `read` on the state of `header`'s block, for a reader that writes nothing. */
  def at[A](reader: BlockchainReader, header: BlockHeader)(read: MptStorage => A): Either[JsonRpcError, A] =
    retrying(() => reader.stateAt(header))(read)

  /** `read` on the state of the block `resolved` names. The pending block's state is in its build's own buffer and
    * nowhere else, so it is read from the pending block's world (B-210, as B-230 does for its code): read over the
    * stores by the pending header, the nodes its build wrote are not there. Any other block's through [[at]].
    *
    * The pending block's world is read through the view its build was made on, which the disk moves away from: a view
    * that has gone stale is not asked again (it would be stale again, [[Attempts]] times, and answer "state moved"):
    * the answer is geth's, "pending state is not available", and the source lets the block go ([[guardingPending]],
    * B-659).
    */
  def of[A](reader: BlockchainReader, resolved: ResolvedHeader, pendingSource: PendingSource)(
      read: MptStorage => A
  ): Either[JsonRpcError, A] =
    resolved.pendingState match
      case Some(world) => guardingPending(pendingSource, resolved)(Right(read(world.stateStorage)))
      case None        => at(reader, resolved.header)(read)

  /** `body`, which reads the state of the pending block `resolved` names, or executes on it, with the staleness of that
    * state answered as geth answers a node that has no pending state: [[ResolveBlock.PendingNotAvailable]] (B-659).
    *
    * The pending block's world keeps the view of the state its build was made on. When the disk has moved more than a
    * view reaches back, it says so ([[StaleStateViewException]]) and says it on every read after: the retry of
    * [[request]] and [[attempting]] makes a fresh view of a stored block and reads the same stale world of the pending
    * block again. Here the exception ends the read, and `pendingSource` is told to let go of the block
    * ([[PendingSource.discard]]), so that the next reader builds another or is given none. A block that is not the
    * pending one is `body` as it is, retried by whoever retries it.
    */
  def guardingPending[A](pendingSource: PendingSource, resolved: ResolvedHeader)(
      body: => Either[JsonRpcError, A]
  ): Either[JsonRpcError, A] =
    guardingWorld(pendingSource, resolved.pendingState)(body)

  /** [[guardingPending]] for a method that resolves a whole block ([[ResolveBlock.resolveBlock]]) and executes on its
    * world: the traces and the simulation.
    */
  def guardingPending[A](pendingSource: PendingSource, resolved: ResolvedBlock)(
      body: => Either[JsonRpcError, A]
  ): Either[JsonRpcError, A] =
    guardingWorld(pendingSource, resolved.pendingState)(body)

  /** [[guardingPending]] for the world of the pending block itself, where there is one: for a reader that holds the
    * world and not the block that was resolved.
    */
  def guardingWorld[A](pendingSource: PendingSource, pending: Option[InMemoryWorldStateProxy])(
      body: => Either[JsonRpcError, A]
  ): Either[JsonRpcError, A] =
    pending match
      case None => body
      case Some(world) =>
        try body
        catch
          case stale: StaleStateViewException =>
            log.info(s"The state of the pending block is stale, and is answered as not available: ${stale.getMessage}")
            pendingSource.discard(world)
            Left(ResolveBlock.PendingNotAvailable)

  /** `read` on the state of `header`'s block, for an execution that commits nothing: each attempt gets a scratch state
    * of its own, so what a stale attempt persisted is dropped with it.
    */
  def scratchAt[A](reader: BlockchainReader, header: BlockHeader)(read: MptStorage => A): Either[JsonRpcError, A] =
    retrying(() => reader.scratchStateAt(header))(read)

  /** `read` on `state()`, taken afresh for each attempt. */
  def retrying[A](state: () => MptStorage)(read: MptStorage => A): Either[JsonRpcError, A] =
    attempting(read(state()))

  /** `read`, which takes the state it reads inside itself: in one scope of reads, and run again, all of it, when the
    * state moved under it.
    */
  def attempting[A](read: => A): Either[JsonRpcError, A] =
    attemptingFor(read).left.map((fault, attempts) => unavailable(fault, attempts))

  /** [[attempting]], for a read whose answer is a value and not an `Either` (inside the `map` of an `IO`): what still
    * cannot be read after the retries is thrown, and the controllers answer it as [[unavailable]] says.
    */
  def attemptingOrThrow[A](read: => A): A =
    attemptingFor(read).fold((fault, _) => throw fault, identity)

  /** `read` in a scope, run again on a stale view; the fault it ends on, with the number of attempts made. */
  private def attemptingFor[A](read: => A): Either[(StateFault, Int), A] =
    @tailrec def attempt(left: Int): Either[(StateFault, Int), A] =
      val outcome: Option[Either[(StateFault, Int), A]] =
        try Some(Right(scoped(read)))
        catch
          case _: StaleStateViewException if left > 1 => None
          case fault: StateFault                      => Some(Left((fault, Attempts - left + 1)))
      outcome match
        case Some(answer) => answer
        case None         => attempt(left - 1)
    attempt(Attempts)

  /** `body`, as one scope of reads of the state: what it is handed of a block behind the head is counted while it runs
    * and given back when it returns or throws. Everything that reads through a state taken inside `body` must be done
    * before it returns, on the calling thread: a world kept for a later stage of an `IO` reads through a state the node
    * no longer counts. And a scope keeps no more than one world of a block within reach at a time: what it took before
    * is let go before it takes the same block's state again, as a replay does for each transaction.
    */
  def scoped[A](body: => A): A = ReadScope.run(body)

  /** How many [[reading]] bodies run at once: one per core. A trace or a simulation runs for seconds, and on the EVM
    * threads, whose pool has no bound of its own; a body beyond these waits for a permit, and is not refused.
    */
  val ReadingPermits: Int = math.max(2, Runtime.getRuntime.availableProcessors)

  private lazy val readingPermits: Semaphore[IO] = Semaphore.in[SyncIO, IO](ReadingPermits.toLong).unsafeRunSync()

  /** The permits free, or, when negative, how many bodies wait for one: for a test. */
  private[jsonrpc] def readingPermitsCount: IO[Long] = readingPermits.count

  /** `scoped { body }` on an EVM thread, holding one of [[ReadingPermits]] permits: for the synchronous body of a
    * method that takes a block's state and executes on it. The body runs for as long as an execution or a trace does,
    * which on the compute pool would hold back block import; all of it runs on one thread, which the scope is
    * ([[scoped]]), its executions included: an `eth_estimateGas` changes threads once, not for each gas limit it tries
    * (B-1057, [[EvmThreads.blocking]]).
    */
  def reading[A](body: => A): IO[A] = readingPermits.permit.surround(EvmThreads.blocking(scoped(body)))

  /** `body`, which reads the states of a range of blocks, each in a scope of its own ([[answering]]): on an EVM thread
    * and with one of the [[ReadingPermits]] permits, as [[reading]], and in no scope of its own.
    */
  def ranging[A](body: => A): IO[A] = readingPermits.permit.surround(EvmThreads.blocking(body))

  /** `body`, which finds a block by the name a client gives it and reads that block's state: in one scope, and run
    * again, '''with the finding''', when the state moved under it. So a block found by its number and replaced before
    * its state was read is answered with the block that took its place; and one that was named by its hash is answered
    * as not held, which it then is.
    */
  def answering[A](body: => Either[JsonRpcError, A]): Either[JsonRpcError, A] =
    @tailrec def attempt(left: Int): Either[JsonRpcError, A] =
      val outcome =
        try scoped(body)
        catch
          case _: StaleStateViewException if left > 1 => Left(JsonRpcError.StateMoved)
          case fault: StateFault                      => Left(unavailable(fault, Attempts - left + 1))
      outcome match
        // thrown here, or answered by a read inside `body` that had every view of the block it was given
        case Left(JsonRpcError.StateMoved) if left > 1 => attempt(left - 1)
        case answer                                    => answer
    attempt(Attempts)

  /** [[answering]], for a request that names `block` and reads a few nodes of its state (a balance, a slot, a proof).
    *
    * The head's state is read on the calling fiber's thread, as ever: most of it is in memory. Any other block's is
    * read from the disk, a node at a time, so it is read on the blocking pool and does not hold up the compute pool,
    * which block processing shares. How many read behind the head at once is the store's to bound
    * ([[com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage.readOnlyInScope]]): what is over it is refused at
    * once, so threads do not pile up behind it.
    */
  def answeringAt[A](block: BlockParam)(body: => Either[JsonRpcError, A]): IO[Either[JsonRpcError, A]] =
    block match
      case BlockParam.Latest | BlockParam.Pending => IO(answering(body))
      case _                                      => IO.blocking(answering(body))

  /** The most storage slots one `eth_getProof` or `eth_getStorageValues` may ask for: each is a walk down a trie, and
    * all of them are read under one permit. go-ethereum's `maxGetProofKeys` and `maxGetStorageSlots`
    * (internal/ethapi/api.go).
    */
  val MaxSlots: Int = 1024

  /** A whole request that executes on a block's state and changes nothing but its answer (`eth_call`, a simulation, a
    * trace). It builds a world and holds it across many reads, so no single read can be run again on its own: when the
    * state moves under it the request runs again from the start, and takes a fresh state when it does.
    *
    * Not for a request with an effect: it would have the effect once for each run.
    */
  def request[A](run: IO[Either[JsonRpcError, A]]): IO[Either[JsonRpcError, A]] =
    def attempt(left: Int): IO[Either[JsonRpcError, A]] =
      run.recoverWith {
        case _: StaleStateViewException if left > 1 => attempt(left - 1)
        case fault: StateFault                      => IO(Left(unavailable(fault, Attempts - left + 1)))
      }
    attempt(Attempts)

  /** What a client is told when the state it asked about cannot be read. A state that is not held is not asked for
    * again ([[JsonRpcError.StateNotHeld]]); one that is not handed out right now, one that moved under every view of
    * it, and a head that another thread's adoption is moving are ([[JsonRpcError.StateBusy]],
    * [[JsonRpcError.StateMoved]], [[JsonRpcError.HeadBusy]]). None of them is the execution error a client takes for a
    * revert. The backstop of the controllers answers a [[StateFault]] that escapes a method with these too.
    */
  /** Whether `error` is one of the answers of [[unavailable]]: for a caller that gives a default for any other error of
    * a method, and must not give it for a state that could not be read.
    */
  def isStateError(error: JsonRpcError): Boolean =
    error == JsonRpcError.StateBusy || error == JsonRpcError.StateMoved || error == JsonRpcError.HeadBusy ||
      // also with where an archive's history begins ([[JsonRpcError.stateBeforeHistory]])
      (error.code == JsonRpcError.StateNotHeld.code && error.message.startsWith(JsonRpcError.StateNotHeld.message))

  /** The refusals said at INFO: one a second for each kind, so that the many that ask again do not hide the few that
    * say a state is not held, nor a prune hide an anchor that moved (B-597).
    */
  private val said = new SayOften(everyMillis = 1000L, maxKinds = 64)

  /** Whether this refusal is the one of its kind to be said at INFO now. */
  private[jsonrpc] def saidNow(fault: StateFault, now: Long = System.currentTimeMillis()): Boolean =
    said.now(SayOften.kindOf(fault), now)

  def unavailable(fault: StateFault, attempts: Int = 1): JsonRpcError =
    // the client is told which; why is said here (B-597: at INFO, a few a second at most, so that a run's refusals can
    // be told apart; the rest are said at DEBUG)
    val message = s"A read of the state is answered as unavailable after $attempts attempt(s): ${fault.getMessage}"
    if saidNow(fault) then log.info(message) else log.debug(message)
    fault match
      case _: StaleStateViewException => JsonRpcError.StateMoved
      // another thread's adoption is moving the head (B-462): nothing was written, ask again
      case _: StateBusy                                  => JsonRpcError.HeadBusy
      case refused: StateUnavailable if refused.askAgain => JsonRpcError.StateBusy
      case refused: StateUnavailable =>
        refused.cause match
          case Some(UnavailableCause.BeforeHistory(first)) => JsonRpcError.stateBeforeHistory(first)
          case _                                           => JsonRpcError.StateNotHeld
      case _ => JsonRpcError.StateNotHeld

/** At most one line a period for each kind of line: the kinds are told by a key, and a key that comes when `maxKinds`
  * are known shares the key `other`, so that what keys are made of cannot grow the table without bound.
  */
final private[jsonrpc] class SayOften(everyMillis: Long, maxKinds: Int):
  private val last = new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicLong]

  def now(kind: String, at: Long): Boolean =
    val key = if last.containsKey(kind) || last.size < maxKinds then kind else "other"
    val slot = last.computeIfAbsent(key, _ => new java.util.concurrent.atomic.AtomicLong(Long.MinValue))
    val before = slot.get
    (before == Long.MinValue || at - before >= everyMillis) && slot.compareAndSet(before, at)

private[jsonrpc] object SayOften:
  /** A fault's kind: its class, whether to ask again, and its reason with the numbers and hashes taken out. */
  def kindOf(fault: StateFault): String =
    val again = fault match
      case refused: StateUnavailable => refused.askAgain
      case _                         => false
    val reason = Option(fault.getMessage).getOrElse("").replaceAll("[0-9a-fA-F]{6,}|\\d+", "#")
    s"${fault.getClass.getSimpleName}/$again/$reason"
