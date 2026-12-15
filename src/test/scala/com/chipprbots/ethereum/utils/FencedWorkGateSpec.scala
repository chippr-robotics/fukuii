package com.chipprbots.ethereum.utils

import java.util.concurrent.TimeoutException

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-876: the gate the fence drains before its barrier, around test mode's block imports. */
class FencedWorkGateSpec extends AnyFlatSpec with Matchers:

  "FencedWorkGate" should "refuse work while the fence is up, and run none of it" taggedAs UnitTest in {
    val fence = new FenceSignal
    val gate = new FencedWorkGate(fence)
    var ran = false
    fence.raise()
    gate.guarded("refused")(IO { ran = true; "ran" }).unsafeRunSync() shouldBe "refused"
    ran shouldBe false
    gate.running shouldBe 0
    fence.lower()
    gate.guarded("refused")(IO("ran")).unsafeRunSync() shouldBe "ran"
  }

  it should "drain only once the work admitted before the fence has ended" taggedAs UnitTest in {
    val fence = new FenceSignal
    val gate = new FencedWorkGate(fence)
    val program =
      for
        started <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        work <- gate.guarded("refused")(started.complete(()) >> release.get.as("done")).start
        _ <- started.get
        _ <- IO(fence.raise())
        // admitted before the fence: still counted, and the drain waits for it
        _ <- IO(gate.running shouldBe 1)
        drain <- gate.drain(10.seconds).start
        // refused now, and not counted
        late <- gate.guarded("refused")(IO("ran"))
        _ <- IO(late shouldBe "refused")
        _ <- release.complete(())
        _ <- drain.joinWithNever
        answer <- work.joinWithNever
      yield (answer, gate.running)
    program.unsafeRunSync() shouldBe ("done", 0)
  }

  it should "fail its drain with a timeout while the work outlasts the bound" taggedAs UnitTest in {
    val gate = new FencedWorkGate(new FenceSignal)
    val program =
      for
        started <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        work <- gate.guarded("refused")(started.complete(()) >> release.get).start
        _ <- started.get
        drained <- gate.drain(50.millis).attempt
        _ <- release.complete(())
        _ <- work.joinWithNever
      yield drained
    program.unsafeRunSync().left.toOption.get shouldBe a[TimeoutException]
  }

  it should "count work out however it ends: an error, or a cancel" taggedAs UnitTest in {
    val gate = new FencedWorkGate(new FenceSignal)
    gate.guarded(())(IO.raiseError(new RuntimeException("boom"))).attempt.unsafeRunSync().isLeft shouldBe true
    gate.running shouldBe 0
    val program =
      for
        started <- Deferred[IO, Unit]
        work <- gate.guarded(())(started.complete(()) >> IO.never[Unit]).start
        _ <- started.get
        _ <- work.cancel
        _ <- gate.drain(1.second)
      yield gate.running
    program.unsafeRunSync() shouldBe 0
  }

  it should "drain at once when nothing runs" taggedAs UnitTest in {
    FencedWorkGate.never.drain(1.millis).unsafeRunSync()
    new FencedWorkGate(new FenceSignal).drain(1.millis).unsafeRunSync()
  }
