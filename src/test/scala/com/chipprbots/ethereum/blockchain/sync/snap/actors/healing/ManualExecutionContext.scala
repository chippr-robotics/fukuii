package com.chipprbots.ethereum.blockchain.sync.snap.actors.healing

import scala.collection.mutable
import scala.concurrent.ExecutionContext

/** An execution context that runs nothing until the test says so ([[runAll]]): a write's Future, and its completion
  * callback, wait in its queue, so a test decides exactly when an asynchronous write happens.
  */
final private[snap] class ManualExecutionContext extends ExecutionContext:
  private val queue = mutable.Queue.empty[Runnable]
  def execute(runnable: Runnable): Unit = queue.synchronized(queue.enqueue(runnable))
  def reportFailure(cause: Throwable): Unit = throw cause
  def pending: Int = queue.synchronized(queue.size)
  def runAll(): Unit =
    var next = queue.synchronized(Option.when(queue.nonEmpty)(queue.dequeue()))
    while next.isDefined do
      next.foreach(_.run())
      next = queue.synchronized(Option.when(queue.nonEmpty)(queue.dequeue()))

  /** Run only the runnable queued first. A test whose actor queues more work as it reacts runs one at a time and lets
    * the actor settle in between ([[runAll]] would race it).
    */
  def runNext(): Unit =
    queue.synchronized(Option.when(queue.nonEmpty)(queue.dequeue())).foreach(_.run())

  /** Run only the runnable queued last (a test that must run a write queued behind a walk before that walk). */
  def runNewest(): Unit =
    queue.synchronized(Option.when(queue.nonEmpty)(queue.removeLast())).foreach(_.run())
