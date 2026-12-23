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
import com.chipprbots.ethereum.testing.Tags.*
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
  final private class ObservedToolNode(config: InstanceConfig) extends ChainTool.ChainToolNode(config):
    @volatile var fullNodeStopRan = false
    override def shutdownDiscoveryIoRuntime(timeout: FiniteDuration): Unit = fullNodeStopRan = true

  /** Whether an actor lives at /user/`name` of the node's actor system. */
  private def lives(node: ObservedToolNode, name: String): Boolean =
    Try(Await.result(node.classicSystem.actorSelection(s"/user/$name").resolveOne(3.seconds), 5.seconds)).isSuccess

  private def withToolNode(name: String)(check: ObservedToolNode => Unit): Unit =
    val dir = Files.createTempDirectory(s"chain-tool-$name")
    val config = ConfigFactory
      .load()
      .getConfig("fukuii")
      .withValue("datadir", ConfigValueFactory.fromAnyRef(dir.toString))
      .withValue("db.rocksdb.path", ConfigValueFactory.fromAnyRef(dir.resolve("rocksdb").toString))
      .withValue("node-key-file", ConfigValueFactory.fromAnyRef(dir.resolve("node.key").toString))
    val node = new ObservedToolNode(new InstanceConfig(config))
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
