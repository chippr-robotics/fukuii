package com.chipprbots.ethereum.blockchain.sync.regular

import java.util.concurrent.CountDownLatch

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.collection.mutable
import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.blockchain.sync.PowEscalationFeed
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.consensus.engine.DesignatedHead
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.RepairOutcome
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.StateMove
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.mpt.HexPrefix
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingStorageNodeException
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** A node missing from the state on disk, met while a heavier side branch is executed beside the head (B-1184): it is
  * fetched by its position, written there once, and the branch is adopted; and where no peer serves it, the escalation
  * is told, as before.
  *
  * Real execution, consensus, position store and importer on the unified layout; only the fetcher is a probe. Every
  * block calls a contract that reads a storage slot no block writes, so the row that holds the slot is in no forward
  * layer and in no changeset record, and every block reads it.
  */
class SideBranchHoleSpec extends AnyFlatSpec with Matchers:
  import SideBranchHoleSpec.*

  "A heavier side branch that meets a hole on disk" should "ask for the node by its position, move nothing, and be adopted once it is written" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val hole: Hole = node.loseTheReadSlot()
    val answer: BlockImportResult = node.evaluate(side)
    asksFor(answer, hole)
    answer match
      case beside: MissingNodeBesideTheHead => beside.branch.toList shouldBe side
      case other                            => fail(s"not told as met beside the head: $other")
    node.bestHash shouldBe chain.last.hash
    node.pathState.anchor shouldBe Some(refOf(chain.last.header))
    side.foreach(block => node.blockQueue.isQueued(block.hash) shouldBe true)
    // no fault of this node yet: the escalation has not begun
    node.feed.refusedWeight shouldBe None

    node.repair(hole) shouldBe RepairOutcome.Written
    node.repair(hole) shouldBe RepairOutcome.AlreadyValid
    node.evaluate(side) shouldBe a[ChainReorganised]
    node.holds(oracle, side.last)
    node.feed.refusedWeight shouldBe None

  // The blocks the branch stands on were executed before the hole was there, and are not executed again: the block that
  // meets it reads through their forward layers
  it should "do so where the hole is met through the forward layers of side blocks kept from before" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val stands: List[Block] = side.take(2)
    node.evaluate(stands :+ oracle.invalidChild(stands.last)) shouldBe a[BlockImportFailed]
    node.bestHash shouldBe chain.last.hash
    stands.foreach(block => node.keepsALayerOf(block) shouldBe true)

    val hole: Hole = node.loseTheReadSlot()
    val tip: List[Block] = side.drop(2)
    asksFor(node.evaluate(tip), hole)
    stands.foreach(block => node.keepsALayerOf(block) shouldBe true)
    node.bestHash shouldBe chain.last.hash
    node.repair(hole) shouldBe RepairOutcome.Written
    node.evaluate(tip) shouldBe a[ChainReorganised]
    node.holds(oracle, side.last)

  // A restart loses the executed blocks kept in memory: those the branch stands on are executed again, and a hole met
  // there is this disk's. Taken for a block that fails now and did not before, it dropped the branch until a restart.
  it should "do so where the hole is met by the side blocks it stands on, executed again after a restart" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val stands: List[Block] = side.take(2)
    val invalid: Block = oracle.invalidChild(stands.last)
    node.evaluate(stands :+ invalid) shouldBe a[BlockImportFailed]
    node.bestHash shouldBe chain.last.hash

    val restarted = new Node(node.source)
    val hole: Hole = restarted.loseTheReadSlot()
    val tip: List[Block] = side.drop(2)
    asksFor(restarted.evaluate(tip), hole)
    restarted.bestHash shouldBe chain.last.hash
    restarted.repair(hole) shouldBe RepairOutcome.Written
    restarted.evaluate(tip) shouldBe a[ChainReorganised]
    restarted.holds(oracle, side.last)

  // A block below the branch, executed again, rewrites the slot: the state right under the branch names another node at
  // the position, and an honest peer asked by it is taken for one that serves a wrong one
  it should "ask by the state the block that met the hole stands on, not by the one under the branch" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val rewriting: List[Block] =
      oracle.side(chain(2), Seq(1000, 1000, 5000), at => if at == 1 then Does.Writes(0x33) else Does.Reads)
    val stands: List[Block] = rewriting.take(2)
    node.evaluate(stands :+ oracle.invalidChild(stands.last)) shouldBe a[BlockImportFailed]
    val restarted = new Node(node.source)
    val hole: Hole = restarted.loseTheReadSlot()
    restarted.running { importer =>
      importer ! BlockImporter.ImportNewBlock(rewriting.last, PeerId("peer"))
      val asked = restarted.asked()
      asked.hash shouldBe hole.hash
      stands.last.header.stateRoot should not be chain(2).header.stateRoot
      asked.stateRoot shouldBe Some(chain(2).header.stateRoot.value)
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      restarted.fetcher.awaitCond(restarted.rows.read(hole.position).map(ByteString(_)).contains(hole.node), 15.seconds)
    }
    // a tip alone on blocks off the chain is fetched again with them, for which there is no fetcher here
    restarted.evaluate(List(rewriting.last)) shouldBe a[ChainReorganised]
    restarted.holds(oracle, rewriting.last)

  // The first side block executed again needs no missing node; the second meets it
  it should "ask by the state a later side block stands on, where that is the one that met the hole" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val branch: List[Block] =
      oracle.side(chain(2), Seq(1000, 1000, 5000), at => if at == 0 then Does.LeavesItAlone else Does.Reads)
    val stands: List[Block] = branch.take(2)
    node.evaluate(stands :+ oracle.invalidChild(stands.last)) shouldBe a[BlockImportFailed]
    val restarted = new Node(node.source)
    val hole: Hole = restarted.loseTheReadSlot()
    restarted.evaluate(List(branch.last)) match
      case beside: MissingNodeBesideTheHead =>
        asksFor(beside, hole)
        beside.stateRoot shouldBe Some(stands.head.header.stateRoot.value)
        Seq(chain(2), stands.last).foreach(_.header.stateRoot should not be stands.head.header.stateRoot)
      case other => fail(s"the node is not asked for: $other")
    restarted.repair(hole) shouldBe RepairOutcome.Written
    restarted.evaluate(List(branch.last)) shouldBe a[ChainReorganised]
    restarted.holds(oracle, branch.last)

  "A fetched node" should "count as written where it took the place of another one's row" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    RepairOutcome.values.toSet.filterNot(BlockImporter.declined) shouldBe
      Set(RepairOutcome.Written, RepairOutcome.AlreadyValid, RepairOutcome.Overwrote)
  }

  // Clearing one of two slots makes the trie read the other's leaf to put it in the place of the branch
  "A heavier side branch that writes" should "name the position of a storage node a write reads, too" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val clearing: List[Block] = oracle.side(chain(2), Seq(5000), _ => Does.Writes(0))
    val hole: Hole = node.lose(OtherSlot)
    asksFor(node.evaluate(clearing), hole)
    node.repair(hole) shouldBe RepairOutcome.Written
    node.evaluate(clearing) shouldBe a[ChainReorganised]
    node.holds(oracle, clearing.last)

  it should "do so for a lighter branch the consensus layer names" taggedAs (UnitTest, ConsensusTest) in new Case:
    val named: List[Block] = side.take(2)
    node.designatedHead.bind(DesignatedHead(() => Some(named.last.hash.value)))
    val hole: Hole = node.loseTheReadSlot()
    asksFor(node.evaluate(named), hole)
    node.bestHash shouldBe chain.last.hash
    node.repair(hole) shouldBe RepairOutcome.Written
    node.evaluate(named) shouldBe a[ChainReorganised]
    node.holds(oracle, named.last)

  "A block on the head that meets a hole on disk" should "ask for the node as before, and not as a branch does" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val hole: Hole = node.loseTheReadSlot()
    val next: List[Block] = oracle.extend(chain.last, 1)
    val answer: BlockImportResult = node.evaluate(next)
    asksFor(answer, hole)
    answer should not be a[MissingNodeBesideTheHead]
    node.repair(hole) shouldBe RepairOutcome.Written
    node.evaluate(next) shouldBe a[BlockImportedToTop]
    node.holds(oracle, next.last)

  "The importer" should "fetch the hole under a fetched side branch, write it at its position and adopt the branch" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(side)))
      servedAndAdopted(hole)
    }

  // Blocks of a branch that all came by announcement are in no batch the fetcher picks, so no later fetch of headers
  // would meet the hole again
  it should "do so for a side branch that came by announcement, from its first block" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      // the first two do not outweigh the head and wait in the queue; the last makes the branch the heavier
      side.init.foreach { block =>
        importer ! BlockImporter.ImportNewBlock(block, PeerId("peer"))
        node.fetcher.awaitCond(node.blockQueue.isQueued(block.hash), 10.seconds)
        // the import has ended when the importer asks for the next blocks
        node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.PickBlocks => m }
      }
      importer ! BlockImporter.ImportNewBlock(side.last, PeerId("peer"))
      servedAndAdopted(hole)
    }

  it should "tell the escalation of a hole under a side branch as soon as a fetch has ended with nothing, and write nothing" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(side)))
      val asked = node.asked()
      node.feed.refusedWeight shouldBe None
      // no peer serves it
      asked.replyTo ! BlockFetcher.FetchedStateNode(Nil)
      val back = node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.InvalidateBlocksFrom => m }
      back.fromBlock shouldBe side.head.number.value
      back.toBlacklist shouldBe None
      node.fetcher.awaitCond(node.feed.refusedWeight.isDefined, 10.seconds)
      // counted from here by how far the branch grows, as any fault of this node: it is not given up at once
      node.escalated shouldBe empty
      node.rows.read(hole.position) shouldBe None
      node.bestHash shouldBe chain.last.hash
    }

  it should "tell the escalation for a branch that came by announcement, and ask again when its next block comes" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      side.init.foreach(block => announced(node, importer, block))
      importer ! BlockImporter.ImportNewBlock(side.last, PeerId("peer"))
      node.asked().replyTo ! BlockFetcher.FetchedStateNode(Nil)
      node.fetcher.awaitCond(node.feed.refusedWeight.isDefined, 10.seconds)
      val next = oracle.extend(side.last, 1).head
      importer ! BlockImporter.ImportNewBlock(next, PeerId("peer"))
      val again = node.asked()
      again.hash shouldBe hole.hash
      again.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.awaitCond(node.bestHash == next.hash, 15.seconds)
      node.escalated shouldBe empty
    }

  it should "have the state given up once such a branch has grown by 64 blocks and no peer serves the node" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      node.loseTheReadSlot(): Unit
      side.init.foreach(block => announced(node, importer, block))
      importer ! BlockImporter.ImportNewBlock(side.last, PeerId("peer"))
      node.asked().replyTo ! BlockFetcher.FetchedStateNode(Nil)
      node.fetcher.awaitCond(node.feed.refusedWeight.isDefined, 10.seconds)
      val grown = oracle.extend(side.last, 64)
      grown.foreach { block =>
        // sent until it is taken: an importer in the middle of an import drops it
        node.fetcher.awaitCond(
          { importer ! BlockImporter.ImportNewBlock(block, PeerId("peer")); node.blockQueue.isQueued(block.hash) },
          10.seconds
        )
        node.asked().replyTo ! BlockFetcher.FetchedStateNode(Nil)
      }
      // no peer serves it, whichever block asks; the retry tick of the importer brings a message to look again at
      importer ! BlockImporter.ImportNewBlock(grown.last, PeerId("peer"))
      node.fetcher.fishForMessage(20.seconds) {
        case m: BlockFetcher.FetchStateNode =>
          m.replyTo ! BlockFetcher.FetchedStateNode(Nil)
          false
        case _ => node.escalated.nonEmpty
      }: Unit
      node.escalated.toList shouldBe List(EscalationKind.LocalFault)
      node.bestHash shouldBe chain.last.hash
    }

  it should "tell the escalation and ask nobody when missing nodes are not to be fetched" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    Seq(true, false).foreach { byAnnouncement =>
      val fetchesNone = new Node(EphemDataSource(), redownloads = false)
      fetchesNone.evaluate(chain) shouldBe a[BlockImportedToTop]
      fetchesNone.running { importer =>
        fetchesNone.loseTheReadSlot(): Unit
        if byAnnouncement then side.foreach(block => announced(fetchesNone, importer, block))
        else importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(side)))
        fetchesNone.fetcher.awaitCond(fetchesNone.feed.refusedWeight.isDefined, 10.seconds)
        fetchesNone.fetcher.receiveWhile(500.millis, 100.millis) { case m => m }.collect {
          case m: BlockFetcher.FetchStateNode => m
        } shouldBe Nil
        fetchesNone.bestHash shouldBe chain.last.hash
      }
    }

  it should "take announced and mined blocks onto the head while the node of a side branch is fetched" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(side)))
      val asked = node.asked()
      node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.InvalidateBlocksFrom => m }: Unit
      // the batch's import has ended once one of the head's own is taken
      val first = oracle.beside(chain.last)
      node.fetcher.awaitCond(
        { importer ! BlockImporter.ImportNewBlock(first, PeerId("peer")); node.bestHash == first.hash },
        10.seconds
      )
      val mined = oracle.beside(first)
      node.fetcher.awaitCond({ importer ! BlockImporter.MinedBlock(mined); node.bestHash == mined.hash }, 10.seconds)
      node.feed.refusedWeight shouldBe None
      // and the node, when it comes, is written under the new head, and the branch, heavier still, adopted
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
      node.pathState.clock.awaitRest()
      node.holds(oracle, side.last)
    }

  it should "fetch one node beside the head at a time, however many blocks and branches meet one" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val first = node.lose(OtherSlot)
      val clearing = oracle.side(chain(2), Seq(5000), _ => Does.Writes(0))
      val children = clearing ++ oracle.extend(clearing.last, 8)
      children.foreach(node.queued(importer, _))
      val second = node.loseTheReadSlot()
      val other = oracle.side(chain(2), Seq(6000))
      other.foreach(node.queued(importer, _))
      node.settled(importer)
      node.askedFor().toSet shouldBe Set(first.hash)
      // the other branch has its turn once the first fetch has ended
      node.fetchReplyTo ! new BlockFetcher.NoStateNode(first.hash)
      node.queued(importer, oracle.extend(other.last, 1).head)
      node.asked().hash shouldBe second.hash
    }

  it should "write nothing with a reply that comes once the head has another node at the position, and go on" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      side.foreach(node.queued(importer, _))
      val asked = node.asked()
      // the audit fills the hole meanwhile, and the head's next block rewrites the slot
      node.repair(hole) shouldBe RepairOutcome.Written
      val rewrites = oracle.side(chain.last, Seq(1000), _ => Does.Writes(0x44)).head
      node.becomesTheHead(importer, rewrites)
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      val next = oracle.beside(rewrites)
      node.becomesTheHead(importer, next)
      node.holds(oracle, next)
    }

  it should "neither stop nor wait for a reply its store does not take, nor write one after it was stopped" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      side.foreach(node.queued(importer, _))
      val asked = node.asked()
      node.settled(importer)
      node.pathState.failClosed("closed by the test")
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      // it still answers its retry tick
      (1 to 3).foreach(_ => node.settled(importer))
      node.stop(importer)
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.rows.read(hole.position) shouldBe None
    }

  it should "fetch at once a hole on the head met while a side branch's node is fetched, whatever ends that fetch" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val beside = node.lose(OtherSlot)
      oracle.side(chain(2), Seq(5000), _ => Does.Writes(0)).foreach(node.queued(importer, _))
      node.asked().hash shouldBe beside.hash
      node.settled(importer)
      val onTheHead = node.loseTheReadSlot()
      val next = oracle.extend(chain.last, 1)
      importer ! BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(next)))
      val asked = node.asked()
      asked.hash shouldBe onTheHead.hash
      // the end of the fetch it took the place of, read late, does not end the head's wait
      asked.replyTo ! new BlockFetcher.NoStateNode(beside.hash)
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(onTheHead.node))
      node.fetcher.awaitCond(node.bestHash == next.last.hash, 10.seconds)
      node.feed.refusedWeight shouldBe None
    }

  it should "write a reply that comes while an import runs only when that import has ended" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      side.foreach(node.queued(importer, _))
      val asked = node.asked()
      node.settled(importer)
      val held = new CountDownLatch(1)
      val taken = new CountDownLatch(1)
      node.importLock
        .guard(IO.blocking { taken.countDown(); held.await() })
        .unsafeRunAndForget()(using IORuntime.global)
      taken.await()
      val next = oracle.beside(chain.last)
      importer ! BlockImporter.ImportNewBlock(next, PeerId("peer"))
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.receiveWhile(300.millis, 300.millis) { case m => m }: Unit
      node.rows.read(hole.position) shouldBe None
      held.countDown()
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
      node.pathState.clock.awaitRest()
      node.holds(oracle, side.last)
    }

  it should "try the branch again only when a branch being resolved is, and not lose it" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      side.foreach(node.queued(importer, _))
      val asked = node.asked()
      node.settled(importer)
      // a batch whose parent this node lacks: the branch below it is asked for
      importer ! picked(oracle.extend(side.last, 3).drop(2))
      node.asksForABranch()
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.awaitCond(node.rows.read(hole.position).isDefined, 10.seconds)
      // several picks later it is still what is asked for, and the head was left alone
      (1 to 3).foreach { _ =>
        importer ! BlockImporter.SyncRetryTick
        node.asksForABranch()
      }
      node.bestHash shouldBe chain.last.hash
      // the blocks asked for come, and their import ends the resolution
      importer ! picked(List(oracle.beside(chain.last)))
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
    }

  it should "try the branch again once the fetch of a deep branch has ended, and not lose it" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      val hole = node.loseTheReadSlot()
      side.foreach(node.queued(importer, _))
      val asked = node.asked()
      node.settled(importer)
      val deep = NonEmptyList.fromListUnsafe(oracle.side(chain(1), Seq(9000, 9000)).map(_.header))
      importer ! BlockImporter.FollowDeepBranch(BlockImporter.DeepBranch(chain(1).header, deep, 2, 0))
      node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.FetchBranch => m }: Unit
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.awaitCond(node.rows.read(hole.position).isDefined, 10.seconds)
      (1 to 3).foreach { _ =>
        importer ! BlockImporter.SyncRetryTick
        node.asksForABranch()
      }
      node.bestHash shouldBe chain.last.hash
      asked.replyTo ! BlockFetcher.BranchFetchEnded(deep.last.hash, BlockFetcher.BranchFetchEnded.Why.Stalled)
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
    }

  // After a restart the side blocks are in no queue: the branch is known by its last block, and fetched from below
  it should "fetch again whole a branch that stands on side blocks, when the node has come" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.evaluate(side.take(2) :+ oracle.invalidChild(side(1))) shouldBe a[BlockImportFailed]
    val restarted = new Node(node.source)
    restarted.running { importer =>
      val hole = restarted.loseTheReadSlot()
      importer ! BlockImporter.ImportNewBlock(side.last, PeerId("peer"))
      restarted.asked().replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      restarted.asksForABranch()
      importer ! picked(side)
      restarted.fetcher.awaitCond(restarted.bestHash == side.last.hash, 15.seconds)
      restarted.pathState.clock.awaitRest()
      restarted.holds(oracle, side.last)
    }

  it should "begin to count a branch's faults again when an announced block moves the head" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    node.running { importer =>
      node.loseTheReadSlot(): Unit
      def met(): Unit =
        importer ! picked(side)
        node.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.InvalidateBlocksFrom => m }: Unit
      // how often blocks are asked for in the time of a few ticks: hardly ever while the picks are spaced out
      def picks(): Int =
        node.fetcher.receiveWhile(3.seconds, 3.seconds) { case m => m }.count(_.isInstanceOf[BlockFetcher.PickBlocks])
      met()
      met()
      node.becomesTheHead(importer, oracle.beside(chain.last))
      met()
      picks() should be >= 2
      met()
      met()
      picks() should be <= 1
    }

  /** A node on a chain of six blocks, and a branch off its third that outweighs it by its last block alone. */
  private trait Case:
    val oracle = new Oracle
    val chain: List[Block] = oracle.extend(oracle.genesis, 6)
    val side: List[Block] = oracle.side(chain(2), Seq(1000, 1000, 5000))
    val node = new Node(EphemDataSource())
    node.evaluate(chain) shouldBe a[BlockImportedToTop]

    def asksFor(answer: BlockImportResult, hole: Hole): Unit = answer match
      case BlockImportFailedDueToMissingNode(missing: MissingStorageNodeException, imported) =>
        missing.hash shouldBe hole.hash
        missing.accountAddress shouldBe Reader.bytes
        missing.location shouldBe Some(hole.position.hp)
        imported shouldBe Nil
      case other => fail(s"the node is not asked for: $other")

    /** `block` announced, and the import of it ended: the importer asks for the next blocks. */
    def announced(to: Node, importer: TypedActorRef[BlockImporter.Command], block: Block): Unit =
      importer ! BlockImporter.ImportNewBlock(block, PeerId("peer"))
      to.fetcher.awaitCond(to.blockQueue.isQueued(block.hash) || to.bestHash == block.hash, 10.seconds)
      to.fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.PickBlocks => m }: Unit

    def picked(blocks: List[Block]): BlockImporter.Command =
      BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(blocks)))

    def servedAndAdopted(hole: Hole): Unit =
      val asked = node.asked()
      asked.hash shouldBe hole.hash
      asked.paths shouldBe Some(Seq(Seq(hole.position.owner.get, hole.position.hp)))
      // the state of the block the branch leaves the chain at, which every state above it holds the node of
      asked.stateRoot shouldBe Some(chain(2).header.stateRoot.value)
      node.bestHash shouldBe chain.last.hash
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(hole.node))
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
      node.pathState.clock.awaitRest()
      node.rows.read(hole.position).map(ByteString(_)) shouldBe Some(hole.node)
      node.holds(oracle, side.last)
      node.feed.refusedWeight shouldBe None
      node.escalated shouldBe empty
      // one fetch was enough
      node.fetcher.receiveWhile(500.millis, 100.millis) { case m => m }.collect { case m: BlockFetcher.FetchStateNode =>
        m
      } shouldBe Nil

object SideBranchHoleSpec:

  val SenderKeyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(BigInt(1, Hex.decode("f3202185c84325302d43887e90a2e23e7bc058d0450bb58ef2f7585765d7d48b")))
  val SenderAddress: Address = Address(SenderKeyPair)

  /** Reads slot 2; called with a word of data it then writes that word there: `PUSH1 2; SLOAD; POP; CALLDATASIZE;
    * ISZERO; PUSH1 15; JUMPI; PUSH1 0; CALLDATALOAD; PUSH1 2; SSTORE; JUMPDEST; STOP`.
    */
  val Reader: Address = Address(0x5104d)
  val ReaderCode: ByteString = ByteString(Hex.decode("600254503615600f576000356002555b00"))
  val ReadSlot: UInt256 = UInt256(2)
  val OtherSlot: UInt256 = UInt256(1)

  /** An account of the genesis with this code. */
  final case class Contract(at: Address, code: ByteString):
    val codeHash: ByteString = ByteString(kec256(code.toArray))
  private def contract(at: Int, code: String): Contract = Contract(Address(at), ByteString(Hex.decode(code)))
  private val readerHex = Hex.toHexString(Reader.bytes.toArray)

  // one for each way to another account's code (SideBranchCodeSpec): what each does with the reader
  val LoadsSizeOf: Contract = contract(0x5104e, s"73${readerHex}3b5000")
  val LoadsCodeOf: Contract = contract(0x5104f, s"60206000600073${readerHex}3c00")
  val LoadsHashOf: Contract = contract(0x51050, s"73${readerHex}3f5000")
  val CallsIt: Contract = contract(0x51051, s"6000600060006000600073${readerHex}61fffff15000")

  /** An account whose code is the EIP-7702 delegation to the reader. */
  val Delegated: Contract = contract(0x51052, s"ef0100$readerHex")

  /** Code a block deploys, and the init code that does: `PUSH2 5b00; PUSH1 0; MSTORE; PUSH1 2; PUSH1 30; RETURN`. */
  val DeployedCode: ByteString = ByteString(Hex.decode("5b00"))
  private val DeployingCode: ByteString = ByteString(Hex.decode("615b006000526002601ef3"))

  private val Genesis: GenesisData = GenesisData(
    nonce = ByteString(new Array[Byte](8)),
    mixHash = None,
    difficulty = "0x3e8",
    extraData = ByteString.empty,
    gasLimit = "0xf4240",
    coinbase = ByteString(new Array[Byte](20)),
    timestamp = "0xf4240",
    alloc = Map(
      Hex.toHexString(SenderAddress.bytes.toArray) ->
        GenesisAccount(None, UInt256(BigInt(10).pow(20)), None, None, None),
      // two slots, so that the storage trie's root is a branch and each slot a leaf of its own row
      Hex.toHexString(Reader.bytes.toArray) -> GenesisAccount(
        None,
        UInt256.Zero,
        Some(ReaderCode),
        None,
        Some(Map(OtherSlot -> UInt256(0x11), ReadSlot -> UInt256(0x22)))
      )
    ) ++ Seq(LoadsSizeOf, LoadsCodeOf, LoadsHashOf, CallsIt, Delegated).map(account =>
      Hex.toHexString(account.at.bytes.toArray) -> GenesisAccount(None, UInt256.Zero, Some(account.code), None, None)
    )
  )

  def refOf(header: BlockHeader): BlockRef = BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  /** What a block does with the contract. */
  enum Does:
    case Reads
    case Writes(value: Int)
    case LeavesItAlone
    case Calls(to: Address)
    case Deploys

  /** A row taken off the disk, and the node it held. */
  final case class Hole(position: PositionKey, node: ByteString):
    val hash: ByteString = ByteString(kec256(node.toArray))

  abstract class Host(source: EphemDataSource, rules: BlockchainConfig) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = rules
    override protected def seedDatabase(dataSource: EphemDataSource): Unit = dataSource.storage = source.storage

    val genesis: Block =
      GenesisDataLoader
        .over(blockchainReader, blockchainWriter, storagesInstance.storages)
        .loadGenesisData(Genesis)
        .get
      blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, 0).get

  /** Seals blocks by executing them apart from any node's import. */
  final class Oracle(
      rules: BlockchainConfig = Config.blockchains.blockchainConfig,
      fields: HeaderExtraFields = HefEmpty
  ) extends Host(EphemDataSource(), rules):
    scratchTheHeldState()

    def extend(parent: Block, count: Int): List[Block] =
      (1 to count).foldLeft(List.empty[Block])((made, _) =>
        made :+ seal(made.lastOption.getOrElse(parent), 1000, 0, Address(0x6d696e))
      )

    def side(parent: Block, difficulties: Seq[Int], does: Int => Does = _ => Does.Reads): List[Block] =
      difficulties.zipWithIndex.foldLeft(List.empty[Block]) { case (made, (difficulty, at)) =>
        made :+ seal(made.lastOption.getOrElse(parent), difficulty, 1, Address(0x6f746872), does(at))
      }

    /** A block on the head that has nothing to do with the contract. */
    def beside(parent: Block, tag: Byte = 0): Block =
      seal(parent, 1000, tag, Address(0x6d696e), Does.LeavesItAlone)

    /** A child of `parent` whose header commits to a state root no execution gives. */
    def invalidChild(parent: Block): Block =
      val valid = seal(parent, 5000, 2, Address(0x6f746872))
      valid.copy(header = valid.header.copy(stateRoot = TrieRoot(ByteString(Array.fill[Byte](32)(0x11)))))

    private def seal(parent: Block, difficulty: Int, tag: Byte, miner: Address, does: Does = Does.Reads): Block =
      val call = SignedTransaction.sign(
        LegacyTransaction(
          nonce = parent.number.value,
          gasPrice = GasPrice(1),
          gasLimit = GasAmount(100000),
          receivingAddress = does match
            case Does.LeavesItAlone => Some(Address(0xdead))
            case Does.Calls(to)     => Some(to)
            case Does.Deploys       => None
            case _                  => Some(Reader)
          ,
          value = 0,
          payload = does match
            case Does.Writes(value) => UInt256(value).bytes
            case Does.Deploys       => DeployingCode
            case _                  => ByteString.empty
        ),
        SenderKeyPair,
        None
      )
      val template = parent.header.copy(
        parentHash = parent.hash,
        number = parent.number + 1,
        difficulty = Difficulty(difficulty),
        unixTimestamp = Timestamp(parent.header.unixTimestamp.toLong + 15),
        extraData = ByteString(tag),
        beneficiary = miner.bytes,
        gasLimit = GasAmount(1000000),
        gasUsed = GasAmount.Zero,
        extraFields = fields
      )
      val block = Block(template, BlockBody(Seq(call), Nil))
      sealer.executeBlockNoValidation(block) match
        case Right((_, gasUsed, stateRoot)) =>
          val made = block.copy(header = template.copy(stateRoot = TrieRoot(stateRoot), gasUsed = GasAmount(gasUsed)))
          blockchainWriter.storeBlockByHashOnly(made).commit()
          made
        case Left(error) => throw new IllegalStateException(s"block ${template.number} could not be sealed: $error")

  /** The node under test, over what `from` holds: a fresh datadir, or another node's, as after a restart. */
  class Node(
      from: EphemDataSource,
      redownloads: Boolean = true,
      rules: BlockchainConfig = Config.blockchains.blockchainConfig
  ) extends Host(from, rules)
      with TestSyncConfig:
    override lazy val syncConfig: Config.SyncConfig =
      defaultSyncConfig.copy(
        redownloadMissingStateNodes = redownloads,
        maxQueuedBlockNumberAhead = 100,
        maxQueuedBlockNumberBehind = 100
      )

    val escalated: mutable.ArrayBuffer[EscalationKind] = mutable.ArrayBuffer.empty
    lazy val feed: PowEscalationFeed = new PowEscalationFeed(
      new EscalationWatch(new EscalationTrigger(64), () => 0L, escalated += _, (_, _) => ()),
      blockchainReader.getChainWeightByHash,
      () => blockchainReader.getBestBlockHeader.flatMap(head => blockchainReader.getChainWeightByHash(head.hash))
    )
    override lazy val powEscalationFeed: Option[PowEscalationFeed] = Some(feed)

    def source: EphemDataSource = storagesInstance.dataSource
    def pathState: PathStateStorage = storagesInstance.storages.pathStateStorage.get
    lazy val rows: PathNodeStorage = new PathNodeStorage(source)

    def keepsALayerOf(block: Block): Boolean = pathState.holdsLayer(refOf(block.header))

    def bestHash: BlockHash = blockchainReader.getBestBlockHeader.get.hash

    def evaluate(blocks: List[Block]): BlockImportResult =
      consensusAdapter
        .evaluateBranch(NonEmptyList.fromListUnsafe(blocks))(using IORuntime.global, blockchainConfig)
        .unsafeRunSync()(using IORuntime.global)

    /** The leaf of the slot every block reads goes from the disk, and from the cache of the rows with it. */
    def loseTheReadSlot(): Hole = lose(ReadSlot)

    def lose(slot: UInt256): Hole =
      val owner = ByteString(kec256(Reader.bytes.toArray))
      val read = HexPrefix.bytesToNibbles(kec256(slot.bytes.toArray))
      val (key, node) = PathStateTestKit
        .allRows(rows)
        ._2
        .filter { (key, _) =>
          val path = HexPrefix.decode(key.drop(owner.length).toArray)._1
          key.startsWith(owner) && path.nonEmpty && read.startsWith(path)
        }
        .maxBy(_._1.length)
      val position = PositionKey(Some(owner), key.drop(owner.length))
      pathState.clock.inFlight(StateMove(pathState.anchor.get, Map(position -> Some(node))))(
        source.update(rows.rowUpdates(Seq(position -> None)))
      )
      require(rows.read(position).isEmpty, "the row is still there")
      Hole(position, node)

    def repair(hole: Hole): RepairOutcome = pathState.repairNodeAt(hole.position, hole.hash, hole.node.toArray)

    /** The head is `block`, and the disk is its state, row for row, as the oracle executed it. */
    def holds(oracle: Oracle, block: Block): Unit =
      require(bestHash == block.hash, s"the head is not block ${block.number}")
      require(pathState.anchor.contains(refOf(block.header)), "the anchor is not the head")
      val states = RawTrieWalk.statePositions(
        block.header.stateRoot.value.toArray,
        hash => oracle.scratchNodes.get(ByteString(hash)).getOrElse(throw new IllegalStateException("no such node"))
      )
      val expected = (
        states.getOrElse(None, Map.empty),
        states.collect { case (Some(owner), trie) => trie.map((path, node) => (owner ++ path) -> node) }.flatten.toMap
      )
      require(PathStateTestKit.allRows(rows) == expected, s"the disk is not the state of block ${block.number}")

    def codes: EvmCodeStorage = storagesInstance.storages.evmCodeStorage

    /** The code store the importer writes to. */
    protected def importersCode: EvmCodeStorage = codes

    private lazy val testKit: ActorTestKit = ActorTestKit()
    private given ActorSystem = testKit.system.classicSystem
    lazy val fetcher: TestProbe = TestProbe()

    def asked(): BlockFetcher.FetchStateNode =
      fetcher.fishForSpecificMessage(15.seconds) { case m: BlockFetcher.FetchStateNode => m }

    // what the importer asked the fetcher for, other than what a test looked for
    private var requests: Vector[BlockFetcher.FetchStateNode] = Vector.empty
    private def heard(): Unit =
      requests ++= fetcher
        .receiveWhile(200.millis, 50.millis) { case m => m }
        .collect { case m: BlockFetcher.FetchStateNode => m }
    def askedFor(): Seq[ByteString] = requests.map(_.hash)
    def fetchReplyTo: TypedActorRef[BlockFetcher.FetchResponse] = requests.last.replyTo

    /** Sent until it is taken: an importer in the middle of an import drops it. */
    def queued(importer: TypedActorRef[BlockImporter.Command], block: Block): Unit =
      fetcher.awaitCond(
        { importer ! BlockImporter.ImportNewBlock(block, PeerId("peer")); blockQueue.isQueued(block.hash) },
        10.seconds
      )
    def becomesTheHead(importer: TypedActorRef[BlockImporter.Command], block: Block): Unit =
      fetcher.awaitCond(
        { importer ! BlockImporter.ImportNewBlock(block, PeerId("peer")); bestHash == block.hash },
        10.seconds
      )

    /** The import that ran, if one did, has ended: the importer answers its retry tick by asking for blocks. */
    def settled(importer: TypedActorRef[BlockImporter.Command]): Unit =
      heard()
      importer ! BlockImporter.SyncRetryTick
      fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.PickBlocks => m }: Unit

    def asksForABranch(): Unit =
      fetcher.fishForSpecificMessage(10.seconds) { case m: BlockFetcher.StrictPickBlocks => m }: Unit

    def stop(importer: TypedActorRef[BlockImporter.Command]): Unit = testKit.stop(importer)
    lazy val importLock: ImportLock = ImportLock()

    /** `test` with this node's importer running, on proof of work. */
    def running(test: TypedActorRef[BlockImporter.Command] => Any): Unit =
      try
        val importer = testKit.spawn(
          BlockImporter(
            fetcher.ref.toTyped[BlockFetcher.FetchCommand],
            consensusAdapter,
            blockchainReader,
            blockchainWriter,
            importersCode,
            new BranchResolution(blockchainReader),
            syncConfig,
            TestProbe().ref.toTyped[com.chipprbots.ethereum.ommers.OmmersPool.Command],
            TestProbe().ref.toTyped,
            TestProbe().ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
            testKit.spawn(
              org.apache.pekko.actor.typed.pubsub.Topic[com.chipprbots.ethereum.jsonrpc.NewBlockImported](
                "side-branch-hole-block-topic"
              )
            ),
            TestProbe().ref.toTyped,
            TestProbe().ref.toTyped,
            TestProbe().ref.toTyped,
            CacheBasedBlacklist.empty(100),
            this,
            exhausts = new BlockImporter.ExhaustCount,
            importLock = importLock
          )
        )
        fetcher.expectMsgClass(10.seconds, classOf[BlockFetcher.Start])
        test(importer): Unit
      finally testKit.shutdownTestKit()
