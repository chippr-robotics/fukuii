package com.chipprbots.ethereum.network

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.PeerListSupportNg.PeerWithInfo
import com.chipprbots.ethereum.blockchain.sync.regular.BlockBroadcast
import com.chipprbots.ethereum.blockchain.sync.regular.BlockBroadcast.BlockToBroadcast
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.history.HistoryRange
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.Command
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.handshaker.*
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETH69
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

/** Spec 018 T300, PR1 (C9 d8, herald H1 and H2): every eth/69+ `Status` and every `BlockRangeUpdate` carry `min(latest,
  * max(cutoff, L))`, read at send time from the cached range, with no new send; a `Status` whose earliest is above its
  * latest is refused on eth/69 and eth/70. Before C9a all four sites sent 0.
  */
class HistoryAdvertisingSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  implicit val ioRuntimeForForkId: IORuntime = IORuntime.global

  trait TestSetup extends SecureRandomBuilder with EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = Config.blockchains.blockchains("plataberget")

    val genesisHeader: BlockHeader = Fixtures.Blocks.Genesis.header.copy(unixTimestamp = Timestamp(0))
    val genesisWeight: ChainWeight = ChainWeight.zero.increase(genesisHeader)
    blockchainWriter.save(
      Block(genesisHeader, Fixtures.Blocks.Genesis.body),
      Nil,
      genesisWeight,
      saveAsBestBlock = true
    )

    val amsterdamTimestamp: Long = blockchainConfig.forkTimestamps.amsterdamTimestamp.getOrElse(
      throw new IllegalStateException("plataberget config has no amsterdamTimestamp — fixture is stale")
    )
    val latest: BigInt = BigInt(5)
    val bestHeader: BlockHeader = genesisHeader.copy(
      parentHash = genesisHeader.hash,
      number = BlockNumber(latest),
      unixTimestamp = Timestamp(amsterdamTimestamp)
    )
    blockchainWriter.save(
      Block(bestHeader, Fixtures.Blocks.Genesis.body),
      Nil,
      genesisWeight.increase(bestHeader),
      saveAsBestBlock = true
    )

    val appState: AppStateStorage = storagesInstance.storages.appStateStorage

    /** A SNAP hand-off at `pivot`, with no backfill below it: L = pivot + 1. */
    def snapHandedOffAt(pivot: BigInt): Unit =
      appState.putSnapSyncPivotBlock(pivot).and(appState.snapSyncDone()).commit()
      appState.historyRange.refresh()

    lazy val nodeStatusHolder = new AtomicReference(
      NodeStatus(generateKeyPair(secureRandom), ServerStatus.NotListening, ServerStatus.NotListening)
    )

    val handshakerConfig: NetworkHandshakerConfiguration = new NetworkHandshakerConfiguration:
      override val forkResolverOpt: Option[ForkResolver] = None
      override val nodeStatusHolder: AtomicReference[NodeStatus] = TestSetup.this.nodeStatusHolder
      override val peerConfiguration: PeerConfiguration = Config.Network.peer
      override val blockchain: Blockchain = TestSetup.this.blockchain
      override val appStateStorage: AppStateStorage = TestSetup.this.appState
      override val blockchainReader: BlockchainReader = TestSetup.this.blockchainReader
      override val blockchainConfig: BlockchainConfig = TestSetup.this.blockchainConfig

    val localForkId: ForkId =
      ForkId.create(genesisHeader.hash.value, 0L, blockchainConfig)(latest, amsterdamTimestamp)

    def eth69(): EthNodeStatus69ExchangeState = EthNodeStatus69ExchangeState(handshakerConfig, Capability.ETH69)
    def eth70(): EthNodeStatus70ExchangeState = EthNodeStatus70ExchangeState(handshakerConfig, Capability.ETH70)

    def sentEarliest(state: NodeStatusExchangeState[?]): BigInt =
      state.nextMessage.messageToSend.underlyingMsg match
        case s: ETHPackets.Status69.Status69 => s.earliestBlock
        case s: ETHPackets.Status70.Status70 => s.earliestBlock
        case other                           => fail(s"not an eth/69+ Status: $other")

    def status69(earliest: BigInt, latestBlock: BigInt): Message = ETHPackets.Status69.Status69(
      protocolVersion = Capability.ETH69.version,
      networkId = Config.Network.peer.networkId,
      genesisHash = genesisHeader.hash.value,
      forkId = localForkId,
      earliestBlock = earliest,
      latestBlock = latestBlock,
      latestBlockHash = bestHeader.hash.value
    )

    def status70(earliest: BigInt, latestBlock: BigInt): Message = ETHPackets.Status70.Status70(
      protocolVersion = Capability.ETH70.version,
      networkId = Config.Network.peer.networkId,
      genesisHash = genesisHeader.hash.value,
      forkId = localForkId,
      earliestBlock = earliest,
      latestBlock = latestBlock,
      latestBlockHash = bestHeader.hash.value
    )

  behavior of "the earliest block in an eth/69+ Status"

  it should "be 0 on a node that holds every block (a full sync: no pivot, no checkpoint)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    appState.historyRange.deriveAtStart()
    sentEarliest(eth69()) shouldBe 0
    sentEarliest(eth70()) shouldBe 0

  it should "be P + 1 on a node mid-backfill after a SNAP hand-off at P (not 0), on eth/69 and eth/70" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    snapHandedOffAt(BigInt(3))
    sentEarliest(eth69()) shouldBe 4
    sentEarliest(eth70()) shouldBe 4

  it should "never be above the latest block it sends" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    snapHandedOffAt(latest) // L = latest + 1
    sentEarliest(eth69()) shouldBe latest
    sentEarliest(eth70()) shouldBe latest

  it should "be read at send time from the cached range, which only a refresh moves" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    snapHandedOffAt(BigInt(3))
    appState.putBackfillBestBody(3).and(appState.putBackfillBestReceipt(3)).and(appState.putHistoryEarliest(0)).commit()
    sentEarliest(eth69()) shouldBe 4 // the cache still says P + 1
    appState.historyRange.refresh()
    sentEarliest(eth69()) shouldBe 0
    sentEarliest(eth70()) shouldBe 0

  behavior of "a received eth/69+ Status (herald H2)"

  it should "be refused when its earliest block is above its latest, on eth/69" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    eth69().applyResponseMessage(status69(earliest = latest + 1, latestBlock = latest)) match
      case DisconnectedState(Disconnect.Reasons.BreachOfProtocol, false) => succeed
      case other => fail(s"expected a BreachOfProtocol disconnect, got: $other")

  it should "be refused when its earliest block is above its latest, on eth/70" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    eth70().applyResponseMessage(status70(earliest = latest + 1, latestBlock = latest)) match
      case DisconnectedState(Disconnect.Reasons.BreachOfProtocol, false) => succeed
      case other => fail(s"expected a BreachOfProtocol disconnect, got: $other")

  it should "be accepted with earliest equal to latest, on eth/69 and eth/70" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    eth69().applyResponseMessage(status69(earliest = latest, latestBlock = latest)) shouldBe a[ConnectedState[?]]
    eth70().applyResponseMessage(status70(earliest = latest, latestBlock = latest)) shouldBe a[ConnectedState[?]]

  behavior of "the earliest block in a BlockRangeUpdate"

  trait BroadcastSetup:
    val probe: TestProbe[Command] = createTestProbe[NetworkPeerManagerActor.Command]()
    val held = new AtomicReference[HistoryRange](HistoryRange(cutoff = 0, lowestHeld = 4))
    val peer: Peer = Peer(
      PeerId("eth69-peer"),
      new java.net.InetSocketAddress("127.0.0.1", 0),
      createTestProbe[PeerActor.Command]().ref,
      false
    )
    val eth69Info: PeerInfo = PeerInfo(
      remoteStatus = RemoteStatus(
        capability = Capability.ETH69,
        networkId = 1,
        chainWeight = ChainWeight.totalDifficultyOnly(BigInt(1)),
        bestHash = Fixtures.Blocks.Genesis.header.hash.value,
        genesisHash = Fixtures.Blocks.Genesis.header.hash.value,
        latestBlock = Some(BigInt(1))
      ),
      chainWeight = ChainWeight.totalDifficultyOnly(BigInt(1)),
      forkAccepted = true,
      maxBlockNumber = BigInt(1),
      bestBlockHash = Fixtures.Blocks.Genesis.header.hash.value
    )
    val peers: Map[PeerId, PeerWithInfo] = Map(peer.id -> PeerWithInfo(peer, eth69Info))

    def header(n: Int): BlockHeader = Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(n))

    /** The BlockRangeUpdates among the next `n` messages (a PoW broadcast to an eth/69 peer is NewBlock, NewBlockHashes
      * and the BlockRangeUpdate; a canonical-head announce to one is the BlockRangeUpdate alone).
      */
    def brus(n: Int = 1): Seq[ETH69.BlockRangeUpdate] =
      probe.receiveMessages(n, 3.seconds).collect {
        case NetworkPeerManagerActor.SendMessageCmd(m, _) if m.underlyingMsg.isInstanceOf[ETH69.BlockRangeUpdate] =>
          m.underlyingMsg.asInstanceOf[ETH69.BlockRangeUpdate]
      }

  it should "carry the held range's earliest on a proof-of-work block broadcast, read at each send" taggedAs (
    UnitTest,
    NetworkTest
  ) in new BroadcastSetup:
    val bb = new BlockBroadcast(probe.ref, () => held.get(), isPoWChain = true)
    bb.broadcastBlock(
      BlockToBroadcast(Block(header(10), BlockBody(Nil, Nil)), ChainWeight.totalDifficultyOnly(BigInt(2))),
      peers
    )
    brus(3).map(_.earliestBlock) shouldBe Seq(BigInt(4))
    held.set(HistoryRange.Full) // the backfill ended; the next send carries it
    bb.broadcastBlock(
      BlockToBroadcast(Block(header(11), BlockBody(Nil, Nil)), ChainWeight.totalDifficultyOnly(BigInt(3))),
      peers
    )
    brus(3).map(_.earliestBlock) shouldBe Seq(BigInt(0))

  it should "carry the held range's earliest on a canonical-head announce (proof of stake)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new BroadcastSetup:
    val bb = new BlockBroadcast(probe.ref, () => held.get(), isPoWChain = false)
    bb.announceCanonicalHead(header(64), peers)
    brus().map(b => (b.earliestBlock, b.latestBlock)) shouldBe Seq((BigInt(4), BigInt(64)))

  it should "never carry an earliest above the latest it announces" taggedAs (
    UnitTest,
    NetworkTest
  ) in new BroadcastSetup:
    held.set(HistoryRange(cutoff = 0, lowestHeld = 100))
    val bb = new BlockBroadcast(probe.ref, () => held.get(), isPoWChain = false)
    bb.announceCanonicalHead(header(64), peers)
    brus().map(_.earliestBlock) shouldBe Seq(BigInt(64))

  it should "send nothing when only the earliest block changes (no new trigger, H1)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup with BroadcastSetup:
    val bb = new BlockBroadcast(probe.ref, () => appState.historyRange.current, isPoWChain = false)
    bb.announceCanonicalHead(header(64), peers)
    brus().map(_.earliestBlock) shouldBe Seq(BigInt(0))
    snapHandedOffAt(BigInt(3)) // L moves to 4 and the cache is refreshed
    probe.expectNoMessage(200.millis)
    // the PoS cadence is unchanged: a head 31 blocks on sends no BlockRangeUpdate, whatever the range did
    bb.announceCanonicalHead(header(95), peers)
    probe.expectNoMessage(200.millis)
    bb.announceCanonicalHead(header(96), peers)
    brus().map(_.earliestBlock) shouldBe Seq(BigInt(4))
