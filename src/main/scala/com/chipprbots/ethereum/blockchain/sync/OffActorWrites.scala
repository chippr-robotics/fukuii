package com.chipprbots.ethereum.blockchain.sync

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

/** The writes a sync's actors run off their own threads, counted so that the controller can wait for the last of them
  * (spec 023 S5b-1, B-827).
  *
  * Stopping an actor does not stop a Future it started: the healed-node flush, the frontier walk, the account trie's
  * finalisation, the storage slots' batches, the Path publish and the audit's repairs by position each keep writing
  * after the actor that started them is gone. `SyncController.Pause` answers only once none of them runs, so that a
  * fenced node's datadir is quiet. A write is counted from the moment it is started, on the starting actor's thread,
  * before its Future is queued: one queued and not yet begun is counted too. Once every actor that can start one has
  * terminated, [[drained]] is a correct wait for the rest, with no sleep.
  *
  * Counting changes nothing of what a write does or when it runs. Thread-safe.
  */
final class OffActorWrites(
    // B-860: the node's work a fence cannot pause, which [[runUnpausable]] marks
    unpausable: com.chipprbots.ethereum.utils.UnpausableWork = new com.chipprbots.ethereum.utils.UnpausableWork
):
  private var running: Int = 0
  private var waiters: List[Promise[Unit]] = Nil

  /** `body` on `ec`, counted from now until it has returned or thrown. An executor that refuses the body (it is
    * shutting down) runs none of it: the count drops at once, since no write was made, and the Future fails with the
    * executor's refusal.
    */
  def run[A](body: => A)(using ec: ExecutionContext): Future[A] =
    begin()
    val result = Promise[A]()
    try
      ec.execute { () =>
        try result.complete(scala.util.Try(body))
        finally end()
      }
    catch
      case scala.util.control.NonFatal(refused) =>
        end()
        result.failure(refused)
    result.future

  /** As [[run]], and marked as `name` among the node's work a fence cannot pause (B-860), from now until the write has
    * returned or thrown: a fence asked meanwhile is refused `busy` rather than wait for it at the pause.
    */
  def runUnpausable[A](name: String)(body: => A)(using ec: ExecutionContext): Future[A] =
    unpausable.started(name)
    val written = run(body)
    written.onComplete(_ => unpausable.ended(name))(using ExecutionContext.parasitic)
    written

  /** How many counted writes run now. */
  def inFlight: Int = synchronized(running)

  /** Completes once no counted write runs: at once when none does. A write started after this was asked is waited for
    * too, if it starts before the count reaches nought.
    */
  def drained(): Future[Unit] = synchronized {
    if running == 0 then Future.unit
    else
      val waiter = Promise[Unit]()
      waiters = waiter :: waiters
      waiter.future
  }

  private def begin(): Unit = synchronized(running += 1)

  private def end(): Unit =
    val done = synchronized {
      running -= 1
      if running == 0 then
        val all = waiters
        waiters = Nil
        all
      else Nil
    }
    done.foreach(_.trySuccess(()))

object OffActorWrites:

  /** For code with no controller that waits on its writes (unit fixtures): it counts, and nobody asks it. */
  val Unwatched: OffActorWrites = new OffActorWrites
