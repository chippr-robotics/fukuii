package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.Transaction

/** The pool's transactions by sender, and the authorities of its set-code transactions, kept as each enters and leaves
  * (#1675, B-1344), so that no rule scans the pool: a lookup costs the sender's own transactions.
  *
  * Plain mutable state, owned by the pool actor: [[add]] as a transaction is put, [[remove]] from the pool's removal
  * listener, which every way out passes.
  */
final private[transactions] class PoolSenderIndex:
  private val bySender = mutable.HashMap.empty[Address, mutable.LinkedHashMap[ByteString, Transaction]]

  /** go-ethereum's `lookup.auths`: how many pooled set-code transactions name an address as an authority. */
  private val authorities = mutable.HashMap.empty[Address, Int]
  private val authoritiesByTx = mutable.HashMap.empty[ByteString, Set[Address]]

  /** Index `tx` (hash `hash`) under `sender`, with the authorities its authorizations recover to. A hash already
    * indexed is ignored: the pool holds one entry per hash.
    */
  def add(sender: Address, hash: ByteString, tx: Transaction, authorizedBy: => Seq[Address] = Nil): Unit =
    val own = bySender.getOrElseUpdate(sender, mutable.LinkedHashMap.empty)
    if !own.contains(hash) then
      own += hash -> tx
      val named = authorizedBy.toSet
      if named.nonEmpty then
        authoritiesByTx += hash -> named
        named.foreach(a => authorities += a -> (authorities.getOrElse(a, 0) + 1))

  def remove(sender: Address, hash: ByteString): Unit =
    bySender.get(sender).foreach { own =>
      own -= hash
      if own.isEmpty then bySender -= sender
    }
    authoritiesByTx.remove(hash).foreach {
      _.foreach { a =>
        authorities.updateWith(a)(_.map(_ - 1).filter(_ > 0))
      }
    }

  /** Whether a pooled set-code transaction names `address` as an authority. */
  def authorizes(address: Address): Boolean = authorities.contains(address)

  def holds(sender: Address): Boolean = bySender.contains(sender)

  def senders: Iterator[Address] = bySender.keysIterator

  def entriesFrom(sender: Address): Seq[(ByteString, Transaction)] = from(sender).toVector

  /** `sender`'s transactions, in the order they came, leaving out `excluding` (the transaction being admitted). */
  def pooledFrom(sender: Address, excluding: Option[ByteString] = None): Seq[Transaction] =
    from(sender).collect { case (hash, tx) if !excluding.contains(hash) => tx }.toVector

  /** The hashes of `sender`'s transactions at `nonce`, other than `excluding`. */
  def allAt(sender: Address, nonce: BigInt, excluding: ByteString): Seq[ByteString] =
    from(sender).collect { case (hash, tx) if tx.nonce == nonce && hash != excluding => hash }.toVector

  /** The hash of `sender`'s transaction at `nonce`, other than `excluding` (B-875: the pooled transaction a peer's
    * same-nonce transaction would replace).
    */
  def pooledAt(sender: Address, nonce: BigInt, excluding: ByteString): Option[ByteString] =
    from(sender).collectFirst { case (hash, tx) if tx.nonce == nonce && hash != excluding => hash }

  /** [[pooledAt]] for a frame transaction only (B-889): the pooled frame transaction a peer's frame transaction at the
    * same sender and nonce would replace. A transaction of any other type there is not one a frame transaction
    * replaces.
    */
  def pooledFrameAt(sender: Address, nonce: BigInt, excluding: ByteString): Option[ByteString] =
    from(sender).collectFirst { case (hash, tx: FrameTransaction) if tx.nonce == nonce && hash != excluding => hash }

  /** The highest nonce `sender` has pooled. */
  def highestNonce(sender: Address): Option[BigInt] = from(sender).map(_._2.nonce).maxOption

  private def from(sender: Address): Iterator[(ByteString, Transaction)] =
    bySender.get(sender).fold(Iterator.empty)(_.iterator)

/** When each pooled transaction that ages out is due to, earliest first. Owned by the pool actor as [[PoolSenderIndex]]
  * is.
  */
final private[transactions] class PoolExpiries:
  private val due = mutable.TreeMap.empty[Long, Set[ByteString]]

  def add(at: Long, hash: ByteString): Unit = due += at -> (due.getOrElse(at, Set.empty) + hash)

  def remove(at: Long, hash: ByteString): Unit = due.updateWith(at)(_.map(_ - hash).filter(_.nonEmpty)): Unit

  /** The transactions due at `now`, which stay here until they are [[remove]]d. */
  def at(now: Long): Seq[ByteString] = due.iterator.takeWhile(_._1 <= now).flatMap(_._2).toVector
