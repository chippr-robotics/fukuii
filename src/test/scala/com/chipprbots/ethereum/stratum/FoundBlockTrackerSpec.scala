package com.chipprbots.ethereum.stratum

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.Future

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.events.BlockState
import com.chipprbots.ethereum.stratum.events.EventOutbox.FoundChange
import com.chipprbots.ethereum.stratum.events.OutboxError
import com.chipprbots.ethereum.stratum.events.PoolEventBody
import com.chipprbots.ethereum.stratum.events.PoolEventBody.BlockStatus
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7 (T069): the found-block tracker of research R-13. A found block is judged canonical, uncle (with its
  * nephew) or orphaned at the depth checkpoints {1, 7, 32, 64, 128} below `status-final-depth`, and at it; a head that
  * jumps several checkpoints is judged once; settled blocks are kept up to a bound; every change rides in its event's
  * batch as an `f` record, from which a restart resumes.
  */
class FoundBlockTrackerSpec extends AnyFlatSpec with Matchers:

  private val miner = Address("0x00000000000000000000000000000000000c0ffe")

  private def hash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))

  private def found(height: Int, h: ByteString): PoolEventBody.BlockFound =
    PoolEventBody.BlockFound(h, BigInt(height), h, ByteString(Array.fill[Byte](8)(1)), h, miner, "s1", miner, "rig")

  private class Fixture(finalDepth: Int = 128, maxKept: Int = 1000, restored: Seq[FoundBlock] = Nil):
    val canonical: mutable.Map[BigInt, ByteString] = mutable.Map.empty[BigInt, ByteString]
    val ommers: mutable.Map[ByteString, Seq[ByteString]] =
      mutable.Map.empty[ByteString, Seq[ByteString]]
    val appended: mutable.ArrayBuffer[(PoolEventBody, Seq[FoundChange])] =
      mutable.ArrayBuffer.empty[(PoolEventBody, Seq[FoundChange])]
    val chain: FoundBlockTracker.Chain = new FoundBlockTracker.Chain:
      def canonicalHash(height: BigInt): Option[ByteString] = canonical.get(height)
      def ommersOf(h: ByteString): Seq[ByteString] = ommers.getOrElse(h, Nil)
    val tracker = new FoundBlockTracker(
      (body, changes) =>
        appended += body -> changes
        Future.successful(Right(appended.size.toLong)): Future[Either[OutboxError, Long]]
      ,
      chain,
      finalDepth,
      restored,
      maxKept
    )
    def statuses: Vector[BlockStatus] = appended.collect { case (s: BlockStatus, _) => s }.toVector

  "The tracker's lock-free counts" should "still mirror its blocks when an append or a read of the chain throws" taggedAs UnitTest in {
    var failAppend = false
    val tracker = new FoundBlockTracker(
      (_, _) =>
        if failAppend then throw new IllegalStateException("the outbox is closed")
        Future.successful(Right(1L)): Future[Either[OutboxError, Long]]
      ,
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt): Option[ByteString] = Some(hash(1))
        def ommersOf(h: ByteString): Seq[ByteString] = Nil
      ,
      128
    )
    tracker.found(found(100, hash(1)), 5L)
    failAppend = true
    an[IllegalStateException] should be thrownBy tracker.found(found(101, hash(2)), 9L)
    // the block is not held (B-897: held only once the outbox took it), and the counts and the newest say so
    tracker.snapshot(None, 10).size shouldBe 1
    tracker.followingByStatus shouldBe Map("pending" -> 1)
    tracker.newest.map(_.height) shouldBe Some(BigInt(100))
    // a retry is told, not taken for a repeat
    failAppend = false
    tracker.found(found(101, hash(2)), 9L).value.flatMap(_.toOption) shouldBe Some(Right(1L))
    tracker.snapshot(None, 10).size shouldBe 2
    tracker.followingByStatus shouldBe Map("pending" -> 2)
    tracker.newest.map(_.height) shouldBe Some(BigInt(101))
    // a block found earlier, handed in later, does not displace the newest
    tracker.found(found(99, hash(3)), 1L)
    tracker.newest.map(_.height) shouldBe Some(BigInt(101))
    // block 100 is judged (its append succeeds, so the map changes) before the chain read for 101 throws
    var reads = 0
    val judged = new FoundBlockTracker(
      (_, _) => Future.successful(Right(1L)): Future[Either[OutboxError, Long]],
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt): Option[ByteString] =
          reads += 1
          if reads > 1 then throw new IllegalStateException("the chain read failed") else Some(hash(1))
        def ommersOf(h: ByteString): Seq[ByteString] = Nil
      ,
      128
    )
    judged.found(found(100, hash(1)), 1L)
    judged.found(found(101, hash(2)), 2L)
    an[IllegalStateException] should be thrownBy judged.onHead(BigInt(102))
    judged.followingByStatus shouldBe Map("canonical" -> 1, "pending" -> 1)
  }

  "A found block" should "be judged canonical at each checkpoint, then settled at the final depth" taggedAs UnitTest in {
    val f = new Fixture()
    f.canonical(BigInt(100)) = hash(1)
    f.tracker.found(found(100, hash(1)), 1L)
    f.tracker.snapshot(None, 10).map(_.statusLabel) shouldBe Seq("pending")
    f.tracker.followingByStatus shouldBe Map("pending" -> 1)
    f.tracker.onHead(BigInt(101))
    f.tracker.followingByStatus shouldBe Map("canonical" -> 1)
    (102 to 300).foreach(h => f.tracker.onHead(BigInt(h)))
    // settled: no longer followed, so stratum_found_block_status no longer counts it
    f.tracker.followingByStatus shouldBe empty
    f.statuses.map(_.depth) shouldBe Vector(1L, 7L, 32L, 64L, 128L)
    all(f.statuses.map(_.status)) shouldBe BlockState.Canonical
    f.tracker.following shouldBe 0
    f.tracker.snapshot(None, 10).map(b => (b.statusLabel, b.depth, b.settled)) shouldBe Seq(("canonical", 128L, true))
  }

  it should "be judged an uncle, naming the nephew that includes it" taggedAs UnitTest in {
    val f = new Fixture()
    f.canonical(BigInt(100)) = hash(2)
    f.canonical(BigInt(101)) = hash(3)
    f.canonical(BigInt(102)) = hash(4)
    f.ommers(hash(4)) = Seq(hash(1))
    f.tracker.found(found(100, hash(1)), 1L)
    f.tracker.onHead(BigInt(102))
    f.statuses.map(s => (s.status, s.includedIn)) shouldBe Vector((BlockState.Uncle, Some(hash(4))))
  }

  it should "be judged orphaned where neither the chain nor an ommer list holds it" taggedAs UnitTest in {
    val f = new Fixture()
    f.canonical(BigInt(100)) = hash(2)
    f.tracker.found(found(100, hash(1)), 1L)
    f.tracker.onHead(BigInt(101))
    f.statuses.map(_.status) shouldBe Vector(BlockState.Orphaned)
  }

  it should "tell a status that changes at the next checkpoint" taggedAs UnitTest in {
    val f = new Fixture()
    f.canonical(BigInt(100)) = hash(1)
    f.tracker.found(found(100, hash(1)), 1L)
    f.tracker.onHead(BigInt(101))
    // a reorg replaces it before depth 7
    f.canonical(BigInt(100)) = hash(9)
    f.tracker.onHead(BigInt(107))
    f.statuses.map(s => (s.depth, s.status)) shouldBe Vector((1L, BlockState.Canonical), (7L, BlockState.Orphaned))
  }

  it should "be judged once, at the deepest checkpoint passed, where the head jumps" taggedAs UnitTest in {
    val f = new Fixture()
    f.canonical(BigInt(100)) = hash(1)
    f.tracker.found(found(100, hash(1)), 1L)
    f.tracker.onHead(BigInt(140))
    f.statuses.map(_.depth) shouldBe Vector(40L)
    f.tracker.snapshot(None, 1).head.depth shouldBe 32L
    f.tracker.onHead(BigInt(141))
    f.statuses.size shouldBe 1
  }

  it should "use the checkpoints below a smaller final depth, then the final depth" taggedAs UnitTest in {
    val f = new Fixture(finalDepth = 10)
    f.tracker.checkpoints shouldBe Vector(1L, 7L, 10L)
    f.canonical(BigInt(100)) = hash(1)
    f.tracker.found(found(100, hash(1)), 1L)
    (101 to 120).foreach(h => f.tracker.onHead(BigInt(h)))
    f.statuses.map(_.depth) shouldBe Vector(1L, 7L, 10L)
    f.tracker.following shouldBe 0
  }

  it should "write its record with its block.found and each block.status, and resume from them" taggedAs UnitTest in {
    val f = new Fixture()
    f.canonical(BigInt(100)) = hash(1)
    f.tracker.found(found(100, hash(1)), 42L)
    f.tracker.onHead(BigInt(107))
    val records = f.appended.toVector.map(_._2.collect { case p: FoundChange.Put => p })
    records.map(_.size) shouldBe Vector(1, 1)
    val last = records.last.head
    val restored = FoundBlockTracker.decode(last.key, last.value).get
    restored shouldBe FoundBlock(hash(1), BigInt(100), "s1", miner, "rig", 42L, Some(BlockState.Canonical), 7L, false)
    // a restart resumes at the next checkpoint, never telling depth 7 again
    val again = new Fixture(restored = Seq(restored))
    again.canonical(BigInt(100)) = hash(1)
    again.tracker.onHead(BigInt(110))
    again.statuses shouldBe empty
    again.tracker.onHead(BigInt(132))
    again.statuses.map(_.depth) shouldBe Vector(32L)
  }

  it should "read a pending record back as pending, and refuse a record it cannot read" taggedAs UnitTest in {
    val block = FoundBlock(hash(5), BigInt(7), "s", miner, "w", 1L, None, 0L, false)
    FoundBlockTracker.decode(FoundBlockTracker.key(block), FoundBlockTracker.encode(block)) shouldBe Some(block)
    FoundBlockTracker.decode(FoundBlockTracker.key(block), "{}".getBytes) shouldBe None
    FoundBlockTracker.decode(Array[Byte](1), FoundBlockTracker.encode(block)) shouldBe None
  }

  it should "forget the oldest settled blocks past its bound, removing their records in the same batch" taggedAs UnitTest in {
    val f = new Fixture(finalDepth = 1, maxKept = 2)
    (1 to 2).foreach { n =>
      f.canonical(BigInt(n)) = hash(n)
      f.tracker.found(found(n, hash(n)), n.toLong)
    }
    f.tracker.onHead(BigInt(10))
    f.tracker.following shouldBe 0
    f.canonical(BigInt(20)) = hash(20)
    f.tracker.found(found(20, hash(20)), 20L)
    val removed = f.appended.last._2.collect { case r: FoundChange.Remove => r.key.toSeq }
    val first = FoundBlock(hash(1), BigInt(1), "s1", miner, "rig", 1L, None, 0L, false)
    removed shouldBe Seq(FoundBlockTracker.key(first).toSeq)
    f.tracker.snapshot(None, 10).map(_.height) shouldBe Seq(BigInt(2), BigInt(20))
  }

  it should "page pool_foundBlocks from a height, lowest first" taggedAs UnitTest in {
    val f = new Fixture()
    Seq(30, 10, 20).foreach(n => f.tracker.found(found(n, hash(n)), n.toLong))
    f.tracker.snapshot(None, 10).map(_.height) shouldBe Seq(BigInt(10), BigInt(20), BigInt(30))
    f.tracker.snapshot(Some(BigInt(15)), 1).map(_.height) shouldBe Seq(BigInt(20))
  }

  "A block told twice" should "be appended once, and keep its status (B-897)" taggedAs UnitTest in {
    val f = new Fixture()
    f.tracker.found(found(100, hash(1)), 1L)
    f.canonical(BigInt(100)) = hash(1)
    f.tracker.onHead(BigInt(101))
    f.tracker.found(found(100, hash(1)), 2L).value.flatMap(_.toOption) shouldBe Some(Right(0L))
    f.appended.collect { case (b: PoolEventBody.BlockFound, _) => b } should have size 1
    f.tracker.snapshot(None, 10).map(_.statusLabel) shouldBe Seq("canonical")
    // another block at the same height is its own
    f.tracker.found(found(100, hash(2)), 3L)
    f.appended.collect { case (b: PoolEventBody.BlockFound, _) => b } should have size 2
  }

  "A block whose commit fails" should "not be held, so a retry of it is told (B-897)" taggedAs UnitTest in {
    var refuse = true
    val appended = mutable.ArrayBuffer.empty[PoolEventBody]
    val tracker = new FoundBlockTracker(
      (body, _) =>
        if refuse then Future.successful(Left(OutboxError.Closed)): Future[Either[OutboxError, Long]]
        else
          appended += body
          Future.successful(Right(appended.size.toLong)): Future[Either[OutboxError, Long]]
      ,
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt): Option[ByteString] = None
        def ommersOf(h: ByteString): Seq[ByteString] = Nil
      ,
      128
    )
    tracker.found(found(100, hash(1)), 1L).value.flatMap(_.toOption) shouldBe Some(Left(OutboxError.Closed))
    tracker.snapshot(None, 10) shouldBe empty
    tracker.followingByStatus shouldBe Map.empty
    tracker.newest shouldBe None
    refuse = false
    tracker.found(found(100, hash(1)), 2L).value.flatMap(_.toOption) shouldBe Some(Right(1L))
    appended should have size 1
    tracker.snapshot(None, 10).map(_.height) shouldBe Seq(BigInt(100))
  }
