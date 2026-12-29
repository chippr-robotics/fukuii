package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

/** Which contracts state healing fetches its storage nodes for: a contract the download left behind shows as one owner
  * with a great many of them.
  *
  * At most `capacity` owners are counted (the space-saving algorithm): once it is full, a new owner takes the place of
  * the one with the fewest nodes and goes on from its count. So a count can be too high, by at most `maxError`, and
  * never too low, and an owner with more than `storageNodes / capacity` nodes is always listed.
  *
  * Actor-confined: not thread-safe.
  */
final class HealedOwners(capacity: Int = HealedOwners.Capacity):
  import HealedOwners.*

  private val owners = mutable.HashMap.empty[ByteString, Entry]
  private var accountTrieNodes: Long = 0L
  private var ownedNodes: Long = 0L
  private var reported: Long = 0L

  /** One node was healed at the position `pathset` names: of the account trie, or of the storage trie of its owner. */
  def healed(pathset: Seq[ByteString]): Unit =
    if pathset.size < 2 then accountTrieNodes += 1
    else
      ownedNodes += 1
      val owner = pathset.head
      owners.get(owner) match
        case Some(entry)                    => entry.nodes += 1
        case None if owners.size < capacity => owners(owner) = new Entry(1L, 0L)
        case None =>
          val (least, entry) = owners.minBy(_._2.nodes)
          owners -= least
          owners(owner) = new Entry(entry.nodes + 1, entry.nodes)

  /** The `n` owners with the most nodes, the most first. */
  def top(n: Int): Seq[Count] =
    owners.iterator
      .map { case (owner, entry) => Count(owner, entry.nodes, entry.maxError) }
      .toSeq
      .sortBy(c => (-c.nodes, c.maxError, c.owner.toHex))
      .take(n)

  /** A line for the log, or nothing when no node was healed since the last one. */
  def report(): Option[String] =
    val total = accountTrieNodes + ownedNodes
    if total == reported then None
    else
      val since = total - reported
      reported = total
      val listed = top(Listed).map { c =>
        val exact = if c.maxError == 0 then "" else s"(-${c.maxError})"
        s"${c.owner.toHex}=${c.nodes}$exact"
      }
      Some(
        s"[HEAL-OWNERS] healed so far: $accountTrieNodes account-trie node(s), $ownedNodes storage node(s) " +
          s"(+$since in all since the last line); most by owner: ${
              if listed.isEmpty then "none" else listed.mkString(" ")
            }"
      )

object HealedOwners:
  val Capacity: Int = 256
  val Listed: Int = 20

  /** `nodes` is at most `maxError` above the owner's true count. */
  final case class Count(owner: ByteString, nodes: Long, maxError: Long)

  final private class Entry(var nodes: Long, val maxError: Long)
