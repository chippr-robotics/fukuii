package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalacheck.Arbitrary
import org.scalacheck.Gen

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.ObjectGenerators
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.MemoryTestOps.*
import com.chipprbots.ethereum.vm.MockWorldState.*

import Fixtures.blockchainConfig

// scalastyle:off magic.number
object Generators extends ObjectGenerators:
  val testStackMaxSize = 32

  def getListGen[T](minSize: Int, maxSize: Int, genT: Gen[T]): Gen[List[T]] =
    Gen.choose(minSize, maxSize).flatMap(size => Gen.listOfN(size, genT))

  def getByteStringGen(minSize: Int, maxSize: Int, byteGen: Gen[Byte] = Arbitrary.arbitrary[Byte]): Gen[ByteString] =
    getListGen(minSize, maxSize, byteGen).map(l => ByteString(l.toArray))

  def getBigIntGen(min: BigInt = 0, max: BigInt = BigInt(2).pow(256) - 1): Gen[BigInt] =
    val mod = max - min
    val nBytes = mod.bitLength / 8 + 1
    for
      _ <- Arbitrary.arbitrary[Byte]
      bytes <- getByteStringGen(nBytes, nBytes)
      bigInt = (if mod > 0 then BigInt(bytes.toArray).abs % mod else BigInt(0)) + min
    yield bigInt

  def getUInt256Gen(min: UInt256 = UInt256(0), max: UInt256 = UInt256.MaxValue): Gen[UInt256] =
    getBigIntGen(min.toBigInt, max.toBigInt).map(UInt256(_))

  def getStackGen(
      minElems: Int = 0,
      maxElems: Int = testStackMaxSize,
      valueGen: Gen[UInt256] = getUInt256Gen(),
      maxSize: Int = testStackMaxSize
  ): Gen[Stack] =
    for
      size <- Gen.choose(minElems, maxElems)
      list <- Gen.listOfN(size, valueGen)
      stack = Stack.empty(maxSize)
    yield
      stack.push(list)
      stack

  def getStackGen(elems: Int, uint256Gen: Gen[UInt256]): Gen[Stack] =
    getStackGen(minElems = elems, maxElems = elems, uint256Gen)

  def getStackGen(elems: Int): Gen[Stack] =
    getStackGen(minElems = elems, maxElems = elems, getUInt256Gen())

  def getStackGen(elems: Int, maxUInt: UInt256): Gen[Stack] =
    getStackGen(minElems = elems, maxElems = elems, valueGen = getUInt256Gen(max = maxUInt), maxSize = testStackMaxSize)

  def getStackGen(maxWord: UInt256): Gen[Stack] =
    getStackGen(valueGen = getUInt256Gen(max = maxWord), maxSize = testStackMaxSize)

  def getMemoryGen(maxSize: Int = 0): Gen[Memory] =
    getByteStringGen(0, maxSize).map(Memory.empty.stored(0, _))

  def getStorageGen(maxSize: Int = 0, uint256Gen: Gen[UInt256] = getUInt256Gen()): Gen[MockStorage] =
    getListGen(0, maxSize, uint256Gen).map(MockStorage.fromSeq)

  val ownerAddr: Address = Address(0x123456)
  val callerAddr: Address = Address(0xabcdef)

  val exampleBlockHeader = BlockFixtures.ValidBlock.header

  // scalastyle:off
  def getProgramStateGen(
      stackGen: Gen[Stack] = getStackGen(),
      memGen: Gen[Memory] = getMemoryGen(),
      storageGen: Gen[MockStorage] = getStorageGen(),
      // The most a frame can hold: its gas is a signed 64-bit integer (spec 039 S2). It was 2^256 - 1 before.
      gasGen: Gen[BigInt] = Gen.const(BigInt(Long.MaxValue)),
      codeGen: Gen[ByteString] = getByteStringGen(0, 0),
      inputDataGen: Gen[ByteString] = getByteStringGen(0, 0),
      valueGen: Gen[UInt256] = getUInt256Gen(),
      blockNumberGen: Gen[UInt256] = getUInt256Gen(0, 300),
      evmConfig: EvmConfig = EvmConfig.PhoenixConfigBuilder(blockchainConfig),
      returnDataGen: Gen[ByteString] = getByteStringGen(0, 0),
      isTopHeader: Boolean = false
  ): Gen[PS] =
    for
      stack <- stackGen
      memory <- memGen
      storage <- storageGen
      gas <- gasGen
      code <- codeGen
      inputData <- inputDataGen
      value <- valueGen
      blockNumber <- blockNumberGen
      blockPlacement <- getUInt256Gen(0, blockNumber)
      returnData <- returnDataGen

      blockHeader = exampleBlockHeader.copy(number =
        BlockNumber(if isTopHeader then blockNumber.toBigInt else (blockNumber - blockPlacement).toBigInt)
      )

      world = MockWorldState(numberOfHashes = blockNumber - 1)
        .saveCode(ownerAddr, code)
        .saveStorage(ownerAddr, storage)
        .saveAccount(ownerAddr, Account.empty().increaseBalance(value))

      context: PC = ProgramContext(
        callerAddr = callerAddr,
        originAddr = callerAddr,
        recipientAddr = Some(ownerAddr),
        gasPrice = 0,
        startGas = gas,
        inputData = inputData,
        value = value,
        endowment = value,
        blockHeader = blockHeader,
        doTransfer = true,
        callDepth = 0,
        world = world,
        initialAddressesToDelete = Set(),
        evmConfig = evmConfig,
        originalWorld = world,
        warmAddresses = Set.empty,
        warmStorage = Set.empty
      )

      env = ExecEnv(context, code, ownerAddr)

      vm = new TestVM
    yield ProgramState(vm, context, env).withStack(stack).withMemory(memory).withReturnData(returnData)
