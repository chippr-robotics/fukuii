package com.chipprbots.ethereum.utils

import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The threads that verify blocks ahead of their import: Ethash seals (B-1049, `EthashSealPrewarm`) and, from B-1050,
  * transaction senders.
  *
  * '''How the cores are shared.''' One pool of `cores - 1` threads, at least one, for both kinds of work, first come
  * first served: the import thread (on the Cats Effect runtime) keeps a core, and the verification work cannot take
  * more than the others whatever its mix. The work is pure CPU (hashing, ECDSA recovery) and never blocks on IO, so a
  * fixed pool of the core count is enough. Its results are only ever a head start: the import thread computes anything
  * the pool has not started, so a slow or saturated pool costs speed, never an outcome.
  *
  * Threads are daemons, start on the first task and stop after 30 s idle: a node that imports nothing runs none.
  */
object VerificationPool:

  /** Threads of the pool: one fewer than the cores, at least one. */
  val threads: Int = math.max(1, Runtime.getRuntime.availableProcessors() - 1)

  private lazy val pool: ThreadPoolExecutor =
    val count = new AtomicInteger(0)
    val factory: ThreadFactory = (r: Runnable) =>
      val t = new Thread(r, s"block-verification-${count.incrementAndGet()}")
      t.setDaemon(true)
      t
    val queue = new LinkedBlockingQueue[Runnable]()
    val p = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS, queue, factory)
    p.allowCoreThreadTimeOut(true)
    p

  /** The pool, as an executor. */
  def executor: Executor = pool
