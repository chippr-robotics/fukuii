package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.Transaction

/** Which transaction leaves a full pool (B-1344): the one least likely to be in a coming block. FUKUII POLICY after
  * go-ethereum's legacypool, which keeps its executable transactions apart from the others and evicts by price. Blob
  * transactions have a bound of their own, [[BlobEviction]].
  *
  * A transaction ranks, best first:
  *   1. one submitted here that the chain can include, if it came while those held less than half of the pool (B-736);
  *   1. one the chain can include, nonce after nonce from its sender's account, within the sender's balance;
  *   1. one of the first [[PoolRanking.SenderSlots]] of its sender, so that no sender fills the pool;
  *   1. the fewest fee steps short of the next base fee ([[BlobEviction.stepsShort]]);
  *   1. what it pays the block's proposer for each gas, then the higher fee cap.
  *
  * A frame transaction's expiry deadline does not count here; it does for the room frame transactions have among
  * themselves (`FramePoolAdmission.evictionOrder`).
  *
  * None ranks above an earlier nonce of its sender, which has to be included first. So the lowest of a sender is always
  * its last, and an eviction leaves no nonce gap. Between senders that rank the same, the one the pool took a
  * transaction of last gives way.
  *
  * Plain mutable state, owned by the pool actor. A sender is ranked again only when a transaction of it came or left,
  * its account was read, or the base fee moved, and only once the pool is full.
  *
  * @param pooledFrom
  *   a sender's pooled transactions, as [[PoolSenderIndex]] has them
  * @param funds
  *   a sender's account as last read
  * @param readsState
  *   whether accounts are read at all. If so, one not read yet ranks as one that cannot pay; if not, a sender's lowest
  *   nonce counts as its next and its balance as enough
  * @param limit
  *   how many slots of [[PoolRanking.SlotSize]] bytes the pool is to hold, a transaction taking as many as it fills
  */
final private[transactions] class PoolRanking(
    pooledFrom: Address => Seq[(ByteString, Transaction)],
    funds: Address => Option[BlobEviction.Funds],
    readsState: Boolean,
    limit: Int
):
  import PoolRanking.*

  /** The ranked transactions, in the order they came. */
  private val arrivals = mutable.HashMap.empty[ByteString, Arrival]
  private var arrived = 0L
  private var taken = 0

  private var baseFee = BigInt(0)
  private val senders = mutable.HashMap.empty[Address, Vector[Ranked]]

  /** The last of each in [[senders]], the one to leave next first. */
  private val lasts = mutable.TreeSet.empty[Ranked](using givesWayFirst)

  /** The transactions submitted here that rank before the others, in at most [[localShare]] slots. */
  private val favoured = mutable.HashSet.empty[ByteString]
  private val localShare = limit / 2

  /** The senders to rank again before [[lasts]] is read. */
  private val stale = mutable.HashSet.empty[Address]

  /** The slots that the ranked transactions take: all the pool holds but the blob transactions. */
  def size: Int = taken

  /** The network form's length of the pooled transaction `hash`, if it is ranked. */
  def bytesOf(hash: ByteString): Option[Int] = arrivals.get(hash).map(_.bytes)

  private def slotsOf(hash: ByteString): Int = arrivals.get(hash).fold(0)(_.slots)
  private def favouredSlots(without: ByteString => Boolean): Int =
    favoured.iterator.filterNot(without).map(slotsOf).sum

  /** `hash`, of `bytes` in its network form, was put in the pool, `local` if it was submitted here. One put again keeps
    * its place.
    */
  def add(sender: Address, hash: ByteString, bytes: => Int, local: Boolean): Unit =
    val isNew = !arrivals.contains(hash)
    if isNew then
      arrived += 1
      val arrival = Arrival(arrived, bytes)
      arrivals += hash -> arrival
      taken += arrival.slots
    val newlyFavoured = local && !favoured(hash) && favouredSlots(_ => false) + slotsOf(hash) <= localShare
    if newlyFavoured then favoured += hash
    if isNew || newlyFavoured then changed(sender)

  /** `hash` left the pool, and what [[pooledFrom]] reads. */
  def remove(sender: Address, hash: ByteString): Unit =
    arrivals.remove(hash).foreach { arrival =>
      taken -= arrival.slots
      favoured -= hash
      changed(sender)
    }

  /** `sender`'s account was read. */
  def accountRead(sender: Address): Unit = if senders.contains(sender) then changed(sender)

  private def changed(sender: Address): Unit =
    senders.remove(sender).foreach(own => lasts -= own.last)
    if pooledFrom(sender).exists((hash, _) => arrivals.contains(hash)) then stale += sender
    else stale -= sender

  /** The pooled transactions to evict for `tx` (hash `hash`, `bytes` in its network form, `local` if submitted here),
    * in order, each of which ranks lower; none if `tx` itself would be one of them. Changes nothing.
    *
    * @param account
    *   `sender`'s account as just read, if it was: a sender with nothing pooled has none kept
    * @param leaving
    *   those that leave for it already, by sender. The one at its own sender and nonce, which it replaces, is not among
    *   them and not counted either.
    * @param nextBaseFee
    *   read only if the pool is full
    */
  def roomFor(
      sender: Address,
      hash: ByteString,
      tx: Transaction,
      bytes: Int,
      local: Boolean,
      account: Option[BlobEviction.Funds],
      leaving: Map[Address, Set[ByteString]],
      nextBaseFee: => BigInt
  ): Option[Vector[ByteString]] =
    def staying(from: Address) =
      pooled(from).filterNot((h, t, _) =>
        leaving.get(from).exists(_(h)) || h == hash || (from == sender && t.nonce == tx.nonce)
      )
    val changes = (leaving.keySet + sender).iterator.map(from => from -> staying(from)).toMap
    val gone = changes.keysIterator.flatMap(from => pooled(from).map(_._1)).toSet -- changes.values.flatten.map(_._1)
    val over = size - gone.iterator.map(slotsOf).sum + slotsFor(bytes) - limit
    if over <= 0 then Some(Vector.empty)
    else
      settle(nextBaseFee)
      val favours = local && favouredSlots(without = gone) + slotsFor(bytes) <= localShare
      val out = evict(
        over,
        h => if h == hash then slotsFor(bytes) else slotsOf(h),
        changes.map { (from, left) =>
          from -> (
            if from == sender then
              ranked(
                from,
                left :+ (hash, tx, Long.MaxValue),
                account.orElse(funds(from)),
                h => favoured(h) || (favours && h == hash)
              )
            else ranked(from, left, funds(from), favoured)
          )
        }
      )
      Option.unless(out.contains(hash))(out)

  /** The transactions to evict for the pool to hold no more than [[limit]], in order. */
  def past(nextBaseFee: => BigInt): Vector[ByteString] =
    if size <= limit then Vector.empty
    else
      settle(nextBaseFee)
      evict(size - limit, slotsOf, Map.empty)

  /** Whether `tx` (hash `hash`) waits for an earlier nonce of `sender`'s, and [[GappedSlots]] of its pooled ones do
    * already. False for a sender whose account was not read.
    */
  def gappedPast(sender: Address, hash: ByteString, tx: Transaction): Boolean =
    funds(sender).exists { account =>
      val others = pooled(sender).collect { case (h, t, _) if h != hash && t.nonce != tx.nonce => t.nonce }.toSet
      others.sizeIs >= GappedSlots && {
        val next = Iterator.iterate(account.nonce)(_ + 1).dropWhile(others).next()
        tx.nonce > next && others.count(_ > next) >= GappedSlots
      }
    }

  private def pooled(sender: Address): Seq[(ByteString, Transaction, Long)] =
    pooledFrom(sender).flatMap((hash, tx) => arrivals.get(hash).map(arrival => (hash, tx, arrival.at)))

  private def settle(nextBaseFee: BigInt): Unit =
    if nextBaseFee != baseFee then
      baseFee = nextBaseFee
      stale ++= senders.keysIterator
      senders.clear()
      lasts.clear()
    stale.foreach { sender =>
      val own = ranked(sender, pooled(sender), funds(sender), favoured)
      if own.nonEmpty then
        senders += sender -> own
        lasts += own.last
    }
    stale.clear()

  /** The lowest that take `over` slots or more, with the senders of `instead` as they are there. */
  private def evict(
      over: Int,
      slots: ByteString => Int,
      instead: Map[Address, Vector[Ranked]]
  ): Vector[ByteString] =
    val others = lasts.iterator.filterNot(r => instead.contains(r.sender)).buffered
    val opened = mutable.PriorityQueue.from(instead.valuesIterator.filter(_.nonEmpty))(using
      Ordering.by((own: Vector[Ranked]) => own.last)(using givesWayFirst).reverse
    )
    val out = Vector.newBuilder[ByteString]
    var left = over
    while left > 0 && (others.hasNext || opened.nonEmpty) do
      val own =
        if opened.isEmpty || (others.hasNext && givesWayFirst.lt(others.head, opened.head.last)) then
          senders(others.next().sender)
        else opened.dequeue()
      out += own.last.hash
      left -= slots(own.last.hash)
      if own.sizeIs > 1 then opened.enqueue(own.init)
    out.result()

  private def ranked(
      sender: Address,
      own: Seq[(ByteString, Transaction, Long)],
      account: Option[BlobEviction.Funds],
      favours: ByteString => Boolean
  ): Vector[Ranked] =
    val inOrder = own.sortBy((_, tx, arrival) => (tx.nonce, arrival))
    var next = account.map(_.nonce).orElse(inOrder.headOption.map(_._2.nonce)).getOrElse(BigInt(0))
    var cost = BigInt(0)
    var newest = Long.MinValue
    var lowest = Option.empty[Rank]
    inOrder.iterator.zipWithIndex.map { case ((hash, tx, arrival), i) =>
      val spent = account.exists(tx.nonce < _.nonce)
      // a frame transaction is paid for by its payer, whose account its own rules read
      if !spent && !tx.isInstanceOf[FrameTransaction] then cost += TxAdmission.upfrontCost(tx)
      val includable =
        !spent && tx.nonce <= next && account.map(_.balance >= cost).getOrElse(!readsState)
      val rank = Rank(
        local = includable && favours(hash),
        includable = includable,
        withinSlots = i < SenderSlots,
        short = stepsShort(tx),
        tip = TxAdmission.tipCap(tx).min(TxAdmission.feeCap(tx) - baseFee),
        feeCap = TxAdmission.feeCap(tx)
      )
      next = next.max(tx.nonce + 1)
      newest = newest.max(arrival)
      val capped = lowest.fold(rank)(summon[Ordering[Rank]].min(_, rank))
      if !spent then lowest = Some(capped) // a used nonce holds none after it back
      Ranked(sender, hash, capped, newest)
    }.toVector

  private def stepsShort(tx: Transaction): Int = tx match
    case ft: FrameTransaction =>
      BlobEviction.stepsShort(ft.maxFee, FrameTransaction.requiredMaxFee(ft, baseFee, 0))
    case _ => BlobEviction.stepsShort(TxAdmission.feeCap(tx), baseFee)

private[transactions] object PoolRanking:

  /** go-ethereum's `txSlotSize`. */
  val SlotSize: Int = 32 * 1024

  def slotsFor(bytes: Int): Int = (bytes + SlotSize - 1) / SlotSize

  /** A transaction's place in the order they came, and its length. */
  final private case class Arrival(at: Long, bytes: Int):
    def slots: Int = slotsFor(bytes)

  /** How many of a sender's transactions rank with everyone's: go-ethereum's `AccountSlots`. */
  val SenderSlots: Int = 16

  /** How many of a sender's transactions from peers may wait for an earlier nonce: go-ethereum's `AccountQueue`. */
  val GappedSlots: Int = 64

  /** Greater is better. */
  final private case class Rank(
      local: Boolean,
      includable: Boolean,
      withinSlots: Boolean,
      short: Int,
      tip: BigInt,
      feeCap: BigInt
  )

  private given Ordering[Rank] =
    Ordering.by((r: Rank) => (r.local, r.includable, r.withinSlots, -r.short, r.tip, r.feeCap))

  /** `newest`: the latest arrival among the sender's transactions up to this one, which no other sender has. */
  final private case class Ranked(sender: Address, hash: ByteString, rank: Rank, newest: Long)

  private val givesWayFirst: Ordering[Ranked] =
    Ordering.by((r: Ranked) => r.rank).orElse(Ordering.by((r: Ranked) => r.newest).reverse)
