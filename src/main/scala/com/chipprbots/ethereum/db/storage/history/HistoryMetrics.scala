package com.chipprbots.ethereum.db.storage.history

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import io.micrometer.core.instrument.Counter

import com.chipprbots.ethereum.metrics.Metrics

/** The meters of the history prune and the un-indexer (spec 018 C9 d5, T306):
  * `app.history.prune.{blocks,bytes,cursor}`, `app.history.compaction.slice`, and the un-indexer's
  * `app.history.txindex.{rows,tail}`. Made again when the registry in use is another, as
  * [[com.chipprbots.ethereum.db.storage.pathstate.StateMetrics]] does.
  */
object HistoryMetrics:

  final private class Meters(val metrics: Metrics):
    val blocks: Counter = metrics.counter("history.prune.blocks")
    val bytes: Counter = metrics.counter("history.prune.bytes")
    val txRows: Counter = metrics.counter("history.prune.txrows")
    val unindexed: Counter = metrics.counter("history.txindex.unindexed")
    val reindexed: Counter = metrics.counter("history.txindex.reindexed")
    metrics.gauge("history.prune.cursor", () => cursorValue.get().toDouble)
    metrics.gauge("history.compaction.slice", () => sliceValue.get().toDouble)
    metrics.gauge("history.txindex.tail", () => tailValue.get().toDouble)

  // the gauges read these, so a registry made again reads the same values
  private val cursorValue = new AtomicLong(0)
  private val sliceValue = new AtomicLong(0)
  private val tailValue = new AtomicLong(0)

  private val current = new AtomicReference[Meters](null)

  private def m: Meters =
    val metrics = Metrics.get()
    val held = current.get()
    if held != null && held.metrics.eq(metrics) then held
    else
      val made = new Meters(metrics)
      if current.compareAndSet(held, made) then made else current.get()

  /** Registers every meter on the registry now in use, so each series is exported from the start. Idempotent. */
  def register(): Unit =
    val _ = m

  def pruned(blocks: Long, bytes: Long, txRows: Long, cursor: BigInt): Unit =
    val meters = m
    meters.blocks.increment(blocks.toDouble)
    meters.bytes.increment(bytes.toDouble)
    meters.txRows.increment(txRows.toDouble)
    cursorValue.set(cursor.toLong)

  def compactionSlice(position: Int): Unit =
    val _ = m
    sliceValue.set(position.toLong)

  def unindexed(rows: Long, tail: BigInt): Unit =
    m.unindexed.increment(rows.toDouble)
    tailValue.set(tail.toLong)

  def reindexed(rows: Long, tail: BigInt): Unit =
    m.reindexed.increment(rows.toDouble)
    tailValue.set(tail.toLong)
