package com.chipprbots.ethereum.stratum

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 023 S5b-2 (B-828, forge): the record of the stratum server that `stopStratumServer`, `closeStratumServer` and
  * `restartStratumServer` read. A stop that overruns clears the record and fails loudly, so the unfence starts a new
  * server; once the shutdown has closed it, no server is recorded again and its threads are shut down.
  */
class StratumServerSlotSpec extends AnyFlatSpec with Matchers:

  // a server is its stop's outcome
  private def slot = new StratumServerSlot[Future[Unit]](identity)

  private def pools(): Seq[ExecutorService] =
    Seq(Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor())

  "A stratum server slot" should "clear the record and shut the threads where the stop overruns, and fail" taggedAs UnitTest in {
    val s = slot
    val threads = pools()
    var before, after = 0
    s.record(Promise[Unit]().future, threads) // a stop that never ends
    s.running shouldBe true
    a[TimeoutException] should be thrownBy s.stop(10.millis)(() => before += 1, () => after += 1)
    s.running shouldBe false
    threads.forall(_.isShutdown) shouldBe true
    (before, after) shouldBe (1, 1)
    // a new server can be recorded: the unfence starts one
    s.record(Future.unit, pools())
    s.running shouldBe true
    s.stop(1.second)(() => (), () => ()) shouldBe true
  }

  it should "clear the record and shut the threads where the stop throws" taggedAs UnitTest in {
    val s = new StratumServerSlot[Unit](_ => throw new IllegalStateException("unbind failed"))
    val threads = pools()
    s.record((), threads)
    an[IllegalStateException] should be thrownBy s.stop(1.second)(() => (), () => ())
    s.running shouldBe false
    threads.forall(_.isShutdown) shouldBe true
  }

  it should "stop nothing where no server is recorded" taggedAs UnitTest in {
    var called = false
    slot.stop(1.second)(() => called = true, () => called = true) shouldBe false
    called shouldBe false
  }

  it should "refuse a second record, shutting its threads, and keep the first" taggedAs UnitTest in {
    val s = slot
    val first = pools()
    s.record(Future.unit, first)
    val second = pools()
    an[IllegalStateException] should be thrownBy s.record(Future.unit, second)
    second.forall(_.isShutdown) shouldBe true
    first.exists(_.isShutdown) shouldBe false
    s.stop(1.second)(() => (), () => ())
    first.forall(_.isShutdown) shouldBe true
  }

  it should "stop the server at the shutdown, and refuse any start after it" taggedAs UnitTest in {
    val s = slot
    val threads = pools()
    s.record(Future.unit, threads)
    s.close(1.second)(() => (), () => ()) shouldBe true
    s.running shouldBe false
    s.isClosed shouldBe true
    threads.forall(_.isShutdown) shouldBe true

    // a restore after the shutdown fails at once, and a server built meanwhile is refused with its threads shut down
    a[StratumServerSlot.Closed] should be thrownBy s.ensureOpen()
    val late = pools()
    a[StratumServerSlot.Closed] should be thrownBy s.record(Future.unit, late)
    late.forall(_.isShutdown) shouldBe true
    s.running shouldBe false
  }

  "Marking a server serving" should "run only for the server recorded, never after a stop took it (B-897)" taggedAs UnitTest in {
    val s = slot
    val first = Future.unit
    val other = Future.successful(())
    var serving = false
    s.whileCurrent(first) { serving = true } shouldBe false
    serving shouldBe false
    s.record(first, pools())
    s.isCurrent(first) shouldBe true
    s.isCurrent(other) shouldBe false
    s.whileCurrent(other) { serving = true } shouldBe false
    serving shouldBe false
    s.whileCurrent(first) { serving = true } shouldBe true
    serving shouldBe true
    // the stop's before clears it; a mark that comes after the stop took the record does not run
    s.stop(1.second)(() => serving = false, () => ()) shouldBe true
    s.whileCurrent(first) { serving = true } shouldBe false
    serving shouldBe false
    s.isCurrent(first) shouldBe false
  }
