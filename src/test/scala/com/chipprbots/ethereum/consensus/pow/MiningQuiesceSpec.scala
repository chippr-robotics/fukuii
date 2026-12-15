package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.FenceSignal

/** Spec 023 S5b-2 (B-828, forge): the mining side of the fence. [[MiningQuiesce.quiesce]] runs only after the fence is
  * raised (the pending-source and import-sink refusals come first), records whether the miner was told to mine, stops
  * it, then stops the stratum server; [[MiningQuiesce.restore]] runs only after the fence is lowered, and starts again
  * only what ran. A fence retried records nothing new; a stratum server that cannot bind again is retried by the next
  * restore.
  */
class MiningQuiesceSpec extends AnyFlatSpec with Matchers:

  given IORuntime = IORuntime.global

  final private class Fixture(minerMining: Boolean, stratumServing: Boolean):
    val fence = new FenceSignal
    val calls = new ConcurrentLinkedQueue[String]()
    @volatile var mining: Boolean = minerMining
    @volatile var serving: Boolean = stratumServing
    @volatile var bindFails: Boolean = false
    @volatile var minerStopFails: Boolean = false
    @volatile var minerStartFails: Boolean = false
    @volatile var stratumStopTimesOut: Boolean = false
    // where set, the miner's stop or start says it was entered, then waits for the latch
    @volatile var stopHeld: Option[(CountDownLatch, CountDownLatch)] = None
    @volatile var startHeld: Option[(CountDownLatch, CountDownLatch)] = None

    private def hold(at: Option[(CountDownLatch, CountDownLatch)]): Unit =
      at.foreach { (entered, release) =>
        entered.countDown()
        release.await(10, TimeUnit.SECONDS): Unit
      }

    val miner: MiningQuiesce.Miner = new MiningQuiesce.Miner:
      def started: Boolean = mining
      def stop(): Unit =
        calls.add("miner.stop"): Unit
        hold(stopHeld)
        if minerStopFails then throw new IllegalStateException("the miner did not stop")
        mining = false
      def start(): Unit =
        calls.add("miner.start"): Unit
        hold(startHeld)
        if minerStartFails then throw new IllegalStateException("the miner did not start")
        mining = true

    val stratum: MiningQuiesce.Stratum = new MiningQuiesce.Stratum:
      def running: Boolean = serving
      def stop(): Unit =
        calls.add("stratum.stop"): Unit
        // as stopStratumServer: the record is cleared whatever the stop does, then a stop that overran throws
        serving = false
        if stratumStopTimesOut then throw new java.util.concurrent.TimeoutException("the listeners did not unbind")
      def restart(): IO[Unit] = IO {
        calls.add("stratum.restart"): Unit
        if bindFails then throw new java.net.BindException("Address already in use")
        serving = true
      }

    val quiesce = new MiningQuiesce(fence, Some(miner), Some(stratum))

    def log: List[String] = calls.asScala.toList

  "MiningQuiesce" should "refuse to quiesce before the fence is raised, and stop nothing" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    an[IllegalStateException] should be thrownBy f.quiesce.quiesce().unsafeRunSync()
    f.log shouldBe Nil
    f.mining shouldBe true
    f.serving shouldBe true
  }

  it should "stop the miner, then the stratum server, and start both again after the unfence" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(minerWasMining = true, stratumWasServing = true)
    f.log shouldBe List("miner.stop", "stratum.stop")

    // still fenced: nothing is started, a block sealed now would be refused
    an[IllegalStateException] should be thrownBy f.quiesce.restore().unsafeRunSync()
    f.log shouldBe List("miner.stop", "stratum.stop")

    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = true)
    f.log shouldBe List("miner.stop", "stratum.stop", "miner.start", "stratum.restart")
    f.mining shouldBe true
    f.serving shouldBe true
  }

  it should "start again only what ran at the fence" taggedAs UnitTest in {
    val f = new Fixture(minerMining = false, stratumServing = false)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(
      minerWasMining = false,
      stratumWasServing = false
    )
    // the stop is sent whatever was recorded (a start sent just before the fence is stopped too); a stratum server that
    // is not bound is not stopped
    f.log shouldBe List("miner.stop")
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
    f.log shouldBe List("miner.stop")
    f.mining shouldBe false
  }

  it should "keep what the first try of a fence recorded when the fence is retried" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    // the retry finds both stopped, by the first try: it must not record that they were not running
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(minerWasMining = true, stratumWasServing = true)
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = true)
    // a second restore has nothing left to start
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
  }

  it should "fail the restore where the stratum server cannot bind, and bind it on the next restore" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    f.fence.lower()
    f.bindFails = true
    a[java.net.BindException] should be thrownBy f.quiesce.restore().unsafeRunSync()
    f.mining shouldBe true // the miner was started before the bind was tried
    f.serving shouldBe false

    f.bindFails = false
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = true)
    f.log shouldBe List("miner.stop", "stratum.stop", "miner.start", "stratum.restart", "stratum.restart")
    f.serving shouldBe true
  }

  it should "do nothing where the node has no miner and no stratum" taggedAs UnitTest in {
    val fence = new FenceSignal
    val quiesce = new MiningQuiesce(fence, None, None)
    fence.raise()
    quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(minerWasMining = false, stratumWasServing = false)
    fence.lower()
    quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
  }

  it should "keep the miner's record where its stop throws, and stop and start it on the retries" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = false)
    f.fence.raise()
    f.minerStopFails = true
    an[IllegalStateException] should be thrownBy f.quiesce.quiesce().unsafeRunSync()
    // the retried fence finds the miner still started, and the first try's record says it was mining
    f.minerStopFails = false
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(
      minerWasMining = true,
      stratumWasServing = false
    )
    f.mining shouldBe false
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = false)
    f.mining shouldBe true
  }

  it should "keep the miner's record where its start throws, and start it on the next restore" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = false)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    f.fence.lower()
    f.minerStartFails = true
    an[IllegalStateException] should be thrownBy f.quiesce.restore().unsafeRunSync()
    f.mining shouldBe false
    f.minerStartFails = false
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = false)
    f.mining shouldBe true
    f.log shouldBe List("miner.stop", "miner.start", "miner.start")
    // started: nothing left to start
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
  }

  it should "fail the fence where the stratum stop overruns, and start a new server at the unfence" taggedAs UnitTest in {
    val f = new Fixture(minerMining = false, stratumServing = true)
    f.fence.raise()
    f.stratumStopTimesOut = true
    a[java.util.concurrent.TimeoutException] should be thrownBy f.quiesce.quiesce().unsafeRunSync()
    // the server is no longer recorded as running; the retried fence does not stop it again, and keeps "was serving"
    f.stratumStopTimesOut = false
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(
      minerWasMining = false,
      stratumWasServing = true
    )
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = true)
    f.log shouldBe List("miner.stop", "stratum.stop", "miner.stop", "stratum.restart")
    f.serving shouldBe true
  }

  it should "run an unfence that comes during a fence after it, and leave the miner mining" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = false)
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    f.stopHeld = Some(entered -> release)
    f.fence.raise()
    val fencing = f.quiesce.quiesce().unsafeToFuture()
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    // the quiesce holds the lock, inside the miner's stop; the fence is lowered and the restore asked for meanwhile
    f.fence.lower()
    val unfencing = f.quiesce.restore().unsafeToFuture()
    f.stopHeld = None
    release.countDown()
    Await.result(fencing, 10.seconds) shouldBe MiningQuiesce.Quiesced(minerWasMining = true, stratumWasServing = false)
    Await.result(unfencing, 10.seconds) shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = false)
    // the restore ran only after the stop returned: unserialised, its start would land before the stop's end, and the
    // miner would end stopped with nothing recorded to start it
    f.log shouldBe List("miner.stop", "miner.start")
    f.mining shouldBe true
  }

  it should "run a fence retried during an unfence after it, recording the miner the unfence started" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = false)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    f.fence.lower()
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    f.startHeld = Some(entered -> release)
    val unfencing = f.quiesce.restore().unsafeToFuture()
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    // the restore holds the lock, inside the miner's start; the fence is raised again and the quiesce asked for
    f.fence.raise()
    val fencing = f.quiesce.quiesce().unsafeToFuture()
    f.startHeld = None
    release.countDown()
    Await.result(unfencing, 10.seconds) shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = false)
    // the quiesce, once it holds the lock, sees the miner the restore started, and records it as mining
    Await.result(fencing, 10.seconds) shouldBe MiningQuiesce.Quiesced(minerWasMining = true, stratumWasServing = false)
    f.log shouldBe List("miner.stop", "miner.start", "miner.stop")
    f.mining shouldBe false
    // and the next unfence starts it
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = false)
    f.mining shouldBe true
  }

  it should "refuse a quiesce that waited for a restore once the fence is down" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = false)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    f.fence.lower()
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    f.startHeld = Some(entered -> release)
    val unfencing = f.quiesce.restore().unsafeToFuture()
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    // a fence raised and lowered again while the restore runs: the quiesce asked for then checks the fence in the lock
    f.fence.raise()
    val fencing = f.quiesce.quiesce().unsafeToFuture()
    f.fence.lower()
    f.startHeld = None
    release.countDown()
    Await.result(unfencing, 10.seconds)
    an[IllegalStateException] should be thrownBy Await.result(fencing, 10.seconds)
    f.log shouldBe List("miner.stop", "miner.start")
    f.mining shouldBe true
  }
