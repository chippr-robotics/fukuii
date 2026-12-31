package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.Transaction

/** Which blob transactions leave the pool when their sidecars are past the byte budget (B-1281): the ones least likely
  * to be in the next block, FUKUII POLICY after go-ethereum's blobpool.
  *
  * A transaction ranks, best first:
  *   1. one the chain can include, nonce after nonce from its sender's account, within the sender's balance;
  *   1. the fewest fee steps short of payable ([[stepsShort]]);
  *   1. the higher tip, then the higher blob fee cap, then the higher fee cap.
  *
  * None ranks above an earlier nonce of its sender, which has to be included first. So the lowest of a sender is always
  * its last, and no sender is left with a nonce gap. Between senders that rank the same, the one the pool took a
  * transaction of last gives way.
  */
object BlobEviction:

  /** The base fee and the blob base fee of the block after the head. */
  final case class Fees(base: BigInt, blob: BigInt)

  /** A sender's account at the head. */
  final case class Funds(nonce: BigInt, balance: BigInt)

  /** A pooled transaction with a sidecar of `bytes`. The later it came, the higher its `arrival`. */
  final case class Entry(hash: ByteString, sender: Address, tx: Transaction, bytes: Long, arrival: Long)

  /** The transactions of `entries` to evict, in order, until the rest is within `budget` bytes.
    *
    * @param fees
    *   none where there is no head to read: every fee counts as payable
    * @param funds
    *   none for a sender whose account was not read: its lowest nonce here counts as the next, its balance as enough
    */
  def toFit(
      entries: Seq[Entry],
      budget: Long,
      fees: => Option[Fees],
      funds: Address => Option[Funds]
  ): Seq[Entry] =
    var bytes = entries.iterator.map(_.bytes).sum
    if bytes <= budget then Nil
    else
      val at = fees
      val senders = mutable.PriorityQueue.from(
        entries.groupBy(_.sender).map((sender, own) => ranked(own, at, funds(sender)))
      )(using givesWayFirst)
      val evicted = Seq.newBuilder[Entry]
      while bytes > budget && senders.nonEmpty do
        val own = senders.dequeue()
        evicted += own.last.entry
        bytes -= own.last.entry.bytes
        if own.sizeIs > 1 then senders.enqueue(own.init)
      evicted.result()

  /** Greater is better. */
  final private case class Rank(includable: Boolean, short: Int, tip: BigInt, blobFeeCap: BigInt, feeCap: BigInt)

  private given Ordering[Rank] =
    Ordering.by((r: Rank) => (r.includable, -r.short, r.tip, r.blobFeeCap, r.feeCap))

  /** `newest`: the latest arrival among the sender's transactions up to this one. */
  final private case class Ranked(entry: Entry, rank: Rank, newest: Long)

  /** The greatest is dequeued first: the sender whose last transaction ranks lowest, then the newest. */
  private val givesWayFirst: Ordering[Vector[Ranked]] =
    Ordering.by((own: Vector[Ranked]) => own.last.rank).reverse.orElseBy(_.last.newest)

  private def ranked(own: Seq[Entry], fees: Option[Fees], funds: Option[Funds]): Vector[Ranked] =
    val inOrder = own.sortBy(e => (e.tx.nonce, e.arrival))
    var next = funds.fold(inOrder.head.tx.nonce)(_.nonce)
    var cost = BigInt(0)
    var newest = Long.MinValue
    var lowest = Option.empty[Rank]
    inOrder.iterator.map { e =>
      val spent = funds.exists(e.tx.nonce < _.nonce)
      if !spent then cost += TxAdmission.upfrontCost(e.tx)
      val rank = Rank(
        includable = !spent && e.tx.nonce <= next && funds.forall(_.balance >= cost),
        short = fees.fold(0)(stepsShortOf(e.tx, _)),
        tip = TxAdmission.tipCap(e.tx),
        blobFeeCap = blobFeeCap(e.tx),
        feeCap = TxAdmission.feeCap(e.tx)
      )
      next = next.max(e.tx.nonce + 1)
      newest = newest.max(e.arrival)
      val capped = lowest.fold(rank)(summon[Ordering[Rank]].min(_, rank))
      if !spent then lowest = Some(capped) // a used nonce holds none after it back
      Ranked(e, capped, newest)
    }.toVector

  private def blobFeeCap(tx: Transaction): BigInt = tx match
    case bt: BlobTransaction  => bt.maxFeePerBlobGas
    case ft: FrameTransaction => TxAdmission.feeCap(ft) // one budget pays for both (EIP-8141)
    case _                    => BigInt(0)

  private def stepsShortOf(tx: Transaction, fees: Fees): Int = tx match
    case ft: FrameTransaction => stepsShort(ft.maxFee, FrameTransaction.requiredMaxFee(ft, fees.base, fees.blob))
    case _ => stepsShort(TxAdmission.feeCap(tx), fees.base).max(stepsShort(blobFeeCap(tx), fees.blob))

  /** How far `cap` is from paying `fee`: 0 when it pays, else the number of bits in how many times the fee has to fall
    * by an eighth, about a block's largest change. Caps about as far away count the same, so that the tip decides.
    */
  private[transactions] def stepsShort(cap: BigInt, fee: BigInt): Int =
    if cap >= fee then 0
    else
      val blocks = math.ceil(math.log(fee.toDouble / cap.max(1).toDouble) / math.log(1.125)).toInt.max(1)
      Integer.SIZE - Integer.numberOfLeadingZeros(blocks)
