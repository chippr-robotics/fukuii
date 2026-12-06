package com.chipprbots.ethereum.network.handshaker

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.network.ForkResolver
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.handshaker.Handshaker.HandshakeComplete.HandshakeFailure
import com.chipprbots.ethereum.network.handshaker.Handshaker.HandshakeComplete.HandshakeSuccess
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETH69
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.Status68.Status68
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Hello
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Hello.HelloEnc
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.*
import com.chipprbots.ethereum.utils.ByteStringUtils.*

class IrregularStateChangeDaoForkHandshakerSpec extends AnyFlatSpec with Matchers:

  it should "correctly connect during an ETH68 handshake if no fork resolver is used" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH63Setup with RemotePeerETH63Setup:

    initHandshakerWithoutResolver.nextMessage.map(_.messageToSend) shouldBe Right(localHello: HelloEnc)
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)
    handshakerAfterHelloOpt.get.nextMessage.map(_.messageToSend.underlyingMsg) shouldBe Right(localStatusMsg)
    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    handshakerAfterStatusOpt.get.nextMessage match
      case Left(
            HandshakeSuccess(
              PeerInfo(
                initialStatus,
                chainWeight,
                forkAccepted,
                currentMaxBlockNumber,
                bestBlockHash
              )
            )
          ) =>
        initialStatus shouldBe remoteStatus
        chainWeight shouldBe remoteStatus.chainWeight
        bestBlockHash shouldBe remoteStatus.bestHash
        currentMaxBlockNumber shouldBe 0
        forkAccepted shouldBe true
      case _ => fail()

  it should "send ETH68 status with updated total difficulty on block advance" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH63Setup with RemotePeerETH63Setup:

    val newChainWeight: ChainWeight = ChainWeight.zero.increase(genesisBlock.header).increase(firstBlock.header)

    blockchainWriter.save(firstBlock, Nil, newChainWeight, saveAsBestBlock = true)

    val newLocalStatusMsg: Status68 =
      localStatusMsg.copy(
        totalDifficulty = newChainWeight.totalDifficulty.value,
        bestHash = firstBlock.header.hash.value
      )

    initHandshakerWithoutResolver.nextMessage.map(_.messageToSend) shouldBe Right(localHello: HelloEnc)
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)
    handshakerAfterHelloOpt.get.nextMessage.map(_.messageToSend.underlyingMsg) shouldBe Right(newLocalStatusMsg)

    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)
    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeSuccess(peerInfo)) =>
        peerInfo.remoteStatus.capability shouldBe localStatus.capability

      case other =>
        fail(s"Invalid handshaker state: $other")

  it should "connect correctly after validating fork id when peer supports ETH68" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH64Setup with RemotePeerETH64Setup:

    val newChainWeight: ChainWeight = ChainWeight.zero.increase(genesisBlock.header).increase(firstBlock.header)

    blockchainWriter.save(firstBlock, Nil, newChainWeight, saveAsBestBlock = true)

    val newLocalStatusMsg: Status68 =
      localStatusMsg
        .copy(
          bestHash = firstBlock.header.hash.value,
          totalDifficulty = newChainWeight.totalDifficulty.value,
          forkId = ForkId(0xfc64ec04L, Some(1150000))
        )

    initHandshakerWithoutResolver.nextMessage.map(_.messageToSend) shouldBe Right(localHello: HelloEnc)

    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)

    handshakerAfterHelloOpt.get.nextMessage.map(_.messageToSend.underlyingMsg) shouldBe Right(newLocalStatusMsg)

    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeSuccess(peerInfo)) =>
        peerInfo.remoteStatus.capability shouldBe localStatus.capability

      case other =>
        fail(s"Invalid handshaker state: $other")

  it should "disconnect from a useless peer after validating fork id when peer supports ETH68" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH64Setup with RemotePeerETH64Setup:

    val newChainWeight: ChainWeight = ChainWeight.zero.increase(genesisBlock.header).increase(firstBlock.header)

    blockchainWriter.save(firstBlock, Nil, newChainWeight, saveAsBestBlock = true)

    val newLocalStatusMsg: Status68 =
      localStatusMsg
        .copy(
          bestHash = firstBlock.header.hash.value,
          totalDifficulty = newChainWeight.totalDifficulty.value,
          forkId = ForkId(0xfc64ec04L, Some(1150000))
        )

    initHandshakerWithoutResolver.nextMessage.map(_.messageToSend) shouldBe Right(localHello: HelloEnc)

    val newRemoteStatusMsg: Status68 =
      remoteStatusMsg
        .copy(
          forkId = ForkId(1, None) // ForkId that is incompatible with our chain
        )

    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)

    handshakerAfterHelloOpt.get.nextMessage.map(_.messageToSend.underlyingMsg) shouldBe Right(newLocalStatusMsg)

    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(newRemoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    // A ForkId rejection is not a wrong-network failure (#88): it keeps the ordinary blacklist handling. On ETC this is
    // how ETH-mainnet peers (same networkId 1, same genesis) are told apart.
    handshakerAfterStatusOpt.get.failedOnWrongNetwork shouldBe false
    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeFailure(Disconnect.Reasons.UselessPeer)) => succeed
      case other =>
        fail(s"Invalid handshaker state: $other")

  it should "skip fork block exchange for ETH64+ when ForkId validation passes (EIP-2124 compliance)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH64Setup with RemotePeerETH64Setup:
    // This test verifies the EIP-2124 fix: for ETH64+ protocols with ForkId in status,
    // we should skip the fork block exchange and go directly to connected state
    // even if a fork resolver is configured.
    // Previously, we would incorrectly send a GetBlockHeaders request after status exchange.

    val newChainWeight: ChainWeight = ChainWeight.zero.increase(genesisBlock.header).increase(firstBlock.header)
    blockchainWriter.save(firstBlock, Nil, newChainWeight, saveAsBestBlock = true)

    // Use a handshaker WITH fork resolver configured
    val eth64HandshakerWithResolver: NetworkHandshaker = NetworkHandshaker(networkHandshakerConfigurationWithResolver)

    // Complete Hello exchange
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = eth64HandshakerWithResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)

    // Complete Status exchange
    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    // Verify we go directly to HandshakeSuccess without fork block exchange
    // Per EIP-2124, ForkId validation in ETH64+ replaces the fork block exchange
    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeSuccess(peerInfo)) =>
        peerInfo.remoteStatus.capability shouldBe localStatus.capability
        peerInfo.forkAccepted shouldBe true

      case Left(HandshakeFailure(reason)) =>
        fail(s"Expected HandshakeSuccess but got HandshakeFailure($reason)")

      case Right(nextMsg) =>
        // This would fail before the fix - we would incorrectly transition to
        // EtcForkBlockExchangeState and send GetBlockHeaders
        fail(s"Expected direct HandshakeSuccess but got NextMessage(${nextMsg.messageToSend})")

  it should "set supportsSnap=false for ETH69 peers when snap/1 is absent from Hello" taggedAs (
    UnitTest,
    NetworkTest
  ) in new RemotePeerETH69Setup:
    // ETH/69 and SNAP/1 are independent protocols. A peer can negotiate ETH/69
    // without advertising snap/1 in Hello. supportsSnap must reflect actual capabilities.
    // remoteHello has only Capability.ETH69, no SNAP1
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] =
      initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)

    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeSuccess(peerInfo)) =>
        peerInfo.remoteStatus.supportsSnap shouldBe false
        peerInfo.remoteStatus.capability shouldBe Capability.ETH69
        peerInfo.forkAccepted shouldBe true
      case Left(HandshakeFailure(reason)) =>
        fail(s"Expected HandshakeSuccess but got HandshakeFailure($reason)")
      case Right(nextMsg) =>
        fail(s"Expected HandshakeSuccess but got next message: ${nextMsg.messageToSend}")

  it should "set supportsSnap=true for ETH69 peers when snap/1 is present in Hello" taggedAs (
    UnitTest,
    NetworkTest
  ) in new RemotePeerETH69Setup:
    val helloWithSnap: Hello = remoteHello.copy(capabilities = Seq(Capability.ETH69, Capability.SNAP1))
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] =
      initHandshakerWithoutResolver.applyMessage(helloWithSnap)
    assert(handshakerAfterHelloOpt.isDefined)

    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeSuccess(peerInfo)) =>
        peerInfo.remoteStatus.supportsSnap shouldBe true
        peerInfo.remoteStatus.capability shouldBe Capability.ETH69
        peerInfo.forkAccepted shouldBe true
      case Left(HandshakeFailure(reason)) =>
        fail(s"Expected HandshakeSuccess but got HandshakeFailure($reason)")
      case Right(nextMsg) =>
        fail(s"Expected HandshakeSuccess but got next message: ${nextMsg.messageToSend}")

  it should "fail if a timeout happened during hello exchange" taggedAs (UnitTest, NetworkTest) in new TestSetup:
    val handshakerAfterTimeout = initHandshakerWithoutResolver.processTimeout
    handshakerAfterTimeout.nextMessage.map(_.messageToSend) shouldBe Left(
      HandshakeFailure(Disconnect.Reasons.TimeoutOnReceivingAMessage)
    )

  it should "fail if a timeout happened during status exchange" taggedAs (
    UnitTest,
    NetworkTest
  ) in new RemotePeerETH63Setup:
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithResolver.applyMessage(remoteHello)
    val handshakerAfterTimeout = handshakerAfterHelloOpt.get.processTimeout
    handshakerAfterTimeout.nextMessage.map(_.messageToSend) shouldBe Left(
      HandshakeFailure(Disconnect.Reasons.TimeoutOnReceivingAMessage)
    )

  it should "fail if a status msg is received with invalid network id" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH63Setup with RemotePeerETH63Setup:
    val wrongNetworkId: Long = localStatus.networkId + 1

    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithResolver.applyMessage(remoteHello)
    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg.copy(networkId = wrongNetworkId))
    handshakerAfterStatusOpt.get.nextMessage.map(_.messageToSend) shouldBe Left(
      HandshakeFailure(Disconnect.Reasons.UselessPeer)
    )
    // Wrong network/genesis: flagged so PeerManagerActor stops re-dialling the node ID (#88).
    handshakerAfterStatusOpt.get.failedOnWrongNetwork shouldBe true

  it should "fail if a status msg is received with invalid genesisHash" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH63Setup with RemotePeerETH63Setup:
    val wrongGenesisHash: ByteString =
      concatByteStrings((localStatus.genesisHash.head + 1).toByte, localStatus.genesisHash.tail)

    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithResolver.applyMessage(remoteHello)
    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg.copy(genesisHash = wrongGenesisHash))
    handshakerAfterStatusOpt.get.nextMessage.map(_.messageToSend) shouldBe Left(
      HandshakeFailure(Disconnect.Reasons.UselessPeer)
    )
    // Wrong network/genesis: flagged so PeerManagerActor stops re-dialling the node ID (#88).
    handshakerAfterStatusOpt.get.failedOnWrongNetwork shouldBe true

  it should "fail if the remote peer doesn't support ETH68+" taggedAs (
    UnitTest,
    NetworkTest
  ) in new RemotePeerETH63Setup:
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] =
      initHandshakerWithResolver.applyMessage(remoteHello.copy(capabilities = Nil))
    assert(handshakerAfterHelloOpt.isDefined)
    handshakerAfterHelloOpt.get.nextMessage.leftSide shouldBe Left(
      HandshakeFailure(Disconnect.Reasons.IncompatibleP2pProtocolVersion)
    )

  it should "use actual block number for ETH68 ForkId (core-geth alignment)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH64Setup with RemotePeerETH64Setup:
    // ALIGNMENT WITH CORE-GETH: ForkId should always use the actual current block number
    // Core-geth implementation (eth/handler.go):
    //   head = h.chain.CurrentHeader()
    //   number = head.Number.Uint64()
    //   forkID := forkid.NewID(h.chain.Config(), genesis, number, head.Time)
    //
    // Core-geth does NOT use checkpoints or pivot blocks for ForkId calculation.
    // It always uses the actual current block for both bestHash and ForkId calculation.
    //
    // This test verifies our implementation matches core-geth behavior.

    // Advance blockchain to a low block number
    val lowBlockNumber: BigInt = BigInt(1000)
    val lowBlock: Block = firstBlock.copy(header = firstBlock.header.copy(number = BlockNumber(lowBlockNumber)))
    val lowBlockWeight: ChainWeight = genesisWeight.increase(lowBlock.header)
    blockchainWriter.save(lowBlock, Nil, lowBlockWeight, saveAsBestBlock = true)

    // Perform handshake
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)

    // The status message should use the actual block number for ForkId calculation
    // This matches core-geth behavior where ForkId and bestHash use the same block
    handshakerAfterHelloOpt.get.nextMessage match
      case Right(nextMsg) =>
        nextMsg.messageToSend match
          case statusEnc: ETHPackets.Status68.Status68.Status68Enc =>
            val statusMsg = statusEnc.underlyingMsg
            // Best block should be the low block
            statusMsg.bestHash shouldBe lowBlock.header.hash.value
            // ForkId should be calculated using actual block number (1000), matching core-geth
            val expectedForkId =
              ForkId.create(genesisBlock.header.hash.value, genesisBlock.header.unixTimestamp.toLong, blockchainConfig)(
                lowBlockNumber,
                lowBlock.header.unixTimestamp.toLong
              )
            statusMsg.forkId shouldBe expectedForkId
          case other =>
            fail(s"Expected ETHPackets.Status68.Status68Enc message but got: $other")
      case other =>
        fail(s"Expected status message but got: $other")

    val handshakerAfterStatusOpt: Option[Handshaker[PeerInfo]] =
      handshakerAfterHelloOpt.get.applyMessage(remoteStatusMsg)
    assert(handshakerAfterStatusOpt.isDefined)

    // Should successfully connect
    handshakerAfterStatusOpt.get.nextMessage match
      case Left(HandshakeSuccess(peerInfo)) =>
        peerInfo.remoteStatus.capability shouldBe localStatus.capability
      case other =>
        fail(s"Expected successful handshake but got: $other")

  it should "use actual block number for ForkId at high block numbers (core-geth alignment)" taggedAs (
    UnitTest,
    NetworkTest
  ) in new LocalPeerETH64Setup with RemotePeerETH64Setup:
    // ALIGNMENT WITH CORE-GETH: ForkId should always use the actual current block number
    // This test verifies the behavior at high block numbers matches core-geth.

    // Advance blockchain to a high block number
    val highBlockNumber: BigInt = BigInt(19200000)
    val highBlock: Block = firstBlock.copy(header = firstBlock.header.copy(number = BlockNumber(highBlockNumber)))
    val highBlockWeight: ChainWeight = genesisWeight.increase(highBlock.header)
    blockchainWriter.save(highBlock, Nil, highBlockWeight, saveAsBestBlock = true)

    // Perform handshake
    val handshakerAfterHelloOpt: Option[Handshaker[PeerInfo]] = initHandshakerWithoutResolver.applyMessage(remoteHello)
    assert(handshakerAfterHelloOpt.isDefined)

    // The status message should use the actual block number for ForkId
    // This matches core-geth behavior where ForkId and bestHash use the same block
    handshakerAfterHelloOpt.get.nextMessage match
      case Right(nextMsg) =>
        nextMsg.messageToSend match
          case statusEnc: ETHPackets.Status68.Status68.Status68Enc =>
            val statusMsg = statusEnc.underlyingMsg
            statusMsg.bestHash shouldBe highBlock.header.hash.value
            // ForkId should be calculated using actual block number (19,200,000), matching core-geth
            val expectedForkId =
              ForkId.create(genesisBlock.header.hash.value, genesisBlock.header.unixTimestamp.toLong, blockchainConfig)(
                highBlockNumber,
                highBlock.header.unixTimestamp.toLong
              )
            statusMsg.forkId shouldBe expectedForkId
          case other =>
            fail(s"Expected ETHPackets.Status68.Status68Enc message but got: $other")
      case other =>
        fail(s"Expected status message but got: $other")

  trait TestSetup extends SecureRandomBuilder with EphemBlockchainTestSetup:

    val genesisBlock: Block = Block(
      Fixtures.Blocks.Genesis.header,
      Fixtures.Blocks.Genesis.body
    )

    val genesisWeight: ChainWeight = ChainWeight.zero.increase(genesisBlock.header)

    val forkBlockHeader = Fixtures.Blocks.DaoForkBlock.header

    blockchainWriter.save(genesisBlock, Nil, genesisWeight, saveAsBestBlock = true)

    val nodeStatus: NodeStatus = NodeStatus(
      key = generateKeyPair(secureRandom),
      serverStatus = ServerStatus.NotListening,
      discoveryStatus = ServerStatus.NotListening
    )
    lazy val nodeStatusHolder = new AtomicReference(nodeStatus)

    class MockNetworkHandshakerConfiguration(
        @scala.annotation.unused pv: List[Capability] = Config.supportedCapabilities
    ) extends NetworkHandshakerConfiguration:
      override val forkResolverOpt: Option[ForkResolver] = None
      override val nodeStatusHolder: AtomicReference[NodeStatus] = TestSetup.this.nodeStatusHolder
      override val peerConfiguration: PeerConfiguration = Config.Network.peer
      override val blockchain: Blockchain = TestSetup.this.blockchain
      override val appStateStorage: AppStateStorage = TestSetup.this.storagesInstance.storages.appStateStorage
      override val blockchainReader: BlockchainReader = TestSetup.this.blockchainReader
      override val blockchainConfig: BlockchainConfig = TestSetup.this.blockchainConfig

    val networkHandshakerConfigurationWithResolver: MockNetworkHandshakerConfiguration =
      new MockNetworkHandshakerConfiguration:
        override val forkResolverOpt: Option[ForkResolver] = Some(
          new ForkResolver.IrregularStateChangeDaoForkResolver(blockchainConfig.daoForkConfig.get)
        )

    val initHandshakerWithoutResolver: NetworkHandshaker = NetworkHandshaker(
      new MockNetworkHandshakerConfiguration(List(Capability.ETH68, Capability.ETH69))
    )

    val initHandshakerWithResolver: NetworkHandshaker = NetworkHandshaker(networkHandshakerConfigurationWithResolver)

    val firstBlock: Block =
      genesisBlock.copy(header =
        genesisBlock.header.copy(parentHash = genesisBlock.header.hash, number = BlockNumber(1))
      )

  trait LocalPeerSetup extends TestSetup:
    val localHello: Hello = Hello(
      p2pVersion = HelloExchangeState.P2pVersion,
      clientId = Config.clientId,
      capabilities = Config.supportedCapabilities,
      listenPort = Config.Network.Server.port,
      nodeId = ByteString(nodeStatus.nodeId)
    )

    val localGetBlockHeadersRequest: GetBlockHeaders =
      GetBlockHeaders(BigInt(0), Left(forkBlockHeader.number.value), maxHeaders = 1, skip = 0, reverse = false)

  // Formerly LocalPeerETH63Setup — updated to ETH68 since ETH62-67 are retired
  // Formerly LocalPeerETH63Setup — updated to ETH68 since ETH62-67 are retired
  trait LocalPeerETH63Setup extends LocalPeerSetup:
    val localStatusMsg: ETHPackets.Status68.Status68 = ETHPackets.Status68.Status68(
      protocolVersion = Capability.ETH68.version,
      networkId = Config.Network.peer.networkId,
      totalDifficulty = genesisBlock.header.difficulty.value,
      bestHash = genesisBlock.header.hash.value,
      genesisHash = genesisBlock.header.hash.value,
      forkId = ForkId(0xfc64ec04L, Some(1150000)) // ETC genesis forkId (block 0)
    )
    val localStatus: RemoteStatus = RemoteStatus(
      Capability.ETH68,
      localStatusMsg.networkId,
      ChainWeight.totalDifficultyOnly(localStatusMsg.totalDifficulty),
      localStatusMsg.bestHash,
      localStatusMsg.genesisHash,
      false,
      List.empty
    )

  trait LocalPeerETH64Setup extends LocalPeerSetup:
    val localStatusMsg: ETHPackets.Status68.Status68 = ETHPackets.Status68.Status68(
      protocolVersion = Capability.ETH68.version,
      networkId = Config.Network.peer.networkId,
      totalDifficulty = genesisBlock.header.difficulty.value,
      bestHash = genesisBlock.header.hash.value,
      genesisHash = genesisBlock.header.hash.value,
      forkId = ForkId(1L, None)
    )
    val localStatus: RemoteStatus = RemoteStatus(
      Capability.ETH68,
      localStatusMsg.networkId,
      ChainWeight.totalDifficultyOnly(localStatusMsg.totalDifficulty),
      localStatusMsg.bestHash,
      localStatusMsg.genesisHash,
      false,
      List.empty
    )

  trait RemotePeerSetup extends TestSetup:
    val remoteNodeStatus: NodeStatus = NodeStatus(
      key = generateKeyPair(secureRandom),
      serverStatus = ServerStatus.NotListening,
      discoveryStatus = ServerStatus.NotListening
    )
    val remotePort = 8545

  // Formerly RemotePeerETH63Setup — updated to ETH68 since ETH62-67 are retired
  trait RemotePeerETH63Setup extends RemotePeerSetup:
    val remoteHello: Hello = Hello(
      p2pVersion = HelloExchangeState.P2pVersion,
      clientId = "remote-peer",
      capabilities = Seq(Capability.ETH68),
      listenPort = remotePort,
      nodeId = ByteString(remoteNodeStatus.nodeId)
    )

    val remoteStatusMsg: ETHPackets.Status68.Status68 = ETHPackets.Status68.Status68(
      protocolVersion = Capability.ETH68.version,
      networkId = Config.Network.peer.networkId,
      totalDifficulty = 0,
      bestHash = genesisBlock.header.hash.value,
      genesisHash = genesisBlock.header.hash.value,
      forkId = ForkId(0xfc64ec04L, Some(1150000))
    )

    val remoteStatus: RemoteStatus = RemoteStatus(
      Capability.ETH68,
      remoteStatusMsg.networkId,
      ChainWeight.totalDifficultyOnly(remoteStatusMsg.totalDifficulty),
      remoteStatusMsg.bestHash,
      remoteStatusMsg.genesisHash,
      false,
      Seq(Capability.ETH68).toList,
      remoteClientId = "remote-peer"
    )

  // RemotePeerETH64Setup: updated to ETH68 (ETH64 retired)
  trait RemotePeerETH64Setup extends RemotePeerSetup:
    val remoteHello: Hello = Hello(
      p2pVersion = HelloExchangeState.P2pVersion,
      clientId = "remote-peer",
      capabilities = Seq(Capability.ETH68),
      listenPort = remotePort,
      nodeId = ByteString(remoteNodeStatus.nodeId)
    )

    val remoteStatusMsg: ETHPackets.Status68.Status68 = ETHPackets.Status68.Status68(
      protocolVersion = Capability.ETH68.version,
      networkId = Config.Network.peer.networkId,
      totalDifficulty = 0,
      bestHash = genesisBlock.header.hash.value,
      genesisHash = genesisBlock.header.hash.value,
      forkId = ForkId(0xfc64ec04L, Some(1150000))
    )

    val remoteStatus: RemoteStatus = RemoteStatus(
      Capability.ETH68,
      remoteStatusMsg.networkId,
      ChainWeight.totalDifficultyOnly(remoteStatusMsg.totalDifficulty),
      remoteStatusMsg.bestHash,
      remoteStatusMsg.genesisHash,
      false,
      List.empty,
      remoteClientId = "remote-peer"
    )

  trait RemotePeerETH69Setup extends RemotePeerSetup:
    // ETH/69 peers never advertise snap/1 in Hello — snap is implicit per EIP-7642.
    val remoteHello: Hello = Hello(
      p2pVersion = HelloExchangeState.P2pVersion,
      clientId = "remote-peer-eth69",
      capabilities = Seq(Capability.ETH69), // No SNAP1
      listenPort = remotePort,
      nodeId = ByteString(remoteNodeStatus.nodeId)
    )

    val remoteStatusMsg: ETH69.Status = ETH69.Status(
      protocolVersion = Capability.ETH69.version,
      networkId = Config.Network.peer.networkId,
      genesisHash = genesisBlock.header.hash.value,
      forkId = ForkId(0xfc64ec04L, Some(1150000)),
      earliestBlock = BigInt(0),
      latestBlock = BigInt(1000000),
      latestBlockHash = genesisBlock.header.hash.value
    )
