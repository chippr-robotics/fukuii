package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.BitSet
import scala.collection.immutable.TreeMap
import scala.util.hashing.MurmurHash3

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.network.PeerId

/** Which peer to ask for which cells of the blob transactions this node fetches over eth/72 (EIP-8070, B-1281), whose
  * holders may each have a part of the cells only.
  *
  * `B` is what the caller keeps with a fetch: the body.
  *
  * A value: every step gives the next one, times (milliseconds) are passed in, and nothing is sent, verified or read
  * from the pool here. A fetch begins with the transaction's blob-less body ([[start]]); [[next]] says what to ask;
  * [[replied]] takes what came; a fetch in [[completed]] is for the caller to check, who then ends it ([[forget]] or
  * [[stop]]), has it checked later ([[unchecked]]) or names whose cells were bad ([[discard]]). Nobody is blamed here:
  * the proofs are the body sender's, and the cells may be another's.
  *
  * The data cells are asked for wherever they can be had, since joined they are the blobs. Only where one cannot are
  * others asked for in its place, [[BlobCells.DataCellsPerBlob]] in all, to recover the blobs from. A holder that did
  * not give a cell it was asked for is not asked for it again, and one that gave no answer in time is asked for none of
  * that transaction's.
  *
  * A fetch with a [[BlobFetchPlanner.Sample]] is for some cells only (the sampler role): one peer that has every cell
  * is asked for all of them and one more, which it cannot foresee. Those asked for at the same time share a request,
  * and so that one cell.
  *
  * @param holders
  *   by transaction hash, who announced it
  * @param order
  *   the hashes of `holders`, oldest first
  * @param heldBy
  *   the hashes each peer announced, its oldest first
  * @param requests
  *   those not answered, by peer and request id; a late one stays until it is answered or forgotten, so that a silent
  *   peer is not asked for more and more
  * @param lastAsks
  *   when each peer was last asked, for [[BlobFetchPlanner.Limits.requestsPerSecond]]
  * @param counter
  *   the next request id, and place in the orders
  * @param salt
  *   which of equal holders is asked first follows from it, so that no peer can choose to be
  */
final private[transactions] case class BlobFetchPlanner[B] private (
    limits: BlobFetchPlanner.Limits,
    salt: Int,
    holders: Map[ByteString, BlobFetchPlanner.Holders],
    order: TreeMap[Long, ByteString],
    heldBy: Map[PeerId, TreeMap[Long, ByteString]],
    fetches: Map[ByteString, BlobFetchPlanner.Fetch[B]],
    requests: Map[(PeerId, BigInt), BlobFetchPlanner.Request],
    lastAsks: Map[PeerId, Vector[Long]],
    counter: Long
):
  import BlobFetchPlanner.*

  /** `peer` announced `hash` at `size` as one whose `cells` it holds; [[Whole]] for one that serves it with its blobs.
    * What it failed to give before stays so. The oldest hash goes, the peer's own or any, where there are too many; not
    * one being fetched.
    */
  def announced(peer: PeerId, hash: ByteString, size: BigInt, cells: BitSet): BlobFetchPlanner[B] =
    val known = holders.getOrElse(hash, Holders(counter, Map.empty))
    known.byPeer.get(peer) match
      case Some(before) => withHolder(hash, known, peer, before.copy(size = size, cells = cells))
      case None if known.byPeer.size < limits.holdersPerHash =>
        withHolder(hash, known, peer, Holder(size, cells, BitSet.empty, counter)).trimmed(peer)
      case None =>
        // full: in the place of one with nothing left to give; or, for one with all the data cells, of one with a part;
        // or, for one with cells, of one without
        val all = Data.subsetOf(cells)
        def first(goes: Holder => Boolean): Option[PeerId] = known.byPeer.collectFirst { case (p, h) if goes(h) => p }
        first(h => !h.whole && h.available.isEmpty)
          .orElse(first(h => all && !h.whole && !h.full))
          .orElse(first(h => h.whole && cells.nonEmpty))
          .fold(this)(withoutHolder(hash, _).announced(peer, hash, size, cells))

  /** Whether the blobs of `hash` can be had from its holders' cells, leaving out those `behind`: whether its body is
    * worth asking for.
    */
  def fetchable(hash: ByteString, behind: Set[PeerId] = Set.empty): Boolean =
    val cells = holdersOf(hash).iterator.collect { case (peer, h) if !behind(peer) => h.available }.toVector
    cells.exists(Data.subsetOf) || {
      val anywhere = cells.foldLeft(BitSet.empty)(_ | _)
      if limits.recovery then anywhere.size >= Data.size else Data.subsetOf(anywhere)
    }

  /** Who to ask for the body of `hash`, of those that `may` be and have not failed to give it lately: those with all
    * the data cells, if one is not `behind`; else any with some, once there are enough between all; else those
    * `behind`. And those that serve it with its blobs.
    */
  def bodySources(
      hash: ByteString,
      behind: Set[PeerId],
      now: Long,
      may: PeerId => Boolean = _ => true
  ): Map[PeerId, Holder] =
    val (whole, parts) = holdersOf(hash)
      .filter((peer, h) => h.unservedAt.forall(_ + limits.unservedMillis <= now) && may(peer))
      .partition(_._2.whole)
    val full = parts.filter(_._2.full)
    val ofCells =
      if full.keysIterator.exists(!behind(_)) then full
      else if fetchable(hash, behind) then parts.filter(_._2.available.nonEmpty)
      else full
    ofCells ++ whole

  /** `peer` was asked for the body of `hash` and did not give it: for a while it is none of its [[bodySources]], though
    * it announce it again, so that it does not stand before others.
    */
  def bodyUnserved(hash: ByteString, peer: PeerId, now: Long): BlobFetchPlanner[B] =
    changed(hash, peer)(_.copy(unservedAt = Some(now)))

  /** The cells `peer` gave of `hash` may be bad: others are asked before it, but where it sent the body. */
  def doubt(hash: ByteString, peer: PeerId): BlobFetchPlanner[B] = changed(hash, peer)(_.copy(doubted = true))

  /** The holders named in `over` again, with the cells they did not fail to give, for a fetch with another body. */
  def restored(over: GaveUp): BlobFetchPlanner[B] =
    (over.whole ++ over.parts).foldLeft(this) { case (p, (peer, h)) =>
      p.announced(peer, over.hash, h.size, h.available)
        .changed(over.hash, peer)(_.copy(doubted = h.doubted, unservedAt = h.unservedAt))
    }

  /** The peers [[behind]] with `blobs` blobs' cells. */
  def allBehind(blobs: Int, now: Long): Set[PeerId] =
    requests.keysIterator.map(_._1).toSet.filter(behind(_, blobs, now))

  /** Whether `peer` is so late with what it was asked that it may not be asked for the cells of `blobs` more blobs
    * until it answers: a body of its own is of no use before.
    */
  def behind(peer: PeerId, blobs: Int, now: Long): Boolean =
    val late = requests.iterator.collect {
      case ((of, _), r) if of == peer && r.sentAt + limits.requestMillis <= now => r.cellCount
    }.toVector
    isBehind(Load.none.copy(late = late.size, lateCells = late.sum), blobs)

  /** Begin fetching the cells of `hash`, whose body came from `source`: `blobs` blobs, and `body`, of `bodyBytes`
    * bytes, kept for the caller. `split` is whether others than `source` may be asked. If not, `source` gives all the
    * data cells, or the fetch is over: the proofs came with the body, and without cell proofs (sidecar version 0)
    * nothing tells whether the proofs or another's cells are wrong. With `sample`, only its cells are fetched, where
    * enough peers have them all; else as without.
    */
  def start(
      hash: ByteString,
      source: PeerId,
      body: B,
      bodyBytes: Long,
      blobs: Int,
      split: Boolean,
      now: Long,
      sample: Option[Sample] = None
  ): Either[NotStarted, BlobFetchPlanner[B]] =
    val fetch =
      Fetch(
        source,
        body,
        bodyBytes,
        blobs,
        split,
        now,
        counter,
        Map.empty,
        Map.empty,
        Set.empty,
        checking = false,
        sample
      )
    val ofSource = fetches.valuesIterator.filter(_.source == source).map(_.reserved).toVector
    if fetches.contains(hash) then Left(NotStarted.UnderWay)
    else if fetches.size >= limits.fetches || ofSource.size >= limits.fetchesPerSource ||
      reserved + fetch.reserved > limits.bytes || ofSource.sum + fetch.reserved > limits.bytesPerSource
    then Left(NotStarted.NoRoom)
    else Right(copy(fetches = fetches.updated(hash, fetch), counter = counter + 1))

  /** The bytes the fetches under way hold or may come to hold. */
  def reserved: Long = fetches.valuesIterator.map(_.reserved).sum

  /** What to ask at `now`, and which fetches are over without their cells: too old, or with no one left to ask. */
  def next(now: Long): Step[B] =
    val current = withoutLate(now)
    val busy = current.loads(now)
    val timed = current.withoutVainSamples(busy, now)
    val turns = timed.fetches.toVector
      .filterNot(_._2.checking)
      .sortBy(_._2.place)
      .map { case (hash, f) => Turn(hash, f, if f.complete then BitSet.empty else timed.wanted(hash, f, busy)) }
    val (over, going) =
      turns.partition(t =>
        t.fetch.endsAt(limits) <= now || (!t.fetch.complete && t.want.isEmpty && t.fetch.asked.isEmpty)
      )
    val gaveUp = over.map { t =>
      val (whole, parts) = timed.holdersOf(t.hash).partition(_._2.whole)
      def spent(peer: PeerId): Boolean =
        t.fetch.refused(peer) || (peer == t.fetch.source && !t.fetch.split)
      GaveUp(t.hash, whole, parts.filter((peer, h) => h.available.nonEmpty && !spent(peer)))
    }
    val (planner, _, asks) =
      going.foldLeft((timed.forget(over.map(_.hash)), busy, Vector.empty[Ask])) { case ((p, loads, asks), turn) =>
        p.shares(turn, loads, asks).foldLeft((p, loads, asks)) { case ((p, loads, asks), (peer, cells)) =>
          p.asking(peer, turn.hash, turn.fetch.blobs, cells, loads, asks, now)
        }
      }
    Step(planner, asks, gaveUp)

  /** What `peer` was asked in request `id`: what its reply is held to. None if it was not asked, or not lately. */
  def request(peer: PeerId, id: BigInt): Option[Request] = requests.get((peer, id))

  /** The reply of `peer` to request `id`: by hash, the cells it gave by index, each of every blob. The caller has held
    * it to [[request]]. Cells here already, or of a fetch that is over, are passed over. A cell asked for and not given
    * is not asked of `peer` again; but where the reply has other transactions only, it may have been cut short, and the
    * rest is.
    */
  def replied(peer: PeerId, id: BigInt, cells: Map[ByteString, Map[Int, Seq[ByteString]]]): BlobFetchPlanner[B] =
    val key = (peer, id)
    requests.get(key).fold(this) { request =>
      val answered = cells.filter(_._2.nonEmpty)
      request.blobs.keysIterator.foldLeft(copy(requests = requests - key)) { (planner, hash) =>
        val got = answered.getOrElse(hash, Map.empty)
        planner.fetches.get(hash).fold(planner) { fetch =>
          // from the one peer that may give them, all or nothing
          val part = (!fetch.split || fetch.sample.isDefined) && !request.cells.forall(got.contains)
          // it may have been cut short; but one that lacks the cell nobody foresees would leave a sample out too, and
          // is not to be asked until it is for a cell it has
          val leftOut = answered.nonEmpty && got.isEmpty && fetch.awaits(key)
          val again = leftOut && !(fetch.sample.isDefined && planner.holdersOf(hash).get(peer).exists(_.doubted))
          val failed =
            if again then BitSet.empty // of no effect for a request not awaited
            else if part && fetch.sample.isEmpty then All
            else request.cells -- got.keys
          val taken =
            if part || fetch.checking || !fetch.takesFrom(peer) then fetch
            else
              got.toVector.sortBy(_._1).foldLeft(fetch) { case (f, (index, ofBlobs)) =>
                if f.complete || f.cells.contains(index) then f
                else f.copy(cells = f.cells.updated(index, Given(peer, ofBlobs)), asked = f.asked - index)
              }
          val blamed = if fetch.awaits(key) then planner.failing(hash, peer, failed) else planner
          val left = if leftOut && fetch.sample.isDefined then blamed.doubt(hash, peer) else blamed
          left.copy(fetches =
            left.fetches
              .updated(hash, taken.without(key).copy(sample = taken.sample.map(s => if leftOut then s.redrawn else s)))
          )
        }
      }
    }

  /** Request `id` is not awaited any more, for a reason that is not `peer`'s: what it asked for may be asked again. */
  def cancel(peer: PeerId, id: BigInt): BlobFetchPlanner[B] =
    requests.get((peer, id)).fold(this) { request =>
      request.blobs.keysIterator.foldLeft(copy(requests = requests - ((peer, id))))(_.freed(_, (peer, id)))
    }

  /** The fetches whose blobs can be had from the cells here, and that are not being checked, oldest first. */
  def completed: Vector[(ByteString, Fetch[B])] =
    fetches.filter((_, f) => f.complete && !f.checking).toVector.sortBy(_._2.place)

  /** `hash`, one of the [[completed]], is being checked: it stays, whatever its age, until the caller says otherwise.
    */
  def checking(hash: ByteString): BlobFetchPlanner[B] = withFetch(hash)(_.copy(checking = true))

  /** Every fetch is for the whole from now on, but those whose sample is being checked. */
  def withoutSamples: BlobFetchPlanner[B] =
    copy(fetches = fetches.transform((_, f) => if f.checking then f else f.copy(sample = None)))

  /** `hash` could not be checked, for a reason that is not its cells': it is [[completed]] again, for as long again as
    * a fetch may take.
    */
  def unchecked(hash: ByteString): BlobFetchPlanner[B] = withFetch(hash)(_.copy(checking = false))

  /** The cells of `hash` that `peer` gave are bad: they go, it is asked for no more of them, and the fetch goes on. */
  def discard(hash: ByteString, peer: PeerId): BlobFetchPlanner[B] =
    failing(hash, peer, All).withFetch(hash)(f =>
      f.copy(
        cells = f.cells.filterNot((_, cell) => cell.peer == peer),
        asked = f.asked.filterNot((_, by) => by._1 == peer),
        refused = f.refused + peer,
        checking = false
      )
    )

  /** The fetch of `hash` is over, its body being of no use, but not its holders: it may [[start]] with another. */
  def stop(hash: ByteString): BlobFetchPlanner[B] = copy(fetches = fetches - hash)

  /** `hashes` are of no interest any more: pooled, refused, or in a block. A reply about them is still expected. */
  def forget(hashes: Iterable[ByteString]): BlobFetchPlanner[B] =
    hashes.foldLeft(this)((planner, hash) =>
      planner.holdersOf(hash).keysIterator.foldLeft(planner.stop(hash))(_.withoutHolder(hash, _))
    )

  /** `peer` is not known to have `hash` any more: it was of no use there. It may announce it again. */
  def withdrawn(hash: ByteString, peer: PeerId): BlobFetchPlanner[B] = withoutHolder(hash, peer)

  /** `peer` left. What it gave stays, and what it was asked for is asked of others. */
  def gone(peer: PeerId): BlobFetchPlanner[B] =
    val freed = requests.keysIterator.filter(_._1 == peer).foldLeft(this) { case (p, (_, id)) => p.cancel(peer, id) }
    val without =
      heldBy.getOrElse(peer, TreeMap.empty[Long, ByteString]).valuesIterator.foldLeft(freed)(_.withoutHolder(_, peer))
    without.copy(lastAsks = lastAsks - peer)

  /** Nothing is held or fetched any more. */
  def clear: BlobFetchPlanner[B] = BlobFetchPlanner[B](limits, salt).copy(counter = counter)

  // ---------------------------------------------------------------------------------------------------------------

  private def holdersOf(hash: ByteString): Map[PeerId, Holder] = holders.get(hash).fold(Map.empty)(_.byPeer)

  private def withHolder(hash: ByteString, known: Holders, peer: PeerId, holder: Holder): BlobFetchPlanner[B] =
    copy(
      holders = holders.updated(hash, known.copy(byPeer = known.byPeer.updated(peer, holder))),
      order = order.updated(known.place, hash),
      heldBy =
        heldBy.updated(peer, heldBy.getOrElse(peer, TreeMap.empty[Long, ByteString]).updated(holder.place, hash)),
      counter = counter + 1
    )

  private def withoutHolder(hash: ByteString, peer: PeerId): BlobFetchPlanner[B] =
    holders.get(hash).filter(_.byPeer.contains(peer)).fold(this) { known =>
      val rest = known.byPeer - peer
      copy(
        holders = if rest.isEmpty then holders - hash else holders.updated(hash, known.copy(byPeer = rest)),
        order = if rest.isEmpty then order - known.place else order,
        heldBy = heldBy.updatedWith(peer)(_.map(_ - known.byPeer(peer).place).filter(_.nonEmpty))
      )
    }

  /** Within the limits on hashes again, after one of `peer`. */
  private def trimmed(peer: PeerId): BlobFetchPlanner[B] =
    val ofPeer = heldBy.getOrElse(peer, TreeMap.empty[Long, ByteString])
    val forPeer =
      if ofPeer.size <= limits.hashesPerPeer then this
      else ofPeer.valuesIterator.find(!fetches.contains(_)).fold(this)(withoutHolder(_, peer))
    if forPeer.holders.size <= limits.hashes then forPeer
    else forPeer.order.valuesIterator.find(!fetches.contains(_)).fold(forPeer)(oldest => forPeer.forget(Seq(oldest)))

  private def withFetch(hash: ByteString)(change: Fetch[B] => Fetch[B]): BlobFetchPlanner[B] =
    fetches.get(hash).fold(this)(f => copy(fetches = fetches.updated(hash, change(f))))

  private def failing(hash: ByteString, peer: PeerId, cells: BitSet): BlobFetchPlanner[B] =
    changed(hash, peer)(h => h.copy(failed = h.failed | cells))

  private def changed(hash: ByteString, peer: PeerId)(change: Holder => Holder): BlobFetchPlanner[B] =
    holders.get(hash).filter(_.byPeer.contains(peer)).fold(this) { known =>
      copy(holders = holders.updated(hash, known.copy(byPeer = known.byPeer.updated(peer, change(known.byPeer(peer))))))
    }

  /** The cells of `hash` that request `key` asked for are awaited no more. */
  private def freed(hash: ByteString, key: (PeerId, BigInt)): BlobFetchPlanner[B] = withFetch(hash)(_.without(key))

  /** With the requests now late: what they are awaited for is asked of others, and not of those peers again. */
  private def withoutLate(now: Long): BlobFetchPlanner[B] =
    val late = requests.filter((_, r) => !r.late && r.sentAt + limits.requestMillis <= now)
    val current = requests.filter((_, r) => r.sentAt + limits.fetchMillis > now)
    val marked = copy(requests = current.transform((key, r) => if late.contains(key) then r.copy(late = true) else r))
    late.foldLeft(marked) { case (planner, (key, r)) =>
      r.blobs.keysIterator.foldLeft(planner) { (p, hash) =>
        if p.fetches.get(hash).exists(_.awaits(key)) then p.freed(hash, key).failing(hash, key._1, All) else p
      }
    }

  /** What each peer was asked and has not answered, at `now`. */
  private def loads(now: Long): Map[PeerId, Load] =
    val open = requests.foldLeft(Map.empty[PeerId, Load]) { case (all, ((peer, _), r)) =>
      val load = all.getOrElse(peer, Load.none)
      all.updated(
        peer,
        load.copy(
          open = load.open + 1,
          late = load.late + (if r.late then 1 else 0),
          cells = load.cells + r.cellCount,
          lateCells = load.lateCells + (if r.late then r.cellCount else 0),
          computes = load.computes + (if r.late || r.cells.subsetOf(Data) then 0 else 1)
        )
      )
    }
    lastAsks.foldLeft(open) { case (all, (peer, times)) =>
      val lately = times.count(_ > now - 1000)
      if lately == 0 then all else all.updated(peer, all.getOrElse(peer, Load.none).copy(lately = lately))
    }

  /** The cells `fetch` still lacks and has not asked for, as far as they can be had: the data cells if all can be, or
    * enough of any. Empty if they cannot, or none is lacking. A peer that may be asked for no more until it answers
    * what it is late with gives none.
    */
  private def wanted(hash: ByteString, fetch: Fetch[B], loads: Map[PeerId, Load]): BitSet =
    fetch.sample match
      case Some(sample) => if fetch.asked.isEmpty then sample.cells else BitSet.empty
      case None         => wantedWhole(hash, fetch, loads)

  private def wantedWhole(hash: ByteString, fetch: Fetch[B], loads: Map[PeerId, Load]): BitSet =
    val here = fetch.present
    val anywhere = holdersOf(hash).iterator
      .collect {
        case (peer, h) if fetch.takesFrom(peer) && !isBehind(loads.getOrElse(peer, Load.none), fetch.blobs) =>
          h.available
      }
      .foldLeft(here)(_ | _)
    if Data.subsetOf(anywhere) then Data -- here
    else if fetch.split && limits.recovery && anywhere.size >= Data.size then
      BitSet.fromSpecific((anywhere -- here).iterator.take(Data.size - here.size))
    else BitSet.empty

  /** Those that say they have every cell of `hash`, and did not fail to give one. */
  private def providers(hash: ByteString, fetch: Fetch[B]): Map[PeerId, Holder] =
    holdersOf(hash).filter((peer, h) => h.available == All && fetch.takesFrom(peer))

  /** With the fetches of a sample that too few peers have every cell for, or only such as are behind with what they
    * were asked, as fetches of the whole, once the time to wait for others is over.
    */
  private def withoutVainSamples(loads: Map[PeerId, Load], now: Long): BlobFetchPlanner[B] =
    val vain = fetches.collect {
      case (hash, f) if !f.checking && !f.complete && f.asked.isEmpty && f.sample.exists(_.until <= now) && {
            val left = providers(hash, f)
            left.size < SampleProviders ||
            left.keysIterator.forall(peer => isBehind(loads.getOrElse(peer, Load.none), f.blobs))
          } =>
        hash
    }
    vain.foldLeft(this)(_.withFetch(_)(_.copy(sample = None)))

  /** Who to ask for a sample: any of those that have every cell, if they are enough. One that is being asked for a
    * sample of the same cells is asked for this one with it.
    */
  private def sampleShare(
      turn: Turn[B],
      sample: Sample,
      asks: Vector[Ask],
      free: (PeerId, BitSet) => Boolean
  ): Vector[(PeerId, BitSet)] =
    def cellsOf(peer: PeerId): BitSet =
      asks
        .find(ask => joins(ask, peer, turn.fetch.blobs) && ask.hashes.exists(isSampleOf(_, sample.cells)))
        .fold(sample.asked(peer))(_.cells)
    val left = providers(turn.hash, turn.fetch)
    if turn.want.isEmpty || left.size < SampleProviders then Vector.empty
    else
      left.toVector
        .map((peer, h) => (h.doubted || h.unservedAt.isDefined, sample.draw(peer), peer, cellsOf(peer)))
        .filter((_, _, peer, cells) => free(peer, cells))
        .minByOption((doubted, draw, peer, _) => (doubted, draw, peer.value))
        .map((_, _, peer, cells) => peer -> cells)
        .toVector

  /** Who to ask for what a fetch wants: one holder of all of it if there is one, the body's sender before others, else
    * as few as give it. A peer that may not be asked now is passed over, and its part waits.
    */
  private def shares(turn: Turn[B], loads: Map[PeerId, Load], asks: Vector[Ask]): Vector[(PeerId, BitSet)] =
    val Turn(hash, fetch, want) = turn
    def free(peer: PeerId): Boolean =
      val load = loads.getOrElse(peer, Load.none)
      hasTurn(load) || asks.exists(joins(_, peer, fetch.blobs))
    def room(peer: PeerId, cells: BitSet): Boolean =
      hasRoom(loads.get(peer).fold(0)(_.cells), fetch.blobs * cells.size) &&
        (mayAsk(loads.getOrElse(peer, Load.none), cells) ||
          asks.exists(ask => ask.cells == cells && joins(ask, peer, fetch.blobs)))
    val sampled = fetch.sample.map(sampleShare(turn, _, asks, (peer, cells) => free(peer) && room(peer, cells)))
    val askable =
      if want.isEmpty || sampled.isDefined then Vector.empty
      else
        holdersOf(hash).toVector
          .collect {
            case (peer, h) if fetch.takesFrom(peer) && h.available.exists(want) && free(peer) => peer -> h.available
          }
          .sortBy { (peer, _) =>
            val tie = MurmurHash3.productHash((hash, peer.value), salt)
            (peer != fetch.source, loads.get(peer).fold(0)(_.cells), tie, peer.value)
          }
    @scala.annotation.tailrec
    def share(left: BitSet, peers: Vector[(PeerId, BitSet)], done: Vector[(PeerId, BitSet)]): Vector[(PeerId, BitSet)] =
      if left.isEmpty || peers.isEmpty then done
      else
        val (peer, cells) = peers.maxBy((_, cells) => (cells & left).size) // the first of equals
        val part = cells & left
        val others = peers.filterNot(_._1 == peer)
        if part.isEmpty then done
        else if !room(peer, part) then share(left, others, done)
        else share(left -- part, others, done :+ (peer -> part))
    val (trusted, doubted) =
      askable.partition((peer, _) =>
        peer == fetch.source || !holdersOf(hash).get(peer).exists(h => h.doubted || h.unservedAt.isDefined)
      )
    val first = share(want, trusted, Vector.empty)
    sampled.getOrElse(first ++ share(want -- first.iterator.flatMap(_._2), doubted, Vector.empty))

  /** Whether a transaction of `blobs` blobs can be asked of `peer` with those of `ask`: for others than data cells, as
    * far as it computes them for one request.
    */
  private def joins(ask: Ask, peer: PeerId, blobs: Int): Boolean =
    ask.peer == peer && ask.hashes.size < limits.hashesPerRequest &&
      (ask.cells.subsetOf(Data) ||
        requests.get((peer, ask.id)).fold(0)(_.blobs.valuesIterator.sum) + blobs <= limits.computedPerRequest)

  /** Whether `hash` is fetched for a sample of `cells`. */
  private def isSampleOf(hash: ByteString, cells: BitSet): Boolean =
    fetches.get(hash).flatMap(_.sample).exists(_.cells == cells)

  /** Whether a peer that owes `cells` cells may be asked for `more`: any number where it owes none. */
  private def hasRoom(cells: Int, more: Int): Boolean = cells == 0 || cells + more <= limits.cellsPerPeer

  /** Whether a peer may be asked for `cells` in one more request: for others than data cells it has to compute, in one
    * at a time. A second one is answered with none, by this node among others. One it is late with does not count.
    */
  private def mayAsk(load: Load, cells: BitSet): Boolean = load.computes == 0 || cells.subsetOf(Data)

  private def isBehind(load: Load, blobs: Int): Boolean =
    load.late >= limits.requestsPerPeer || !hasRoom(load.lateCells, blobs * Data.size)

  /** Whether a peer may be sent another request. */
  private def hasTurn(load: Load): Boolean =
    load.open < limits.requestsPerPeer && load.lately < limits.requestsPerSecond

  /** With `peer` asked for these cells, in a request of `asks` for the same cells of others or in one more; or as it
    * is, where the peer may be asked for no more now.
    */
  private def asking(
      peer: PeerId,
      hash: ByteString,
      blobs: Int,
      cells: BitSet,
      loads: Map[PeerId, Load],
      asks: Vector[Ask],
      now: Long
  ): (BlobFetchPlanner[B], Map[PeerId, Load], Vector[Ask]) =
    val load = loads.getOrElse(peer, Load.none)
    val count = blobs * cells.size
    val at = asks.indexWhere(a => a.cells == cells && joins(a, peer, blobs))
    if !hasRoom(load.cells, count) || (at < 0 && !(hasTurn(load) && mayAsk(load, cells))) then (this, loads, asks)
    else
      val ask =
        if at < 0 then Ask(peer, BigInt(counter), Vector(hash), cells)
        else asks(at).copy(hashes = asks(at).hashes :+ hash)
      val key = (peer, ask.id)
      val others = requests.get(key)
      val request = Request(
        others.fold(Map.empty[ByteString, Int])(_.blobs).updated(hash, blobs),
        cells,
        now,
        late = false,
        samples = others.fold(Set.empty[ByteString])(_.samples) ++ Option.when(
          fetches.get(hash).exists(_.sample.isDefined)
        )(hash)
      )
      val asked = copy(requests = requests.updated(key, request))
        .withFetch(hash)(f => f.copy(asked = f.asked ++ cells.iterator.map(_ -> key)))
      val more = load.copy(cells = load.cells + count)
      if at >= 0 then (asked, loads.updated(peer, more), asks.updated(at, ask))
      else
        val times = lastAsks.getOrElse(peer, Vector.empty).filter(_ > now - 1000) :+ now
        (
          asked.copy(counter = counter + 1, lastAsks = lastAsks.updated(peer, times)),
          loads.updated(
            peer,
            more.copy(
              open = load.open + 1,
              lately = load.lately + 1,
              computes = load.computes + (if cells.subsetOf(Data) then 0 else 1)
            )
          ),
          asks :+ ask
        )

private[transactions] object BlobFetchPlanner:

  /** The cells that are the blob, and all there are. */
  val Data: BitSet = BitSet.fromSpecific(0 until BlobCells.DataCellsPerBlob)
  val All: BitSet = BitSet.fromSpecific(0 until BlobCells.CellsPerBlob)

  /** What a peer of before eth/72 announces: no cells, but the transaction with its blobs. */
  val Whole: BitSet = BitSet.empty

  /** Project policy, not protocol.
    *
    * @param fetches
    *   under way at a time, and `fetchesPerSource` those of one body sender
    * @param bytes
    *   that the fetches may hold in all, and `bytesPerSource` those of one body sender
    * @param requestMillis
    *   after which others are asked for what a peer has not given
    * @param fetchMillis
    *   after which a fetch ends, and a request with no answer is forgotten
    * @param unservedMillis
    *   for which one that did not give a body is not asked for it again
    * @param cellsPerPeer
    *   that one peer is asked for at a time, unless it is one transaction's
    * @param computedPerRequest
    *   of how many blobs one request asks for others than data cells, unless it is one transaction's: what this node
    *   itself computes for one. More would be left out of the reply.
    * @param recovery
    *   whether the caller can recover blobs from other cells than the data cells; if not, no others are asked for
    */
  final case class Limits(
      fetches: Int = 256,
      fetchesPerSource: Int = 64,
      bytes: Long = 64L * 1024 * 1024,
      bytesPerSource: Long = 32L * 1024 * 1024,
      hashes: Int = 4096,
      hashesPerPeer: Int = 256,
      holdersPerHash: Int = 64,
      hashesPerRequest: Int = 16,
      requestsPerPeer: Int = 4,
      requestsPerSecond: Int = 16,
      cellsPerPeer: Int = 64 * 64,
      computedPerRequest: Int = BlobCells.MaxParityBlobsPerReply,
      requestMillis: Long = 5000,
      fetchMillis: Long = 120000,
      unservedMillis: Long = 60000,
      recovery: Boolean = true
  )

  /** Those that announced one transaction, and the place of its hash in the order. */
  final case class Holders(place: Long, byPeer: Map[PeerId, Holder])

  /** One that announced a transaction: at what size, with which cells, which of them it did not give when asked, and
    * whether those it gave may be bad ([[BlobFetchPlanner.doubt]]), and when it did not give the body.
    */
  final case class Holder(
      size: BigInt,
      cells: BitSet,
      failed: BitSet,
      place: Long,
      doubted: Boolean = false,
      unservedAt: Option[Long] = None
  ):
    def whole: Boolean = cells.isEmpty
    def available: BitSet = cells -- failed

    /** Whether it has all the data cells. */
    def full: Boolean = Data.subsetOf(available)

  /** How many peers must have every cell of a transaction, for all they say and gave, for a sample of it to do
    * (EIP-8070).
    */
  val SampleProviders: Int = 2

  /** The cells to fetch where the rest is left to others (EIP-8070, the sampler role): those the node keeps, `cells`,
    * and one more of the peer asked, so that one that has not all it says is found out.
    *
    * @param seed
    *   random, made for this fetch and told to nobody: which peer is asked, and for which other cell, follows from it
    * @param until
    *   when to stop waiting for enough peers with every cell
    */
  final case class Sample(cells: BitSet, seed: ByteString, until: Long):
    private def number(peer: PeerId, of: Byte): BigInt =
      BigInt(1, crypto.kec256((seed ++ ByteString(of) ++ ByteString(peer.value)).toArray))
    private[transactions] def draw(peer: PeerId): BigInt = number(peer, 0)

    /** As this, for another peer and another cell. */
    private[transactions] def redrawn: Sample = copy(seed = ByteString(crypto.kec256(seed.toArray)))

    /** What `peer` is asked for, where it is asked for this one alone. */
    private[transactions] def asked(peer: PeerId): BitSet =
      val others = (All -- cells).toVector
      if others.isEmpty then cells else cells + others((number(peer, 1) % others.size).toInt)

  /** A cell of every blob, and who gave it. */
  final case class Given(peer: PeerId, ofBlobs: Seq[ByteString])

  /** A transaction whose cells are fetched.
    *
    * @param asked
    *   by cell, the request it is awaited from
    * @param refused
    *   whose cells were bad ([[BlobFetchPlanner.discard]])
    * @param sample
    *   the cells that are enough, if not all the blobs are wanted
    */
  final case class Fetch[B](
      source: PeerId,
      body: B,
      bodyBytes: Long,
      blobs: Int,
      split: Boolean,
      startedAt: Long,
      place: Long,
      cells: Map[Int, Given],
      asked: Map[Int, (PeerId, BigInt)],
      refused: Set[PeerId],
      checking: Boolean,
      sample: Option[Sample]
  ):
    /** Whether cells of `peer` are of use: never of one whose were bad, and without `split` of the source's only. */
    def takesFrom(peer: PeerId): Boolean = !refused(peer) && (split || sample.isDefined || peer == source)

    /** The cells here or asked for. */
    def present: BitSet = BitSet.empty ++ cells.keysIterator ++ asked.keysIterator
    def complete: Boolean = sample match
      // with the one more cell of whom it was asked
      case Some(some) => asked.isEmpty && some.cells.forall(cells.contains)
      case None       => cells.size >= Data.size || Data.forall(cells.contains)

    /** Once complete it has as long again to be checked. */
    def endsAt(limits: Limits): Long = startedAt + limits.fetchMillis * (if complete then 2 else 1)
    def reserved: Long = bodyBytes + blobs.toLong * BlobCells.BlobSize
    def awaits(key: (PeerId, BigInt)): Boolean = asked.valuesIterator.contains(key)
    def without(key: (PeerId, BigInt)): Fetch[B] = copy(asked = asked.filterNot((_, by) => by == key))

  /** The cells asked of a peer, and the transactions, each with its number of blobs. `samples` are those fetched in
    * part as it was asked: for the count of what peers send, and nothing else.
    */
  final case class Request(
      blobs: Map[ByteString, Int],
      cells: BitSet,
      sentAt: Long,
      late: Boolean,
      samples: Set[ByteString] = Set.empty
  ):
    def cellCount: Int = blobs.valuesIterator.sum * cells.size

  /** Send `peer` a `GetCells` with this `id`. */
  final case class Ask(peer: PeerId, id: BigInt, hashes: Vector[ByteString], cells: BitSet)

  /** The fetch of `hash` is over without its cells, and it is forgotten. `whole` hold it with its blobs; `parts` say
    * they have cells they have not failed to give, without the source where no other was asked. One may be [[behind]]:
    * it is for the caller to wait for it.
    */
  final case class GaveUp(hash: ByteString, whole: Map[PeerId, Holder], parts: Map[PeerId, Holder])

  final case class Step[B](planner: BlobFetchPlanner[B], asks: Vector[Ask], gaveUp: Vector[GaveUp])

  enum NotStarted:
    case UnderWay, NoRoom

  /** What one peer has to answer, how many of the requests it is not late with are for others than data cells, and how
    * often it was asked in the last second.
    */
  final private case class Load(open: Int, late: Int, cells: Int, lateCells: Int, computes: Int, lately: Int)
  private object Load:
    val none: Load = Load(0, 0, 0, 0, 0, 0)

  /** A fetch not being checked, and what it wants. */
  final private case class Turn[B](hash: ByteString, fetch: Fetch[B], want: BitSet)

  /** `salt` is to be random, and not known to peers. */
  def apply[B](limits: Limits, salt: Int): BlobFetchPlanner[B] =
    new BlobFetchPlanner(limits, salt, Map.empty, TreeMap.empty, Map.empty, Map.empty, Map.empty, Map.empty, 1L)
