package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.BitSet

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.BlobFetchPlanner.*

/** Which peer is asked for which cells (B-1281). Cells are one byte here: the planner reads none. */
class BlobFetchPlannerSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private val (ann, bob, cat) = (PeerId("a"), PeerId("b"), PeerId("c"))
  private def hash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))
  private val tx = hash(1)
  private def cells(range: Range): BitSet = BitSet.fromSpecific(range)
  private val lower = cells(0 until 32)
  private val upper = cells(32 until 64)
  private val parity = cells(64 until 128)

  /** The body is a byte. */
  private type Planner = BlobFetchPlanner[ByteString]

  private def fresh(limits: Limits = Limits(), salt: Int = 7): Planner = BlobFetchPlanner(limits, salt)

  extension (planner: Planner)
    private def hears(peer: PeerId, of: BitSet, hashes: ByteString*): Planner =
      hashes.foldLeft(planner)(_.announced(peer, _, BigInt(100), of))
    private def begins(of: ByteString, source: PeerId, now: Long = 0L, blobs: Int = 1, split: Boolean = true) =
      planner.start(of, source, ByteString(1), 1L, blobs, split, now).toOption.get
    private def answers(ask: Ask, of: BitSet): Planner =
      planner.replied(ask.peer, ask.id, ask.hashes.map(_ -> gives(of)).toMap)
    private def isDone(of: ByteString): Boolean = planner.completed.exists(_._1 == of)

  private def gives(of: BitSet): Map[Int, Seq[ByteString]] = of.iterator.map(i => i -> Seq(ByteString(i.toByte))).toMap

  /** Who is asked for what. */
  private def asked(step: Step[ByteString]): Map[PeerId, BitSet] = step.asks.map(ask => ask.peer -> ask.cells).toMap

  "a fetch" should "ask one holder of every cell for the data cells, the body's sender first" taggedAs UnitTest in {
    val planner = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, source = bob)
    val step = planner.next(0)
    asked(step) shouldBe Map(bob -> Data)
    step.planner.next(1).asks shouldBe empty
    step.planner.answers(step.asks.head, Data).isDone(tx) shouldBe true
  }

  it should "take two halves from two peers" taggedAs UnitTest in {
    val step = fresh().hears(ann, lower, tx).hears(bob, upper, tx).begins(tx, ann).next(0)
    asked(step) shouldBe Map(ann -> lower, bob -> upper)
    val half = step.planner.answers(step.asks(0), step.asks(0).cells)
    half.completed shouldBe empty
    val (of, fetch) = half.answers(step.asks(1), step.asks(1).cells).completed.head
    of shouldBe tx
    fetch.cells.keySet shouldBe Data
    fetch.cells(0).peer shouldBe ann
    fetch.cells(63).peer shouldBe bob
  }

  it should "ask for other cells only where a data cell cannot be had, 64 in all" taggedAs UnitTest in {
    val held = Data - 5 | parity
    val step = fresh().hears(ann, held, tx).begins(tx, ann).next(0)
    asked(step) shouldBe Map(ann -> (Data - 5 + 64))
    step.planner.answers(step.asks.head, step.asks.head.cells).isDone(tx) shouldBe true
  }

  // ---- some cells only -----------------------------------------------------------------------------------------------

  private val kept = BitSet(3, 70)
  private def sampling(planner: Planner, source: PeerId, seed: Int = 1): Planner =
    planner
      .start(tx, source, ByteString(1), 1L, 1, split = false, 0L, Some(Sample(kept, ByteString(seed), until = 2000L)))
      .toOption
      .get

  it should "ask one of two peers with every cell for a sample, and one cell more" taggedAs UnitTest in {
    val planner = fresh().hears(ann, All, tx).hears(bob, All, tx)
    val asks = (1 to 64).map { seed =>
      val step = sampling(planner, cat, seed).next(0)
      step.asks should have size 1
      val ask = step.asks.head
      (ask.cells & kept) shouldBe kept
      ask.cells should have size 3
      step.planner.next(1).asks shouldBe empty
      step.planner.answers(ask, ask.cells).completed.map(_._2.cells.keySet) shouldBe Vector(ask.cells)
      ask
    }
    // neither the peer nor the cell is always the same
    asks.map(_.peer).toSet shouldBe Set(ann, bob)
    asks.map(_.cells -- kept).toSet.size should be > 16
  }

  it should "ask one peer for several samples at once, for the same cell more" taggedAs UnitTest in {
    val txs = (1 to 6).map(hash)
    def begun(limits: Limits) = txs.zipWithIndex.foldLeft(fresh(limits).hears(ann, All, txs*).hears(bob, All, txs*)) {
      case (p, (of, i)) =>
        p.start(of, cat, ByteString(1), 1L, 1, split = false, 0L, Some(Sample(kept, ByteString(i), until = 2000L)))
          .toOption
          .get
    }
    val step = begun(Limits()).next(0)
    step.asks.map(_.peer).toSet.size shouldBe step.asks.size
    step.asks.flatMap(_.hashes).toSet shouldBe txs.toSet
    step.asks.foreach { ask =>
      (ask.cells & kept) shouldBe kept
      ask.cells should have size 3
    }
    step.asks.foldLeft(step.planner)((p, ask) => p.answers(ask, ask.cells)).completed.map(_._1).toSet shouldBe txs.toSet

    // no more than a peer computes at once; the others wait for the answers
    val few = begun(Limits(computedPerRequest = 2)).next(0)
    few.asks.map(_.hashes.size) shouldBe Vector(2, 2)
    few.planner.next(1).asks shouldBe empty
    few.planner.answers(few.asks.head, few.asks.head.cells).next(2).asks.map(_.hashes.size) shouldBe Vector(2)
  }

  it should "ask for another cell of who left a sample out, after the others, and once only" taggedAs UnitTest in {
    val txs = Seq(tx, hash(2))
    val begun = txs.foldLeft(fresh().hears(ann, All, txs*).hears(bob, All, txs*))((p, of) =>
      p.start(of, cat, ByteString(1), 1L, 1, split = true, 0L, Some(Sample(kept, ByteString(1), until = 2000L)))
        .toOption
        .get
    )
    def leavesOut(step: Step[ByteString]): Planner =
      val ask = step.asks.find(_.hashes.contains(tx)).get
      step.planner.replied(ask.peer, ask.id, Map(hash(2) -> gives(ask.cells)))
    val first = begun.next(0)
    val second = leavesOut(first).next(1)
    val (one, two) = (first.asks.find(_.hashes.contains(tx)).get, second.asks.find(_.hashes.contains(tx)).get)
    two.peer should not be one.peer
    val third = leavesOut(second).next(2)
    val again = third.asks.find(_.hashes.contains(tx)).get
    if again.peer == one.peer then again.cells should not be one.cells else again.cells should not be two.cells
    // now it does not have every cell, and one peer is too few
    val fourth = leavesOut(third)
    fourth.next(3).asks shouldBe empty
    asked(fourth.next(2000)).values.toSet shouldBe Set(Data)
  }

  it should "fetch the whole in place of a sample once told to" taggedAs UnitTest in {
    val waiting = sampling(fresh().hears(ann, All, tx), ann).next(0)
    waiting.asks shouldBe empty
    asked(waiting.planner.withoutSamples.next(1)) shouldBe Map(ann -> Data)
  }

  it should "wait for a second peer with every cell, then take the whole of the first" taggedAs UnitTest in {
    val one = sampling(fresh().hears(ann, All, tx).hears(bob, Data, tx), ann)
    val waiting = one.next(1999)
    waiting.asks shouldBe empty
    waiting.gaveUp shouldBe empty
    waiting.planner.hears(cat, All, tx).next(1999).asks.map(_.cells.size) shouldBe Vector(3)
    asked(waiting.planner.next(2000)) shouldBe Map(ann -> Data)
  }

  it should "take a sample of the next peer where one does not give all of it, and then the whole" taggedAs UnitTest in {
    val first = sampling(fresh().hears(ann, All, tx).hears(bob, All, tx).hears(cat, All, tx), cat).next(0)
    val ask = first.asks.head
    val second = first.planner.answers(ask, ask.cells - 3).next(1)
    second.asks.map(_.peer) should have size 1
    second.asks.head.peer should not be ask.peer
    second.asks.head.cells should have size 3
    second.planner.completed shouldBe empty
    // one is left that did not fail, too few: once the time to wait for more is over it gives the whole
    val failed = second.planner.answers(second.asks.head, BitSet.empty)
    failed.next(1999).asks shouldBe empty
    val third = failed.next(2000)
    if Set(ask.peer, second.asks.head.peer)(cat) then third.gaveUp.map(_.hash) shouldBe Vector(tx)
    else asked(third) shouldBe Map(cat -> Data)
  }

  it should "take a sample of the next peer where one does not answer in time" taggedAs UnitTest in {
    val first = sampling(fresh().hears(ann, All, tx).hears(bob, All, tx).hears(cat, All, tx), cat).next(0)
    val second = first.planner.next(Limits().requestMillis)
    second.asks should have size 1
    second.asks.head.peer should not be first.asks.head.peer
    // what the first gives late is of use, and the fetch is done when the second is given up
    val late = second.planner.answers(first.asks.head, first.asks.head.cells)
    late.completed shouldBe empty
    late.next(2 * Limits().requestMillis).planner.completed.map(_._1) shouldBe Vector(tx)
  }

  it should "not wait for a sample of peers that are behind with other requests" taggedAs UnitTest in {
    val limits = Limits(hashesPerRequest = 1)
    val busy = (0 until 2 * limits.requestsPerPeer).foldLeft(
      fresh(limits).hears(ann, All, tx).hears(bob, All, tx)
    ) { (p, n) =>
      val peer = if n % 2 == 0 then ann else bob
      p.hears(peer, All, hash(10 + n)).begins(hash(10 + n), peer, split = false)
    }
    val asks = busy.next(0)
    asks.asks should have size (2L * limits.requestsPerPeer)
    val late = limits.requestMillis
    val begun = asks.planner
      .hears(cat, lower, tx)
      .hears(PeerId("d"), upper, tx)
      .start(tx, cat, ByteString(1), 1L, 1, split = true, late, Some(Sample(kept, ByteString(1), until = late + 2000)))
      .toOption
      .get
    begun.next(late + 1999).asks shouldBe empty
    asked(begun.next(late + 2000)) shouldBe Map(cat -> lower, PeerId("d") -> upper)
  }

  it should "ask a peer for cells it has to compute in one request at a time" taggedAs UnitTest in {
    // too many for one request
    val limits = Limits(computedPerRequest = 1)
    val planner = Seq(ann, bob).foldLeft(fresh(limits))((p, peer) => p.hears(peer, All, hash(1), hash(2), hash(3)))
    val begun = (1 to 3).foldLeft(planner)((p, n) =>
      p.start(hash(n), cat, ByteString(1), 1L, 1, split = false, 0L, Some(Sample(kept, ByteString(n), until = 2000L)))
        .toOption
        .get
    )
    val first = begun.next(0)
    first.asks.map(_.peer).toSet shouldBe Set(ann, bob)
    first.asks should have size 2
    first.planner.next(1).asks shouldBe empty
    val again = first.planner.answers(first.asks.head, first.asks.head.cells).next(2)
    again.asks.map(_.peer) shouldBe Vector(first.asks.head.peer)
  }

  it should "ask the body's sender only, for all the data cells, where others may not be asked" taggedAs UnitTest in {
    val parts = fresh().hears(ann, lower, tx).hears(bob, All, tx).begins(tx, ann, split = false).next(0)
    parts.asks shouldBe empty
    parts.gaveUp.map(_.hash) shouldBe Seq(tx)
    val whole = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, bob, split = false).next(0)
    asked(whole) shouldBe Map(bob -> Data)
    // nor recovered from other cells
    fresh().hears(ann, All - 5, tx).begins(tx, ann, split = false).next(0).asks shouldBe empty
  }

  it should "ask for several transactions at once where the cells are the same" taggedAs UnitTest in {
    val hashes = (1 to 20).map(hash)
    val step = hashes.foldLeft(fresh().hears(ann, All, hashes*))(_.begins(_, ann)).next(0)
    step.asks.map(_.hashes.size) shouldBe Seq(16, 4)
    step.asks.map(_.id).distinct should have size 2
    // cut short after two: the rest is asked of the same peer again
    val two = step.planner.replied(ann, step.asks.head.id, step.asks.head.hashes.take(2).map(_ -> gives(Data)).toMap)
    two.completed should have size 2
    val again = two.next(1)
    asked(again) shouldBe Map(ann -> Data)
    again.asks.head.hashes should have size 14
  }

  "a holder" should "not be asked again for what it did not give, but for the rest" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, ann).next(0)
    val lied = step.planner.answers(step.asks.head, lower)
    asked(lied.next(1)) shouldBe Map(bob -> upper)
    // nor after it says again that it has them
    asked(lied.hears(ann, All, tx).next(1)) shouldBe Map(bob -> upper)
  }

  it should "be asked for other cells when it gave none, until too few are left" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).begins(tx, ann).next(0)
    val none = step.planner.replied(ann, step.asks.head.id, Map.empty).next(1)
    asked(none) shouldBe Map(ann -> parity)
    val last = none.planner.replied(ann, none.asks.head.id, Map(tx -> Map.empty)).next(2)
    last.asks shouldBe empty
    last.gaveUp shouldBe Seq(GaveUp(tx, Map.empty, Map.empty))
    last.planner.reserved shouldBe 0
  }

  it should "lose a request it does not answer in time to another, and keep its place occupied" taggedAs UnitTest in {
    val limits = Limits(requestsPerPeer = 1)
    val step = fresh(limits).hears(ann, All, tx, hash(2)).hears(bob, All, tx).begins(tx, ann).next(0)
    step.planner.next(4999).asks shouldBe empty
    val late = step.planner.next(5000)
    asked(late) shouldBe Map(bob -> Data)
    // ann still owes an answer, and is no one to wait for
    val other = late.planner.begins(hash(2), ann, 5000).next(5000)
    other.asks shouldBe empty
    other.gaveUp.map(_.hash) shouldBe Seq(hash(2))
    // and what it gives after all is taken
    val after = late.planner.answers(step.asks.head, Data)
    after.isDone(tx) shouldBe true
    asked(after.begins(hash(2), ann, 6000).next(6000)) shouldBe Map(ann -> Data)
    // b's, now of no use, changes nothing
    after.answers(late.asks.head, Data).completed.head._2.cells(0).peer shouldBe ann
  }

  it should "leave its cells to the others when it goes, and keep what it gave" taggedAs UnitTest in {
    val step =
      fresh().hears(ann, lower, tx).hears(bob, upper, tx).hears(cat, All, tx).begins(tx, ann).next(0)
    asked(step) shouldBe Map(cat -> Data)
    asked(step.planner.gone(cat).next(1)) shouldBe Map(ann -> lower, bob -> upper)
    val halves = fresh().hears(ann, lower, tx).hears(bob, upper, tx).begins(tx, ann).next(0)
    val gaveAndLeft = halves.planner.answers(halves.asks.head, halves.asks.head.cells).gone(halves.asks.head.peer)
    gaveAndLeft.answers(halves.asks(1), halves.asks(1).cells).isDone(tx) shouldBe true
  }

  it should "be asked no more once its cells were bad, nor heard, while the others' cells stay" taggedAs UnitTest in {
    val step = fresh().hears(ann, lower, tx).hears(bob, upper, tx).begins(tx, ann).next(0)
    val both = step.asks.foldLeft(step.planner)((p, ask) => p.answers(ask, ask.cells)).checking(tx)
    both.completed shouldBe empty // being checked
    val without = both.discard(tx, bob).hears(cat, All, tx).hears(bob, All, tx)
    asked(without.next(1)) shouldBe Map(cat -> upper)
    without.fetches(tx).cells.keySet shouldBe lower

    // a request of its own on the way does not bring them back
    val asking = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, ann).next(0)
    val refused = asking.planner.discard(tx, ann)
    refused.answers(asking.asks.head, Data).fetches(tx).cells shouldBe empty
  }

  "a fetch that is over" should "name who has the transaction with its blobs" taggedAs UnitTest in {
    val step = fresh().hears(ann, lower, tx).hears(bob, Whole, tx).begins(tx, ann).next(0)
    step.gaveUp.map(over => (over.hash, over.whole.keySet, over.parts.keySet)) shouldBe Seq((tx, Set(bob), Set(ann)))
  }

  it should "end by its age, with the cells it has, unless they are being checked" taggedAs UnitTest in {
    val started = fresh().hears(ann, All, tx).hears(bob, All, hash(2)).begins(tx, ann).begins(hash(2), bob)
    val step = started.next(0)
    val checked = step.planner.answers(step.asks.find(_.peer == bob).get, Data).checking(hash(2)).next(120000)
    checked.gaveUp.map(_.hash) shouldBe Seq(tx)
    checked.planner.fetches.keySet shouldBe Set(hash(2))
    checked.planner.requests shouldBe empty
  }

  it should "leave a late reply its request, and no bytes" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).begins(tx, ann).next(0)
    val pooled = step.planner.forget(Seq(tx))
    pooled.request(ann, step.asks.head.id).map(_.blobs) shouldBe Some(Map(tx -> 1))
    val after = pooled.answers(step.asks.head, Data)
    (after.reserved, after.fetches.size, after.holders.size, after.requests.size) shouldBe ((0L, 0, 0, 0))
    after.request(ann, step.asks.head.id) shouldBe None
  }

  "a transaction" should "be worth its body once its holders have enough cells between them" taggedAs UnitTest in {
    val half = fresh().hears(ann, lower, tx)
    half.fetchable(tx) shouldBe false
    half.hears(bob, lower, tx).fetchable(tx) shouldBe false
    half.hears(bob, cells(90 until 122), tx).fetchable(tx) shouldBe true
    half.hears(bob, Whole, tx).fetchable(tx) shouldBe false
    fresh().hears(ann, Data, tx).fetchable(tx) shouldBe true
  }

  it should "not start where there is no room, in all or of one sender, or twice" taggedAs UnitTest in {
    val one = BlobCells.BlobSize + 1L
    val planner =
      fresh(Limits(bytes = 3 * one, bytesPerSource = 2 * one)).begins(tx, ann).begins(hash(2), ann)
    planner.start(tx, bob, ByteString(1), 1L, 1, true, 0) shouldBe Left(NotStarted.UnderWay)
    planner.start(hash(3), ann, ByteString(1), 1L, 1, true, 0) shouldBe Left(NotStarted.NoRoom)
    fresh(Limits(fetchesPerSource = 1)).begins(tx, ann).start(hash(2), ann, ByteString(1), 1L, 1, true, 0) shouldBe
      Left(NotStarted.NoRoom)
    planner.begins(hash(3), bob).start(hash(4), cat, ByteString(1), 1L, 1, true, 0) shouldBe Left(NotStarted.NoRoom)
  }

  "announcements" should "push out only their own peer's oldest, and never one being fetched" taggedAs UnitTest in {
    val limits = Limits(hashesPerPeer = 2, hashes = 4)
    val planner = fresh(limits).hears(bob, All, tx, hash(2)).hears(ann, All, tx).begins(tx, ann)
    val more = planner.hears(ann, All, hash(3), hash(4), hash(5))
    more.holders.keySet shouldBe Set(tx, hash(2), hash(5))
    more.holders(tx).byPeer.keySet shouldBe Set(ann, bob)
  }

  "a peer" should "not be asked more often in a second than the limit" taggedAs UnitTest in {
    val limits = Limits(requestsPerSecond = 2)
    val parts = (1 to 3).map(n => hash(n) -> (Data + (64 + n)))
    val holding = parts.foldLeft(fresh(limits)) { case (p, (h, _)) => p.hears(ann, All, h).begins(h, ann) }
    // answered at once, one transaction at a time
    def turn(planner: Planner, now: Long): (Planner, Int) =
      val step = planner.next(now)
      val answered =
        step.asks.foldLeft(step.planner)((p, ask) => p.replied(ann, ask.id, Map(ask.hashes.head -> gives(Data))))
      (answered, step.asks.size)
    val (first, n1) = turn(holding, 0)
    val (second, n2) = turn(first, 1)
    val (third, n3) = turn(second, 2)
    (n1, n2, n3) shouldBe ((1, 1, 0))
    turn(third, 1001)._2 shouldBe 1
  }

  "a holder's silence" should "end a fetch only it could serve, and give back the room" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).begins(tx, ann).next(0)
    val late = step.planner.next(5000)
    late.asks shouldBe empty // not for other cells either
    late.gaveUp.map(_.hash) shouldBe Seq(tx)
    late.planner.reserved shouldBe 0
  }

  it should "not hold up cells that others can give in the place of its own" taggedAs UnitTest in {
    val limits = Limits(requestsPerPeer = 1)
    val silent =
      fresh(limits).hears(ann, All, hash(2)).begins(hash(2), ann).next(0).planner.next(5000).planner
    val step = silent.hears(ann, BitSet(5), tx).hears(bob, All - 5, tx).begins(tx, bob, 5000).next(5000)
    asked(step) shouldBe Map(bob -> (Data - 5 + 64))
  }

  "a silent peer that owes all the cells it may" should "be passed over at once for those who can give" taggedAs UnitTest in {
    val limits = Limits(cellsPerPeer = 128)
    val hashes = Seq(hash(2), hash(3))
    // one request, for all it may owe
    val silent = hashes.foldLeft(fresh(limits).hears(ann, All, hashes*))(_.begins(_, ann)).next(0)
    silent.asks.map(_.hashes.size) shouldBe Seq(2)
    // others are asked while it is not late yet
    asked(silent.planner.hears(ann, All, tx).hears(bob, All, tx).begins(tx, ann, 1).next(1)) shouldBe Map(bob -> Data)
    val late = silent.planner.next(5000).planner
    val halves = late.hears(ann, All, tx).hears(bob, lower, tx).hears(cat, upper, tx).begins(tx, ann, 5000).next(5000)
    asked(halves) shouldBe Map(bob -> lower, cat -> upper)
    // and with no one else the fetch is over
    late.hears(ann, All, tx).begins(tx, ann, 5000).next(5000).gaveUp.map(_.hash) shouldBe Seq(tx)
  }

  "a peer that owes as many cells as it may" should "be waited for while it is not late" taggedAs UnitTest in {
    val step =
      fresh(Limits(cellsPerPeer = 64)).hears(ann, All, tx, hash(2)).begins(tx, ann).begins(hash(2), ann).next(0)
    step.asks.map(_.hashes) shouldBe Seq(Vector(tx))
    step.gaveUp shouldBe empty
    step.planner.answers(step.asks.head, Data).next(1).asks.map(_.hashes) shouldBe Seq(Vector(hash(2)))
  }

  "the body" should "be asked of those with all the data cells, else of any once they have enough between them" taggedAs UnitTest in {
    val halves = fresh().hears(ann, lower, tx)
    halves.bodySources(tx, Set.empty, 0) shouldBe empty
    val both = halves.hears(bob, parity, tx)
    both.bodySources(tx, Set.empty, 0).keySet shouldBe Set(ann, bob)
    both.bodySources(tx, behind = Set(bob), 0) shouldBe empty
    both.hears(cat, All, tx).bodySources(tx, behind = Set(cat), 0).keySet shouldBe Set(ann, bob, cat)
    halves.hears(cat, All, tx).bodySources(tx, behind = Set(cat), 0).keySet shouldBe Set(cat)
    halves.hears(cat, Whole, tx).bodySources(tx, Set.empty, 0).keySet shouldBe Set(cat)
    // one that may not be asked, or did not give it, does not stand before the others
    val full = both.hears(cat, All, tx)
    full.bodySources(tx, Set.empty, 0).keySet shouldBe Set(cat)
    full.bodySources(tx, Set.empty, 0, _ != cat).keySet shouldBe Set(ann, bob)
    val unserved = full.bodyUnserved(tx, cat, 0)
    unserved.bodySources(tx, Set.empty, 0).keySet shouldBe Set(ann, bob)
    unserved.hears(cat, All, tx).bodySources(tx, Set.empty, 0).keySet shouldBe Set(ann, bob)
    unserved.bodySources(tx, Set.empty, Limits().unservedMillis).keySet shouldBe Set(cat)
  }

  "a holder in doubt" should "be asked after the others, unless the body is its own" taggedAs UnitTest in {
    val known = fresh().hears(ann, lower, tx).hears(bob, upper, tx).hears(cat, All, tx).doubt(tx, cat)
    asked(known.begins(tx, ann).next(0)) shouldBe Map(ann -> lower, bob -> upper)
    asked(known.begins(tx, cat).next(0)) shouldBe Map(cat -> Data)
    // but for what nobody else has
    asked(known.gone(bob).begins(tx, ann).next(0)) shouldBe Map(ann -> lower, cat -> upper)
  }

  "a fetch begun again" should "ask nobody for what it failed to give before" taggedAs UnitTest in {
    val step = fresh().hears(ann, lower, tx).hears(bob, upper, tx).doubt(tx, bob).begins(tx, ann).next(0)
    val short = step.asks.foldLeft(step.planner)((p, ask) => p.answers(ask, ask.cells - 40)).next(1)
    val over = short.gaveUp.head
    val again = short.planner.restored(over)
    again.fetchable(tx) shouldBe false
    again.holders(tx).byPeer(bob).cells shouldBe upper - 40
    again.holders(tx).byPeer(bob).doubted shouldBe true
    again.hears(cat, BitSet(40), tx).fetchable(tx) shouldBe true
  }

  "a transaction with as many holders as it may have" should "take one with all the data in the place of one with a part" taggedAs UnitTest in {
    val full = fresh(Limits(holdersPerHash = 2)).hears(ann, lower, tx).hears(bob, Whole, tx)
    full.hears(cat, All, tx).holders(tx).byPeer.keySet shouldBe Set(bob, cat)
    full.hears(cat, upper, tx).holders(tx).byPeer.keySet shouldBe Set(ann, cat)
  }

  "a holder withdrawn" should "be a stranger until it announces again" taggedAs UnitTest in {
    val left = fresh().hears(ann, All, tx).hears(bob, All, tx).withdrawn(tx, ann)
    left.holders(tx).byPeer.keySet shouldBe Set(bob)
    left.hears(ann, All, tx).holders(tx).byPeer(ann).available shouldBe All
  }

  "a refused peer" should "not be asked again when it comes back" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, ann).next(0)
    val back = step.planner.answers(step.asks.head, Data).checking(tx).gone(ann).discard(tx, ann).hears(ann, All, tx)
    asked(back.next(1)) shouldBe Map(bob -> Data)
    // nor waited for
    back.gone(bob).next(1).gaveUp.map(_.hash) shouldBe Seq(tx)
  }

  "without recovery, a fetch" should "ask for data cells only" taggedAs UnitTest in {
    val planner = fresh(Limits(recovery = false)).hears(ann, All - 5, tx)
    planner.fetchable(tx) shouldBe false
    planner.begins(tx, ann).next(0).gaveUp.map(_.hash) shouldBe Seq(tx)
  }

  "a fetch given up" should "name the other holders, those too far behind to be asked now too" taggedAs UnitTest in {
    val limits = Limits(requestsPerPeer = 1)
    val late = fresh(limits).hears(ann, All, hash(2)).begins(hash(2), ann).next(0).planner.next(5000).planner
    late.behind(ann, blobs = 1, now = 5000) shouldBe true
    late.behind(bob, blobs = 1, now = 5000) shouldBe false
    // not the source, where it alone was to be asked
    val alone = late.hears(ann, All, tx).begins(tx, ann, 5000, split = false).next(5000)
    alone.gaveUp shouldBe Seq(GaveUp(tx, Map.empty, Map.empty))
    val other = late.hears(ann, All, tx).hears(bob, All, tx).begins(tx, bob, 5000, split = false).next(5000)
    val (_, ask) = (other.gaveUp shouldBe empty, other.asks.head)
    other.planner.replied(bob, ask.id, Map.empty).next(5001).gaveUp.map(_.parts.keySet) shouldBe Seq(Set(ann))
  }

  "cells of one peer only" should "come from it, all or nothing, or the fetch is over" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, ann, split = false).next(0)
    val part = step.planner.answers(step.asks.head, lower)
    part.fetches(tx).cells shouldBe empty
    // the others are left to begin again with
    part.next(1).gaveUp.map(over => over.hash -> over.parts.keySet) shouldBe Seq(tx -> Set(bob))
    // a late reply is not taken for another's
    val late = step.planner.next(5000).planner.hears(bob, All, tx).begins(tx, bob, 5000, split = false)
    late.answers(step.asks.head, Data).fetches(tx).cells shouldBe empty
  }

  "a cancelled request" should "be asked again, of the same peer too, and its late reply be unknown" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).begins(tx, ann).next(0)
    val cancelled = step.planner.cancel(ann, step.asks.head.id)
    cancelled.request(ann, step.asks.head.id) shouldBe None
    asked(cancelled.next(1)) shouldBe Map(ann -> Data)
  }

  "a completed fetch" should "be there again when it could not be checked, and start over with another body" taggedAs UnitTest in {
    val step = fresh().hears(ann, All, tx).hears(bob, All, tx).begins(tx, ann).next(0)
    val checking = step.planner.answers(step.asks.head, Data).checking(tx)
    checking.completed shouldBe empty
    checking.unchecked(tx).isDone(tx) shouldBe true
    // for a while, past the age of a fetch
    val again = checking.next(120000).planner.unchecked(tx)
    again.next(120000).planner.isDone(tx) shouldBe true
    again.next(240000).gaveUp.map(_.hash) shouldBe Seq(tx)
    val stopped = checking.stop(tx)
    stopped.reserved shouldBe 0
    asked(stopped.begins(tx, bob).next(1)) shouldBe Map(bob -> Data)
  }

  "a transaction with as many holders as it may have" should "take another for one with nothing left to give" taggedAs UnitTest in {
    val full = fresh(Limits(holdersPerHash = 1)).hears(ann, All, tx)
    full.hears(bob, All, tx).holders(tx).byPeer.keySet shouldBe Set(ann)
    // or for one without cells
    fresh(Limits(holdersPerHash = 1)).hears(ann, Whole, tx).hears(bob, All, tx).holders(tx).byPeer.keySet shouldBe Set(
      bob
    )
    val step = full.begins(tx, ann).next(0)
    val none = step.planner.discard(tx, ann).hears(bob, All, tx)
    none.holders(tx).byPeer.keySet shouldBe Set(bob)
    asked(none.next(1)) shouldBe Map(bob -> Data)
  }

  "many announcements" should "leave nothing behind but the last of them" taggedAs UnitTest in {
    val limits = Limits(hashesPerPeer = 8)
    def many(from: Int, until: Int) =
      (from until until).map(n => ByteString(Array.tabulate[Byte](32)(i => if i < 4 then (n >> 8 * i).toByte else 0)))
    val few = many(1000, 1008).foldLeft(fresh(limits))(_.hears(ann, All, _))
    val after = many(0, 1008).foldLeft(fresh(limits))(_.hears(ann, All, _))
    after.holders.keySet shouldBe few.holders.keySet
    after.order.size shouldBe 8
    after.heldBy(ann).size shouldBe 8
  }

  /** A peer that has the cells, or says so: what it gives of those asked, if it answers. */
  private lazy val liar: Gen[Option[BitSet]] = Gen.option(someCells)

  "an honest holder" should "be asked in the end, whoever else says it has the cells, and no one twice for a cell" taggedAs UnitTest in {
    forAll(Gen.listOfN(5, liar), Gen.choose(0, 1000), minSuccessful(300)) { (liars, salt) =>
      val gives0 = liars.zipWithIndex.map((l, n) => PeerId(s"p$n") -> l).toMap + (PeerId("honest") -> Some(All))
      var planner = gives0.keys.foldLeft(fresh(salt = salt))(_.hears(_, All, tx)).begins(tx, PeerId("p0"))
      var before = Map.empty[PeerId, BitSet]
      var now = 0L
      while !planner.isDone(tx) && now <= 30000 do
        val step = planner.next(now)
        step.gaveUp shouldBe empty
        planner = step.asks.foldLeft(step.planner) { (p, ask) =>
          (before.getOrElse(ask.peer, BitSet.empty) & ask.cells) shouldBe empty
          before = before.updated(ask.peer, before.getOrElse(ask.peer, BitSet.empty) | ask.cells)
          gives0(ask.peer).fold(p)(has => p.answers(ask, ask.cells & has))
        }
        now += 1000
      planner.isDone(tx) shouldBe true
    }
  }

  // ---------------------------------------------------------------------------------------------------------------

  private enum Move:
    case Hear(peer: Int, tx: Int, cells: BitSet)
    case Start(tx: Int, source: Int, blobs: Int, split: Boolean)
    case Reply(which: Int, keep: BitSet, hashes: Int)
    case Leave(peer: Int)
    case Discard(tx: Int, peer: Int)
    case Forget(tx: Int)
    case Wait(millis: Int)

  private lazy val someCells: Gen[BitSet] = Gen.oneOf(
    Gen.oneOf(All, Data, lower, upper, parity, Whole),
    Gen.someOf(0 until 128).map(BitSet.fromSpecific(_))
  )
  private val move: Gen[Move] =
    val (peer, of) = (Gen.choose(0, 4), Gen.choose(0, 7))
    Gen.frequency(
      6 -> Gen.zip(peer, of, someCells).map(Move.Hear(_, _, _)),
      4 -> Gen.zip(of, peer, Gen.choose(1, 6), Gen.prob(0.9)).map(Move.Start(_, _, _, _)),
      6 -> Gen.zip(Gen.choose(0, 50), someCells, Gen.choose(0, 16)).map(Move.Reply(_, _, _)),
      1 -> peer.map(Move.Leave(_)),
      1 -> Gen.zip(of, peer).map(Move.Discard(_, _)),
      1 -> of.map(Move.Forget(_)),
      3 -> Gen.choose(0, 7000).map(Move.Wait(_))
    )

  "whatever happens, the planner" should "keep its limits, await no cell twice, and end every fetch" taggedAs UnitTest in {
    val limits = Limits(
      bytes = 20L * BlobCells.BlobSize,
      bytesPerSource = 12L * BlobCells.BlobSize,
      hashes = 6,
      hashesPerPeer = 4,
      holdersPerHash = 3,
      fetches = 5,
      fetchesPerSource = 3,
      cellsPerPeer = 700,
      requestsPerPeer = 2
    )
    def peer(n: Int): PeerId = PeerId(s"p$n")
    def holds(p: Planner): Unit =
      p.reserved should be <= limits.bytes
      p.fetches.values.groupBy(_.source).values.foreach(_.size should be <= limits.fetchesPerSource)
      p.requests.groupBy(_._1._1).values.foreach { all =>
        val cells = all.values.map(_.cellCount).toSeq
        (cells.size == 1 || cells.sum <= limits.cellsPerPeer) shouldBe true
      }
      p.heldBy.values.foreach(_.size should be <= limits.hashesPerPeer + p.fetches.size)
      p.holders.size should be <= limits.hashes + p.fetches.size
      p.holders.values.foreach(_.byPeer.size should be <= limits.holdersPerHash)
      // the indexes say the same
      p.holders.toSet.flatMap((h, known) => known.byPeer.map((q, holder) => (q, holder.place, h)).toSet) shouldBe
        p.heldBy.toSet.flatMap((q, hs) => hs.map((place, h) => (q, place, h)).toSet)
      p.order.toSet shouldBe p.holders.map((h, known) => known.place -> h).toSet
      p.requests.keys.groupBy(_._1).values.foreach(_.size should be <= limits.requestsPerPeer)
      p.fetches.foreach { (h, f) =>
        // each cell awaited is awaited from a request that is there, for it, and is not here already
        f.asked.foreach((cell, by) =>
          (p.requests(by).cells.contains(cell) && p.requests(by).blobs.contains(h)) shouldBe true
        )
        (f.asked.keySet & f.cells.keySet) shouldBe empty
        f.cells.values.map(_.peer).toSet & f.refused shouldBe empty
        f.cells.size should be <= 127
      }

    forAll(Gen.listOfN(60, move), minSuccessful(1000)) { moves =>
      val (planner, now) = moves.foldLeft((fresh(limits), 0L)) { case ((p, at), m) =>
        val time = m match
          case Move.Wait(millis) => at + millis
          case _                 => at
        val moved = m match
          case Move.Hear(n, h, of) => p.announced(peer(n), hash(h), 100, of)
          case Move.Start(h, n, blobs, split) =>
            p.start(hash(h), peer(n), ByteString.empty, 0L, blobs, split, at).getOrElse(p)
          case Move.Reply(which, keep, hashes) if p.requests.nonEmpty =>
            val ((from, id), request) = p.requests.toVector.sortBy(_._1._2).apply(which % p.requests.size)
            p.replied(from, id, request.blobs.keys.take(hashes).map(_ -> gives(request.cells & keep)).toMap)
          case Move.Discard(h, n) => p.discard(hash(h), peer(n))
          case Move.Leave(n)      => p.gone(peer(n))
          case Move.Forget(h)     => p.forget(Seq(hash(h)))
          case _                  => p
        holds(moved)
        val step = moved.next(time)
        holds(step.planner)
        // only holders are asked, for what they say they have
        step.asks.foreach(ask =>
          ask.hashes.foreach(h => ask.cells.subsetOf(moved.holders(h).byPeer(ask.peer).cells) shouldBe true)
        )
        step.gaveUp.foreach(over => step.planner.fetches.contains(over.hash) shouldBe false)
        (step.planner, time)
      }
      // no fetch without cells enough outlives its time, and no request
      val end = planner.next(now + 2 * limits.fetchMillis)
      end.planner.fetches shouldBe empty
      end.planner.reserved shouldBe 0
      end.planner.requests shouldBe empty
    }
  }
