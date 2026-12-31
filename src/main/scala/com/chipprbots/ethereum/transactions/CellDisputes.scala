package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.BitSet

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.transactions.CellDisputes.*

/** The blob transactions whose cells, of several peers, did not fit the proofs of the peer that sent the body
  * (EIP-8070, B-1281): either may be wrong, so neither is dropped. The transaction is fetched again with another's
  * body, and what each gave is remembered here, as digests, until a verified copy tells whose cells were wrong
  * ([[liars]]).
  *
  * A value, held to [[MaxHashes]] transactions, [[MaxPerSource]] of one body sender's and [[MaxAge]], settled or not:
  * past them a transaction is not disputed but given up, so that nobody can push out what is known of another.
  */
final private[transactions] case class CellDisputes private (byHash: Map[ByteString, Dispute]):

  /** How many bodies of each peer were of no use. */
  private lazy val bySource: Map[PeerId, Int] =
    byHash.valuesIterator.flatMap(_.sources).toVector.groupMapReduce(identity)(_ => 1)(_ + _)

  /** `source`'s body of `hash` was of no use, and the cells of `wrong` did not fit it. None if there is no room for it.
    */
  def recorded(hash: ByteString, source: PeerId, wrong: Map[PeerId, Evidence], now: Long): Option[CellDisputes] =
    val before = byHash.get(hash)
    val room = byHash.size < MaxHashes && bySource.getOrElse(source, 0) < MaxPerSource
    Option.when(before.isDefined || room) {
      val dispute = before.getOrElse(Dispute(Set.empty, Map.empty, now))
      // what a peer gave before stays: it cannot take it back with better cells
      val evidence = wrong.foldLeft(dispute.evidence) { case (all, (peer, gave)) =>
        all.updated(peer, all.getOrElse(peer, Set.empty) + gave)
      }
      copy(byHash.updated(hash, Dispute(dispute.sources + source, evidence, dispute.since)))
    }

  /** Whether `peer`, that has not every cell, may be asked for the body of `hash`: once each, [[MaxSources]] of them,
    * and none whose bodies were of no use [[MaxPerSource]] times lately.
    */
  def allows(hash: ByteString, peer: PeerId): Boolean =
    byHash.get(hash).forall(d => d.sources.size < MaxSources && !d.sources.contains(peer)) &&
      bySource.getOrElse(peer, 0) < MaxPerSource

  def evidence(hash: ByteString): Map[PeerId, Set[Evidence]] = byHash.get(hash).fold(Map.empty)(_.evidence)

  /** `hash` is verified, and the evidence of it used. That the bodies were of no use still counts. */
  def settled(hash: ByteString): CellDisputes =
    byHash.get(hash).fold(this)(d => copy(byHash.updated(hash, d.copy(evidence = Map.empty))))

  def expired(now: Long): CellDisputes =
    if byHash.isEmpty then this else copy(byHash.filter((_, d) => now - d.since < MaxAge))

private[transactions] object CellDisputes:
  val MaxHashes: Int = 256
  val MaxPerSource: Int = 16

  /** How often a transaction is begun with another's body. */
  val MaxSources: Int = 4

  /** In milliseconds. */
  val MaxAge: Long = 10L * 60 * 1000

  val empty: CellDisputes = new CellDisputes(Map.empty)

  /** Which cells a peer gave of a transaction, and the hash of them. */
  final case class Evidence(cells: BitSet, digest: ByteString)

  object Evidence:
    /** Of cells by index, each of every blob. */
    def of(cells: Map[Int, Seq[ByteString]]): Evidence =
      val inOrder = cells.toVector.sortBy(_._1)
      val blobs = inOrder.headOption.fold(0)(_._2.size)
      Evidence(
        BitSet.fromSpecific(cells.keysIterator),
        digest((0 until blobs).flatMap(blob => inOrder.map(_._2(blob))))
      )

  /** @param sources
    *   whose bodies were tried
    * @param evidence
    *   by peer, the cells that did not fit another's body
    */
  final case class Dispute(sources: Set[PeerId], evidence: Map[PeerId, Set[Evidence]], since: Long)

  /** Those whose cells are not those of `blobs`, which are verified. The cells of a commitment are unique, so an honest
    * peer's are the same. Costs a KZG computation per blob, once, where there are others than data cells among them.
    */
  def liars(
      evidence: Map[PeerId, Set[Evidence]],
      blobs: Seq[ByteString]
  ): Either[TxAdmission.KzgFailure, Set[PeerId]] =
    val all = evidence.valuesIterator.flatten.foldLeft(BitSet.empty)(_ | _.cells)
    if all.isEmpty then Right(Set.empty)
    else
      TxAdmission.kzg {
        val cells = BlobCells.byIndex(BlobCells.cellsOf(blobs, BlobCells.maskOf(all)), all.toSeq, blobs.size)
        evidence.collect {
          case (peer, gave) if gave.exists(e => Evidence.of(cells.filter((i, _) => e.cells(i))) != e) => peer
        }.toSet
      }

  /** Of cells blob by blob, each blob's by ascending index. */
  private def digest(cells: Seq[ByteString]): ByteString =
    ByteString.fromArrayUnsafe(crypto.kec256(cells.map(_.toArray[Byte])*))
