package com.chipprbots.ethereum.ledger

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.db.storage.pathstate.UnavailableCause

/** Which blocks this node executes right now, for the one reader that asks it: the watch over a consensus client's
  * refused fork choices ([[com.chipprbots.ethereum.blockchain.sync.EscalationWatch]], B-1341). A node that executes one
  * block for a quarter of an hour refuses every head above it meanwhile, and nothing is wrong with its state.
  *
  * Told by [[BlockExecution]] around each block, its commit with it, and outside every lock it takes. It changes
  * nothing of an execution: it takes no lock, calls nobody, and never throws.
  */
trait BlocksAtWork:

  /** `body`, the execution of the block of `hash`. */
  def during[A](hash: ByteString)(body: => A): A

  /** The executions under way that are the first of their block, each under a number of its own. A block that is
    * executed again is not among them: one that fails again and again is no reason to wait. One whose execution ended
    * because the state changed under it, or was busy, may be executed for the first time again: nothing was found out.
    * More than one may run: regular sync, the Engine API and a recovery execute beside each other.
    */
  def first: Set[Long]

object BlocksAtWork:

  /** On a chain with no consensus client, where nobody asks: nothing is kept. */
  object NotAsked extends BlocksAtWork:
    def during[A](hash: ByteString)(body: => A): A = body
    def first: Set[Long] = Set.empty

  /** How many blocks are remembered as executed before: more than are executed in the time a failing one takes to be
    * tried again.
    */
  val Remembered: Int = 128

  /** Whether an execution was lost to another writer, or to a state that is not held now, and says nothing of the block
    * or of what this node holds. Where such a fault lasts, the importer tells the watch of it, which ends every excuse.
    */
  private def isARace(fault: StateFault): Boolean = fault match
    case _: StateBusy | _: StaleStateViewException => true
    case unavailable: StateUnavailable             => !unavailable.cause.contains(UnavailableCause.RootDamaged)
    case _                                         => false

  final class Kept extends BlocksAtWork:
    private val numbers = new AtomicLong(0L)
    // bounded by the threads that execute blocks
    private val running = new ConcurrentHashMap[java.lang.Long, ByteString]()
    private val begun = new AtomicReference[Vector[ByteString]](Vector.empty)

    // a second caller of a block that is being executed waits for the first: it is no first execution either
    def during[A](hash: ByteString)(body: => A): A =
      if !isFirst(hash) then body
      else
        val number: java.lang.Long = numbers.incrementAndGet()
        running.put(number, hash)
        try body
        catch
          case lost: StateFault if isARace(lost) =>
            forget(hash)
            throw lost
        finally running.remove(number): Unit

    @tailrec
    private def forget(hash: ByteString): Unit =
      val before = begun.get
      if !begun.compareAndSet(before, before.filterNot(_ == hash)) then forget(hash)

    def first: Set[Long] = running.keySet.asScala.iterator.map(_.longValue).toSet

    @tailrec
    private def isFirst(hash: ByteString): Boolean =
      val before = begun.get
      if before.contains(hash) then false
      else if begun.compareAndSet(before, (before :+ hash).takeRight(Remembered)) then true
      else isFirst(hash)
