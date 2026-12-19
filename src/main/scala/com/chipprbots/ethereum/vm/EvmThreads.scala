package com.chipprbots.ethereum.vm

import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

import scala.compiletime.uninitialized
import scala.concurrent.ExecutionContext

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope

/** The threads the EVM runs on: each is created with a stack that holds the deepest execution the EVM allows (B-1054).
  *
  * The EVM runs a nested CALL, CALLCODE, DELEGATECALL, STATICCALL, CREATE or CREATE2 as a nested JVM call (`VM.exec` →
  * `CallOp.execute` → `VM.call` → `VM.exec`, and `CreateOp.execute` → `VM.create` → `VM.exec`), so one transaction can
  * hold 1,025 frames of the EVM on one JVM stack: depths 0 to [[EvmConfig.MaxCallDepth]]. The launcher gives the JVM's
  * other threads `-Xss1M`, which does not hold them: ETC mainnet block 1,431,916 overflowed it on a Cats Effect compute
  * thread, Cats Effect took the `StackOverflowError` as fatal and shut its runtimes down, and the node stayed up with
  * nothing importing. The size of those threads is the launcher's and the JVM's to choose, and Cats Effect's compute
  * threads take no size at all, so the EVM does not run on them.
  *
  * [[VM.run]], the top-level frame of every execution (a transaction, a system call, a frame of a frame transaction, an
  * `eth_call`, an estimate, a trace, a block a builder seals), runs its body through [[run]]: on the calling thread
  * when that is one of these threads, otherwise on one of them, the caller waiting for it. Block import shifts onto
  * [[executionContext]] for the whole of a branch (`ConsensusImpl`), so it pays for no hop per transaction, and the
  * executors fukuii makes for work that executes blocks or transactions make their threads with [[newThread]].
  *
  * What the hop carries: the caller's [[ReadScope]], and, for [[ImportProfile]], the thread the work is done for
  * ([[onBehalfOf]]). The caller waits until the body has returned, so nothing is read by two threads at once, and the
  * latch orders what each wrote before the other reads it. The body's throwable is rethrown on the caller as it was
  * thrown, the same instance, so every handler that matches on its type sees what it saw before. An interrupt of the
  * waiting caller does not cut the execution short, as it did not when the execution ran on the caller: the caller
  * waits for it and keeps the flag.
  *
  * The execution itself is unchanged: the same code runs with the same inputs, only on a deeper stack. Gas, depth and
  * results do not depend on the thread.
  */
object EvmThreads:

  /** The stack of an EVM thread, in bytes, unless `-Dfukuii.evm.thread-stack-size` (bytes) says otherwise.
    *
    * Measured (`EvmStackSizeSpec`, in a child JVM run with `-Xint`): the interpreter's frames are the largest a JVM
    * makes, and a compiled frame that is deoptimised in the middle of a deep execution becomes one. 1,025 frames of the
    * EVM need a few MiB there, the most of the six frame kinds, with a precompile at the leaf. 64 MiB is many times
    * that, and costs address space, not memory: a thread's stack is reserved when it starts and committed as it is
    * used, so a thread that never runs a deep execution uses as little as any other.
    */
  val DefaultStackSize: Long = 64L * 1024 * 1024

  /** The stack size the threads are made with: [[DefaultStackSize]], or the system property when it is set. */
  val StackSize: Long =
    Option(System.getProperty("fukuii.evm.thread-stack-size")).map(_.trim.toLong) match
      case Some(size) =>
        val least = DefaultStackSize / 4
        require(size >= least, s"fukuii.evm.thread-stack-size is $size bytes; it must be at least $least")
        size
      case None => DefaultStackSize

  /** A thread made with [[StackSize]]: the EVM runs on it without a hop. */
  final class EvmThread private[EvmThreads] (runnable: Runnable, name: String)
      extends Thread(null, runnable, name, StackSize)

  /** A daemon [[EvmThread]] named `name`, for an executor that executes blocks or transactions. */
  def newThread(runnable: Runnable, name: String): Thread =
    val thread = new EvmThread(runnable, name)
    thread.setDaemon(true)
    thread

  /** Whether the calling thread is an EVM thread. */
  def onEvmThread: Boolean = Thread.currentThread().isInstanceOf[EvmThread]

  private val counter = new AtomicLong(0L)

  // Elastic, as Cats Effect's blocking pool: a caller never waits for a thread, so no caller waits on another one that
  // waits on it. Idle threads go after a minute. Daemon threads: the pool is never shut down, and holds no JVM open.
  private val pool: ThreadPoolExecutor =
    new ThreadPoolExecutor(
      0,
      Int.MaxValue,
      60L,
      TimeUnit.SECONDS,
      new SynchronousQueue[Runnable](),
      (runnable: Runnable) => newThread(runnable, s"fukuii-evm-${counter.incrementAndGet()}")
    )

  /** The EVM threads, for an `IO` that executes blocks: `IO.delay(...).evalOn(EvmThreads.executionContext)`. A fiber
    * that runs here and dies of a fatal error is Cats Effect's to report; its thread then dies too, and
    * `FatalErrors` halts the node.
    */
  val executionContext: ExecutionContext = ExecutionContext.fromExecutor(pool)

  // On an EVM thread, while it runs a body for a caller: that caller.
  private val caller = new ThreadLocal[Thread]

  /** The thread an EVM thread is running a body for, or null: [[ImportProfile]] counts its work as the caller's. */
  private[vm] def onBehalfOf: Thread = caller.get

  /** `body` on an EVM thread: on this one when it is one, otherwise on the pool, this thread waiting for it. */
  def run[A](body: => A): A =
    if onEvmThread then body
    else
      val hop = new Hop(() => body, ReadScope.carried, Thread.currentThread())
      pool.execute(hop)
      hop.await()

  final private class Hop[A](body: () => A, scope: Option[ReadScope.Scope], from: Thread) extends Runnable:
    private val done = new CountDownLatch(1)
    private var result: A = uninitialized
    private var failure: Throwable = null

    def run(): Unit =
      caller.set(from)
      try result = ReadScope.carrying(scope)(body())
      catch case t: Throwable => failure = t
      finally
        caller.remove()
        done.countDown()

    def await(): A =
      var interrupted = false
      var waiting = true
      while waiting do
        try
          done.await()
          waiting = false
        catch case _: InterruptedException => interrupted = true
      if interrupted then Thread.currentThread().interrupt()
      if failure != null then throw failure
      result
