package com.chipprbots.ethereum.db.dataSource

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Timer

import com.chipprbots.ethereum.metrics.MetricsContainer

/** The write-back buffer of a bulk import ([[WriteBackDataSource]], B-1128). Registered as
  * `db.write_back.buffered.{bytes,entries}` (what it holds now, overhead included), `db.write_back.flushes` and
  * `db.write_back.flush.time`, `db.write_back.flushed.entries`, and `db.write_back.cancelled.entries` (written and
  * deleted again inside a window, so neither reached the disk), and `db.write_back.absent.forgotten` (times what reads
  * had learnt absent below passed its share of the budget and was forgotten).
  */
object WriteBackMetrics extends MetricsContainer:

  private val bufferedBytes = new AtomicLong(0L)
  private val bufferedEntries = new AtomicLong(0L)

  metrics.gauge("db.write_back.buffered.bytes", () => bufferedBytes.get.toDouble)
  metrics.gauge("db.write_back.buffered.entries", () => bufferedEntries.get.toDouble)
  final private val Flushes: Counter = metrics.counter("db.write_back.flushes")
  final private val FlushTime: Timer = metrics.timer("db.write_back.flush.time")
  final private val FlushedEntries: Counter = metrics.counter("db.write_back.flushed.entries")
  final private val CancelledEntries: Counter = metrics.counter("db.write_back.cancelled.entries")
  final private val AbsentForgotten: Counter = metrics.counter("db.write_back.absent.forgotten")

  private[dataSource] def holds(bytes: Long, entries: Long): Unit =
    bufferedBytes.set(bytes)
    bufferedEntries.set(entries)

  private[dataSource] def recordFlush(entries: Long, nanos: Long): Unit =
    Flushes.increment()
    FlushTime.record(nanos, TimeUnit.NANOSECONDS)
    FlushedEntries.increment(entries.toDouble)

  private[dataSource] def recordCancelled(): Unit = CancelledEntries.increment()
  private[dataSource] def recordAbsentForgotten(): Unit = AbsentForgotten.increment()
  def absentForgotten: Double = AbsentForgotten.count()

  def flushes: Double = Flushes.count()
  def cancelledEntries: Double = CancelledEntries.count()
