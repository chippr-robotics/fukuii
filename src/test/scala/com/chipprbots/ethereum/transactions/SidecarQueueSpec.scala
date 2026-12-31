package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** The queue of blob transactions whose proofs are verified beside the pool, and the verifier's executor (B-1281). */
class SidecarQueueSpec extends AnyFlatSpec with Matchers:

  /** A job of `owner`'s for a transaction of its own, `id` its private key and its nonce. */
  private def job(owner: String, id: Int, blobs: Int = 1, key: Option[Int] = None): SidecarVerifier.Job =
    val nonce = id
    val signer = crypto.keyPairFromPrvKey(BigInt(key.getOrElse(id) + 1))
    val tx = LegacyTransaction(nonce, GasPrice(1), GasAmount(21000), Some(Address(42)), 0, ByteString.empty)
    SidecarVerifier.Job(
      SignedTransactionWithSender(SignedTransaction.sign(tx, signer, None), Address(signer)),
      ByteString.empty,
      blobs,
      PeerId(owner),
      owner,
      Timestamp(0L),
      fromCells = false,
      alternates = Vector.empty
    )

  private def announcement(peer: String) =
    PendingAnnouncements.Announcement(Transaction.Type03, BigInt(1), PeerId(peer))

  "SidecarQueue" should "start as many jobs as there are threads, and the next as one is finished" taggedAs UnitTest in {
    val queue = new SidecarQueue(2)
    val jobs = (0 until 3).map(job("a", _))
    jobs.foreach(queue.offer(_) shouldBe true)
    queue.next() shouldBe Some(jobs(0))
    queue.next() shouldBe Some(jobs(1))
    queue.next() shouldBe None
    queue.finish(jobs(1)) shouldBe Some(jobs(1))
    queue.next() shouldBe Some(jobs(2))
  }

  it should "give the peers turns, each peer's jobs in arrival order" taggedAs UnitTest in {
    val queue = new SidecarQueue(10)
    val a = (0 until 3).map(job("a", _))
    val b = (10 until 12).map(job("b", _))
    (a ++ b).foreach(queue.offer)
    Iterator.continually(queue.next()).takeWhile(_.isDefined).flatten.toSeq shouldBe Seq(a(0), b(0), a(1), b(1), a(2))
  }

  it should "start one job at a time that recovers blobs, and the others beside it" taggedAs UnitTest in {
    val queue = new SidecarQueue(3)
    val parity = (64 until 128).map(_ -> BlobFetchPlanner.Given(PeerId("p"), Nil)).toMap
    val slow = Seq(job("a", 0), job("b", 1)).map(_.copy(cells = parity))
    val quick = job("c", 2)
    (slow :+ quick).foreach(queue.offer(_) shouldBe true)
    queue.next() shouldBe Some(slow.head)
    queue.next() shouldBe Some(quick)
    queue.next() shouldBe None
    queue.finish(slow.head)
    queue.next() shouldBe Some(slow(1))
  }

  it should "hold no more blobs than its limits, in all and for one peer, and free them with their job" taggedAs UnitTest in {
    val queue = new SidecarQueue(1, maxBlobs = 10, maxBlobsPerPeer = 6)
    val first = job("a", 0, blobs = 6)
    queue.offer(first) shouldBe true
    queue.offer(job("a", 1)) shouldBe false
    queue.offer(job("b", 2, blobs = 5)) shouldBe false
    queue.offer(job("b", 3, blobs = 4)) shouldBe true
    queue.offer(job("c", 4)) shouldBe false
    queue.blobs shouldBe 10
    // under way still counts
    queue.next() shouldBe Some(first)
    queue.hasRoom("a", 1) shouldBe false
    queue.finish(first)
    queue.blobs shouldBe 4
    queue.hasRoom("a", 6) shouldBe true
    queue.hasRoom("a", 6, reserved = 1) shouldBe false
    queue.hasRoom("a", 6, reservedForOwner = 1) shouldBe false
  }

  it should "take one job a transaction, waiting or under way" taggedAs UnitTest in {
    val queue = new SidecarQueue(1)
    val one = job("a", 0)
    queue.offer(one) shouldBe true
    queue.offer(job("b", 0)) shouldBe false
    queue.next()
    queue.offer(job("b", 0)) shouldBe false
    queue.finish(one)
    queue.offer(job("b", 0)) shouldBe true
  }

  it should "know a verdict on a job it is not running from one it is" taggedAs UnitTest in {
    val queue = new SidecarQueue(1)
    val earlier = job("a", 0)
    val now = job("a", 0)
    queue.offer(now)
    queue.finish(now) shouldBe None
    queue.next()
    queue.finish(earlier) shouldBe None
    queue.finish(now) shouldBe Some(now)
    queue.finish(now) shouldBe None
  }

  it should "remember other announcers of a job, waiting or under way, a few at most, never its own peer" taggedAs UnitTest in {
    val queue = new SidecarQueue(1)
    val one = job("a", 0)
    queue.offer(one)
    Seq("a", "b", "b").foreach(p => queue.addAlternate(one.hash, announcement(p)))
    queue.next().map(_.alternates.map(_.peerId.value)) shouldBe Some(Vector("b"))
    Seq("c", "d", "e", "f").foreach(p => queue.addAlternate(one.hash, announcement(p)))
    queue.finish(one).map(_.alternates.map(_.peerId.value)) shouldBe Some(Vector("b", "c", "d", "e"))
  }

  it should "give up a peer's waiting jobs, and leave those under way" taggedAs UnitTest in {
    val queue = new SidecarQueue(1)
    val a = (0 until 3).map(job("a", _))
    val b = job("b", 10)
    (a :+ b).foreach(queue.offer)
    queue.next() shouldBe Some(a(0))
    queue.dropWaiting(PeerId("a")) shouldBe a.tail
    queue.blobs shouldBe 2
    queue.finish(a(0)) shouldBe Some(a(0))
    queue.next() shouldBe Some(b)
  }

  it should "forget everything when cleared, a job under way included" taggedAs UnitTest in {
    val queue = new SidecarQueue(1)
    val jobs = (0 until 2).map(job("a", _))
    jobs.foreach(queue.offer)
    queue.next() shouldBe Some(jobs(0))
    queue.clear()
    queue.blobs shouldBe 0
    queue.next() shouldBe None
    queue.finish(jobs(0)) shouldBe None
    queue.offer(jobs(0)) shouldBe true
  }

  it should "do one sender's jobs one after the other, and others' meanwhile" taggedAs UnitTest in {
    val queue = new SidecarQueue(3)
    val first = job("a", 0, key = Some(7))
    val second = job("a", 1, key = Some(7))
    val same = job("b", 2, key = Some(7))
    val other = job("a", 3)
    Seq(first, second, same, other).foreach(queue.offer(_) shouldBe true)
    queue.next() shouldBe Some(first)
    queue.next() shouldBe Some(other)
    queue.next() shouldBe None
    queue.finish(first)
    queue.next() shouldBe Some(same)
    queue.finish(same)
    queue.next() shouldBe Some(second)
  }

  "SidecarVerifier.onExecutor" should "complete when the check throws, and when the executor is shut down" taggedAs UnitTest in {
    val executor = SidecarVerifier.newExecutor(1)
    val verifier = SidecarVerifier.onExecutor(ExecutionContext.fromExecutorService(executor))(_ =>
      throw new NoClassDefFoundError("kzg")
    )
    def verdict = Await.ready(verifier.verify(job("a", 0)), 10.seconds).value.map(_.isFailure)
    verdict shouldBe Some(true)
    // the thread that died of it was replaced
    verdict shouldBe Some(true)
    executor.shutdownNow()
    verdict shouldBe Some(true)
  }
