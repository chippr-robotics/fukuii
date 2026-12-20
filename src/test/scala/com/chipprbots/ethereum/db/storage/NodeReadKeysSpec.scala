package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.testing.Tags.*

/** B-1077: the map keys and the buffer batch read of the import path's node reads. */
class NodeReadKeysSpec extends AnyFlatSpec with Matchers:

  private def key(i: Int): NodeHash = kec256(ByteString(s"key$i"))
  private def value(i: Int): NodeEncoded = ByteString(s"value$i").toArray

  "NodeKey" should "be equal, with one hash, for the same bytes however a ByteString holds them" taggedAs UnitTest in {
    val compact = key(1)
    // A slice of a longer ByteString (not compact) and a concatenation (ByteStrings) hold the same 32 bytes.
    val slice = (ByteString("prefix") ++ compact ++ ByteString("suffix")).drop(6).take(32)
    val joined = compact.take(10) ++ compact.drop(10)
    Seq(slice, joined).foreach { other =>
      other shouldBe compact
      new NodeKey(other) shouldBe new NodeKey(compact)
      new NodeKey(other).hashCode shouldBe new NodeKey(compact).hashCode
    }
    new NodeKey(key(2)) should not be new NodeKey(compact)
    new NodeKey(compact.take(31)) should not be new NodeKey(compact)
    val map = new java.util.HashMap[NodeKey, Int]()
    map.put(new NodeKey(compact), 1)
    map.get(new NodeKey(slice)) shouldBe 1
    map.containsKey(new NodeKey(key(2))) shouldBe false
  }

  /** An EphemDataSource that records the keys of each batched read. */
  private class RecordingDataSource extends EphemDataSource(Map()):
    var batches: Vector[Seq[Seq[Byte]]] = Vector.empty
    override def multiGetOptimized(namespace: Namespace, keys: Seq[Array[Byte]]): Seq[Option[Array[Byte]]] =
      batches = batches :+ keys.map(_.toSeq)
      super.multiGetOptimized(namespace, keys)

  "BufferedNodeStorage.multiGet" should "answer each key as get does, reading only the misses, in one batch" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val ds = new RecordingDataSource
    val base = new NodeStorage(ds)
    base.update(Nil, (0 until 6).map(i => key(i) -> value(i)))
    val buffered = new BufferedNodeStorage(base)
    buffered.update(Seq(key(1)), Seq(key(2) -> value(20), key(7) -> value(7))) // removed, overwritten, new

    // Stored, removed, overwritten, new, stored twice, absent everywhere, stored.
    val keys = Seq(key(0), key(1), key(2), key(7), key(3), key(9), key(3), key(5))
    val read = buffered.multiGet(keys)
    read.map(_.map(_.toSeq)) shouldBe keys.map(k => buffered.get(k).map(_.toSeq))
    read.map(_.map(_.toSeq)) shouldBe Seq(
      Some(value(0).toSeq),
      None,
      Some(value(20).toSeq),
      Some(value(7).toSeq),
      Some(value(3).toSeq),
      None,
      Some(value(3).toSeq),
      Some(value(5).toSeq)
    )
    // The buffer answered key 1, 2 and 7; the base read the rest in one batch, in order, the duplicate included.
    ds.batches shouldBe Vector(Seq(key(0), key(3), key(9), key(3), key(5)).map(_.toSeq))
  }

  it should "not read the base when the buffer holds every key, and answer an empty batch empty" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val ds = new RecordingDataSource
    val buffered = new BufferedNodeStorage(new NodeStorage(ds))
    buffered.update(Seq(key(1)), Seq(key(2) -> value(2)))
    buffered.multiGet(Seq(key(2), key(1))).map(_.map(_.toSeq)) shouldBe Seq(Some(value(2).toSeq), None)
    buffered.multiGet(Nil) shouldBe empty
    ds.batches shouldBe empty
  }
