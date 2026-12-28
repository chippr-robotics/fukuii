package com.chipprbots.ethereum.db.storage.pathstate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.*

/** B-1142: an execution reads back the nodes it wrote from its own layer, which is skipped while it is empty and keeps
  * what it decoded. Over a view of no state, every node of the new state comes from the layer: a lookup of it that was
  * skipped would be a missing node.
  */
class StagedLayerReadSpec extends AnyFlatSpec with Matchers:
  import PathStateTestKit.*

  "An execution's own layer" should "answer every node it wrote, twice the same, over a view where nothing else is" taggedAs UnitTest in {
    val codes = new EvmCodeStorage(EphemDataSource())
    val storage = PathMptStorage.throwaway(StateView.ofNothing)
    val written = crowd.foldLeft(worldOver(storage, EmptyRoot, codes)) { (world, address) =>
      InMemoryWorldStateProxy.persistState(world.saveAccount(address, Account(1, UInt256(7))))
    }
    val withSlots = InMemoryWorldStateProxy.persistState(PathStateTestKit.withSlots(alice, manySlots)(written))
    val root = withSlots.stateRootHash
    // a world that starts from the root: it reads every node from the layer
    def fresh = worldOver(storage, root, codes)
    crowd.foreach(address => fresh.getAccount(address).map(_.nonce) shouldBe Some(UInt256(1)))
    manySlots.foreach((key, value) => fresh.getStorage(alice).load(BigInt(key)) shouldBe BigInt(value))
    // node by node, at its position: the same node on the first read and on the second
    val reference = new HashedState
    val hashedRoot = PathStateTestKit
      .withSlots(alice, manySlots)(crowd.foldLeft(reference.world(EmptyRoot)) { (world, address) =>
        InMemoryWorldStateProxy.persistState(world.saveAccount(address, Account(1, UInt256(7))))
      })
    InMemoryWorldStateProxy.persistState(hashedRoot).stateRootHash shouldBe root
    val positions = RawTrieWalk.statePositions(root.toArray, reference.nodes.load)
    positions.values.map(_.size).sum should be > 10
    positions.foreach { (trie, rows) =>
      rows.foreach { (hp, node) =>
        val path: NibblePath = PositionKey(trie, hp).path
        val first = storage.forOwner(trie).getAt(path, kec256(node.toArray))
        val second = storage.forOwner(trie).getAt(path, kec256(node.toArray))
        first.encode.toSeq shouldBe node.toSeq
        second shouldBe first
      }
    }
  }

  "The layer's filter" should "pass every hash that was put, short ones too, and turn most others away" taggedAs UnitTest in {
    val random = new scala.util.Random(1142)
    def hashOf(length: Int): Array[Byte] =
      val bytes = new Array[Byte](length)
      random.nextBytes(bytes)
      bytes
    // any node's encoding will do: the layer keeps what it is given under the hash it is given
    val encoded = com.chipprbots.ethereum.mpt
      .LeafNode(
        org.apache.pekko.util.ByteString(Array[Byte](1, 2)),
        org.apache.pekko.util.ByteString(Array[Byte](3))
      )
      .encode
    val put = (1 to 20000).map(_ => hashOf(32))
    val never = (1 to 20000).map(_ => hashOf(32))

    val layer = new PathMptStorage.Layer()
    put.foreach(h => layer.put(org.apache.pekko.util.ByteString(h), encoded))
    put.foreach { h =>
      layer.mayHold(h) shouldBe true
      layer.node(h) shouldBe defined
    }
    val passed = never.count(layer.mayHold)
    // two bits a hash of 65,536, with 20,000 put: about 21% of the others pass
    passed should be < (never.size / 3)
    never.filter(layer.mayHold).foreach(h => layer.node(h) shouldBe None)

    // with hashes of 1 to 3 bytes among them, every one is still found
    val withShort = new PathMptStorage.Layer()
    val short = (1 to 3).map(hashOf)
    (put ++ short).foreach(h => withShort.put(org.apache.pekko.util.ByteString(h), encoded))
    (put ++ short).foreach { h =>
      withShort.mayHold(h) shouldBe true
      withShort.node(h) shouldBe defined
    }
  }

  it should "leave the reads of a view to the view while it holds nothing" taggedAs UnitTest in {
    val chain = new LayerChainsFixture
    val storage = PathMptStorage.throwaway(chain.state.view(chain.first))
    chain.readThrough(storage, chain.first)
  }

  /** A datadir on the position store whose anchor is `HashedState`'s state. */
  final private class LayerChainsFixture extends LayerChains with Matchers:
    val chain = new Chain(nodeCache = None)
    export chain.{first, readThrough, state}
