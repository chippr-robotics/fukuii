package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.immutable.BitSet

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.CellDisputes.*

/** What is remembered of cells that did not fit another peer's proofs (B-1281). */
class CellDisputesSpec extends AnyFlatSpec with Matchers:
  KzgTestSetup.ensureLoaded()

  private val (ann, bob, cat) = (PeerId("ann"), PeerId("bob"), PeerId("cat"))
  private def hash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))
  private val some = Evidence(BitSet(1), hash(9))

  /** Each field element has a zero first byte, and every cell differs. */
  private def blob(seed: Int): ByteString =
    ByteString(Array.tabulate[Byte](BlobCells.BlobSize)(i => if i % 32 == 0 then 0 else (i * 31 + i / 7 + seed).toByte))
  private val blobs = Seq(blob(0), blob(1))

  private def cellsBy(of: Seq[ByteString], cells: BitSet): Map[Int, Seq[ByteString]] =
    BlobCells.byIndex(BlobCells.cellsOf(of, BlobCells.maskOf(cells)), cells.toSeq, of.size)

  "a dispute" should "let each body be tried once, and a few of them" taggedAs UnitTest in {
    val one = CellDisputes.empty.recorded(hash(1), ann, Map(bob -> some), 0).get
    (one.allows(hash(1), ann), one.allows(hash(1), bob), one.allows(hash(2), ann)) shouldBe ((false, true, true))
    val all = (1 until MaxSources).foldLeft(one)((d, n) => d.recorded(hash(1), PeerId(s"p$n"), Map.empty, 0).get)
    all.allows(hash(1), cat) shouldBe false
    all.evidence(hash(1)) shouldBe Map(bob -> Set(some))
    // the bodies still count once it is settled
    all.settled(hash(1)).evidence(hash(1)) shouldBe empty
    all.settled(hash(1)).allows(hash(1), ann) shouldBe false
  }

  it should "keep all that a peer gave" taggedAs UnitTest in {
    val other = Evidence(BitSet(2), hash(8))
    val one = CellDisputes.empty.recorded(hash(1), ann, Map(bob -> some), 0).get
    one.recorded(hash(1), cat, Map(bob -> other), 0).get.evidence(hash(1)) shouldBe Map(bob -> Set(some, other))
  }

  it should "be held to its limits, pushing nothing out, and to its age" taggedAs UnitTest in {
    def key(n: Int): ByteString = ByteString(n / 256, n % 256)
    val ofAnn = (0 until MaxPerSource).foldLeft(CellDisputes.empty)((d, n) => d.recorded(key(n), ann, Map.empty, 0).get)
    ofAnn.recorded(key(9999), ann, Map.empty, 0) shouldBe None
    ofAnn.settled(key(0)).allows(key(9999), ann) shouldBe false
    ofAnn.expired(MaxAge).allows(key(9999), ann) shouldBe true
    ofAnn.recorded(key(9999), bob, Map.empty, 0) should not be empty
    val full =
      (0 until MaxHashes).foldLeft(CellDisputes.empty)((d, n) => d.recorded(key(n), PeerId(s"$n"), Map.empty, 0).get)
    full.recorded(key(9999), bob, Map.empty, 0) shouldBe None
    full.recorded(key(3), bob, Map.empty, 0) should not be empty
    full.expired(MaxAge - 1).byHash should have size MaxHashes
    full.expired(MaxAge).byHash shouldBe empty
  }

  "the verified blobs" should "tell whose cells were not theirs" taggedAs UnitTest in {
    val cells = BitSet(0, 40, 63, 64, 127)
    val evidence = Map(
      ann -> Set(Evidence.of(cellsBy(blobs, cells)), Evidence.of(cellsBy(blobs, BitSet(1)))),
      // right at first, and then not
      bob -> Set(Evidence.of(cellsBy(blobs, BitSet(3))), Evidence.of(cellsBy(Seq(blob(0), blob(2)), cells))),
      cat -> Set(Evidence.of(cellsBy(blobs, BitSet(5))))
    )
    CellDisputes.liars(evidence, blobs) shouldBe Right(Set(bob))
    CellDisputes.liars(Map.empty, blobs) shouldBe Right(Set.empty)
  }
