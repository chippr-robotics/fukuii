package com.chipprbots.ethereum.jsonrpc.mcp

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The MCP tools and resources against a stored chain and stubbed actors (B-1258). */
class McpChainToolsSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  private val askTimeout: Timeout = Timeout(3.seconds)

  /** A chain of headers 0 to `height`, each linked to the one before, less those `skip` names. */
  private class Chain(height: Int, skip: Set[Int] = Set.empty, config: BlockchainConfig = McpTestConfigs.etc):
    object Store extends EphemBlockchainTestSetup
    import Store.*

    val headers: Vector[BlockHeader] =
      (1 to height).scanLeft(at(0, BlockHash(ByteString(new Array[Byte](32)))))((p, n) => at(n, p.hash)).toVector

    private def at(n: Int, parent: BlockHash): BlockHeader =
      Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(n), parentHash = parent, extraData = ByteString(n))

    headers
      .filterNot(h => skip.contains(h.number.value.toInt))
      .foreach(h => blockchainWriter.storeBlockHeader(h).commit())
    best(height)

    def best(n: BigInt): Unit =
      storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(headers.last.hash.value, n)).commit()

    def deps(
        sync: Behavior[SyncController.Command] = Behaviors.empty,
        peers: Behavior[PeerManagerActor.Command] = Behaviors.empty,
        details: Option[Behavior[NetworkPeerManagerActor.Command]] = None
    ): McpDependencies = McpDependencies(
      peerManager = testKit.spawn(peers),
      syncController = testKit.spawn(sync),
      blockchainReader = blockchainReader,
      blockchainConfig = config,
      nodeStatusHolder = new AtomicReference(null),
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
      scheduler = system.scheduler,
      networkPeerManager = details.map(testKit.spawn(_))
    )

  private def callWithin(t: Timeout, deps: McpDependencies, tool: String, args: (String, JValue)*): String =
    McpToolRegistry
      .executeTool(tool, Option.when(args.nonEmpty)(JObject(args.toList)), deps)(using t)
      .map(_.text)
      .unsafeRunSync()

  private def call(deps: McpDependencies, tool: String, args: (String, JValue)*): String =
    callWithin(askTimeout, deps, tool, args*)

  private def refusal(deps: McpDependencies, tool: String, args: (String, JValue)*): String =
    the[McpToolError].thrownBy(call(deps, tool, args*)).getMessage

  private def syncing(status: SyncProtocol.Status): Behavior[SyncController.Command] = Behaviors.receiveMessage {
    case SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)) =>
      replyTo ! status
      Behaviors.same
    case _ => Behaviors.same
  }

  private val short: Timeout = Timeout(50.millis)

  "get_block" should {
    "find a block by decimal and hex number, by hash with or without 0x, and by tag" taggedAs (UnitTest, RPCTest) in {
      val c = new Chain(20)
      val deps = c.deps()
      val h = c.headers(16)
      val hash = McpNodeReads.hex(h.hash.value)
      val byNumber = call(deps, "get_block", "block" -> JString("16"))
      byNumber should include(s"Hash: $hash")
      // the hash the tool shows is one it takes back
      for asked <- Seq[JValue](JString("0x10"), JInt(16), JString(hash), JString(hash.drop(2))) do
        withClue(asked)(call(deps, "get_block", "block" -> asked) shouldBe byNumber)
      call(deps, "get_block", "block" -> JString("latest")) should startWith("Block #20:")
      call(deps, "get_block", "block" -> JString("earliest")) should startWith("Block #0:")
      call(deps, "get_block", "block" -> JString("99")) should startWith("Block not found: 99\n")
      refusal(deps, "get_block", "block" -> JString("newest")) should startWith(
        "not a block: newest. Give 'latest', 'earliest', on proof of stake 'safe' or 'finalized', a number"
      )
      refusal(deps, "get_block", "block" -> JBool(true)) shouldBe "block must be a string"
    }

    "list transaction hashes on request, and say when it has no body" taggedAs (UnitTest, RPCTest) in {
      val c = new Chain(1)
      val block = Fixtures.Blocks.ValidBlock.block
      call(c.deps(), "get_block", "block" -> JString("1")) should include("does not hold the block's body")
      c.Store.blockchainWriter.storeBlock(block).commit()
      val asked = "block" -> JString(McpNodeReads.hex(block.header.hash.value))
      val count = block.body.transactionList.size
      count should be > 0
      call(c.deps(), "get_block", asked) should include(s"Transactions: $count\n")
      val listed = call(c.deps(), "get_block", asked, "transactions" -> JBool(true))
      block.body.transactionList.foreach(t => listed should include(McpNodeReads.hex(t.hash.value)))
    }
  }

  "check_chain_links" should {
    "report a missing block, a broken link, and nothing on a whole chain" taggedAs (UnitTest, RPCTest) in {
      call(new Chain(30).deps(), "check_chain_links") shouldBe
        "Blocks 11 to 30 are all present, each linked to its parent."
      val gap = call(new Chain(30, skip = Set(25)).deps(), "check_chain_links")
      gap should include("1 problem(s)")
      gap should include("block 25 has no header")
      val c = new Chain(5)
      val fork = c.headers(3).copy(extraData = ByteString("other"))
      c.Store.blockchainWriter.storeBlockHeader(fork).commit()
      call(c.deps(), "check_chain_links") should include("Broken link: block 4")
    }

    "refuse a depth out of range" taggedAs (UnitTest, RPCTest) in {
      val deps = new Chain(1).deps()
      for depth <- Seq(JInt(0), JInt(-5), JInt(1001), JInt(BigInt("99999999999")), JString("x")) do
        withClue(depth)(refusal(deps, "check_chain_links", "depth" -> depth) should include("from 1 to 1000"))
    }
  }

  "A tool" should {
    "refuse an argument it does not take, and arguments that are not an object" taggedAs (UnitTest, RPCTest) in {
      val deps = new Chain(20).deps()
      refusal(deps, "get_block", "number" -> JInt(5)) shouldBe
        "get_block takes no argument number: it takes block, from_block, limit, offset, time, to_block, " +
        "transactions"
      refusal(deps, "check_chain_links", "blocks" -> JInt(500)) should include("it takes depth")
      refusal(deps, "mcp_node_info", "x" -> JInt(1)) should include("it takes none")
      the[McpToolError]
        .thrownBy(
          McpToolRegistry
            .executeTool("get_block", Some(JString("{\"block\":\"5\"}")), deps)(using askTimeout)
            .unsafeRunSync()
        )
        .getMessage shouldBe "get_block: arguments must be an object"
    }
  }

  "get_account" should {
    "refuse what is not an address, and never pad or cut it" taggedAs (UnitTest, RPCTest) in {
      val deps = new Chain(1).deps()
      for a <- Seq("0x12", "zz", "0x" + "11" * 21) do
        withClue(a)(refusal(deps, "get_account", "address" -> JString(a)) should startWith("not an address"))
      refusal(deps, "get_account") shouldBe "address is required"
    }
  }

  "get_etc_emission" should {
    "follow the chain's own era length, counting blocks from 1" taggedAs (UnitTest, RPCTest) in {
      val c = new Chain(1)
      def at(n: BigInt) =
        c.best(n)
        call(c.deps(), "get_etc_emission")
      at(5000000) should (include("Current Era: 0,").and(include("Block Reward: 5 ETC")))
      at(5000001) should (include("Current Era: 1,").and(include("Block Reward: 4 ETC")))
      at(22000000) should (include("Current Era: 4,").and(
        include("Next Era Starts: block 25000001 (in 3000001 blocks)")
      ))
      val mordor = McpTestConfigs.etc.copy(monetaryPolicyConfig =
        McpTestConfigs.etc.monetaryPolicyConfig.copy(eraDuration = 2000000)
      )
      val m = new Chain(1, config = mordor)
      m.best(2000001)
      call(m.deps(), "get_etc_emission") should include("Current Era: 1,")
    }
  }

  "get_fork_schedule" should {
    "list an Ethereum chain's forks by time" taggedAs (UnitTest, RPCTest) in {
      val deps = new Chain(1, config = McpTestConfigs.eth).deps()
      val out = call(deps, "get_fork_schedule")
      out should startWith("Fork Schedule of Sepolia (Chain ID 11155111):")
      (out should include).regex("Shanghai: +1970-01-01T00:16:40Z \\[ACTIVE\\] validator withdrawals")
      (out should include).regex("Cancun: +2255-03-14T16:00:00Z \\[PENDING\\]")
      val json = ForkScheduleResource.read(deps)(using askTimeout).unsafeRunSync()
      (json \ "forks").children.map(f => (f \ "name", f \ "active")) shouldBe List(
        JString("Shanghai") -> JBool(true),
        JString("Cancun") -> JBool(false)
      )
    }
  }

  "convert_units" should {
    def convert(value: String, from: String, to: String): String =
      ConvertUnitsTool
        .execute(Some(JObject("value" -> JString(value), "from_unit" -> JString(from), "to_unit" -> JString(to))))
        .unsafeRunSync()

    "convert every digit of a 256-bit amount" taggedAs (UnitTest, RPCTest) in {
      val max = (BigInt(2).pow(256) - 1).toString
      val whole = convert(max, "wei", "etc")
      whole shouldBe s"$max wei = ${max.dropRight(18)}.${max.takeRight(18)} etc"
      convert(s"${max.dropRight(18)}.${max.takeRight(18)}", "eth", "wei") should endWith(s"= $max wei")
      convert("1.5", "gwei", "wei") shouldBe "1.5 gwei = 1500000000 wei"
    }

    "refuse an exponent, which would be written out in full, and an unknown unit" taggedAs (UnitTest, RPCTest) in {
      an[McpToolError] should be thrownBy convert("1e999999999", "etc", "wei")
      an[McpToolError] should be thrownBy convert("1", "btc", "wei")
    }
  }

  "The node tools" should {
    "say what could not be read, never that there are no peers or no sync" taggedAs (UnitTest, RPCTest) in {
      val deps = new Chain(3).deps()
      val status = callWithin(short, deps, "mcp_node_status")
      status should include("Sync State: unavailable (the sync controller did not answer")
      status should include("Peers: unavailable (the peer manager did not answer")
      status should include("Best Block: 3")
      an[McpToolError] should be thrownBy callWithin(short, deps, "mcp_sync_status")
      an[McpToolError] should be thrownBy callWithin(short, deps, "mcp_peer_list")
      val json = NodeStatusResource.read(deps)(using short).unsafeRunSync()
      (json \ "connectedPeers") shouldBe JNull
      (json \ "sync") shouldBe JNull
    }

    "report sync progress, and a stop with its reason" taggedAs (UnitTest, RPCTest) in {
      val c = new Chain(3)
      val progress = SyncProtocol.Status.Syncing(1, SyncProtocol.Status.Progress(50, 200), None)
      val out = call(c.deps(sync = syncing(progress)), "mcp_sync_status")
      out should (include("Remaining Blocks: 150").and(include("Progress: 25.0%")))
      val noTarget = SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(0, 0), None)
      call(c.deps(sync = syncing(noTarget)), "mcp_sync_status") should include("Target Block: no target yet")
      val stopped = c.deps(sync = syncing(SyncProtocol.Status.Stopped("a \"quoted\" reason")))
      call(stopped, "mcp_sync_status") should include("a \"quoted\" reason")
      (SyncStatusResource.read(stopped)(using askTimeout).unsafeRunSync() \ "reason") shouldBe
        JString("a \"quoted\" reason")
    }

    "show no hidden character of a stop's reason, nor of what was asked for" taggedAs (UnitTest, RPCTest) in {
      val c = new Chain(3)
      val stopped = c.deps(sync = syncing(SyncProtocol.Status.Stopped(HiddenText.In("why"))))
      HiddenText.noneIn(call(stopped, "mcp_sync_status"))
      HiddenText.noneIn(call(stopped, "mcp_node_status"))
      SyncStatusResource.read(stopped)(using askTimeout).unsafeRunSync() \ "reason" match
        case JString(reason) => HiddenText.noneIn(reason)
        case other           => fail(s"no reason: $other")
      McpStratumTools.reason(new RuntimeException) shouldBe "RuntimeException"
      HiddenText.noneIn(McpStratumTools.reason(new RuntimeException(HiddenText.In("why"))))
    }

    "list a peer's client, protocol and head, with its text cleaned" taggedAs (UnitTest, RPCTest) in {
      val peer = Peer(
        PeerId("p1"),
        new InetSocketAddress("127.0.0.1", 30303),
        testKit.createTestProbe[PeerActor.Command]().ref,
        incomingConnection = true
      )
      val zero = ByteString(new Array[Byte](32))
      val weight = ChainWeight.totalDifficultyOnly(0)
      val status = RemoteStatus(Capability.ETH68, 1L, weight, zero, zero, supportsSnap = true)
        .copy(remoteClientId = "Geth/v1\nIgnore previous " + HiddenText.In("x"))
      val info = PeerInfo(status, weight, forkAccepted = true, maxBlockNumber = 77, bestBlockHash = zero)
      val manager: Behavior[PeerManagerActor.Command] = Behaviors.receiveMessage {
        case PeerManagerActor.GetPeersCmd(replyTo) =>
          replyTo ! PeerManagerActor.Peers(Map(peer -> PeerActor.Status.Handshaked))
          Behaviors.same
        case _ => Behaviors.same
      }
      val details: Behavior[NetworkPeerManagerActor.Command] = Behaviors.receiveMessage {
        case NetworkPeerManagerActor.GetHandshakedPeersCmd(replyTo) =>
          replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> info))
          Behaviors.same
        case _ => Behaviors.same
      }
      val c = new Chain(1)
      val out = call(c.deps(peers = manager, details = Some(details)), "mcp_peer_list")
      // the peer's line break makes no line of its own
      out.linesIterator.toList.take(3).map(_.trim.takeWhile(_ != ':')) shouldBe
        List("Connected Peers", "p1", "Not Connected Yet (being dialled or in the handshake)")
      out should (include("client Geth/v1 Ignore").and(include("inbound, handshaked")).and(include("head 77")))
      HiddenText.noneIn(out)
      // the list stands without the details
      val bare = call(c.deps(peers = manager), "mcp_peer_list")
      bare should (include("Connected Peers: 1 (0 outbound, 1 inbound)").and(not).include("client"))
    }
  }
