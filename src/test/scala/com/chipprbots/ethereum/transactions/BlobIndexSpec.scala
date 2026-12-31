package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** Blob transactions in network form whose blobs are a few bytes: the index reads a sidecar's parts and checks no
  * proof.
  */
object BlobIndexFixtures:
  def hash(i: Int): ByteString = ByteString(1.toByte) ++ ByteString(Array.fill[Byte](31)(i.toByte))
  def blob(i: Int): ByteString = ByteString(Array.fill[Byte](8)(i.toByte))
  def commitment(i: Int): ByteString = ByteString(Array.fill[Byte](48)((i + 100).toByte))
  def proofs(i: Int, version: Int): Seq[ByteString] =
    Seq.tabulate(if version == 1 then 128 else 1)(cell => ByteString(i.toByte, cell.toByte))

  def networkForm(blobs: Seq[Int], version: Int): ByteString =
    networkForm(blobs.map(blob), blobs.map(commitment), blobs.flatMap(proofs(_, version)), version)

  def networkForm(
      blobs: Seq[ByteString],
      commitments: Seq[ByteString],
      proofs: Seq[ByteString],
      version: Int
  ): ByteString =
    def list(items: Seq[ByteString]): RLPEncodeable = RLPList(items.map(b => RLPValue(b.toArray[Byte]))*)
    val sidecar = Seq(list(blobs), list(commitments), list(proofs))
    val parts = RLPList() +: (if version == 1 then RLPValue(Array[Byte](1)) +: sidecar else sidecar)
    ByteString(3.toByte) ++ ByteString(rlp.encode(RLPList(parts*)))

  def held(i: Int, version: Int): BlobIndex.Blob = BlobIndex.Blob(blob(i), commitment(i), proofs(i, version))

class BlobIndexSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:
  import BlobIndexFixtures.*

  private def tx(i: Int): ByteString = ByteString(s"tx-$i")

  "The blob index" should "answer in the order asked, each blob with its own proofs" taggedAs UnitTest in {
    for version <- Seq(0, 1) do
      val index = new BlobIndex
      index.put(tx(1), Seq(hash(1), hash(2)), networkForm(Seq(1, 2), version))
      index.put(tx(2), Seq(hash(3)), networkForm(Seq(3), version))
      index.lookup(Seq(hash(3), hash(9), hash(2), hash(1), hash(2)), version) shouldBe
        Seq(Some(held(3, version)), None, Some(held(2, version)), Some(held(1, version)), Some(held(2, version)))
      index.lookup(Seq(hash(1)), 1 - version) shouldBe Seq(None)
  }

  it should "give the cells held in part of a blob with their proofs, and no blob" taggedAs UnitTest in {
    val index = new BlobIndex
    val body = networkForm(Nil, Seq(1, 2).map(commitment), Seq(1, 2).flatMap(proofs(_, 1)), version = 1)
    def cell(blob: Int, i: Int) = ByteString(blob, i, 7)
    val part = BlobHolding.Sampled(
      body,
      2,
      Seq(3, 70).map(i => i -> Seq(cell(1, i), cell(2, i))).toMap,
      scala.collection.immutable.BitSet(3)
    )
    index.putPart(tx(1), Seq(hash(1), hash(2)), part)
    index.cellsHeld(hash(2)) shouldBe
      Some(Seq(3, 70).map(i => i -> BlobIndex.CellAndProof(cell(2, i), proofs(2, 1)(i))).toMap)
    index.cellsHeld(hash(3)) shouldBe None
    index.lookup(Seq(hash(2)), 1) shouldBe Seq(None)
    index.remove(tx(1))
    index.cellsHeld(hash(2)) shouldBe None
  }

  it should "keep a blob two transactions carry until both have gone" taggedAs UnitTest in {
    val index = new BlobIndex
    index.put(tx(1), Seq(hash(1), hash(2)), networkForm(Seq(1, 2), 1))
    index.put(tx(2), Seq(hash(2)), networkForm(Seq(2), 1))
    index.remove(tx(1))
    index.lookup(Seq(hash(1), hash(2)), 1) shouldBe Seq(None, Some(held(2, 1)))
    index.remove(tx(2))
    index.hashes shouldBe empty
  }

  it should "find a blob in the carrier whose sidecar has the version asked for" taggedAs UnitTest in {
    val index = new BlobIndex
    index.put(tx(1), Seq(hash(1)), networkForm(Seq(1), 0))
    index.put(tx(2), Seq(hash(1)), networkForm(Seq(1), 1))
    index.lookup(Seq(hash(1)), 0) shouldBe Seq(Some(held(1, 0)))
    index.lookup(Seq(hash(1)), 1) shouldBe Seq(Some(held(1, 1)))
  }

  it should "keep a transaction both the pool and a block hold until both have let it go" taggedAs UnitTest in {
    val index = new BlobIndex
    index.put(tx(1), Seq(hash(1)), networkForm(Seq(1), 1))
    index.put(tx(1), Seq(hash(1)), networkForm(Seq(1), 1), BlobIndex.Holder.Included)
    index.remove(tx(1))
    index.lookup(Seq(hash(1)), 1) shouldBe Seq(Some(held(1, 1)))
    index.remove(tx(1), BlobIndex.Holder.Included)
    index.hashes shouldBe empty
  }

  it should "hold what the pool holds after any sequence of changes" taggedAs UnitTest in {
    // a transaction (its hash fixes its blobs), and whether it is put or removed; -1 clears
    val step = Gen.zip(Gen.choose(-1, 7), Gen.oneOf(true, false))
    def blobsOf(t: Int): Seq[Int] = Seq(t % 4, (t + 1) % 4, 4 + t).take(1 + t % 3)
    forAll(Gen.listOfN(40, step)) { steps =>
      val index = new BlobIndex
      val pool = scala.collection.mutable.Set.empty[Int]
      steps.foreach { case (t, put) =>
        if t < 0 then
          index.clear()
          pool.clear()
        else if put then
          index.put(tx(t), blobsOf(t).map(hash), networkForm(blobsOf(t), 1))
          pool += t
        else
          index.remove(tx(t))
          pool -= t
        val carried = pool.toSet.flatMap(blobsOf)
        index.hashes shouldBe carried.map(hash)
        index.lookup((0 to 12).map(hash), 1) shouldBe (0 to 12).map(i => Option.when(carried(i))(held(i, 1)))
      }
    }
  }
