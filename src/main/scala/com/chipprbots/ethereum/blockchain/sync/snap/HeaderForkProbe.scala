package com.chipprbots.ethereum.blockchain.sync.snap

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.Peer

/** One peer's chain, looked at next to the downloaded one (B-1166), on a chain that is chosen by weight (proof of work,
  * [[HeaderChainCheck.choosesByWeight]]).
  *
  * The header download takes its tip from one peer. A sealed header that is not canonical (an uncle, the end of a short
  * fork) passes every check there is on one header, and once it is the tip no canonical header names it as its parent.
  * So a response that does not follow the tip does not say whose chain is the wrong one. The peer is asked for the
  * headers from [[HeaderForkProbe.Depths]] below the tip, deeper each time, until its run joins the downloaded chain;
  * from there its headers are validated, '''every''' seal included, until they weigh more than the downloaded chain, or
  * the peer has no more. The heavier chain is kept.
  *
  * Peers are not counted: identities cost nothing, and enough of them could walk the tip back to genesis. To move the
  * tip this way takes more proof of work than the stored branch has, and one honest peer is enough to do it.
  *
  * @param peer
  *   the only peer this probe asks. Each peer has its own probe, so that none can hold up another's
  * @param tip
  *   the downloaded chain's tip when the probe began: the depths are counted from it
  * @param depthIndex
  *   which of [[HeaderForkProbe.Depths]] is being asked for
  * @param next
  *   the first block of the next request
  * @param branch
  *   the peer's validated headers above the block where its chain joins the downloaded one, once it has
  * @param ofTheTarget
  *   true when the probe checks the header at the target (the SNAP pivot) rather than an unlinked response: it then
  *   goes on to [[HeaderForkProbe.TargetConfirmations]] blocks above the target before it decides
  * @param spentMs
  *   how long the peer has taken over its answers so far. A probe is limited by this ([[HeaderForkProbe.expired]]) and
  *   not by the time since it began: with many probes a peer may wait for its turn, which is not its doing
  * @param requests
  *   how many requests it has been sent
  */
final private[snap] case class HeaderForkProbe(
    peer: Peer,
    tip: BlockHeader,
    depthIndex: Int,
    next: BigInt,
    branch: Option[HeaderForkProbe.Branch],
    ofTheTarget: Boolean,
    spentMs: Long = 0L,
    requests: Int = 0
):
  /** The same probe one step deeper, or None when it is at the deepest. */
  def deeper: Option[HeaderForkProbe] =
    val index = depthIndex + 1
    Option.when(index < HeaderForkProbe.Depths.size && next > 1)(
      copy(depthIndex = index, next = HeaderForkProbe.startAt(tip, index))
    )

  /** The same probe from its first depth again, against `tip`: the peer's chain has changed. What it has used up of its
    * limits stays used.
    */
  def again: HeaderForkProbe =
    copy(depthIndex = 0, next = HeaderForkProbe.startAt(tip, 0), branch = None)

  /** Whether the peer has used up its time, a shorter one until its run has joined the downloaded chain, or its
    * requests.
    */
  def expired: Boolean =
    requests >= HeaderForkProbe.MaxRequests ||
      spentMs >= (if branch.isEmpty then HeaderForkProbe.JoinLimitMs else HeaderForkProbe.LimitMs)

private[snap] object HeaderForkProbe:

  /** How long a peer may take over the answers in which its run has to join the downloaded chain, and over all of them.
    * A peer that answers at all has a request timeout of seconds, so an honest one uses a fraction of this.
    */
  val JoinLimitMs: Long = 60_000L
  val LimitMs: Long = 180_000L

  /** The most requests to one peer: enough for the deepest fork from a server that sends 64 headers at a time. */
  val MaxRequests: Int = 300

  /** How far below the tip each request of a probe begins, until the peer's run joins the downloaded chain. The last
    * covers ETC mainnet's reorganisations of 2020 (several thousand blocks), whose headers are public and sealed.
    */
  val Depths: Vector[Int] = Vector(16, 128, 1024, 4096, 16384)

  /** How many sealed blocks above the target a peer has to show before its chain decides the header at the target. */
  val TargetConfirmations: Int = 16

  /** The peer's headers above `forkPoint`, the highest block it shares with the downloaded chain: validated, with the
    * chain weight at `tip`, the last of them (the fork point when there is none).
    */
  final case class Branch(
      forkPoint: BlockHeader,
      headers: Vector[BlockHeader],
      tip: BlockHeader,
      weight: ChainWeight
  )

  def begin(peer: Peer, tip: BlockHeader, ofTheTarget: Boolean): HeaderForkProbe =
    HeaderForkProbe(peer, tip, 0, startAt(tip, 0), None, ofTheTarget)

  private def startAt(tip: BlockHeader, index: Int): BigInt =
    (tip.number.value - Depths(index) + 1).max(1)

  /** Consecutive numbers from `start`, each header naming the one before it. */
  def isRun(headers: IndexedSeq[BlockHeader], start: BigInt): Boolean =
    headers.nonEmpty && headers.indices.forall { i =>
      headers(i).number.value == start + i && (i == 0 || headers(i).parentHash == headers(i - 1).hash)
    }

  /** How many headers of `run` are the downloaded chain's own. `ours` is the downloaded chain from the block below the
    * run up to its tip. None when the run does not stand on it: the two part further down.
    */
  def shared(run: IndexedSeq[BlockHeader], ours: IndexedSeq[BlockHeader]): Option[Int] =
    Option.when(run.nonEmpty && ours.headOption.exists(_.hash == run.head.parentHash)) {
      run.iterator.zip(ours.iterator.drop(1)).takeWhile { case (theirs, own) => theirs.hash == own.hash }.size
    }
