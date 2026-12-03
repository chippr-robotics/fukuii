package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.domain.UInt256.*
import com.chipprbots.ethereum.vm.Generators.*
import com.chipprbots.ethereum.vm.MemoryTestOps.*
import com.chipprbots.ethereum.vm.PersistentStack.*

import Fixtures.blockchainConfig

class OpCodeFunSpec extends AnyFunSuite with OpCodeTesting with Matchers with ScalaCheckPropertyChecks:

  import MockWorldState.PS

  override val config: EvmConfig = EvmConfig.PhoenixConfigBuilder(blockchainConfig)

  def executeOp(op: OpCode, stateIn: PS): PS =
    // gas is not tested in this spec
    op.execute(MemoryTestOps.frozen(stateIn))
      .copy(gas = stateIn.gas, gasRefund = stateIn.gasRefund)

  def withStackVerification(op: OpCode, stateIn: PS, stateOut: PS)(body: => Any): Any =
    if stateIn.stack.size < op.delta then
      stateOut shouldEqual stateIn.withError(StackUnderflow(stateIn.stack.size, op.delta)).halt
    else if stateIn.stack.size - op.delta + op.alpha > stateIn.stack.maxSize then
      stateOut shouldEqual
        stateIn.withError(StackOverflow(stateIn.stack.size, stateIn.stack.maxSize + op.delta - op.alpha)).halt
    else
      if stateOut.error.isEmpty then
        val expectedStackSize = stateIn.stack.size - op.delta + op.alpha
        stateOut.stack.size shouldEqual expectedStackSize

        val (_, stack1) = stateIn.stack.popped(op.delta)
        val (_, stack2) = stateOut.stack.popped(op.alpha)
        stack1 shouldEqual stack2
      body

  def stateWithCode(state: PS, code: ByteString): PS =
    val newProgram = Program(code)
    state.copy(env = state.env.copy(program = newProgram))

  test(STOP) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)
      stateOut.halted shouldBe true
      stateIn shouldEqual stateOut.copy(halted = stateIn.halted)
    }
  }

  test(unaryOps*) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (a, _) = stateIn.stack.popped()
        val (result, _) = stateOut.stack.popped()
        result shouldEqual op.f(a)

        val expectedState = stateIn.withStack(stateOut.stack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(binaryOps*) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(a, b), _) = stateIn.stack.popped(2)
        val (result, _) = stateOut.stack.popped()
        result shouldEqual op.f(a, b)

        val expectedState = stateIn.withStack(stateOut.stack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(ternaryOps*) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(a, b, c), _) = stateIn.stack.popped(3)
        val (result, _) = stateOut.stack.popped()
        result shouldEqual op.f(a, b, c)

        val expectedState = stateIn.withStack(stateOut.stack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(constOps.filter(_ != MSIZE)*) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (result, _) = stateOut.stack.popped()
        result shouldEqual op.f(stateIn)

        val expectedState = stateIn.withStack(stateOut.stack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(MSIZE) { op =>
    val stateGen = getProgramStateGen(
      memGen = getMemoryGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val expectedSize = wordsForBytes(stateIn.memory.size) * 32
        val expectedState = stateIn.withStack(stateIn.stack.pushed(expectedSize.toUInt256)).step()

        stateOut shouldEqual expectedState
      }
    }
  }

  test(SHA3) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(maxSize = 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, size), _) = stateIn.stack.popped(2)
        val (data, mem1) = stateIn.memory.loaded(offset, size)
        val (result, _) = stateOut.stack.popped()
        result shouldEqual UInt256(kec256(data.toArray))

        val expectedState = stateIn.withStack(stateOut.stack).withMemory(mem1).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(BALANCE) { op =>
    forAll(getProgramStateGen(), getUInt256Gen()) { (stateIn, accountBalance) =>
      val (addr, _) = stateIn.stack.popped()
      val stateOut = executeOp(op, stateIn)
      withStackVerification(op, stateIn, stateOut) {
        val (_, stack1) = stateIn.stack.popped()
        stateOut shouldEqual stateIn.addAccessedAddress(Address(addr)).withStack(stack1.pushed(UInt256.Zero)).step()
      }

      val (_, stack1) = stateIn.stack.popped()

      val account = Account(balance = accountBalance)
      val world1 = stateIn.world.saveAccount(Address(addr.mod(UInt256(BigInt(2).pow(160)))), account)

      val stateInWithAccount = stateIn.withWorld(world1)
      val stateOutWithAccount = executeOp(op, stateInWithAccount)

      withStackVerification(op, stateInWithAccount, stateOutWithAccount) {
        val stack2 = stack1.pushed(accountBalance)
        stateOutWithAccount shouldEqual stateInWithAccount.addAccessedAddress(Address(addr)).withStack(stack2).step()
      }
    }
  }

  test(EXTCODEHASH) { op =>
    forAll(getProgramStateGen(), getByteStringGen(0, 256)) { (stateIn, extCode) =>
      val (addr, _) = stateIn.stack.popped()
      val stateOut = executeOp(op, stateIn)
      withStackVerification(op, stateIn, stateOut) {
        val (_, stack1) = stateIn.stack.popped()
        stateOut shouldEqual stateIn.addAccessedAddress(Address(addr)).withStack(stack1.pushed(UInt256.Zero)).step()
      }

      val (_, stack1) = stateIn.stack.popped()
      val codeHash = kec256(extCode)

      val account = Account(codeHash = CodeHash(codeHash))
      val accAddr = Address(addr.mod(UInt256(BigInt(2).pow(160))))
      val world1 = stateIn.world.saveAccount(accAddr, account).saveCode(accAddr, extCode)

      val stateInWithAccount = stateIn.withWorld(world1)
      val stateOutWithAccount = executeOp(op, stateInWithAccount)

      withStackVerification(op, stateInWithAccount, stateOutWithAccount) {
        // if account is empty we should push 0 onto stack
        val toPushOnStack = if codeHash == Account.EmptyCodeHash.value then UInt256.Zero else UInt256(codeHash)
        val stack2 = stack1.pushed(toPushOnStack)
        stateOutWithAccount shouldEqual stateInWithAccount.addAccessedAddress(Address(addr)).withStack(stack2).step()
      }
    }
  }

  test(CALLDATALOAD) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      inputDataGen = getByteStringGen(0, 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (offset, _) = stateIn.stack.popped()
        val (data, _) = stateOut.stack.popped()
        data shouldEqual UInt256(OpCode.sliceBytes(stateIn.inputData, offset, 32))

        val expectedState = stateIn.withStack(stateOut.stack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(CALLDATACOPY) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(256),
      inputDataGen = getByteStringGen(0, 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(memOffset, dataOffset, size), _) = stateIn.stack.popped(3)
        val data = OpCode.sliceBytes(stateIn.inputData, dataOffset, size)
        val (storedInMem, _) = stateOut.memory.loaded(memOffset, size)
        data shouldEqual storedInMem

        val expectedState = stateIn.withStack(stateOut.stack).withMemory(stateOut.memory).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(CODECOPY) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(256),
      codeGen = getByteStringGen(0, 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(memOffset, codeOffset, size), _) = stateIn.stack.popped(3)
        val code = OpCode.sliceBytes(stateIn.program.code, codeOffset, size)
        val (storedInMem, _) = stateOut.memory.loaded(memOffset, size)
        code shouldEqual storedInMem

        val expectedState = stateIn.withStack(stateOut.stack).withMemory(stateOut.memory).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(EXTCODESIZE) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256))
    )
    val codeGen = getByteStringGen(0, 512)

    forAll(stateGen, codeGen) { (stateIn, extCode) =>
      val (addr, _) = stateIn.stack.popped()
      val stateOut = executeOp(op, stateIn)
      withStackVerification(op, stateIn, stateOut) {
        val (_, stack1) = stateIn.stack.popped()
        stateOut shouldEqual stateIn.addAccessedAddress(Address(addr)).withStack(stack1.pushed(UInt256.Zero)).step()
      }

      val (_, stack1) = stateIn.stack.popped()
      val program = Program(extCode)
      val world1 = stateIn.world.saveCode(Address(addr), program.code)

      val stateInWithExtCode = stateIn.withWorld(world1)
      val stateOutWithExtCode = executeOp(op, stateInWithExtCode)

      withStackVerification(op, stateInWithExtCode, stateOutWithExtCode) {
        val stack2 = stack1.pushed(UInt256(extCode.size))
        stateOutWithExtCode shouldEqual stateInWithExtCode.addAccessedAddress(Address(addr)).withStack(stack2).step()
      }
    }
  }

  test(EXTCODECOPY) { op =>
    val stateGen: Gen[PS] = for
      extCode <- getByteStringGen(0, 256)

      stateIn <- getProgramStateGen(
        stackGen = getStackGen(maxWord = UInt256(256)),
        memGen = getMemoryGen(256),
        codeGen = getByteStringGen(0, 256)
      )

      doSave <- Gen.oneOf(false, true, true)

      addr = Address(stateIn.stack.peek(0))
      hash = kec256(extCode)
      world =
        if doSave then stateIn.world.saveAccount(addr, Account.empty().copy(codeHash = CodeHash(hash)))
        else stateIn.world
    yield stateIn.withWorld(world)

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(addr, memOffset, codeOffset, size), _) = stateIn.stack.popped(4)
        val code = OpCode.sliceBytes(stateIn.world.getCode(Address(addr)), codeOffset, size)
        val (storedInMem, _) = stateOut.memory.loaded(memOffset, size)
        code shouldEqual storedInMem

        val expectedState =
          stateIn.addAccessedAddress(Address(addr)).withStack(stateOut.stack).withMemory(stateOut.memory).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(BLOCKHASH) { op =>
    val stateGen: Gen[PS] =
      for stateIn <- getProgramStateGen(
          stackGen = getStackGen(maxWord = UInt256(512)),
          blockNumberGen = getUInt256Gen(0, 512)
        )
      yield stateIn

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (blockHeaderNumber, stack1) = stateIn.stack.popped()

        val withinLimits =
          stateIn.env.blockHeader.number.value - blockHeaderNumber.toBigInt <= 256 &&
            blockHeaderNumber.toBigInt < stateIn.env.blockHeader.number.value

        val hash = stateIn.world.getBlockHash(blockHeaderNumber).filter(_ => withinLimits).getOrElse(UInt256.Zero)

        val expectedState = stateIn.withStack(stack1.pushed(hash)).step()
        stateOut shouldBe expectedState
      }
    }
  }

  test(POP) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        stateOut shouldEqual stateIn.withStack(stateOut.stack).step()
      }
    }
  }

  test(MLOAD) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (offset, _) = stateIn.stack.popped()
        val (result, _) = stateOut.stack.popped()
        val (data, expectedMemory) = stateIn.memory.loadedWord(offset)
        result shouldEqual data

        // the expected memory is built from stateIn (MLOAD expands to cover the word), never from stateOut (M2)
        stateOut shouldEqual stateIn.withStack(stateOut.stack).withMemory(expectedMemory).step()
      }
    }
  }

  test(MSTORE) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, value), _) = stateIn.stack.popped(2)
        val (data, _) = stateOut.memory.loadedWord(offset)
        value shouldEqual data

        stateOut shouldEqual stateIn.withStack(stateOut.stack).withMemory(stateIn.memory.stored(offset, value)).step()
      }
    }
  }

  test(MSTORE8) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, value), _) = stateIn.stack.popped(2)
        val (data, _) = stateOut.memory.loaded(offset, 1)
        ByteString(value.mod(256).toByte) shouldEqual data

        stateOut shouldEqual
          stateIn.withStack(stateOut.stack).withMemory(stateIn.memory.stored(offset, value.mod(256).toByte)).step()
      }
    }
  }

  test(SLOAD) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(UInt256(256)),
      storageGen = getStorageGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (offset, _) = stateIn.stack.popped()
        val data = stateIn.storage.load(offset)
        val (result, _) = stateOut.stack.popped()
        result.toBigInt shouldEqual data

        stateOut shouldEqual stateIn
          .addAccessedStorageKey(stateIn.ownAddress, StorageKey(offset.toBigInt))
          .withStack(stateOut.stack)
          .step()
      }
    }
  }

  test(SSTORE) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(UInt256(256)),
      storageGen = getStorageGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, value), _) = stateIn.stack.popped(2)
        val data = stateOut.storage.load(offset)
        data shouldEqual value.toBigInt

        stateOut shouldEqual stateIn
          .addAccessedStorageKey(stateIn.ownAddress, StorageKey(offset.toBigInt))
          .withStack(stateOut.stack)
          .withStorage(stateOut.storage)
          .step()
      }
    }
  }

  test(JUMP) { op =>
    // have about 1 in 2 opcodes be a JUMPDEST
    val opcodes = config.opCodes ++ List.fill(config.opCodes.size)(JUMPDEST)
    val opcodeGen = Gen.oneOf(opcodes).map(_.code)

    // 80% of jump destinations arguments will be within codesize bound
    def stackValueGen(codeSize: UInt256): Gen[UInt256] = Gen.frequency(
      8 -> getUInt256Gen(0, codeSize),
      1 -> getUInt256Gen(codeSize, Int.MaxValue),
      1 -> getUInt256Gen(Int.MaxValue, UInt256.MaxValue)
    )

    val stateGen = for
      codeSize <- Gen.choose(0, 256)
      state <- getProgramStateGen(
        stackGen = getStackGen(valueGen = stackValueGen(codeSize)),
        codeGen = getByteStringGen(codeSize, codeSize, opcodeGen)
      )
    yield state

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (dest, _) = stateIn.stack.popped()
        if dest <= UInt256(Int.MaxValue) && stateIn.program.validJumpDestinations.contains(dest.toInt) then
          stateOut shouldEqual stateIn.withStack(stateOut.stack).goto(dest.toInt)
        else stateOut shouldEqual stateIn.withError(InvalidJump(dest))
      }
    }

    val code = Assembly(
      STOP,
      STOP,
      JUMPDEST,
      PUSH4,
      0xff,
      0xff,
      JUMPDEST.code,
      0xff
    ).code

    val List(validDest, insidePush) = code.indices.toList.filter(i => code(i) == JUMPDEST.code)
    val overflownDest = UInt256(Int.MaxValue) + 1 + validDest
    val invalidDest = validDest + 1
    val offLimitDest = code.size

    assert(overflownDest.toInt == validDest)
    assert(code(invalidDest) != JUMPDEST.code)

    val table = Table[UInt256, Boolean](
      ("destination", "isValid"),
      (validDest, true),
      (invalidDest, false),
      (insidePush, false),
      (offLimitDest, false),
      (overflownDest, false)
    )

    forAll(table) { (destination, isValid) =>
      val stackIn = Stack.of(destination)
      val stateSample = getProgramStateGen().sample.get
      val stateIn = stateWithCode(stateSample.copy(stack = stackIn), code)
      val stateOut = executeOp(op, stateIn)

      val expectedState =
        if isValid then stateIn.withStack(Stack.empty()).goto(destination.toInt)
        else stateIn.withError(InvalidJump(destination))

      stateOut shouldEqual expectedState
    }
  }

  test(JUMPI) { op =>
    // have about 1 in 2 opcodes be a JUMPDEST
    val opcodes = config.opCodes ++ List.fill(config.opCodes.size)(JUMPDEST)
    val opcodeGen = Gen.oneOf(opcodes).map(_.code)

    // 40% of conditionals arguments will be false (zero)
    // 80% of jump destinations arguments will be within codesize bound
    def stackValueGen(codeSize: UInt256): Gen[UInt256] = Gen.frequency(
      4 -> Gen.const(UInt256.Zero),
      4 -> getUInt256Gen(0, codeSize),
      1 -> getUInt256Gen(codeSize, Int.MaxValue),
      1 -> getUInt256Gen(Int.MaxValue, UInt256.MaxValue)
    )

    val stateGen = for
      codeSize <- Gen.choose(0, 256)
      state <- getProgramStateGen(
        stackGen = getStackGen(valueGen = stackValueGen(codeSize)),
        codeGen = getByteStringGen(codeSize, codeSize, opcodeGen)
      )
    yield state

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(dest, cond), _) = stateIn.stack.popped(2)
        val expectedState =
          if cond.isZero then stateIn.withStack(stateOut.stack).step()
          else if dest <= UInt256(Int.MaxValue) && stateIn.program.validJumpDestinations.contains(dest.toInt) then
            stateIn.withStack(stateOut.stack).goto(dest.toInt)
          else stateIn.withError(InvalidJump(dest))

        stateOut shouldEqual expectedState
      }
    }

    val code = Assembly(
      STOP,
      STOP,
      JUMPDEST,
      PUSH4,
      0xff,
      0xff,
      JUMPDEST.code,
      0xff
    ).code

    val List(validDest, insidePush) = code.indices.toList.filter(i => code(i) == JUMPDEST.code)
    val overflownDest = UInt256(Int.MaxValue) + 1 + validDest
    val invalidDest = validDest + 1
    val offLimitDest = code.size

    assert(overflownDest.toInt == validDest)
    assert(code(invalidDest) != JUMPDEST.code)

    val table = Table[UInt256, UInt256, Boolean](
      ("destination", "cond", "isValid"),
      (validDest, 1, true),
      (invalidDest, 42, false),
      (insidePush, UInt256.MaxValue, false),
      (offLimitDest, Int.MaxValue, false),
      (overflownDest, 2, false),
      (validDest, 0, true),
      (invalidDest, 0, false)
    )

    forAll(table) { (destination, cond, isValid) =>
      val stackIn = Stack.of(List(cond, destination)*)
      val stateSample = getProgramStateGen().sample.get
      val stateIn = stateWithCode(stateSample.copy(stack = stackIn), code)
      val stateOut = executeOp(op, stateIn)

      val expectedState =
        if cond.isZero then stateIn.withStack(Stack.empty()).step()
        else if isValid then stateIn.withStack(Stack.empty()).goto(destination.toInt)
        else stateIn.withError(InvalidJump(destination))

      stateOut shouldEqual expectedState
    }
  }

  test(JUMPDEST) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        stateOut shouldEqual stateIn.step()
      }
    }
  }

  test(pushOps*) { op =>
    val stateGen = getProgramStateGen(codeGen = getByteStringGen(0, 32))

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val bytes = stateIn.program.getBytes(stateIn.pc + 1, op.i + 1)
        val expectedStack = stateIn.stack.pushed(UInt256(bytes))
        val expectedState = stateIn.withStack(expectedStack).step(op.i + 2)
        stateOut shouldEqual expectedState
      }
    }
  }

  test(dupOps*) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val expectedStack = stateIn.stack.dupped(op.i)
        val expectedState = stateIn.withStack(expectedStack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(swapOps*) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val expectedStack = stateIn.stack.swapped(op.i + 1)
        val expectedState = stateIn.withStack(expectedStack).step()
        stateOut shouldEqual expectedState
      }
    }
  }

  test(logOps*) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(maxSize = 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, size, topics*), stack1) = stateIn.stack.popped(op.delta): @unchecked
        val (data, mem1) = stateIn.memory.loaded(offset, size)
        val logEntry = TxLogEntry(stateIn.env.ownerAddr, topics.map(_.bytes), data)
        val expectedState = stateIn.withStack(stack1).withMemory(mem1).withLog(logEntry).step()

        logEntry.logTopics.size shouldEqual op.i
        stateOut shouldEqual expectedState
      }
    }
  }

  test(RETURN) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(maxSize = 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, size), _) = stateIn.stack.popped(2)
        val (data, mem1) = stateIn.memory.loaded(offset, size)

        if size.isZero then mem1.size shouldBe stateIn.memory.size
        else mem1.size should be >= (offset + size).toInt

        val expectedState = stateIn.withStack(stateOut.stack).withMemory(mem1).withReturnData(data).halt
        stateOut shouldEqual expectedState
      }
    }
  }

  test(RETURNDATACOPY) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(memOffset, offset, size), _) = stateIn.stack.popped(3)

        if offset + size > stateIn.returnData.size then
          stateOut shouldEqual stateIn.withStack(stateOut.stack).withError(ReturnDataOverflow)
        else
          val (data, _) = stateIn.memory.loaded(offset, size)
          val (storedInMem, _) = stateOut.memory.loaded(memOffset, size)

          data shouldEqual storedInMem
          stateOut shouldEqual stateIn.withStack(stateOut.stack).withMemory(stateOut.memory).step()
      }
    }
  }

  test(REVERT) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(maxWord = UInt256(256)),
      memGen = getMemoryGen(maxSize = 256)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      withStackVerification(op, stateIn, stateOut) {
        val (Seq(offset, size), _) = stateIn.stack.popped(2)
        val (data, mem1) = stateIn.memory.loaded(offset, size)

        if size.isZero then mem1.size shouldBe stateIn.memory.size
        else mem1.size should be >= (offset + size).toInt

        val expectedState = stateIn.withStack(stateOut.stack).withMemory(mem1).revert(data)
        stateOut shouldEqual expectedState
      }
    }
  }

  test(INVALID) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)

      val expectedState = stateIn.withError(InvalidOpCode(op.code))
      stateOut shouldEqual expectedState
    }
  }

  test(SELFDESTRUCT) { op =>
    val stateGen = getProgramStateGen(
      stackGen = getStackGen(valueGen = getUInt256Gen().filter(_ != ownerAddr)),
      returnDataGen = getByteStringGen(0, 2)
    )

    forAll(stateGen) { stateIn =>
      val stateOut = executeOp(op, stateIn)
      withStackVerification(op, stateIn, stateOut) {
        val (refundAddr, stack1) = stateIn.stack.popped()
        val world1 = stateIn.world
          .transfer(stateIn.ownAddress, Address(refundAddr), stateIn.ownBalance)
        val expectedState = stateIn
          .withWorld(world1)
          .withAddressToDelete(stateIn.env.ownerAddr)
          .addAccessedAddress(Address(refundAddr))
          .withStack(stack1)
          .withReturnData(ByteString.empty)
          .halt
        stateOut shouldEqual expectedState
      }
    }

    // test Ether transfer on SELFDESTRUCT
    val table = Table[Address, UInt256, UInt256](
      ("refundAddr", "initialEther", "transferredEther"),
      (callerAddr, 1000, 1000),
      (ownerAddr, 1000, 0) // if the Ether is transferred to the about-to-be removed account, the Ether gets destroyed
    )

    forAll(table) { case (refundAddr, initialEther, transferredEther) =>
      val stackIn = Stack.of(refundAddr.toUInt256)
      val stateSample = getProgramStateGen().sample.get
      val initialWorld = stateSample.world
        .saveAccount(refundAddr, Account.empty())
        .saveAccount(ownerAddr, Account.empty().increaseBalance(initialEther))
      val stateIn = stateSample.copy(world = initialWorld, stack = stackIn)

      val stateOut = executeOp(op, stateIn)

      stateOut.addressesToDelete shouldEqual Set(ownerAddr)

      val ownerBalance = stateOut.world.getBalance(ownerAddr)
      ownerBalance shouldEqual 0

      val refundBalance = stateOut.world.getBalance(refundAddr)
      refundBalance shouldEqual transferredEther
    }
  }

  test(SELFBALANCE) { op =>
    forAll(getProgramStateGen()) { stateIn =>
      val stateOut = executeOp(op, stateIn)
      val balance = stateOut.ownBalance
      withStackVerification(op, stateIn, stateOut) {
        stateOut shouldEqual stateIn.withStack(stateIn.stack.pushed(balance)).step()
      }
    }
  }

  verifyAllOpCodesRegistered(except = CREATE, CREATE2, CALL, CALLCODE, DELEGATECALL, STATICCALL, SHL, SHR, SAR)

  test("sliceBytes helper") {
    def zeroes(i: Int): ByteString =
      ByteString(Array.fill[Byte](i)(0))

    val table = Table[Int, UInt256, UInt256, Int, ByteString => ByteString](
      ("dataSize", "sliceOffset", "sliceSize", "expectedSize", "expectedContentFn"),
      // both offset and size are greater than data size
      (0, 16, 32, 32, _ => zeroes(32)),
      // offset is within bounds, offset + size is greater than data size
      (20, 16, 32, 32, bs => bs.drop(16) ++ zeroes(28)),
      // offset + size are within bounds
      (64, 16, 31, 31, bs => bs.slice(16, 47)),
      // offset is greater than Int.MaxValue
      (64, Two ** 128, 32, 32, _ => zeroes(32)),
      // offset is within bounds, size is greater than Int.MaxValue
      (64, 16, Two ** 64 + 7, 48, bs => bs.drop(16)),
      // offset is within bounds, size is greater than Int.MaxValue and size.toInt > dataSize
      // this case a bit strange because we purposefully let size overflow when converting to Int
      // but sliceBytes is supposed to copy the behaviour of geth:
      // https://github.com/ethereum/go-ethereum/blob/5f7826270c9e87509fd7731ec64953a5e4761de0/core/vm/common.go#L42
      (64, 40, Two ** 64 + 124, 124, bs => bs.drop(40) ++ zeroes(100)),
      // both offset and size are greater than Int.MaxValue
      (64, Two ** 33, Two ** 96 + 13, 13, _ => zeroes(13))
    )

    forAll(table) { (dataSize, sliceOffset, sliceSize, expectedSize, expectedContentFn) =>
      val bytes = getByteStringGen(dataSize, dataSize).sample.get
      val slice = OpCode.sliceBytes(bytes, sliceOffset, sliceSize)

      slice.size shouldEqual expectedSize
      slice shouldEqual expectedContentFn(bytes)
    }
  }
