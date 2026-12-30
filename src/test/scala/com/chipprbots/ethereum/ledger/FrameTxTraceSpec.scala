package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.MonadicJValue.jvalueToMonadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.DebugTracingJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.DebugTracingService
import com.chipprbots.ethereum.jsonrpc.TraceService
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.CallTracer
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ExecutionTracer
import com.chipprbots.ethereum.vm.PrestateTracer
import com.chipprbots.ethereum.vm.StructLogTracer
import com.chipprbots.ethereum.vm.VmTracer

/** Frame transaction traces (execution-apis PR-909 @ 5ff22acc, `docs-api/docs/frame-transaction-traces.md`), read off
  * the real frame loop: `callTracer`, the Parity trace, `vmTrace`, the opcode logger and `prestateTracer` of a frame
  * transaction run through [[FrameTxExecutor]] and [[StxLedger.replayTransaction]] on the Bogotá world of
  * [[FrameTxExecutionSpec]]. The frame figures are the receipts' own, so each case reads its expectation from the
  * receipt as well as from the rules.
  */
// scalastyle:off magic.number
class FrameTxTraceSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val preparator =
    new BlockPreparator(setup.vm, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val header: BlockHeader = amsterdamHeader(50, 500)

  private val recipient = Address(Hex.decode("00000000000000000000000000000000000c0ffe"))
  private val Reverter = Address(Hex.decode("000000000000000000000000000000000000dead"))
  private val Toggle = Address(Hex.decode("0000000000000000000000000000000000070661"))
  private val Emitter = Address(Hex.decode("000000000000000000000000000000000000e171"))
  private val Relay = Address(Hex.decode("000000000000000000000000000000000000ae1a"))
  private val Payer = Address(Hex.decode("00000000000000000000000000000000000fa7e4"))
  private val Bystander = Address(Hex.decode("0000000000000000000000000000000000b1a5d3"))
  private val Accepting = Address(Hex.decode("000000000000000000000000000000000000acce"))
  private val Smart = Address(Hex.decode("00000000000000000000000000000000005a7a27"))
  private val EntryPoint = FrameTransaction.EntryPoint
  private val Initial = BigInt(10).pow(21)

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def withCode(w: InMemoryWorldStateProxy, a: Address, c: ByteString) =
    w.saveAccount(a, Account(nonce = UInt256(0), balance = UInt256(0), codeHash = CodeHash(kec256(c)))).saveCode(a, c)

  private def world: InMemoryWorldStateProxy =
    val base = InMemoryWorldStateProxy(
      setup.storagesInstance.storages.evmCodeStorage,
      setup.scratchState,
      (number: BigInt) => setup.blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      bogota.accountStartNonce,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota).noEmptyAccounts,
      ethCompatibleStorage = bogota.ethCompatibleStorage
    )
    val funded = base.saveAccount(senderAddress, Account(nonce = UInt256(0), balance = UInt256(Initial)))
    val smartCode = code("60035f5faa") // APPROVE(0, 0, EXECUTION_AND_PAYMENT)
    val smart = withCode(funded, Smart, smartCode)
      .saveAccount(
        Smart,
        Account(nonce = UInt256(0), balance = UInt256(Initial), codeHash = CodeHash(kec256(smartCode)))
      )
    val withToggle = withCode(smart, Toggle, code("5f35600155")) // SSTORE(1, calldata word 0)
    val withEmitter = withCode(withToggle, Emitter, code("5f5fa000")) // LOG0(0, 0); STOP
    val withReverter = withCode(withEmitter, Reverter, code("5f5ffd"))
    // CALL(gas 0xffff, recipient, value 1, no data, no output); STOP: a nested CALL that carries value
    val relayCode = code("6000600060006000" + "6001" + "73" + Hex.toHexString(recipient.bytes.toArray) + "61fffff100")
    val withRelay = withCode(withReverter, Relay, relayCode)
      .saveAccount(Relay, Account(nonce = UInt256(0), balance = UInt256(10), codeHash = CodeHash(kec256(relayCode))))
    val payCode = code("60015f5faa") // APPROVE(0, 0, PAYMENT)
    val withPayer = withCode(withRelay, Payer, payCode)
      .saveAccount(Payer, Account(nonce = UInt256(0), balance = UInt256(Initial), codeHash = CodeHash(kec256(payCode))))
    withPayer
      .saveAccount(Bystander, Account(nonce = UInt256(0), balance = UInt256(5)))
      .saveAccount(Address(header.beneficiary), Account(nonce = UInt256(0), balance = UInt256(1)))

  private def frame(mode: Long, flags: Long, target: Option[Address], exec: BigInt, state: BigInt, value: BigInt = 0) =
    Frame(mode, flags, target, exec, state, value, ByteString.empty)

  private val proofPlaceholder = Frame(
    Frame.ModeProof,
    0,
    Some(FrameTransaction.Secp256k1Verifier),
    10000,
    0,
    0,
    FrameTransaction.encodeClaim(FrameTransaction.addressKey(senderAddress), ByteString(new Array[Byte](32))) ++
      ByteString(new Array[Byte](65))
  )
  private val selfApprove = frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, None, 5000, 200000)

  private def tx(frames: Vector[Frame]) = FrameTransaction(
    chainId = bogota.chainId.value,
    nonceKeys = Vector.empty,
    nonce = 0,
    sender = senderAddress,
    frames = frames,
    maxFee = BigInt(10).pow(15),
    maxPriorityFeePerGas = 1,
    blobVersionedHashes = Nil
  )

  private def signed(frames: Vector[Frame]): FrameTransaction =
    val unsigned = tx(frames)
    val sig = ECDSASignature.sign(FrameTransaction.signatureHash(unsigned).toArray, senderKeyPair)
    val proof = ByteString((sig.v - 27).toByte) ++ ByteString(UInt256(sig.r).bytes.toArray) ++
      ByteString(UInt256(sig.s).bytes.toArray)
    tx(frames.head.copy(data = frames.head.data.take(66) ++ proof) +: frames.tail)

  /** The frame loop, with `tracer` riding on a VM of its own, exactly as a trace replay runs it. */
  private def traced(t: FrameTransaction, tracer: ExecutionTracer, w: InMemoryWorldStateProxy = world) =
    FrameTxExecutor
      .execute(preparator, new VMImpl(Some(tracer)), t, header, w, None)(using bogota)
      .fold(e => fail(s"invalid: $e"), identity)

  private def hex(n: BigInt): JValue = JString("0x" + n.toString(16))
  private def addr(a: Address): JValue = JString("0x" + Hex.toHexString(a.bytes.toArray))
  private def calls(j: JValue): List[JValue] = (j \ "calls") match
    case JArray(cs) => cs
    case _          => Nil

  private val send = frame(Frame.ModeSender, 0, Some(recipient), 10000, 200000, value = 1)

  // ── callTracer ──

  "callTracer on a frame transaction" should "root a CALL from the sender to ENTRY_POINT with the transaction's gas and the receipt's" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val t = signed(Vector(proofPlaceholder, selfApprove, send))
    val tracer = new CallTracer()
    val out = traced(t, tracer)
    val j = tracer.getResult
    j \ "type" shouldBe JString("CALL")
    j \ "from" shouldBe addr(senderAddress)
    j \ "to" shouldBe addr(EntryPoint)
    j \ "value" shouldBe JString("0x0")
    j \ "input" shouldBe JString("0x")
    j \ "gas" shouldBe hex(FrameTransaction.maxGas(t))
    j \ "gasUsed" shouldBe hex(out.result.gasUsed)
    j \ "error" shouldBe JNothing // every frame succeeded: receipt status 1
    calls(j).size shouldBe t.frames.size // exactly one entry per frame, in frame order
  }

  it should "render each frame from the transaction and its receipt: static type, caller, target, gas limit and execution gas" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val t = signed(Vector(proofPlaceholder, selfApprove, send))
    val tracer = new CallTracer()
    val out = traced(t, tracer)
    val cs = calls(tracer.getResult)
    // the proof frame: a pure (static) context, called by ENTRY_POINT, charged its whole limit; no value
    cs(0) \ "type" shouldBe JString("STATICCALL")
    cs(0) \ "from" shouldBe addr(EntryPoint)
    cs(0) \ "to" shouldBe addr(FrameTransaction.Secp256k1Verifier)
    cs(0) \ "value" shouldBe JNothing
    cs(0) \ "gas" shouldBe hex(10000)
    cs(0) \ "gasUsed" shouldBe hex(10000)
    cs(0) \ "input" shouldBe JString("0x" + Hex.toHexString(t.frames.head.data.toArray))
    // a VERIFY frame whose target is the sender, run as default code: a STATICCALL, no EVM, no output
    cs(1) \ "type" shouldBe JString("STATICCALL")
    cs(1) \ "from" shouldBe addr(EntryPoint)
    cs(1) \ "to" shouldBe addr(senderAddress)
    cs(1) \ "gas" shouldBe hex(5000)
    cs(1) \ "gasUsed" shouldBe hex(out.frames(1).executionGasUsed)
    cs(1) \ "output" shouldBe JNothing
    cs(1) \ "calls" shouldBe JNothing
    // a SENDER frame: a CALL from the sender, with its value
    cs(2) \ "type" shouldBe JString("CALL")
    cs(2) \ "from" shouldBe addr(senderAddress)
    cs(2) \ "to" shouldBe addr(recipient)
    cs(2) \ "value" shouldBe hex(1)
    cs(2) \ "gas" shouldBe hex(10000)
    cs(2) \ "gasUsed" shouldBe hex(out.frames(2).executionGasUsed)
    cs.foreach(c => c \ "error" shouldBe JNothing)
  }

  it should "show a reverted SENDER frame with its error, and a root failed to match the receipt (the PR-909 example's shape)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val revert = frame(Frame.ModeSender, 0, Some(Reverter), 10000, 0)
    val t = signed(Vector(proofPlaceholder, selfApprove, revert))
    val tracer = new CallTracer()
    val out = traced(t, tracer)
    out.frames.map(_.status) shouldBe Vector(1, 1, 0)
    val j = tracer.getResult
    (j \ "error") shouldBe a[JString] // the receipt's single status is 0
    j \ "gasUsed" shouldBe hex(out.result.gasUsed)
    val cs = calls(j)
    cs(2) \ "type" shouldBe JString("CALL")
    cs(2) \ "error" shouldBe JString("execution reverted")
    cs(2) \ "gasUsed" shouldBe hex(out.frames(2).executionGasUsed)
    cs(0) \ "error" shouldBe JNothing
    cs(1) \ "error" shouldBe JNothing
  }

  it should "give an exceptional halt the frame's whole limit and the VM's error" taggedAs (UnitTest, RPCTest) in {
    val oog = frame(Frame.ModeSender, 0, Some(Toggle), 3200, 200000) // cold entry 3,000, then SSTORE runs out
    val t = signed(Vector(proofPlaceholder, selfApprove, oog))
    val tracer = new CallTracer()
    val out = traced(t, tracer)
    out.frames(2).status shouldBe 0
    out.frames(2).executionGasUsed shouldBe BigInt(3200)
    val c = calls(tracer.getResult)(2)
    c \ "error" shouldBe JString("out of gas")
    c \ "gas" shouldBe hex(3200)
    c \ "gasUsed" shouldBe hex(3200)
  }

  it should "render a frame that succeeds without entering the EVM from the transaction fields: no output, no calls" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val nothing = frame(Frame.ModeSender, 0, Some(recipient), 10000, 0) // an address with no code, no value
    val t = signed(Vector(proofPlaceholder, selfApprove, nothing))
    val tracer = new CallTracer()
    traced(t, tracer)
    val c = calls(tracer.getResult)(2)
    c \ "type" shouldBe JString("CALL")
    c \ "to" shouldBe addr(recipient)
    c \ "output" shouldBe JNothing
    c \ "calls" shouldBe JNothing
    c \ "error" shouldBe JNothing
  }

  it should "show a skipped frame as `frame skipped` with gasUsed 0, and keep a rolled-back frame at status 1 with no error and no logs" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val emit = frame(Frame.ModeSender, Frame.AtomicBatchFlag, Some(Emitter), 10000, 0)
    val revert = frame(Frame.ModeSender, Frame.AtomicBatchFlag, Some(Reverter), 10000, 0)
    val last = frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0)
    val t = signed(Vector(proofPlaceholder, selfApprove, emit, revert, last))
    val tracer = new CallTracer(withLog = true)
    val out = traced(t, tracer)
    out.frames.map(_.status) shouldBe Vector(1, 1, 1, 0, 2)
    out.frames(2).logs shouldBe empty // rolled back with the batch
    val cs = calls(tracer.getResult)
    cs(2) \ "error" shouldBe JNothing // status 1 in the receipt
    cs(2) \ "logs" shouldBe JNothing // the LOG ran, but the batch took it back
    cs(2) \ "gasUsed" shouldBe hex(out.frames(2).executionGasUsed) // execution gas is kept
    cs(3) \ "error" shouldBe JString("execution reverted")
    cs(4) \ "error" shouldBe JString("frame skipped")
    cs(4) \ "gasUsed" shouldBe hex(0)
    cs(4) \ "calls" shouldBe JNothing
  }

  it should "show a frame's logs, with withLog, exactly as its receipt has them" taggedAs (UnitTest, RPCTest) in {
    val emit = frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0)
    val t = signed(Vector(proofPlaceholder, selfApprove, emit))
    val tracer = new CallTracer(withLog = true)
    val out = traced(t, tracer)
    out.frames(2).logs.size shouldBe 1
    val JArray(logs) = calls(tracer.getResult)(2) \ "logs": @unchecked
    logs.size shouldBe 1
    logs.head \ "address" shouldBe addr(Emitter)

    val quiet = new CallTracer(withLog = false)
    traced(t, quiet)
    calls(quiet.getResult)(2) \ "logs" shouldBe JNothing
  }

  it should "keep the logs of a frame that succeeded when a later frame fails the transaction" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val emit = frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0)
    val revert = frame(Frame.ModeSender, 0, Some(Reverter), 10000, 0)
    val t = signed(Vector(proofPlaceholder, selfApprove, emit, revert))
    val tracer = new CallTracer(withLog = true)
    val out = traced(t, tracer)
    out.frames(2).logs.size shouldBe 1 // the receipt keeps the successful frame's log
    val j = tracer.getResult
    (j \ "error") shouldBe a[JString]
    calls(j)(2) \ "logs" \ "address" shouldBe JArray(List(addr(Emitter)))
    calls(j)(3) \ "logs" shouldBe JNothing
  }

  it should "keep the frame entries and drop the calls below them with onlyTopCall" taggedAs (UnitTest, RPCTest) in {
    val t = signed(Vector(proofPlaceholder, selfApprove, frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0)))
    val tracer = new CallTracer(onlyTopCall = true, withLog = true)
    traced(t, tracer)
    val cs = calls(tracer.getResult)
    cs.size shouldBe 3
    cs(2) \ "calls" shouldBe JNothing
    (cs(2) \ "logs") shouldBe a[JArray]
  }

  it should "run a smart account's VERIFY frame in the EVM and show it as a STATICCALL with its own output" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val verify = frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, None, 5000, 0)
    val t = tx(Vector(verify, send)).copy(sender = Smart)
    val tracer = new CallTracer()
    val out = traced(t, tracer)
    val cs = calls(tracer.getResult)
    cs(0) \ "type" shouldBe JString("STATICCALL")
    cs(0) \ "from" shouldBe addr(EntryPoint)
    cs(0) \ "to" shouldBe addr(Smart)
    cs(0) \ "gasUsed" shouldBe hex(out.frames.head.executionGasUsed)
    out.payer shouldBe Smart
  }

  // ── an invalid transaction has no trace ──

  "A frame transaction that is invalid" should "make a replay fail with an error, not leave a trace" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val t = tx(Vector(selfApprove)) // no proof frame: the default code cannot approve
    val thrown = intercept[InvalidFrameTransaction] {
      preparator.executeTransaction(SignedTransaction(t), senderAddress, header, world, None, Some(new CallTracer()))(
        using bogota
      )
    }
    thrown.getMessage should include("VERIFY frame 0 failed")
  }

  "A block trace entry for an invalid frame transaction" should "carry the error and no result" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val entry = DebugTracingJsonMethodsImplicits.encodeTxTraceResult(
      DebugTracingService.TxTraceResult(ByteString(1, 2), JNull, Some("frame transaction is invalid on replay"))
    )
    entry \ "error" shouldBe JString("frame transaction is invalid on replay")
    entry \ "result" shouldBe JNothing
    entry \ "txHash" shouldBe JString("0x0102")
  }

  // ── opcode logger, vmTrace, prestateTracer, Parity ──

  private val smartTx = tx(
    Vector(frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, None, 5000, 0), send)
  ).copy(sender = Smart)

  "The opcode logger on a frame transaction" should "list the steps of the frames that ran code, at depth 1, with the receipt's gas" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val tracer = new StructLogTracer()
    val out = traced(smartTx, tracer)
    tracer.gas shouldBe out.result.gasUsed
    tracer.failed shouldBe false
    tracer.getSteps.nonEmpty shouldBe true
    tracer.getSteps.map(_.depth).toSet shouldBe Set(1)
  }

  it should "report failed when the receipt's status is 0" taggedAs (UnitTest, RPCTest) in {
    val t = signed(Vector(proofPlaceholder, selfApprove, frame(Frame.ModeSender, 0, Some(Reverter), 10000, 0)))
    val tracer = new StructLogTracer()
    val out = traced(t, tracer)
    out.frames.last.status shouldBe 0
    tracer.failed shouldBe true
    tracer.gas shouldBe out.result.gasUsed
  }

  "vmTrace on a frame transaction" should "have code 0x and one synthetic operation per frame that entered the EVM" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val tracer = new VmTracer()
    val out = traced(smartTx, tracer)
    val j = tracer.getResult
    j \ "code" shouldBe JString("0x")
    val JArray(ops) = j \ "ops": @unchecked
    ops.size shouldBe 1 // the SENDER frame to an empty recipient never enters the EVM
    ops.head \ "pc" shouldBe JInt(0) // the frame index
    ops.head \ "op" shouldBe JString("STATICCALL")
    ops.head \ "cost" shouldBe JInt(5000)
    ops.head \ "ex" \ "used" shouldBe JInt(BigInt(5000) - out.frames.head.executionGasUsed)
    ops.head \ "ex" \ "push" shouldBe JArray(Nil)
    ops.head \ "ex" \ "mem" shouldBe JNull
    ops.head \ "ex" \ "store" shouldBe JNull
    (ops.head \ "sub" \ "ops") shouldBe a[JArray]
  }

  "prestateTracer on a frame transaction" should "include the sender, the beneficiary, a codeless target that never ran and a payer that is not the sender, and not ENTRY_POINT" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val w = world
    val idle = frame(Frame.ModeSender, 0, Some(Bystander), 10000, 0) // default code, no value: never enters the EVM
    val t = signed(
      Vector(
        proofPlaceholder,
        selfApprove.copy(flags = Frame.ApproveExecution, stateLimit = 0),
        frame(Frame.ModeVerify, Frame.ApprovePayment, Some(Payer), 5000, 0),
        idle
      )
    )
    val tracer = new PrestateTracer[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](w)
    val out = traced(t, tracer, w)
    out.payer shouldBe Payer
    val JObject(fields) = tracer.getResult: @unchecked
    val keys = fields.map(_._1).toSet
    def key(a: Address) = "0x" + Hex.toHexString(a.bytes.toArray)
    keys should contain(key(senderAddress))
    keys should contain(key(Address(header.beneficiary)))
    keys should contain(key(Bystander))
    keys should contain(key(Payer))
    keys should not contain key(EntryPoint)
    keys should not contain key(FrameTransaction.Secp256k1Verifier) // claim-only: no state, not in the BAL
  }

  it should "include a smart sender and leave ENTRY_POINT out" taggedAs (UnitTest, RPCTest) in {
    val w = world
    val tracer = new PrestateTracer[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](w)
    traced(smartTx, tracer, w)
    val JObject(fields) = tracer.getResult: @unchecked
    val keys = fields.map(_._1).toSet
    keys should contain("0x" + Hex.toHexString(Smart.bytes.toArray))
    keys should not contain ("0x" + Hex.toHexString(EntryPoint.bytes.toArray))
  }

  "The Parity trace of a frame transaction" should "put the root at [] and frame i at [i] with PR-909's results and errors" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val revert = frame(Frame.ModeSender, 0, Some(Reverter), 10000, 0)
    val oog = frame(Frame.ModeSender, 0, Some(Toggle), 3200, 200000)
    val nothing = frame(Frame.ModeSender, 0, Some(recipient), 10000, 0)
    val t = signed(Vector(proofPlaceholder, selfApprove, revert, oog, nothing))
    val tracer = new CallTracer()
    val out = traced(t, tracer)
    val flat = TraceService.flattenCallTree(tracer.getResult, ByteString(1), 0, ByteString(2), 50, frameTx = true)
    flat.size shouldBe 6
    def at(path: List[Int]) = flat.find(e => (e \ "traceAddress") == JArray(path.map(JInt(_)))).get
    val root = at(Nil)
    root \ "action" \ "callType" shouldBe JString("call")
    root \ "action" \ "to" shouldBe addr(EntryPoint)
    root \ "action" \ "gas" shouldBe hex(FrameTransaction.maxGas(t))
    root \ "result" \ "gasUsed" shouldBe hex(out.result.gasUsed)
    root \ "subtraces" shouldBe JInt(5)
    (root \ "error") shouldBe a[JString] // status 0; the result is kept
    // a proof frame: staticcall, value 0x0
    at(List(0)) \ "action" \ "callType" shouldBe JString("staticcall")
    at(List(0)) \ "action" \ "value" shouldBe JString("0x0")
    // a revert keeps its result, and its error is `Reverted`
    at(List(2)) \ "error" shouldBe JString("Reverted")
    at(List(2)) \ "result" \ "gasUsed" shouldBe hex(out.frames(2).executionGasUsed)
    // an exceptional halt has an error and no result
    at(List(3)) \ "error" shouldBe JString("out of gas")
    at(List(3)) \ "result" shouldBe JNull
    // a frame that succeeds without entering the EVM has its result, with output 0x
    at(List(4)) \ "result" \ "output" shouldBe JString("0x")
    at(List(4)) \ "error" shouldBe JNothing
  }

  // ── a block of a frame transaction and a legacy one ──

  "A block trace over a frame transaction and a legacy one" should "trace each as its own kind, on the world the first leaves" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val configBuilder = new BlockchainConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
      implicit override def blockchainConfig: BlockchainConfig = bogota
    val ledger =
      new StxLedger(setup.blockchainReader, setup.storagesInstance.storages.evmCodeStorage, preparator, configBuilder)
    val frameStx = SignedTransactionWithSender(
      SignedTransaction(signed(Vector(proofPlaceholder, selfApprove, send))),
      senderAddress
    )
    val legacy = SignedTransactionWithSender(
      SignedTransaction.sign(
        LegacyTransaction(1, GasPrice(100), GasAmount(21000), Some(recipient), 1, ByteString.empty),
        senderKeyPair,
        Some(bogota.chainId.value)
      ),
      senderAddress
    )
    val first = new CallTracer()
    val r1 = ledger.replayTransaction(frameStx, header, world, Some(first))
    val second = new CallTracer()
    ledger.replayTransaction(legacy, header, r1.worldState, Some(second))

    val f = first.getResult
    f \ "to" shouldBe addr(EntryPoint)
    calls(f).size shouldBe 3
    val l = second.getResult
    l \ "from" shouldBe addr(senderAddress)
    l \ "to" shouldBe addr(recipient)
    l \ "gasUsed" shouldBe hex(21000)
    calls(l) shouldBe Nil
    // the opcode logger agrees with the receipt on the same transaction
    val logger = new StructLogTracer()
    val r = ledger.replayTransaction(frameStx, header, world, Some(logger))
    logger.gas shouldBe r.gasUsed
    logger.failed shouldBe false
  }

  // ── EIP-7708 transfer logs are in the trace, in the receipt's order ──

  private def logTuple(l: JValue): (JValue, JValue, JValue) = (l \ "address", l \ "topics", l \ "data")
  private def receiptTuple(l: TxLogEntry): (JValue, JValue, JValue) =
    (
      addr(l.loggerAddress),
      JArray(l.logTopics.map(t => JString("0x" + Hex.toHexString(t.toArray))).toList),
      JString("0x" + Hex.toHexString(l.data.toArray))
    )

  /** Every log of a call and of the calls below it, in emission order (by `index`). */
  private def logsUnder(call: JValue): List[JValue] =
    def collect(c: JValue): List[JValue] =
      val own = (c \ "logs") match
        case JArray(ls) => ls
        case _          => Nil
      own ::: calls(c).flatMap(collect)
    collect(call).sortBy { l =>
      val JString(i) = l \ "index": @unchecked
      BigInt(i.drop(2), 16)
    }

  "The EIP-7708 transfer log of a value transfer" should "be in a SENDER frame's trace, ahead of the frame's own logs, as the receipt has it" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val valueToEmitter = frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0, value = 1)
    val t = signed(Vector(proofPlaceholder, selfApprove, valueToEmitter))
    val tracer = new CallTracer(withLog = true)
    val out = traced(t, tracer)
    val receiptLogs = out.frames(2).logs
    receiptLogs.size shouldBe 2 // the transfer, then the LOG0
    receiptLogs.head.loggerAddress shouldBe Address(Hex.decode("fffffffffffffffffffffffffffffffffffffffe"))
    val traced2 = logsUnder(calls(tracer.getResult)(2))
    traced2.map(logTuple) shouldBe receiptLogs.map(receiptTuple)
    traced2.map(_ \ "index") shouldBe List(hex(0), hex(1))
  }

  it should "be in the trace of a SENDER frame that runs no code (default code)" taggedAs (UnitTest, RPCTest) in {
    val t = signed(Vector(proofPlaceholder, selfApprove, send))
    val tracer = new CallTracer(withLog = true)
    val out = traced(t, tracer)
    out.frames(2).logs.size shouldBe 1
    logsUnder(calls(tracer.getResult)(2)).map(logTuple) shouldBe out.frames(2).logs.map(receiptTuple)
  }

  it should "be in the nested call that carries the value, and the frame's logs equal the receipt's" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val viaRelay = frame(Frame.ModeSender, 0, Some(Relay), 50000, 200000)
    val t = signed(Vector(proofPlaceholder, selfApprove, viaRelay))
    val tracer = new CallTracer(withLog = true)
    val out = traced(t, tracer)
    out.frames(2).status shouldBe 1
    out.frames(2).logs.size shouldBe 1
    val frameJson = calls(tracer.getResult)(2)
    (frameJson \ "logs") shouldBe JNothing // the call that moved the value owns the log
    val nested = calls(frameJson).head
    nested \ "to" shouldBe addr(recipient)
    nested \ "value" shouldBe hex(1)
    logsUnder(nested).map(logTuple) shouldBe out.frames(2).logs.map(receiptTuple)
    logsUnder(frameJson).map(logTuple) shouldBe out.frames(2).logs.map(receiptTuple)
  }

  it should "be in a plain Amsterdam value transfer's trace, as a non-frame transaction" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val ledger = ledgerOver(bogota)
    val legacy = SignedTransactionWithSender(
      SignedTransaction.sign(
        LegacyTransaction(0, GasPrice(100), GasAmount(100000), Some(Bystander), 1, ByteString.empty),
        senderKeyPair,
        Some(bogota.chainId.value)
      ),
      senderAddress
    )
    val tracer = new CallTracer(withLog = true)
    val r = ledger.replayTransaction(legacy, header, world, Some(tracer))
    r.vmError shouldBe None
    r.logs.size shouldBe 1
    logsUnder(tracer.getResult).map(logTuple) shouldBe r.logs.map(receiptTuple)
  }

  private def ledgerOver(config: BlockchainConfig): StxLedger =
    val configBuilder = new BlockchainConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
      implicit override def blockchainConfig: BlockchainConfig = config
    new StxLedger(setup.blockchainReader, setup.storagesInstance.storages.evmCodeStorage, preparator, configBuilder)

  // ── the error of a frame that failed is the arm's own, never inferred from its gas ──

  "The error of a frame that failed" should "name the arm that ended it" taggedAs (UnitTest, RPCTest) in {
    def errorOf(f: Frame): (JValue, FrameReceipt) =
      val t = signed(Vector(proofPlaceholder, selfApprove, f))
      val tracer = new CallTracer()
      val out = traced(t, tracer)
      (calls(tracer.getResult)(2) \ "error", out.frames(2))
    val (shortBalance, r1) =
      errorOf(frame(Frame.ModeSender, 0, Some(recipient), 10000, 200000, value = BigInt(10).pow(30)))
    shortBalance shouldBe JString("insufficient balance for transfer")
    r1.executionGasUsed should be < BigInt(10000) // a revert at the entry access, not a halt
    errorOf(frame(Frame.ModeSender, 0, Some(FrameTransaction.Secp256k1Verifier), 10000, 0))._1 shouldBe
      JString("call to a protocol verifier")
    errorOf(frame(Frame.ModeSender, 0, Some(recipient), 10000, 0, value = 1))._1 shouldBe
      JString("out of state gas") // the new account's state gas is over the frame's state limit
    errorOf(frame(Frame.ModeSender, 0, Some(recipient), 100, 0))._1 shouldBe JString("out of gas") // entry access
    errorOf(frame(Frame.ModeSender, 0, Some(Reverter), 10000, 0))._1 shouldBe JString("execution reverted")
    errorOf(frame(Frame.ModeSender, 0, Some(Toggle), 3200, 200000))._1 shouldBe JString("out of gas")
  }

  // ── a contract verifier and a precompile target ──

  "A contract-verifier proof frame" should "enter the EVM: a STATICCALL from ENTRY_POINT with the identity precompile call nested, one vmTrace operation and opcode steps" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val contractProof = Frame(
      Frame.ModeProof,
      0,
      Some(Accepting),
      50000,
      0,
      0,
      FrameTransaction.encodeClaim(UInt256(1).bytes, UInt256(0x22).bytes) ++ code("beef")
    )
    def w = withCode(world, Accepting, code("5f5f5f5f60045afa5000")) // STATICCALL the identity precompile; STOP
    val t = signed(Vector(proofPlaceholder, contractProof, selfApprove))

    val call = new CallTracer()
    val out = traced(t, call, w)
    out.frames(1).executionGasUsed shouldBe BigInt(50000) // charged its whole limit
    val c = calls(call.getResult)(1)
    c \ "type" shouldBe JString("STATICCALL")
    c \ "from" shouldBe addr(EntryPoint)
    c \ "to" shouldBe addr(Accepting)
    c \ "gas" shouldBe hex(50000)
    c \ "gasUsed" shouldBe hex(50000)
    c \ "input" shouldBe JString("0x" + Hex.toHexString(contractProof.data.toArray)) // the raw frame data
    calls(c).map(_ \ "type") shouldBe List(JString("STATICCALL"))
    calls(c).head \ "to" shouldBe addr(Address(4))

    val vm = new VmTracer()
    traced(t, vm, w)
    val JArray(ops) = vm.getResult \ "ops": @unchecked
    ops.map(_ \ "pc") shouldBe List(JInt(1)) // the frame index; the native protocol verifier of frame 0 is no operation
    ops.head \ "op" shouldBe JString("STATICCALL")
    ops.head \ "cost" shouldBe JInt(50000)
    ops.head \ "ex" \ "used" shouldBe JInt(0)

    val steps = new StructLogTracer()
    traced(t, steps, w)
    steps.getSteps.nonEmpty shouldBe true
    steps.getSteps.map(_.depth).toSet should contain(1)
  }

  "A frame that targets a precompile" should "enter the EVM and show the precompile's output" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val identity = Frame(Frame.ModeSender, 0, Some(Address(4)), 10000, 0, 0, ByteString(0x12, 0x34))
    val t = signed(Vector(proofPlaceholder, selfApprove, identity))
    val call = new CallTracer()
    traced(t, call)
    val c = calls(call.getResult)(2)
    c \ "to" shouldBe addr(Address(4))
    c \ "output" shouldBe JString("0x1234")
    val vm = new VmTracer()
    traced(t, vm)
    val JArray(ops) = vm.getResult \ "ops": @unchecked
    ops.map(_ \ "pc") shouldBe List(JInt(2))
  }

  // ── tracing observes and changes nothing ──

  "A traced frame transaction" should "settle exactly as the untraced one: world, receipts, gas and payer" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val batchEmit = frame(Frame.ModeSender, Frame.AtomicBatchFlag, Some(Emitter), 10000, 0)
    val batchRevert = frame(Frame.ModeSender, Frame.AtomicBatchFlag, Some(Reverter), 10000, 0)
    val last = frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0)
    val cases = Seq(
      "smart account" -> smartTx,
      "rolled-back batch" -> signed(Vector(proofPlaceholder, selfApprove, batchEmit, batchRevert, last)),
      "out of gas" -> signed(
        Vector(proofPlaceholder, selfApprove, frame(Frame.ModeSender, 0, Some(Toggle), 3200, 200000))
      ),
      "value SENDER frame" -> signed(
        Vector(proofPlaceholder, selfApprove, frame(Frame.ModeSender, 0, Some(Emitter), 10000, 0, value = 1))
      ),
      "paymaster" -> signed(
        Vector(
          proofPlaceholder,
          selfApprove.copy(flags = Frame.ApproveExecution, stateLimit = 0),
          frame(Frame.ModeVerify, Frame.ApprovePayment, Some(Payer), 5000, 0),
          send
        )
      )
    )
    for (name, t) <- cases do
      withClue(name) {
        def untraced = FrameTxExecutor
          .execute(preparator, setup.vm, t, header, world, None)(using bogota)
          .fold(e => fail(s"invalid: $e"), identity)
        def tracedRun = traced(t, new CallTracer(withLog = true))
        val (a, b) = (untraced, tracedRun)
        b.result.worldState.rootOnceSaved shouldBe a.result.worldState.rootOnceSaved
        b.frames shouldBe a.frames
        b.result.gasUsed shouldBe a.result.gasUsed
        b.result.executionGasUsed shouldBe a.result.executionGasUsed
        b.result.stateGasUsed shouldBe a.result.stateGasUsed
        b.payer shouldBe a.payer
        // the opcode logger observes just as little
        traced(t, new StructLogTracer()).result.worldState.rootOnceSaved shouldBe a.result.worldState.rootOnceSaved
      }
  }

  // ── a block whose first transaction is an invalid frame transaction ──

  "A block with an invalid frame transaction and a legacy one" should "trace the legacy one after the error entry, in trace_block" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    import cats.effect.unsafe.implicits.global
    val persisted = InMemoryWorldStateProxy.persistState(world)
    val parent = amsterdamHeader(49, 490).copy(stateRoot = TrieRoot(persisted.stateRootHash))
    val invalid = SignedTransaction(tx(Vector(selfApprove))) // no proof: the default code cannot approve
    val legacy = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(100), GasAmount(21000), Some(recipient), 1, ByteString.empty),
      senderKeyPair,
      Some(bogota.chainId.value)
    )
    val block = Block(
      amsterdamHeader(50, 500).copy(parentHash = parent.hash),
      BlockBody(Seq(invalid, legacy), Nil)
    )
    setup.holdState(Block(parent, BlockBody.empty), ChainWeight.totalDifficultyOnly(1))
    setup.blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(2), true)

    val ledger = ledgerOver(bogota)
    val service = new TraceService(
      setup.blockchain,
      setup.blockchainReader,
      setup.mining,
      ledger,
      setup.storagesInstance.storages.transactionMappingStorage,
      chainConfig = bogota
    )
    val response = service.traceBlock(TraceService.TraceBlockRequest(BlockParam.WithNumber(50))).unsafeRunSync()
    val traces = response.fold(e => fail(s"trace_block failed: $e"), _.traces)
    traces.head \ "error" shouldBe a[JString]
    traces.head \ "transactionPosition" shouldBe JInt(0)
    val legacyTrace = traces.tail
    legacyTrace.size shouldBe 1
    legacyTrace.head \ "transactionPosition" shouldBe JInt(1)
    legacyTrace.head \ "action" \ "to" shouldBe addr(recipient)
    legacyTrace.head \ "error" shouldBe JNothing

    // debug_traceChain gives the invalid one the error entry debug_traceBlockByNumber gives it, and traces the other
    val debug = new DebugTracingService(
      setup.blockchain,
      setup.blockchainReader,
      setup.mining,
      ledger,
      setup.storagesInstance.storages.transactionMappingStorage,
      chainConfig = bogota
    )
    val callTracer = DebugTracingService.TraceConfig(Some("callTracer"))
    val ofBlock = debug
      .traceBlockByNumber(
        DebugTracingService.TraceBlockByNumberRequest(BlockParam.WithNumber(50), callTracer)
      )
      .unsafeRunSync()
      .fold(e => fail(s"traceBlock failed: $e"), DebugTracingJsonMethodsImplicits.debug_traceBlockByNumber.encodeJson)
    val ofChain = debug
      .traceChainBlockRange(BlockParam.WithNumber(49), BlockParam.WithNumber(50), callTracer)
      .unsafeRunSync()
      .fold(e => fail(s"traceChain failed: $e"), DebugTracingJsonMethodsImplicits.debug_traceChain.encodeJson)
    val chained = (ofChain(0) \ "traces").children
    chained.head \ "error" shouldBe a[JString]
    chained.head shouldBe ofBlock(0)
    chained(1) shouldBe ofBlock(1) \ "result"
    chained(1) \ "gasUsed" shouldBe JString("0x5208")

    // the world before the legacy transaction is the world before the block: the invalid one changed nothing
    val txs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)(using
      bogota
    )
    val before = ledger.advanceWorldToTx(block.header, txs, 1, parent)
    before.getAccount(senderAddress).map(_.nonce) shouldBe Some(UInt256(0))
  }
