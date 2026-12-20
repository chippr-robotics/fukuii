package com.chipprbots.ethereum.utils

import java.util.concurrent.Executor
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The threads that verify blocks ahead of their import: Ethash seals (B-1049, `EthashSealPrewarm`) and transaction
  * senders (B-1050, `SenderRecoveries`).
  *
  * '''How the cores are shared.''' One pool of `cores - 1` threads, at least one, for both kinds of work: the import
  * thread (on the Cats Effect runtime) keeps a core, and the verification work cannot take more than the others
  * whatever its mix. The work is pure CPU (hashing, ECDSA recovery) and never blocks on IO, so a fixed pool of the core
  * count is enough.
  *
  * '''Two priorities.''' Work for the batch being imported now ([[urgent]]: its seals, and its senders not already
  * recovered) runs before work for blocks still waiting in the fetcher ([[ahead]]: senders recovered as bodies arrive);
  * within a priority, first come first served. So recovering a deep ready queue ahead never delays the checks the
  * import thread is about to wait for.
  *
  * Its results are only ever a head start: the import thread computes anything the pool has not started, so a slow or
  * saturated pool costs speed, never an outcome. Threads are daemons, start on the first task and stop after 30 s idle:
  * a node that imports nothing runs none.
  */
object VerificationPool:

  /** Threads of the pool: one fewer than the cores, at least one. */
  val threads: Int = math.max(1, Runtime.getRuntime.availableProcessors() - 1)

  private val UrgentPriority = 0
  private val AheadPriority = 1

  // A task with its priority, and its submission number for first come first served within a priority.
  final private class Task(val priority: Int, val seq: Long, work: Runnable) extends Runnable with Comparable[Task]:
    override def run(): Unit = work.run()
    override def compareTo(other: Task): Int =
      if priority != other.priority then Integer.compare(priority, other.priority)
      else java.lang.Long.compare(seq, other.seq)

  private val submitted = new AtomicLong(0)

  private lazy val pool: ThreadPoolExecutor =
    val count = new AtomicInteger(0)
    val factory: ThreadFactory = (r: Runnable) =>
      val t = new Thread(r, s"block-verification-${count.incrementAndGet()}")
      t.setDaemon(true)
      t
    // Every element is a Task (Comparable): `urgent` and `ahead` are the only ways in.
    val queue = new PriorityBlockingQueue[Runnable]()
    val p = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS, queue, factory)
    p.allowCoreThreadTimeOut(true)
    p

  /** For the batch being imported now: runs before any [[ahead]] work queued. */
  val urgent: Executor = (r: Runnable) => pool.execute(new Task(UrgentPriority, submitted.getAndIncrement(), r))

  /** For blocks still waiting in the fetcher: runs when no [[urgent]] work is queued. */
  val ahead: Executor = (r: Runnable) => pool.execute(new Task(AheadPriority, submitted.getAndIncrement(), r))
