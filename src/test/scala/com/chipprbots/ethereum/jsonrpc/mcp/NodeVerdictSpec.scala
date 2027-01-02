package com.chipprbots.ethereum.jsonrpc.mcp

import java.net.InetSocketAddress
import java.nio.file.Files

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.ArchiveHolds
import com.chipprbots.ethereum.blockchain.sync.EscalationGuard
import com.chipprbots.ethereum.blockchain.sync.EscalationHandler
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ArchiveHold
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.jsonrpc.mcp.NodeVerdict.Listening
import com.chipprbots.ethereum.jsonrpc.mcp.NodeVerdict.LogLines
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.ServerStatus

/** The verdict of `mcp_node_status`, and the facts beside it (B-1279). */
class NodeVerdictSpec extends AnyFlatSpec with Matchers:

  private val good = NodeVerdict(
    sync = Some(Status.SyncDone),
    headAge = Some(300),
    behind = Some(10),
    peers = Some(20),
    minPeers = Some(20),
    freeDisk = Some(20L << 30),
    listening = Some(Listening.Reachable),
    lines = Some(LogLines(0, 0, None))
  )

  "The verdict" should "be healthy at each threshold, and state them" taggedAs (UnitTest, RPCTest) in {
    good.problems shouldBe empty
    good.notes shouldBe empty
    good.text should startWith("  Verdict: healthy\n")
    for measure <- Seq(
        "older than 300 s",
        "more than 10 blocks",
        "fewer than 3 peers",
        "minimum (20)",
        "less than 20.0 GiB",
        "a node that does not listen for peers"
      )
    do good.text should include(measure)
  }

  it should "name what is past a threshold" taggedAs (UnitTest, RPCTest) in {
    val bad = good.copy(
      headAge = Some(301),
      behind = Some(11),
      peers = Some(2),
      freeDisk = Some((20L << 30) - 1),
      listening = Some(Listening.Unreachable("127.0.0.1:30303", "which means this host alone")),
      lines = Some(LogLines(1, 2, Some("ERROR")))
    )
    bad.problems.size shouldBe 5
    bad.text should startWith("  Verdict: needs attention (5)\n    - the best block is 301 s old")
    bad.text should include("peers connected: 2, and it takes at least 3 to judge the head")
    bad.text should include("- 1 distinct ERROR lines in the last hour")
    bad.text should include("logs at level ERROR only, so few warnings are ever logged")
    // what a healthy node answers while it imports the block after its head
    good.copy(sync = Some(Status.NotSyncing)).headline shouldBe "healthy"
    good.copy(peers = Some(0)).problems shouldBe List("no peer is connected")
    good.copy(sync = Some(Status.Stopped("disk full"))).problems.head should include("until a restart: disk full")
  }

  it should "call a node at home healthy, and note what is usual there" taggedAs (UnitTest, RPCTest) in {
    val home = good.copy(
      peers = Some(3),
      listening = Some(Listening.Unreachable("127.0.0.1:30303", "which means this host alone")),
      lines = Some(LogLines(0, 2, None))
    )
    home.problems shouldBe empty
    home.text should startWith("  Verdict: healthy\n  Checked For: ")
    home.notes.head shouldBe "3 peers are connected, fewer than the configured minimum of 20"
    home.notes(1) should include(
      "the address 127.0.0.1:30303, which means this host alone: hosts on the internet cannot dial it"
    )
    home.notes(2) should include("2 distinct WARN lines in the last hour")
    home.text should include("differ only in their numbers count once")
    good.copy(listening = Some(Listening.No)).headline shouldBe "healthy"
  }

  it should "not call a syncing node late, nor healthy" taggedAs (UnitTest, RPCTest) in {
    val syncing = good.copy(
      sync = Some(Status.Syncing(0, Status.Progress(1, 100), None)),
      headAge = Some(9999),
      behind = Some(9999)
    )
    syncing.problems shouldBe empty
    syncing.headline shouldBe "syncing, nothing wrong seen"
    syncing.copy(peers = Some(0)).headline shouldBe "needs attention (1), and still syncing"
  }

  it should "never take what it could not read for good" taggedAs (UnitTest, RPCTest) in {
    val blind = NodeVerdict(None, None, None, None, None, None, None, None)
    blind.headline shouldBe "nothing wrong seen, but not everything could be checked"
    blind.unknown.size shouldBe 7
    good.copy(freeDisk = None).text should include("Not Checked: disk space")
  }

  it should "take the median of the peers' heads, not the highest claim" taggedAs (UnitTest, RPCTest) in {
    NodeVerdict.behind(100, Nil) shouldBe None
    NodeVerdict.behind(100, Seq(101, 102, 999999)) shouldBe Some(BigInt(2))
    NodeVerdict.behind(100, Seq(50, 60)) shouldBe Some(BigInt(0))
  }

  "A hold" should "be judged by whether it is on, not by the lines of its beginning" taggedAs (UnitTest, RPCTest) in {
    val said = good.copy(lines = Some(LogLines(2, 0, None, cannotFollow = 2)))
    val over = said.copy(archive = Some(ArchiveFacts(None)))
    over.headline shouldBe "healthy"
    over.notes.head should include("that has ended, no hold is on now")
    // an error of another kind still counts
    over.copy(lines = Some(LogLines(3, 0, None, cannotFollow = 2))).problems.head should startWith("1 distinct ERROR")
    val why = "this archive waits for its operator since 2026-12-30T20:42:48Z: refused at block 8891"
    val on = said.copy(sync = Some(Status.Stopped(why)), archive = Some(ArchiveFacts(Some(why))))
    on.problems shouldBe List(s"a hold is on, and no work is done on the chain: $why")
    // on a node that is no archive nothing records whether it lasts
    said.problems.head should include("Of them 2 say that the node cannot follow its chain: whether that lasts is not")
  }

  "A log line" should "be known for one of a chain the node cannot follow" taggedAs (UnitTest, RPCTest) in {
    val why = "the heavier branch from 20 cannot be reached"
    val request = EscalationWatch.Request(EscalationKind.Unreachable, Some(ByteString(1)), None, why)

    /** The errors of an archive that is refused its chain, over the storage `app`. */
    def ofHold(app: AppStateStorage): List[String] =
      val errors = List.newBuilder[String]
      val chain = new ArchiveHolds.Chain:
        def headNumber(): BigInt = 0
        def hashAt(number: BigInt): Option[ByteString] = None
        def headWeight(): Option[BigInt] = None
      new ArchiveHolds(
        app,
        None,
        _ => None,
        () => 1L,
        errors += _,
        _ => (),
        _ => (),
        () => true,
        chain,
        512,
        false,
        1000L
      )
        .onVerdict(request) shouldBe false
      errors.result()
    val unwritable = new AppStateStorage(EphemDataSource()):
      override def putArchiveHold(hold: ArchiveHold): DataSourceBatchUpdate = throw new IllegalStateException("full")
    ofHold(new AppStateStorage(EphemDataSource())).map(RecentLogs.cannotFollow) shouldBe List(true)
    // that the record was not written is no more than a fault beside it
    ofHold(unwritable).map(RecentLogs.cannotFollow) shouldBe List(false, true)
    val escalation = List.newBuilder[String]
    new EscalationHandler(
      new EscalationGuard(1000L, () => throw new IllegalStateException("not a record"), () => Set.empty),
      _ => None,
      () => (),
      escalation += _,
      _ => ()
    ).onRequest(request, 1L): Unit
    escalation.result().map(RecentLogs.cannotFollow) shouldBe List(true)
  }

  "The address for peers" should "be told apart from the one the socket is bound to" taggedAs (UnitTest, RPCTest) in {
    def network(bind: String, told: InetSocketAddress) =
      PeerNetwork(Some(ServerStatus.Listening(told)), None, None, Some(new InetSocketAddress(bind, 30303)))
    val home = network("::", new InetSocketAddress("127.0.0.1", 30303))
    home.lines.mkString("\n") shouldBe
      "Listening for Peers: on [::]:30303 (all addresses)\n" +
      "Address Told to Peers: 127.0.0.1:30303 (which means this host alone: hosts on the internet cannot dial it)"
    home.verdict shouldBe Some(Listening.Unreachable("127.0.0.1:30303", "which means this host alone"))
    val open = network("0.0.0.0", new InetSocketAddress("8.8.8.8", 30303))
    open.bound shouldBe Some("0.0.0.0:30303")
    open.verdict shouldBe Some(Listening.Reachable)
    network("0.0.0.0", new InetSocketAddress("192.168.1.5", 30303)).verdict shouldBe
      Some(Listening.Unreachable("192.168.1.5:30303", "which is of the local network"))
    def told(address: String) = network("0.0.0.0", new InetSocketAddress(address, 1)).verdict
    val shared = "which an internet provider shares among its customers"
    told("100.64.0.1") shouldBe Some(Listening.Unreachable("100.64.0.1:1", shared))
    told("100.127.255.255") shouldBe Some(Listening.Unreachable("100.127.255.255:1", shared))
    for reachable <- Seq("100.63.255.255", "100.128.0.0", "2001:db8::1") do
      told(reachable) shouldBe Some(Listening.Reachable)
    for local <- Seq("fc00::1", "fdff::1", "fe80::1") do
      told(local) shouldBe Some(Listening.Unreachable(s"[$local]:1", "which is of the local network"))
    PeerNetwork.show(new InetSocketAddress("2001:db8::1", 1)) shouldBe "[2001:db8::1]:1"
    PeerNetwork(Some(ServerStatus.NotListening), None, None).verdict shouldBe Some(Listening.No)
    PeerNetwork(None, None, None).verdict shouldBe None
  }

  it should "not tell another host where the sockets are bound" taggedAs (UnitTest, RPCTest) in {
    val bound = ServerStatus.Listening(new InetSocketAddress("10.1.2.3", 30305))
    val told = ServerStatus.Listening(new InetSocketAddress("8.8.8.8", 30303))
    val network =
      PeerNetwork(Some(told), Some(bound), None, Some(new InetSocketAddress("10.1.2.3", 30303)), remote = true)
    (network.bound, network.discoveryBound) shouldBe (None, None)
    network.copy(remote = false).discoveryBound shouldBe Some("10.1.2.3:30305")
    val lines = network.lines.mkString("\n")
    (lines should not).include("10.1.2.3")
    lines should (include("Address Told to Peers: 8.8.8.8:30303").and(include("Discovery: on")))
  }

  "The process's facts" should "be read from the system's own files" taggedAs (UnitTest, RPCTest) in {
    val proc = Files.createTempDirectory("mcp-proc")
    Files.createDirectories(proc.resolve("self")): Unit
    McpNodeFacts.memoryOf(proc).unsafeRunSync() shouldBe MemoryFacts(None, None, None)
    Files.writeString(proc.resolve("self").resolve("status"), "Name:\tjava\nVmRSS:\t    2048 kB\nThreads:\t9\n"): Unit
    Files.writeString(proc.resolve("meminfo"), "MemTotal:       16384 kB\nMemAvailable:   4096 kB\n"): Unit
    McpNodeFacts.memoryOf(proc).unsafeRunSync() shouldBe
      MemoryFacts(Some(2048L * 1024), Some(16384L * 1024), Some(4096L * 1024))
  }

  they should "count the DAG files, and nothing else beside them" taggedAs (UnitTest, RPCTest) in {
    val dir = Files.createTempDirectory("mcp-dag")
    Files.write(dir.resolve("full-R23-00"), new Array[Byte](10)): Unit
    Files.write(dir.resolve("full-R23-01"), new Array[Byte](5)): Unit
    Files.write(dir.resolve("other"), new Array[Byte](99)): Unit
    McpNodeFacts.dagFilesOf(Seq(dir, dir, dir.resolve("absent"))).unsafeRunSync() shouldBe Some(DagFiles(2, 15))
  }

  "A DAG's size" should "differ between two epochs" taggedAs (UnitTest, RPCTest) in {
    // the sizes of epochs 0 and 1
    (Show.dag(1073739904L), Show.dag(1082130304L)) shouldBe ("1024 MiB", "1032 MiB")
  }
