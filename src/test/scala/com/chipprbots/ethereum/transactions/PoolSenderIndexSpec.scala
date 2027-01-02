package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** What the pool keeps by sender and by lifetime as transactions enter and leave (#1675, B-1344). */
class PoolSenderIndexSpec extends AnyFlatSpec with Matchers:

  private def tx(nonce: Int): Transaction =
    LegacyTransaction(nonce, GasPrice(1), GasAmount(21000), Some(Address(42)), 0, ByteString.empty)

  private def hash(i: Int): ByteString = ByteString(java.nio.ByteBuffer.allocate(32).putInt(28, i).array())

  private val alice = Address(1)
  private val bob = Address(2)

  /** A pool of `size` txs, alternating between alice and bob; tx i has hash(i) and nonce i. */
  private def pool(size: Int): Seq[(Address, ByteString, Transaction)] =
    (0 until size).map(i => (if i % 2 == 0 then alice else bob, hash(i), tx(i)))

  private def indexOf(pooled: Seq[(Address, ByteString, Transaction)]): PoolSenderIndex =
    val index = new PoolSenderIndex
    pooled.foreach((sender, hash, tx) => index.add(sender, hash, tx))
    index

  "PoolSenderIndex" should "give each sender's transactions, leaving out the one being admitted" taggedAs UnitTest in {
    val index = indexOf(pool(6))
    index.pooledFrom(alice, excluding = Some(hash(2))) shouldBe Seq(tx(0), tx(4))
    index.pooledFrom(bob) shouldBe Seq(tx(1), tx(3), tx(5))
    index.pooledFrom(Address(3)) shouldBe empty
    index.highestNonce(alice) shouldBe Some(BigInt(4))
    index.highestNonce(Address(3)) shouldBe None
  }

  it should "give nothing of a transaction that left, and hold one entry per hash" taggedAs UnitTest in {
    val index = indexOf(pool(6))
    index.add(alice, hash(4), tx(4))
    index.remove(alice, hash(4))
    index.remove(alice, hash(99))
    index.pooledFrom(alice) shouldBe Seq(tx(0), tx(2))
    index.highestNonce(alice) shouldBe Some(BigInt(2))
    index.pooledAt(alice, 4, excluding = hash(9)) shouldBe None
  }

  it should "find what a transaction at a sender and nonce would replace" taggedAs UnitTest in {
    val frame = FrameTransaction(1, Vector.empty, 3, alice, Vector.empty, 1, 1, Nil)
    val index = indexOf(Seq((alice, hash(0), tx(0)), (alice, hash(1), frame), (bob, hash(2), tx(3))))
    index.pooledFrameAt(alice, 3, excluding = hash(9)) shouldBe Some(hash(1))
    index.pooledFrameAt(alice, 3, excluding = hash(1)) shouldBe None
    index.pooledFrameAt(alice, 0, excluding = hash(9)) shouldBe None
    index.pooledAt(alice, 0, excluding = hash(9)) shouldBe Some(hash(0))
    index.pooledFrameAt(bob, 3, excluding = hash(9)) shouldBe None
    index.allAt(alice, 3, excluding = hash(9)) shouldBe Seq(hash(1))
    index.allAt(alice, 3, excluding = hash(1)) shouldBe empty
  }

  it should "know an authority until the last transaction that names it leaves" taggedAs UnitTest in {
    val index = new PoolSenderIndex
    val carol = Address(3)
    index.add(alice, hash(0), tx(0), Seq(carol, carol))
    index.add(bob, hash(1), tx(1), Seq(carol))
    index.add(bob, hash(1), tx(1), Seq(carol))
    index.remove(alice, hash(0))
    index.authorizes(carol) shouldBe true
    index.remove(bob, hash(1))
    index.authorizes(carol) shouldBe false
  }

  it should "agree with a scan of the pool after any run of additions and removals" taggedAs UnitTest in {
    val random = new Random(1344)
    val index = new PoolSenderIndex
    val live = mutable.LinkedHashMap.empty[ByteString, (Address, Transaction, Seq[Address])]
    (1 to 3000).foreach { step =>
      if live.nonEmpty && random.nextInt(5) < 2 then
        val (h, (sender, _, _)) = live.toVector(random.nextInt(live.size))
        live -= h
        index.remove(sender, h)
      else
        val (sender, t) = (Address(random.nextInt(8)), tx(random.nextInt(20)))
        val named = Seq.fill(random.nextInt(3))(Address(100 + random.nextInt(4)))
        live += hash(step) -> (sender, t, named)
        index.add(sender, hash(step), t, named)
      (0 until 8).map(Address(_)).foreach { a =>
        val own = live.values.collect { case (`a`, t, _) => t }.toSeq
        index.pooledFrom(a) shouldBe own
        index.highestNonce(a) shouldBe own.map(_.nonce).maxOption
      }
      (100 until 104).map(Address(_)).foreach(a => index.authorizes(a) shouldBe live.values.exists(_._3.contains(a)))
    }
  }

  "PoolExpiries" should "give those due, and only while they are held" taggedAs UnitTest in {
    val expiries = new PoolExpiries
    expiries.add(10, hash(0))
    expiries.add(10, hash(1))
    expiries.add(20, hash(2))
    expiries.at(9) shouldBe empty
    expiries.at(10).toSet shouldBe Set(hash(0), hash(1))
    expiries.remove(10, hash(0))
    expiries.remove(20, hash(0)) // not held there
    expiries.at(20).toSet shouldBe Set(hash(1), hash(2))
  }
