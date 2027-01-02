package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.BitSet

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.UnitTest

/** What the pool holds of a blob transaction, and what a GetCells gets of it (B-1281). */
class BlobHoldingSpec extends AnyFlatSpec with Matchers:

  private def hash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))
  private def mask(cells: Int*): ByteString = BlobCells.maskOf(cells)
  private def cell(blob: Int, index: Int): ByteString = ByteString(blob, index)

  private def sampled(blobs: Int, cells: Int*): BlobHolding.Sampled =
    BlobHolding.Sampled(
      ByteString(new Array[Byte](100)),
      blobs,
      cells.map(i => i -> (0 until blobs).map(cell(_, i))).toMap,
      BitSet.fromSpecific(cells)
    )

  "One held in part" should "count as if it were whole" taggedAs UnitTest in {
    for blobs <- 1 to 6 do
      def form(each: ByteString*): ByteString = BlobIndexFixtures.networkForm(
        each,
        (1 to blobs).map(BlobIndexFixtures.commitment),
        Seq.fill(blobs * 128)(ByteString(new Array[Byte](48))),
        version = 1
      )
      val whole = form(Seq.fill(blobs)(ByteString(new Array[Byte](BlobCells.BlobSize)))*)
      sampled(blobs, 1, 5).copy(body = form()).chargedBytes shouldBe BlobHolding.Full(whole).chargedBytes
    BlobHolding.Full(ByteString(1, 2, 3)).chargedBytes shouldBe 3
  }

  it should "give the cells asked for blob by blob, or none if one is missing" taggedAs UnitTest in {
    val held = sampled(2, 1, 5, 90)
    held.cellsAt(mask(1, 90)) shouldBe Some(Seq(cell(0, 1), cell(0, 90), cell(1, 1), cell(1, 90)))
    held.cellsAt(mask(1, 6)) shouldBe None
  }

  it should "hold each cell of every blob, and announce no cell it does not hold" taggedAs UnitTest in {
    an[IllegalArgumentException] should be thrownBy sampled(2, 1).copy(cells = Map(1 -> Seq(cell(0, 1))))
    an[IllegalArgumentException] should be thrownBy sampled(2, 1).copy(announced = BitSet(1, 2))
  }

  "A GetCells" should "be answered with its own mask if a transaction can be served all of it" taggedAs UnitTest in {
    val held = Seq(sampled(1, 1), sampled(1, 1, 5))
    BlobHolding.servedMask(mask(1, 5), anyFull = false, held) shouldBe mask(1, 5)
    BlobHolding.servedMask(mask(7), anyFull = true, held) shouldBe mask(7)
    BlobHolding.servedMask(mask(1, 5, 7), anyFull = false, held) shouldBe mask(1)
    BlobHolding.servedMask(mask(7), anyFull = false, held) shouldBe mask(7)
  }

  it should "get every cell that was announced, and any part of them" taggedAs UnitTest in {
    val held = sampled(2, 3, 70, 90).copy(announced = BitSet(3, 70))
    val asked = Seq(Seq(3), Seq(70), Seq(3, 70)).map(BlobCells.maskOf(_))
    asked.last shouldBe BlobCells.maskOf(held.announced)
    asked.foreach { of =>
      BlobHolding.servedMask(of, anyFull = false, Seq(held)) shouldBe of
      BlobCells.answer(Seq(hash(1)), Map.empty, of, 100, sampled = Map(hash(1) -> held)) shouldBe
        Vector(hash(1) -> held.cellsAt(of).get)
    }
  }

  it should "leave out those held in part that lack a cell of it" taggedAs UnitTest in {
    val of = Map(hash(1) -> sampled(1, 1), hash(2) -> sampled(1, 1, 5))
    def answer(asked: ByteString, max: Int = 100) =
      BlobCells.answer(Seq(hash(2), hash(3), hash(1)), Map.empty, asked, max, sampled = of).map((h, c) => h -> c)
    answer(mask(1)) shouldBe Vector(hash(2) -> Seq(cell(0, 1)), hash(1) -> Seq(cell(0, 1)))
    answer(mask(1, 5)) shouldBe Vector(hash(2) -> Seq(cell(0, 1), cell(0, 5)))
    answer(mask(1), max = 1).map(_._1) shouldBe Vector(hash(2))
    answer(mask()) shouldBe empty
  }
