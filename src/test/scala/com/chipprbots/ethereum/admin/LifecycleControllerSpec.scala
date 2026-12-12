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

/** Spec 023 T012 and T069: the transition table of data-model §2, the in-flight count, the drainable hooks, the
  * timeout, and (S5b-4, B-824) the fence and the unfence over recording fakes of the node's steps: their order, fail
  * closed, retries, the marker. No test sleeps: a wait is ended by the call that releases it, or by a timeout nothing
  * can release.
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

  // ---- S5b-4 (B-824): fence and unfence over recording fakes ----

  /** The node's steps, recorded in the order they are called; a step named in `failing` fails (once, or until it is
    * taken out), and `marker` is the datadir's `fleet.fenced`.
    */
  private class Recording extends FenceSteps:
    val calls = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val failing = new java.util.concurrent.ConcurrentHashMap[String, Throwable]()
    val marker = new java.util.concurrent.atomic.AtomicBoolean(false)
    @volatile var busyNow: Option[String] = None
    def order: List[String] = calls.toArray.toList.map(_.toString)
    private def step(name: String)(effect: => Unit = ()): IO[Unit] =
      IO.defer {
        calls.add(name)
        Option(failing.get(name)).fold(IO(effect))(IO.raiseError)
      }
    def busy: IO[Option[String]] = IO(busyNow)
    def raiseGates: IO[Unit] = step("gates")()
    def closeEngineApi(deadline: FiniteDuration): IO[Unit] = step("engine close")()
    def refuseRecoveries: IO[Unit] = step("recovery refuse")()
    def pauseSync(deadline: FiniteDuration): IO[Unit] = step("pause")()
    def drainRecoveries(deadline: FiniteDuration): IO[Unit] = step("recovery drain")()
    def insertBarrier(deadline: FiniteDuration): IO[Unit] = step("barrier")()
    def writeMarker: IO[Unit] = step("marker write")(marker.set(true))
    def clearMarker: IO[Unit] = step("marker clear")(marker.set(false))
    def bindEngineApi: IO[Unit] = step("engine bind")()
    def liftGates: IO[Unit] = step("gates lifted")()
    def reopenRecoveries: IO[Unit] = step("recovery reopen")()
    def resumeSync(deadline: FiniteDuration): IO[Unit] = step("resume")()
    def restoreProduction: IO[Unit] = step("mining restore")()

  private def fenceable(fakes: Recording, hookName: String): Fenceable = new Fenceable:
    def name: String = hookName
    def onFence: IO[Unit] = IO.defer {
      fakes.calls.add(s"$hookName onFence")
      Option(fakes.failing.get(s"$hookName onFence")).fold(IO.unit)(IO.raiseError)
    }
    def onUnfence: IO[Unit] = IO.defer {
      fakes.calls.add(s"$hookName onUnfence")
      Option(fakes.failing.get(s"$hookName onUnfence")).fold(IO.unit)(IO.raiseError)
    }

  private def wired(role: Role = Role.Ingest): (LifecycleController, Recording) =
    val fakes = new Recording
    (new LifecycleController(role, pollEvery = 1.millis, steps = () => fakes), fakes)

  private val FenceOrder = List(
    "gates",
    "engine close",
    "recovery refuse",
    "pause",
    "recovery drain",
    "barrier",
    "exporter onFence",
    "marker write"
  )

  private val UnfenceOrder = List(
    "recovery drain",
    "marker clear",
    "engine bind",
    "gates lifted",
    "recovery reopen",
    "resume",
    "mining restore",
    "exporter onUnfence"
  )

  "fence" should "run steps 1 to 8 in the contract's order, and end Fenced with the marker written" taggedAs UnitTest in {
    val (c, fakes) = wired()
    c.registerFenceable(fenceable(fakes, "exporter"))
    run(c.fence(1.second)) shouldBe Right(Fenced)
    fakes.order shouldBe FenceOrder
    fakes.marker.get() shouldBe true
    c.state shouldBe Fenced
    // reads are served while fenced
    c.accepting shouldBe true
  }

  it should "be Fenced from its first step, before the others have run" taggedAs UnitTest in {
    val c0 = new java.util.concurrent.atomic.AtomicReference[LifecycleController]()
    val seen = new java.util.concurrent.atomic.AtomicReference[LifecycleState]()
    val fakes = new Recording:
      override def raiseGates: IO[Unit] = IO(seen.set(c0.get().state))
    val c = new LifecycleController(Role.Ingest, pollEvery = 1.millis, steps = () => fakes)
    c0.set(c)
    run(c.fence(1.second)) shouldBe Right(Fenced)
    seen.get() shouldBe Fenced
  }

  it should "refuse every role but ingest, changing nothing" taggedAs UnitTest in {
    Role.values.toSeq.filter(_ != Role.Ingest).foreach { role =>
      val (c, fakes) = wired(role)
      run(c.fence(1.second)) shouldBe Left(NotSupportedByRole(role, Fence))
      run(c.unfence(1.second)) shouldBe Left(NotSupportedByRole(role, Unfence))
      c.state shouldBe Running
      fakes.order shouldBe Nil
    }
  }

  it should "refuse from Stopping, and be refused by an unwired controller with nothing changed" taggedAs UnitTest in {
    val (c, fakes) = wired()
    c.stop()
    run(c.fence(1.second)) shouldBe Left(InvalidTransition(Stopping, Fence))
    fakes.order shouldBe Nil
    val unwired = controller()
    run(unwired.fence(1.second)) shouldBe a[Left[?, ?]]
    unwired.state shouldBe Running
  }

  it should "answer Busy before any step when work that cannot stop is under way" taggedAs UnitTest in {
    val (c, fakes) = wired()
    fakes.busyNow = Some("a checkpoint import is running")
    run(c.fence(1.second)) shouldBe Left(Busy("a checkpoint import is running"))
    c.state shouldBe Running
    fakes.order shouldBe Nil
    fakes.marker.get() shouldBe false
  }

  it should "fail closed at each step: Fenced, marker unwritten, the step named; a retry completes" taggedAs UnitTest in {
    val failingAt = FenceOrder.filterNot(_ == "marker write")
    failingAt.foreach { failing =>
      val (c, fakes) = wired()
      c.registerFenceable(fenceable(fakes, "exporter"))
      val boom = new IllegalStateException(s"$failing broke")
      fakes.failing.put(failing, boom)
      val answer = run(c.fence(1.second))
      answer.left.toOption.collect { case HookFailed(_, cause) => cause } shouldBe Some(boom)
      c.state shouldBe Fenced
      fakes.marker.get() shouldBe false
      fakes.order.last shouldBe failing
      fakes.order shouldBe FenceOrder.takeWhile(_ != failing) :+ failing
      // the retry runs the steps again (each is idempotent) and completes
      fakes.failing.clear()
      fakes.calls.clear()
      run(c.fence(1.second)) shouldBe Right(Fenced)
      fakes.order shouldBe FenceOrder
      fakes.marker.get() shouldBe true
    }
  }

  it should "map a step's timeout to Timeout (504), Fenced and marker unwritten" taggedAs UnitTest in {
    val (c, fakes) = wired()
    fakes.failing.put("pause", new java.util.concurrent.TimeoutException("no Paused"))
    run(c.fence(1.second)) shouldBe Left(Timeout)
    c.state shouldBe Fenced
    fakes.marker.get() shouldBe false
  }

  it should "answer Timeout when a step ignores its bound" taggedAs UnitTest in {
    val fakes = new Recording:
      override def pauseSync(deadline: FiniteDuration): IO[Unit] = IO.never
    val c = new LifecycleController(Role.Ingest, pollEvery = 1.millis, steps = () => fakes)
    run(c.fence(50.millis)) shouldBe Left(Timeout)
    c.state shouldBe Fenced
    fakes.marker.get() shouldBe false
  }

  it should "be idempotent from Fenced, and fence from Draining (which keeps refusing new work)" taggedAs
    UnitTest in {
      val (c, fakes) = wired()
      run(c.fence(1.second)) shouldBe Right(Fenced)
      run(c.fence(1.second)) shouldBe Right(Fenced)
      fakes.order shouldBe FenceOrder.filterNot(_.startsWith("exporter")) ++
        FenceOrder.filterNot(_.startsWith("exporter"))
      val (draining, _) = wired()
      draining.beginDrain() shouldBe Right(Draining)
      run(draining.fence(1.second)) shouldBe Right(Fenced)
      draining.accepting shouldBe false
    }

  "unfence" should "run in the contract's order, clear the marker before the bind, and end Running" taggedAs
    UnitTest in {
      val (c, fakes) = wired()
      c.registerFenceable(fenceable(fakes, "exporter"))
      run(c.fence(1.second)) shouldBe Right(Fenced)
      fakes.calls.clear()
      run(c.unfence(1.second)) shouldBe Right(Running)
      fakes.order shouldBe UnfenceOrder
      fakes.order.indexOf("marker clear") should be < fakes.order.indexOf("engine bind")
      fakes.marker.get() shouldBe false
      c.state shouldBe Running
    }

  // what the roll-back of an unfence runs when the unfence stopped at the step of `UnfenceOrder` at `at` (that step
  // included): the fence's order, each part only where the step that opened it was reached, the marker always last
  private def rollBackOf(at: Int): List[String] =
    if at == 0 then Nil
    else
      List(
        Option.when(at >= 3)("gates"),
        Option.when(at >= 2)("engine close"),
        Option.when(at >= 4)("recovery refuse"),
        Option.when(at >= 5)("pause"),
        Option.when(at >= 4)("recovery drain"),
        Option.when(at >= 7)("exporter onFence"),
        Some("marker write")
      ).flatten

  it should "write the marker back when the Engine API does not bind, stay Fenced, and start over" taggedAs
    UnitTest in {
      val (c, fakes) = wired()
      run(c.fence(1.second)) shouldBe Right(Fenced)
      fakes.calls.clear()
      val boom = new IllegalStateException("port taken")
      fakes.failing.put("engine bind", boom)
      run(c.unfence(1.second)) shouldBe Left(HookFailed("Engine API bind", boom))
      fakes.order shouldBe List("recovery drain", "marker clear", "engine bind", "engine close", "marker write")
      fakes.marker.get() shouldBe true
      c.state shouldBe Fenced
      fakes.failing.clear()
      fakes.calls.clear()
      run(c.unfence(1.second)) shouldBe Right(Running)
      fakes.order shouldBe UnfenceOrder.filterNot(_.startsWith("exporter"))
      fakes.marker.get() shouldBe false
    }

  it should "roll back to fully fenced at each step that fails, and start over on the retry" taggedAs UnitTest in {
    UnfenceOrder.zipWithIndex.foreach { case (failing, at) =>
      val (c, fakes) = wired()
      c.registerFenceable(fenceable(fakes, "exporter"))
      run(c.fence(1.second)) shouldBe Right(Fenced)
      fakes.calls.clear()
      val boom = new IllegalStateException(s"$failing broke")
      fakes.failing.put(failing, boom)
      val answer = run(c.unfence(1.second))
      withClue(s"failing at $failing: ") {
        answer.left.toOption.collect { case HookFailed(_, cause) => cause } shouldBe Some(boom)
        c.state shouldBe Fenced
        fakes.marker.get() shouldBe true
        fakes.order shouldBe UnfenceOrder.take(at + 1) ++ rollBackOf(at)
      }
      // the next unfence starts over, and completes
      fakes.failing.clear()
      fakes.calls.clear()
      run(c.unfence(1.second)) shouldBe Right(Running)
      fakes.order shouldBe UnfenceOrder
      fakes.marker.get() shouldBe false
    }
  }

  it should "roll back on the bound's own timeout too, the marker written back" taggedAs UnitTest in {
    val fakes = new Recording:
      override def resumeSync(deadline: FiniteDuration): IO[Unit] = IO(calls.add("resume")) >> IO.never
    val c = new LifecycleController(Role.Ingest, pollEvery = 1.millis, steps = () => fakes)
    run(c.fence(1.second)) shouldBe Right(Fenced)
    fakes.calls.clear()
    run(c.unfence(50.millis)) shouldBe Left(Timeout)
    c.state shouldBe Fenced
    fakes.marker.get() shouldBe true
    fakes.order shouldBe UnfenceOrder.take(6) ++ rollBackOf(5)
  }

  it should "write the marker back even where a part of the roll-back fails" taggedAs UnitTest in {
    val (c, fakes) = wired()
    run(c.fence(1.second)) shouldBe Right(Fenced)
    fakes.calls.clear()
    fakes.failing.put("recovery reopen", new IllegalStateException("a recovery is listed"))
    fakes.failing.put("engine close", new IllegalStateException("close failed"))
    run(c.unfence(1.second)) shouldBe a[Left[?, ?]]
    c.state shouldBe Fenced
    fakes.marker.get() shouldBe true
    fakes.order shouldBe UnfenceOrder.take(5) ++ rollBackOf(4)
  }

  it should "refuse from Running, and once a drain was asked of a fenced node" taggedAs UnitTest in {
    val (c, fakes) = wired()
    run(c.unfence(1.second)) shouldBe Left(InvalidTransition(Running, Unfence))
    run(c.fence(1.second)) shouldBe Right(Fenced)
    c.beginDrain() shouldBe Right(Fenced)
    fakes.calls.clear()
    run(c.unfence(1.second)) shouldBe Left(InvalidTransition(Draining, Unfence))
    fakes.order shouldBe Nil
    c.state shouldBe Fenced
  }

  "a fenced start" should "be Fenced at once, and its unfence run every unfence step" taggedAs UnitTest in {
    val (c, fakes) = wired()
    c.startFenced() shouldBe Fenced
    c.accepting shouldBe true
    run(c.unfence(1.second)) shouldBe Right(Running)
    fakes.order shouldBe UnfenceOrder.filterNot(_.startsWith("exporter"))
  }

  it should "not fence a role other than ingest" taggedAs UnitTest in {
    controller(Role.Replica).startFenced() shouldBe Running
  }

  "a drain of a fenced node" should "stay Fenced, refuse new work, and wait only for the requests in flight" taggedAs
    UnitTest in {
      val (c, _) = wired()
      c.startFenced()
      c.enter() shouldBe true
      c.beginDrain() shouldBe Right(Fenced)
      // from here new reads are refused, so the count can reach zero (the S5a carry-over)
      c.enter() shouldBe false
      val drained = c.awaitDrained(1.minute).unsafeToFuture()
      c.exit()
      Await.result(drained, 10.seconds) shouldBe Right(())
      c.state shouldBe Fenced
      c.accepting shouldBe false
    }
