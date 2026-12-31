package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.BlobVersionedHash
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.testing.Tags.UnitTest

class BlobEvictionSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:
  import BlobEviction.*

  private val fees = Fees(base = 1000, blob = 1000)

  /** A transaction of one byte's sidecar, unless `bytes` says otherwise, whose fee caps pay [[fees]]. */
  private def entry(
      sender: Int,
      nonce: Int = 0,
      tip: Int = 1,
      feeCap: Int = 1000,
      blobFeeCap: Int = 1000,
      arrival: Long = 0,
      bytes: Long = 1
  ): Entry =
    val tx = BlobTransaction(
      chainId = 1,
      nonce = nonce,
      maxPriorityFeePerGas = tip,
      maxFeePerGas = feeCap,
      gasLimit = GasAmount(21000),
      receivingAddress = Some(Address(42)),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = blobFeeCap,
      blobVersionedHashes = List(BlobVersionedHash(ByteString(Array.fill[Byte](32)(1))))
    )
    Entry(ByteString(s"$sender/$nonce/$arrival"), Address(sender), tx, bytes, arrival)

  private def evicted(
      entries: Seq[Entry],
      keep: Long,
      funds: Address => Option[Funds] = _ => None,
      at: Option[Fees] = Some(fees)
  ): Seq[Entry] =
    toFit(entries, keep, at, funds)

  "Blob eviction" should "evict nothing within the budget, and not read the fees for it" taggedAs UnitTest in {
    toFit(Seq(entry(1), entry(2)), 2, fail("fees read"), _ => None) shouldBe empty
  }

  it should "take the lowest tip first, among those the next block can pay for" taggedAs UnitTest in {
    val Seq(a, b, c) = Seq(entry(1, tip = 3), entry(2, tip = 1), entry(3, tip = 2)): @unchecked
    evicted(Seq(a, b, c), keep = 2) shouldBe Seq(b)
    evicted(Seq(a, b, c), keep = 1) shouldBe Seq(b, c)
  }

  it should "take what is furthest from payable first, by either fee, whatever its tip" taggedAs UnitTest in {
    val pays = entry(1, tip = 1)
    val near = entry(2, tip = 100, feeCap = 900)
    val far = entry(3, tip = 200, blobFeeCap = 10)
    evicted(Seq(far, near, pays), keep = 1) shouldBe Seq(far, near)
    // with no head to read, by the tip
    evicted(Seq(far, near, pays), keep = 1, at = None) shouldBe Seq(pays, near)
  }

  it should "count fee caps about as far from payable the same, so that the tip decides" taggedAs UnitTest in {
    stepsShort(1000, 1000) shouldBe 0
    stepsShort(999, 1000) shouldBe 1
    stepsShort(700, 1000) shouldBe stepsShort(650, 1000)
    stepsShort(0, BigInt(10).pow(30)) should be > stepsShort(1, 1000)
  }

  it should "take what the chain cannot include first: past a nonce gap, or past the balance" taggedAs UnitTest in {
    val gapped = entry(1, nonce = 5, tip = 1000)
    val unfunded = entry(2, tip = 1000)
    val plain = entry(3, tip = 1)
    val funds = Map(
      Address(1) -> Funds(nonce = 0, balance = BigInt(10).pow(18)),
      Address(2) -> Funds(nonce = 0, balance = 1),
      Address(3) -> Funds(nonce = 0, balance = BigInt(10).pow(18))
    )
    evicted(Seq(gapped, plain), keep = 1, funds.get) shouldBe Seq(gapped)
    evicted(Seq(unfunded, plain), keep = 1, funds.get) shouldBe Seq(unfunded)
    // a sender whose account was not read is taken at its lowest nonce
    evicted(Seq(gapped, plain), keep = 1) shouldBe Seq(plain)
  }

  it should "weigh a frame transaction's one fee budget against both fees" taggedAs UnitTest in {
    def frame(sender: Int, budget: BigInt => BigInt): Entry =
      val hashes = List(BlobVersionedHash(ByteString(Array.fill[Byte](32)(1))))
      val tx = FrameTransaction(1, Vector.empty, 0, Address(sender), Vector.empty, 0, 1, hashes)
      Entry(ByteString(s"frame $sender"), Address(sender), tx.copy(maxFee = budget(required(tx))), 1, 0)
    def required(tx: FrameTransaction): BigInt = FrameTransaction.requiredMaxFee(tx, fees.base, fees.blob)
    val (pays, short) = (frame(1, identity), frame(2, _ - 1))
    evicted(Seq(short, pays), keep = 1) shouldBe Seq(short)
    evicted(Seq(pays, short), keep = 1) shouldBe Seq(short)
  }

  it should "rank no transaction above an earlier nonce of its sender" taggedAs UnitTest in {
    val held = Seq(entry(1, nonce = 0, tip = 1), entry(1, nonce = 1, tip = 1000))
    evicted(held :+ entry(2, tip = 2), keep = 2) shouldBe Seq(held(1))
  }

  it should "hold no transaction back for one before it whose nonce is used" taggedAs UnitTest in {
    val (used, next) = (entry(1, nonce = 0, tip = 5), entry(1, nonce = 1, tip = 5))
    val other = entry(2, tip = 2)
    val funds = Map(Address(1) -> Funds(nonce = 1, balance = BigInt(10).pow(9)))
    evicted(Seq(used, next, other), keep = 2, funds.get) shouldBe Seq(other)
  }

  it should "take the newest first between equals, a sender's later nonces before its earlier" taggedAs UnitTest in {
    val old = entry(1, arrival = 1)
    val newer = entry(2, arrival = 2)
    evicted(Seq(newer, old), keep = 1) shouldBe Seq(newer)
    // a newcomer at a sender's earlier nonce costs that sender's later one its place, not another sender
    val tail = entry(1, nonce = 1, arrival = 1)
    val filler = entry(1, nonce = 0, arrival = Long.MaxValue)
    evicted(Seq(tail, newer, filler), keep = 2) shouldBe Seq(tail)
  }

  it should "keep to the budget, leave no nonce gap, and evict no more than it must" taggedAs UnitTest in {
    val entries = for
      count <- Gen.choose(1, 30)
      drawn <- Gen.listOfN(
        count,
        for
          sender <- Gen.choose(1, 5)
          nonce <- Gen.choose(0, 8)
          tip <- Gen.choose(1, 4)
          feeCap <- Gen.oneOf(10, 900, 1000)
          bytes <- Gen.choose(1L, 6L)
        yield (sender, nonce, tip, feeCap, bytes)
      )
    yield drawn.distinctBy((sender, nonce, _, _, _) => (sender, nonce)).zipWithIndex.map {
      case ((sender, nonce, tip, feeCap, bytes), i) =>
        entry(sender, nonce, tip, feeCap, arrival = i.toLong, bytes = bytes)
    }
    val funds = Gen.option(Gen.choose(0, 3).map(n => Funds(n, BigInt(10).pow(9))))
    forAll(entries, Gen.choose(0L, 60L), funds) { (held, budget, account) =>
      val out = evicted(held, budget, _ => account)
      val left = held.diff(out)
      left.map(_.bytes).sum should be <= budget
      if out.nonEmpty then (left :+ out.last).map(_.bytes).sum should be > budget
      // of each sender, only its last nonces left
      for
        gone <- out
        kept <- left if kept.sender == gone.sender
      do gone.tx.nonce should be > kept.tx.nonce
      evicted(held.reverse, budget, _ => account) shouldBe out
    }
  }
