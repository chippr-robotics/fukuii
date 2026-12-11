package com.chipprbots.ethereum.admin

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.admin.LifecycleError.*
import com.chipprbots.ethereum.admin.LifecycleSignal.*
import com.chipprbots.ethereum.admin.LifecycleState.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Role

/** Spec 023 T012 and T069 as far as S5a carries them: the transition table of data-model §2 for `drain` and `stop` (and
  * the table's `fence`/`unfence` rows, which S5b wires), the in-flight count, the drainable hooks, and the timeout. No
  * test sleeps: a wait is ended by the call that releases it, or by a timeout nothing can release.
  */
class LifecycleControllerSpec extends AnyFlatSpec with Matchers:

  private given IORuntime = IORuntime.global

  private def controller(role: Role = Role.Ingest) = new LifecycleController(role, pollEvery = 1.millis)
  private def run[A](io: IO[A]): A = io.unsafeRunSync()

  private def hook(hookName: String, onDrainIO: IO[Unit]): Drainable = new Drainable:
    def name: String = hookName
    def onDrain: IO[Unit] = onDrainIO

  "the transition table" should "carry drain: Running and Draining to Draining, Fenced stays, Stopping refuses" taggedAs
    UnitTest in {
      val next = LifecycleController.next(Role.Ingest, _, Drain)
      next(Running) shouldBe Right(Draining)
      next(Draining) shouldBe Right(Draining)
      next(Fenced) shouldBe Right(Fenced)
      next(Stopping) shouldBe Left(InvalidTransition(Stopping, Drain))
    }

  it should "carry stop from every state" taggedAs UnitTest in {
    LifecycleState.values.foreach { from =>
      Role.values.foreach(role => LifecycleController.next(role, from, Stop) shouldBe Right(Stopping))
    }
  }

  it should "carry fence and unfence on ingest" taggedAs UnitTest in {
    val fence = LifecycleController.next(Role.Ingest, _, Fence)
    fence(Running) shouldBe Right(Fenced)
    fence(Draining) shouldBe Right(Fenced)
    fence(Fenced) shouldBe Right(Fenced)
    fence(Stopping) shouldBe Left(InvalidTransition(Stopping, Fence))
    val unfence = LifecycleController.next(Role.Ingest, _, Unfence)
    unfence(Fenced) shouldBe Right(Running)
    List(Running, Draining, Stopping).foreach(from => unfence(from) shouldBe Left(InvalidTransition(from, Unfence)))
  }

  it should "refuse fence and unfence on every role but ingest, whatever the state" taggedAs UnitTest in {
    for
      role <- Role.values.toSeq if role != Role.Ingest
      from <- LifecycleState.values.toSeq
      signal <- Seq(Fence, Unfence)
    do LifecycleController.next(role, from, signal) shouldBe Left(NotSupportedByRole(role, signal))
  }

  "the controller" should "start Running, take work, and count it" taggedAs UnitTest in {
    val c = controller()
    c.state shouldBe Running
    c.accepting shouldBe true
    c.enter() shouldBe true
    c.enter() shouldBe true
    c.inFlight shouldBe 2
    c.exit()
    c.inFlight shouldBe 1
    c.exit()
    c.inFlight shouldBe 0
  }

  it should "refuse new work once it drains or stops, and count a refusal as nothing" taggedAs UnitTest in {
    val c = controller()
    c.enter() shouldBe true
    c.beginDrain() shouldBe Right(Draining)
    c.accepting shouldBe false
    c.enter() shouldBe false
    c.inFlight shouldBe 1
    c.stop() shouldBe Stopping
    c.enter() shouldBe false
    c.inFlight shouldBe 1
  }

  it should "move to Draining on drain, and again from Draining" taggedAs UnitTest in {
    val c = controller()
    run(c.drain(1.second)) shouldBe Right(Draining)
    c.state shouldBe Draining
    run(c.drain(1.second)) shouldBe Right(Draining)
    c.state shouldBe Draining
  }

  it should "refuse drain from Stopping with InvalidTransition and change nothing" taggedAs UnitTest in {
    val c = controller()
    c.stop() shouldBe Stopping
    run(c.drain(1.second)) shouldBe Left(InvalidTransition(Stopping, Drain))
    c.beginDrain() shouldBe Left(InvalidTransition(Stopping, Drain))
    c.state shouldBe Stopping
  }

  it should "stop from Running and from Draining, and again" taggedAs UnitTest in {
    val running = controller()
    running.stop() shouldBe Stopping
    running.stop() shouldBe Stopping
    val draining = controller()
    draining.beginDrain()
    draining.stop() shouldBe Stopping
    draining.state shouldBe Stopping
  }

  it should "refuse to wait for a drain that has not begun" taggedAs UnitTest in {
    run(controller().awaitDrained(1.second)) shouldBe Left(InvalidTransition(Running, Drain))
  }

  it should "wait for the requests in flight, and finish when the last is answered" taggedAs UnitTest in {
    val c = controller()
    c.enter() shouldBe true
    c.enter() shouldBe true
    val drained = c.drain(1.minute).unsafeToFuture()
    c.exit()
    c.exit()
    Await.result(drained, 10.seconds) shouldBe Right(Draining)
    c.inFlight shouldBe 0
  }

  it should "return Timeout, not throw, when a request outlasts the bound, and keep refusing work" taggedAs UnitTest in {
    val c = controller()
    c.enter() shouldBe true
    run(c.drain(50.millis)) shouldBe Left(Timeout)
    c.state shouldBe Draining
    c.inFlight shouldBe 1
    c.accepting shouldBe false
  }

  it should "return Timeout for a stop's drain that a request outlasts, too" taggedAs UnitTest in {
    val c = controller()
    c.enter() shouldBe true
    c.stop()
    run(c.awaitDrained(50.millis)) shouldBe Left(Timeout)
  }

  it should "run the drainable hooks in registration order, once" taggedAs UnitTest in {
    val c = controller()
    val order = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    c.registerDrainable(hook("first", IO(order.add("first")).void))
    c.registerDrainable(hook("second", IO(order.add("second")).void))
    c.registerDrainable(hook("third", IO(order.add("third")).void))
    run(c.drain(1.second)) shouldBe Right(Draining)
    run(c.drain(1.second)) shouldBe Right(Draining)
    order.toArray.toList shouldBe List("first", "second", "third")
  }

  it should "stop at a failing hook: later hooks do not run, the failure is returned, the state stays Draining" taggedAs
    UnitTest in {
      val c = controller()
      val ran = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val boom = new IllegalStateException("boom")
      c.registerDrainable(hook("first", IO(ran.add("first")).void))
      c.registerDrainable(hook("broken", IO.raiseError(boom)))
      c.registerDrainable(hook("never", IO(ran.add("never")).void))
      run(c.drain(1.second)) shouldBe Left(HookFailed("broken", boom))
      ran.toArray.toList shouldBe List("first")
      c.state shouldBe Draining
      c.accepting shouldBe false
    }

  it should "start a drain in the background once, and run its hooks" taggedAs UnitTest in {
    val c = controller()
    val ran = new java.util.concurrent.atomic.AtomicInteger(0)
    val done = scala.concurrent.Promise[Unit]()
    c.registerDrainable(hook("probe", IO { ran.incrementAndGet(); done.trySuccess(()): Unit }))
    c.startDrain(1.second) shouldBe Right(Draining)
    c.startDrain(1.second) shouldBe Right(Draining)
    Await.result(done.future, 10.seconds)
    ran.get() shouldBe 1
  }

  "enter and drain" should "never admit a request after a drain reported idle, nor count below zero" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val c = controller()
    val admittedAfterIdle = new java.util.concurrent.atomic.AtomicInteger(0)
    val idle = new java.util.concurrent.atomic.AtomicBoolean(false)
    val workers = (1 to 8).map { _ =>
      new Thread(() =>
        var i = 0
        while i < 20000 do
          if c.enter() then
            if idle.get() then admittedAfterIdle.incrementAndGet(): Unit
            c.exit()
          i += 1
      )
    }
    workers.foreach(_.start())
    run(c.drain(10.seconds)) shouldBe Right(Draining)
    idle.set(true)
    workers.foreach(_.join())
    admittedAfterIdle.get() shouldBe 0
    c.inFlight shouldBe 0
    c.enter() shouldBe false
  }
