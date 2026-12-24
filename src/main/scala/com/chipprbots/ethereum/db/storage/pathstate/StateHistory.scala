package com.chipprbots.ethereum.db.storage.pathstate

import java.nio.ByteBuffer

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.storage.Namespaces

/** The state history of an archive node (spec 018 data-model 15): CF `y` for the account trie and CF `z` for the
  * storage tries. A row says '''what a position held before a block changed it''': the row of CF `t` or CF `u` there,
  * at the height of that block. The state of block `H` at a position is the first row above `H` there, or, when there
  * is none, the live row.
  *
  * A row is written in the batch of the block that changes the position, and deleted in the batch that reverses that
  * block, so what is there is always the canonical chain's: the key needs no block hash.
  *
  * This object is the bytes. They are part of `db.format = 1`: what is stored does not change without an upgrade in
  * place.
  */
private[pathstate] object StateHistory:

  /** The height, big-endian, at the end of every key. */
  val HeightLength: Int = 8

  /** The first byte of an RLP list, which every stored node is. Below it a value's first byte is reserved. */
  private val FirstOfList = 0xc0

  /** What a batch does to the history at one position and height. */
  enum Entry:
    /** The block at that height changed the position, which held `prior` before it (`None`: no row). */
    case Held(prior: Option[ByteString])

    /** The block at that height was reversed: the history says nothing of it any more. */
    case Gone

  /** The code of a position: `len(1) ++ HP(path)`, after the owner for a storage trie. No code is a prefix of another,
    * so all the rows of a position lie together, in the order of their heights. Without the length they would not: the
    * root's path `00` is a prefix of `00 00`, the path `[0,0]`.
    */
  def positionCode(position: PositionKey): Array[Byte] =
    val owner = position.owner.fold(Array.emptyByteArray)(_.toArray)
    val out = ByteBuffer.allocate(owner.length + 1 + position.hp.length)
    out.put(owner).put(position.hp.length.toByte).put(position.hp.toArray).array()

  /** The key of the row of `position` at `height`: [[positionCode]] `++ height(8, big-endian)`. */
  def key(position: PositionKey, height: BigInt): Array[Byte] =
    require(height >= 0 && height <= BlockDiff.MaxNumber, s"block number $height does not fit 8 bytes")
    val code = positionCode(position)
    ByteBuffer.allocate(code.length + HeightLength).put(code).putLong(height.toLong).array()

  /** Above the key of every row of `position`, and below that of any other position's that is above it. */
  def endOf(position: PositionKey): Array[Byte] =
    positionCode(position) ++ Array.fill[Byte](HeightLength + 1)(0xff.toByte)

  /** The value of a row: the node whole, or nothing where there was no row. */
  def value(prior: Option[ByteString]): Array[Byte] = prior match
    case None => Array.emptyByteArray
    case Some(node) =>
      require(isNode(node), "a history row holds a stored node, which is an RLP list")
      node.toArray

  /** What a stored value says. `Left` for a first byte that no build of this format writes: it is reserved, for example
    * for a delta against the neighbouring version, and is never taken for a node.
    */
  def prior(value: Array[Byte]): Either[String, Option[ByteString]] =
    if value.isEmpty then Right(None)
    else if (value(0) & 0xff) >= FirstOfList then Right(Some(ByteString(value)))
    else Left(f"a history row begins with the reserved byte 0x${value(0) & 0xff}%02x")

  private def isNode(row: ByteString): Boolean = row.nonEmpty && (row(0) & 0xff) >= FirstOfList

  /** What a block did, as an archive writes and records it (data-model 15.3): `finalised`, whose reset owners were all
    * left unlisted, with '''the row on disk''' as the prior wherever the trie named none.
    *
    *   - A node the block leaves in a trie it replaced is an entry like any other, over the row that was there.
    *   - Where the block replaced a trie and leaves no node, there is no entry, also when it wrote one there first: the
    *     row of the parent's state stays, and the history before this block goes on reading it.
    *   - '''An entry whose row does not change is left out here, after the row was read''': a trie made again with a
    *     node byte-identical to the dead one under it changes nothing at that position.
    *   - A row that is no stored node counts as none. No state names it, and a block is not failed for it.
    *
    * The owners are not `unlisted` any more: every prior is known, and the record of the block is complete.
    */
  def overRows(finalised: StagedChanges.Final, read: PositionKey => Option[ByteString]): StagedChanges.Final =
    def rowAt(position: PositionKey): Option[ByteString] =
      read(position).filter(row => isNode(row) && StagedChanges.isStored(position.path, row.length))
    val named = finalised.changes.iterator.map { (position, change) =>
      position -> (if change.prior.isDefined then change else change.copy(prior = rowAt(position)))
    }
    val ofReplacedTries = finalised.unrecorded.iterator.map { (position, node) =>
      position -> Change(rowAt(position), Some(node))
    }
    StagedChanges.Final(
      (named ++ ofReplacedTries).filter((_, change) => change.prior != change.next).toMap,
      unrecorded = Map.empty,
      unlisted = Nil
    )

/** The two column families of the history. Its writes are updates for a caller's batch, or a delete of everything. */
final private[pathstate] class StateHistory(dataSource: DataSource):
  import StateHistory.*

  private val accounts: IndexedSeq[Byte] = Namespaces.AccountTrieHistoryNamespace
  private val storage: IndexedSeq[Byte] = Namespaces.StorageTrieHistoryNamespace

  private val first = Array.emptyByteArray
  // above every key: a length byte is 33 at most, and a storage row's owner is 32 bytes
  private val end = Array.fill[Byte](PathStateStorage.KeyBoundBytes)(0xff.toByte)

  /** The updates that make `entries` of the history: one for each position and height. */
  def updates(entries: Iterable[((PositionKey, BigInt), Entry)]): Seq[DataSourceUpdateOptimized] =
    val (ofAccounts, ofStorage) = entries.toVector.partition(_._1._1.owner.isEmpty)
    Seq(accounts -> ofAccounts, storage -> ofStorage).collect {
      case (namespace, rows) if rows.nonEmpty =>
        DataSourceUpdateOptimized(
          namespace,
          toRemove = rows.collect { case ((position, height), Entry.Gone) => key(position, height) },
          toUpsert = rows.collect { case ((position, height), Entry.Held(prior)) =>
            key(position, height) -> value(prior)
          }
        )
    }

  /** The value of the first row of `position` above `height`: what the position held after the block at `height`.
    * `None` when no block above it changed the position: the live row is what it held (data-model 15.2). One bounded
    * seek.
    */
  def firstAbove(position: PositionKey, height: BigInt): Option[Array[Byte]] =
    val namespace = if position.owner.isEmpty then accounts else storage
    dataSource.firstInRange(namespace, key(position, height + 1), endOf(position)).map(_._2)

  /** True when neither family holds a row: one seek each. */
  def isEmpty: Boolean =
    Seq(accounts, storage).forall(dataSource.scanRangeLimit(_, first, end, 1).isEmpty)

  /** Deletes every row of both, whatever they hold: a range delete each, not synced and in no batch. */
  def clear(): Unit = Seq(accounts, storage).foreach(dataSource.deleteRange(_, first, end))

  /** The deletes of every row, for one batch, or `None` when there are more than `maxKeys` (test mode's new genesis).
    */
  def removalOfEverything(maxKeys: Long): Option[Seq[DataSourceUpdateOptimized]] =
    val limit = (maxKeys + 1).min(Int.MaxValue.toLong).toInt
    val rows =
      Seq(accounts, storage).map(ns => ns -> dataSource.scanRangeLimit(ns, first, end, limit).map(_._1).toVector)
    Option.when(rows.map(_._2.size.toLong).sum <= maxKeys)(
      rows.collect {
        case (ns, keys) if keys.nonEmpty => DataSourceUpdateOptimized(ns, toRemove = keys, toUpsert = Nil)
      }
    )

/** Where the history of an archive begins (`state.archive`, data-model 15.8): the lowest block whose state it serves. A
  * datadir that has it is an archive; one that has not holds no history row.
  */
final case class ArchiveStart(number: BigInt, hash: ByteString):
  def show: String = s"$number (${Hex.toHexString(hash.toArray)})"

object ArchiveStart:
  val Key: String = "state.archive"

  private val Version = "v1"

  def at(block: BlockRef): ArchiveStart = ArchiveStart(block.number, block.hash)

  def encode(start: ArchiveStart): String = s"$Version:${start.number}:${Hex.toHexString(start.hash.toArray)}"

  /** @throws IllegalStateException
    *   for a value this build did not write: never taken for no archive
    */
  def decode(value: String): ArchiveStart =
    def malformed: Nothing =
      throw new IllegalStateException(s"$Key holds '$value', which this version cannot read")
    value.split(":", -1) match
      case Array(Version, number, hash)
          if number.nonEmpty && number.forall(c => c >= '0' && c <= '9') && hash.length == 2 * BlockDiff.HashLength =>
        ArchiveStart(BigInt(number), Try(ByteString(Hex.decode(hash))).getOrElse(malformed))
      case _ => malformed
