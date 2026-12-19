package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection

/** EIP-8151 @ 78597b80 "Public Mempool", "Pending Transaction Limit" (spec 033 T007 slice P7): how many pending frame
  * transactions may depend on one recovered address, so that "one code adoption cannot invalidate an unbounded number
  * of transactions". Public-mempool policy, not consensus.
  *
  * What the EIP fixes, and how it is read here:
  *   - "The limit is split in two by the digest passed to `ecRecover`": a recovery over the transaction's canonical
  *     signature hash (`compute_sig_hash(tx)`) "counts against a reserved share; recoveries over other digests cannot
  *     use it", and "a recovery over any other digest counts against a separate, smaller share". The shares are
  *     separate tallies, so neither can take the other's room: only the key holder can make a sig-hash recovery, and
  *     anyone who knows a public key can make an other-digest one.
  *   - "Recoveries in a `pay` frame are made by the paymaster's own code. They are counted apart from recoveries in
  *     other frames, with the same split, and within each share they count once per paymaster, not once per
  *     transaction." Read as: two more tallies per address (`pay` sig-hash, `pay` other-digest), under the same two
  *     limits, whose units are paymasters, not transactions. While no canonical paymaster is recognised (slice P9), a
  *     paymaster with code holds at most one pending transaction (`MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER`), so
  *     a paymaster and a transaction are one unit each.
  *   - "When this share is full, nodes may keep the transactions with the highest fees": taken for the other-digest
  *     share, at admission and at a new head. A newcomer that outranks the lowest unit of a full other-digest tally
  *     (the EIP-8141 eviction order: nearest expiry, then lowest effective tip) evicts it; one that does not is
  *     refused. A full sig-hash tally refuses the newcomer: only the key holder fills it, by signing.
  *   - `tx.sender` is no signer ("Signer Dependencies"); the simulation records none for it.
  *
  * The numbers are not in the EIP, and go-ethereum's framepool at hegota-devnet-0 @ 94a7e8fa has no such limit (it
  * tracks the recovered address as a plain code dependency, `simulate.go` `codeReads`, and no per-signer count). They
  * are [[FrameSignerConfig]]'s: FUKUII POLICY, accepted by the owner (2026-12-12).
  */
object FrameSignerLimit:

  /** Which share a recovery counts against. */
  enum Share(val label: String):
    case SigHash extends Share("signature-hash")
    case OtherDigest extends Share("other-digest")

  /** One way a pending transaction depends on a recovered address: the share, and the paymaster whose `pay` frame made
    * the recovery (`None` for a recovery in any other frame of the prefix).
    */
  final case class SignerUse(signer: Address, share: Share, paymaster: Option[Address])

  /** The signer uses of a transaction whose prefix `prefix` passed the simulation that recorded `deps`. */
  def uses(deps: FramePrefixSimulator.Dependencies, prefix: FramePoolAdmission.Prefix): Set[SignerUse] =
    deps.signerReads.map { r =>
      SignerUse(
        r.signer,
        if r.overSigHash then Share.SigHash else Share.OtherDigest,
        Option.when(prefix.payFrame.contains(r.frame))(prefix.payer)
      )
    }

  /** A pooled transaction as the limit sees it. */
  final case class Pooled(hash: ByteString, sender: Address, uses: Set[SignerUse], tx: FrameTransaction)

  /** A tally: one share of one address, for `pay` frames or for the others. */
  final private case class Tally(signer: Address, share: Share, pay: Boolean)

  private def tally(u: SignerUse): Tally = Tally(u.signer, u.share, u.paymaster.isDefined)

  /** What a use counts once per: its paymaster's address in a `pay` tally, the transaction's hash otherwise. */
  private def unit(hash: ByteString, u: SignerUse): ByteString = u.paymaster.fold(hash)(_.bytes)

  private def limit(share: Share, config: FrameSignerConfig): Int =
    share match
      case Share.SigHash     => config.sigHashShare
      case Share.OtherDigest => config.otherDigestShare

  private def refusal(t: Tally, config: FrameSignerConfig): Rejection =
    Rejection.FrameSignerCap(
      t.signer,
      if t.pay then s"pay-frame ${t.share.label}" else t.share.label,
      limit(t.share, config)
    )

  /** Lowest first, as [[FramePoolAdmission.evictionOrder]]: is `a` strictly below `b`. */
  private def below(a: (BigInt, BigInt), b: (BigInt, BigInt)): Boolean =
    a._1 < b._1 || (a._1 == b._1 && a._2 < b._2)

  /** The limit for a transaction `hash` from `sender` with `uses`, against `pooled` (the pooled frame transactions; the
    * sender's own pooled one, which it replaces, is not counted). `Right` holds the pooled ones to evict for it, each
    * with the tally it gives room in: a full other-digest tally gives up its lowest unit when the newcomer outranks it.
    */
  def admission(
      hash: ByteString,
      sender: Address,
      uses: Set[SignerUse],
      tx: FrameTransaction,
      pooled: Seq[Pooled],
      baseFee: BigInt,
      config: FrameSignerConfig
  ): Either[Rejection, Seq[(ByteString, Rejection)]] =
    if uses.isEmpty then Right(Nil)
    else
      val others = pooled.filter(p => p.sender != sender && p.hash != hash)
      lazy val rank = FramePoolAdmission.evictionRank(tx, baseFee)
      lazy val ranks: Map[ByteString, (BigInt, BigInt)] =
        others.iterator.map(p => p.hash -> FramePoolAdmission.evictionRank(p.tx, baseFee)).toMap
      // tallies in a fixed order, so that the victims chosen are the same on every call
      val needed = uses.toSeq.map(u => tally(u) -> unit(hash, u)).distinct.sortBy { case (t, _) =>
        (t.signer.toUnprefixedString, t.share.ordinal, t.pay)
      }
      needed.foldLeft[Either[Rejection, Seq[(ByteString, Rejection)]]](Right(Nil)) {
        case (Left(r), _)             => Left(r)
        case (Right(victims), (t, u)) =>
          // the units this tally holds, by unit, with the pooled transactions in each; victims chosen so far are gone
          val held: Map[ByteString, Seq[Pooled]] = others
            .filterNot(p => victims.exists(_._1 == p.hash))
            .flatMap(p => p.uses.iterator.filter(tally(_) == t).map(x => unit(p.hash, x) -> p).toSeq.distinct)
            .groupMap(_._1)(_._2)
          if held.contains(u) || held.size < limit(t.share, config) then Right(victims)
          else if t.share == Share.SigHash then Left(refusal(t, config))
          else
            // a unit ranks as its highest transaction: evicting it frees the tally only if all of them go
            val lowest = held.toSeq.minBy { case (k, txs) =>
              val r = txs.map(p => ranks(p.hash)).reduce((a, b) => if below(a, b) then b else a)
              (r._1, r._2, BigInt(1, k.toArray))
            }
            val evict = lowest._2
            if evict.forall(p => below(ranks(p.hash), rank)) then
              Right(victims ++ evict.map(_.hash -> refusal(t, config)))
            else Left(refusal(t, config))
      }

  /** At a new head: the pooled frame transactions, highest in the EIP-8141 eviction order first, keep their room while
    * every tally they count against has room for them; the rest are returned to evict, each with the tally it overran.
    * A transaction already counted under the same unit (a second transaction of the same paymaster) takes no new room.
    *
    * On equal rank, a transaction that held every use it has now before this head (`before`: the uses the pool counted
    * until now) goes ahead of one that gained a use by re-simulation, and only then the hash decides. Admission already
    * makes a newcomer strictly outrank; without this, a transaction that gains a use at a head could displace an
    * equal-ranked incumbent by grinding its own hash.
    */
  def overflow(
      pooled: Seq[Pooled],
      baseFee: BigInt,
      config: FrameSignerConfig,
      before: Map[ByteString, Set[SignerUse]] = Map.empty
  ): Seq[(ByteString, Rejection)] =
    val highestFirst = pooled
      .map(p => (p, FramePoolAdmission.evictionRank(p.tx, baseFee), before.get(p.hash).exists(p.uses.subsetOf)))
      .sortWith { case ((a, ra, heldA), (b, rb, heldB)) =>
        if ra != rb then below(rb, ra)
        else if heldA != heldB then heldA
        else java.util.Arrays.compareUnsigned(a.hash.toArray, b.hash.toArray) > 0
      }
      .map(_._1)
    val held = scala.collection.mutable.Map.empty[Tally, Set[ByteString]]
    highestFirst.flatMap { p =>
      val needed = p.uses.toSeq.map(u => tally(u) -> unit(p.hash, u)).distinct
      needed.find { case (t, u) =>
        val units = held.getOrElse(t, Set.empty)
        !units.contains(u) && units.size >= limit(t.share, config)
      } match
        case Some((t, _)) => Some(p.hash -> refusal(t, config))
        case None =>
          needed.foreach { case (t, u) => held.update(t, held.getOrElse(t, Set.empty) + u) }
          None
    }

/** The pool's numbers for [[FrameSignerLimit]]: `txPool.frame-signers` in the configuration. EIP-8151 @ 78597b80
  * "Pending Transaction Limit" makes the split a MUST and gives no numbers, and go-ethereum's framepool at
  * hegota-devnet-0 @ 94a7e8fa has none, so both are FUKUII POLICY, accepted by the owner (2026-12-12) (spec 033 T007
  * P7; research.md, "The EIP-8151 signer limit as built").
  *
  * @param sigHashShare
  *   the most pending transactions (in a `pay` tally: paymasters) whose prefix recovers one address over its own
  *   canonical signature hash. 16: a key that co-signs for several accounts (a guardian, a 2-of-2 service) keeps that
  *   many in flight. The shares bound one address: a class change of it re-simulates up to 16 + 4 + 16 + 4 = 40
  *   prefixes (four tallies), each within `MAX_VERIFY_GAS`, on the pool actor; across addresses only the pool's
  *   capacity bounds a head (research.md, "What a class change costs"; B-858)
  * @param otherDigestShare
  *   the same for a recovery over any other digest, which anyone holding the key's public key can make. 4: smaller, as
  *   the EIP requires, since a stranger can fill it; above it a newcomer must outrank the lowest it displaces
  */
final case class FrameSignerConfig(sigHashShare: Int, otherDigestShare: Int):
  require(sigHashShare >= 1, "frame-signers.sig-hash-share must be at least 1")
  require(otherDigestShare >= 1, "frame-signers.other-digest-share must be at least 1")
  require(
    otherDigestShare < sigHashShare,
    "frame-signers.other-digest-share must be smaller than sig-hash-share (EIP-8151: a separate, smaller share)"
  )

object FrameSignerConfig:

  val Default: FrameSignerConfig = FrameSignerConfig(sigHashShare = 16, otherDigestShare = 4)

  /** `txPool.frame-signers`, each key optional: a key left out takes its [[Default]]. */
  def apply(txPool: com.typesafe.config.Config): FrameSignerConfig =
    if !txPool.hasPath("frame-signers") then Default
    else
      val c = txPool.getConfig("frame-signers")
      def int(key: String, default: Int) = if c.hasPath(key) then c.getInt(key) else default
      FrameSignerConfig(
        sigHashShare = int("sig-hash-share", Default.sigHashShare),
        otherDigestShare = int("other-digest-share", Default.otherDigestShare)
      )
