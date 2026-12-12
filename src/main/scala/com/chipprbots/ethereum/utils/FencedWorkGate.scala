package com.chipprbots.ethereum.utils

import java.util.concurrent.TimeoutException

import cats.effect.IO

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.FiniteDuration

/** A gate around chain writes that span several blocks and the head's move, and that no lock covers whole (B-876): test
  * mode's `test_importRawBlock` and `test_mineBlocks`. Each block's execution takes the chain insert lock on its own,
  * and the head is settled after the last one outside it, so the fence's barrier alone could pass between two blocks,
  * or before the settle, and the import would write after the fence.
  *
  * Work [[guarded]] by the gate is refused while the fence is up, and the fence [[drain]]s the gate before its barrier:
  * an import admitted before the fence ends, its head move included, before the fence passes the barrier; none is
  * admitted after. Not owned by a thread, unlike the chain insert lock, so the work may move between threads.
  *
  * Admission and the count are one step under the gate's monitor, and the fence is raised before [[drain]] looks at the
  * count: work that read the fence down is counted before the drain reads it.
  */
final class FencedWorkGate(fence: FenceState):

  private var inFlight = 0
  private var idle: Promise[Unit] = Promise.successful(())

  /** `work`, admitted unless the fence is up (then `refused`), and counted until it ends however it ends. */
  def guarded[A](refused: => A)(work: IO[A]): IO[A] =
    IO.uncancelable { poll =>
      IO(enter()).flatMap {
        case true  => poll(work).guarantee(IO(leave()))
        case false => IO(refused)
      }
    }

  /** Waits until no admitted work runs, at most `deadline`; a `TimeoutException` past it. */
  def drain(deadline: FiniteDuration): IO[Unit] =
    IO(idleNow).flatMap { done =>
      // `IO.fromFuture` cannot be cancelled, so a timeout over it would wait for the future: a callback can
      IO.async[Unit] { cb =>
        IO {
          done.onComplete(r => cb(r.toEither))(using ExecutionContext.parasitic)
          Some(IO.unit)
        }
      }.timeoutTo(
        deadline,
        IO.raiseError(new TimeoutException(s"a test-mode block import still runs $deadline after the drain began"))
      )
    }

  /** Work admitted and not ended. */
  def running: Int = synchronized(inFlight)

  private def enter(): Boolean = synchronized {
    if fence.isFenced then false
    else
      if inFlight == 0 then idle = Promise[Unit]()
      inFlight += 1
      true
  }

  private def leave(): Unit = synchronized {
    inFlight -= 1
    if inFlight == 0 then idle.success(()): Unit
  }

  private def idleNow: Future[Unit] = synchronized(idle.future)

object FencedWorkGate:

  /** A gate of a node that is never fenced: admits everything, and its drain never waits. */
  def never: FencedWorkGate = new FencedWorkGate(FenceState.Never)
