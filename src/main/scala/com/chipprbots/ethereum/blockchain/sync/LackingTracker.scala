package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.FiniteDuration

import com.chipprbots.ethereum.network.PeerId

/** Which peers are to be passed over for which blocks, each entry for a limited time: go-ethereum's `MarkLacking`
  * (`eth/downloader/peer.go`) with an expiry.
  *
  * A peer that answers a request for bodies or receipts with nothing may be honest: it has pruned that history (a
  * go-ethereum node run with `--history.chain=postmerge` answers empty for every pre-merge block), or it was merely
  * behind. That is no cause to blacklist it, which would lose a good peer for every block it does serve. It is passed
  * over for those hashes instead, and asked again once the entry has lapsed, so that a peer that was only behind is not
  * passed over for good (B-552, spec 018 C9a).
  *
  * Not thread-safe: owned by one actor.
  */
final class LackingTracker(nowMs: () => Long, ttl: FiniteDuration, maxEntries: Int = LackingTracker.MaxEntries):

  private var entries: Map[PeerId, Map[ByteString, Long]] = Map.empty
  private var size: Int = 0

  /** Pass `peer` over for `hashes` until the entry lapses. */
  def mark(peer: PeerId, hashes: Iterable[ByteString]): Unit =
    if hashes.nonEmpty then
      if size >= maxEntries then dropLapsed()
      val expiresAt = nowMs() + ttl.toMillis
      val before = entries.getOrElse(peer, Map.empty)
      val after = hashes.foldLeft(before)((acc, hash) => acc.updated(hash, expiresAt))
      size += after.size - before.size
      entries = entries.updated(peer, after)

  /** True while `peer` is passed over for `hash`. */
  def isLacking(peer: PeerId, hash: ByteString): Boolean =
    entries.get(peer).exists(_.get(hash).exists(_ > nowMs()))

  /** True while `peer` is passed over for any of `hashes`. */
  def isLackingAny(peer: PeerId, hashes: Iterable[ByteString]): Boolean =
    entries.get(peer).exists { byHash =>
      val now = nowMs()
      hashes.exists(hash => byHash.get(hash).exists(_ > now))
    }

  /** True if nothing is held for `peer` (the common case: no lookup per hash is needed). */
  def isEmptyFor(peer: PeerId): Boolean = !entries.contains(peer)

  /** The peers passed over for any of `hashes`. */
  def peersLackingAny(hashes: Iterable[ByteString]): Set[PeerId] =
    entries.keysIterator.filter(isLackingAny(_, hashes)).toSet

  /** Drop what is held for a peer that is gone. */
  def forget(peer: PeerId): Unit =
    entries.get(peer).foreach { byHash =>
      size -= byHash.size
      entries -= peer
    }

  private def dropLapsed(): Unit =
    val now = nowMs()
    entries = entries.flatMap { case (peer, byHash) =>
      val live = byHash.filter(_._2 > now)
      if live.isEmpty then None else Some(peer -> live)
    }
    size = entries.valuesIterator.map(_.size).sum

object LackingTracker:

  /** How long a peer is passed over for hashes it answered empty for. */
  val DefaultTtl: FiniteDuration = FiniteDuration(10, java.util.concurrent.TimeUnit.MINUTES)

  /** A bound on what is held; past it, lapsed entries are dropped first. */
  val MaxEntries: Int = 200000
