package com.chipprbots.ethereum.nodebuilder

import java.nio.file.Files
import java.nio.file.Path

import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.WriteBackDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateImportIncomplete
import com.chipprbots.ethereum.jsonrpc.conformance.RpcCompatNode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.FenceSignal
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.InstanceConfig

/** B-620: the offline chain tool (`fukuii <network> export|import`) leaves the way a running node does not. On v0.13.30
  * the JVM hook ran `StdNode`'s full stop after an export: B-426 had moved the hook to `shutdownOnExit`, which
  * `ChainToolNode` did not override, and ran it once the tool had closed the database: the export took 123 s to exit,
  * with ERRORs from discovery on the closed RocksDB. Each exit path is driven here as production drives it: none may
  * run StdNode's own stop. And a StdNode spawns the peer manager and the discovery manager as it is constructed; the
  * tool's are inert stand-ins.
  */
class ChainToolExitSpec extends AnyFlatSpec with Matchers:

  private def deleteTree(dir: Path): Unit =
    val walk = Files.walk(dir)
    try walk.iterator.asScala.toSeq.reverse.foreach(p => Files.deleteIfExists(p))
    finally walk.close()

  /** The production tool node, observed: whether [[StdNode]]'s own stop ran (its "discovery runtime" step calls
    * `shutdownDiscoveryIoRuntime`, and nothing of the tool's does).
    */
  final private class ObservedToolNode(config: InstanceConfig, lowSpace: FenceState = FenceState.Never)
      extends ChainTool.ChainToolNode(config, lowSpace):
    @volatile var fullNodeStopRan = false
    override def shutdownDiscoveryIoRuntime(timeout: FiniteDuration): Unit = fullNodeStopRan = true

  /** Whether an actor lives at /user/`name` of the node's actor system. */
  private def lives(node: ObservedToolNode, name: String): Boolean =
    Try(Await.result(node.classicSystem.actorSelection(s"/user/$name").resolveOne(3.seconds), 5.seconds)).isSuccess

  private def withToolNode(name: String, overrides: String = "", lowSpace: FenceState = FenceState.Never)(
      check: ObservedToolNode => Unit
  ): Unit =
    val dir = Files.createTempDirectory(s"chain-tool-$name")
    val config = ConfigFactory
      .parseString(overrides)
      .withFallback(ConfigFactory.load().getConfig("fukuii"))
      .withValue("datadir", ConfigValueFactory.fromAnyRef(dir.toString))
      .withValue("db.rocksdb.path", ConfigValueFactory.fromAnyRef(dir.resolve("rocksdb").toString))
      .withValue("node-key-file", ConfigValueFactory.fromAnyRef(dir.resolve("node.key").toString))
    val node = new ObservedToolNode(new InstanceConfig(config), lowSpace)
    try check(node)
    finally
      node.close()
      deleteTree(dir)

  private def assertClosedByTheTool(node: ObservedToolNode): Unit =
    node.fullNodeStopRan shouldBe false
    node.classicSystem.whenTerminated.isCompleted shouldBe true
    // the database is closed: RocksDB refuses a read on a closed handle
    an[Exception] should be thrownBy node.storagesInstance.storages.appStateStorage.getBestBlockNumber()

  "The chain tool's node" should "hold no discovery manager and only an inert peer manager" taggedAs
    UnitTest in {
      withToolNode("actors") { node =>
        // StdNode's strict blockchainHost has run, and reached the peer manager: the tool's is the inert one
        lives(node, "blockchain-host") shouldBe true
        lives(node, "peer-manager") shouldBe false
        lives(node, ChainTool.ChainToolNode.NoPeerManager) shouldBe true
        // and the inert peer manager asks for no discovery manager, so none exists, real or inert (v0.13.30 built the
        // real one here, which read the known nodes and logged the DNS trees it would resolve)
        lives(node, "peer-discovery-manager-typed") shouldBe false
        lives(node, ChainTool.ChainToolNode.NoDiscovery) shouldBe false
      }
    }

  it should "buffer an import's writes, and flush them when it closes the database (B-1128)" taggedAs UnitTest in {
    withToolNode("write-back") { node =>
      val source = node.storagesInstance.dataSource
      source shouldBe a[WriteBackDataSource]
      val appState = node.storagesInstance.storages.appStateStorage
      val rocks = WriteBackDataSource.rocksDb(source).get
      val _ = an[Exception] should be thrownBy WriteBackDataSource.buffered(source) {
        appState.markRefCountsExact().commit()
        appState.hasRefCountsExact() shouldBe true
        new AppStateStorage(rocks).hasRefCountsExact() shouldBe false
        node.shutdown()
        appState.markRefCountsExact().commit() // closed: refused, not buffered
      }
    }
  }

  it should "leave through the JVM shutdown hook without running the node's stop" taggedAs UnitTest in {
    withToolNode("hook") { node =>
      // the hook production registers for every node builder, run as the JVM runs it at sys.exit
      ShutdownHooks.hookThread(node, weakly = false).run()
      assertClosedByTheTool(node)
    }
  }

  it should "leave through shutdown, and then the JVM hook, without running the node's stop" taggedAs UnitTest in {
    withToolNode("shutdown") { node =>
      // ChainTool.withNode's finally, then the hook at sys.exit: the second close is a no-op
      node.shutdown()
      ShutdownHooks.hookThread(node, weakly = false).run()
      assertClosedByTheTool(node)
    }
  }

  it should "leave through the store-failure exit without running the node's stop, and say it closed cleanly" taggedAs
    UnitTest in {
      withToolNode("store-failure") { node =>
        node.stopForExit() shouldBe true
        assertClosedByTheTool(node)
      }
    }

  "The chain tool" should "find the state layout guard's refusal through the exceptions that wrap it (spec 018 C8a)" taggedAs
    UnitTest in {
      val refusal = new com.chipprbots.ethereum.db.storage.StateLayoutGuard.Refused("written by an earlier layout")
      ChainTool.layoutRefusal(refusal) shouldBe Some(refusal)
      ChainTool.layoutRefusal(
        new RuntimeException("building the node", new IllegalStateException("init", refusal))
      ) shouldBe
        Some(refusal)
      ChainTool.layoutRefusal(new RuntimeException("something else")) shouldBe None
    }

  // B-1145: which records an import leaves out, and what a node says of a datadir whose import did not finish

  private val TwentyKept = "state.path-live = true, pruning.history = 16, state.retention { max-blocks = 20, " +
    "without-finality = 20, finality-margin = 4 }"

  private def withFixture(check: String => Unit): Unit =
    val dir = Files.createTempDirectory("chain-tool-file")
    try
      val file = dir.resolve("chain.rlp")
      val in = getClass.getClassLoader.getResourceAsStream(RpcCompatNode.Resources + "chain.rlp")
      try Files.copy(in, file): Unit
      finally in.close()
      check(file.toString)
    finally deleteTree(dir)

  "The import command" should "write changeset records from the retention floor of its files' last block on (B-1145)" taggedAs
    UnitTest in withFixture { file =>
      withToolNode("records-from", s"pruning.mode = basic, $TwentyKept") { node =>
        ChainTool.recordsNeededFrom(node, Seq(file)) shouldBe Some(BigInt(41))
        // the end is not known: every record is written
        ChainTool.recordsNeededFrom(node, Seq(file, s"$file.absent")) shouldBe None
      }
      withToolNode("records-off", s"pruning.mode = basic, $TwentyKept, state.import.skip-changeset-records = false") {
        ChainTool.recordsNeededFrom(_, Seq(file)) shouldBe None
      }
      // an archive by its own number of blocks (T357), which is more than this chain has
      withToolNode("records-archive", s"pruning.mode = archive, $TwentyKept") {
        ChainTool.recordsNeededFrom(_, Seq(file)) shouldBe Some(BigInt(0))
      }
    }

  it should "stop before its next block when the disk is nearly full (B-1358)" taggedAs UnitTest in withFixture {
    file =>
      val lowSpace = new FenceSignal
      lowSpace.raise(): Unit
      withToolNode("low-space", lowSpace = lowSpace) { node =>
        given com.chipprbots.ethereum.utils.BlockchainConfig = node.blockchainConfig
        node.genesisDataLoader.loadGenesisData()
        node.chainImporter.importChainFileStrict(file) match
          case Left(failure) => failure.fenced shouldBe true
          case Right(done)   => fail(s"imported: $done")
        node.storagesInstance.storages.appStateStorage.getBestBlockNumber() shouldBe BigInt(0)
      }
  }

  it should "say so when it added no block to a datadir whose import is unfinished (B-1145)" taggedAs UnitTest in {
    ChainTool.addedNothing(headBefore = 30, head = 30, unfinished = true).get should
      (include("added no block").and(include("end at or below block 30")))
    ChainTool.addedNothing(headBefore = 30, head = 31, unfinished = true) shouldBe None
    ChainTool.addedNothing(headBefore = 30, head = 30, unfinished = false) shouldBe None
  }

  "A node" should "refuse to start on a datadir whose import did not finish, unless it is told to (B-1145)" taggedAs
    UnitTest in {
      def unfinished(node: ObservedToolNode): Unit =
        node.storagesInstance.storages.appStateStorage.put(StateImportIncomplete.Key, "v1:41").commit()
      withToolNode("unfinished", s"pruning.mode = basic, $TwentyKept") { node =>
        noException should be thrownBy node.refuseAnUnfinishedImport()
        unfinished(node)
        val refused = the[EngineApiStartupRefusal] thrownBy node.refuseAnUnfinishedImport()
        refused.getMessage should startWith("Refusing to start: An offline chain import")
      }
      withToolNode("accepted", s"pruning.mode = basic, $TwentyKept, state.import.accept-incomplete = true") { node =>
        unfinished(node)
        noException should be thrownBy node.refuseAnUnfinishedImport()
      }
    }

  "The chain tool" should "say at WARN what an import that did not finish leaves, on its way out (B-1145)" taggedAs
    UnitTest in {
      def warnedAt(name: String)(before: ObservedToolNode => Unit): Seq[String] =
        val logged = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
        val logger = org.slf4j.LoggerFactory
          .getLogger(classOf[ObservedToolNode])
          .asInstanceOf[ch.qos.logback.classic.Logger]
        withToolNode(name, s"pruning.mode = basic, $TwentyKept") { node =>
          before(node)
          logged.start()
          logger.addAppender(logged)
          val levelBefore = logger.getLevel
          logger.setLevel(ch.qos.logback.classic.Level.WARN)
          // the JVM hook, as an interrupt runs it
          try ShutdownHooks.hookThread(node, weakly = false).run()
          finally
            logger.setLevel(levelBefore)
            val _ = logger.detachAppender(logged)
          assertClosedByTheTool(node)
        }
        logged.list.asScala.toSeq
          .filter(_.getLevel == ch.qos.logback.classic.Level.WARN)
          .map(_.getFormattedMessage)
          .filter(_.contains("did not finish"))
      warnedAt("warns")(
        _.storagesInstance.storages.appStateStorage.put(StateImportIncomplete.Key, "v1:41").commit()
      ) should have size 1
      warnedAt("quiet")(_ => ()) shouldBe Nil
    }
