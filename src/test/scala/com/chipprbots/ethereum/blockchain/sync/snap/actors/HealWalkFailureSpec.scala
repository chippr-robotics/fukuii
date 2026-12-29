package com.chipprbots.ethereum.blockchain.sync.snap.actors

import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.actors.TrieNodeHealingCoordinator.*
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.testing.Tags.*

/** S-1: what the end of a frontier walk that throws does. The walk's flags are reset, so the dead-pulse watchdog, the
  * completion check or the next re-peg starts another, and healing never gives up on it: a give-up would hand off
  * lazily, over positions no walk verified (review beacon W1). The hash scheme gave up after three failures over an
  * hour; that went with it (spec 018 C8a).
  */
class HealWalkFailureSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers:

  private val Root = kec256(ByteString("s1-heal-walk-root"))
  private val boom = new IllegalStateException("s1: the walk threw")

  // Drops every task: the walk and flush Futures some arms launch never run.
  private val neverRuns: ExecutionContext = new ExecutionContext:
    def execute(runnable: Runnable): Unit = ()
    def reportFailure(cause: Throwable): Unit = ()

  final private case class Harness(
      impl: TrieNodeHealingCoordinatorImpl,
      kit: BehaviorTestKit[Command],
      controller: TestInbox[SNAPSyncController.Command]
  )

  private def harness(): Harness =
    val controller = TestInbox[SNAPSyncController.Command]()
    val npm = TestInbox[NetworkPeerManagerActor.Command]()
    var captured: TrieNodeHealingCoordinatorImpl = null
    val behavior = Behaviors.setup[Command] { ctx =>
      Behaviors.withTimers { timers =>
        captured = new TrieNodeHealingCoordinatorImpl(
          ctx,
          timers,
          initialStateRoot = Root,
          networkPeerManager = npm.ref,
          requestTracker = new SNAPRequestTracker()(using system.classicSystem.scheduler),
          batchSize = 16,
          snapSyncController = controller.ref,
          concurrency = 4,
          stateIngest = HealingTrieFixtures.healingIngest(),
          healingWriterEcOverride = Some(neverRuns),
          healingReaderEcOverride = Some(neverRuns)
        )
        captured.start()
      }
    }
    val kit = BehaviorTestKit(behavior) // runs the setup, which builds `captured`
    Harness(captured, kit, controller)

  /** Walk `walk` of this incarnation, as the launcher sets it up, ends with `cause`. */
  private def walkFails(h: Harness, walk: Long, cause: Option[Throwable] = Some(boom)): Unit =
    h.impl.currentWalk = Some(walk)
    h.impl.verificationBFSRunning = true
    h.kit.run(FrontierWalkFailed(walk, cause))

  private def handOffs(h: Harness): Int =
    h.controller.receiveAll().count(_ == SNAPSyncController.StateHealingAbandoned)

  "The healing coordinator" should "take the end of a cancelled walk, and nothing from a walk a replaced incarnation launched (S-1)" taggedAs UnitTest in {
    val h = harness()
    (1L to 3L).foreach(walk => walkFails(h, walk, cause = None))
    handOffs(h) shouldBe 0
    h.impl.verificationBFSRunning shouldBe false

    h.impl.currentWalk = Some(10L)
    h.impl.verificationBFSRunning = true
    (1 to 3).foreach(_ => h.kit.run(FrontierWalkFailed(99L, Some(boom))))
    handOffs(h) shouldBe 0
    h.impl.verificationBFSRunning shouldBe true // the replaced walk's end changes nothing here
  }

  it should "never give up on walks that keep failing: a hand-off would be over positions no walk verified (S-1, review beacon W1)" taggedAs UnitTest in {
    val h = harness()
    (1L to 5L).foreach(walk => walkFails(h, walk))
    handOffs(h) shouldBe 0
    h.impl.verificationBFSRunning shouldBe false
  }

  // Spec 018 C8a review: never given up on, but heard. A metric counts the failures in a row, and from the third one an
  // ERROR says how many walks failed, over how long and why; a walk that ends starts the count again.
  it should "count the failures in a row (the metric's value), say them at ERROR past the threshold, and reset when a walk ends" taggedAs UnitTest in {
    val h = harness()
    (1L to 2L).foreach(walk => walkFails(h, walk))
    h.impl.consecutiveWalkFailures shouldBe 2
    walkFails(h, 3L)
    h.impl.consecutiveWalkFailures shouldBe 3
    val errors = h.kit.logEntries().filter(_.level == org.slf4j.event.Level.ERROR).map(_.message)
    errors should have size 1
    errors.head should startWith("[HEAL-BFS] 3 walks failed over 0 min: IllegalStateException: s1: the walk threw")
    withClue("rate-limited: a fourth failure inside the interval logs no second ERROR: ") {
      walkFails(h, 4L)
      h.kit.logEntries().count(_.level == org.slf4j.event.Level.ERROR) shouldBe 1
    }
    handOffs(h) shouldBe 0

    h.impl.currentWalk = Some(5L)
    h.impl.verificationBFSRunning = true
    h.kit.run(VerificationBFSComplete(Root, 0L, 5L))
    h.impl.consecutiveWalkFailures shouldBe 0
  }
