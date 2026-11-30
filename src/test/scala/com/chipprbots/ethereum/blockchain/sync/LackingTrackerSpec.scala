package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.*

/** B-552: the record of which peers are passed over for which hashes, each entry for a limited time. */
class LackingTrackerSpec extends AnyFlatSpec with Matchers:

  private val peerA = PeerId("a")
  private val peerB = PeerId("b")
  private val h1 = ByteString("h1")
  private val h2 = ByteString("h2")
  private val h3 = ByteString("h3")

  private class Clocked(ttl: FiniteDuration = 10.seconds, maxEntries: Int = LackingTracker.MaxEntries):
    var now: Long = 1000L
    val tracker = new LackingTracker(() => now, ttl, maxEntries)

  "LackingTracker" should "pass a peer over for the hashes marked, and only for those, and only for that peer" taggedAs UnitTest in {
    val c = new Clocked()
    c.tracker.mark(peerA, Seq(h1, h2))
    c.tracker.isLacking(peerA, h1) shouldBe true
    c.tracker.isLacking(peerA, h2) shouldBe true
    c.tracker.isLacking(peerA, h3) shouldBe false
    c.tracker.isLacking(peerB, h1) shouldBe false
    c.tracker.isLackingAny(peerA, Seq(h3, h2)) shouldBe true
    c.tracker.isLackingAny(peerA, Seq(h3)) shouldBe false
    c.tracker.peersLackingAny(Seq(h2, h3)) shouldBe Set(peerA)
    c.tracker.isEmptyFor(peerB) shouldBe true
    c.tracker.isEmptyFor(peerA) shouldBe false
  }

  it should "stop passing a peer over once the time has lapsed, to the millisecond" taggedAs UnitTest in {
    val c = new Clocked(ttl = 10.seconds)
    c.tracker.mark(peerA, Seq(h1))
    c.now += 9999
    c.tracker.isLacking(peerA, h1) shouldBe true
    c.now += 1
    c.tracker.isLacking(peerA, h1) shouldBe false
    c.tracker.peersLackingAny(Seq(h1)) shouldBe empty
  }

  it should "start the time afresh when the same hash is marked again" taggedAs UnitTest in {
    val c = new Clocked(ttl = 10.seconds)
    c.tracker.mark(peerA, Seq(h1))
    c.now += 8000
    c.tracker.mark(peerA, Seq(h1))
    c.now += 8000
    c.tracker.isLacking(peerA, h1) shouldBe true
  }

  it should "forget a peer that is gone" taggedAs UnitTest in {
    val c = new Clocked()
    c.tracker.mark(peerA, Seq(h1))
    c.tracker.mark(peerB, Seq(h1))
    c.tracker.forget(peerA)
    c.tracker.isLacking(peerA, h1) shouldBe false
    c.tracker.isEmptyFor(peerA) shouldBe true
    c.tracker.isLacking(peerB, h1) shouldBe true
  }

  it should "drop entries that have lapsed before it grows past its bound" taggedAs UnitTest in {
    val c = new Clocked(ttl = 10.seconds, maxEntries = 2)
    c.tracker.mark(peerA, Seq(h1, h2))
    c.now += 10000 // both have lapsed
    c.tracker.mark(peerB, Seq(h3)) // at the bound: the lapsed ones are dropped first
    c.tracker.isEmptyFor(peerA) shouldBe true
    c.tracker.isLacking(peerB, h3) shouldBe true
  }
