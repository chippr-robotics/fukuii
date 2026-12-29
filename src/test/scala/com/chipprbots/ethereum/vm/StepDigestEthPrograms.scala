package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers.*

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.ExecPathCorpus.*
import com.chipprbots.ethereum.vm.MockWorldState.*
import com.chipprbots.ethereum.vm.PinHarness.Eoa
import com.chipprbots.ethereum.vm.PinHarness.Owner

/** The programs [[StepDigestGoldenSpec]] runs on the ETH chains only (spec 039 T005): EIP-8037's state gas with every
  * kind of reservoir, the reads EIP-7928 records around an out of gas, the access charges to the last gas, static
  * frames, the size limits of a creation, EIP-8141's and EIP-7851's instructions, its pure context, gas at 2^63 - 1,
  * and the halts that forfeit a frame's gas.
  */
// scalastyle:off magic.number
private[vm] object StepDigestEthPrograms:

  private def eth(c: Chain): Boolean = c.config.blockchainConfig.isEthereum
  private def amsterdam(c: Chain): Boolean = c.config.eip8037Enabled
  private def delegating(c: Chain): Boolean = eth(c) && c.config.eip7702Enabled
  private def bogota(c: Chain): Boolean = c.config.eip8141Enabled

  private def ops(code: ByteCode*): Seq[ByteCode] = code
  private def two(n: Int): BigInt = BigInt(2).pow(n)
  private val All = two(256) - 1
  private def word(a: Address): BigInt = UInt256(a.bytes).toBigInt

  /** `operands` with the first on top of the stack, then `op`. A push is 3 gas. */
  private def on(op: OpCode, operands: BigInt*): ByteString = asm(operands.reverse.flatMap(push(_)) :+ (op: ByteCode))

  // ── What a context has ───────────────────────────────────────────────────────────────────────────────────────────

  private def reservoir(amount: BigInt): PC => PC =
    _.copy(stateGasReservoir = amount, initialStateGasReservoir = amount)

  /** The frame's gas, from the chain's own config. */
  private def gasOf(gas: EvmConfig => BigInt): PC => PC = c => c.copy(startGas = gas(c.evmConfig))

  /** Changes the world the transaction starts with. */
  private def inWorld(change: MockWorldState => MockWorldState): PC => PC = c =>
    val changed = change(c.world)
    c.copy(world = changed, originalWorld = changed)

  /** A contract that only one program calls. */
  private val Callee = Address(0xa0ff)
  private def callee(code: ByteString): PC => PC =
    inWorld(_.saveAccount(Callee, Account.empty(1)).saveCode(Callee, code))

  // ── What a run did ───────────────────────────────────────────────────────────────────────────────────────────────

  private val completes: PS => Assertion = _.error shouldBe None
  private val runsOut: PS => Assertion = _.error shouldBe Some(OutOfGas)
  private def flagged(success: Boolean): PS => Assertion = ends(_, if success then 1 else 0)

  private def stateGas(s: PS, used: BigInt, fromGas: BigInt, left: BigInt): Assertion =
    (s.evmStateGasUsed, s.stateGasFromGasLeft, s.stateGasReservoir) shouldBe ((used, fromGas, left))

  /** Of `asked`, exactly `read` are in the block access record, on a chain that has one. */
  private def recorded(s: PS, asked: Address*)(read: Address*): Assertion =
    s.env.accessRecorder.fold(Set.empty[Address])(r => asked.toSet.filter(r.addresses.contains)) shouldBe
      (if s.config.amsterdamEnabled then read.toSet else Set.empty)

  private def slotRecorded(s: PS, slot: Int, read: Boolean): Assertion =
    s.env.accessRecorder.exists(_.slots.get(Owner).exists(_.contains(u(slot)))) shouldBe
      (read && s.config.amsterdamEnabled)

  // ── EIP-8037: state gas, by reservoir ────────────────────────────────────────────────────────────────────────────

  private val Slot = AmsterdamGas.GasStorageSet
  private val NewAccount = AmsterdamGas.GasNewAccount

  private def reservoirs(charge: BigInt): Seq[(String, BigInt)] =
    Seq("no" -> BigInt(0), "a partial" -> charge / 3, "an exact" -> charge, "an ample" -> 10 * charge)

  /** One program with each reservoir, checked with the reservoir it had. */
  private def byReservoir(name: String, code: ByteString, charge: BigInt, more: PC => PC = identity)(
      expect: (PS, BigInt) => Assertion
  ): Seq[Case] =
    reservoirs(charge).map { case (what, amount) =>
      Case(s"$name, $what reservoir", code, amsterdam, prepare = reservoir(amount).andThen(more))(expect(_, amount))
    }

  private val ClearSlot1 = push(0) ++ push(1) ++ ops(SSTORE)
  private val ToDead = on(SELFDESTRUCT, word(Absent))

  /** The charge is met: what the reservoir lacks came from the gas. */
  private def met(charge: BigInt)(s: PS, had: BigInt): Assertion =
    s.error shouldBe None
    stateGas(s, used = charge, fromGas = (charge - had).max(0), left = (had - charge).max(0))

  /** Everything charged came back to where it was drawn from. */
  private def undone(s: PS, had: BigInt): Assertion =
    s.error shouldBe None
    stateGas(s, used = 0, fromGas = 0, left = had)

  /** ECADD of a point that is not on the curve, with a value to its address, which has no account. */
  private val FailingPrecompile = on(MSTORE, 0, 1) ++ on(MSTORE, 32, 1) ++ on(CALL, 50_000, 6, 1, 0, 64, 0, 0)

  private val reverts = asm(ops(PUSH1, 7, PUSH1, 1, SSTORE, PUSH1, 1, PUSH1, 0, REVERT))
  private val halts = asm(ops(PUSH1, 7, PUSH1, 1, SSTORE, Undefined))

  private val byReservoirs: Seq[Case] =
    byReservoir("a new slot", asm(StoreSlot1), Slot)(met(Slot)) ++
      byReservoir("a new slot set and cleared", asm(StoreSlot1 ++ ClearSlot1), Slot)(undone) ++
      byReservoir("a new slot set, cleared and set", asm(StoreSlot1 ++ ClearSlot1 ++ StoreSlot1), Slot)(met(Slot)) ++
      byReservoir(
        "a new slot that a DELEGATECALL clears",
        asm(StoreSlot1) ++ calling(DELEGATECALL, Callee),
        Slot,
        callee(asm(ClearSlot1))
      )(undone) ++
      byReservoir(
        "a new slot that a reverting DELEGATECALL clears",
        asm(StoreSlot1) ++ calling(DELEGATECALL, Callee),
        Slot,
        callee(asm(ClearSlot1 ++ push(0) ++ push(0) ++ ops(REVERT)))
      )(met(Slot)) ++
      byReservoir("CALL of a callee that sets a slot", calling(CALL, Writer), Slot)(met(Slot)) ++
      byReservoir("CALL of a callee that sets a slot and reverts", calling(CALL, Reverter), Slot)(undone) ++
      byReservoir("CALL of a callee that sets a slot and halts", calling(CALL, Broken), Slot)(undone) ++
      byReservoir("SELFDESTRUCT that creates its beneficiary", ToDead, NewAccount)(met(NewAccount)) ++
      byReservoir(
        "CALL of a callee whose SELFDESTRUCT creates its beneficiary",
        calling(CALL, Callee, value = 1),
        NewAccount,
        callee(ToDead)
      )(met(NewAccount)) ++
      byReservoir("CALL with value to an absent account", calling(CALL, Absent, value = 1), NewAccount)(
        met(NewAccount)
      ) ++
      byReservoir("CALL with value to an absent account that fails", FailingPrecompile, NewAccount) { (s, had) =>
        flagged(success = false)(s)
        undone(s, had)
      } ++
      byReservoir(
        "CALL with value to an absent account that the balance cannot fund",
        calling(CALL, Absent, value = BigInt(10).pow(19)),
        NewAccount
      )(undone) ++
      Seq(CREATE, CREATE2).flatMap { op =>
        // the account, the slot its init code sets, and one byte of code
        val whole = NewAccount + Slot + AmsterdamGas.Cpsb
        byReservoir(s"$op of a contract", creating(op, deploys), whole)(met(whole)) ++
          byReservoir(s"$op whose init code reverts", creating(op, reverts), NewAccount)(undone) ++
          byReservoir(s"$op whose init code halts", creating(op, halts), NewAccount)(undone)
      }

  // ── EIP-8037: the last unit of a state charge ────────────────────────────────────────────────────────────────────

  private def writeCost(c: EvmConfig): BigInt = c.feeSchedule.G_cold_sload + AmsterdamGas.StorageWrite
  private def destructCost(c: EvmConfig): BigInt =
    c.feeSchedule.G_selfdestruct + c.feeSchedule.G_cold_account_access + AmsterdamGas.AccountWrite

  /** `creating`'s pushes and its MSTORE, then the instruction's own charge. */
  private def createCost(op: OpCode)(c: EvmConfig): BigInt =
    21 + c.feeSchedule.G_create + 2 + (if op == CREATE2 then 3 + 6 else 0)

  /** `cost` is all the execution gas the program needs; the state charge draws on what the reservoir lacks. */
  private def stateEdge(name: String, code: ByteString, charge: BigInt, cost: EvmConfig => BigInt)(
      short: PS => Assertion
  ): Seq[Case] =
    Seq("no" -> BigInt(0), "a partial" -> charge / 3).flatMap { case (what, had) =>
      def funded(missing: Int): PC => PC =
        reservoir(had).andThen(gasOf(c => cost(c) + charge - had - missing))
      Seq(
        Case(s"$name with exactly its state gas, $what reservoir", code, amsterdam, prepare = funded(0))(completes),
        Case(s"$name one unit of state gas short, $what reservoir", code, amsterdam, prepare = funded(1)) { s =>
          runsOut(s)
          stateGas(s, used = 0, fromGas = 0, left = had)
          short(s)
        }
      )
    }

  private val stateEdges: Seq[Case] =
    stateEdge("a new slot", asm(StoreSlot1), Slot, 6 + writeCost(_)) { s =>
      s.stack.size shouldBe 2
      slotRecorded(s, 1, read = true)
    } ++
      stateEdge("SELFDESTRUCT that creates its beneficiary", ToDead, NewAccount, 3 + destructCost(_)) { s =>
        s.stack.size shouldBe 1
        recorded(s, Absent)(Absent)
      } ++
      Seq(CREATE, CREATE2).flatMap { op =>
        // the shortfall forfeits the frame's gas: it ends at 0, the instruction's cost not taken from it again (B-1179)
        stateEdge(s"$op of a contract", creating(op, deploys), NewAccount, createCost(op))(_.gas shouldBe 0L)
      }

  // ── Storage writes ───────────────────────────────────────────────────────────────────────────────────────────────

  private def store(slot: Int, values: Int*): ByteString = asm(
    values.flatMap(v => push(v) ++ push(slot) ++ ops(SSTORE))
  )

  private def slotIs(value: Int): PS => Assertion = s =>
    completes(s)
    s.world.getStorage(Owner).load(SetSlot) shouldBe BigInt(value)

  private val writes: Seq[Case] = Seq(
    Case("a set slot cleared and set back", store(SetSlot, 0, 9), eth)(slotIs(9)),
    Case("a set slot cleared and set to another value", store(SetSlot, 0, 8), eth)(slotIs(8)),
    Case("a set slot changed and cleared", store(SetSlot, 8, 0), eth)(slotIs(0)),
    Case("a set slot changed and set back", store(SetSlot, 8, 9), eth)(slotIs(9)),
    Case("a set slot written with its own value", store(SetSlot, 9), eth)(slotIs(9)),
    Case("SSTORE with the call stipend left", store(SetSlot, 8), eth, gas = 6 + 2_300) { s =>
      runsOut(s)
      slotRecorded(s, SetSlot, read = false)
    },
    Case("SSTORE with one gas more than the call stipend left", store(SetSlot, 8), eth, gas = 6 + 2_301) { s =>
      runsOut(s)
      slotRecorded(s, SetSlot, read = true)
    },
    Case(
      "SSTORE one gas short of its write",
      store(SetSlot, 8),
      amsterdam,
      prepare = gasOf(6 + writeCost(_) - 1)
    ) { s =>
      runsOut(s)
      slotRecorded(s, SetSlot, read = true)
    }
  )

  // ── Access charges to the last gas, and what they record ─────────────────────────────────────────────────────────

  private def accessEdge(name: String, code: ByteString, cost: EvmConfig => BigInt, runsOn: Chain => Boolean = eth)(
      exact: PS => Assertion,
      short: PS => Assertion
  ): Seq[Case] = Seq(
    Case(s"$name with exactly its gas", code, runsOn, prepare = gasOf(cost)) { s =>
      completes(s)
      s.gas shouldBe BigInt(0)
      exact(s)
    },
    Case(s"$name one gas short", code, runsOn, prepare = gasOf(cost(_) - 1)) { s =>
      runsOut(s)
      short(s)
    }
  )

  private def cold(c: EvmConfig): BigInt = c.feeSchedule.G_cold_account_access
  private def warm(c: EvmConfig): BigInt = c.feeSchedule.G_warm_storage_read
  private def codeRead(c: EvmConfig): BigInt = if c.eip8038Enabled then warm(c) else 0

  private val reads: Seq[Case] =
    accessEdge("a cold SLOAD", on(SLOAD, SetSlot), 3 + _.feeSchedule.G_cold_sload)(
      slotRecorded(_, SetSlot, read = true),
      slotRecorded(_, SetSlot, read = false)
    ) ++
      accessEdge(
        "a warm SLOAD",
        on(SLOAD, SetSlot) ++ on(SLOAD, SetSlot),
        c => 6 + c.feeSchedule.G_cold_sload + warm(c)
      )(slotRecorded(_, SetSlot, read = true), slotRecorded(_, SetSlot, read = true)) ++
      Seq[(OpCode, ByteString, EvmConfig => BigInt)](
        (BALANCE, on(BALANCE, word(Reader)), _ => 3),
        (EXTCODESIZE, on(EXTCODESIZE, word(Reader)), 3 + codeRead(_)),
        (EXTCODEHASH, on(EXTCODEHASH, word(Reader)), _ => 3),
        // 12 for the pushes, 3 for a word of memory and 3 for a word copied
        (EXTCODECOPY, on(EXTCODECOPY, word(Reader), 0, 0, 32), 18 + codeRead(_))
      ).flatMap { case (op, code, rest) =>
        accessEdge(s"a cold $op", code, c => rest(c) + cold(c))(
          recorded(_, Reader)(Reader),
          recorded(_, Reader)()
        ) ++
          // the second EXTCODECOPY expands nothing
          accessEdge(
            s"a warm $op",
            code ++ code,
            c => 2 * rest(c) + cold(c) + warm(c) - (if op == EXTCODECOPY then 3 else 0)
          )(recorded(_, Reader)(Reader), recorded(_, Reader)(Reader))
      }

  // ── Calls, and the delegates of EIP-7702 ─────────────────────────────────────────────────────────────────────────

  private val CallFamily: Seq[OpCode] = Seq(CALL, CALLCODE, DELEGATECALL, STATICCALL)
  private def hasValue(op: OpCode): Boolean = op == CALL || op == CALLCODE

  /** Asks for no gas, so the access charge is all the call costs. */
  private def bare(op: OpCode, to: Address, value: BigInt = 0): ByteString =
    on(op, (Seq[BigInt](0, word(to)) ++ Option.when(hasValue(op))(value) ++ Seq[BigInt](0, 0, 0, 0))*)
  private def pushes(op: OpCode): BigInt = if hasValue(op) then 21 else 18

  private val targets: Seq[Case] = CallFamily.flatMap { op =>
    def short(missing: EvmConfig => BigInt): PC => PC = gasOf(c => pushes(op) + 2 * cold(c) - missing(c))
    val delegated = bare(op, DelegatedToReader)
    accessEdge(s"a cold $op", bare(op, Eoa), pushes(op) + cold(_))(recorded(_, Eoa)(Eoa), recorded(_, Eoa)()) ++
      accessEdge(s"a cold $op of a cold delegate", delegated, c => pushes(op) + 2 * cold(c), delegating)(
        recorded(_, DelegatedToReader, Reader)(DelegatedToReader, Reader),
        recorded(_, DelegatedToReader, Reader)(DelegatedToReader)
      ) ++
      accessEdge(
        s"a cold $op of a warm delegate",
        on(BALANCE, word(Reader)) ++ delegated,
        c => 3 + pushes(op) + 2 * cold(c) + warm(c),
        delegating
      )(
        recorded(_, DelegatedToReader, Reader)(DelegatedToReader, Reader),
        recorded(_, DelegatedToReader, Reader)(DelegatedToReader, Reader)
      ) ++
      accessEdge(
        s"a warm $op of a warm delegate",
        delegated ++ delegated,
        c => 2 * pushes(op) + 2 * cold(c) + 2 * warm(c),
        delegating
      )(_ => succeed, _ => succeed) ++
      Seq(
        Case(s"a cold $op with the gas for its target alone", delegated, delegating, prepare = short(cold)) { s =>
          runsOut(s)
          recorded(s, DelegatedToReader, Reader)(DelegatedToReader)
        },
        Case(s"a cold $op one gas short of its target", delegated, delegating, prepare = short(cold(_) + 1)) { s =>
          runsOut(s)
          recorded(s, DelegatedToReader, Reader)()
        }
      )
  } ++ Seq(
    Case(
      "CALL with value one gas short",
      bare(CALL, Eoa, value = 1),
      eth,
      prepare = gasOf(c => 21 + cold(c) + c.feeSchedule.G_callvalue - 1)
    ) { s =>
      runsOut(s)
      recorded(s, Eoa)()
    },
    Case(
      "SELFDESTRUCT one gas short of its beneficiary",
      ToDead,
      eth,
      prepare = gasOf(c => 3 + c.feeSchedule.G_selfdestruct + cold(c) - 1)
    ) { s =>
      runsOut(s)
      recorded(s, Absent)()
    },
    Case(
      "SELFDESTRUCT with the gas for its beneficiary's read alone",
      ToDead,
      eth,
      prepare = gasOf(c => 3 + c.feeSchedule.G_selfdestruct + cold(c))
    ) { s =>
      runsOut(s)
      recorded(s, Absent)(Absent)
    },
    Case("SELFDESTRUCT to an account that exists", on(SELFDESTRUCT, word(Eoa)), eth)(completes),
    Case("SELFDESTRUCT to itself", on(SELFDESTRUCT, word(Owner)), eth) { s =>
      completes(s)
      s.ownBalance shouldBe PinHarness.OwnerBalance
    }
  )

  // ── Static frames ────────────────────────────────────────────────────────────────────────────────────────────────

  private val violations: Seq[Case] =
    Seq[OpCode](SSTORE, TSTORE, LOG0, LOG4, CREATE, CREATE2, SELFDESTRUCT, CALL).flatMap { op =>
      // seven ones: enough operands for each, and a value for the CALL
      val code = asm(Seq.fill(7)(push(1)).flatten :+ (op: ByteCode))
      val name = if op == CALL then "CALL with value" else s"$op"
      Seq(
        Case(s"$name in a static top frame", code, eth, static = true)(
          _.error shouldBe Some(OpCodeNotAvailableInStaticContext(op.code))
        ),
        Case(s"STATICCALL of a callee that runs $name", calling(STATICCALL, Callee), eth, prepare = callee(code))(
          childEnded(success = false)
        )
      )
    } :+ Case("CALL without value in a static top frame", calling(CALL, Reader), eth, static = true)(
      childEnded(success = true)
    )

  // ── Creations ────────────────────────────────────────────────────────────────────────────────────────────────────

  /** Init code that returns `size` zero bytes. */
  private def returning(size: Int): ByteString =
    asm(ops(PUSH3, ByteString((size >> 16).toByte, (size >> 8).toByte, size.toByte), PUSH1, 0, RETURN))

  private def created(s: PS): Boolean = !s.stack.isZeroAt(0)

  private val creationLimits: Seq[Case] = Seq(CREATE, CREATE2).flatMap { op =>
    Seq(49_152, 49_153, 131_072).map { size =>
      Case(s"$op of $size bytes of init code", on(op, Seq[BigInt](0, 0, size, 1).take(op.delta)*), eth) { s =>
        val refused = s.config.maxInitCodeSize.exists(_ < size)
        s.error shouldBe Option.when(refused)(InitCodeSizeLimit)
        created(s) shouldBe !refused
      }
    } ++ Seq(24_576, 24_577, 65_536, 65_537).map { size =>
      Case(s"$op of $size bytes of code", creating(op, returning(size)), eth, gas = 400_000_000) { s =>
        completes(s)
        created(s) shouldBe s.config.maxCodeSize.forall(_ >= size)
      }
    } ++ Seq(
      Case(
        s"$op whose code deposit the gas left cannot pay for",
        creating(op, returning(32)),
        eth,
        // the account is paid for; 3,000 is left, and a deposit of 32 bytes costs at least 6,400
        prepare = c =>
          val paid = if c.evmConfig.eip8037Enabled then reservoir(NewAccount)(c) else c
          gasOf(createCost(op)(_) + 3_000)(paid)
      ) { s =>
        completes(s)
        created(s) shouldBe false
        s.evmStateGasUsed shouldBe BigInt(0)
      },
      Case(
        s"$op whose code starts with 0xEF",
        creating(op, asm(ops(PUSH1, 0xef, PUSH1, 0, MSTORE8, PUSH1, 1, PUSH1, 0, RETURN))),
        eth
      ) { s =>
        completes(s)
        created(s) shouldBe false
      }
    )
  } ++ Seq(
    Case(
      "CREATE at an address that has a nonce",
      creating(CREATE, deploys),
      eth,
      prepare = inWorld(w => w.saveAccount(w.increaseNonce(Owner).createAddress(Owner), Account.empty(1)))
    ) { s =>
      completes(s)
      created(s) shouldBe false
      s.evmStateGasUsed shouldBe BigInt(0)
    },
    Case(
      "CREATE of a contract that destroys itself",
      creating(CREATE, asm(ops(PUSH2, 0xe0, 0x0a, SELFDESTRUCT))),
      eth
    ) { s =>
      completes(s)
      s.addressesToDelete should have size 1
    },
    Case(
      "a call and a creation with the internal transactions traced",
      calling(CALL, Writer, value = 1) ++ creating(CREATE, deploys),
      eth,
      prepare = c => c.copy(evmConfig = c.evmConfig.copy(traceInternalTransactions = true))
    ) { s =>
      completes(s)
      s.internalTxs should have size 2
    }
  )

  // ── The other instructions of the ETH tables ─────────────────────────────────────────────────────────────────────

  private val BlobHashes = Seq(1, 2).map(i => ByteString(Array.fill[Byte](32)(i.toByte)))

  private def afterReturn(offset: BigInt, size: BigInt): ByteString =
    calling(CALL, Reader) ++ on(RETURNDATACOPY, 0, offset, size)

  private val TwoWords = on(MSTORE, 0, two(255) + 0x1234) ++ on(MSTORE, 32, two(200) + 0x5678)
  private val Tstore = push(3) ++ push(2) ++ ops(TSTORE)
  private val Tload = on(TLOAD, 2)

  private val others: Seq[Case] = Seq(
    Case(
      "BLOBHASH inside and outside the transaction's hashes",
      Seq[BigInt](0, 1, 2, two(31), two(32), two(64), All).map(on(BLOBHASH, _)).reduce(_ ++ _),
      eth,
      prepare = _.copy(blobVersionedHashes = BlobHashes)
    )(ends(_, 0, 0, 0, 0, 0, UInt256(BlobHashes(1)).toBigInt, UInt256(BlobHashes(0)).toBigInt)),
    Case(
      "BLOBBASEFEE past 2^64",
      asm(ops(BLOBBASEFEE)),
      eth,
      prepare = _.copy(blobBaseFeeOverride = Some(two(70)))
    )(ends(_, two(70))),
    Case(
      "CALLDATALOAD, CALLDATACOPY, CODECOPY, MSTORE8, BLOCKHASH and EXTCODEHASH",
      on(CALLDATALOAD, 0) ++ on(CALLDATALOAD, 20) ++ on(CALLDATACOPY, 0, 4, 64) ++ on(CODECOPY, 64, 1, 40) ++
        on(MSTORE8, 130, 0x1ff) ++ on(BLOCKHASH, 1) ++ on(BLOCKHASH, All) ++ on(EXTCODEHASH, word(Absent)) ++
        on(EXTCODEHASH, word(Eoa)),
      eth,
      prepare = _.copy(inputData = ByteString((1 to 36).map(_.toByte)*))
    ) { s =>
      completes(s)
      s.stack.size shouldBe 6
    },
    Case(
      "a log of every number of topics",
      TwoWords ++ Seq[OpCode](LOG0, LOG1, LOG2, LOG3, LOG4).zipWithIndex
        .map { case (op, topics) => on(op, Seq[BigInt](topics, 33) ++ (1 to topics).map(BigInt(_))*) }
        .reduce(_ ++ _),
      eth
    )(_.logs.map(_.logTopics.size) shouldBe Vector(0, 1, 2, 3, 4)),
    Case("MCOPY forwards over itself", TwoWords ++ on(MCOPY, 8, 0, 40), eth)(_.memory.size shouldBe 64),
    Case("MCOPY backwards over itself", TwoWords ++ on(MCOPY, 0, 8, 40), eth)(_.memory.size shouldBe 64),
    Case("MCOPY that expands the memory", TwoWords ++ on(MCOPY, 100, 0, 64), eth)(_.memory.size shouldBe 164),
    Case(
      "CLZ of 0, 1, 2^255 and 2^64",
      Seq[BigInt](0, 1, two(255), two(64)).map(on(CLZ, _)).reduce(_ ++ _),
      _.has(CLZ)
    )(
      ends(_, 191, 0, 255, 256)
    ),
    Case(
      "a DELEGATECALL that writes transient storage",
      calling(DELEGATECALL, Callee) ++ Tload,
      eth,
      prepare = callee(asm(Tstore))
    )(_.stack.peek(0) shouldBe u(3)),
    Case(
      "a DELEGATECALL that writes transient storage and reverts",
      calling(DELEGATECALL, Callee) ++ Tload,
      eth,
      prepare = callee(asm(Tstore ++ push(0) ++ push(0) ++ ops(REVERT)))
    )(_.stack.peek(0) shouldBe u(0)),
    Case("RETURNDATACOPY of all that was returned", afterReturn(0, 32), eth)(completes),
    Case("RETURNDATACOPY of nothing at the end", afterReturn(32, 0), eth)(completes)
  ) ++
    // 9 for the pushes, 3 and 3 for the word, 6 for two words of memory
    accessEdge("MCOPY of a word", on(MCOPY, 32, 0, 32), _ => 21)(_ => succeed, _ => succeed) ++
    Seq[(BigInt, BigInt)]((0, 33), (1, 32), (33, 0), (two(64), 1), (All, 2)).map { case (offset, size) =>
      Case(s"RETURNDATACOPY of $size bytes from $offset of 32", afterReturn(offset, size), eth)(
        _.error shouldBe Some(ReturnDataOverflow)
      )
    }

  // ── EIP-8141: frame transactions ─────────────────────────────────────────────────────────────────────────────────

  private val Earlier = CompletedFrame(status = 1, executionGasUsed = 21_000, stateGasUsed = Slot)
  private val SigHash = ByteString(Array.fill[Byte](32)(0x5a))
  private val Claim = (u(1), u(2), u(3))

  /** The program runs as the second of three frames, with `pool` as its state gas. */
  private def framed(
      pool: BigInt = 0,
      mode: Long = Frame.ModeSender,
      flags: Long = 0,
      sender: Address = Owner,
      journal: FrameJournal = FrameJournal.Empty
  ): PC => PC = c =>
    val data = ByteString((1 to 40).map(_.toByte)*)
    val first = Frame(Frame.ModeDefault, 0, Some(Reader), 50_000, Slot, 0, data)
    val running = Frame(mode, flags, Some(Owner), c.startGas, pool, 0, data)
    val tx = FrameTransaction(
      chainId = c.evmConfig.blockchainConfig.chainId.value,
      nonceKeys = Vector(BigInt(0)),
      nonce = 7,
      sender = sender,
      frames = Vector(first, running, first),
      maxFee = 1_000_000,
      maxPriorityFeePerGas = 3,
      blobVersionedHashes = Nil
    )
    val pure = mode == Frame.ModeProof
    reservoir(pool)(c).copy(
      frameTx = Some(
        FrameTxEnv(tx, SigHash, frameIndex = 1, Owner, Set(Claim), Vector(Earlier), maxCost = 1_000_000, pure = pure)
      ),
      frameJournal = journal,
      staticCtx = pure
    )

  private val frameHalts: PS => Assertion = _.error.exists(_.isInstanceOf[FrameHalt]) shouldBe true

  private val outside: Seq[Case] = FrameOpCodes.All.map { op =>
    // an undefined opcode before Bogota
    Case(s"$op outside a frame transaction", on(op, 0, 0, 0, 0), eth) { s =>
      if s.config.eip8141Enabled then frameHalts(s) else s.error shouldBe Some(InvalidOpCode(op.code))
    }
  }

  /** A state charge in a frame: the pool pays it whole or the frame halts, whatever execution gas is left. */
  private def pooled(name: String, code: ByteString, charge: BigInt)(
      short: PS => Assertion
  ): Seq[Case] = Seq(
    Case(s"$name in a frame with exactly its state gas", code, bogota, prepare = framed(charge)) { s =>
      completes(s)
      stateGas(s, used = charge, fromGas = 0, left = 0)
    },
    Case(s"$name in a frame one unit of state gas short", code, bogota, prepare = framed(charge - 1))(short)
  )

  private val PaidEarlier = FrameJournal.Empty.copy(sstoreOwners = Map((Owner, BigInt(1)) -> 0))

  /** Slot 1 was set by the first frame. */
  private def setEarlier(c: PC): PC =
    c.copy(world = c.world.saveStorage(Owner, c.world.getStorage(Owner).store(1, 7)), evmStateGasUsed = Slot)

  private def refilledEarlier(s: PS): Assertion =
    completes(s)
    stateGas(s, used = 0, fromGas = 0, left = 0)
    s.frameJournal.crossFrameRefills shouldBe Map(0 -> Slot)
    s.frameJournal.sstoreOwners shouldBe empty

  private def approve(scope: Long): ByteString = on(MSTORE, 0, 0x2a) ++ on(APPROVE, 0, 32, scope)

  private val inFrames: Seq[Case] =
    pooled("a new slot", asm(StoreSlot1), Slot)(runsOut) ++
      pooled("SELFDESTRUCT that creates its beneficiary", ToDead, NewAccount)(runsOut) ++
      pooled("CALL with value to an absent account", calling(CALL, Absent, value = 1), NewAccount)(runsOut) ++
      // the account and the slot are paid for; the byte of code is not
      pooled("CREATE of a contract", creating(CREATE, deploys), NewAccount + Slot + AmsterdamGas.Cpsb) { s =>
        completes(s)
        created(s) shouldBe false
      } ++ Seq(
        Case("a slot set and cleared in a frame", asm(StoreSlot1 ++ ClearSlot1), bogota, prepare = framed(Slot)) { s =>
          undone(s, Slot)
          s.frameJournal shouldBe FrameJournal.Empty
        },
        Case(
          "a slot an earlier frame set, cleared",
          asm(ClearSlot1),
          bogota,
          prepare = framed(journal = PaidEarlier).andThen(setEarlier)
        )(refilledEarlier),
        Case(
          "a slot an earlier frame set, cleared by a DELEGATECALL",
          calling(DELEGATECALL, Callee),
          bogota,
          prepare = callee(asm(ClearSlot1)).andThen(framed(journal = PaidEarlier)).andThen(setEarlier)
        )(refilledEarlier),
        Case(
          "a slot an earlier frame set, cleared by a DELEGATECALL that reverts",
          calling(DELEGATECALL, Callee),
          bogota,
          prepare = callee(asm(ClearSlot1 ++ push(0) ++ push(0) ++ ops(REVERT)))
            .andThen(framed(journal = PaidEarlier))
            .andThen(setEarlier)
        ) { s =>
          completes(s)
          s.frameJournal shouldBe PaidEarlier
        },
        Case(
          "APPROVE of execution and payment",
          approve(Frame.ApproveExecutionAndPayment),
          bogota,
          prepare = framed(mode = Frame.ModeVerify, flags = Frame.ApproveExecutionAndPayment)
        ) { s =>
          completes(s)
          s.frameJournal.payer shouldBe Some(Owner)
          s.frameJournal.senderApproved shouldBe true
        },
        Case(
          "APPROVE of a scope the frame does not allow",
          approve(Frame.ApproveExecutionAndPayment),
          bogota,
          prepare = framed(mode = Frame.ModeVerify, flags = Frame.ApproveExecution)
        )(_.error shouldBe Some(RevertOccurs))
      ) ++ Seq("with exactly its state gas" -> BigInt(0), "one unit of state gas short" -> BigInt(1)).map {
        case (what, missing) =>
          Case(
            s"APPROVE of payment for a sender with no account, $what",
            approve(Frame.ApprovePayment),
            bogota,
            prepare = framed(
              pool = NewAccount - missing,
              mode = Frame.ModeVerify,
              flags = Frame.ApprovePayment,
              sender = Absent,
              journal = FrameJournal.Empty.copy(senderApproved = true)
            )
          )(if missing == 0 then completes else runsOut)
      } ++ Seq(
        Case(
          "every TXPARAM",
          Seq[BigInt](0, 1, 2, 3, 4, 7, 8, 9, 10, 11).map(on(TXPARAM, _)).reduce(_ ++ _),
          bogota,
          prepare = framed(pool = 12_345)
        ) { s =>
          completes(s)
          s.stack.peek(0) shouldBe u(12_345)
        },
        Case("an undefined TXPARAM", on(TXPARAM, 5), bogota, prepare = framed())(frameHalts),
        Case(
          "every FRAMEPARAM of an earlier frame",
          (0 to 11).map(p => on(FRAMEPARAM, 0, p)).reduce(_ ++ _),
          bogota,
          prepare = framed()
        ) { s =>
          completes(s)
          s.stack.toSeq.take(2).map(_.toBigInt) shouldBe Seq(Slot, BigInt(21_000))
        },
        Case(
          "the state gas of an earlier frame after a refill",
          asm(ClearSlot1) ++ on(FRAMEPARAM, 0, 11),
          bogota,
          prepare = framed(journal = PaidEarlier).andThen(setEarlier)
        )(ends(_, 0)),
        Case("the status of the running frame", on(FRAMEPARAM, 1, 5), bogota, prepare = framed())(frameHalts),
        Case(
          "FRAMEDATALOAD, FRAMEDATACOPY and HASCLAIM",
          on(FRAMEDATALOAD, 8, 0) ++ on(FRAMEDATACOPY, 0, 16, 64, 2) ++ on(HASCLAIM, 1, 2, 3) ++ on(HASCLAIM, 3, 2, 1),
          bogota,
          prepare = framed()
        ) { s =>
          completes(s)
          s.stack.toSeq.take(2) shouldBe Seq(UInt256.Zero, UInt256.One)
        },
        Case(
          "FRAMEDATACOPY of length 2^256 - 1",
          on(FRAMEDATACOPY, 0, 0, All, 0),
          bogota,
          prepare = framed()
        )(runsOut),
        Case(
          "STATICCALL of the identity precompile in the pure context",
          calling(STATICCALL, Address(4)),
          bogota,
          prepare = framed(mode = Frame.ModeProof)
        )(childEnded(success = true)),
        Case(
          "STATICCALL of a contract in the pure context",
          calling(STATICCALL, Reader),
          bogota,
          prepare = framed(mode = Frame.ModeProof)
        )(_.error shouldBe Some(FrameHalt("instruction 0xfa in the pure context"))),
        Case("SLOAD in the pure context", on(SLOAD, SetSlot), bogota, prepare = framed(mode = Frame.ModeProof))(
          _.error shouldBe Some(FrameHalt("instruction 0x54 in the pure context"))
        ),
        Case(
          "CALL of a protocol verifier",
          calling(CALL, FrameTransaction.ProtocolVerifiers.toSeq.minBy(word)),
          bogota
        )(childEnded(success = false))
      )

  // ── EIP-7851: SETSELFDELEGATE ────────────────────────────────────────────────────────────────────────────────────

  private val Redelegates = on(SETSELFDELEGATE, word(Writer))

  private def pending(expected: (Address, Address)*): PS => Assertion = s =>
    completes(s)
    s.pendingDelegations shouldBe expected.toMap

  /** An account delegated to [[Callee]], whose code is `code`. */
  private val Authority = Address(0xa0fe)
  private def authority(code: ByteString): PC => PC = callee(code).andThen(
    inWorld(
      _.saveAccount(Authority, Account.empty(1)).saveCode(Authority, SetCodeTransaction.addressToDelegation(Callee))
    )
  )

  private val selfDelegations: Seq[Case] = Seq(
    Case("SETSELFDELEGATE by a delegated account", calling(CALL, Authority), bogota, prepare = authority(Redelegates))(
      pending(Authority -> Writer)
    ),
    Case(
      "SETSELFDELEGATE twice to the same delegate",
      calling(CALL, Authority) ++ calling(CALL, Authority),
      bogota,
      prepare = authority(Redelegates)
    )(pending(Authority -> Writer)),
    Case(
      "SETSELFDELEGATE to the zero address",
      calling(CALL, Authority),
      bogota,
      prepare = authority(on(SETSELFDELEGATE, 0))
    )(pending()),
    Case("SETSELFDELEGATE by an account that is not delegated", Redelegates, bogota)(
      _.error shouldBe Some(SelfDelegateOpCode.WithoutDelegation)
    )
  )

  // ── The top of the gas range (spec 039 S2) ───────────────────────────────────────────────────────────────────────

  private val TopGas = StepDigestPrograms.TopGas

  /** What a call asks for. A frame that holds [[TopGas]] and gets most of this back passes 2^63 - 1 until the call's
    * own charge is made: the credit comes first.
    */
  private val Half = two(62)
  private val AtTheTop = "asking for 2^62 of 2^63 - 1 gas"

  /** More than half of what the call asked for came back, so the credit did pass 2^63 - 1. */
  private def cameBack(s: PS): Assertion = BigInt(s.gas) should be > Half + two(61)

  /** Nothing of what the call asked for came back. */
  private def allSpent(s: PS): Assertion = BigInt(s.gas) should be < Half

  /** The callee sets a slot and clears two that its caller set and paid for: the first clearing gives back the gas the
    * callee paid, the second fills the reservoir, which the merge then moves to the caller's gas.
    */
  private val PaidSlots = store(1, 7) ++ store(3, 7)
  private val SetsAndClears = store(2, 7) ++ store(1, 0) ++ store(3, 0)

  private def mergedToGas(s: PS): Assertion =
    s.stack.toSeq.map(_.toBigInt) should contain(BigInt(1))
    met(Slot)(s, had = 0)
    s.world.getStorage(Owner).data.keySet shouldBe Set(BigInt(SetSlot), BigInt(2))
    cameBack(s)

  /** Sets two slots and calls itself with a byte of input; with input, runs `inner`. */
  private def callingItself(inner: ByteString): ByteString =
    val outer = PaidSlots ++ on(CALL, Half, word(Owner), 0, 0, 1, 0, 0) ++ asm(ops(STOP))
    // CALLDATASIZE, PUSH2 and JUMPI are five bytes
    val dest = 5 + outer.size
    asm(ops(CALLDATASIZE, PUSH2, dest >> 8, dest & 0xff, JUMPI)) ++ outer ++ asm(ops(JUMPDEST)) ++ inner

  /** No reservoir, so every unit of state gas is drawn from the gas. */
  private val stateGasAtTheTop: Seq[Case] = Seq(
    Case(
      s"CALL of a callee that sets a slot, no reservoir, $AtTheTop",
      calling(CALL, Writer, gas = Half),
      amsterdam,
      gas = TopGas,
      prepare = reservoir(0)
    ) { s =>
      childEnded(success = true)(s)
      met(Slot)(s, had = 0)
      cameBack(s)
    },
    Case(
      s"CALL of a callee that sets a slot and reverts, no reservoir, $AtTheTop",
      calling(CALL, Reverter, gas = Half),
      amsterdam,
      gas = TopGas,
      prepare = reservoir(0)
    ) { s =>
      childEnded(success = false)(s)
      undone(s, had = 0)
      cameBack(s)
    },
    Case(
      s"DELEGATECALL of a callee that sets a slot and clears two of its caller's, no reservoir, $AtTheTop",
      PaidSlots ++ calling(DELEGATECALL, Callee, gas = Half),
      amsterdam,
      gas = TopGas,
      prepare = reservoir(0).andThen(callee(SetsAndClears))
    )(mergedToGas),
    Case(
      s"CALL of itself that sets a slot and clears two of its caller's, no reservoir, $AtTheTop",
      callingItself(SetsAndClears),
      amsterdam,
      gas = TopGas,
      prepare = reservoir(0)
    )(mergedToGas),
    Case(
      s"CALL with value to an absent account that the balance cannot fund, no reservoir, $AtTheTop",
      calling(CALL, Absent, gas = Half, value = BigInt(10).pow(19)),
      amsterdam,
      gas = TopGas,
      prepare = reservoir(0)
    ) { s =>
      childEnded(success = false)(s)
      undone(s, had = 0)
      cameBack(s)
    }
  )

  /** The outcomes [[StepDigestPrograms]] does not have at 2^63 - 1 gas: it has every call that succeeds, a CALL that
    * reverts and one that halts, and both creations that succeed. A STATICCALL needs callees that write nothing.
    */
  private val outcomesAtTheTop: Seq[Case] =
    Seq(CALLCODE, DELEGATECALL, STATICCALL).flatMap { op =>
      val (revert, halt) =
        if op == STATICCALL then (asm(ReturnWord :+ REVERT), asm(ops(Undefined)))
        else (callees(Reverter), callees(Broken))
      Seq(
        Case(
          s"$op into a callee that reverts $AtTheTop",
          calling(op, Callee, gas = Half),
          eth,
          gas = TopGas,
          prepare = callee(revert)
        ) { s =>
          childEnded(success = false)(s)
          // the word the callee reverted with
          s.stack.peek(0) shouldBe u(0x2a)
          cameBack(s)
        },
        Case(
          s"$op into a callee that halts $AtTheTop",
          calling(op, Callee, gas = Half),
          eth,
          gas = TopGas,
          prepare = callee(halt)
        ) { s =>
          childEnded(success = false)(s)
          allSpent(s)
        }
      )
    } ++ Seq(CREATE, CREATE2).flatMap { op =>
      Seq(
        Case(s"$op whose init code reverts, 2^63 - 1 of frame gas", creating(op, reverts), eth, gas = TopGas) { s =>
          ends(s, 0)
          cameBack(s)
        },
        Case(s"$op whose init code halts, 2^63 - 1 of frame gas", creating(op, halts), eth, gas = TopGas) { s =>
          ends(s, 0)
          // a 64th was kept, and on Amsterdam what the gas paid for the account came back
          BigInt(s.gas) should be < two(58)
        }
      )
    }

  /** APPROVE's halt for its state gas forfeits the frame's gas: it ends at 0, whatever the memory expansion cost (it
    * was charged after the halt, and the frame ended below zero by it, until B-1179).
    */
  private val approvalsThatHalt: Seq[Case] =
    // 3 for each word, and the square of the words over 512
    Seq[(Int, Int)](32 -> 3, 64 -> 6, 4_096 -> 416).map { case (length, expansion) =>
      Case(
        s"APPROVE that halts for its state gas and expands the memory by $length bytes",
        on(APPROVE, 0, length, Frame.ApprovePayment),
        bogota,
        prepare = framed(
          pool = NewAccount - 1,
          mode = Frame.ModeVerify,
          flags = Frame.ApprovePayment,
          sender = Absent,
          journal = FrameJournal.Empty.copy(senderApproved = true)
        )
      ) { s =>
        runsOut(s)
        expansion should be > 0
        s.gas shouldBe 0L
        s.toResult.gasRemaining shouldBe BigInt(0)
      }
    }

  // ── State gas that a frame charges and then loses (B-1180) ──────────────────────────────

  /** The frame's own charge comes back in its result, whatever ended it: the block pays no state gas for it. */
  private def givenBack(s: PS, had: BigInt): Assertion =
    val result = s.toResult
    (result.evmStateGasUsed, result.stateGasFromGasLeft, result.stateGasReservoir) shouldBe ((
      BigInt(0),
      BigInt(0),
      had
    ))

  private val FrameReverts = asm(ops(PUSH1, 1, PUSH1, 0, REVERT))

  /** The frame's own charge, and then its end: the state is as the last step left it, with the charge in it, and the
    * result gives the charge back.
    */
  private val chargedThenLost: Seq[Case] =
    Seq[(String, ByteString, BigInt)](
      ("a new slot", asm(StoreSlot1), Slot),
      ("CALL with value to an absent account", calling(CALL, Absent, value = 1), NewAccount),
      ("CREATE of a contract", creating(CREATE, deploys), NewAccount + Slot + AmsterdamGas.Cpsb)
    ).flatMap { (name, code, charge) =>
      Seq(
        Case(s"$name in a frame that then reverts", code ++ FrameReverts, bogota, prepare = framed(charge)) { s =>
          s.error shouldBe Some(RevertOccurs)
          s.toResult.gasRemaining should be > BigInt(0)
          givenBack(s, had = charge)
        },
        Case(s"$name in a frame that then halts", code ++ asm(ops(Undefined)), bogota, prepare = framed(charge)) { s =>
          s.error shouldBe Some(InvalidOpCode(Undefined.toByte))
          s.toResult.gasRemaining shouldBe BigInt(0)
          givenBack(s, had = charge)
        }
      )
    }

  /** A nested call draws on the frame's pool and is undone: the pool is whole again, and pays for the frame's own slot
    * after it.
    */
  private val chargedByACallThatFails: Seq[Case] =
    for
      op <- Seq(CALL, DELEGATECALL)
      (how, target) <- Seq("reverts" -> Reverter, "halts" -> Broken)
      (after, code, used) <- Seq[(String, ByteString, BigInt)](
        ("", ByteString.empty, 0),
        (", and then a new slot of the frame's own", store(2, 7), Slot)
      )
    yield Case(
      s"$op of a callee that sets a slot and $how, in a frame with one slot's state gas$after",
      calling(op, target) ++ code,
      bogota,
      prepare = framed(Slot)
    ) { s =>
      childEnded(success = false)(s)
      stateGas(s, used = used, fromGas = 0, left = Slot - used)
      s.world.getStorage(Owner).data.keySet should contain noElementsOf Seq(BigInt(1))
      s.frameJournal.sstoreOwners.keySet shouldBe (if used == 0 then Set.empty else Set((Owner, BigInt(2))))
    }

  /** The code of the frame's target, by DELEGATECALL, approves for it. Where the state gas is short the callee halts,
    * and the frame goes on with its pool as it was and nobody to pay.
    */
  private val approvalsInADelegatecall: Seq[Case] =
    Seq("with exactly its state gas" -> BigInt(0), "one unit of state gas short" -> BigInt(1)).map { (what, missing) =>
      Case(
        s"DELEGATECALL of a callee that approves payment for a sender with no account, $what",
        calling(DELEGATECALL, Callee),
        bogota,
        prepare = callee(on(APPROVE, 0, 64, Frame.ApprovePayment)).andThen(
          framed(
            pool = NewAccount - missing,
            mode = Frame.ModeVerify,
            flags = Frame.ApprovePayment,
            sender = Absent,
            journal = FrameJournal.Empty.copy(senderApproved = true)
          )
        )
      ) { s =>
        childEnded(success = missing == 0)(s)
        s.frameJournal.payer shouldBe Option.when(missing == 0)(Owner)
        val used = if missing == 0 then NewAccount else BigInt(0)
        stateGas(s, used = used, fromGas = 0, left = NewAccount - missing - used)
      }
    }

  // ── The pure context, on constant-cost instructions (spec 039 S3) ────────────────────────────────────────────────

  private val inPureContext: PC => PC = framed(mode = Frame.ModeProof)

  /** The halt is made before the charge, so the gas is as it was; the result then has none. The reason names the
    * instruction as the other halts do, `0x` and two digits (B-1183: it read "0x0x30", `OpCode.execute` writing one
    * prefix before `UInt256.toHexString`, which writes its own). `byte` is written out here, not formatted from the
    * opcode, so that the text is what is pinned.
    */
  private def forbidden(byte: String, gas: BigInt)(s: PS): Assertion =
    s.error shouldBe Some(FrameHalt(s"instruction $byte in the pure context"))
    s.stack.size shouldBe 0
    s.gas shouldBe gas
    s.toResult.gasRemaining shouldBe BigInt(0)

  private val pureHalts: Seq[Case] =
    // 0x44 has the name it had before EIP-4399
    Seq[(OpCode, String)](
      ADDRESS -> "0x30",
      ORIGIN -> "0x32",
      CALLER -> "0x33",
      GASPRICE -> "0x3a",
      COINBASE -> "0x41",
      TIMESTAMP -> "0x42",
      NUMBER -> "0x43",
      DIFFICULTY -> "0x44",
      GASLIMIT -> "0x45",
      CHAINID -> "0x46",
      SLOTNUM -> "0x4b"
    ).map { (op, byte) =>
      val name = if op == DIFFICULTY then "PREVRANDAO" else s"$op"
      Case(s"$name in the pure context", asm(ops(op)), bogota, gas = 1_000, prepare = inPureContext)(
        forbidden(byte, gas = 1_000)
      )
    }

  private val pureContext: Seq[Case] = pureHalts ++ Seq(
    // it costs 2; out of gas would leave 0
    Case("ADDRESS in the pure context, one gas short", asm(ops(ADDRESS)), bogota, gas = 1, prepare = inPureContext)(
      forbidden("0x30", gas = 1)
    ),
    Case(
      "constant-cost instructions that the pure context allows",
      asm(
        ops(PUSH1, 5, PUSH1, 7, DUP2, ADD, SWAP1, MUL, PUSH0, LT, ISZERO, JUMPDEST, PC, POP, PC, GAS, MSIZE) ++
          ops(CALLVALUE, CALLDATASIZE, CODESIZE, RETURNDATASIZE)
      ),
      bogota,
      gas = 1_000,
      prepare = inPureContext
    ) { s =>
      // ISZERO's 0, the second PC, GAS after 37 gas, MSIZE and the last four
      ends(s, 0, 21, 0, 0, 0, 1_000 - 37, 14, 0)
      s.gas shouldBe BigInt(1_000 - 47)
    }
  )

  val groups: Seq[(String, Seq[Case])] = Seq(
    "state gas by reservoir" -> byReservoirs,
    "the last unit of a state charge" -> stateEdges,
    "storage writes" -> writes,
    "account and storage reads" -> reads,
    "call targets and beneficiaries" -> targets,
    "static frames" -> violations,
    "the limits of a creation" -> creationLimits,
    "the other instructions of ETH" -> others,
    "frame instructions outside a frame transaction" -> outside,
    "frame transactions" -> inFrames,
    "EIP-7851" -> selfDelegations,
    "state gas at the top of the gas range" -> stateGasAtTheTop,
    "failing calls and creations at the top of the gas range" -> outcomesAtTheTop,
    "approvals that halt for their state gas" -> approvalsThatHalt,
    "constant-cost instructions in the pure context" -> pureContext,
    "state gas that a frame charges and then loses" ->
      (chargedThenLost ++ chargedByACallThatFails ++ approvalsInADelegatecall)
  )
