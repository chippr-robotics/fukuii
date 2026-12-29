package com.chipprbots.scalanet.discovery.ethereum.v5

import java.util.LinkedHashMap as JLinkedHashMap
import java.util.Map as JMap

import scala.jdk.CollectionConverters.*

/** A map of at most `maxSize` entries: a new entry pushes out the oldest one. An entry is as old as its last `put`, and
  * with `touchOnGet` as its last `get` (least recently used). Not thread-safe; the owner locks.
  */
final private[v5] class BoundedMap[K, V](maxSize: Int, touchOnGet: Boolean):
  require(maxSize > 0, "maxSize must be positive")

  private val entries = new JLinkedHashMap[K, V](16, 0.75f, touchOnGet):
    override def removeEldestEntry(eldest: JMap.Entry[K, V]): Boolean = this.size() > maxSize

  def get(key: K): Option[V] = Option(entries.get(key))

  def put(key: K, value: V): Unit =
    // Removed first: replacing a value leaves the entry at its old place.
    entries.remove(key)
    entries.put(key, value)
    ()

  def getOrPut(key: K, value: => V): V =
    get(key).getOrElse {
      val created = value
      put(key, created)
      created
    }

  def remove(key: K): Unit =
    entries.remove(key)
    ()

  /** Leave at most `limit` of the entries with such a key: the oldest ones go. */
  def keepNewest(limit: Int)(matches: K => Boolean): Unit =
    val keys = entries.keySet.iterator.asScala.filter(matches).toList
    keys.dropRight(limit).foreach(entries.remove(_))

  def size: Int = entries.size

  /** The values, oldest first. */
  def values: Iterator[V] = entries.values.iterator.asScala

  def removeOldestWhile(expired: V => Boolean): Unit =
    val it = entries.values.iterator
    while it.hasNext && expired(it.next()) do it.remove()
