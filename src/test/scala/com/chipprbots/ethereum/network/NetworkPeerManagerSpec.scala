package com.chipprbots.ethereum.network

import java.net.InetSocketAddress

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import ch.qos.logback.classic.spi.ILoggingEvent
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Fixtures.Blocks.DaoForkBlock
import com.chipprbots.ethereum.Fixtures.Blocks.Genesis
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.*
import com.chipprbots.ethereum.network.PeerActor.DisconnectPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.PeerDisconnected
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.PeerHandshakeSuccessful
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.*
import com.chipprbots.ethereum.network.PeerEventBusActor.UnsubscribeCmd
import com.chipprbots.ethereum.network.p2p.MessageSerializable
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockRangeUpdate
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlock
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlockHashes.BlockHash
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlockHashes.NewBlockHashes
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

class NetworkPeerManagerSpec extends AnyFlatSpec with Matchers:

  it should "start with the peers initial info as provided" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)
    setupNewPeer(peer2, peer2Probe, peer2Info)

    // PeersInfoRequest should work properly
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(peer1Info)))
    peersInfoHolder ! PeerInfoRequestCmd(peer2.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(peer2Info)))
    peersInfoHolder ! PeerInfoRequestCmd(peer3.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))

    // GetHandshakedPeers should work properly
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(HandshakedPeers(Map(peer1 -> peer1Info, peer2 -> peer2Info)))

  it should "update max peer when receiving new block (ETH68)" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // given
    val newBlockWeight: ChainWeight = ChainWeight.totalDifficultyOnly(300)
    val firstHeader: BlockHeader = baseBlockHeader.copy(number = BlockNumber(peer1Info.maxBlockNumber + 4))
    val firstBlock: NewBlock = NewBlock(Block(firstHeader, BlockBody(Nil, Nil)), newBlockWeight.totalDifficulty.value)

    val secondHeader: BlockHeader = baseBlockHeader.copy(number = BlockNumber(peer2Info.maxBlockNumber + 2))
    val secondBlock: NewBlock = NewBlock(Block(secondHeader, BlockBody(Nil, Nil)), newBlockWeight.totalDifficulty.value)

    // when
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(firstBlock, peer1.id))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(secondBlock, peer1.id))

    // then
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    val expectedPeerInfo: PeerInfo = initialPeerInfo
      .withBestBlockData(initialPeerInfo.maxBlockNumber + 4, firstHeader.hash.value)
      .withChainWeight(newBlockWeight)
    requestSender.expectMsg(PeerInfoResponse(Some(expectedPeerInfo)))

  it should "update max peer when receiving block header" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // given
    val firstHeader: BlockHeader = baseBlockHeader.copy(number = BlockNumber(peer1Info.maxBlockNumber + 4))
    val secondHeader: BlockHeader = baseBlockHeader.copy(number = BlockNumber(peer1Info.maxBlockNumber + 2))

    // when
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(BlockHeaders(BigInt(0), Seq(firstHeader, secondHeader, blockchainReader.genesisHeader)), peer1.id)
    )

    // then
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(
      PeerInfoResponse(Some(peer1Info.withBestBlockData(initialPeerInfo.maxBlockNumber + 4, firstHeader.hash.value)))
    )

  it should "update max peer when receiving new block hashes" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // given
    val firstBlockHash: BlockHash = BlockHash(ByteString(Hex.decode("00" * 32)), peer1Info.maxBlockNumber + 2)
    val secondBlockHash: BlockHash = BlockHash(ByteString(Hex.decode("01" * 32)), peer1Info.maxBlockNumber + 5)

    // when
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(NewBlockHashes(Seq(firstBlockHash, secondBlockHash)), peer1.id))

    // then
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(
      PeerInfoResponse(Some(peer1Info.withBestBlockData(peer1Info.maxBlockNumber + 5, secondBlockHash.hash)))
    )

  // forge W-a (B-284): a peer that told of A at a height and then sent B whole at that height holds B: its head is
  // recorded as B, so a block this node takes on a tie is not sent back to the peer that sent it. An announcement at
  // the same height moves nothing
  it should "record a block a peer sent whole at its known height as its head, and not an announcement at that height" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    val height: BigInt = peer1Info.maxBlockNumber + 3
    val announced: BlockHash = BlockHash(ByteString(Hex.decode("0a" * 32)), height)
    val sent: BlockHeader = baseBlockHeader.copy(number = BlockNumber(height), extraData = ByteString("B"))
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(300)
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(NewBlockHashes(Seq(announced)), peer1.id))
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(NewBlock(Block(sent, BlockBody(Nil, Nil)), weight.totalDifficulty.value), peer1.id)
    )
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    val afterBlock: PeerInfo = requestSender.expectMsgType[PeerInfoResponse].peerInfo.get
    afterBlock.maxBlockNumber shouldBe height
    afterBlock.bestBlockHash shouldBe sent.hash.value

    // another announcement at that height: the head stays the block it sent
    val other: BlockHash = BlockHash(ByteString(Hex.decode("0b" * 32)), height)
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(NewBlockHashes(Seq(other)), peer1.id))
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.get.bestBlockHash shouldBe sent.hash.value

  it should "update max peer block when receiving ETH69 BlockRangeUpdate" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    // ETH/69 peers send BlockRangeUpdate instead of NewBlock to announce their chain tip.
    // NetworkPeerManagerActor must update peerInfo.maxBlockNumber from BlockRangeUpdate.latestBlock.
    // The inbound decoder produces ETHPackets.BlockRangeUpdate (not ETH69.BlockRangeUpdate).
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    val newLatestBlock: BigInt = peer1Info.maxBlockNumber + 7
    val newLatestBlockHash: ByteString = ByteString(Array.fill(32)(0xab.toByte))
    val blockRangeUpdate: BlockRangeUpdate = BlockRangeUpdate(
      earliestBlock = BigInt(0),
      latestBlock = newLatestBlock,
      latestBlockHash = newLatestBlockHash
    )

    peersInfoHolder ! PeerEventCmd(MessageFromPeer(blockRangeUpdate, peer1.id))

    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    // the range the peer advertises is replaced as well (B-552)
    requestSender.expectMsg(
      PeerInfoResponse(
        Some(
          peer1Info
            .withBestBlockData(newLatestBlock, newLatestBlockHash)
            .copy(remoteStatus =
              peer1Info.remoteStatus.copy(earliestBlock = Some(BigInt(0)), latestBlock = Some(newLatestBlock))
            )
        )
      )
    )

  // B-552 (spec 018 C9a): the range a peer advertises is kept, so that a backfill asks it only for blocks it holds. It
  // moves either way (go-ethereum accepts a lower earliest as well as a higher one; EIP-7642 has no monotonicity rule).
  it should "store the range an ETH69 peer advertises in each BlockRangeUpdate, earliest block included" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    def rangeOfPeer(): Option[(BigInt, BigInt)] =
      peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
      requestSender.expectMsgType[PeerInfoResponse].peerInfo.get.remoteStatus.advertisedRange

    val head: BigInt = peer1Info.maxBlockNumber + 100
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(BlockRangeUpdate(BigInt(40), head, ByteString(Array.fill(32)(0x01.toByte))), peer1.id)
    )
    rangeOfPeer() shouldBe Some((BigInt(40), head))

    // the peer pruned further
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(BlockRangeUpdate(BigInt(90), head + 1, ByteString(Array.fill(32)(0x02.toByte))), peer1.id)
    )
    rangeOfPeer() shouldBe Some((BigInt(90), head + 1))

    // and back: a backfill lowered its earliest block
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(BlockRangeUpdate(BigInt(10), head + 2, ByteString(Array.fill(32)(0x03.toByte))), peer1.id)
    )
    rangeOfPeer() shouldBe Some((BigInt(10), head + 2))

  it should "ignore ETH69 BlockRangeUpdate when latestBlock is not higher than current" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // Send a BlockRangeUpdate with a lower block number — peer info should not regress
    // The inbound decoder produces ETHPackets.BlockRangeUpdate (not ETH69.BlockRangeUpdate).
    val staleLatestBlock: BigInt = peer1Info.maxBlockNumber - 1
    val blockRangeUpdate: BlockRangeUpdate = BlockRangeUpdate(
      earliestBlock = BigInt(0),
      latestBlock = staleLatestBlock,
      latestBlockHash = ByteString(Array.fill(32)(0xcc.toByte))
    )

    peersInfoHolder ! PeerEventCmd(MessageFromPeer(blockRangeUpdate, peer1.id))

    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    // maxBlockNumber should remain unchanged; the range the peer advertises is what it said last (B-552)
    requestSender.expectMsg(
      PeerInfoResponse(
        Some(
          peer1Info.copy(remoteStatus =
            peer1Info.remoteStatus.copy(earliestBlock = Some(BigInt(0)), latestBlock = Some(staleLatestBlock))
          )
        )
      )
    )

  it should "update the peer total difficulty when receiving a NewBlock" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // given
    val newBlock: NewBlock = NewBlock(baseBlock, initialPeerInfo.chainWeight.totalDifficulty.value + 1)

    // when
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(newBlock, peer1.id))

    // then
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(
      PeerInfoResponse(Some(peer1Info.withChainWeight(ChainWeight.totalDifficultyOnly(newBlock.totalDifficulty))))
    )

  it should "update the fork accepted when receiving the fork block" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // given
    val blockHeaders: BlockHeaders = BlockHeaders(BigInt(0), Seq(DaoForkBlock.header))

    // when
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(blockHeaders, peer1.id))

    // then
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(peer1Info.withForkAccepted(true))))

  it should "disconnect from a peer with different fork block" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // given
    val blockHeaders: BlockHeaders =
      BlockHeaders(BigInt(0), Seq(Genesis.header.copy(number = Fixtures.Blocks.DaoForkBlock.header.number)))

    // when
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(blockHeaders, peer1.id))

    // then
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(peer1Info)))
    peer1Probe.expectMsg(DisconnectPeer(Disconnect.Reasons.UselessPeer))

  it should "remove peers information when a peers is disconnected" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()

    setupNewPeer(peer1, peer1Probe, peer1Info)
    setupNewPeer(peer2, peer2Probe, peer2Info)

    peersInfoHolder ! PeerEventCmd(PeerDisconnected(peer2.id))

    // PeersInfoRequest should work properly
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(peer1Info)))
    peersInfoHolder ! PeerInfoRequestCmd(peer2.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))
    peersInfoHolder ! PeerInfoRequestCmd(peer3.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))

    // GetHandshakedPeers should work properly
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(HandshakedPeers(Map(peer1 -> peer1Info)))

    peersInfoHolder ! PeerEventCmd(PeerDisconnected(peer1.id))

    // PeersInfoRequest should work properly
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))
    peersInfoHolder ! PeerInfoRequestCmd(peer2.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))
    peersInfoHolder ! PeerInfoRequestCmd(peer3.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))

    // GetHandshakedPeers should work properly
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(HandshakedPeers(Map.empty))

  it should "provide handshaked peers only with best block number determined" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    // Freshly handshaked peer without best block determined
    setupNewPeer(freshPeer, freshPeerProbe, freshPeerInfo.copy(maxBlockNumber = 0))

    // All handshaked peers are now returned immediately (peerHasUpdatedBestBlock = always true,
    // Besu-aligned: ETH/68 peers always have maxBlockNumber=0 at handshake; gating deadlocks them)
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(HandshakedPeers(Map(freshPeer -> freshPeerInfo.copy(maxBlockNumber = 0))))

    val newMaxBlock: BigInt = freshPeerInfo.maxBlockNumber + 1
    val firstHeader: BlockHeader = baseBlockHeader.copy(number = BlockNumber(newMaxBlock))

    // Fresh peer received best block
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(BlockHeaders(BigInt(0), Seq(firstHeader)), freshPeer.id))

    // After receiving peer best block number, peer should be provided as handshaked peer
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(
      HandshakedPeers(Map(freshPeer -> freshPeerInfo.withBestBlockData(newMaxBlock, firstHeader.hash.value)))
    )

  "B-436 best-block re-probe" should "ask by number above the known head and advance maxBlockNumber when the peer's head moved without an announcement" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)

    peersInfoHolder ! RefreshPeerBestBlocksTick
    val sent: PeerManagerActor.SendMessageCmd = peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])
    val probe: GetBlockHeaders = sent.message.underlyingMsg.asInstanceOf[GetBlockHeaders]
    probe.block shouldBe Left(peer1Info.maxBlockNumber + 1)
    probe.maxHeaders shouldBe BigInt(NetworkPeerManagerActor.BestBlockProbeHeaders)
    probe.skip shouldBe BigInt(NetworkPeerManagerActor.BestBlockProbeSkip)

    // The peer replies with a header above its handshake-time head, never announced.
    val advanced: BlockHeader = baseBlockHeader.copy(number = BlockNumber(peer1Info.maxBlockNumber + 16))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(BlockHeaders(probe.requestId, Seq(advanced)), peer1.id))
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    val info: PeerInfo = requestSender.expectMsgType[PeerInfoResponse].peerInfo.get
    info.maxBlockNumber shouldBe peer1Info.maxBlockNumber + 16
    info.bestBlockHash shouldBe advanced.hash.value

  it should "leave the peer unchanged on an empty reply" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)
    peersInfoHolder ! RefreshPeerBestBlocksTick
    val probe: MessageSerializable = peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd]).message
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(BlockHeaders(probe.underlyingMsg.asInstanceOf[GetBlockHeaders].requestId, Seq.empty), peer1.id)
    )
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.get shouldBe peer1Info

  it should "never lower maxBlockNumber on a reply with a lower number" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)
    peersInfoHolder ! RefreshPeerBestBlocksTick
    peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])
    val lower: BlockHeader = baseBlockHeader.copy(number = BlockNumber(peer1Info.maxBlockNumber - 5))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(BlockHeaders(BigInt(0), Seq(lower)), peer1.id))
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.get.maxBlockNumber shouldBe peer1Info.maxBlockNumber

  it should "fall back to the hash probe while the peer's block number is unknown" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    NetworkPeerManagerActor
      .bestBlockProbe(BigInt(1), peer1Info.copy(maxBlockNumber = 0))
      .block shouldBe Right(peer1Info.remoteStatus.bestHash)

  it should "provide handshaked peers only with best block number determined even if peers best block is its genesis" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()

    val genesisInfo: PeerInfo = createGenesisPeerInfo()

    // Freshly handshaked peer without best block determined
    setupNewPeer(freshPeer, freshPeerProbe, genesisInfo)

    // if peer best block is its genesis block then it is available right from the start
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(HandshakedPeers(Map(freshPeer -> genesisInfo)))

    // Fresh peer received best block
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(BlockHeaders(BigInt(0), Seq(Fixtures.Blocks.Genesis.header)), freshPeer.id)
    )

    // receiving best block does not change a thing, as peer best block is it genesis
    peersInfoHolder ! GetHandshakedPeersCmd(requestSender.ref)
    requestSender.expectMsg(HandshakedPeers(Map(freshPeer -> genesisInfo)))

  it should "skip GetBlockHeaders request when peer is at genesis to avoid disconnect" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()

    // Create a peer at genesis (bestHash == genesisHash)
    val genesisInfo: PeerInfo = createGenesisPeerInfo()

    // Send handshake successful for peer at genesis
    peersInfoHolder ! PeerEventCmd(PeerHandshakeSuccessful(peer1, genesisInfo))

    // Expect subscriptions as usual
    peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peer1.id))
    peerEventBus.expectMsgType[SubscribeCmd].to shouldBe MessageClassifier(
      Set(
        Codes.BlockHeadersCode,
        Codes.NewBlockCode,
        Codes.NewBlockHashesCode,
        Codes.BlockRangeUpdateCode,
        // SNAP protocol response codes
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.AccountRangeCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.StorageRangesCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.TrieNodesCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.ByteCodesCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.AccessListsCode,
        // SNAP protocol request codes — server-side serving
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccountRangeCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetStorageRangesCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetTrieNodesCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetByteCodesCode,
        com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccessListsCode
      ),
      PeerSelector.WithId(peer1.id)
    )

    // Verify NO GetBlockHeaders request is sent to avoid disconnect with reason 0x10 (Other)
    // Many peers disconnect genesis-only nodes as a peer selection policy
    peer1Probe.expectNoMessage()
    peerManager.expectNoMessage(100.millis)

    // Verify peer is still added to handshaked peers
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(genesisInfo)))

  it should "send a best-block probe (GetBlockHeaders by bestHash) after handshake on ETH/64-/68" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()

    // peer1Info is built with capability = ETH63 above; override to ETH68 (modern peer)
    // and pin maxBlockNumber to 0 so we exercise the not-yet-known-number path.
    val eth68Status: RemoteStatus = peer1Info.remoteStatus.copy(capability = Capability.ETH68)
    val eth68Info: PeerInfo = peer1Info.copy(remoteStatus = eth68Status, maxBlockNumber = 0)

    peersInfoHolder ! PeerEventCmd(PeerHandshakeSuccessful(peer1, eth68Info))

    // Drain the two subscriptions that always follow handshake.
    peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peer1.id))
    peerEventBus.expectMsgType[SubscribeCmd]

    // The probe should land on the peerManager TestProbe as a SendMessage to peer1.
    val sent: PeerManagerActor.SendMessageCmd = peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])
    sent.peerId shouldBe peer1.id
    sent.message.code shouldBe Codes.GetBlockHeadersCode
    // ETH/66+ uses request-id-prefixed envelope.
    sent.message.underlyingMsg shouldBe a[com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders]
    val gbh: GetBlockHeaders =
      sent.message.underlyingMsg.asInstanceOf[com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders]
    gbh.block shouldBe Right(eth68Info.remoteStatus.bestHash)
    gbh.maxHeaders shouldBe BigInt(1)
    gbh.skip shouldBe BigInt(0)
    gbh.reverse shouldBe false

  it should "skip the best-block probe AND send no eager BlockRangeUpdate on ETH/69 (number is already in STATUS)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()

    val eth69Status: RemoteStatus = peer1Info.remoteStatus.copy(capability = Capability.ETH69)
    val eth69Info: PeerInfo = peer1Info.copy(remoteStatus = eth69Status)

    peersInfoHolder ! PeerEventCmd(PeerHandshakeSuccessful(peer1, eth69Info))

    // Drain the two subscriptions.
    peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peer1.id))
    peerEventBus.expectMsgType[SubscribeCmd]
    // ETH/69: no GetBlockHeaders probe (latestBlock is in STATUS), and NO eager BlockRangeUpdate
    // either. Regression pin for the fix that removed the unsolicited post-handshake BRU send:
    // EIP-7642 defines BlockRangeUpdate (0x11) as a change notification, not a handshake greeting,
    // and go-ethereum only emits it from blockRangeLoop on ChainHeadEvent / snap-sync progress
    // (eth/handler.go), broadcast to all connected peers at that moment — never as a one-shot
    // reply to the peer that just handshaked. Sending it eagerly here broke hive's devp2p
    // Transaction/InvalidTxs/LargeTxRequest tests: the harness has no case for eth-relative msg
    // code 17 and panics with "unhandled eth msg code 17". fukuii's own range is already
    // communicated via the 7-field STATUS payload (see EthNodeStatus69ExchangeState), and later
    // range changes go out through BlockBroadcast.broadcastBlock / announceCanonicalHead instead
    // — neither of which fires during plain handshake completion.
    peerManager.expectNoMessage(100.millis)

  it should "discover peer block number from probe response on ETH/64-/68" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()

    // ETH/68 peer with no known block number yet.
    val eth68Status: RemoteStatus = peer1Info.remoteStatus.copy(capability = Capability.ETH68)
    val eth68Info: PeerInfo = peer1Info.copy(remoteStatus = eth68Status, maxBlockNumber = 0)

    setupNewPeer(peer1, peer1Probe, eth68Info)

    // Probe response arrives via the existing BlockHeadersCode subscription. The
    // header carries the bestHash from STATUS and a real block number; updateMaxBlock
    // should pick up the number and write it into PeerInfo.maxBlockNumber.
    val probeReply: BlockHeader = baseBlockHeader.copy(number = BlockNumber(24463116))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(BlockHeaders(BigInt(0), Seq(probeReply)), peer1.id))

    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    val resp: PeerInfoResponse = requestSender.expectMsgType[PeerInfoResponse]
    resp.peerInfo.map(_.maxBlockNumber) shouldBe Some(BigInt(24463116))

  it should "probe only peers advertising a height below a missing CL ancestor, and learn the height from the reply" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    // hive "Invalid Missing Ancestor Syncing ReOrg … CanonicalReOrg=True": the secondary geth handshook at genesis over
    // eth/69 and never re-advertised (go-ethereum sends BlockRangeUpdate every 32 blocks). PeersClient.bestPeer never
    // selects a height-0 peer, so without this probe fukuii sent it nothing for the whole test.
    expectInitialSubscriptions()

    val genesisInfo: PeerInfo = createGenesisPeerInfo()
    val genesisEth69: PeerInfo =
      genesisInfo.copy(remoteStatus = genesisInfo.remoteStatus.copy(capability = Capability.ETH69))
    setupNewPeer(peer1, peer1Probe, genesisEth69)
    // Already advertises exactly the missing height: selectable as it is, so it must not be probed (`<`, not `<=`).
    val atHeightEth69: PeerInfo =
      peer2Info.copy(remoteStatus = peer2Info.remoteStatus.copy(capability = Capability.ETH69), maxBlockNumber = 14)
    setupNewPeer(peer2, peer2Probe, atHeightEth69)

    val missing: BlockHeader = baseBlockHeader.copy(number = BlockNumber(14))
    peersInfoHolder ! ProbeMissingAncestorCmd(missing.hash.value, BigInt(14))

    val sent: PeerManagerActor.SendMessageCmd = peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])
    sent.peerId shouldBe peer1.id
    sent.message.code shouldBe Codes.GetBlockHeadersCode
    val gbh: GetBlockHeaders = sent.message.underlyingMsg.asInstanceOf[GetBlockHeaders]
    gbh.block shouldBe Right(missing.hash.value)
    gbh.maxHeaders shouldBe BigInt(1)
    gbh.skip shouldBe BigInt(0)
    gbh.reverse shouldBe false
    peerManager.expectNoMessage(100.millis)

    // The reply needs no handler of its own: updateMaxBlock lifts the genesis peer's advertised height off 0.
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(BlockHeaders(BigInt(0), Seq(missing)), peer1.id))
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.map(_.maxBlockNumber) shouldBe Some(BigInt(14))

  it should "send nothing for a missing CL ancestor when no peer is behind it" taggedAs (UnitTest, NetworkTest) in
    (new TestSetup:
      expectInitialSubscriptions()
      val aheadEth69: PeerInfo =
        peer2Info.copy(remoteStatus = peer2Info.remoteStatus.copy(capability = Capability.ETH69), maxBlockNumber = 20)
      setupNewPeer(peer2, peer2Probe, aheadEth69)

      peersInfoHolder ! ProbeMissingAncestorCmd(baseBlockHeader.copy(number = BlockNumber(14)).hash.value, BigInt(14))

      peerManager.expectNoMessage(100.millis)
    )

  it should "route SNAP protocol messages to registered SNAPSyncController" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetupWithSnapSync:
    expectInitialSubscriptions()

    // Register SNAP sync controller
    peersInfoHolder ! RegisterSnapSyncControllerCmd(snapSyncController.ref.toTyped[SNAPSyncController.Command])

    // Setup a peer
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // Create SNAP protocol messages
    import com.chipprbots.ethereum.network.p2p.messages.SNAP.*

    val accountRange: AccountRange = AccountRange(
      requestId = BigInt(1),
      accounts = Seq.empty,
      proof = Seq.empty
    )

    val storageRanges: StorageRanges = StorageRanges(
      requestId = BigInt(2),
      slots = Seq.empty,
      proof = Seq.empty
    )

    val trieNodes: TrieNodes = TrieNodes(
      requestId = BigInt(3),
      nodes = Seq.empty
    )

    val byteCodes: ByteCodes = ByteCodes(
      requestId = BigInt(4),
      codes = Seq.empty
    )

    // When SNAP messages are received from peer
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(accountRange, peer1.id))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(storageRanges, peer1.id))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(trieNodes, peer1.id))
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(byteCodes, peer1.id))

    // Then they should be routed to SNAPSyncController wrapped in Command ADT
    snapSyncController.expectMsg(SNAPSyncController.AccountRangeResponse(accountRange))
    snapSyncController.expectMsg(SNAPSyncController.StorageRangesResponse(storageRanges))
    snapSyncController.expectMsg(SNAPSyncController.TrieNodesResponse(trieNodes))
    snapSyncController.expectMsg(SNAPSyncController.ByteCodesResponse(byteCodes))

  it should "report only data-bearing SNAP responses to the peer manager on flush (spec 012)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    setupNewPeer(peer1, peer1Probe, peer1Info)
    import com.chipprbots.ethereum.network.p2p.messages.SNAP.*

    peersInfoHolder ! PeerEventCmd(MessageFromPeer(AccountRange(BigInt(1), Seq.empty, Seq.empty), peer1.id))
    peersInfoHolder ! PeerEventCmd(
      MessageFromPeer(ByteCodes(BigInt(2), Seq(ByteString(1, 2, 3), ByteString(4, 5))), peer1.id)
    )
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(TrieNodes(BigInt(3), Seq(ByteString(9))), peer1.id))
    peersInfoHolder ! FlushSnapServedTick

    peerManager.expectMsg(
      PeerManagerActor.SnapServedReportCmd(Map(peer1.id -> PeerManagerActor.SnapServed(responses = 2, bytes = 6L)))
    )
    // Counters were cleared: a second flush with no new data reports nothing.
    peersInfoHolder ! FlushSnapServedTick
    peerManager.expectNoMessage(200.millis)

  it should "handle SNAP messages gracefully when SNAPSyncController is not registered" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()

    // Setup a peer without registering SNAP sync controller
    setupNewPeer(peer1, peer1Probe, peer1Info)

    // Create a SNAP protocol message
    import com.chipprbots.ethereum.network.p2p.messages.SNAP.*

    val accountRange: AccountRange = AccountRange(
      requestId = BigInt(1),
      accounts = Seq.empty,
      proof = Seq.empty
    )

    // When SNAP message is received without registered controller
    // It should not crash, just ignore the routing
    peersInfoHolder ! PeerEventCmd(MessageFromPeer(accountRange, peer1.id))

    // Peer info should still be updated normally
    peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(Some(peer1Info)))

  // ── B-415: per-peer events are DEBUG; one INFO summary a minute ────────────────────────────────────────────────────

  it should "log a handshaked peer at DEBUG, count it, and sum it into the one-a-minute INFO summary" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    expectInitialSubscriptions()
    val (_, events) =
      LogCapture.captureFrom(LogCapture.callingThreadOr(classicSystem.name), "com.chipprbots.ethereum.network") {
        setupNewPeer(peer1, peer1Probe, peer1Info)
        // Handled in mailbox order, so once this is answered the handshake has been logged.
        peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
        requestSender.expectMsgType[PeerInfoResponse]
      }
    events.exists(e =>
      e.getLevel == ch.qos.logback.classic.Level.DEBUG && e.getFormattedMessage.startsWith("PEER_HANDSHAKE_SUCCESS")
    ) shouldBe true
    LogCapture.atInfoOrAbove(events).filter(_.contains("PEER_")) shouldBe empty
    churnStats.current.connected shouldBe 1

    churnStats.recordClosedByDisconnect(Disconnect.Reasons.TooManyPeers)
    churnStats.recordClosedByDisconnect(Disconnect.Reasons.TooManyPeers)
    churnStats.recordClosed(PeerChurnStats.TcpClosed)
    (1 to 3).foreach(_ => churnStats.recordForkIdRejected())
    churnStats.recordBlacklisted()

    val (_, tickEvents) =
      LogCapture.captureFrom(LogCapture.callingThreadOr(classicSystem.name), "com.chipprbots.ethereum.network") {
        peersInfoHolder ! LogNetworkSummaryTick
        peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
        requestSender.expectMsgType[PeerInfoResponse]
      }
    val summaries: List[ILoggingEvent] = tickEvents.filter(_.getFormattedMessage.startsWith("Network [60s]"))
    summaries should have size 1
    summaries.head.getLevel shouldBe ch.qos.logback.classic.Level.INFO
    summaries.head.getFormattedMessage should include(
      "connected=1 closed=3[too-many-peers=2,tcp-closed=1] forkid-rejected=3 blacklisted=1"
    )
    // Three fork-id rejections are no "every handshake rejected": a peer is connected.
    tickEvents.filter(_.getLevel == ch.qos.logback.classic.Level.WARN) shouldBe empty
    // The window is drained: the next summary starts from zero.
    churnStats.current shouldBe PeerChurnStats.Snapshot(0, Map.empty, 0, 0)

  it should "summarise at most once a minute and warn when no peer connected and every handshake was rejected" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetup:
    NetworkSummaryInterval should be <= 60.seconds
    expectInitialSubscriptions()
    (1 to PeerChurnStats.AllRejectingThreshold).foreach(_ => churnStats.recordForkIdRejected())
    val (_, events) =
      LogCapture.captureFrom(LogCapture.callingThreadOr(classicSystem.name), "com.chipprbots.ethereum.network") {
        peersInfoHolder ! LogNetworkSummaryTick
        peersInfoHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
        requestSender.expectMsgType[PeerInfoResponse]
      }
    events
      .filter(_.getLevel == ch.qos.logback.classic.Level.INFO)
      .count(_.getFormattedMessage.startsWith("Network [60s]")) shouldBe 1
    val warnings: List[String] =
      events.filter(_.getLevel == ch.qos.logback.classic.Level.WARN).map(_.getFormattedMessage)
    warnings should have size 1
    warnings.head should include("every handshake was rejected")

  trait TestSetup extends EphemBlockchainTestSetup:
    // A name of its own per test: a log capture keeps to this system's threads, and an earlier test's system, still
    // running with its own one-a-minute summary timer, must not share it (B-618).
    implicit override lazy val classicSystem: ActorSystem =
      ActorSystem(s"PeersInfoHolderSpec_System_${java.util.UUID.randomUUID().toString.replace("-", "")}")

    blockchainWriter.storeBlockHeader(Fixtures.Blocks.Genesis.header).commit()

    override lazy val blockchainConfig = Config.blockchains.blockchainConfig
    val forkResolver = new ForkResolver.IrregularStateChangeDaoForkResolver(blockchainConfig.daoForkConfig.get)

    val peerStatus: RemoteStatus = RemoteStatus(
      capability = Capability.ETH63,
      networkId = 1,
      chainWeight = ChainWeight.totalDifficultyOnly(10000),
      bestHash = Fixtures.Blocks.Block3125369.header.hash.value,
      genesisHash = Fixtures.Blocks.Genesis.header.hash.value
    )

    val initialPeerInfo: PeerInfo = PeerInfo(
      remoteStatus = peerStatus,
      chainWeight = peerStatus.chainWeight,
      forkAccepted = false,
      maxBlockNumber = Fixtures.Blocks.Block3125369.header.number.value,
      bestBlockHash = peerStatus.bestHash
    )

    // Helper to create a PeerInfo for a peer at genesis
    // Sets both bestHash and genesisHash to ensure isAtGenesis() returns true.
    // In production, genesisHash should already be set correctly from handshake,
    // but we explicitly set both here for test clarity and to avoid test brittleness.
    def createGenesisPeerInfo(basePeerInfo: PeerInfo = initialPeerInfo): PeerInfo =
      val genesisHash = Fixtures.Blocks.Genesis.header.hash.value
      val genesisStatus: RemoteStatus = basePeerInfo.remoteStatus.copy(
        bestHash = genesisHash,
        genesisHash = genesisHash // Explicitly set to match bestHash for isAtGenesis() == true
      )
      basePeerInfo.copy(
        remoteStatus = genesisStatus,
        maxBlockNumber = Fixtures.Blocks.Genesis.header.number.value,
        bestBlockHash = genesisHash
      )

    val fakeNodeId: ByteString = ByteString()

    val peer1Probe: TestProbe = TestProbe()
    val peer1: Peer =
      Peer(PeerId("peer1"), new InetSocketAddress("127.0.0.1", 1), peer1Probe.ref, false, nodeId = Some(fakeNodeId))
    val peer1Info: PeerInfo = initialPeerInfo.withForkAccepted(false)
    val peer2Probe: TestProbe = TestProbe()
    val peer2: Peer =
      Peer(PeerId("peer2"), new InetSocketAddress("127.0.0.1", 2), peer2Probe.ref, false, nodeId = Some(fakeNodeId))
    val peer2Info: PeerInfo = initialPeerInfo.withForkAccepted(false)
    val peer3Probe: TestProbe = TestProbe()
    val peer3: Peer =
      Peer(PeerId("peer3"), new InetSocketAddress("127.0.0.1", 3), peer3Probe.ref, false, nodeId = Some(fakeNodeId))

    val freshPeerProbe: TestProbe = TestProbe()
    val freshPeer: Peer =
      Peer(PeerId(""), new InetSocketAddress("127.0.0.1", 4), freshPeerProbe.ref, false, nodeId = Some(fakeNodeId))
    val freshPeerInfo: PeerInfo = initialPeerInfo.withForkAccepted(false)

    val peerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()

    // Each test's own counters, so a summary asserts exact counts whatever else runs in the JVM.
    val churnStats: PeerChurnStats = new PeerChurnStats

    val peersInfoHolder: ActorRef = classicSystem
      .spawn(
        NetworkPeerManagerActor.behavior(
          peerManager.ref.toTyped[PeerManagerActor.Command],
          peerEventBus.ref.toTyped[PeerEventBusActor.Command],
          storagesInstance.storages.appStateStorage,
          Some(forkResolver),
          isPoWChain = true,
          churnStats = churnStats
        ),
        s"npma-spec-${java.util.UUID.randomUUID()}"
      )
      .toClassic

    val requestSender: TestProbe = TestProbe()

    val baseBlockHeader = Fixtures.Blocks.Block3125369.header
    val baseBlockBody: BlockBody = BlockBody(Nil, Nil)
    val baseBlock: Block = Block(baseBlockHeader, baseBlockBody)

    // NetworkPeerManagerActor subscribes at construction to (1) PeerHandshaked, and
    // (2) a global MessageClassifier for SNAP request codes so that hive test peers
    // — which fire GetAccountRange immediately after Hello, before PeerHandshakeSuccessful
    // — still reach the handler. Tests that expect the initial subscriptions must
    // consume both.
    def expectInitialSubscriptions(): Unit =
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerHandshaked
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe MessageClassifier(
        Set(
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccountRangeCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetStorageRangesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetTrieNodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetByteCodesCode,
          // snap/2 (EIP-8189): GetAccessLists needs the same pre-handshake early subscription as
          // the other SNAP request codes above.
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccessListsCode
        ),
        PeerSelector.AllPeers
      )

    def setupNewPeer(peer: Peer, peerProbe: TestProbe, peerInfo: PeerInfo): Unit =

      peersInfoHolder ! PeerEventCmd(PeerHandshakeSuccessful(peer, peerInfo))

      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peer.id))

      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe MessageClassifier(
        Set(
          Codes.BlockHeadersCode,
          Codes.NewBlockCode,
          Codes.NewBlockHashesCode,
          Codes.BlockRangeUpdateCode,
          // SNAP protocol response codes
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.AccountRangeCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.StorageRangesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.TrieNodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.ByteCodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.AccessListsCode,
          // SNAP protocol request codes — server-side serving
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccountRangeCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetStorageRangesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetTrieNodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetByteCodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccessListsCode
        ),
        PeerSelector.WithId(peer.id)
      )

      // After handshake completes, NetworkPeerManagerActor issues a Besu-style
      // best-block probe (GetBlockHeaders by bestHash, count=1) on ETH/64-/68 so the
      // peer's block number can be discovered — STATUS doesn't carry it on those
      // protocol versions. The probe is routed via `peerManagerActor ! SendMessage`,
      // so it lands on the `peerManager` TestProbe, never on the per-peer `peerProbe`.
      // Genesis peers and ETH/69 peers are skipped (see dedicated tests below).
      peerProbe.expectNoMessage(100.millis)
      val nonGenesis = peerInfo.remoteStatus.bestHash != peerInfo.remoteStatus.genesisHash
      val notEth69 = !Capability.isEth69Plus(peerInfo.remoteStatus.capability)
      if nonGenesis && notEth69 then
        val probe = peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])
        probe.peerId shouldBe peer.id
        probe.message.code shouldBe Codes.GetBlockHeadersCode

  // ── Genesis-head crawler eviction (spec 011) ───────────────────────────────

  trait GenesisHeadSetup extends TestSetupWithReader:
    // grace = 0 disables the periodic timer; the tick is driven by hand so the test is deterministic.
    def newGenesisHeadHolder(grace: FiniteDuration): org.apache.pekko.actor.ActorRef = classicSystem
      .spawn(
        NetworkPeerManagerActor.behavior(
          peerManager.ref.toTyped[PeerManagerActor.Command],
          peerEventBus.ref.toTyped[PeerEventBusActor.Command],
          storagesInstance.storages.appStateStorage,
          Some(forkResolver),
          blockchainReader = Some(blockchainReader),
          isPoWChain = true,
          genesisHeadEvictionGrace = grace
        ),
        s"npma-genesis-head-${java.util.UUID.randomUUID()}"
      )
      .toClassic

    val crawlerInfo: PeerInfo =
      val g = createGenesisPeerInfo()
      g.copy(remoteStatus = g.remoteStatus.copy(capability = Capability.ETH69, remoteClientId = "enrscout"))

  it should "ask the peer manager to evict a genesis-head peer once past the grace, when our chain is past genesis" taggedAs (
    UnitTest,
    NetworkTest
  ) in new GenesisHeadSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newGenesisHeadHolder(0.millis)
    expectInitialSubscriptions()
    storagesInstance.storages.appStateStorage.putBestBlockNumber(100).commit()
    setupPeerOnHolder(holder, peer1, peer1Probe, crawlerInfo)

    holder ! CheckGenesisHeadPeersTick
    peerManager.expectMsg(PeerManagerActor.EvictGenesisHeadPeerCmd(peer1.id, "enrscout"))

  it should "not evict a genesis-head peer before the grace period elapses" taggedAs (
    UnitTest,
    NetworkTest
  ) in new GenesisHeadSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newGenesisHeadHolder(1.hour)
    expectInitialSubscriptions()
    storagesInstance.storages.appStateStorage.putBestBlockNumber(100).commit()
    setupPeerOnHolder(holder, peer1, peer1Probe, crawlerInfo)

    holder ! CheckGenesisHeadPeersTick
    peerManager.expectNoMessage(300.millis)

  it should "not evict genesis-head peers on a chain where we are at genesis too" taggedAs (
    UnitTest,
    NetworkTest
  ) in new GenesisHeadSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newGenesisHeadHolder(0.millis)
    expectInitialSubscriptions()
    setupPeerOnHolder(holder, peer1, peer1Probe, crawlerInfo)

    holder ! CheckGenesisHeadPeersTick
    peerManager.expectNoMessage(300.millis)

  it should "not evict a peer whose head is past genesis" taggedAs (UnitTest, NetworkTest) in new GenesisHeadSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newGenesisHeadHolder(0.millis)
    expectInitialSubscriptions()
    storagesInstance.storages.appStateStorage.putBestBlockNumber(100).commit()
    setupPeerOnHolder(holder, peer1, peer1Probe, eth69PeerInfo)

    holder ! CheckGenesisHeadPeersTick
    peerManager.expectNoMessage(300.millis)

  // Sepolia v0.9.6: PeerDisconnected for an enrscout crawler was published before this actor's per-peer subscription
  // reached the event bus, so its entry was never removed and the crawler was "evicted" every ~70 s for good.
  it should "drop a peer whose actor terminated even when PeerDisconnected never arrives" taggedAs (
    UnitTest,
    NetworkTest
  ) in new GenesisHeadSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newGenesisHeadHolder(0.millis)
    expectInitialSubscriptions()
    storagesInstance.storages.appStateStorage.putBestBlockNumber(100).commit()
    setupPeerOnHolder(holder, peer1, peer1Probe, crawlerInfo)

    // The PeerActor dies; no PeerDisconnected is delivered.
    peer1Probe.ref ! org.apache.pekko.actor.PoisonPill
    peerEventBus.fishForMessage(3.seconds, "waiting for the per-peer unsubscribe") {
      case UnsubscribeCmd(PeerDisconnectedClassifier(PeerSelector.WithId(id)), _) => id == peer1.id
      case _                                                                      => false
    }

    holder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsg(PeerInfoResponse(None))
    holder ! CheckGenesisHeadPeersTick
    peerManager.expectNoMessage(300.millis)

  // ── #1367 TD-PROXY-GAP pin (spec 016 S0a) ──────────────────────────────────

  /** Drives the handshake-time TD-ratio check in NetworkPeerManagerActor against a real BlockchainReader. Our chain
    * weight is 1 and the peer advertises 20,000, so the ratio is 20,000x (> the 10,000 threshold) in every case; only
    * our best block number varies.
    */
  trait TdProxyGapSetup extends TestSetupWithReader:
    val ourWeight: BigInt = BigInt(1)
    val peerTD: BigInt = BigInt(20000)
    val highTdPeerInfo: PeerInfo = initialPeerInfo.copy(
      remoteStatus = peerStatus.copy(chainWeight = ChainWeight.totalDifficultyOnly(peerTD)),
      chainWeight = ChainWeight.totalDifficultyOnly(peerTD)
    )

    /** Make `block` our best block (header + body + stored weight + best-block info). */
    def setBestBlock(block: Block): Unit =
      blockchainWriter.storeBlock(block).commit()
      blockchainWriter.storeChainWeight(block.header.hash, ChainWeight.totalDifficultyOnly(ourWeight)).commit()
      storagesInstance.storages.appStateStorage
        .putBestBlockInfo(
          com.chipprbots.ethereum.domain.appstate.BlockInfo(block.header.hash.value, block.header.number.value)
        )
        .commit()

    /** Handshake the peer and drain the two per-peer subscriptions plus the best-block probe (ETH63, non-genesis). The
      * TD check runs synchronously inside the handshake handler, so any DisconnectPeer is already in the peer probe by
      * the time the probe on `peerManager` is observed.
      */
    def handshakeHighTdPeer(holder: org.apache.pekko.actor.ActorRef, info: PeerInfo = highTdPeerInfo): Unit =
      holder ! PeerEventCmd(PeerHandshakeSuccessful(peer1, info))
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peer1.id))
      peerEventBus.expectMsgType[SubscribeCmd]
      peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd]).peerId shouldBe peer1.id

  it should "#1367 TD-PROXY-GAP: no disconnect while our best block is 0" taggedAs (UnitTest, NetworkTest) in
    (new TdProxyGapSetup:
      expectInitialSubscriptions()
      val holder: ActorRef = newReaderHolder()
      expectInitialSubscriptions()
      setBestBlock(Block(Genesis.header, BlockBody(Nil, Nil)))
      blockchainReader.getBestBlock.map(_.header.number.value) shouldBe Some(BigInt(0))

      handshakeHighTdPeer(holder)

      peer1Probe.expectNoMessage(200.millis)
    )

  it should "#1367 TD-PROXY-GAP: disconnect a peer with TD ratio above 10,000 once our best block is past genesis" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TdProxyGapSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newReaderHolder()
    expectInitialSubscriptions()
    setBestBlock(baseBlock)
    blockchainReader.getBestBlock.map(_.header.number.value).exists(_ > 0) shouldBe true

    handshakeHighTdPeer(holder)

    peer1Probe.expectMsg(DisconnectPeer(Disconnect.Reasons.UselessPeer))

  it should "#1654 TD-PROXY-GAP: neither recalibrate nor disconnect when our head weight is exact" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TdProxyGapSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newReaderHolder()
    expectInitialSubscriptions()
    val calibrationTarget: TestProbe = TestProbe()
    holder ! RegisterChainWeightCalibrationTargetCmd(
      calibrationTarget.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncProtocol.CalibrateChainWeightFromPeer]
    )
    // Our head's stored weight is its parent's plus its difficulty, and the parent's clears the floor, so the
    // calibration would leave it as it is. The peer still claims more than 10,000x our weight.
    val parentTD: BigInt = BigInt("1000000000000000")
    val exactTD: BigInt = parentTD + baseBlockHeader.difficulty.value
    blockchainWriter.storeChainWeight(baseBlockHeader.parentHash, ChainWeight.totalDifficultyOnly(parentTD)).commit()
    setBestBlock(baseBlock)
    blockchainWriter.storeChainWeight(baseBlockHeader.hash, ChainWeight.totalDifficultyOnly(exactTD)).commit()
    val heavierTD: BigInt = exactTD * 20000
    val heavierPeerInfo: PeerInfo = initialPeerInfo.copy(
      remoteStatus = peerStatus.copy(chainWeight = ChainWeight.totalDifficultyOnly(heavierTD)),
      chainWeight = ChainWeight.totalDifficultyOnly(heavierTD)
    )

    handshakeHighTdPeer(holder, heavierPeerInfo)

    peer1Probe.expectNoMessage(200.millis)
    calibrationTarget.expectNoMessage(100.millis)

  it should "#1654 TD-PROXY-GAP: neither recalibrate nor disconnect while the chain-weight marker stands" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TdProxyGapSetup:
    expectInitialSubscriptions()
    val holder: ActorRef = newReaderHolder()
    expectInitialSubscriptions()
    val calibrationTarget: TestProbe = TestProbe()
    holder ! RegisterChainWeightCalibrationTargetCmd(
      calibrationTarget.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncProtocol.CalibrateChainWeightFromPeer]
    )
    // A chain PoS from genesis: our head's weight (1) is under the plausibility floor at every height, so `classify`
    // never calls it exact. The marker says every stored canonical weight is exact from genesis.
    setBestBlock(baseBlock)
    storagesInstance.storages.appStateStorage.markChainWeightInvariant().commit()

    handshakeHighTdPeer(holder)

    peer1Probe.expectNoMessage(200.millis)
    calibrationTarget.expectNoMessage(100.millis)

  it should "#1654 TD-PROXY-GAP: survive our weight of 0 (a chain PoS from genesis with terminal TD 0)" taggedAs (
    UnitTest,
    NetworkTest
  ) in (new TdProxyGapSetup:
    override val ourWeight: BigInt = BigInt(0)
    expectInitialSubscriptions()
    val holder: ActorRef = newReaderHolder()
    expectInitialSubscriptions()
    setBestBlock(baseBlock)

    handshakeHighTdPeer(holder)

    // The ratio used to divide by our weight: the actor threw and, unsupervised, stopped. It answers after the handshake.
    holder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo shouldBe defined
  )

  trait TestSetupWithSnapSync extends TestSetup:
    val snapSyncController: TestProbe = TestProbe()

  // Data helpers for archive-node detection tests.
  // Does NOT override peersInfoHolder — call newReaderHolder() in each test after
  // consuming the main actor's initial subscriptions to avoid double-actor confusion.
  trait TestSetupWithReader extends TestSetup:
    // A block header with a distinct hash (modified extraData) at the same block number.
    // Its hash → actualTD is stored in the test DB so DB_LOOKUP returns a low TD.
    val archiveProbeBlock: BlockHeader = baseBlockHeader.copy(
      extraData = org.apache.pekko.util.ByteString(0xde.toByte)
    )
    val actualTD: BigInt = BigInt(500)
    val inflatedTD: BigInt = BigInt(9999)
    val eth69Status: RemoteStatus = peerStatus.copy(capability = Capability.ETH69)
    val eth69PeerInfo: PeerInfo = initialPeerInfo.copy(
      remoteStatus = eth69Status,
      chainWeight = ChainWeight.totalDifficultyOnly(inflatedTD)
    )

    // Store the low TD for archiveProbeBlock.hash in the test DB.
    def storeArchiveWeight(): Unit =
      blockchainWriter
        .storeChainWeight(archiveProbeBlock.hash, ChainWeight.totalDifficultyOnly(actualTD))
        .commit()

    // Create a fresh actor wired with the real BlockchainReader.
    // Call this AFTER expectInitialSubscriptions() to avoid interleaving subscriptions.
    def newReaderHolder(): org.apache.pekko.actor.ActorRef = classicSystem
      .spawn(
        NetworkPeerManagerActor.behavior(
          peerManager.ref.toTyped[PeerManagerActor.Command],
          peerEventBus.ref.toTyped[PeerEventBusActor.Command],
          storagesInstance.storages.appStateStorage,
          Some(forkResolver),
          blockchainReader = Some(blockchainReader),
          isPoWChain = true
        ),
        s"npma-reader-${java.util.UUID.randomUUID()}"
      )
      .toClassic

    // Handshake a peer onto a specific holder actor, consuming the expected subscribe
    // messages and any post-handshake SendMessageCmd from peerManager.
    def setupPeerOnHolder(
        holder: org.apache.pekko.actor.ActorRef,
        peer: Peer,
        peerProbe: TestProbe,
        peerInfo: PeerInfo
    ): Unit =
      holder ! PeerEventCmd(PeerHandshakeSuccessful(peer, peerInfo))
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe PeerDisconnectedClassifier(
        PeerSelector.WithId(peer.id)
      )
      peerEventBus.expectMsgType[SubscribeCmd].to shouldBe MessageClassifier(
        Set(
          Codes.BlockHeadersCode,
          Codes.NewBlockCode,
          Codes.NewBlockHashesCode,
          Codes.BlockRangeUpdateCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.AccountRangeCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.StorageRangesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.TrieNodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.ByteCodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.AccessListsCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccountRangeCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetStorageRangesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetTrieNodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetByteCodesCode,
          com.chipprbots.ethereum.network.p2p.messages.SNAP.Codes.GetAccessListsCode
        ),
        PeerSelector.WithId(peer.id)
      )
      peerProbe.expectNoMessage(100.millis)
      // ETH/69 peers get no post-handshake message at all: no GetBlockHeaders probe (number is
      // already in STATUS) and no eager BlockRangeUpdate (BRU is a change notification — see
      // BlockBroadcast.broadcastBlock / announceCanonicalHead — not a handshake greeting).
      // Nothing to drain here; callers proceed straight to their own peerManager expectations
      // (e.g. RefreshPeerBestBlocksTick probes).

  it should "ETH69 archive peer: correct inflated Tier3 chainWeight after 3 consecutive unchanged probes" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetupWithReader:
    // Drain peersInfoHolder (no blockchainReader) initial subscriptions.
    expectInitialSubscriptions()
    // Create the actor WITH blockchainReader and drain its initial subscriptions.
    val readerHolder: ActorRef = newReaderHolder()
    expectInitialSubscriptions()

    // Seed the DB with the low actualTD before any tick so DB_LOOKUP can resolve it.
    storeArchiveWeight()

    // Handshake an ETH69 peer with inflated Tier3 estimate onto the reader-backed actor.
    setupPeerOnHolder(readerHolder, peer1, peer1Probe, eth69PeerInfo)

    // No BlockHeaders response is sent during accumulation: sending a response would set
    // lastBlockSignalMs = now, causing the immediately-following tick to see recentlySignaled
    // = true and skip counter tracking (BlockSignalStaleAfter = 150s production value).
    // Consuming the probe from peerManager is sufficient — the counter is tracked at TICK time,
    // not at response time.
    def tick(): Unit =
      readerHolder ! RefreshPeerBestBlocksTick
      peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])

    // Tick 1: seeds lastProbeMaxBlock; counter stays 0 (first tick → case None → no increment).
    tick()
    // Tick 2: counter = 1.
    tick()
    // Tick 3: counter = 2.
    tick()
    // Tick 4: counter = 3 = StaticPeerProbeThreshold → isPeerStatic = true on next response.
    tick()

    // No response received yet — correction has not fired; chainWeight is still inflated.
    readerHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.get.chainWeight.totalDifficulty.value shouldBe inflatedTD

    // Trigger correction: send probe response. isPeerStatic = true → DB_LOOKUP → actualTD.
    val probeResponse: BlockHeaders = BlockHeaders(BigInt(0), Seq(archiveProbeBlock))
    readerHolder ! PeerEventCmd(MessageFromPeer(probeResponse, peer1.id))

    readerHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.get.chainWeight.totalDifficulty.value shouldBe actualTD

  it should "ETH69 mining peer: active block signal suppresses tick probes — monotonic guard stays active" taggedAs (
    UnitTest,
    NetworkTest
  ) in new TestSetupWithReader:
    // Drain peersInfoHolder initial subscriptions, then create and drain the reader actor.
    expectInitialSubscriptions()
    val readerHolder: ActorRef = newReaderHolder()
    expectInitialSubscriptions()

    storeArchiveWeight()
    setupPeerOnHolder(readerHolder, peer1, peer1Probe, eth69PeerInfo)

    // Tick 1: no recent signal → probe fires; seeds lastProbeMaxBlock, counter = 0 (case None).
    readerHolder ! RefreshPeerBestBlocksTick
    peerManager.expectMsgClass(classOf[PeerManagerActor.SendMessageCmd])

    // Mining peer sends a live block signal via BlockRangeUpdate — refreshes lastBlockSignalMs.
    // This simulates an active mining node that keeps its signal fresh across tick intervals.
    // The advancing block number is not in the DB so resolveETH69ChainWeight returns COLD_START
    // (shouldUpdate = false), leaving chainWeight at inflatedTD.
    val advancingBlock: BlockHeader = archiveProbeBlock.copy(number = archiveProbeBlock.number + 1)
    readerHolder ! PeerEventCmd(
      MessageFromPeer(
        BlockRangeUpdate(
          earliestBlock = BigInt(0),
          latestBlock = advancingBlock.number.value,
          latestBlockHash = advancingBlock.hash.value
        ),
        peer1.id
      )
    )

    // Ticks 2 and 3: recentlySignaled = true (BlockRangeUpdate set lastBlockSignalMs < 150s ago)
    // → probes are suppressed → counter is never incremented past 0.
    readerHolder ! RefreshPeerBestBlocksTick
    peerManager.expectNoMessage(100.millis)
    readerHolder ! RefreshPeerBestBlocksTick
    peerManager.expectNoMessage(100.millis)

    // counter = 0 < StaticPeerProbeThreshold (3); monotonic guard remains active — no correction.
    readerHolder ! PeerInfoRequestCmd(peer1.id, requestSender.ref)
    requestSender.expectMsgType[PeerInfoResponse].peerInfo.get.chainWeight.totalDifficulty.value shouldBe inflatedTD
