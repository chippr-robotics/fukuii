package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

import scala.util.control.NonFatal

import com.chipprbots.ethereum.utils.Logger

/** Has the light cache of the next epoch built before a header download comes to it (B-1246). A build takes seconds,
  * and a download from genesis passes an epoch in about ten.
  *
  * [[headersStored]] is called with the download's cursor, a header that was validated and stored: a block number a
  * peer claims starts no build. The cache is of the epoch right after the cursor's, at most one ahead, and only when
  * that epoch begins at or below the target. It is asked for once per epoch.
  *
  * The cache is set aside in the provider ([[EthashCacheProvider.setAside]]), not held: which epochs are held, and when
  * one is evicted, is as without it. The first seal of the epoch takes it from there, waits for its build, or builds it
  * where the build failed or has not begun.
  *
  * Nothing is built where the cursor's own epoch is not held: no Ethash seal is checked there (a mocked chain).
  *
  * Called by one download at a time.
  *
  * @param executor
  *   where the caches are built: [[EthashCacheAhead.builder]], one thread; tests run or hold the builds
  */
final class EthashCacheAhead(caches: EthashCacheProvider, ecip1099Block: Long, executor: Executor) extends Logger:

  // The first block of the epoch last asked for.
  @volatile private var asked: Option[Long] = None

  def headersStored(cursor: Long, target: BigInt): Unit =
    val next = EthashCacheAhead.nextEpochStart(cursor, ecip1099Block)
    if !asked.contains(next) && target >= next then
      val current = EthashUtils.epoch(cursor, ecip1099Block)
      if caches.heldEpochs.exists(_._1 == current) then
        asked = Some(next)
        val epoch = EthashUtils.epoch(next, ecip1099Block)
        orElseLater(epoch) {
          caches
            .setAside(epoch, EthashUtils.seed(next, ecip1099Block))
            .foreach(build => executor.execute(() => orElseLater(epoch)(build())))
        }

  // A build that fails, for want of memory among others, is made again by the seal check that needs it, as without this.
  private def orElseLater(epoch: Long)(work: => Unit): Unit =
    try work
    catch
      case e: Throwable if NonFatal(e) || e.isInstanceOf[OutOfMemoryError] =>
        log.warn(s"The Ethash cache of epoch $epoch was not built ahead ($e); it is built when a seal needs it")

object EthashCacheAhead:

  /** The first block after `block` whose light cache is another one: of the next epoch, or of the first epoch of
    * ECIP-1099, whose epochs are twice as long and have other seeds.
    */
  def nextEpochStart(block: Long, ecip1099Block: Long): Long =
    if block < ecip1099Block then
      val length = EthashUtils.EPOCH_LENGTH_BEFORE_ECIP_1099.toLong
      math.min((block / length + 1) * length, ecip1099Block)
    else
      val length = EthashUtils.EPOCH_LENGTH_AFTER_ECIP_1099.toLong
      (block / length + 1) * length

  /** One daemon thread, started by the first build and stopped after 30 s idle. Not the verification pool's, whose
    * threads the seals need meanwhile; a build under way does not hold up the process's exit.
    */
  lazy val builder: Executor =
    val factory: ThreadFactory = (r: Runnable) =>
      val t = new Thread(r, "ethash-cache-ahead")
      t.setDaemon(true)
      t
    val threads = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue[Runnable](), factory)
    threads.allowCoreThreadTimeOut(true)
    threads
