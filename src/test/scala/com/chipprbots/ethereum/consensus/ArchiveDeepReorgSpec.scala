package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe

import cats.data.NonEmptyList

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor
import com.chipprbots.ethereum.consensus.ReorgBlockhashParitySpec
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** B-1149 (forge F1): a reorganisation longer than the fetcher holds ready, met by the block importer of an archive.
  * With the shipped setting (512) the archive waits for its operator, and names the setting; started with a higher one,
  * on the same data directory, it follows the branch. Nothing is cleared, and the history goes back to the genesis.
  *
  * The node is the one of [[ReorgBlockhashParitySpec]]: real blocks, stores, consensus and escalation. The peers and
  * the fetcher are the test's (the importer's messages for them are its package's, which this file is of; it lies with
  * the spec whose node it uses, since the two have to be in one test unit). The fetcher keeps to its bound: it is never
  * asked for more blocks than it holds ready.
  */
// scalastyle:off magic.number
class ArchiveDeepReorgSpec extends AnyFlatSpec with Matchers:

  private val kit = new ReorgBlockhashParitySpec
  private val Fork = 4
  private val Shipped = 512
  // the head is further above the fork than the shipped setting, and the branch is the longer
  private val OwnBlocks = Fork + 520
  private val BranchBlocks = 530
  private val Weight = BigInt(200000)

  /** A start of the archive on `source`, and its importer. */
  final private class Started(source: EphemDataSource, readyBlocks: Int, restart: Boolean):
    val node: kit.Node =
      new kit.Node(guard = true, ReorgBlockhashParitySpec.archiveOfShortViews, Some(source), restart):
        override lazy val syncConfig: SyncConfig =
          SyncConfig(com.chipprbots.ethereum.utils.Config.config).copy(maxReadyBlocksQueueSize = readyBlocks)
    given system: ActorSystem = node.classicSystem
    val fetcher: TestProbe = TestProbe()
    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    private val others: TestProbe = TestProbe()
    private val storages = node.storagesInstance.storages
    lazy val importer: TypedActorRef[BlockImporter.Command] = system.spawn(
      BlockImporter(
        fetcher.ref.toTyped[BlockFetcher.FetchCommand],
        node.consensusAdapter,
        node.blockchainReader,
        node.blockchainWriter,
        storages.stateStorage,
        storages.evmCodeStorage,
        new BranchResolution(node.blockchainReader),
        node.syncConfig,
        others.ref.toTyped,
        others.ref.toTyped,
        others.ref.toTyped,
        system.spawn(Topic[NewBlockImported]("heads"), "heads"),
        others.ref.toTyped,
        peerEventBus.ref.toTyped,
        networkPeerManager.ref.toTyped,
        node.blockchain,
        CacheBasedBlacklist.empty(10),
        node,
        reorgState = node.blockchain,
        exhausts = new BlockImporter.ExhaustCount,
        importLock = ImportLock()
      ),
      "importer"
    )
    private val peer =
      Peer(PeerId("master"), new java.net.InetSocketAddress("127.0.0.1", 9), TestProbe().ref.toTyped, false)

    /** The importer finds that a peer's chain leaves this one at the fork, as a fork recovery does. */
    def meetsTheFork(): Unit =
      importer
      fetcher.expectMsgClass(20.seconds, classOf[BlockFetcher.Start])
      importer ! BlockImporter.StartForkRecovery(BigInt(OwnBlocks))
      importer ! BlockImporter.BranchResolverMsg(
        FastSyncBranchResolverActor.BranchResolvedSuccessful(BigInt(Fork), peer)()
      )

    /** Answers the requests for the branch's headers until the archive is held. */
    def answersHeadersUntilHeld(branch: Vector[BlockHeader]): Unit =
      while node.archiveHolds.get.held.isEmpty do
        val asked = networkPeerManager.receiveOne(2.seconds) match
          case NetworkPeerManagerActor.SendMessageCmd(message, to) =>
            message.underlyingMsg match
              case request: GetBlockHeaders if request.block.isLeft => Some((request, to))
              case _                                                => None
          case _ => None
        asked.foreach { (request, to) =>
          val answerTo = peerEventBus.fishForSpecificMessage(5.seconds) {
            case SubscribeCmd(MessageClassifier(codes, _), subscriber) if codes.contains(Codes.BlockHeadersCode) =>
              subscriber
          }
          val from = (request.block.left.toOption.get - Fork - 1).toInt
          answerTo ! MessageFromPeer(
            BlockHeaders(request.requestId, branch.slice(from, from + request.maxHeaders.toInt)),
            to
          )
        }

    def head: BigInt = node.blockchainReader.getBestBlockNumber
    def historyFrom: Option[BigInt] = storages.appStateStorage.getArchiveStart().map(_.number)
    def stop(): Unit =
      val _ = Await.result(system.terminate(), 30.seconds)

  "An archive that meets a heavier branch longer than the fetcher holds ready" should
    "wait and name the setting, and follow the branch once it is raised, with nothing cleared" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val oracle = new kit.Oracle
      val own: List[Block] = oracle.extendCanonical(oracle.genesis, OwnBlocks, difficulty = Weight)
      val branch: List[Block] = oracle.extendSide(own(Fork - 1), BranchBlocks, difficulty = Weight, tag = 0x61)
      val source = EphemDataSource()

      val first = new Started(source, Shipped, restart = false)
      try
        own.grouped(100).foreach(first.node.importAll)
        first.head shouldBe BigInt(OwnBlocks)
        first.meetsTheFork()
        first.answersHeadersUntilHeld(branch.map(_.header).toVector)
        val held = first.node.archiveHolds.get.held.get
        (held.branch.number, held.branch.hash) shouldBe ((BigInt(Fork + 1), branch.head.hash.value))
        held.reach shouldBe Some(BigInt(OwnBlocks - Fork))
        held.why should include("sync.max-ready-blocks-queue-size")
        first.head shouldBe BigInt(OwnBlocks)
        first.historyFrom shouldBe Some(BigInt(0))
      finally first.stop()

      val second = new Started(source, 2 * (OwnBlocks - Fork), restart = true)
      try
        second.node.archiveHolds.get.held should not be empty
        second.meetsTheFork()
        fishFor(second.fetcher) { case BlockFetcher.InvalidateBlocksFrom(from, _, _) => from } shouldBe
          BigInt(Fork + 1)
        val pick = fishFor(second.fetcher) { case pick: BlockFetcher.StrictPickBlocks => pick }
        (pick.from, pick.atLEastWith) shouldBe ((BigInt(Fork + 1), BigInt(OwnBlocks)))
        (pick.atLEastWith - pick.from + 1) should be <= BigInt(second.node.syncConfig.maxReadyBlocksQueueSize)
        pick.replyTo ! BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(branch))
        val deadline = System.nanoTime() + 120.seconds.toNanos
        while second.node.archiveHolds.get.held.nonEmpty && System.nanoTime() < deadline do Thread.onSpinWait()

        second.node.archiveHolds.get.held shouldBe None
        second.node.bestHash shouldBe branch.last.hash
        second.node.storagesInstance.storages.appStateStorage.getArchiveHold() shouldBe None
        second.node.storagesInstance.storages.appStateStorage.getStateEscalationLast() shouldBe None
        second.historyFrom shouldBe Some(BigInt(0))
        // the state of a block of the branch, and of one under the fork, out of the history
        Seq(own(1), branch(3), branch.last).foreach { block =>
          ReadScope.run(
            second.node.blockchainReader.accountAt(block.header, ReorgBlockhashParitySpec.SenderAddress)
          ) should not be empty
        }
      finally second.stop()
    }

  private def fishFor[A](probe: TestProbe)(what: PartialFunction[Any, A]): A =
    probe.fishForSpecificMessage(30.seconds)(what)
