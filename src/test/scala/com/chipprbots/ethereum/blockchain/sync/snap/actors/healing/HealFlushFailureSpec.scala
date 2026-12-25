package com.chipprbots.ethereum.blockchain.sync.snap.actors.healing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.actors.HealingTrieFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.actors.PathHealPresenceFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.actors.PathHealPresenceFixtures.readAtPath
import com.chipprbots.ethereum.blockchain.sync.snap.actors.TrieNodeHealingCoordinator
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.testing.PeerTestHelpers
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** A data source whose next `failures` write batches throw before applying anything. */
final private class FailingWritesDataSource(failures: Int) extends EphemDataSource(Map.empty):
  val remaining: AtomicInteger = new AtomicInteger(failures)
  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
    if remaining.getAndDecrement() > 0 then throw new RuntimeException("injected write batch failure")
    super.update(dataSourceUpdates)

/** A data source whose write batches that put `key` in `namespace` throw, the first `failures` times; `failed` counts
  * them down.
  */
final private class FailingWritesOfDataSource(namespace: IndexedSeq[Byte], key: ByteString, failures: Int)
    extends EphemDataSource(Map.empty):
  val failed: CountDownLatch = new CountDownLatch(failures)
  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
    val puts = dataSourceUpdates
      .flatMap(HealRequestFixtures.Op.of)
      .exists(op => !op.delete && op.namespace == namespace && op.key == key)
    if failed.getCount > 0 && puts then
      failed.countDown()
      throw new RuntimeException("injected write batch failure")
    super.update(dataSourceUpdates)

/** Spec 022 slice 2, T018 (#1549 on the heal path, plan D3): a node write that throws loses nothing.
  *
  * The node write runs on the actor thread, so a throw once stopped the coordinator. (The hash scheme's asynchronous
  * flush, which lost its buffer on a throw, went with that scheme: spec 018 C8a.)
  *
  * Method: the coordinator tests heal a small trie (`PathHealPresenceFixtures.accountTrieOld`, eight nodes, an
  * extension included) through a real coordinator whose store throws on its first write; the oracle is that healing
  * still completes and every node ends up stored.
  */
class HealFlushFailureSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem
  implicit private val actorTestKit: ActorTestKit = testKit

  import HealRequestFixtures.*

  private def awaitHealingComplete(controller: TestProbe[SNAPSyncController.Command]): Unit =
    controller.fishForMessage(30.seconds) {
      case SNAPSyncController.StateHealingComplete => FishingOutcomes.complete
      case _                                       => FishingOutcomes.continueAndIgnore
    }

  private def heal(pns: PathNodeStorage): Unit =
    val trie = PathHealPresenceFixtures.accountTrieOld()
    val peer = new ScriptedPeer(testKit)
    peer.serveFrom.set(Some(trie.served))
    val pool = Executors.newSingleThreadExecutor()
    val controller = createTestProbe[SNAPSyncController.Command]()
    val coordinator = HealingTrieFixtures.spawnCoordinator(
      stateRoot = trie.root.hash,
      networkPeerManager = peer.ref,
      requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
      batchSize = 16,
      snapSyncController = controller.ref,
      healingWriterEcOverride = Some(ExecutionContext.fromExecutorService(pool)),
      pathNodeStorageOpt = Some(pns),
      movingRootDeltaHeal = true
    )
    peer.coordinator.set(coordinator)
    try
      coordinator ! TrieNodeHealingCoordinator.StartTrieNodeHealing(trie.root.hash)
      coordinator ! TrieNodeHealingCoordinator.HealingPeerAvailable(
        PeerTestHelpers.createTestPeer("flush-failure-peer", createTestProbe[Any]().ref.toClassic)
      )
      awaitHealingComplete(controller)
    finally
      testKit.stop(coordinator)
      testKit.stop(peer.ref)
      pool.shutdown()
      pool.awaitTermination(5, TimeUnit.SECONDS)

  "A healing coordinator" should "complete and place every node after a write batch throws (T018)" taggedAs UnitTest in {
    val trie = PathHealPresenceFixtures.accountTrieOld()
    val source = new FailingWritesDataSource(failures = 1)
    val pns = new PathNodeStorage(source)
    heal(pns)
    source.remaining.get() should be <= 0
    trie.nodes.foreach { n =>
      withClue(s"${n.label}: ") {
        readAtPath(pns, n).map(ByteString(_)) shouldBe Some(n.encoded)
      }
    }
  }

  // ---- spec 022 review hunter W1, eye F1: the last write fails, and nothing pending or in flight retries it --------

  /** Heal `accountTrieOld` with every node served at once, over a store whose writes of the root (the last commit,
    * which completes the trie) fail twice: once at the response that completes it, once at the completion check's
    * retry. Then nothing is pending or in flight; only the 2-minute pulse comes. It must retry the write.
    */
  private def lastWriteFailsTwice(): Unit =
    val trie = PathHealPresenceFixtures.accountTrieOld()
    val pathSource = new FailingWritesOfDataSource(
      HealRequestFixtures.AccountNs,
      HealRequestFixtures.accountKey(Array.empty),
      failures = 2
    )
    val pns = new PathNodeStorage(pathSource)
    val failed = pathSource.failed
    val peer = new ScriptedPeer(testKit)
    peer.serveFrom.set(Some(trie.served))
    val pool = Executors.newSingleThreadExecutor()
    val controller = createTestProbe[SNAPSyncController.Command]()
    val coordinator = HealingTrieFixtures.spawnCoordinator(
      stateRoot = trie.root.hash,
      networkPeerManager = peer.ref,
      requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
      batchSize = 16,
      snapSyncController = controller.ref,
      healingWriterEcOverride = Some(ExecutionContext.fromExecutorService(pool)),
      pathNodeStorageOpt = Some(pns),
      movingRootDeltaHeal = true
    )
    peer.coordinator.set(coordinator)
    try
      coordinator ! TrieNodeHealingCoordinator.StartTrieNodeHealing(trie.root.hash)
      coordinator ! TrieNodeHealingCoordinator.HealingPeerAvailable(
        PeerTestHelpers.createTestPeer("last-write-peer", createTestProbe[Any]().ref.toClassic)
      )
      failed.await(30, TimeUnit.SECONDS) shouldBe true
      // Both writes failed. The pulse is the only thing still to come.
      coordinator ! TrieNodeHealingCoordinator.HealingStagnationCheck
      awaitHealingComplete(controller)
      trie.nodes.foreach { n =>
        withClue(s"${n.label}: ") {
          readAtPath(pns, n).map(ByteString(_)) shouldBe Some(n.encoded)
        }
      }
    finally
      testKit.stop(coordinator)
      testKit.stop(peer.ref)
      pool.shutdown()
      pool.awaitTermination(5, TimeUnit.SECONDS)

  it should "retry a failed last write on the next pulse when nothing is pending or in flight (hunter W1)" taggedAs UnitTest in {
    lastWriteFailsTwice()
  }

  // ---- spec 022 review vault V6: a commit write that keeps failing is said to the controller -----------------------

  it should "abandon, loudly and never as a completion, after MaxConsecutiveCommitFailures commit writes in a row fail (vault V6)" taggedAs UnitTest in {
    val trie = PathHealPresenceFixtures.accountTrieOld()
    val source = new FailingWritesDataSource(failures = Int.MaxValue)
    val pns = new PathNodeStorage(source)
    val peer = new ScriptedPeer(testKit)
    peer.serveFrom.set(Some(trie.served))
    val controller = createTestProbe[SNAPSyncController.Command]()
    val coordinator = HealingTrieFixtures.spawnCoordinator(
      stateRoot = trie.root.hash,
      networkPeerManager = peer.ref,
      requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
      batchSize = 16,
      snapSyncController = controller.ref,
      healingWriterEcOverride = Some(new ManualExecutionContext),
      pathNodeStorageOpt = Some(pns),
      movingRootDeltaHeal = true
    )
    peer.coordinator.set(coordinator)
    coordinator ! TrieNodeHealingCoordinator.StartTrieNodeHealing(trie.root.hash)
    coordinator ! TrieNodeHealingCoordinator.HealingPeerAvailable(
      PeerTestHelpers.createTestPeer("commit-failing-peer", createTestProbe[Any]().ref.toClassic)
    )
    val deadline = 30.seconds.fromNow
    var abandoned = false
    while !abandoned do
      withClue("no abandonment within the deadline: ")(deadline.hasTimeLeft() shouldBe true)
      coordinator ! TrieNodeHealingCoordinator.HealingCheckCompletion // each retries the write
      try
        controller.receiveMessage(50.millis) match
          case SNAPSyncController.StateHealingAbandoned => abandoned = true
          case SNAPSyncController.StateHealingComplete  => fail("completed over writes that all failed")
          case _                                        => ()
      catch case _: AssertionError => ()
    testKit.stop(coordinator)
  }
