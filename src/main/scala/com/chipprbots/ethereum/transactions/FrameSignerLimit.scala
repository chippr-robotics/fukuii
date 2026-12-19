package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection

/** EIP-8151 "Public Mempool", "Pending Transaction Limit" (spec 033 T007 slice P7, simplified by EIPs#12967,
  * ethereum/EIPs a6ff8bb46c): how many pending frame transactions may depend on one recovered address, so that "one
  * code adoption cannot invalidate an unbounded number of transactions". Public-mempool policy, not consensus.
  *
  * The EIP now says exactly: "A node should limit how many pending transactions may depend on any one recovered
  * address, so that one code adoption cannot invalidate an unbounded number of transactions. When the limit is full,
  * nodes may keep the transactions with the highest fees to prevent low-fee transactions from filling the limit for
  * that address." Read here as:
  *   - one tally per recovered address, counted in transactions (no split by the digest `ecRecover` was given, and no
  *     separate tally for a `pay` frame's recoveries: EIPs#12967 dropped both, and with them the canonical paymaster
  *     signer rule);
  *   - a full tally takes a newcomer only if it outranks the lowest transaction in it (the EIP-8141 eviction order:
  *     nearest expiry, then lowest effective tip), which that transaction then gives up; otherwise the newcomer is
  *     refused;
  *   - `tx.sender` is no signer ("Signer Dependencies"); the simulation records none for it.
  *
  * The number is not in the EIP, and go-ethereum's framepool at hegota-devnet-0 @ 94a7e8fa has no such limit (it tracks
  * the recovered address as a plain code dependency, `simulate.go` `codeReads`, and no per-signer count). It is
  * [[FrameSignerConfig]]'s: FUKUII POLICY.
  */
object FrameSignerLimit:

  /** The addresses a pending transaction depends on as signers: those whose raw code its prefix's `ecRecover` calls
    * read, `tx.sender` excepted, as the simulation that recorded `deps` saw them.
    */
  def uses(deps: FramePrefixSimulator.Dependencies): Set[Address] = deps.signers.keySet

  /** A pooled transaction as the limit sees it. */
  final case class Pooled(hash: ByteString, sender: Address, signers: Set[Address], tx: FrameTransaction)

  private def refusal(signer: Address, config: FrameSignerConfig): Rejection =
    Rejection.FrameSignerCap(signer, config.limit)

  /** Lowest first, as [[FramePoolAdmission.evictionOrder]]: is `a` strictly below `b`. */
  private def below(a: (BigInt, BigInt), b: (BigInt, BigInt)): Boolean =
    a._1 < b._1 || (a._1 == b._1 && a._2 < b._2)

  /** The limit for a transaction `hash` from `sender` with `signers`, against `pooled` (the pooled frame transactions;
    * the sender's own pooled one, which it replaces, is not counted). `Right` holds the pooled ones to evict for it,
    * each with the refusal it is evicted for: a full tally gives up its lowest transaction when the newcomer outranks
    * it.
    */
  def admission(
      hash: ByteString,
      sender: Address,
      signers: Set[Address],
      tx: FrameTransaction,
      pooled: Seq[Pooled],
      baseFee: BigInt,
      config: FrameSignerConfig
  ): Either[Rejection, Seq[(ByteString, Rejection)]] =
    if signers.isEmpty then Right(Nil)
    else
      val others = pooled.filter(p => p.sender != sender && p.hash != hash)
      lazy val rank = FramePoolAdmission.evictionRank(tx, baseFee)
      lazy val ranks: Map[ByteString, (BigInt, BigInt)] =
        others.iterator.map(p => p.hash -> FramePoolAdmission.evictionRank(p.tx, baseFee)).toMap
      // addresses in a fixed order, so that the victims chosen are the same on every call
      signers.toSeq.sortBy(_.toUnprefixedString).foldLeft[Either[Rejection, Seq[(ByteString, Rejection)]]](Right(Nil)) {
        case (Left(r), _)             => Left(r)
        case (Right(victims), signer) =>
          // the transactions this tally holds; victims chosen so far are gone
          val held = others.filter(p => p.signers.contains(signer) && !victims.exists(_._1 == p.hash))
          if held.size < config.limit then Right(victims)
          else
            val lowest = held.minBy(p => (ranks(p.hash)._1, ranks(p.hash)._2, BigInt(1, p.hash.toArray)))
            if below(ranks(lowest.hash), rank) then Right(victims :+ (lowest.hash -> refusal(signer, config)))
            else Left(refusal(signer, config))
      }

  /** At a new head: the pooled frame transactions, highest in the EIP-8141 eviction order first, keep their room while
    * every address they depend on has room for them; the rest are returned to evict, each with the address it overran.
    *
    * On equal rank, a transaction that held every signer it has now before this head (`before`: the signers the pool
    * counted until now) goes ahead of one that gained a signer by re-simulation, and only then the hash decides.
    * Admission already makes a newcomer strictly outrank; without this, a transaction that gains a signer at a head
    * could displace an equal-ranked incumbent by grinding its own hash.
    */
  def overflow(
      pooled: Seq[Pooled],
      baseFee: BigInt,
      config: FrameSignerConfig,
      before: Map[ByteString, Set[Address]] = Map.empty
  ): Seq[(ByteString, Rejection)] =
    val highestFirst = pooled
      .map(p => (p, FramePoolAdmission.evictionRank(p.tx, baseFee), before.get(p.hash).exists(p.signers.subsetOf)))
      .sortWith { case ((a, ra, heldA), (b, rb, heldB)) =>
        if ra != rb then below(rb, ra)
        else if heldA != heldB then heldA
        else java.util.Arrays.compareUnsigned(a.hash.toArray, b.hash.toArray) > 0
      }
      .map(_._1)
    val held = scala.collection.mutable.Map.empty[Address, Int]
    highestFirst.flatMap { p =>
      val ordered = p.signers.toSeq.sortBy(_.toUnprefixedString)
      ordered.find(a => held.getOrElse(a, 0) >= config.limit) match
        case Some(a) => Some(p.hash -> refusal(a, config))
        case None =>
          ordered.foreach(a => held.update(a, held.getOrElse(a, 0) + 1))
          None
    }

/** The pool's number for [[FrameSignerLimit]]: `txPool.frame-signers.limit` in the configuration. EIP-8151 "Pending
  * Transaction Limit" says a node "should limit" and gives no number, and go-ethereum's framepool at hegota-devnet-0 @
  * 94a7e8fa has none, so it is FUKUII POLICY (spec 033 T007 P7; research.md, "The EIP-8151 signer limit as built").
  *
  * @param limit
  *   the most pending transactions whose prefix recovers one address. 16 (the former reserved share): a key that
  *   co-signs for several accounts (a guardian, a 2-of-2 service) keeps that many in flight. It bounds one address: a
  *   class change of it re-simulates up to 16 prefixes, each within `MAX_VERIFY_GAS`, on the pool actor; across
  *   addresses only the pool's capacity bounds a head (research.md, "What a class change costs"; B-858). Anyone who
  *   holds one signature of a key can fill it, so a newcomer into a full tally must outrank the lowest it displaces
  */
final case class FrameSignerConfig(limit: Int):
  require(limit >= 1, "frame-signers.limit must be at least 1")

object FrameSignerConfig:

  val Default: FrameSignerConfig = FrameSignerConfig(limit = 16)

  /** `txPool.frame-signers`, the key optional: a key left out takes its [[Default]]. */
  def apply(txPool: com.typesafe.config.Config): FrameSignerConfig =
    if !txPool.hasPath("frame-signers.limit") then Default
    else FrameSignerConfig(txPool.getInt("frame-signers.limit"))
