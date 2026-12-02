package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.duration.*

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockchainReader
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

  /** The pending block, when one is built on the head now. Builds nothing and waits for nothing: for the reader that
    * must not block, the filter manager's actor, which asks for its receipts.
    */
  def peek(): Option[PendingBlock]

  /** The pending block and its state, built on the head when there is none: for the readers of [[ResolveHeader]] and
    * [[ResolveBlock]], which are synchronous. It blocks the calling thread for a build, as geth's `miner.Pending()`
    * does when its snapshot is stale, for a bounded wait. None: there is no pending block (the head is not settled, the
    * build failed or took too long, or this node has no source).
    */
  def pending(): Option[PendingBlockAndState]

  /** The pending block `eth_getWork` serves: the same block [[pending]] answers. `Left(why)` when none could be built
    * (the head is not settled). A fault of the build is raised.
    */
  def template: IO[Either[String, PendingBlockAndState]]

  /** Whether the pending block is proof-of-work to seal, which `eth_getWork` serves. Only the PoW source's is: an
    * Engine-API node's is a proof-of-stake block, and go-ethereum has no work to give after the merge, so `eth_getWork`
    * answers before anything is built (beacon review of B-624).
    */
  def servesWork: Boolean = false

object PendingSource:

  /** How long a synchronous reader waits for a build: the head's wait to settle (a second), the two asks of the pools
    * and the execution of the block.
    */
  val ReaderWait: FiniteDuration = 5.seconds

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
  * left. The `ttl` is core-geth's `--miner.recommit` for the PoW source, and geth 1.14's `pendingTTL` (2 s) for an
  * on-demand source; 0 is no limit.
  *
  * A build is single-flight: callers that find none take part in the one under way, and it runs on a fiber of its own,
  * so that a caller that gives up (a cancelled request, a reader that timed out) strands none of the others.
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
  */
abstract class HeadBoundPendingSource(
    reader: BlockchainReader,
    ttl: FiniteDuration,
    runtime: IORuntime,
    readerWait: FiniteDuration = PendingSource.ReaderWait,
    nanoTime: () => Long = () => System.nanoTime()
) extends PendingSource
    with Logger:
  import HeadBoundPendingSource.*

  /** A block built on the head: `Left(why)` when there is none to build on (the head is not settled). A fault is
    * raised. The one part a protocol supplies.
    */
  protected def build: IO[Either[String, Built]]

  // what a build ended in, for the callers that joined it
  private type Outcome = Either[Throwable, Either[String, PendingBlockAndState]]

  private val held = new AtomicReference[Option[Held]](None)
  private val inflight = new AtomicReference[Option[Deferred[IO, Outcome]]](None)

  def peek(): Option[PendingBlock] =
    onTheHeadNow().map(_.built.block.pendingBlock)

  def pending(): Option[PendingBlockAndState] =
    fresh().orElse(buildAndWait())

  def template: IO[Either[String, PendingBlockAndState]] =
    IO.defer(fresh().fold(joinOrBuild)(block => IO.pure(Right(block))))

  /** The block served now: built on the head, and not older than the `ttl`. */
  private def fresh(): Option[PendingBlockAndState] =
    onTheHeadNow().filter(withinTtl).map(_.built.block)

  /** The block kept, while it stands on the head. One the head has left is let go at once: on the unified layout it
    * holds its state view and layer reachable until the next read would replace it (beacon review of B-624).
    */
  private def onTheHeadNow(): Option[Held] =
    val kept = held.get
    kept.filter(onTheHead).orElse {
      if kept.nonEmpty then held.compareAndSet(kept, None)
      None
    }

  // the generation first, then the head: the order a build reads them in (`SettledHeadBuild`)
  private def onTheHead(h: Held): Boolean =
    reader.headGeneration == h.built.generation && reader.getBestBlockHeader.exists(_.hash == h.built.parent)

  private def withinTtl(h: Held): Boolean =
    ttl.toNanos <= 0 || nanoTime() - h.at < ttl.toNanos

  private def joinOrBuild: IO[Either[String, PendingBlockAndState]] =
    IO.defer {
      val mine = Deferred.unsafe[IO, Outcome]
      inflight.getAndUpdate(_.orElse(Some(mine))) match
        case Some(running) => running.get.rethrow
        case None          =>
          // a build that ended between the caller's look and its claim is not made again; the block is kept before the
          // build is let go, so that a caller that comes after it finds the block
          val building = IO
            .defer(fresh().fold(buildAndKeep)(block => IO.pure(Right(Right(block)))))
            .flatMap(outcome => IO(inflight.set(None)) *> mine.complete(outcome))
          building.start *> mine.get.rethrow
    }

  /** A build, and the block it made kept. */
  private def buildAndKeep: IO[Outcome] =
    build.attempt.flatMap { attempt =>
      IO(attempt.foreach(_.foreach(built => held.set(Some(Held(built, nanoTime())))))).as(attempt.map(_.map(_.block)))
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

  /** A block built on `parent`, the head of the generation `generation` (`BlockchainReader.headGeneration`, read as the
    * build began, and kept only if it was still the one when the build ended).
    */
  final case class Built(parent: BlockHash, generation: Long, block: PendingBlockAndState)

  /** A [[Built]] block and when it was built, by the source's clock. */
  final private case class Held(built: Built, at: Long)
