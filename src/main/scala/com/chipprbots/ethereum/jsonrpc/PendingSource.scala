package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.annotation.unused
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.utils.Logger

/** The block "pending" names: one block for one head, shared by `eth_getWork` and every reader of the `pending` tag
  * (spec 031 Phase 0, D-4; B-624).
  *
  * core-geth's miner worker builds one block on each head and keeps it as its pending snapshot (`miner/worker.go`,
  * `newWorkLoop` and `commit`), and the block it hands to `Seal` is that block: `eth_getWork` serves it and
  * `eth_getBlockByNumber("pending")` shows it. Here `eth_getWork` built a block on every call, and "pending" was
  * whatever the generator's cache held last, so a pool that mines one and reads the other saw a height and a difficulty
  * that were not those of its work.
  *
  * A source never answers with another block: with no pending block it answers none (geth's `StateAndHeaderByNumber`
  * says "pending state is not available", `BlockByNumber` answers null). "Pending" is never the head.
  *
  * The PoW source is [[PoWPendingSource]]. An Engine-API node plugs its own in where the services are wired
  * (`NodeBuilder.PendingSourceBuilder`), on [[HeadBoundPendingSource]] if it wants the same mechanics.
  */
trait PendingSource:

  /** The pending block, when one is built on the head now (the PoW source: the last one built, until the next is).
    * Builds nothing and waits for nothing: for the reader that must not block, the filter manager's actor, which asks
    * for its receipts.
    */
  def peek(): Option[PendingBlock]

  /** The pending block and its state, built on the head when there is none: for the readers of [[ResolveHeader]] and
    * [[ResolveBlock]], which are synchronous. It blocks the calling thread for a build, as geth's `miner.Pending()`
    * does when its snapshot is stale, for a bounded wait. None: there is no pending block (the head is not settled, the
    * build failed or took too long, or this node has no source). The PoW source answers none only until its first
    * build: from then on it serves the last block it built while the next is made (core-geth's pending snapshot).
    */
  def pending(): Option[PendingBlockAndState]

  /** The pending block `eth_getWork` serves: the same block [[pending]] answers. `Left(why)` when none could be built
    * (the head is not settled). A fault of the build is raised.
    */
  def template: IO[Either[String, PendingBlockAndState]]

  /** The block `eth_getWork` hands out: the pending block, but only one built on the head now and for what the node
    * mines for now (its etherbase), never a last block kept for the `pending` readers. A miner given work on a head
    * that has been left, or for a coinbase that has changed, would mine a block that is not wanted (forge review of
    * B-652).
    */
  def work: IO[Either[String, PendingBlockAndState]] = template

  /** Whether the pending block is proof-of-work to seal, which `eth_getWork` serves. Only the PoW source's is: an
    * Engine-API node's is a proof-of-stake block, and go-ethereum has no work to give after the merge, so `eth_getWork`
    * answers before anything is built (beacon review of B-624).
    */
  def servesWork: Boolean = false

  /** An external miner has just been given work by `eth_getWork` and is to be taken as active for `activeFor` (the
    * service's `miner-active-timeout`): the PoW source builds its template again for new pool transactions at
    * core-geth's recommit interval while a miner works on it (B-627), and only refreshes it for the readers of
    * `pending` at a shorter, bounded rate when none does (B-650). A source with no such difference ignores it.
    */
  def minerActive(@unused activeFor: FiniteDuration): Unit = ()

  /** The built-in miner was started by `miner_start` (B-688): core-geth's `worker.start` sends `startCh`, and its
    * `newWorkLoop` takes the clock for the timestamp as it does for a new head and commits a new block at once. The PoW
    * source does the same, and tells the work notifiers of it. A source that serves no work ignores it.
    */
  def minerStarted(): Unit = ()

  /** The node's etherbase was set by `miner_setEtherbase`, and the source is to see whether that begins work to be
    * served (B-688): a node with `mining.notify-urls` gives work to the miners that listen to them as soon as it has an
    * etherbase to give it for. The PoW source then makes a new block at once, with the clock's timestamp, as core-geth
    * does when its worker starts. A source that serves no work ignores it.
    */
  def etherbaseChanged(): Unit = ()

  /** A reader found the state of the pending block whose world is `world` gone stale (the view it was built on has been
    * moved away from, B-659) and answered "pending state is not available": the source lets that block go, so that the
    * next reader is given a block built on a fresh view, or none, and not the same stale one again. A source that keeps
    * no block ignores it.
    */
  def discard(@unused world: InMemoryWorldStateProxy): Unit = ()

object PendingSource:

  /** How long a synchronous reader waits for a build: the head's wait to settle (a second), the two asks of the pools
    * and the execution of the block.
    */
  val ReaderWait: FiniteDuration = 5.seconds

  /** How long a reader of a source that keeps its last block waits for the block being built on the new head, before it
    * is served the last one (B-652): core-geth serves its previous snapshot at once while the worker builds, and a
    * short wait only gives a reader that comes as the head moves the chance of the new block.
    */
  val SnapshotWait: FiniteDuration = 1.second

  /** A node with no pending block to give: the answer of every reader is then geth's (null; "pending state is not
    * available"). The default of the services in tests; the node wires its own ([[PoWPendingSource]]).
    */
  object Unavailable extends PendingSource:
    def peek(): Option[PendingBlock] = None
    def pending(): Option[PendingBlockAndState] = None
    def template: IO[Either[String, PendingBlockAndState]] = IO.pure(Left("this node has no pending block source"))

/** A [[PendingSource]] that keeps the block it built for as long as it stands on the head, and builds it again when the
  * head moves, or, with a `ttl`, when it is that old.
  *
  * A block built on a head stands on it while the head is that block and the head's generation is the one the build was
  * kept under: on the unified state layout the generation moves with every step of a head through blocks it may not
  * stay on (spec 018 B-293, `SettledHeadBuild`), and a block built before it is a block built on a head that has been
  * left. The `ttl` is geth 1.14's `pendingTTL` (2 s) for an on-demand source; 0 is no limit. The PoW source has none:
  * core-geth's `--miner.recommit` does not age a block out, it builds it again for the pool's new transactions
  * ([[rebuildKept]], B-627).
  *
  * A build is single-flight: callers that find none take part in the one under way, and it runs on a fiber of its own,
  * so that a caller that gives up (a cancelled request, a reader that timed out) strands none of the others.
  *
  * A build that makes no block (the head is not settled, or it failed) is remembered for `failureBackoff`, for the head
  * and generation it was made on, and answered again as it was to the callers that come in that time: readers that find
  * none do not each begin a build that fails the same way (B-644). A move of the head ends it.
  *
  * Two ways a protocol can have it work, by [[servesLastSnapshot]]:
  *   - on demand (the default, geth >= 1.14's `getPending`): a block the head has left is let go at once, and a reader
  *     that finds none builds it and waits for it;
  *   - as a snapshot (core-geth's worker, B-652): the last block built is kept and served until another is built. The
  *     source is told when the head moves ([[headMoved]]) and builds on it without being asked; a reader that finds the
  *     block stale waits a short while (`snapshotWait`) for the rebuild and is otherwise served the last block. Only
  *     before the first block is built does a reader build one.
  *
  * @param reader
  *   the node's chain, whose head and head generation say where a block stands
  * @param ttl
  *   how long a block built on the head is served; 0 for as long as the head stays
  * @param runtime
  *   what a synchronous reader runs the build on (the node's, from where it is wired)
  * @param readerWait
  *   how long [[pending]] waits for a build
  * @param nanoTime
  *   the clock of the `ttl`
  * @param snapshotWait
  *   how long a reader of a snapshot source waits for the rebuild of a stale block
  * @param failureBackoff
  *   how long a build that made no block is remembered, for the head it was made on; 0 remembers none
  */
abstract class HeadBoundPendingSource(
    reader: BlockchainReader,
    ttl: FiniteDuration,
    runtime: IORuntime,
    readerWait: FiniteDuration = PendingSource.ReaderWait,
    nanoTime: () => Long = () => System.nanoTime(),
    snapshotWait: FiniteDuration = PendingSource.SnapshotWait,
    failureBackoff: FiniteDuration = HeadBoundPendingSource.FailureBackoff
) extends PendingSource
    with Logger:
  import HeadBoundPendingSource.*

  /** A block built on the head: `Left(why)` when there is none to build on (the head is not settled). A fault is
    * raised. The one part a protocol supplies.
    */
  protected def build: IO[Either[String, Built]]

  /** A block built again on the head the block kept stands on (the PoW source's recommit, [[rebuildKept]]): by default
    * a build as any other.
    */
  protected def rebuild: IO[Either[String, Built]] = build

  /** Why no block is to be built now, if there is a reason (the PoW source's: the node is syncing). It is asked before
    * a block is built, for a reader or for a head that moved, and a refusal builds nothing and waits for nothing: the
    * caller is answered `Left(why)` at once (core-geth's `commitWork` returns before it builds while its downloader
    * runs).
    */
  protected def refusal: IO[Option[String]] = IO.pure(None)

  /** Whether the block kept is let go when a build is refused. A snapshot that is kept holds the state view it was
    * built on, and on the unified layout that holds a layer for as long as it is kept: a sync that refuses every build
    * for its whole length would have the node keep the last one, which is stale anyway (B-657).
    */
  protected def refusalDropsLastBlock: Boolean = false

  /** Why no block is served now, where the source knows it without asking (the PoW source's: the node is fenced, spec
    * 023 S5b-2). Unlike [[refusal]], which is asked only before a build, it is read before the block kept is served: a
    * fenced node's head does not move, so a block kept on it would be served for the whole fence. Every read is then
    * answered as a refused build is (`Left(why)`, none for `pending` and `peek`), and the block kept is let go where
    * [[refusalDropsLastBlock]] says so. A cheap, synchronous read: it is made on every call.
    */
  protected def refusedOutright: Option[String] = None

  /** Whether the last block built is kept after the head has left it, and served while the next is built (core-geth's
    * pending snapshot), [[peek]] too. Off: a block the head has left is let go at once (geth >= 1.14).
    */
  protected def servesLastSnapshot: Boolean = false

  /** Whether a block built on the head is still the one to serve: false once what it was built for has changed (the PoW
    * source's etherbase, [[HeadBoundPendingSource.Built.madeFor]], or its beginning to serve work again,
    * [[HeadBoundPendingSource.Built.epoch]]), so that it is built again as it is for a head that has moved.
    */
  protected def isCurrent(@unused built: Built): Boolean = true

  /** A block was built and kept, and stands on the head: a new template, told once. A block whose build ended on a head
    * that has been left is kept (a snapshot source serves it to the readers of `pending` until the next) and is told of
    * to no one: it is no work to give (B-680). A fault of it is logged, and is not the build's.
    */
  protected def onNewTemplate(@unused built: Built): Unit = ()

  // what a build ended in, for the callers that joined it
  private type Outcome = Either[Throwable, Either[String, PendingBlockAndState]]

  private val held = new AtomicReference[Option[Held]](None)
  private val inflight = new AtomicReference[Option[Deferred[IO, Outcome]]](None)

  // the last build that made no block, remembered for `failureBackoff` (B-644)
  private val failure = new AtomicReference[Option[Failure]](None)

  // what a build that made no block ended in, the head and generation it was made on, and when
  final private case class Failure(outcome: Outcome, generation: Long, head: Option[BlockHash], at: Long)

  // the head has moved since the last round of rebuilding began; a round of rebuilding is under way (see headMoved)
  private val moved = new AtomicBoolean(false)
  private val rebuilding = new AtomicBoolean(false)

  def peek(): Option[PendingBlock] =
    refusedOutright match
      case Some(why) =>
        dropRefused(why)
        None
      case None => (if servesLastSnapshot then held.get else onTheHeadNow()).map(_.built.block.pendingBlock)

  def pending(): Option[PendingBlockAndState] =
    refusedOutright match
      case Some(why) =>
        dropRefused(why)
        None
      case None => fresh().orElse(buildAndWait())

  def template: IO[Either[String, PendingBlockAndState]] =
    IO.defer(
      refusedOutright match
        case Some(why) => refused(why)
        case None =>
          fresh() match
            case Some(block)                                     => IO.pure(Right(block))
            case None if servesLastSnapshot && held.get.nonEmpty => rebuiltOrLast
            case None                                            => joinOrBuild
    )

  /** The current block or none: the rebuild is joined (begun when none is under way) for at most `readerWait`, and what
    * it built is handed out only if it is current on the head when it ends; else the next call builds again.
    */
  override def work: IO[Either[String, PendingBlockAndState]] =
    IO.defer(
      refusedOutright match
        case Some(why) => refused(why)
        case None =>
          fresh() match
            case Some(block) => IO.pure(Right(block))
            case None =>
              joinOrBuild
                .timeoutTo(readerWait, IO.pure(Left("no block was built on the head in time")))
                .map {
                  case Right(_) => fresh().toRight("the block built is not on the head, or not for the etherbase, now")
                  case left     => left
                }
    )

  /** The head has moved (told by whatever watches the chain, and once at the start, to a snapshot source): a build
    * begins on it unless one is under way, and another begins after that one if the head moved again meanwhile, as
    * core-geth's `newWorkLoop` builds on each new head. Nothing is waited for.
    */
  final protected def headMoved(): Unit =
    moved.set(true)
    // a build that failed on the head that was left says nothing of this one
    failure.set(None)
    startRebuilding()

  /** The block kept is let go if it is the one whose world is `world`: a reader found its state gone stale (B-659). The
    * next reader builds a block on a fresh view, as for a head that moved, or is answered none.
    */
  override def discard(world: InMemoryWorldStateProxy): Unit =
    val kept = held.get
    if kept.exists(_.built.block.worldState eq world) && held.compareAndSet(kept, None) then
      log.info("The pending block is let go: the state it was built on has moved on, and a reader found it stale")

  /** The last block built, kept for the readers, whether or not it stands on the head now. */
  final protected def lastBuilt: Option[Built] = held.get.map(_.built)

  /** The block kept, when it stands on the head now, and how long ago it was kept (by the source's clock). */
  final protected def keptOnTheHead: Option[(Built, FiniteDuration)] =
    onTheHeadNow().map(h => (h.built, (nanoTime() - h.at).nanos))

  /** The block kept built again on the head, with [[rebuild]], whatever its age: the block kept is served until the new
    * one is made, and then it is the one served. The build is the one under way if there is one, and a refusal or the
    * failure it remembers answers as it does a reader. Nothing is waited for by a reader.
    */
  final protected def rebuildKept(): IO[Either[String, PendingBlockAndState]] = begin(force = true)

  /** The block served now: built on the head, not older than the `ttl`, and still current. */
  private def fresh(): Option[PendingBlockAndState] =
    onTheHeadNow().filter(h => withinTtl(h) && isCurrent(h.built)).map(_.built.block)

  /** The block kept, while it stands on the head. One the head has left is let go at once, unless this source serves
    * its last block: on the unified layout it holds its state view and layer reachable until the next read would
    * replace it (beacon review of B-624).
    */
  private def onTheHeadNow(): Option[Held] =
    val kept = held.get
    kept.filter(onTheHead).orElse {
      if kept.nonEmpty && !servesLastSnapshot then held.compareAndSet(kept, None)
      None
    }

  // the generation first, then the head: the order a build reads them in (`SettledHeadBuild`)
  private def onTheHead(h: Held): Boolean =
    reader.headGeneration == h.built.generation && reader.getBestBlockHeader.exists(_.hash == h.built.parent)

  private def withinTtl(h: Held): Boolean =
    ttl.toNanos <= 0 || nanoTime() - h.at < ttl.toNanos

  private def joinOrBuild: IO[Either[String, PendingBlockAndState]] = begin(force = false)

  /** A build for the caller, unless the source refuses to build now ([[refusal]]): then it is answered at once, and the
    * block kept is let go if the source says so ([[refusalDropsLastBlock]]). `force` builds again where a block is kept
    * that would be served ([[rebuildKept]]).
    */
  private def begin(force: Boolean): IO[Either[String, PendingBlockAndState]] =
    refusal.flatMap {
      case Some(why) => refused(why)
      case None      => single(force)
    }

  private def refused(why: String): IO[Either[String, PendingBlockAndState]] =
    IO {
      dropRefused(why)
      Left(why)
    }

  // the block kept is let go on a refusal, where the source says so
  private def dropRefused(why: String): Unit =
    if refusalDropsLastBlock && held.getAndSet(None).nonEmpty then
      log.debug("The pending block kept is let go, as no block is built now: {}", why)

  private def single(force: Boolean): IO[Either[String, PendingBlockAndState]] =
    IO.defer {
      val mine = Deferred.unsafe[IO, Outcome]
      inflight.getAndUpdate(_.orElse(Some(mine))) match
        case Some(running) => running.get.rethrow
        case None          =>
          // a build that ended between the caller's look and its claim is not made again, unless this one is to build
          // again whatever is kept; the block is kept before the build is let go, so that a caller that comes after it
          // finds the block
          val building = IO
            .defer(
              if force then buildAndKeep(rebuild)
              else fresh().fold(buildAndKeep(build))(block => IO.pure(Right(Right(block))))
            )
            .flatMap(outcome => IO(inflight.set(None)) *> mine.complete(outcome))
          building.start *> mine.get.rethrow
    }

  /** A snapshot source's block is stale: the rebuild is joined (and begun, when none is under way) for at most
    * `snapshotWait`, and the last block built is what is served when it does not come, fails, or is not made (the node
    * is syncing, the head is not settled): core-geth serves its previous snapshot while the worker builds the next. A
    * source that let the block go on a refusal has none to serve, and the answer is the refusal.
    */
  private def rebuiltOrLast: IO[Either[String, PendingBlockAndState]] =
    def last(why: String): Either[String, PendingBlockAndState] =
      held.get.map(h => Right(h.built.block)).getOrElse(Left(why))
    joinOrBuild
      .timeoutTo(snapshotWait, IO(last("there is no pending block")))
      .flatMap {
        case Left(why) =>
          IO(log.debug("The pending block was not rebuilt, the last one is served: {}", why)).as(last(why))
        case built => IO.pure(built)
      }
      .handleErrorWith(fault =>
        IO(log.warn("The pending block could not be rebuilt, the last one is served", fault))
          .as(last("there is no pending block"))
      )

  /** A build, and the block it made kept. One that made no block is remembered, and answered again as it was to the
    * callers that come within `failureBackoff` while the head and its generation are those it was made on (B-644).
    */
  private def buildAndKeep(make: IO[Either[String, Built]]): IO[Outcome] =
    IO.defer {
      remembered() match
        case Some(failed) => IO.pure(failed.outcome)
        case None         =>
          // read as the build begins, as the build reads them
          val generation = reader.headGeneration
          val head = reader.getBestBlockHeader.map(_.hash)
          make.attempt.flatMap { attempt =>
            IO {
              attempt match
                case Right(Right(built)) =>
                  val kept = Held(built, nanoTime())
                  held.set(Some(kept))
                  failure.set(None)
                  // The head is looked at as the block is kept, and not only by the build: on the hash layout the
                  // head's generation never moves, so a build that ended on a head left meanwhile is kept as a good
                  // one (B-680). That block is no new template, and is not told: the one built on the head there is
                  // now is.
                  if onTheHead(kept) then told(built)
                  else log.debug("The block built is kept, and not told: the head has moved on since the build began")
                case other =>
                  if failureBackoff.toNanos > 0 then
                    failure.set(Some(Failure(other.map(_.map(_.block)), generation, head, nanoTime())))
            }.as(attempt.map(_.map(_.block)))
          }
    }

  /** The failure of a build that is still to be answered: made on the head and generation there are, within the
    * backoff.
    */
  private def remembered(): Option[Failure] =
    failure.get.filter { failed =>
      nanoTime() - failed.at < failureBackoff.toNanos &&
      reader.headGeneration == failed.generation &&
      reader.getBestBlockHeader.map(_.hash) == failed.head
    }

  private def told(built: Built): Unit =
    try onNewTemplate(built)
    catch case NonFatal(fault) => log.warn("A new pending block could not be announced", fault)

  // one round of rebuilding at a time on the head's behalf: a `headMoved` while it runs marks that it is to build again
  private def startRebuilding(): Unit =
    if rebuilding.compareAndSet(false, true) then
      rebuildRounds(RebuildRounds)
        .handleErrorWith(fault => IO(rebuilding.set(false)) *> IO(log.warn("The pending block rebuild failed", fault)))
        .unsafeRunAndForget()(using runtime)

  private def rebuildRounds(left: Int): IO[Unit] =
    IO(moved.set(false)) *> joinOrBuild.attempt.flatMap { outcome =>
      IO {
        outcome match
          case Right(Right(_))  => ()
          case Right(Left(why)) => log.debug("No pending block was built on the new head: {}", why)
          case Left(_: SettledHeadBuild.NoBestBlock) =>
            log.debug("There is no head to build a pending block on")
          case Left(fault) => log.warn("The pending block could not be built on the new head", fault)
        // another round: the head moved while this one built, or the block it built is on a head that was left
        left > 1 && (moved.get || (outcome.exists(_.isRight) && onTheHeadNow().isEmpty))
      }.flatMap {
        case true  => rebuildRounds(left - 1)
        case false =>
          // the mark is read after the claim is let go, so that a `headMoved` between the two is not lost
          IO(rebuilding.set(false)) *> IO.defer(
            if moved.get && rebuilding.compareAndSet(false, true) then rebuildRounds(RebuildRounds) else IO.unit
          )
      }
    }

  // blocks the caller (`scala.concurrent.blocking`, so that the compute pool makes up for the thread); what the build
  // does not finish within `readerWait` goes on, and is found by the next reader
  private def buildAndWait(): Option[PendingBlockAndState] =
    try
      scala.concurrent.blocking(
        Await.result(template.attempt.unsafeToFuture()(using runtime), readerWait)
      ) match
        case Right(Right(block)) => Some(block)
        case Right(Left(why)) =>
          log.debug("There is no pending block: {}", why)
          None
        case Left(fault) =>
          log.warn("The pending block could not be built", fault)
          None
    catch
      case _: TimeoutException =>
        log.warn("The pending block was not built within {} ms: it is answered as not available", readerWait.toMillis)
        None

object HeadBoundPendingSource:

  /** How many rounds of building a move of the head sets going at most in a row, with the head moving under them. */
  private val RebuildRounds: Int = 5

  /** How long a build that made no block is remembered (B-644): readers that come in that time are answered as it was,
    * and begin no build of their own. Short, as the failures are of a moment (the head moving, a pool that did not
    * answer in time), and a move of the head ends it.
    */
  val FailureBackoff: FiniteDuration = 1.second

  /** A block built on `parent`, the head of the generation `generation` (`BlockchainReader.headGeneration`, read as the
    * build began, and kept only if it was still the one when the build ended).
    *
    * @param madeFor
    *   what the block was made for that can change under it while the head stays: the etherbase of a PoW block
    *   ([[HeadBoundPendingSource.isCurrent]] reads it); none where nothing can
    * @param poolMark
    *   how many pool announcements the source had seen when the build began (the PoW source's), to tell whether others
    *   came since; 0 where it counts none
    * @param announce
    *   whether the block is told to the work notifiers ([[HeadBoundPendingSource.onNewTemplate]] reads it): a block
    *   made only to show the readers of `pending` the pool's new transactions is not new work
    * @param epoch
    *   how many times the source had begun to serve work when the build began (the PoW source's, B-688): a block built
    *   under an earlier one carries a timestamp that was left behind when it began, and is built again
    *   ([[HeadBoundPendingSource.isCurrent]] reads it); 0 where the source counts none
    */
  final case class Built(
      parent: BlockHash,
      generation: Long,
      block: PendingBlockAndState,
      madeFor: Option[Address] = None,
      poolMark: Long = 0L,
      announce: Boolean = true,
      epoch: Long = 0L
  )

  /** A [[Built]] block and when it was built, by the source's clock. */
  final private case class Held(built: Built, at: Long)
