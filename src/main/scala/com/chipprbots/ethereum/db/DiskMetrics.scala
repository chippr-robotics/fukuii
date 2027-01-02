package com.chipprbots.ethereum.db

import com.chipprbots.ethereum.metrics.MetricsContainer

/** The free space the disk guard reads, and its limit (B-1358). */
object DiskMetrics extends MetricsContainer:

  /** The guard is the one reader: a scrape touches no file system. NaN until it has read one. */
  def register(guard: DiskGuard, limit: Long): Unit =
    metrics.gauge("disk.free.bytes", () => guard.lowestDataFree.fold(Double.NaN)(_.toDouble))
    metrics.gauge("disk.min-free.bytes", () => limit.toDouble)
    ()
