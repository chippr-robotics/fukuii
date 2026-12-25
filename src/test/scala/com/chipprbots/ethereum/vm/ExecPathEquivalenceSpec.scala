package com.chipprbots.ethereum.vm

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import com.typesafe.scalalogging
import org.json4s.JsonAST.JNothing
import org.json4s.JsonAST.JValue
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*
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
  */
// scalastyle:off magic.number
class ExecPathEquivalenceSpec extends AnyFlatSpec with Matchers:
  import PinHarness.{Caller, Owner}

  // ── Chains ───────────────────────────────────────────────────────────────────────────────────────────────────────

  final private case class Chain(name: String, config: EvmConfig, header: BlockHeader):
    def has(ops: OpCode*): Boolean = ops.forall(op => config.opCodeFor(op.code).contains(op))
    override def toString: String = name

  private val chains: Seq[Chain] =
    EtcForkMatrix.eras.map(e => Chain(e.toString, e.evmConfig, e.header)) ++ Seq(
      Chain("ETH Cancun", PinHarness.ethCancun._1, PinHarness.ethCancun._2),
      Chain("ETH Osaka", PinHarness.ethOsaka._1, PinHarness.ethOsaka._2),
      Chain("ETH Amsterdam (Sepolia)", PinHarness.sepoliaAmsterdam._1, PinHarness.sepoliaAmsterdam._2)
    )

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

  // ── Accounts ─────────────────────────────────────────────────────────────────────────────────────────────────────

  private def u(n: BigInt): UInt256 = UInt256(n)
  private def asm(code: Seq[ByteCode]): ByteString = Assembly(code*).code
  private def push(n: BigInt): Seq[ByteCode] = Seq(PUSH32, u(n).bytes)
  private def push(a: Address): Seq[ByteCode] = Seq(PUSH32, UInt256(a.bytes).bytes)

  /** A byte that is an opcode on none of the chains. */
  private val Undefined: Int = 0x0c

  private val Reader = Address(0xa001)
  private val Writer = Address(0xa002)
  private val Broken = Address(0xa003)
  private val Reverter = Address(0xa004)
  private val Spinner = Address(0xa005)
  private val DelegatedToWriter = Address(0xa006)
  private val DelegatedToBroken = Address(0xa007)
  private val DelegatedToReader = Address(0xa008)

  /** An address with no account: a CALL that sends it value creates it. */
  private val Absent = Address(0xdead)

  private val ReturnWord: Seq[ByteCode] = push(0x2a) ++ push(0) ++ Seq[ByteCode](MSTORE) ++ push(32) ++ push(0)
  private val StoreSlot1: Seq[ByteCode] = push(7) ++ push(1) ++ Seq[ByteCode](SSTORE)

  private val callees: Map[Address, ByteString] = Map(
    Reader -> asm(push(5) ++ Seq[ByteCode](SLOAD) ++ ReturnWord ++ Seq[ByteCode](RETURN)),
    Writer -> asm(StoreSlot1 ++ push(0xbeef) ++ push(0) ++ push(0) ++ Seq[ByteCode](LOG1) ++ ReturnWord :+ RETURN),
    Broken -> asm(StoreSlot1 :+ Undefined),
    Reverter -> asm(StoreSlot1 ++ ReturnWord :+ REVERT),
    Spinner -> asm(Seq[ByteCode](JUMPDEST, PUSH1, 0, JUMP)),
    DelegatedToWriter -> SetCodeTransaction.addressToDelegation(Writer),
    DelegatedToBroken -> SetCodeTransaction.addressToDelegation(Broken),
    DelegatedToReader -> SetCodeTransaction.addressToDelegation(Reader)
  )

  /** The slot the owner's storage starts with, for reads and for a clearing refund. */
  private val SetSlot = 5

  private def world(c: Chain, code: ByteString): MockWorldState =
    callees
      .foldLeft(PinHarness.world(code)) { case (w, (address, calleeCode)) =>
        w.saveAccount(address, Account.empty(1)).saveCode(address, calleeCode)
      }
      .saveStorage(Owner, MockStorage.Empty.store(SetSlot, 9))
      .copy(noEmptyAccountsCond = c.config.noEmptyAccounts)

  // ── Programs ─────────────────────────────────────────────────────────────────────────────────────────────────────

  /** `runsOn`: whether the chain has the program's opcodes. `expect`: that the program did what its name says, on the
    * unwatched run, so that no row passes because every way failed early for a reason the row is not about.
    */
  final private case class Case(
      name: String,
      code: ByteString,
      runsOn: Chain => Boolean = _ => true,
      gas: BigInt = 3_000_000,
      static: Boolean = false
  )(val expect: PS => Assertion)

  private def ends(s: PS, stack: BigInt*): Assertion =
    s.error shouldBe None
    s.stack.toSeq.map(_.toBigInt) shouldBe stack

  private val basics: Seq[Case] = Seq(
    Case(
      "an arithmetic loop",
      // the sum of 1 to 100: [n, sum] at each JUMPDEST, which is byte 4
      asm(
        Seq[ByteCode](PUSH1, 0, PUSH1, 100, JUMPDEST, DUP1, SWAP2, ADD, SWAP1, PUSH1, 1, SWAP1, SUB, DUP1, PUSH1, 4) ++
          Seq[ByteCode](JUMPI, STOP)
      )
    )(ends(_, 0, 5050)),
    Case("SSTORE with a refund", asm(push(0) ++ push(SetSlot) ++ Seq[ByteCode](SSTORE) ++ StoreSlot1 :+ STOP)) { s =>
      s.error shouldBe None
      s.gasRefund should be > BigInt(0)
      s.world.getStorage(Owner).data shouldBe Map(BigInt(1) -> BigInt(7))
    },
    Case(
      "TSTORE and TLOAD",
      asm(push(3) ++ push(2) ++ Seq(TSTORE: ByteCode) ++ push(2) :+ TLOAD),
      _.has(TSTORE, TLOAD)
    ) { s =>
      s.transientStorage should not be empty
      ends(s, 3)
    },
    Case("SELFDESTRUCT", asm(push(Address(0xbe4e)) :+ SELFDESTRUCT)) { s =>
      s.error shouldBe None
      s.addressesToDelete.contains(Owner) shouldBe !s.config.eip6780Enabled
    },
    Case("REVERT with data", asm(StoreSlot1 ++ ReturnWord :+ REVERT), _.has(REVERT)) { s =>
      s.error shouldBe Some(RevertOccurs)
      s.returnData shouldBe u(0x2a).bytes
    },
    Case("RETURN", asm(ReturnWord :+ RETURN)) { s =>
      s.error shouldBe None
      s.returnData shouldBe u(0x2a).bytes
    },
    Case("STOP", asm(push(1) ++ Seq[ByteCode](STOP, Undefined)))(ends(_, 1)),
    Case("out of gas", callees(Spinner), gas = 50_000)(_.error shouldBe Some(OutOfGas)),
    Case("a stack underflow", asm(push(1) :+ ADD))(_.error shouldBe Some(StackUnderflow(1, 2))),
    Case("a stack overflow", asm(Seq[ByteCode](JUMPDEST, PUSH1, 1, PUSH1, 0, JUMP))) { s =>
      s.error.exists(_.isInstanceOf[StackOverflow]) shouldBe true
      s.stack.size shouldBe Stack.DefaultMaxSize
    },
    Case("an invalid JUMP", asm(push(1) :+ JUMP))(_.error shouldBe Some(InvalidJump(u(1)))),
    Case("an invalid JUMPI", asm(push(1) ++ push(1) :+ JUMPI))(_.error shouldBe Some(InvalidJump(u(1)))),
    Case("SSTORE in a static frame", asm(StoreSlot1), _.has(STATICCALL), static = true)(
      _.error shouldBe Some(OpCodeNotAvailableInStaticContext(SSTORE.code))
    ),
    Case("an undefined opcode", asm(push(1) :+ Undefined))(_.error shouldBe Some(InvalidOpCode(Undefined.toByte))),
    Case("an undefined opcode first", asm(Seq[ByteCode](Undefined)))(
      _.error shouldBe Some(InvalidOpCode(Undefined.toByte))
    ),
    Case("code that runs off its end", asm(push(1) ++ push(2) :+ ADD))(ends(_, 3)),
    Case("no code", ByteString.empty)(ends(_))
  )

  /** Calls `callee` with 32 bytes out at 64, then reads them: the final stack is [output word, success flag]. */
  private def calling(op: OpCode, callee: Address, gas: BigInt = 300_000, value: BigInt = 0): ByteString =
    val hasValue = op == CALL || op == CALLCODE
    asm(
      push(32) ++ push(64) ++ push(0) ++ push(0) ++ (if hasValue then push(value) else Nil) ++ push(callee) ++
        push(gas) ++ Seq(op: ByteCode) ++ push(64) :+ MLOAD
    )

  private def childEnded(success: Boolean)(s: PS): Assertion =
    s.error shouldBe None
    s.stack.size shouldBe 2
    s.stack.toSeq(1) shouldBe (if success then UInt256.One else UInt256.Zero)

  private val calls: Seq[Case] = Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL).flatMap { op =>
    val good = if op == STATICCALL then Reader else Writer
    Seq(
      Case(s"$op into a callee that succeeds", calling(op, good), _.has(op)) { s =>
        childEnded(success = true)(s)
        s.stack.toSeq.head shouldBe u(0x2a)
        s.logs.isEmpty shouldBe (op == STATICCALL)
      },
      Case(s"$op into a callee that reverts", calling(op, Reverter), _.has(op, REVERT))(childEnded(success = false)),
      Case(s"$op into a callee that halts on an undefined opcode", calling(op, Broken), _.has(op))(
        childEnded(success = false)
      ),
      Case(s"$op into a callee that runs out of gas", calling(op, Spinner, gas = 3_000), _.has(op))(
        childEnded(success = false)
      )
    )
  } ++ Seq(
    Case("CALL with value", calling(CALL, Writer, value = 1)) { s =>
      s.world.getBalance(Writer) shouldBe UInt256.One
      childEnded(success = true)(s)
    },
    Case("CALL of an account with no code", calling(CALL, PinHarness.Eoa))(childEnded(success = true)),
    Case("CALL of the identity precompile", calling(CALL, Address(4)))(childEnded(success = true)),
    Case("STATICCALL into a callee that writes", calling(STATICCALL, Writer), _.has(STATICCALL))(
      childEnded(success = false)
    )
  )

  private val delegations: Seq[Case] = Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL).flatMap { op =>
    val (good, delegate) = if op == STATICCALL then (DelegatedToReader, Reader) else (DelegatedToWriter, Writer)
    Seq(
      Case(s"$op of an EIP-7702 account whose delegate succeeds", calling(op, good), _.config.eip7702Enabled) { s =>
        s.accessedAddresses should contain(delegate)
        s.stack.toSeq.head shouldBe u(0x2a)
        childEnded(success = true)(s)
      },
      Case(s"$op of an EIP-7702 account whose delegate fails", calling(op, DelegatedToBroken), _.config.eip7702Enabled)(
        childEnded(success = false)
      )
    )
  }

  /** Init code that stores a slot, then deploys one zero byte. */
  private val deploys: ByteString = asm(Seq[ByteCode](PUSH1, 7, PUSH1, 1, SSTORE, PUSH1, 1, PUSH1, 0, RETURN))

  /** Creates a contract from `init` with an endowment of 1. */
  private def creating(op: OpCode, init: ByteString): ByteString =
    val word: ByteCode = init ++ ByteString(new Array[Byte](32 - init.size))
    asm(
      Seq[ByteCode](PUSH32, word) ++ push(0) ++ Seq[ByteCode](MSTORE) ++ (if op == CREATE2 then push(0x5a17)
                                                                          else Nil) ++
        push(init.size) ++ push(0) ++ push(1) :+ op
    )

  private val creations: Seq[Case] =
    val halts = asm(Seq[ByteCode](PUSH1, 7, PUSH1, 1, SSTORE, Undefined))
    val reverts = asm(Seq[ByteCode](PUSH1, 7, PUSH1, 1, SSTORE, PUSH1, 1, PUSH1, 0, REVERT))
    def refused(s: PS): Assertion = ends(s, 0)
    Seq(CREATE, CREATE2).flatMap { op =>
      Seq(
        Case(s"$op of a contract", creating(op, deploys), _.has(op)) { s =>
          s.error shouldBe None
          s.createdAddresses should have size 1
          val created = s.createdAddresses.head
          s.stack.toSeq shouldBe Seq(UInt256(created.bytes))
          s.world.getCode(created) shouldBe ByteString(0)
        },
        Case(s"$op whose init code halts on an undefined opcode", creating(op, halts), _.has(op))(refused),
        Case(s"$op whose init code reverts", creating(op, reverts), _.has(op, REVERT))(refused)
      )
    }

  /** EIP-8037 (Amsterdam): the gas left pays for the instruction but not, with the reservoir, for the state it creates.
    * The frame halts with the instruction's operands still on its stack. That the state charge is what stops each of
    * these, and not its execution gas, is checked in "The cases" below.
    */
  private val shortfalls: Seq[Case] =
    def halted(s: PS, stateGasUsed: BigInt): Assertion =
      s.error shouldBe Some(OutOfGas)
      s.evmStateGasUsed shouldBe stateGasUsed
    Seq(
      Case(
        "a second new slot that the state gas left cannot pay for",
        asm(StoreSlot1 ++ push(0x5a17) ++ push(8) ++ push(2) :+ SSTORE),
        _.config.eip8037Enabled,
        gas = 50_000
      ) { s =>
        // the first slot was paid for; the second one's key and value are back on top of the stack
        s.stack.toSeq.map(_.toBigInt) shouldBe Seq[BigInt](2, 8, 0x5a17)
        halted(s, stateGasUsed = AmsterdamGas.GasStorageSet)
      }
    ) ++ Seq(CREATE, CREATE2).map { op =>
      Case(
        s"$op of an account that the state gas left cannot pay for",
        creating(op, deploys),
        _.config.eip8037Enabled,
        gas = 50_000
      ) { s =>
        s.stack.size shouldBe op.delta
        halted(s, stateGasUsed = 0)
      }
    } :+ Case(
      "CALL with value to an absent account that the state gas left cannot pay for",
      calling(CALL, Absent, value = 1),
      _.config.eip8037Enabled,
      gas = 50_000
    ) { s =>
      s.stack.size shouldBe CALL.delta
      halted(s, stateGasUsed = 0)
    }

  private val groups: Seq[(String, Seq[Case])] = Seq(
    "programs of one frame" -> basics,
    "every kind of call, into callees that succeed and fail" -> calls,
    "calls of EIP-7702 delegated accounts" -> delegations,
    "contract creations" -> creations,
    "state charges that cannot be met" -> shortfalls
  )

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

  /** `stateGas` is Amsterdam's reservoir. By default a first storage slot (97,920) empties it in part and a new account
    * outruns it.
    */
  private def ran[A](c: Chain, p: Case, way: Way, traceFor: Int = 0, stateGas: BigInt = 100_000)(
      body: (ProbedVM, PC) => A
  ): Ran[A] =
    val tracer = new CountingTracer
    val probe = new LevelProbe(traceFor)
    val recorder = Option.when(c.config.amsterdamEnabled)(new BlockAccessRecorder)
    val vm = new ProbedVM(Option.when(way == Way.VmTracer)(tracer), probe)
    val w = world(c, p.code)
    val reservoir = if c.config.eip8037Enabled then stateGas else BigInt(0)
    val context: PC = ProgramContext(
      callerAddr = Caller,
      originAddr = Caller,
      recipientAddr = Some(Owner),
      gasPrice = UInt256.One,
      startGas = p.gas,
      inputData = ByteString.empty,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = false,
      blockHeader = c.header,
      callDepth = 0,
      world = w,
      initialAddressesToDelete = Set.empty,
      evmConfig = c.config,
      staticCtx = p.static,
      originalWorld = w,
      warmAddresses = Set.empty,
      warmStorage = Set.empty[(Address, StorageKey)],
      stateGasReservoir = reservoir,
      initialStateGasReservoir = reservoir,
      tracer = Option.when(way == Way.EnvTracer)(tracer),
      accessRecorder = recorder
    )
    val value = body(vm, context)
    Ran(value, tracer, probe.asked.get, recorder)

  private def viaExec(vm: ProbedVM, context: PC): PS =
    vm.exec(ProgramState(vm, context, ExecEnv(context, context.world.getCode(Owner), Owner)))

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
