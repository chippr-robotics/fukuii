package com.chipprbots.ethereum.vm

import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import cats.effect.IO

import scala.compiletime.uninitialized
import scala.concurrent.ExecutionContext

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.utils.Logger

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
  * [[executionContext]] for the whole of a branch (`ConsensusImpl`), so it pays for no hop per transaction. The Engine
  * API's `newPayload` and payload builds, and the JSON-RPC methods that execute (`StateRead.reading`), do so through
  * [[blocking]] (B-1057), and the executors fukuii makes for work that executes blocks or transactions make their
  * threads with [[newThread]].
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
object EvmThreads extends Logger:

  /** The stack size the threads are made with: [[EvmThreadSettings.configuredStackSize]], 16 MiB unless
    * `-Dfukuii.evm.thread-stack-size` says otherwise. Startup refuses a value that cannot be used before anything
    * initialises this object (`FatalErrors.prepareProcess`), so the throw here is only reached by a process that
    * skipped that check.
    */
  val StackSize: Long =
    EvmThreadSettings.configuredStackSize.fold(reason => throw new IllegalArgumentException(reason), identity)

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

  // When the pool was last reported as large (System.nanoTime), or Long.MinValue: never.
  private val lastLargePoolWarn = new AtomicLong(Long.MinValue)

  /** The pool's threads. Unbounded by design, as Cats Effect's blocking pool: a caller never waits for a thread, so no
    * caller waits on another one that waits on it. Each thread runs one caller's work, so its callers bound it: block
    * import, one branch at a time; the JSON-RPC methods that execute (`eth_call`, `eth_estimateGas`,
    * `eth_createAccessList`, the traces, `eth_simulateV1`), behind `StateRead`'s permits, one per core; the Engine
    * API's `newPayload` and payload builds, one for each request; and the block a miner builds. Idle threads go after a
    * minute. Daemon threads: the pool is never shut down, and holds no JVM open. So the pool itself never rejects work,
    * but the system can refuse it a new thread (a PID or a task limit), and then `execute` throws an
    * `OutOfMemoryError`: [[blocking]] fails its call for it. A pool larger than [[EvmThreadSettings.LargePoolThreads]]
    * is reported at WARN, at most once a minute.
    */
  private[vm] val pool: ThreadPoolExecutor =
    new ThreadPoolExecutor(
      0,
      Int.MaxValue,
      60L,
      TimeUnit.SECONDS,
      new SynchronousQueue[Runnable](),
      (runnable: Runnable) =>
        val thread = newThread(runnable, s"fukuii-evm-${counter.incrementAndGet()}")
        warnIfLarge()
        thread
    )

  // In the thread factory, which runs when the pool grows, not for each execution: the size takes the pool's lock.
  private def warnIfLarge(): Unit =
    val live = pool.getPoolSize + 1 // the thread being made is not counted yet
    val now = System.nanoTime()
    val last = lastLargePoolWarn.get()
    val lastWarned = Option.when(last != Long.MinValue)(last)
    if EvmThreadSettings.warnLargePool(live, now, lastWarned) && lastLargePoolWarn.compareAndSet(last, now) then
      log.warn(
        "[EVM] {} EVM threads are live, above {}: that many executions run at once (B-1054)",
        live,
        EvmThreadSettings.LargePoolThreads
      )

  /** The EVM threads, for an `IO` that executes blocks: `IO.delay(...).evalOn(EvmThreads.executionContext)`. A fiber
    * that runs here and dies of a fatal error is Cats Effect's to report; its thread then dies too, and `FatalErrors`
    * halts the node. So does a thread the system refuses, for a fiber of the global runtime (block import), whose
    * compute threads report it. On a runtime with another compute pool that fiber would never end: use [[blocking]].
    */
  val executionContext: ExecutionContext = ExecutionContext.fromExecutor(pool)

  /** `body`, all of it, as one step on one EVM thread: what `IO.blocking` is to Cats Effect's blocking pool, for a
    * `body` that executes blocks or transactions (B-1057). It may block as it may there, and the executions in it
    * ([[run]]) stay on its thread instead of each handing over to another one. So the locks `body` takes, and its read
    * scope, are held by the thread the EVM runs on.
    *
    * As with `IO.blocking`, a `body` that has started is not cut short: a cancelled or timed-out caller waits for it. A
    * caller must hold no lock of the chain: `body` runs on another thread, for which it is someone else's.
    *
    * When the system refuses the pool a new thread, the call fails with [[EvmThreadRefused]], on any runtime, and the
    * node goes on. Nothing of `body` has run then: no lock is held, nothing is written and no block is judged, so the
    * caller can ask again, and is served as soon as a thread is idle or the limit lets go. To halt would take a
    * validator's node down for the minutes of a restart, for a limit that an RPC burst or another process may have
    * reached for a moment. Block import does halt the node for it ([[executionContext]]), as it has no caller to tell.
    */
  def blocking[A](body: => A): IO[A] =
    IO.defer {
      val handOver = new HandOver
      IO.delay {
        handOver.refusal.foreach(cause => throw new EvmThreadRefused(cause))
        body
      }.evalOn(handOver)
    }

  /** The system gave the EVM pool no new thread, and the work did not run. Not fatal, unlike its cause: see
    * [[blocking]].
    */
  final class EvmThreadRefused(cause: Throwable)
      extends RuntimeException(s"no thread to execute on: the system refused the EVM a new one ($cause)", cause)

  /** The pool, for one call of [[blocking]]. Cats Effect gives up a fiber whose executor throws: it drops it without a
    * word for a `RejectedExecutionException`, and for anything else leaves it to the thread, which on the Engine API's
    * runtime ends it nowhere. So what `execute` throws is kept in [[refusal]], and the fiber goes on here, on the
    * caller's thread, only to fail with it.
    */
  final private class HandOver extends ExecutionContext:
    @volatile var refusal: Option[Throwable] = None

    def execute(work: Runnable): Unit =
      // run once, by the pool or here: `execute` might throw after the pool has taken the work
      val taken = new AtomicBoolean(false)
      try pool.execute(() => if taken.compareAndSet(false, true) then work.run())
      catch
        case refused: Throwable =>
          if taken.compareAndSet(false, true) then
            log.error(
              "[EVM] the system refused a new EVM thread, with {} live: a call fails",
              pool.getPoolSize,
              refused
            )
            refusal = Some(refused)
            work.run()

    def reportFailure(cause: Throwable): Unit = executionContext.reportFailure(cause)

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
