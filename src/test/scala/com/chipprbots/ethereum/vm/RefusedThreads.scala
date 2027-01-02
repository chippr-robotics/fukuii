package com.chipprbots.ethereum.vm

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

import cats.effect.unsafe.IORuntime
import cats.effect.unsafe.IORuntimeConfig
import cats.effect.unsafe.Scheduler

import scala.concurrent.ExecutionContext

/** The EVM pool on a system that gives the JVM no new thread (a PID or a task limit), and a runtime as the Engine API's
  * (B-1057, W1).
  */
object RefusedThreads:

  /** What `Thread.start` throws then. */
  private def refuse: ThreadFactory = _ =>
    throw new OutOfMemoryError("unable to create native thread: possibly out of memory or process/resource limits")

  /** `body` while the pool holds no thread and is given none. */
  def during[A](body: => A): A =
    val pool = EvmThreads.pool
    val factory = pool.getThreadFactory
    val keepAlive = pool.getKeepAliveTime(TimeUnit.NANOSECONDS)
    pool.setThreadFactory(refuse)
    pool.setKeepAliveTime(0L, TimeUnit.NANOSECONDS)
    try
      val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
      while pool.getPoolSize > 0 do
        if System.nanoTime() > until then throw new IllegalStateException(s"${pool.getPoolSize} EVM threads stay busy")
        Thread.onSpinWait()
      body
    finally
      pool.setKeepAliveTime(keepAlive, TimeUnit.NANOSECONDS)
      pool.setThreadFactory(factory)

  /** A runtime whose compute pool is a plain JDK one, as `EngineApiHttpServer` makes its own: nothing there reports or
    * ends a fiber whose hand-over threw.
    */
  def onEngineRuntime[A](body: IORuntime => A): A =
    val compute: ExecutorService = Executors.newWorkStealingPool(4)
    val (blocking, stopBlocking) = IORuntime.createDefaultBlockingExecutionContext("engine-like-blocking")
    val (scheduler, stopScheduler) = Scheduler.createDefaultScheduler()
    val runtime = IORuntime(
      ExecutionContext.fromExecutorService(compute),
      blocking,
      scheduler,
      () =>
        stopScheduler()
        stopBlocking()
        compute.shutdown()
      ,
      IORuntimeConfig()
    )
    try body(runtime)
    finally runtime.shutdown()
