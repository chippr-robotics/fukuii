package com.chipprbots.ethereum.jsonrpc

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem as ClassicActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.data.ChainImporter
import com.chipprbots.ethereum.blockchain.data.ChainImporter.ImportFailure
import com.chipprbots.ethereum.blockchain.data.ChainImporter.ImportSummary
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.branch.BestBranch
import com.chipprbots.ethereum.domain.branch.Branch
import com.chipprbots.ethereum.domain.branch.EmptyBranch
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminAddPeerResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminAddTrustedPeerResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminBlockIPResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminChangeLogLevelResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminDatadirResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminListBlockedIPsResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminNodeInfoResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.AdminUnblockIPResponse
import com.chipprbots.ethereum.jsonrpc.AdminService.EthProtocolInfo
import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.PeerManagerActor.Command
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

/** Unit tests for AdminService — Besu admin_* namespace.
  *
  * Besu reference: AdminNodeInfo.java, AdminPeers.java, AdminAddPeer.java, AdminRemovePeer.java,
  * AdminChangeLogLevel.java DefaultP2PNetwork.java (peer management)
  */
class AdminServiceSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  implicit val runtime: IORuntime = IORuntime.global

  private val testActorSystem: ClassicActorSystem = ClassicActorSystem("AdminServiceSpec")
  implicit val scheduler: typed.Scheduler = testActorSystem.toTyped.scheduler

  private val typedKit: ActorTestKit = ActorTestKit("AdminServiceSpecTyped")

  override def afterAll(): Unit =
    testActorSystem.terminate()
    typedKit.shutdownTestKit()
    super.afterAll()

  "AdminService.nodeInfo" should "return P2P info when server is listening" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminNodeInfoResponse] =
      service.nodeInfo(AdminService.AdminNodeInfoRequest()).unsafeRunSync()

    result shouldBe a[Right[?, ?]]
    val info = result.toOption.get
    info.enode shouldBe defined
    info.enode.get should startWith("enode://")
    info.id should not be empty
    info.ip shouldBe defined
    info.listenAddr shouldBe defined
    (info.ports should contain).key("listener")

  it should "return protocols.eth with genesis, head, difficulty, network" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminNodeInfoResponse] =
      service.nodeInfo(AdminService.AdminNodeInfoRequest()).unsafeRunSync()
    val info = result.toOption.get
    (info.protocols should contain).key("eth")
    val eth: EthProtocolInfo = info.protocols("eth")
    eth.genesis should startWith("0x")
    eth.head should startWith("0x")
    eth.difficulty should startWith("0x")
    eth.network shouldBe Config.blockchains.blockchainConfig.networkId

  it should "return activeFork as a non-empty string" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminNodeInfoResponse] =
      service.nodeInfo(AdminService.AdminNodeInfoRequest()).unsafeRunSync()
    val info = result.toOption.get
    info.activeFork should not be empty

  /** admin_nodeInfo's activeFork on an ETC chain that schedules the forks after Spiral (spec 032 slice 6 review W2):
    * until then a private net past Wasp reported "Spiral".
    */
  private def activeForkAt(schedule: EtcForkSchedule, number: BigInt, time: Long = 0L): String =
    val setup = new TestSetup {}
    val head =
      Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(number), unixTimestamp = Timestamp(time))
    val reader: BlockchainReader = new BlockchainReader(null, null, null, null, null, null, null):
      override val genesisHeader = Fixtures.Blocks.Block3125369.header
      override def getBestBranch: Branch = BestBranch(head.hash.value, number)
      override def getChainWeightByHash(hash: BlockHash) = None
      override def getBlockHeaderByHash(hash: BlockHash): Option[BlockHeader] = Option.when(hash == head.hash)(head)
    new AdminService(
      setup.nodeStatusHolder,
      null,
      reader,
      Config.blockchains.blockchainConfig.copy(etcForkSchedule = schedule),
      5.seconds,
      "/tmp/test-datadir",
      setup.registry,
      null,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
    ).nodeInfo(AdminService.AdminNodeInfoRequest()).unsafeRunSync().toOption.get.activeFork

  it should "name Wasp and Stinger by block once the head reaches them (Wasp at 5, Stinger at 10)" taggedAs UnitTest in {
    val schedule = EtcForkSchedule(Some(ForkActivation.AtBlock(5)), Some(ForkActivation.AtBlock(10)))
    activeForkAt(schedule, 4) should not be "Wasp"
    activeForkAt(schedule, 5) shouldBe "Wasp"
    activeForkAt(schedule, 9) shouldBe "Wasp"
    activeForkAt(schedule, 10) shouldBe "Stinger"
    activeForkAt(schedule, 1_000_000) shouldBe "Stinger"
    // A shared block names Stinger, the later of the two.
    activeForkAt(EtcForkSchedule(Some(ForkActivation.AtBlock(5)), Some(ForkActivation.AtBlock(5))), 5) shouldBe
      "Stinger"
  }

  it should "name Wasp and Stinger by the head header's timestamp" taggedAs UnitTest in {
    val t = 1_900_000_000L
    val schedule =
      EtcForkSchedule(Some(ForkActivation.AtTimestamp(t)), Some(ForkActivation.AtTimestamp(t + 10)))
    activeForkAt(schedule, 100, t - 1) should not be "Wasp"
    activeForkAt(schedule, 100, t) shouldBe "Wasp"
    activeForkAt(schedule, 101, t + 10) shouldBe "Stinger"
  }

  it should "name only the ladder's fork where nothing after Spiral is scheduled" taggedAs UnitTest in {
    activeForkAt(EtcForkSchedule.Empty, 10) should not be "Wasp"
    activeForkAt(EtcForkSchedule.Empty, 10) should not be "Stinger"
  }

  it should "return minimal info when server is not listening" taggedAs UnitTest in new TestSetup:
    val notListeningStatus: NodeStatus = NodeStatus(
      com.chipprbots.ethereum.crypto.generateKeyPair(new java.security.SecureRandom),
      ServerStatus.NotListening,
      ServerStatus.NotListening
    )
    val holder = new AtomicReference(notListeningStatus)
    val svc = new AdminService(
      holder,
      null,
      stubBlockchainReader,
      Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp",
      new BlockedIPRegistry(Set.empty),
      null, // chainImporter — admin_importChain is covered by ChainExportImportSpec
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
    )
    val result: Either[JsonRpcError, AdminNodeInfoResponse] =
      svc.nodeInfo(AdminService.AdminNodeInfoRequest()).unsafeRunSync()

    val info = result.toOption.get
    info.enode shouldBe None
    info.listenAddr shouldBe None
    info.ports shouldBe empty

  // changeLogLevel sets the levels of the JVM's logback context, which the other suites of this test JVM share: each
  // test puts them back, or every suite after it logs at DEBUG (2.3 GB of log and a Tier 1 timeout in CI, B-692)
  private def restoringLogLevels[A](body: => A): A =
    try body
    finally
      val _ = AdminService.resetLogLevels()

  // B-1145: the offline import command alone leaves changeset records out; this one runs in a node
  "AdminService.importChain" should "have every changeset record written" taggedAs UnitTest in new TestSetup:
    @volatile var asked: List[(String, Option[BigInt])] = Nil
    val importer: ChainImporter = new com.chipprbots.ethereum.blockchain.data.ChainImporter(stubBlockchainReader, null):
      override def importChainFileStrict(filePath: String, recordsFrom: Option[BigInt])(implicit
          blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
      ): Either[ImportFailure, ImportSummary] =
        asked :+= (filePath, recordsFrom)
        Right(com.chipprbots.ethereum.blockchain.data.ChainImporter.ImportSummary(0, 0, None))
    val svc = new AdminService(
      nodeStatusHolder,
      null,
      stubBlockchainReader,
      Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp",
      new BlockedIPRegistry(Set.empty),
      importer,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
    )
    svc.importChain(AdminService.AdminImportChainRequest("chain.rlp")).unsafeRunSync().isRight shouldBe true
    asked shouldBe List(("chain.rlp", None))

  "AdminService.changeLogLevel" should "accept valid log level INFO" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminChangeLogLevelResponse] = restoringLogLevels {
      service.changeLogLevel(AdminService.AdminChangeLogLevelRequest("INFO", None)).unsafeRunSync()
    }
    result shouldBe a[Right[?, ?]]

  it should "accept valid log level DEBUG with package filter" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminChangeLogLevelResponse] = restoringLogLevels {
      service
        .changeLogLevel(
          AdminService.AdminChangeLogLevelRequest("DEBUG", Some(List("com.chipprbots")))
        )
        .unsafeRunSync()
    }
    result shouldBe a[Right[?, ?]]
    org.slf4j.LoggerFactory.getLogger("com.chipprbots").isDebugEnabled shouldBe false

  it should "reject invalid log level" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminChangeLogLevelResponse] =
      restoringLogLevels(
        service.changeLogLevel(AdminService.AdminChangeLogLevelRequest("VERBOSE", None)).unsafeRunSync()
      )
    result shouldBe a[Left[?, ?]]

  "AdminService.blockIP / unblockIP / listBlockedIPs" should "manage blocklist correctly" taggedAs UnitTest in new TestSetup:
    val blockResult: Either[JsonRpcError, AdminBlockIPResponse] =
      service.blockIP(AdminService.AdminBlockIPRequest("1.2.3.4")).unsafeRunSync()
    blockResult shouldBe Right(AdminService.AdminBlockIPResponse(true))

    val listResult: Either[JsonRpcError, AdminListBlockedIPsResponse] =
      service.listBlockedIPs(AdminService.AdminListBlockedIPsRequest()).unsafeRunSync()
    listResult.toOption.get.ips should contain("1.2.3.4")

    val unblockResult: Either[JsonRpcError, AdminUnblockIPResponse] =
      service.unblockIP(AdminService.AdminUnblockIPRequest("1.2.3.4")).unsafeRunSync()
    unblockResult shouldBe Right(AdminService.AdminUnblockIPResponse(true))

    val listAfter: Either[JsonRpcError, AdminListBlockedIPsResponse] =
      service.listBlockedIPs(AdminService.AdminListBlockedIPsRequest()).unsafeRunSync()
    listAfter.toOption.get.ips should not contain "1.2.3.4"

  it should "return false when unblocking an IP not in the list" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminUnblockIPResponse] =
      service.unblockIP(AdminService.AdminUnblockIPRequest("9.9.9.9")).unsafeRunSync()
    result shouldBe Right(AdminService.AdminUnblockIPResponse(false))

  // ---- B-277: a real IP block ---------------------------------------------------------------------------------

  "AdminService.peers" should "name each peer by the clientId its Hello gave, and one still handshaking by its address (B-093)" taggedAs UnitTest in new FakePeerSetup(
    peers = Seq(peerAt("p1", "10.0.0.1", 30303, inbound = false), peerAt("p2", "10.0.0.2", 30303, inbound = true)),
    clientIds = Map(PeerId("p1") -> "Geth/v1.17.9-stable/linux-amd64/go1.25")
  ):
    val names: Set[String] =
      service.peers(AdminService.AdminPeersRequest()).unsafeRunSync().toOption.get.peers.map(_.name).toSet
    names shouldBe Set("Geth/v1.17.9-stable/linux-amd64/go1.25", "fukuii-peer/10.0.0.2:30303")

  "AdminService.blockIP" should "keep the canonical form of an IPv4 or IPv6 literal, and trim it" taggedAs UnitTest in new FakePeerSetup():
    service.blockIP(AdminService.AdminBlockIPRequest(" 8.8.8.8 ")).unsafeRunSync() shouldBe
      Right(AdminBlockIPResponse(true))
    service.blockIP(AdminService.AdminBlockIPRequest("2001:DB8::1")).unsafeRunSync() shouldBe
      Right(AdminBlockIPResponse(true))
    registry.all shouldBe Set("8.8.8.8", java.net.InetAddress.getByName("[2001:db8::1]").getHostAddress)
    // The same address again, in another spelling, is not newly blocked.
    service.blockIP(AdminService.AdminBlockIPRequest("8.8.8.8")).unsafeRunSync() shouldBe
      Right(AdminBlockIPResponse(false))

  it should "refuse anything that is not an IP literal, block nothing, and send nothing to the peer manager" taggedAs UnitTest in new FakePeerSetup():
    List("example.com", "", "  ", "1.2.3", "1.2.3.4.5", "01.2.3.4", "::zz", "fe80::1%eth0", "1.2.3.4:30303").foreach {
      raw =>
        withClue(s"'$raw': ")(
          service.blockIP(AdminService.AdminBlockIPRequest(raw)).unsafeRunSync() shouldBe a[Left[?, ?]]
        )
    }
    registry.all shouldBe empty
    sentToPeerManager() shouldBe empty

  it should "disconnect every peer connected from the address, inbound and outbound, and no other" taggedAs UnitTest in new FakePeerSetup(
    Seq(
      peerAt("p-out", "203.0.113.9", 30303, inbound = false),
      peerAt("p-in", "203.0.113.9", 51000, inbound = true),
      peerAt("p-other", "203.0.113.10", 30303, inbound = false)
    )
  ):
    service.blockIP(AdminService.AdminBlockIPRequest("203.0.113.9")).unsafeRunSync() shouldBe
      Right(AdminBlockIPResponse(true))
    sentToPeerManager().collect { case PeerManagerActor.DisconnectPeerFireAndForgetCmd(id, _) => id }.toSet shouldBe
      Set(PeerId("p-out"), PeerId("p-in"))

  it should "disconnect the peers at an address that was already blocked" taggedAs UnitTest in new FakePeerSetup(
    Seq(peerAt("p-late", "203.0.113.9", 30303, inbound = false))
  ):
    registry.block("203.0.113.9") shouldBe true
    service.blockIP(AdminService.AdminBlockIPRequest("203.0.113.9")).unsafeRunSync() shouldBe
      Right(AdminBlockIPResponse(false))
    sentToPeerManager().collect { case PeerManagerActor.DisconnectPeerFireAndForgetCmd(id, _) => id } shouldBe
      List(PeerId("p-late"))

  "AdminService.unblockIP" should "unblock by canonical form and clear the automatic blacklist entry of the address" taggedAs UnitTest in new FakePeerSetup():
    registry.block("1.2.3.4") shouldBe true
    service.unblockIP(AdminService.AdminUnblockIPRequest(" 1.2.3.4 ")).unsafeRunSync() shouldBe
      Right(AdminUnblockIPResponse(true))
    registry.all shouldBe empty
    sentToPeerManager().collect { case PeerManagerActor.RemoveFromBlacklistCmd(req, _) => req.address } shouldBe
      List("1.2.3.4")
    sentToPeerManager().collect { case PeerManagerActor.RedialMaintainedAtCmd(ip) => ip } shouldBe List("1.2.3.4")

  it should "refuse a non-literal, and report false for an address that was not blocked" taggedAs UnitTest in new FakePeerSetup():
    service.unblockIP(AdminService.AdminUnblockIPRequest("example.com")).unsafeRunSync() shouldBe a[Left[?, ?]]
    sentToPeerManager() shouldBe empty
    service.unblockIP(AdminService.AdminUnblockIPRequest("9.9.9.9")).unsafeRunSync() shouldBe
      Right(AdminUnblockIPResponse(false))
    // An address the operator did not block is left as it is: its automatic blacklist entry is not cleared.
    sentToPeerManager().collect {
      case c: PeerManagerActor.RemoveFromBlacklistCmd => c
      case c: PeerManagerActor.RedialMaintainedAtCmd  => c
    } shouldBe empty

  // ---- enode validation: one place, before anything is sent to the actor --------------------------------------

  private val goodId = "ab" * 64

  private val badEnodes: List[(String, String)] = List(
    "wrong scheme" -> s"http://$goodId@1.2.3.4:30303",
    "no scheme" -> s"$goodId@1.2.3.4:30303",
    "no node id" -> "enode://1.2.3.4:30303",
    "empty node id" -> "enode://@1.2.3.4:30303",
    "node id one digit short" -> s"enode://${goodId.dropRight(1)}@1.2.3.4:30303",
    "node id one digit long" -> s"enode://${goodId}a@1.2.3.4:30303",
    "node id not hex" -> s"enode://${"zz" * 64}@1.2.3.4:30303",
    "node id with 0x" -> s"enode://0x${goodId.drop(2)}@1.2.3.4:30303",
    "no host" -> s"enode://$goodId@:30303",
    "no port" -> s"enode://$goodId@1.2.3.4",
    "port zero" -> s"enode://$goodId@1.2.3.4:0",
    "port too high" -> s"enode://$goodId@1.2.3.4:65536",
    "not a URL" -> "enode://not a url",
    "empty" -> ""
  )

  "AdminService.parseEnode" should "refuse each bad shape and say why" taggedAs UnitTest in {
    badEnodes.foreach { case (name, raw) =>
      withClue(s"$name ('$raw'): ")(AdminService.parseEnode(raw) shouldBe a[Left[?, ?]])
    }
  }

  it should "accept a good enode, an IPv6 host, a name, upper-case hex and a ?discport query" taggedAs UnitTest in {
    List(
      s"enode://$goodId@1.2.3.4:30303",
      s"enode://${goodId.toUpperCase}@1.2.3.4:30303",
      s"enode://$goodId@[2001:db8::1]:30303",
      s"enode://$goodId@peer.example.org:30303",
      s"enode://$goodId@1.2.3.4:30303?discport=30301",
      s" enode://$goodId@1.2.3.4:65535 "
    ).foreach(raw => withClue(s"'$raw': ")(AdminService.parseEnode(raw) shouldBe a[Right[?, ?]]))
    AdminService.parseEnode(s"enode://$goodId@1.2.3.4:30303?discport=30301").toOption.get.getPort shouldBe 30303
  }

  "AdminService.addPeer / addTrustedPeer / removeTrustedPeer" should "refuse a bad enode with false and send nothing to the peer manager" taggedAs UnitTest in new FakePeerSetup():
    badEnodes.foreach { case (name, raw) =>
      withClue(s"addPeer, $name: ")(
        service.addPeer(AdminService.AdminAddPeerRequest(raw)).unsafeRunSync() shouldBe
          Right(AdminService.AdminAddPeerResponse(false))
      )
      withClue(s"addTrustedPeer, $name: ")(
        service.addTrustedPeer(AdminService.AdminAddTrustedPeerRequest(raw)).unsafeRunSync() shouldBe
          Right(AdminService.AdminAddTrustedPeerResponse(false))
      )
      withClue(s"removeTrustedPeer, $name: ")(
        service.removeTrustedPeer(AdminService.AdminRemoveTrustedPeerRequest(raw)).unsafeRunSync() shouldBe
          Right(AdminService.AdminRemoveTrustedPeerResponse(false))
      )
    }
    sentToPeerManager() shouldBe empty

  it should "send a good enode to the peer manager" taggedAs UnitTest in new FakePeerSetup():
    val enode: String = s"enode://${goodId.toUpperCase}@1.2.3.4:30303?discport=30301"
    service.addPeer(AdminService.AdminAddPeerRequest(enode)).unsafeRunSync() shouldBe
      Right(AdminService.AdminAddPeerResponse(true))
    service.addTrustedPeer(AdminService.AdminAddTrustedPeerRequest(enode)).unsafeRunSync() shouldBe
      Right(AdminService.AdminAddTrustedPeerResponse(true))
    service.removeTrustedPeer(AdminService.AdminRemoveTrustedPeerRequest(enode)).unsafeRunSync() shouldBe
      Right(AdminService.AdminRemoveTrustedPeerResponse(true))
    val sent: List[Command] = sentToPeerManager()
    sent.collect { case PeerManagerActor.AddMaintainedPeerCmd(uri, _) => uri.getHost } shouldBe List("1.2.3.4")
    sent.collect { case PeerManagerActor.AddTrustedPeerCmd(uri, _) => uri.getPort } shouldBe List(30303)
    sent.collect { case PeerManagerActor.RemoveTrustedPeerCmd(nodeId, _) => nodeId } shouldBe List(goodId)

  "AdminService.removePeer" should "answer false for a bad enode, send nothing, log it escaped and not at ERROR" taggedAs UnitTest in new FakePeerSetup():
    val hostile: String = "latest\r\nERROR forged line\u0000"
    val inputs: List[String] = hostile :: "0x0" :: s"0x${"ab" * 32}" :: badEnodes.map(_._2)
    val (answers, events) = com.chipprbots.ethereum.testing.LogCapture.captureFrom(
      com.chipprbots.ethereum.testing.LogCapture.callingThread,
      "com.chipprbots.ethereum.jsonrpc.AdminService"
    ) {
      inputs.map(raw => service.removePeer(AdminService.AdminRemovePeerRequest(raw)).unsafeRunSync())
    }
    answers.foreach(_ shouldBe Right(AdminService.AdminRemovePeerResponse(false)))
    sentToPeerManager() shouldBe empty
    events.filter(_.getLevel.isGreaterOrEqual(ch.qos.logback.classic.Level.ERROR)) shouldBe empty
    val refused: List[String] = events.map(_.getFormattedMessage).filter(_.contains("admin_removePeer"))
    refused should have size inputs.size.toLong
    refused.foreach { m =>
      m.exists(c => c == '\r' || c == '\n' || c == '\u0000') shouldBe false
    }
    refused.head should include("latest??ERROR forged line?")

  it should "still remove a valid enode from the maintained set and disconnect the live peer" taggedAs UnitTest in {
    val nodeId: org.apache.pekko.util.ByteString = org.apache.pekko.util.ByteString(Array.fill(64)(0xab.toByte))
    val peer: Peer = peerAt("p1", "1.2.3.4", 30303, inbound = false).copy(nodeId = Some(nodeId))
    new FakePeerSetup(peers = Seq(peer)):
      service
        .removePeer(AdminService.AdminRemovePeerRequest(s"enode://${goodId.toUpperCase}@1.2.3.4:30303"))
        .unsafeRunSync() shouldBe Right(AdminService.AdminRemovePeerResponse(true))
      val sent: List[Command] = sentToPeerManager()
      sent.collect { case PeerManagerActor.RemoveMaintainedPeerCmd(id) => id } shouldBe List(goodId)
      sent.collect { case PeerManagerActor.DisconnectPeerFireAndForgetCmd(id, _) => id } shouldBe List(PeerId("p1"))
  }

  it should "answer false for an enode neither maintained nor connected" taggedAs UnitTest in new FakePeerSetup():
    service
      .removePeer(AdminService.AdminRemovePeerRequest(s"enode://$goodId@1.2.3.4:30303"))
      .unsafeRunSync() shouldBe Right(AdminService.AdminRemovePeerResponse(false))
    sentToPeerManager().collect { case PeerManagerActor.RemoveMaintainedPeerCmd(id) => id } shouldBe List(goodId)

  it should "answer true for a maintained enode that is not connected" taggedAs UnitTest in new FakePeerSetup():
    // `fakeState` maintains this id, and no peer is connected
    service
      .removePeer(AdminService.AdminRemovePeerRequest(s"enode://${"BB" * 64}@1.2.3.4:30303"))
      .unsafeRunSync() shouldBe Right(AdminService.AdminRemovePeerResponse(true))
    sentToPeerManager().collect { case PeerManagerActor.RemoveMaintainedPeerCmd(id) => id } shouldBe List("bb" * 64)

  "AdminService with a peer manager that does not answer" should "answer an error, not false or an empty list" taggedAs UnitTest in new TestSetup:
    val silent: typed.ActorRef[PeerManagerActor.Command] =
      typedKit.spawn(Behaviors.ignore[PeerManagerActor.Command])
    val unanswered: AdminService = new AdminService(
      nodeStatusHolder,
      silent,
      stubBlockchainReader,
      Config.blockchains.blockchainConfig,
      100.millis,
      "/tmp/test-datadir",
      registry,
      null,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
    )
    val enode: String = s"enode://${"cd" * 64}@1.2.3.4:30303"
    List(
      unanswered.addPeer(AdminService.AdminAddPeerRequest(enode)),
      unanswered.removePeer(AdminService.AdminRemovePeerRequest(enode)),
      unanswered.addTrustedPeer(AdminService.AdminAddTrustedPeerRequest(enode)),
      unanswered.removeTrustedPeer(AdminService.AdminRemoveTrustedPeerRequest(enode)),
      unanswered.maxPeers(AdminService.AdminMaxPeersRequest(5)),
      unanswered.peers(AdminService.AdminPeersRequest())
    ).foreach(_.unsafeRunSync() shouldBe Left(JsonRpcError.InternalError))

  // ---- maxPeers range, admin state --------------------------------------------------------------------------

  "AdminService.maxPeers" should "refuse a negative limit and send nothing" taggedAs UnitTest in new FakePeerSetup():
    List(-1, Int.MinValue).foreach { n =>
      withClue(s"maxPeers($n): ")(
        service.maxPeers(AdminService.AdminMaxPeersRequest(n)).unsafeRunSync() shouldBe a[Left[?, ?]]
      )
    }
    sentToPeerManager() shouldBe empty

  it should "pass 0 and a large limit to the peer manager, as it always did" taggedAs UnitTest in new FakePeerSetup():
    service.maxPeers(AdminService.AdminMaxPeersRequest(0)).unsafeRunSync() shouldBe
      Right(AdminService.AdminMaxPeersResponse(true))
    service.maxPeers(AdminService.AdminMaxPeersRequest(5000)).unsafeRunSync() shouldBe
      Right(AdminService.AdminMaxPeersResponse(true))
    sentToPeerManager().collect { case PeerManagerActor.SetMaxPeersCmd(n, _) => n } shouldBe List(0, 5000)

  "AdminService.adminState" should "return what the peer manager holds, and the configured limits" taggedAs UnitTest in new FakePeerSetup():
    service.adminState().unsafeRunSync() shouldBe Right(fakeState)
    service.peerLimits shouldBe Some(AdminService.PeerLimits(minOutgoing = 10, maxOutgoing = 25, maxIncoming = 50))

  /** A peer manager that records every command it gets and answers the ones AdminService asks. */
  /** A connected peer at `host:port`: defined beside the setups, so that a setup's own arguments can use it. */
  private def peerAt(id: String, host: String, port: Int, inbound: Boolean): Peer =
    Peer(
      PeerId(id),
      new InetSocketAddress(host, port),
      typedKit.createTestProbe[PeerActor.Command]().ref,
      inbound
    )

  /** A node allowlist (spec 030) that lists `hexIds` only. */
  private def allowlistOf(hexIds: String*): com.chipprbots.ethereum.network.NodeAllowlist =
    val cfg = com.typesafe.config.ConfigFactory
      .parseString(s"enabled = true\nnodes = [${hexIds.map(h => "\"" + h + "\"").mkString(",")}]")
    com.chipprbots.ethereum.network.NodeAllowlistStore.fromConfig(Some(cfg), Nil, Nil, None).toOption.get.get.allowlist

  "AdminService with a node allowlist" should "refuse addPeer and addTrustedPeer for an unlisted node, naming the allowlist (FR-052)" taggedAs UnitTest in new FakePeerSetup(
    allowlist = allowlistOf("cd" * 64)
  ):
    val enode: String = s"enode://$goodId@1.2.3.4:30303"
    val peer: Either[JsonRpcError, AdminAddPeerResponse] =
      service.addPeer(AdminService.AdminAddPeerRequest(enode)).unsafeRunSync()
    val trusted: Either[JsonRpcError, AdminAddTrustedPeerResponse] =
      service.addTrustedPeer(AdminService.AdminAddTrustedPeerRequest(enode)).unsafeRunSync()
    peer.left.toOption.get.message should include("not on the node allowlist")
    trusted.left.toOption.get.message should include("not on the node allowlist")
    sentToPeerManager() shouldBe empty

  it should "pass a listed node on to the peer manager" taggedAs UnitTest in new FakePeerSetup(
    allowlist = allowlistOf(goodId)
  ):
    service.addPeer(AdminService.AdminAddPeerRequest(s"enode://$goodId@1.2.3.4:30303")).unsafeRunSync() shouldBe
      Right(AdminService.AdminAddPeerResponse(true))
    sentToPeerManager().collect { case PeerManagerActor.AddMaintainedPeerCmd(uri, _) => uri.getHost } shouldBe List(
      "1.2.3.4"
    )

  class FakePeerSetup(
      peers: Seq[Peer] = Seq.empty,
      allowlist: com.chipprbots.ethereum.network.NodeAllowlist = com.chipprbots.ethereum.network.NodeAllowlist.Disabled,
      clientIds: Map[PeerId, String] = Map.empty
  ) extends TestSetup:
    import com.chipprbots.ethereum.network.NetworkPeerManagerActor
    // The handshaked peers' Hello clientIds, as NetworkPeerManagerActor holds them (B-093).
    private val fakeNetworkPeerManager: typed.ActorRef[NetworkPeerManagerActor.Command] = typedKit.spawn(
      Behaviors.receiveMessage[NetworkPeerManagerActor.Command] {
        case NetworkPeerManagerActor.GetHandshakedPeersCmd(r) =>
          val status = NetworkPeerManagerActor.RemoteStatus(
            com.chipprbots.ethereum.network.p2p.messages.Capability.ETH68,
            1L,
            com.chipprbots.ethereum.domain.ChainWeight.zero,
            org.apache.pekko.util.ByteString.empty,
            org.apache.pekko.util.ByteString.empty
          )
          r ! NetworkPeerManagerActor.HandshakedPeers(
            peers
              .filter(p => clientIds.contains(p.id))
              .map(p =>
                p -> NetworkPeerManagerActor
                  .PeerInfo(status.copy(remoteClientId = clientIds(p.id)), forkAccepted = true)
              )
              .toMap
          )
          Behaviors.same
        case _ => Behaviors.same
      }
    )
    val fakeState: PeerManagerActor.AdminState =
      PeerManagerActor.AdminState(Some(7), 7, Set("aa" * 64), Set("bb" * 64))
    private val received = new java.util.concurrent.ConcurrentLinkedQueue[PeerManagerActor.Command]()

    val fakePeerManager: typed.ActorRef[PeerManagerActor.Command] = typedKit.spawn(
      Behaviors.receiveMessage[PeerManagerActor.Command] { msg =>
        received.add(msg)
        msg match
          case PeerManagerActor.GetPeersCmd(r) =>
            r ! PeerManagerActor.Peers(peers.map(_ -> PeerActor.Status.Handshaked).toMap)
          case PeerManagerActor.AddMaintainedPeerCmd(_, r)   => r ! PeerManagerActor.AddMaintainedPeerResponse(true)
          case PeerManagerActor.AddTrustedPeerCmd(_, r)      => r ! PeerManagerActor.AddTrustedPeerResponse(true)
          case PeerManagerActor.RemoveTrustedPeerCmd(_, r)   => r ! PeerManagerActor.RemoveTrustedPeerResponse(true)
          case PeerManagerActor.SetMaxPeersCmd(_, r)         => r ! PeerManagerActor.SetMaxPeersResponse(true)
          case PeerManagerActor.GetAdminStateCmd(r)          => r ! fakeState
          case PeerManagerActor.RemoveFromBlacklistCmd(_, r) => r ! PeerManagerActor.RemoveFromBlacklistResponse(true)
          case _                                             => ()
        Behaviors.same
      }
    )

    override val service: AdminService = new AdminService(
      nodeStatusHolder,
      fakePeerManager,
      stubBlockchainReader,
      Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp/test-datadir",
      registry,
      null,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing),
      Some(AdminService.PeerLimits(minOutgoing = 10, maxOutgoing = 25, maxIncoming = 50)),
      allowlist,
      clientId = "fukuii/v9.9.9-test",
      networkPeerManager = Some(fakeNetworkPeerManager)
    )

    /** What the peer manager received, in order, once it has handled everything sent before (an ask is answered after
      * the earlier messages), not counting the ask this makes.
      */
    def sentToPeerManager(): List[PeerManagerActor.Command] =
      val probe = typedKit.createTestProbe[PeerManagerActor.AdminState]()
      fakePeerManager ! PeerManagerActor.GetAdminStateCmd(probe.ref)
      probe.receiveMessage()
      import scala.jdk.CollectionConverters.*
      received.asScala.toList.dropRight(1)

  "AdminService.getDatadir" should "return configured datadir" taggedAs UnitTest in new TestSetup:
    val result: Either[JsonRpcError, AdminDatadirResponse] =
      service.getDatadir(AdminService.AdminDatadirRequest()).unsafeRunSync()
    result shouldBe Right(AdminService.AdminDatadirResponse("/tmp/test-datadir"))

  trait TestSetup:
    val keyPair: AsymmetricCipherKeyPair =
      com.chipprbots.ethereum.crypto.generateKeyPair(new java.security.SecureRandom)
    val listenAddr = new InetSocketAddress("127.0.0.1", 30305)
    val nodeStatus: NodeStatus = NodeStatus(keyPair, ServerStatus.Listening(listenAddr), ServerStatus.NotListening)
    val nodeStatusHolder = new AtomicReference(nodeStatus)
    val registry = new BlockedIPRegistry(Set.empty)

    /** Minimal BlockchainReader stub — only overrides the three methods used by nodeInfo. */
    val stubBlockchainReader: BlockchainReader = new BlockchainReader(null, null, null, null, null, null, null):
      override val genesisHeader = Fixtures.Blocks.Block3125369.header
      override def getBestBranch = EmptyBranch
      override def getChainWeightByHash(hash: BlockHash) = None

    val service: AdminService = new AdminService(
      nodeStatusHolder,
      null, // peerManager — not used in unit tests (admin_peers / admin_addPeer / admin_removePeer need actor)
      stubBlockchainReader,
      Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp/test-datadir",
      registry,
      null, // chainImporter — admin_importChain is covered by ChainExportImportSpec
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing)
    )
