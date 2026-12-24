package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import scala.util.Random

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.1 (B-1149): the bytes of the state history's rows. */
class StateHistorySpec extends AnyFlatSpec with Matchers:

  private val owner = ByteString((0 until 32).map(_.toByte).toArray)
  private val long: Array[Byte] = Array.tabulate(64)(i => ((i * 7 + 3) % 16).toByte)

  private def at(owner: Option[ByteString], nibbles: Int*): PositionKey =
    PositionKey.at(owner, NibblePath.fromNibbles(nibbles.map(_.toByte).toArray))

  /** Made by a script that shares nothing with the codec. */
  private val golden: Seq[(PositionKey, BigInt, String)] =
    val ownerHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    val longHex = "21003a18f6d4b2907e5c3a18f6d4b2907e5c3a18f6d4b2907e5c3a18f6d4b2907e5c"
    val longPath = long.map(_.toInt).toSeq
    Seq(
      (at(None), BigInt(1), "01000000000000000001"),
      (at(None, 0, 0), BigInt(1), "0200000000000000000001"),
      (at(None, 10), BigInt("0102030405060708", 16), "011a0102030405060708"),
      (at(None, 1, 2, 3), BigInt(2700000), "02112300000000002932e0"),
      (at(None, longPath*), BigInt(24000000), longHex + "00000000016e3600"),
      (at(Some(owner)), BigInt(1), ownerHex + "01000000000000000001"),
      (at(Some(owner), 15, 0), BigInt(256), ownerHex + "0200f00000000000000100"),
      (at(Some(owner), 7), BigInt(65535), ownerHex + "0117000000000000ffff"),
      (at(Some(owner), 3, 2, 1), BigInt(2700000), ownerHex + "02132100000000002932e0"),
      (at(Some(owner), longPath*), (BigInt(1) << 64) - 1, ownerHex + longHex + "ffffffffffffffff")
    )

  "The key of a history row" should "be the position's code and the height, to the byte" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    golden.foreach { (position, height, hex) =>
      withClue(s"${position.show} at $height: ")(Hex.toHexString(StateHistory.key(position, height)) shouldBe hex)
    }
    Namespaces.AccountTrieHistoryNamespace shouldBe Seq('y'.toByte)
    Namespaces.StorageTrieHistoryNamespace shouldBe Seq('z'.toByte)
    an[IllegalArgumentException] should be thrownBy StateHistory.key(at(None), BigInt(1) << 64)
  }

  it should "keep the rows of each position together, in the order of their heights" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val random = new Random(1149)
    val paths = Seq(Seq.empty[Int], Seq(0), Seq(0, 0), Seq(0, 0, 0), long.map(_.toInt).toSeq) ++
      Seq.fill(300)(Seq.fill(random.nextInt(65))(if random.nextInt(3) == 0 then 0 else random.nextInt(16)))
    val positions = for
      trie <- Seq(None, Some(owner))
      path <- paths.distinct
    yield at(trie, path*)
    val codes = positions.map(position => position -> ByteString(StateHistory.positionCode(position)))
    // no code is a prefix of another of its family
    for
      (a, codeOfA) <- codes
      (b, codeOfB) <- codes
      if a != b && a.owner == b.owner
    do if codeOfB.startsWith(codeOfA) then fail(s"${a.show} is a prefix of ${b.show}")
    val heights = Seq(BigInt(0), BigInt(1), BigInt(255), BigInt(256), BigInt(1) << 32, (BigInt(1) << 64) - 1)
    positions.groupBy(_.owner).values.foreach { ofOneFamily =>
      val rows = random
        .shuffle(ofOneFamily.flatMap(position => heights.map(position -> _)))
        .map((position, height) => (StateHistory.key(position, height), position, height))
        .sortWith((a, b) => java.util.Arrays.compareUnsigned(a._1, b._1) < 0)
      rows.map(_._2).foldLeft(Vector.empty[PositionKey]) { (runs, position) =>
        if runs.lastOption.contains(position) then runs else runs :+ position
      } should have size ofOneFamily.size.toLong
      rows.groupBy(_._2).values.foreach(_.map(_._3) shouldBe heights)
    }
  }

  "The value of a history row" should "be the node, or nothing, and no reserved byte is taken for either" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val node = ByteString(Hex.decode("e2a0" + "11" * 32))
    StateHistory.value(None) shouldBe empty
    StateHistory.value(Some(node)) shouldBe node.toArray
    StateHistory.prior(Array.emptyByteArray) shouldBe Right(None)
    StateHistory.prior(node.toArray) shouldBe Right(Some(node))
    (0 until 0xc0).foreach(first => StateHistory.prior(Array(first.toByte, 1.toByte)).isLeft shouldBe true)
    (0xc0 to 0xff).foreach(first => StateHistory.prior(Array(first.toByte)).isRight shouldBe true)
    an[IllegalArgumentException] should be thrownBy StateHistory.value(Some(ByteString(0x80.toByte)))
  }

  it should "be a row on every data source, also when it is empty, and hidden once it is deleted" taggedAs (
    UnitTest,
    DatabaseTest
  ) in PathStateTestKit.dataSources.foreach { (named, on) =>
    withClue(s"$named: ")(on { source =>
      val history = new StateHistory(source)
      history.isEmpty shouldBe true
      val node = Some(ByteString(Hex.decode("e2a0" + "11" * 32)))
      val position = at(Some(owner), 1)
      def first(above: Int): Option[Seq[Byte]] =
        source
          .scanRangeLimit(
            Namespaces.StorageTrieHistoryNamespace,
            StateHistory.key(position, above),
            StateHistory.positionCode(position) ++ Array.fill[Byte](9)(0xff.toByte),
            1
          )
          .nextOption()
          .map(_._2.toSeq)
      source.update(
        history.updates(
          Seq(
            (position, BigInt(3)) -> StateHistory.Entry.Held(None),
            (position, BigInt(5)) -> StateHistory.Entry.Held(node),
            (at(Some(owner), 2), BigInt(3)) -> StateHistory.Entry.Held(node)
          )
        )
      )
      history.isEmpty shouldBe false
      first(1) shouldBe Some(Seq.empty)
      first(4) shouldBe node.map(_.toSeq)
      first(6) shouldBe None
      source.update(history.updates(Seq((position, BigInt(3)) -> StateHistory.Entry.Gone)))
      first(1) shouldBe node.map(_.toSeq)
      history.removalOfEverything(1) shouldBe None
      history.removalOfEverything(2).map(_.map(_.toRemove.size).sum) shouldBe Some(2)
      history.clear()
      history.isEmpty shouldBe true
      first(1) shouldBe None
    })
  }

  "The mark of where the history begins" should "be read as it was written, and nothing else" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val start = ArchiveStart(BigInt(2700000), owner)
    ArchiveStart.Key shouldBe "state.archive"
    ArchiveStart.encode(start) shouldBe "v1:2700000:000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    ArchiveStart.decode(ArchiveStart.encode(start)) shouldBe start
    Seq("", "v2:1:" + "00" * 32, "v1::" + "00" * 32, "v1:-1:" + "00" * 32, "v1:1:00", "v1:1:" + "zz" * 32).foreach {
      bad =>
        an[IllegalStateException] should be thrownBy ArchiveStart.decode(bad)
    }
    val appState = new AppStateStorage(EphemDataSource())
    appState.getArchiveStart() shouldBe None
    appState.putArchiveStart(start).commit()
    appState.getArchiveStart() shouldBe Some(start)
  }
