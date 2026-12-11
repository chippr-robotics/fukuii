package com.chipprbots.ethereum.stratum.events

import java.util.concurrent.ConcurrentHashMap

/** One committed event as the outbox stores and serves it: its seq, its `ts`, and its envelope JSON, rendered once when
  * it was committed. A replay and a live stream carry these same bytes.
  */
final case class StoredEvent(seq: Long, ts: Long, json: String)

/** The live side of the event stream (spec 031 R-12): the outbox's writer hands it each committed event, in seq order,
  * after the commit returns; it hands each to every listener registered at that moment.
  *
  * '''Why not a Pekko `Topic`.''' A `Topic.Subscribe` takes effect asynchronously, and nothing tells the subscriber
  * when. A `pool_subscribe` with `fromSeq` registers for live events, then reads the outbox's committed head and
  * replays up to it from disk; that switch has no gap only where the registration is in force before the head is read.
  * Here [[add]] returns with the listener registered, so an event published after it returns reaches the listener, and
  * one published before it is at or below the head read after it (the writer advances the head before it publishes).
  *
  * A listener is called on the writer's thread and must not block: it copies into a bounded buffer of its own and marks
  * itself lagging where that is full.
  */
// open, not final: a test overrides publish to fail a step after the commit (spec 031 S7 review)
class PoolEventsPublisher:
  private val listeners = ConcurrentHashMap.newKeySet[PoolEventsPublisher.Listener]()

  def add(listener: PoolEventsPublisher.Listener): Unit = listeners.add(listener): Unit

  def remove(listener: PoolEventsPublisher.Listener): Unit = listeners.remove(listener): Unit

  /** The listeners registered now (`stratum_events_subscribers`). */
  def count: Int = listeners.size

  /** Hands `event` to every listener; one that throws is dropped, never the writer. */
  def publish(event: StoredEvent): Unit =
    listeners.forEach { listener =>
      try listener.onEvent(event)
      catch case scala.util.control.NonFatal(_) => listeners.remove(listener): Unit
    }

  /** Every listener is told the stream ends (the outbox closed). */
  def closeAll(): Unit =
    listeners.forEach(listener =>
      try listener.onClose()
      catch case scala.util.control.NonFatal(_) => ()
    )
    listeners.clear()

object PoolEventsPublisher:
  trait Listener:
    /** On the writer's thread: must not block. */
    def onEvent(event: StoredEvent): Unit

    /** The outbox closed: no more events come. */
    def onClose(): Unit
