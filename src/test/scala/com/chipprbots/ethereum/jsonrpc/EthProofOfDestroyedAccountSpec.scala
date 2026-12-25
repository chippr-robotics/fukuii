package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.DataSourceComponent
import com.chipprbots.ethereum.db.components.HashLayoutStorages
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.pathstate.ArchiveChains
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BlockchainImpl
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.jsonrpc.ProofService.*
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.9 (B-1149): `eth_getProof`, with slots, of an account that is destroyed, made again and
  * destroyed once more, at every block of an archive: the proofs are the hash store's, node for node. The
  * execution-apis chain destroys no account that has storage, so this chain is the tests' own.
  */
class EthProofOfDestroyedAccountSpec extends AnyFlatSpec with Matchers with ArchiveChains:

  import PathStateTestKit.*

  private class Over(source: DataSource) extends DataSourceComponent with Storages.PruningModeComponent:
    override val dataSource: DataSource = source
    override val pruningMode: PruningMode = ArchivePruning

  "eth_getProof of an account that is destroyed" should "prove its slots before it, its absence after it, and the storage it is made again with" taggedAs
    (UnitTest, ConsensusTest, RPCTest) in {
      val net = new Net(archive.copy(maxReverseHops = 1))
      val chain = Seq[Seq[Tx]](
        Seq(slots(bob, 1 -> 5)),
        Seq(delete(bob)),
        Seq(account(dave, 1, 2)),
        Seq(slots(bob, 2 -> 9, 41 -> 1)),
        Seq(delete(bob), slots(bob, 3 -> 3)),
        Seq(delete(bob)),
        Seq(account(dave, 2, 2))
      )
      chain.foreach(txs => net.commit(txs*))

      val stores = new Over(EphemDataSource()) with HashLayoutStorages
      val storages = stores.storages
      val reader = new BlockchainReader(
        storages.blockHeadersStorage,
        storages.blockBodiesStorage,
        storages.blockNumberMappingStorage,
        storages.stateStorage,
        storages.receiptStorage,
        storages.appStateStorage,
        storages.chainWeightStorage,
        storages.blockAccessListStorage,
        Some(net.state)
      )
      val service = new EthProofService(
        BlockchainImpl(storages, reader),
        reader,
        PendingSource.Unavailable,
        ethCompatibleStorage = true
      )
      val asked = Seq(1, 2, 3, 40, 41, 99999).map(slot => StorageProofKey(BigInt(slot)))

      /** A header with the state of `ref` at its height: the state is what a view of the history is checked by. */
      def headerOf(ref: BlockRef): BlockHeader =
        val header = Fixtures.Blocks.ValidBlock.header
          .copy(number = BlockNumber(ref.number), stateRoot = TrieRoot(ref.stateRoot))
        storages.blockHeadersStorage.put(header.hash.value, header).commit()
        header

      val refs = net.first +: net.pathTo(net.anchor).init.map(_.ref)
      val there = refs.map { ref =>
        withClue(s"block ${ref.show}: ") {
          val header = headerOf(ref)
          val proof = service
            .getProof(GetProofRequest(bob, asked, BlockParam.WithHash(header.hash.value)))
            .unsafeRunSync()
            .fold(error => fail(error.message), _.proofAccount)
          // the account's place in the trie, or the proof that nothing is there
          val hashes = net.hashed.nodes
          proof.accountProof shouldBe reader
            .accountProofIn(hashes, header, bob)
            .get
            .map(node => ByteString(MptTraversals.encodeNode(node)))
          ByteString(kec256(proof.accountProof.head.toArray)) shouldBe ref.stateRoot
          reader.accountIn(hashes, header, bob) match
            case Some(account) =>
              proof.storageHash shouldBe account.storageRoot.value
              proof.storageProof shouldBe service.getStorageProof(hashes, bob, account, asked)
              proof.storageProof.exists(_.value != 0) shouldBe true
              proof.storageProof.foreach(slot =>
                slot.proof.headOption.foreach(root => ByteString(kec256(root.toArray)) shouldBe proof.storageHash)
              )
              true
            case None =>
              proof.storageHash shouldBe ByteString(new Array[Byte](32))
              proof.storageProof shouldBe asked.map(EmptyStorageValueProof(_))
              false
        }
      }
      // before the first destruction and after it, made again, and after the last
      there shouldBe Seq(true, true, false, false, true, true, false)
    }
