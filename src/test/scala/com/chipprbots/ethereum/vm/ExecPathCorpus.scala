package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers.*

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** The chains and the programs that [[ExecPathEquivalenceSpec]] and [[StepDigestGoldenSpec]] run, and the top-level
  * context they run them in. One copy, so that a program added for one is there for the other to take.
  */
// scalastyle:off magic.number
private[vm] object ExecPathCorpus:
  import PinHarness.{Caller, Owner}

  // ── Chains ───────────────────────────────────────────────────────────────────────────────────────────────────────

  final case class Chain(name: String, config: EvmConfig, header: BlockHeader):
    def has(ops: OpCode*): Boolean = ops.forall(op => config.opCodeFor(op.code).contains(op))
    override def toString: String = name

  val chains: Seq[Chain] =
    EtcForkMatrix.eras.map(e => Chain(e.toString, e.evmConfig, e.header)) ++ Seq(
      Chain("ETH Cancun", PinHarness.ethCancun._1, PinHarness.ethCancun._2),
      Chain("ETH Osaka", PinHarness.ethOsaka._1, PinHarness.ethOsaka._2),
      Chain("ETH Amsterdam (Sepolia)", PinHarness.sepoliaAmsterdam._1, PinHarness.sepoliaAmsterdam._2)
    )

  // Three chains that only the step digests and the in-place instruction spec run: not in `chains`, whose size
  // ExecPathEquivalenceSpec pins.

  /** ETC with Wasp where the matrix has it and Stinger a million blocks later. A shipped conf cannot schedule Stinger
    * (B-925); the schedule itself can. `EvmConfig.StingerOverlay` is the identity until EIP-8141's ETC profile lands,
    * so today these rows are Wasp's under another block number.
    */
  val stinger: Chain =
    val block = EtcForkMatrix.BastionZeroTestBlock + 1_000_000
    val config = EtcForkMatrix.shipped.copy(etcForkSchedule =
      EtcForkSchedule(
        wasp = Some(ForkActivation.AtBlock(EtcForkMatrix.BastionZeroTestBlock)),
        stinger = Some(ForkActivation.AtBlock(block))
      )
    )
    val header = EtcForkMatrix.BastionZero.header.copy(number = BlockNumber(block))
    require(config.etcForkSchedule.isStingerActive(block, header.unixTimestamp), "Stinger is not active at its block")
    Chain("ETC Stinger", EvmConfig.forBlock(block, header.unixTimestamp, config), header)

  /** ETC between EIP-150 (2,500,000) and EIP-160 (3,000,000): EIP-150's prices without EIP-160's EXP. The matrix's
    * 5,000,000 era has both.
    */
  val eip150: Chain =
    val era = EtcForkMatrix.Era("EIP-150", 2_700_000)
    require(era.evmConfig.feeSchedule.G_sload == 200, "EIP-150 is not active at its block")
    require(era.evmConfig.feeSchedule.G_expbyte == 10, "EIP-160 is active before its block")
    Chain(era.toString, era.evmConfig, era.header)

  /** Sepolia with Bogota a million seconds after Amsterdam: no shipped conf schedules it. It has the instructions of
    * EIP-8141 and EIP-7851, and is the only chain a frame transaction runs on.
    */
  val bogota: Chain =
    val sepolia = PinHarness.sepolia
    val timestamp = sepolia.forkTimestamps.amsterdamTimestamp.get + 1_000_000
    val config = sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(timestamp)))
    val header = PinHarness.header(PinHarness.sepoliaAmsterdam._2.number.value, timestamp)
    val evmConfig = EvmConfig.forBlock(header.number.value, header.unixTimestamp, config)
    require(evmConfig.eip8141Enabled, "Bogota did not enable EIP-8141")
    Chain("ETH Bogota", evmConfig, header)

  // ── Accounts ─────────────────────────────────────────────────────────────────────────────────────────────────────

  def u(n: BigInt): UInt256 = UInt256(n)
  def asm(code: Seq[ByteCode]): ByteString = Assembly(code*).code
  def push(n: BigInt): Seq[ByteCode] = Seq(PUSH32, u(n).bytes)
  def push(a: Address): Seq[ByteCode] = Seq(PUSH32, UInt256(a.bytes).bytes)

  /** A byte that is an opcode on none of the chains. */
  val Undefined: Int = 0x0c

  val Reader: Address = Address(0xa001)
  val Writer: Address = Address(0xa002)
  val Broken: Address = Address(0xa003)
  val Reverter: Address = Address(0xa004)
  val Spinner: Address = Address(0xa005)
  val DelegatedToWriter: Address = Address(0xa006)
  val DelegatedToBroken: Address = Address(0xa007)
  val DelegatedToReader: Address = Address(0xa008)

  /** An address with no account: a CALL that sends it value creates it. */
  val Absent: Address = Address(0xdead)

  val ReturnWord: Seq[ByteCode] = push(0x2a) ++ push(0) ++ Seq[ByteCode](MSTORE) ++ push(32) ++ push(0)
  val StoreSlot1: Seq[ByteCode] = push(7) ++ push(1) ++ Seq[ByteCode](SSTORE)

  val callees: Map[Address, ByteString] = Map(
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
  val SetSlot = 5

  def world(c: Chain, code: ByteString): MockWorldState =
    callees
      .foldLeft(PinHarness.world(code)) { case (w, (address, calleeCode)) =>
        w.saveAccount(address, Account.empty(1)).saveCode(address, calleeCode)
      }
      .saveStorage(Owner, MockStorage.Empty.store(SetSlot, 9))
      .copy(noEmptyAccountsCond = c.config.noEmptyAccounts)

  // ── Programs ─────────────────────────────────────────────────────────────────────────────────────────────────────

  /** `runsOn`: whether the chain has the program's opcodes. `prepare`: what the program's context has that every
    * other's has not (a reservoir, an account, blob hashes); the gas a chain's own schedule decides is set here too.
    * `expect`: that the program did what its name says, on the unwatched run, so that no row passes because every way
    * failed early for a reason the row is not about.
    */
  final case class Case(
      name: String,
      code: ByteString,
      runsOn: Chain => Boolean = _ => true,
      gas: BigInt = 3_000_000,
      static: Boolean = false,
      prepare: PC => PC = identity
  )(val expect: PS => Assertion)

  def ends(s: PS, stack: BigInt*): Assertion =
    s.error shouldBe None
    s.stack.toSeq.map(_.toBigInt) shouldBe stack

  val basics: Seq[Case] = Seq(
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
  def calling(op: OpCode, callee: Address, gas: BigInt = 300_000, value: BigInt = 0): ByteString =
    val hasValue = op == CALL || op == CALLCODE
    asm(
      push(32) ++ push(64) ++ push(0) ++ push(0) ++ (if hasValue then push(value) else Nil) ++ push(callee) ++
        push(gas) ++ Seq(op: ByteCode) ++ push(64) :+ MLOAD
    )

  def childEnded(success: Boolean)(s: PS): Assertion =
    s.error shouldBe None
    s.stack.size shouldBe 2
    s.stack.toSeq(1) shouldBe (if success then UInt256.One else UInt256.Zero)

  val calls: Seq[Case] = Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL).flatMap { op =>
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

  val delegations: Seq[Case] = Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL).flatMap { op =>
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
  val deploys: ByteString = asm(Seq[ByteCode](PUSH1, 7, PUSH1, 1, SSTORE, PUSH1, 1, PUSH1, 0, RETURN))

  /** Creates a contract from `init` with an endowment of 1. */
  def creating(op: OpCode, init: ByteString): ByteString =
    val word: ByteCode = init ++ ByteString(new Array[Byte](32 - init.size))
    asm(
      Seq[ByteCode](PUSH32, word) ++ push(0) ++ Seq[ByteCode](MSTORE) ++ (if op == CREATE2 then push(0x5a17)
                                                                          else Nil) ++
        push(init.size) ++ push(0) ++ push(1) :+ op
    )

  val creations: Seq[Case] =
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
  val shortfalls: Seq[Case] =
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

  val groups: Seq[(String, Seq[Case])] = Seq(
    "programs of one frame" -> basics,
    "every kind of call, into callees that succeed and fail" -> calls,
    "calls of EIP-7702 delegated accounts" -> delegations,
    "contract creations" -> creations,
    "state charges that cannot be met" -> shortfalls
  )

  // ── Running a case ──────────────────────────────────────────────────────────────────────────────────────────────

  /** Amsterdam's reservoir by default: a first storage slot (97,920) empties it in part and a new account outruns it.
    */
  val DefaultStateGas: BigInt = 100_000

  /** The context of one top-level run of `p` on `c`. `stateGas` is the reservoir, used from EIP-8037 on. */
  def contextOf(
      c: Chain,
      p: Case,
      stateGas: BigInt = DefaultStateGas,
      tracer: Option[ExecutionTracer] = None,
      recorder: Option[BlockAccessRecorder] = None
  ): PC =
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
      tracer = tracer,
      accessRecorder = recorder
    )
    p.prepare(context)

  /** The final state of the top frame, before it becomes a result: what `VM.run` hides. */
  def finalState(vm: TestVM, context: PC): PS =
    vm.exec(ProgramState(vm, context, ExecEnv(context, context.world.getCode(Owner), Owner)))
