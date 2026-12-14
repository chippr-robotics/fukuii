package com.chipprbots.ethereum.stratum

import java.util.concurrent.ExecutorService

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration

/** The record of the stratum server that runs, with the threads it was built with, and whether the node has closed it
  * for shutdown (spec 023 S5b-2, B-828): the fence stops the server and the unfence starts a new one in the same
  * process, so the record is what both read.
  *
  *   - A stop takes the record before it stops the server: a stop that does not end within its wait, or throws, still
  *     leaves no server recorded and its threads shut down, and the failure is its caller's. A half-stopped server left
  *     recorded would read as running, and the unfence would never start a new one.
  *   - Once [[close]]d, by the shutdown, nothing is recorded again: a server built after is refused and its threads
  *     shut down, so a restore racing the shutdown never binds on a node going down.
  *
  * @param stopServer
  *   unbinds the server's listeners and ends its sessions
  */
final class StratumServerSlot[S](stopServer: S => Future[Any]):

  // guarded by this
  private var current: Option[(S, Seq[ExecutorService])] = None
  private var closed = false

  /** Whether a server is recorded: started, and not stopped since. */
  def running: Boolean = synchronized(current.isDefined)

  /** Whether `server` is the one recorded: started, and not stopped since. */
  def isCurrent(server: S): Boolean = synchronized(current.exists(_._1 == server))

  /** Runs `action` under the slot's lock where `server` is the one recorded, and says whether it ran. A [[stop]] takes
    * the record under the same lock before it runs its `before`, so it comes wholly after the action (and its `before`
    * then undoes it), or the action does not run: a server a stop has taken can never mark itself serving (B-897).
    */
  def whileCurrent(server: S)(action: => Unit): Boolean = synchronized {
    val recorded = current.exists(_._1 == server)
    if recorded then action
    recorded
  }

  /** Whether the shutdown has closed the slot. */
  def isClosed: Boolean = synchronized(closed)

  /** Fails, with [[StratumServerSlot.Closed]], once the shutdown has closed the slot. */
  def ensureOpen(): Unit = if isClosed then throw StratumServerSlot.Closed()

  /** Records a server just built, with its threads. Refused where the slot is closed or a server is recorded already:
    * the threads are then shut down, and the refusal thrown.
    */
  def record(server: S, pools: Seq[ExecutorService]): Unit =
    val refused = synchronized {
      if closed then Some(StratumServerSlot.Closed())
      else if current.isDefined then Some(new IllegalStateException("a stratum server is recorded already"))
      else
        current = Some(server -> pools)
        None
    }
    refused.foreach { e =>
      pools.foreach(_.shutdownNow(): Unit)
      throw e
    }

  /** Stops the recorded server, waiting at most `wait` for it, and shuts its threads down; nothing where none is
    * recorded. The record is cleared first, whatever the stop does; a stop that does not end in time throws (a
    * `TimeoutException`) after the threads are shut down and `after` has run.
    *
    * @param before
    *   run before the server is stopped (the sessions told the server stops)
    * @param after
    *   run once the stop has ended or failed (the gauges reset)
    * @return
    *   whether a server was recorded
    */
  def stop(wait: FiniteDuration)(before: () => Unit, after: () => Unit): Boolean =
    val taken = synchronized {
      val running = current
      current = None
      running
    }
    taken.foreach { (server, pools) =>
      try
        before()
        Await.ready(stopServer(server), wait): Unit
      finally
        pools.foreach(_.shutdownNow(): Unit)
        after()
    }
    taken.isDefined

  /** The shutdown's step: closes the slot, so nothing is recorded again, then stops the server as [[stop]] does. */
  def close(wait: FiniteDuration)(before: () => Unit, after: () => Unit): Boolean =
    synchronized { closed = true }
    stop(wait)(before, after)

object StratumServerSlot:
  /** The refusal of a start once the shutdown has closed the slot. */
  final class Closed extends IllegalStateException("the node is shutting down: the stratum server is not started")
