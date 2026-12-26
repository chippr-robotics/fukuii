package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.testing.Tags.*

/** B-1077: the map key of the import path's node reads. */
class NodeReadKeysSpec extends AnyFlatSpec with Matchers:

  private def key(i: Int): NodeHash = kec256(ByteString(s"key$i"))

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
