package com.chipprbots.ethereum.network.snapserver

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.history.HistoryExpiryNode
import com.chipprbots.ethereum.db.storage.history.HistoryPruner
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TestMptStorage

/** Spec 018 T301 (C9 d9): SNAP serving is unaffected by history expiry. It serves state and reads no history, so the
  * account ranges, storage ranges, bytecodes and trie nodes served for the same root are byte-identical with
  * `history.chain = none` and after a prune that has deleted the bodies, receipts and index rows below the cutoff.
  */
class SnapServeUnaffectedByExpirySpec extends AnyFlatSpec with Matchers:

  private val zero = ByteString(new Array[Byte](32))
  private val max = ByteString(Array.fill[Byte](32)(0xff.toByte))
  private val budget = BigInt(2 * 1024 * 1024)
  private val code = ByteString(Array[Byte](0x60, 0x01, 0x60, 0x00, 0x55))
  private val codeHash = kec256(code)

  private def serveEverything(
      node: HistoryExpiryNode,
      state: TestMptStorage,
      root: ByteString,
      owner: ByteString,
      storageRoot: ByteString
  ): Seq[Any] =
    val rootPath = Seq(ByteString(Array(0x00.toByte)))
    Seq(
      SnapServer.serveAccountRange(1, root, zero, max, budget, state),
      SnapServer
        .serveStorageRanges(2, root, Seq(owner), zero, max, budget, state, h => Option.when(h == owner)(storageRoot)),
      SnapServer.serveByteCodes(3, Seq(codeHash), budget, node.storagesInstance.storages.evmCodeStorage),
      SnapServer.serveTrieNodes(4, root, Seq(rootPath), budget, state)
    )

  for
    chain <- Seq("sepolia", "etc")
    pathLive <- EphemOnLayout.Both
  do
    "SNAP serving" should s"be byte-identical with history.chain = none and after a prune ($chain) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest
    ) in {
      val node = new HistoryExpiryNode(chain, pathLive) {}
      val blocks = node.seed(14)
      node.storagesInstance.storages.evmCodeStorage.put(codeHash, code).commit()

      // a state root with accounts, one with storage and code
      val state = new TestMptStorage()
      val owner = kec256(ByteString("owner"))
      val slots = (0 until 5).map(i => kec256(ByteString(s"slot-$i")) -> ByteString(Array[Byte](i.toByte, 1)))
      val storageRoot = ByteString(
        slots
          .foldLeft(MerklePatriciaTrie[ByteString, ByteString](state)) { case (t, (k, v)) => t.put(k, v) }
          .getRootHash
      )
      val accounts =
        (0 until 6).map(i => kec256(ByteString(s"account-$i")) -> Account(nonce = i + 1, balance = 1000 * (i + 1))) :+
          (owner -> Account(nonce = 1, balance = 7, storageRoot = TrieRoot(storageRoot), codeHash = CodeHash(codeHash)))
      val root = ByteString(
        accounts
          .foldLeft(MerklePatriciaTrie[ByteString, Account](state)) { case (t, (k, v)) => t.put(k, v) }
          .getRootHash
      )

      val whileNone = serveEverything(node, state, root, owner, storageRoot)
      // the answers are real: accounts, a storage range, the code, the root node
      whileNone.head.toString should include("AccountRange")
      whileNone.foreach(_.toString should not be empty)

      // a cutoff at block 8, a prune that deletes what is below it
      node.cutoffAt(blocks(8), BigInt(8) + HistoryPruner.ImmutabilityThreshold)
      node.prune(new HistoryPruner(node.stores, node.lock))
      blocks.slice(1, 8).foreach(b => node.hasBody(b) shouldBe false)
      node.hasBody(blocks(8)) shouldBe true

      serveEverything(node, state, root, owner, storageRoot) shouldBe whileNone
    }
