package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.UnitTest

class IncludedBlobsSpec extends AnyFlatSpec with Matchers:
  import BlobIndexFixtures.*

  private def tx(i: Int): ByteString = ByteString(s"tx-$i")
  private def form(i: Int): ByteString = networkForm(Seq(i), 1)

  private class Setup(room: Int):
    val index = new BlobIndex
    var told: (Int, Long) = (0, 0L)
    val included =
      new IncludedBlobs(index, maxBytes = form(1).length.toLong * room, (held, bytes) => told = (held, bytes))
    def keep(i: Int, head: Int): Unit = included.keep(tx(i), Seq(hash(i)), form(i), head)

    /** Of transactions 1 to 5, those kept: the index must agree. */
    def kept: Seq[Int] =
      val held = (1 to 5).filter(i => included.get(tx(i)).contains(form(i)))
      index.hashes shouldBe held.map(hash).toSet
      included.isEmpty shouldBe held.isEmpty
      told shouldBe (held.size, held.map(form(_).length.toLong).sum)
      held

  "The blobs of included transactions" should "be kept within the byte limit, the oldest going first" taggedAs UnitTest in
    (new Setup(room = 2):
      keep(1, head = 10)
      keep(2, head = 11)
      kept shouldBe Seq(1, 2)
      keep(3, head = 12)
      kept shouldBe Seq(2, 3)
      // kept once, however often it is told, and as the newest
      keep(2, head = 13)
      kept shouldBe Seq(2, 3)
      keep(4, head = 14)
      kept shouldBe Seq(2, 4)
    )

  it should "not be kept, nor push others out, when one sidecar is past the whole limit" taggedAs UnitTest in
    (new Setup(room = 2):
      keep(1, head = 10)
      included.keep(tx(2), Seq(hash(2)), networkForm(Seq(2, 2, 2, 2), 1), 11)
      kept shouldBe Seq(1)
    )

  it should "go once their block is final" taggedAs UnitTest in
    (new Setup(room = 5):
      for i <- 1 to 3 do keep(i, head = 10 + i)
      included.finalizedAt(10)
      kept shouldBe Seq(1, 2, 3)
      included.finalizedAt(12)
      kept shouldBe Seq(3)
    )

  it should "be held to the block that included them last" taggedAs UnitTest in
    (new Setup(room = 5):
      keep(1, head = 10)
      included.includedAgain(tx(1), 12)
      included.includedAgain(tx(2), 12)
      included.finalizedAt(11)
      kept shouldBe Seq(1)
      // never held to a lower one
      included.includedAgain(tx(1), 9)
      included.finalizedAt(11)
      kept shouldBe Seq(1)
      included.finalizedAt(12)
      kept shouldBe empty
    )

  it should "all go at once when cleared" taggedAs UnitTest in
    (new Setup(room = 5):
      keep(1, head = 10)
      keep(2, head = 10)
      included.clear()
      kept shouldBe empty
    )
