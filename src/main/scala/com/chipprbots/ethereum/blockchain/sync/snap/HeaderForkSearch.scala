package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.Inet4Address
import java.net.Inet6Address

import scala.concurrent.duration.*

import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerId

/** Where the downloaded header chain leaves the chain most peers hold (B-1231), on a chain whose headers carry no seal
  * and whose pivot the consensus layer chose ([[HeaderChainCheck.trustsPinnedPivot]]).
  *
  * There a header costs nothing to make, so a peer can end a response in one of its own. Every honest peer's next
  * header then names another parent, and nothing in the headers says who is wrong. The pivot's hash does, but the
  * download may be millions of blocks below it. So the peers are asked: one peer of each network
  * ([[HeaderForkSearch.networkOf]]) for its header at one height, in rounds. The stored chain is disputed at a height
  * when some other header has strictly more votes there. From a disputed tip the search goes down in growing steps to a
  * height that is not disputed, and then halves the distance: some 30 rounds of one header for each peer on Ethereum
  * mainnet, whatever the depth.
  *
  * A vote decides only which headers are downloaded again. It gives no chain any authority: finalisation still waits
  * until the download holds the pivot's own hash. With an honest majority among the networks that answer, a forged tip
  * costs these rounds. A hostile majority can keep the download on its chain until the pivot shows it, as one hostile
  * peer could before.
  *
  * Each round draws its voters anew, so that peers that leave are replaced. It counts when more than half of them have
  * answered, and is held again otherwise, [[HeaderForkSearch.MaxTries]] times in all.
  *
  * @param tip
  *   the downloaded chain's height when the search began
  * @param at
  *   the height this round asks for
  * @param ours
  *   the stored header's hash there
  * @param agreed
  *   the highest height found not disputed (genesis is not asked for)
  * @param disputed
  *   the lowest height found disputed
  * @param step
  *   how far below the tip the next round is, while no height has been found that is not disputed
  * @param tries
  *   how many rounds at this height did not count
  * @param voters
  *   how many peers this round asks
  * @param toAsk
  *   those it has still to ask
  * @param asked
  *   those it has asked, which have not answered
  * @param votes
  *   the hashes answered
  * @param misses
  *   how many requests of this search each peer has left unanswered
  * @param without
  *   the peers that have answered that they hold no header at this height
  * @param tipIsWrong
  *   the tip is known to be wrong, so that a height with as many votes for another header is taken for wrong too: going
  *   back too far costs a download, and going back too little brings the sync to the same place again
  */
final private[snap] case class HeaderForkSearch(
    tip: BigInt,
    at: BigInt,
    ours: BlockHash,
    agreed: Option[BigInt],
    disputed: Option[BigInt],
    step: BigInt,
    tries: Int,
    voters: Int,
    toAsk: Set[PeerId],
    asked: Set[PeerId],
    votes: Vector[BlockHash],
    misses: Map[PeerId, Int],
    without: Set[PeerId] = Set.empty,
    tipIsWrong: Boolean = false
):
  import HeaderForkSearch.*

  def sent(peerId: PeerId): HeaderForkSearch = copy(toAsk = toAsk - peerId, asked = asked + peerId)

  /** `peerId`'s answer: a header's hash, or None when it sent none for the height, which is no vote. */
  def answered(peerId: PeerId, vote: Option[BlockHash]): HeaderForkSearch =
    if !asked.contains(peerId) then this
    else
      copy(asked = asked - peerId, votes = votes ++ vote, without = if vote.isEmpty then without + peerId else without)

  /** Without those still to be asked that are gone, and without waiting for those whose request has failed. */
  def keeping(connected: PeerId => Boolean, inFlight: PeerId => Boolean): HeaderForkSearch =
    val (waiting, failed) = asked.partition(inFlight)
    copy(
      toAsk = toAsk.filter(connected),
      asked = waiting,
      misses = failed.foldLeft(misses)((m, id) => m.updated(id, m.getOrElse(id, 0) + 1))
    )

  /** Whether `peerId` may vote on `height`: not once it has let two requests of this search run out, each of which
    * takes the whole request timeout, nor again on a height it has no header for.
    */
  def mayVote(peerId: PeerId, height: BigInt): Boolean =
    misses.getOrElse(peerId, 0) < 2 && !(height == at && without.contains(peerId))

  /** The votes for the stored header, and the most votes any other header has. */
  private def counts: (Int, Int) =
    val (own, others) = votes.partition(_ == ours)
    (own.size, others.groupBy(identity).valuesIterator.map(_.size).maxOption.getOrElse(0))

  private def enough: Boolean = votes.size * 2 > voters

  /** Whether the round can be settled: everyone has answered, or those that have not cannot change what it leads to. */
  def roundOver: Boolean =
    val missing = toAsk.size + asked.size
    val (own, other) = counts
    missing == 0 || (enough && (other > own + missing || own > other + missing))

  /** The round without those that have not answered in [[RoundLimit]], if enough others have: one slow peer does not
    * set the pace of the search. It may still vote in the next round.
    */
  def closed: HeaderForkSearch =
    if enough then copy(toAsk = Set.empty, asked = Set.empty) else this

  /** What this round's votes lead to. */
  def settle: Step =
    val (own, other) = counts
    if !enough then
      if tries + 1 < MaxTries then Step.Ask(copy(tries = tries + 1), at)
      else
        (agreed, disputed) match
          // Not disputed there, and disputed above: below the fork, if not at it. Nobody was asked about genesis.
          case (Some(low), Some(_)) if low > 0 => Step.ForkAt(low, exact = false)
          // No height is known yet that is not disputed: a lower one may be held by more peers.
          case (None, Some(_)) => next
          case _               => Step.Undecided
    else if other > own || (tipIsWrong && other == own) then copy(disputed = Some(at)).next
    else if disputed.isEmpty then Step.Kept(byMajority = own > other)
    else copy(agreed = Some(at)).next

  private def next: Step =
    (agreed, disputed) match
      case (Some(low), Some(high)) if high - low <= 1 => Step.ForkAt(low, exact = true)
      case (Some(low), Some(high))                    => Step.Ask(copy(tries = 0), (low + high) / 2)
      case _ =>
        val below = tip - step
        if below > 0 then Step.Ask(copy(step = step * StepGrowth, tries = 0), below)
        else copy(agreed = Some(BigInt(0))).next

  /** The next round: `peers` are asked for the header at `height`, stored as `hash`. */
  def round(height: BigInt, hash: BlockHash, peers: Set[PeerId]): HeaderForkSearch =
    copy(
      at = height,
      ours = hash,
      voters = peers.size,
      toAsk = peers,
      asked = Set.empty,
      votes = Vector.empty,
      without = if height == at then without else Set.empty
    )

private[snap] object HeaderForkSearch:

  /** How far below the tip the first round after it asks, and by how much each next step is longer. A fork is most
    * often within the last responses, which peers that prune old headers hold too.
    */
  private val FirstStep: BigInt = 16
  private val StepGrowth: BigInt = 8

  /** The most peers asked, each of another network. */
  val MaxVoters: Int = 15

  /** How long a round waits for the last voters once more than half have answered. */
  val RoundLimit: FiniteDuration = 2.seconds

  /** How often a round is held at one height before the search gives up there. */
  val MaxTries: Int = 3

  enum Step:
    /** Ask for the header at `height`, with `search` as it stands. */
    case Ask(search: HeaderForkSearch, height: BigInt)

    /** The stored chain is not disputed at its tip. `byMajority` is false on a tie. */
    case Kept(byMajority: Boolean)

    /** The stored header at `height` is not disputed, and one above it is: the next one when `exact`. Otherwise the
      * search was given up before it got so far.
      */
    case ForkAt(height: BigInt, exact: Boolean)

    /** Too few peers answered. */
    case Undecided

  def begin(tip: BigInt, hash: BlockHash, peers: Set[PeerId]): HeaderForkSearch =
    HeaderForkSearch(tip, tip, hash, None, None, FirstStep, 0, peers.size, peers, Set.empty, Vector.empty, Map.empty)

  /** The search from a `tip` known to be wrong, which nobody is asked about. */
  def below(tip: BigInt, hash: BlockHash): Step =
    begin(tip, hash, Set.empty).copy(disputed = Some(tip), tipIsWrong = true).next

  /** One peer of each network, at most [[MaxVoters]]. The first of each is taken: the caller shuffles `peers`, so that
    * a peer cannot choose its place. Behind a gateway (Docker, a source NAT) every peer that connects to this node can
    * show the gateway's private address, so where peers with public addresses are connected, those have one vote
    * together.
    */
  def voters(peers: Seq[Peer]): Set[PeerId] =
    val anyPublic = peers.exists(p => networkOf(p) != p.id.value)
    def voter(peer: Peer): String =
      val network = networkOf(peer)
      if anyPublic && peer.incomingConnection && network == peer.id.value then "gateway" else network
    peers.distinctBy(voter).take(MaxVoters).map(_.id).toSet

  /** The network a peer has one vote with: the /24 of an IPv4 address, the /48 of an IPv6 one. Node identities cost
    * nothing, and addresses of one network little. Peers on a private or a local network each count for themselves: a
    * test network is all in one.
    */
  def networkOf(peer: Peer): String =
    def bytes(address: Array[Byte], count: Int): String = address.take(count).map(b => f"$b%02x").mkString
    Option(peer.remoteAddress.getAddress) match
      case Some(a) if !a.isLoopbackAddress && !a.isSiteLocalAddress && !a.isLinkLocalAddress =>
        a match
          case v4: Inet4Address                                        => s"4:${bytes(v4.getAddress, 3)}"
          case v6: Inet6Address if (v6.getAddress.head & 0xfe) != 0xfc => s"6:${bytes(v6.getAddress, 6)}"
          case _                                                       => peer.id.value
      case _ => peer.id.value
