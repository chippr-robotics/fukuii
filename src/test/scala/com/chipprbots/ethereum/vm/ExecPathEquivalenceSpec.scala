package com.chipprbots.ethereum.vm

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

import com.typesafe.scalalogging
import org.json4s.JsonAST.JNothing
import org.json4s.JsonAST.JValue
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.ExecPathCorpus.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** B-1167: `VM.exec` has two loops, one for a frame nothing watches and one that tells the tracers and the logs of
  * every step. They must reach the same state, or a traced execution would not be the one a block import runs.
  *
  * Each program runs, on every ETC era and on ETH Cancun, Osaka and Amsterdam (where its opcodes exist), three ways:
  *   - unwatched: no tracer, so every frame is in the unwatched loop;
  *   - VM tracer: a no-op tracer on the VM, so every frame is in the watched loop;
  *   - environment tracer: a no-op tracer in the top frame's `ExecEnv` only. A child frame's context does not carry it,
  *     so a watched frame calls unwatched ones.
  *
  * Compared: every field of the final `ProgramState` but `vm` and `env` (by reflection over the case class, so a field
  * added later is compared too), the whole `ProgramResult` of `run`, and on Amsterdam the `BlockAccessRecorder`.
  *
  * Which loop a frame took is read from the VM's logger. The unwatched loop asks it for its level once per frame, the
  * watched loop once per executed instruction, so the number of questions is known exactly for each way.
  *
  * The chains and the programs are in [[ExecPathCorpus]]. Both loops call the same `OpCode.execute`, so this spec
  * cannot see a defect in an instruction; [[StepDigestGoldenSpec]] can.
  */
// scalastyle:off magic.number
class ExecPathEquivalenceSpec extends AnyFlatSpec with Matchers:
  // ── Which loop ran ───────────────────────────────────────────────────────────────────────────────────────────────

  /** A no-op tracer that counts: it changes nothing and keeps no state. */
  final private class CountingTracer extends ExecutionTracer:
    var steps: Int = 0
    var topSteps: Int = 0
    var undefined: Int = 0
    var frames: Int = 0
    private def entered(state: ProgramState[?, ?]): Unit =
      // a frame's first instruction, and no later one: gas has been spent by the time a program jumps back to 0
      if state.pc == 0 && state.gas == state.env.startGas then frames += 1
    override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
        opCode: OpCode,
        state: ProgramState[W, S]
    ): Unit = entered(state)
    override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
        opCode: OpCode,
        prevState: ProgramState[W, S],
        nextState: ProgramState[W, S]
    ): Unit =
      steps += 1
      if prevState.env.callDepth == 0 then topSteps += 1
    override def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](
        code: Byte,
        state: ProgramState[W, S]
    ): Unit =
      entered(state)
      undefined += 1
    override def getResult: JValue = JNothing

  /** An SLF4J logger that logs nothing, counts how often it is asked whether TRACE is on, and says yes to the first
    * `traceFor` questions.
    */
  final private class LevelProbe(traceFor: Int) extends InvocationHandler:
    val asked: AtomicInteger = new AtomicInteger(0)
    override def invoke(proxy: Object, method: Method, args: Array[Object]): Object =
      if method.getName == "isTraceEnabled" then java.lang.Boolean.valueOf(asked.incrementAndGet() <= traceFor)
      else if method.getReturnType == java.lang.Boolean.TYPE then java.lang.Boolean.FALSE
      else if method.getReturnType == classOf[String] then "ExecPathEquivalenceSpec"
      else null // scalastyle:ignore null
    val logger: scalalogging.Logger = scalalogging.Logger(
      Proxy
        .newProxyInstance(getClass.getClassLoader, Array[Class[?]](classOf[org.slf4j.Logger]), this)
        .asInstanceOf[org.slf4j.Logger]
    )

  final private class ProbedVM(tracer: Option[ExecutionTracer], probe: LevelProbe)
      extends VM[MockWorldState, MockStorage](tracer):
    override protected val log: scalalogging.Logger = probe.logger

  // ── Running a case ───────────────────────────────────────────────────────────────────────────────────────────────

  private enum Way:
    case Unwatched, VmTracer, EnvTracer

  /** One execution: what it returned, what its tracer and its logger counted, what it recorded. */
  final private case class Ran[A](
      value: A,
      tracer: CountingTracer,
      asked: Int,
      recorder: Option[BlockAccessRecorder]
  )

  private def ran[A](c: Chain, p: Case, way: Way, traceFor: Int = 0, stateGas: BigInt = DefaultStateGas)(
      body: (ProbedVM, PC) => A
  ): Ran[A] =
    val tracer = new CountingTracer
    val probe = new LevelProbe(traceFor)
    val recorder = Option.when(c.config.amsterdamEnabled)(new BlockAccessRecorder)
    val vm = new ProbedVM(Option.when(way == Way.VmTracer)(tracer), probe)
    val context = contextOf(c, p, stateGas, Option.when(way == Way.EnvTracer)(tracer), recorder)
    val value = body(vm, context)
    Ran(value, tracer, probe.asked.get, recorder)

  private def viaExec(vm: ProbedVM, context: PC): PS = finalState(vm, context)

  private def viaRun(vm: ProbedVM, context: PC): PR = vm.run(context)

  private val ByConstruction = Set("vm", "env")

  private def assertSameFields(actual: Product, expected: Product, except: Set[String] = Set.empty): Unit =
    actual.productArity shouldBe expected.productArity
    for
      ((name, a), e) <- actual.productElementNames.zip(actual.productIterator).zip(expected.productIterator)
      if !except.contains(name)
    do withClue(s"$name: ")(a shouldBe e)

  private def assertSameRecord(actual: Ran[?], expected: Ran[?]): Unit =
    withClue("block access record: ") {
      actual.recorder.map(_.addresses.toSet) shouldBe expected.recorder.map(_.addresses.toSet)
      actual.recorder.map(_.slots.view.mapValues(_.toSet).toMap) shouldBe
        expected.recorder.map(_.slots.view.mapValues(_.toSet).toMap)
    }

  /** Runs `body` the three ways and checks that each took the loop it is named for: `own` is how often the entry point
    * itself asks the logger for its level.
    */
  private def threeWays[A](c: Chain, p: Case, own: Int)(body: (ProbedVM, PC) => A): (Ran[A], Seq[(Way, Ran[A])]) =
    val unwatched = ran(c, p, Way.Unwatched)(body)
    val vmTraced = ran(c, p, Way.VmTracer)(body)
    val envTraced = ran(c, p, Way.EnvTracer)(body)
    val all = vmTraced.tracer
    val top = envTraced.tracer
    withClue("the loops taken: ") {
      all.steps + all.undefined should be > 0
      top.steps + top.undefined should be > 0
      all.frames should be > 0
      // once per frame: every frame was in the unwatched loop
      unwatched.asked - own shouldBe all.frames
      // once per executed instruction, and never by the guard, which stops at the tracer
      vmTraced.asked - own shouldBe all.steps
      // the top frame was watched, its child frames were not
      top.steps shouldBe all.topSteps
      top.frames shouldBe 1
      envTraced.asked - own shouldBe top.steps + (all.frames - 1)
    }
    (unwatched, Seq(Way.VmTracer -> vmTraced, Way.EnvTracer -> envTraced))

  private def forCases(cases: Seq[Case])(body: (Chain, Case) => Unit): Unit =
    for
      p <- cases
      c <- chains if p.runsOn(c)
    do withClue(s"${p.name}, $c: ")(body(c, p))

  // ── The tests ────────────────────────────────────────────────────────────────────────────────────────────────────

  for (group, cases) <- groups do
    s"The two loops of VM.exec, on $group" should "reach the same final state" taggedAs (UnitTest, VMTest) in {
      forCases(cases) { (c, p) =>
        val (unwatched, watched) = threeWays(c, p, own = 0)(viaExec)
        unwatched.value.halted shouldBe true
        p.expect(unwatched.value)
        for (way, traced) <- watched do
          withClue(s"$way: ") {
            assertSameFields(traced.value, unwatched.value, ByConstruction)
            assertSameRecord(traced, unwatched)
          }
      }
    }

    it should "give the same result through VM.run" taggedAs (UnitTest, VMTest) in {
      forCases(cases) { (c, p) =>
        // `runTopLevel` logs the transaction at TRACE: one question of its own
        val (unwatched, watched) = threeWays(c, p, own = 1)(viaRun)
        for (way, traced) <- watched do
          withClue(s"$way: ") {
            assertSameFields(traced.value, unwatched.value)
            traced.value shouldBe unwatched.value
            assertSameRecord(traced, unwatched)
          }
      }
    }

  "A frame whose TRACE log is turned off while it runs" should "go on in the unwatched loop to the same state" taggedAs (
    UnitTest,
    VMTest
  ) in {
    forCases(groups.flatMap(_._2)) { (c, p) =>
      val unwatched = ran(c, p, Way.Unwatched)(viaExec)
      // a frame watched for its log asks twice a step: the guard, then the log line
      for steps <- Seq(1, 3, 8) do
        withClue(s"TRACE on for $steps steps: ") {
          val switched = ran(c, p, Way.Unwatched, traceFor = 2 * steps)(viaExec)
          // the loop has one long frame: `steps` watched steps, then the guard's last question
          if p == basics.head then switched.asked shouldBe 2 * steps + 1
          assertSameFields(switched.value, unwatched.value, ByConstruction)
          assertSameRecord(switched, unwatched)
        }
    }
  }

  "The cases" should "cover every chain, and skip a program only where its opcodes do not exist" taggedAs (
    UnitTest,
    VMTest
  ) in {
    chains should have size 13
    chains.count(_.config.amsterdamEnabled) shouldBe 1
    chains.filter(_.config.eip7702Enabled).map(_.name) shouldBe
      Seq(EtcForkMatrix.BastionZero.toString, "ETH Osaka", "ETH Amsterdam (Sepolia)")
    for c <- chains do withClue(s"$c: ")(c.config.opCodeFor(Undefined.toByte) shouldBe None)
    val names = groups.flatMap(_._2).map(_.name)
    names.distinct shouldBe names
    val pairs = groups.map { case (group, cases) => group -> cases.map(p => chains.count(p.runsOn)).sum }
    // pinned, so that a row no longer run on a chain is a failure and not a silence
    names should have size 55
    pairs.map(_._2) shouldBe Seq(206, 233, 24, 63, 4)
    // the comparison leaves out these two fields and no other
    val amsterdam = chains.last
    val state = ran(amsterdam, basics.head, Way.Unwatched)(viaExec).value
    state.productElementNames.toSet should contain allElementsOf ByConstruction
    // the Amsterdam rows do charge state gas and do record
    val store = ran(amsterdam, calls.head, Way.Unwatched)(viaExec)
    store.value.evmStateGasUsed should be > BigInt(0)
    store.recorder.map(_.isEmpty) shouldBe Some(false)
    // the shortfall rows halt for state gas alone: on the same execution gas, a larger reservoir lets each one finish
    for p <- shortfalls do
      withClue(s"${p.name}, with state gas to spare: ") {
        val funded = ran(amsterdam, p, Way.Unwatched, stateGas = 1_000_000)(viaExec).value
        funded.error shouldBe None
        funded.evmStateGasUsed should be >= AmsterdamGas.GasNewAccount
        funded.stateGasFromGasLeft shouldBe BigInt(0)
      }
  }
