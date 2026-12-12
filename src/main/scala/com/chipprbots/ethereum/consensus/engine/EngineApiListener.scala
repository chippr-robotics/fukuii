package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.http.scaladsl.Http

import cats.effect.IO
import cats.effect.SyncIO
import cats.effect.std.Mutex

import scala.concurrent.duration.*

import com.chipprbots.ethereum.utils.Logger

/** The Engine API's listener across the fence (spec 023 S5b-3, B-829): the server bound at the start, closed gracefully
  * by the fence and by the shutdown, and a new one bound at the unfence, around the same [[EngineApiController]] (the
  * fork choice manager, the service and its late bindings survive; `s5b-fence-impact.md`, "Engine API close and
  * rebind").
  *
  * `build` makes a server that is not bound yet. The node's reuses the JWT authenticator it was given at the start (the
  * secret is not read again, as go-ethereum's is not), and the TLS context is read and its watch registered again by
  * name at each bind. `EngineApiMetrics` is initialised by the start-up thread before the first bind, never here: no
  * metrics object is initialised on an IO path (pekko-typed-api TL3).
  *
  *   - [[bind]] and [[close]] are serialised, so a fence retried and an unfence never interleave.
  *   - A bind that fails, or does not end in `bindTimeout`, leaves nothing behind: the server it built is torn down,
  *     the failure raised, and a retry builds a new one.
  *   - A close that times out keeps the server, unbound, with its handlers running: a close retried awaits them again,
  *     and a bind meanwhile releases it once they have ended.
  *   - Once [[shutdown]] has begun nothing binds again: a bind fails at once with [[EngineApiListener.Closed]], and one
  *     that bound while the shutdown waited is closed again before it fails.
  *
  * Nothing calls [[close]] or the second [[bind]] before spec 023 S5b-4 (B-824), whose `LifecycleController.fence` and
  * `unfence` do; the start binds once and the shutdown closes, as before.
  *
  * @param build
  *   a new server around the node's one controller, not bound
  * @param bindTimeout
  *   how long a bind may take before it is a failure
  */
final class EngineApiListener(
    build: () => EngineApiHttpServer,
    bindTimeout: FiniteDuration = EngineApiListener.BindTimeout
) extends Logger:

  private val lock: Mutex[IO] = Mutex.in[SyncIO, IO].unsafeRunSync()

  // the server bound, or closing after a close that timed out; written under `lock`
  @volatile private var current: Option[EngineApiHttpServer] = None
  @volatile private var listening = false
  private val shut = new AtomicBoolean(false)

  /** Whether a listener is bound now. */
  def isListening: Boolean = listening

  /** Whether the shutdown has begun: nothing binds again. */
  def isClosed: Boolean = shut.get()

  /** The requests the current server is answering. */
  def inFlight: Int = current.fold(0)(_.inFlight)

  /** Binds a listener: the first at the start, a new server at the unfence. Idempotent where one is bound. A server
    * left closing by a close that timed out is released once its handlers have ended, and a new one bound.
    */
  def bind(): IO[Http.ServerBinding] =
    lock.lock.surround(IO.defer {
      if shut.get() then IO.raiseError(EngineApiListener.Closed())
      else
        current match
          case Some(server) if listening =>
            server.binding match
              case Some(binding) => IO.pure(binding)
              case None          => IO.raiseError(new IllegalStateException("the Engine API listener has no binding"))
          case closing =>
            closing.foreach(releaseWhenIdle)
            current = None
            bindNew()
    })

  /** The unfence's bind: [[bind]], its binding dropped. */
  def rebind(): IO[Unit] = bind().void

  /** The fence's close (step 2): the listener unbound once the requests on its connections are answered, every handler
    * still running awaited, then the server torn down, all within `deadline`. Nothing where no server is bound. A close
    * that does not end in time fails with [[EngineApiHttpServer.CloseTimedOut]] and keeps the server (unbound), for a
    * close retried to await it again.
    */
  def close(deadline: FiniteDuration): IO[Unit] =
    lock.lock.surround(IO.defer {
      current match
        case None => IO.unit
        case Some(server) =>
          IO { listening = false } >>
            server.close(deadline).flatTap(_ => IO { current = None })
    })

  /** The shutdown's close: nothing binds again, then the server, if any, is closed within `deadline` and torn down
    * however that ends. A timeout is raised after the teardown, for the shutdown to report.
    */
  def shutdown(deadline: FiniteDuration): IO[Unit] =
    IO(shut.set(true)) >>
      lock.lock.surround(IO.defer {
        current match
          case None => IO.unit
          case Some(server) =>
            IO { listening = false } >>
              server.closeForShutdown(deadline).guarantee(IO { current = None })
      })

  private def bindNew(): IO[Http.ServerBinding] =
    IO(build()).flatMap { server =>
      EngineApiHttpServer
        .awaitFuture(server.start())
        .timeoutTo(
          bindTimeout,
          IO.raiseError(new java.util.concurrent.TimeoutException(s"the Engine API did not bind in $bindTimeout"))
        )
        .onError { case e =>
          IO(log.warn(s"[ENGINE-API] The Engine API listener did not bind: ${e.getMessage}")) >> discard(server)
        }
        .flatMap { binding =>
          // the shutdown began while it bound: it waits for this lock, and finds nothing to close
          if shut.get() then discard(server) >> IO.raiseError(EngineApiListener.Closed())
          else
            IO {
              current = Some(server)
              listening = true
              log.info(s"Engine API listener bound to ${binding.localAddress}")
              binding
            }
        }
    }

  // a server that is not kept: unbound if it bound, and its pools torn down; a failure of that is logged, not raised
  // over the failure that discards it
  private def discard(server: EngineApiHttpServer): IO[Unit] =
    server
      .closeForShutdown(EngineApiListener.DiscardWait)
      .handleErrorWith(e => IO(log.warn(s"Engine API server discarded after a failed bind: ${e.getMessage}")))

  // a server left closing by a close that timed out: torn down once its handlers have ended, in the background
  private def releaseWhenIdle(server: EngineApiHttpServer): Unit =
    log.warn(
      s"[FENCE] A new Engine API listener binds while the last one still answers ${server.inFlight} request(s): " +
        "it is torn down once they end"
    )
    server
      .closeForShutdown(EngineApiListener.ReleaseWait)
      .handleErrorWith(e => IO(log.error(s"Engine API server left closing was not released: ${e.getMessage}", e)))
      .unsafeRunAndForget()(using cats.effect.unsafe.IORuntime.global)

object EngineApiListener:

  /** The start's bind bound, as `StdNode.startEngineApiServer` waits for it. */
  val BindTimeout: FiniteDuration = 10.seconds

  /** How long a server that failed to bind is given to be torn down. */
  val DiscardWait: FiniteDuration = 5.seconds

  /** How long a server left closing is given to end its handlers before it is torn down anyway. */
  val ReleaseWait: FiniteDuration = 5.minutes

  /** A bind refused once the shutdown has begun. */
  final class Closed extends IllegalStateException("the node is shutting down: the Engine API is not bound again")
