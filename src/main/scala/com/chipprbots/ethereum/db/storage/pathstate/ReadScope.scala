package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import scala.collection.mutable

/** The stretch of one thread's work in which a caller reads the state of blocks '''behind''' the one the disk holds
  * (spec 018 Track C, C4a part 4).
  *
  * Such a state is made from the changeset records, and what is made lives as long as anything reads through it: a
  * storage, a world built on it. Nothing in a storage says when its reader is done, so the reader says it: it reads
  * inside [[run]], and when `run` returns it holds nothing any more. That is what lets the store count the reads behind
  * the head that are in flight, and refuse one more ([[PathStateStorage.readOnlyInScope]]).
  *
  * '''A scope keeps no more than one world of a block within reach at a time.''' It is counted once for a block however
  * often it takes that block's state, and each taking is a state made anew when the disk has moved: a caller that kept
  * every world it built would hold as many as it took under one count. A replay takes its block's state for each
  * transaction and lets the last one go, which is what the count assumes.
  *
  * The scope is the calling thread's. Everything that reads through what was handed out inside `run` must be done
  * before `run` returns, on that thread: a world or a storage that is kept for later, or handed to another thread,
  * reads through a state the store no longer counts. A caller that reads outside any scope is given the state of the
  * block the disk holds and of no other, which is what every caller was given before there were views behind it.
  */
object ReadScope:

  /** What one scope holds: for each store and block it was handed a state of, how that is given back. */
  final class Scope private[ReadScope] ():
    /** When the scope was opened (`System.nanoTime`): what its reader looked up by a block's number may have been
      * replaced since, when the head left blocks after it.
      */
    private[pathstate] val openedAt: Long = System.nanoTime()

    private val held = mutable.LinkedHashMap.empty[(AnyRef, ByteString), () => Unit]

    /** How many leaves of `pool` this scope holds. */
    private[pathstate] def holds(pool: AnyRef): Int = held.keysIterator.count(_._1 eq pool)

    /** Whether this scope holds a leave of `pool` for `block`: the one it has, or one `acquire` gives it now. `acquire`
      * returns how the leave is given back, or `None` when there is none to have.
      */
    private[pathstate] def leave(pool: AnyRef, block: ByteString)(acquire: => Option[() => Unit]): Boolean =
      held.contains((pool, block)) || acquire.exists { giveBack =>
        held.update((pool, block), giveBack)
        true
      }

    private[ReadScope] def end(): Unit =
      // every one of them, whatever one of them throws
      val failures = held.values.toList.flatMap { giveBack =>
        try
          giveBack()
          None
        catch case e: Throwable => Some(e)
      }
      held.clear()
      failures.headOption.foreach(throw _)

  private val current = new ThreadLocal[Scope]

  /** `body`, as one scope of reads: what it was handed of blocks behind the head is given back when it returns or
    * throws. Inside another scope of the same thread it is part of that one, which ends when the outer `run` does.
    */
  def run[A](body: => A): A =
    if current.get != null then body
    else
      val scope = new Scope
      current.set(scope)
      var failed: Option[Throwable] = None
      try body
      catch
        case e: Throwable =>
          failed = Some(e)
          throw e
      finally
        current.remove()
        // what the body threw is what the caller is told: a failure to give back goes with it
        try scope.end()
        catch
          case e: Throwable =>
            failed match
              case Some(first) => first.addSuppressed(e)
              case None        => throw e

  /** The scope the calling thread reads in, if it is in one, for a thread that runs work for it while it waits
    * ([[carrying]]).
    */
  def carried: Option[Scope] = Option(current.get)

  /** `body`, on a thread that runs it for another thread while that one waits for it, in that thread's scope, as if
    * `body` ran there (`EvmThreads`, B-1054): what it reads behind the head is counted against that scope, and given
    * back when that scope ends. The other thread does nothing while `body` runs, so the scope is used by one thread at
    * a time. This thread's own scope, if it had one, is its scope again when `body` returns.
    */
  def carrying[A](scope: Option[Scope])(body: => A): A =
    scope match
      case None => body
      case Some(carriedScope) =>
        val own = current.get
        current.set(carriedScope)
        try body
        finally if own == null then current.remove() else current.set(own)

  /** The scope the calling thread reads in, if it is in one. */
  private[pathstate] def ambient: Option[Scope] = Option(current.get)

  /** Whether the calling thread is inside a scope: for a test, or an assertion. */
  def isOpen: Boolean = current.get != null
