package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.mcp.FrameKey
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.BlockAccessRecorder
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.FrameApproval
import com.chipprbots.ethereum.vm.FrameDefaultCode
import com.chipprbots.ethereum.vm.FrameHalt
import com.chipprbots.ethereum.vm.FrameJournal
import com.chipprbots.ethereum.vm.FrameTxEnv
import com.chipprbots.ethereum.vm.PrecompiledContracts

/** The EIP-8141 frame loop (EIP-8141 @ 2a8d5a46), run whole blocks through the real VM and
  * [[StdSignedTransactionValidator]]. No reference fixture exists for the pin yet (`tests-bogota-devnet@v3.0.0` is not
  * cut), so every figure is derived by hand from the EIP text:
  *
  *   - entry access: warm 100, cold 3,000 (EIP-8038's COLD_ACCOUNT_ACCESS at Amsterdam);
  *   - a value frame to an absent account: 120 x 1,530 = 183,600 state gas;
  *   - a new storage slot: 97,920 state gas; a proof frame is charged its whole `limits.execution`;
  *   - settlement: `gas_used = max(before_refund - state, floor) + state`, `max_cost = max_gas x (base fee + tip)` when
  *     the tip fits, and the payer gets `max_cost - gas_used x (base fee + tip)` back.
  */
// scalastyle:off magic.number
class FrameTxExecutionSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val preparator =
    new BlockPreparator(setup.vm, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val header: BlockHeader = amsterdamHeader(50, 500)
  private val coinbase = Address(header.beneficiary)
  private val baseFee = BigInt(7)

  private val recipient = Address(Hex.decode("00000000000000000000000000000000000c0ffe"))
  private val Reverter = Address(Hex.decode("000000000000000000000000000000000000dead"))
  private val Probe = Address(Hex.decode("0000000000000000000000000000000000000b0b"))
  private val Initial = BigInt(10).pow(21)
  private val Smart = Address(Hex.decode("00000000000000000000000000000000005a7a27"))
  private val Toggle = Address(Hex.decode("0000000000000000000000000000000000070661"))
  private val Accepting = Address(Hex.decode("000000000000000000000000000000000000acce"))

  private def code(hex: String) = ByteString(Hex.decode(hex))

  /** EVM code that writes `bytes` to memory from 0, one PUSH32/MSTORE per word (the last word zero-padded). */
  private def memoryWrite(bytes: ByteString): String =
    bytes
      .grouped(32)
      .zipWithIndex
      .map { case (w, i) => "7f" + Hex.toHexString(w.padTo(32, 0.toByte).toArray) + f"61${i * 32}%04x52" }
      .mkString

  /** EVM code for HASCLAIM(`verifier`, 0, `length`), the claim already in memory at 0. */
  private def hasClaimAt0(verifier: Address, length: Int): String =
    f"60$length%02x" + "5f" + "73" + Hex.toHexString(verifier.toArray) + "b4"

  /** Stores TXPARAM(0x0A) at 1, HASCLAIM(SECP256K1_VERIFIER, 0, 66) over `0x2020 || leftpad32(sender) || bytes32(0)` at
    * 2 (the zero `msg` stands for the canonical signature hash; TXPARAM no longer gives it, EIPs PR-12958),
    * FRAMEPARAM(1, status) at 3 and TXPARAM(sender) at 4.
    */
  private val ProbeCode: ByteString = code(
    "600ab0600155" +
      "60205f53" + "6020600153" + // memory[0] = memory[1] = 0x20: k = m = 32
      "73" + Hex.toHexString(senderAddress.toArray) + "600252" + // memory[2:34] = leftpad32(sender)
      // memory[34:66] stays zero: the 32-byte zero msg resolves to compute_sig_hash(tx)
      hasClaimAt0(FrameTransaction.Secp256k1Verifier, 66) + "600255" +
      "60056001b3600355" + "6002b0600455" + "00"
  )

  private def withCode(w: InMemoryWorldStateProxy, a: Address, c: ByteString) =
    w.saveAccount(a, Account(nonce = UInt256(0), balance = UInt256(0), codeHash = CodeHash(kec256(c)))).saveCode(a, c)

  /** The world block import executes a Bogotá block on (BlockExecution's initial world, B-748): EIP-161 empty-account
    * deletion, the account start nonce and the storage layout all come from the fork config at this header, not from
    * the shared fixture's `setup.emptyWorld`, which has `noEmptyAccounts = false`.
    */
  private def world: InMemoryWorldStateProxy = worldOn(
    InMemoryWorldStateProxy(
      setup.storagesInstance.storages.evmCodeStorage,
      setup.scratchState,
      (number: BigInt) => setup.blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      bogota.accountStartNonce,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota).noEmptyAccounts,
      ethCompatibleStorage = bogota.ethCompatibleStorage
    )
  )

  "The fixture world" should "be the EIP-161 world block import uses at Bogotá" taggedAs (UnitTest, ConsensusTest) in {
    EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota).noEmptyAccounts shouldBe true
    world.noEmptyAccounts shouldBe true
  }

  private def worldOn(base: InMemoryWorldStateProxy): InMemoryWorldStateProxy =
    val w = base.saveAccount(senderAddress, Account(nonce = UInt256(0), balance = UInt256(Initial)))
    val smart = withCode(w, Smart, code("60035f5faa")) // APPROVE(0, 0, EXECUTION_AND_PAYMENT)
      .saveAccount(
        Smart,
        Account(nonce = UInt256(0), balance = UInt256(Initial), codeHash = CodeHash(kec256(code("60035f5faa"))))
      )
    val toggled = withCode(smart, Toggle, code("5f35600155")) // SSTORE(1, calldata word 0)
    withCode(withCode(toggled, Reverter, code("5f5ffd")), Probe, ProbeCode)

  private def frame(mode: Long, flags: Long, target: Option[Address], exec: BigInt, state: BigInt, value: BigInt = 0) =
    Frame(mode, flags, target, exec, state, value, ByteString.empty)

  private val proofPlaceholder =
    Frame(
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

  /** Signs the canonical signature hash into the leading proof frame; the hash elides the proof, so it is unchanged. */
  private def signed(frames: Vector[Frame], over: Option[ByteString] = None): FrameTransaction =
    val unsigned = tx(frames)
    val digest = over.getOrElse(FrameTransaction.signatureHash(unsigned))
    val sig = ECDSASignature.sign(digest.toArray, senderKeyPair)
    val proof =
      ByteString((sig.v - 27).toByte) ++ ByteString(UInt256(sig.r).bytes.toArray) ++
        ByteString(UInt256(sig.s).bytes.toArray)
    val f0 = frames.head.copy(data = frames.head.data.take(66) ++ proof)
    tx(f0 +: frames.tail)

  private def run(t: FrameTransaction) =
    preparator.executeTransactions(Seq(SignedTransaction(t)), world, header)(using bogota)

  private def ok(t: FrameTransaction): BlockResult = run(t).fold(e => fail(s"rejected: ${e.reason}"), identity)
  private def rejected(t: FrameTransaction): String = run(t).fold(_.reason, r => fail(s"executed: $r"))
  private def only(r: BlockResult): FrameTxReceipt = r.receipts match
    case Seq(fr: FrameTxReceipt) => fr
    case other                   => fail(s"receipts: $other")

  "A self-paying EOA frame transaction" should "verify its proof, approve through the default code and settle exactly" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val send = frame(Frame.ModeSender, 0, Some(recipient), 10000, 200000, value = 1)
    val t = signed(Vector(proofPlaceholder, selfApprove, send))
    val result = ok(t)
    val receipt = only(result)
    receipt.payer shouldBe senderAddress
    receipt.frames.map(f => (f.status, f.executionGasUsed, f.stateGasUsed)) shouldBe Vector(
      (1, BigInt(10000), BigInt(0)), // a proof frame is charged its whole limit
      (1, BigInt(100), BigInt(0)), // the default code: the sender's warm entry access only
      (1, BigInt(3000), BigInt(183600)) // cold recipient, created by the value
    )
    receipt.frames(2).logs.size shouldBe 1 // the EIP-7708 transfer log

    val intrinsic = FrameTransaction.intrinsicGas(t)
    val gasUsed = intrinsic + 13100 + 183600
    FrameTransaction.calldataFloorGas(t) should be < (intrinsic + 13100)
    receipt.cumulativeGasUsed shouldBe gasUsed
    result.executionGasUsed shouldBe intrinsic + 13100
    result.stateGasUsed shouldBe BigInt(183600)

    val w = result.worldState
    w.getAccount(senderAddress).map(_.nonce) shouldBe Some(UInt256(1))
    // max_cost = max_gas x 8 collected, (max_gas - gas_used) x 8 refunded: the sender pays gas_used x (7 + 1) and 1 wei.
    w.getBalance(senderAddress).toBigInt shouldBe Initial - gasUsed * (baseFee + 1) - 1
    w.getBalance(coinbase).toBigInt shouldBe gasUsed // the tip; the base fee is burned
    w.getBalance(recipient).toBigInt shouldBe BigInt(1)
  }

  it should "be invalid without the proof the default code requires" taggedAs (UnitTest, ConsensusTest) in {
    rejected(tx(Vector(selfApprove))) should include("VERIFY frame 0 failed")
  }

  it should "be invalid when the proof signs another message" taggedAs (UnitTest, ConsensusTest) in {
    val t = signed(Vector(proofPlaceholder, selfApprove), over = Some(ByteString(kec256("other".getBytes))))
    rejected(t) should include("proof frame 0: the claim does not hold")
  }

  it should "be invalid when a SENDER frame runs before execution approval" taggedAs (UnitTest, ConsensusTest) in {
    val send = frame(Frame.ModeSender, 0, Some(recipient), 10000, 200000, value = 1)
    rejected(signed(Vector(proofPlaceholder, send, selfApprove))) should include(
      "SENDER frame before execution approval"
    )
  }

  it should "be invalid when no frame approves payment" taggedAs (UnitTest, ConsensusTest) in {
    val executionOnly = selfApprove.copy(flags = Frame.ApproveExecution)
    rejected(signed(Vector(proofPlaceholder, executionOnly))) should include("no frame approved payment")
  }

  "An atomic batch" should "unroll as a whole when one of its frames reverts and skip the rest" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val pay = frame(Frame.ModeSender, Frame.AtomicBatchFlag, Some(recipient), 10000, 200000, value = 1)
    val revert = frame(Frame.ModeSender, Frame.AtomicBatchFlag, Some(Reverter), 10000, 0)
    val last = frame(Frame.ModeSender, 0, Some(recipient), 10000, 200000, value = 1)
    val result = ok(signed(Vector(proofPlaceholder, selfApprove, pay, revert, last)))
    only(result).frames.drop(2).map(f => (f.status, f.executionGasUsed, f.stateGasUsed, f.logs.size)) shouldBe Vector(
      (1, BigInt(3000), BigInt(0), 0), // executed: keeps status and execution gas, loses state gas and logs
      (0, BigInt(3004), BigInt(0), 0), // cold entry + PUSH0 + PUSH0 + REVERT
      (2, BigInt(0), BigInt(0), 0) // skipped
    )
    result.worldState.getAccount(recipient) shouldBe None // the batch's transfer is rolled back
    result.stateGasUsed shouldBe BigInt(0)
  }

  "The frame introspection opcodes" should "read the transaction, the frames and the claims" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val probe = frame(Frame.ModeSender, 0, Some(Probe), 100000, 4 * 97920)
    val t = signed(Vector(proofPlaceholder, selfApprove, probe))
    val result = ok(t)
    only(result).frames(2).status shouldBe 1
    only(result).frames(2).stateGasUsed shouldBe BigInt(4 * 97920)
    val storage = result.worldState.getStorage(Probe)
    storage.load(UInt256(1)) shouldBe BigInt(2) // TXPARAM_CURRENT_FRAME_INDEX
    storage.load(UInt256(2)) shouldBe BigInt(1) // HASCLAIM over the canonical signature hash
    storage.load(UInt256(3)) shouldBe BigInt(1) // FRAMEPARAM_STATUS of frame 1
    storage.load(UInt256(4)) shouldBe senderAddress.toUInt256.toBigInt // TXPARAM_SENDER
  }

  it should "halt on TXPARAM 0x08, which EIP-8141 @ e20631d9 no longer defines, as on any undefined param" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // EIPs PR-12958 dropped the signature hash from TXPARAM: "Undefined `param` values result in an exceptional halt."
    // TXPARAM(param), SSTORE(1, result), STOP; a defined param stores and succeeds, an undefined one halts.
    def run(param: Int) =
      val w = withCode(world, Accepting, code(f"60$param%02xb0600155" + "00"))
      val f = frame(Frame.ModeSender, 0, Some(Accepting), 50000, 97920)
      val t = signed(Vector(proofPlaceholder, selfApprove, f))
      val result = preparator
        .executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)
        .fold(e => fail(s"rejected: ${e.reason}"), identity)
      (only(result).frames(2), result.worldState.getStorage(Accepting).load(UInt256(1)))
    Seq(0x08, 0x0c, 0x10).foreach { param =>
      withClue(f"TXPARAM 0x$param%02x") {
        val (r, stored) = run(param)
        (r.status, r.executionGasUsed, r.stateGasUsed, stored) shouldBe (0, BigInt(50000), BigInt(0), BigInt(0))
      }
    }
    // the neighbours of 0x08 stay defined: BLOB_COUNT (0x07) and FRAME_COUNT (0x09)
    val (blobCount, zero) = run(0x07)
    (blobCount.status, zero) shouldBe (1, BigInt(0))
    val (frameCount, three) = run(0x09)
    (frameCount.status, three) shouldBe (1, BigInt(3))
  }

  it should "halt the frame when its state pool cannot cover a new slot, never drawing on execution gas" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val probe = frame(Frame.ModeSender, 0, Some(Probe), 100000, 97919)
    val result = ok(signed(Vector(proofPlaceholder, selfApprove, probe)))
    val f = only(result).frames(2)
    (f.status, f.executionGasUsed, f.stateGasUsed) shouldBe (0, BigInt(100000), BigInt(0))
    result.worldState.getStorage(Probe).load(UInt256(1)) shouldBe BigInt(0)
  }

  "Outside a frame transaction, a frame opcode" should "halt exceptionally" taggedAs (UnitTest, ConsensusTest) in {
    val w = withCode(world, recipient, code("5fb000"))
    val stx = dynamicFeeTx(Some(recipient), value = 0, gasLimit = 100000, config = bogota)
    val r = preparator.executeTransaction(stx, senderAddress, header, w)(using bogota)
    r.vmError.collect { case h: FrameHalt => h } shouldBe defined
    r.gasUsed shouldBe BigInt(100000)
  }

  "A message call to a protocol verifier" should "halt in the callee, whatever the address holds" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val stx = dynamicFeeTx(Some(FrameTransaction.Secp256k1Verifier), value = 0, gasLimit = 100000, config = bogota)
    val r = preparator.executeTransaction(stx, senderAddress, header, world)(using bogota)
    r.vmError.collect { case h: FrameHalt => h } shouldBe defined
    PrecompiledContracts
      .getContracts(
        EvmConfig.forBlock(header.number.value, header.unixTimestamp, bogota),
        header
      )
      .keySet should not contain FrameTransaction.Secp256k1Verifier
  }

  it should "forfeit, as execution gas, the new-account charge a value transfer to it drew from gas_left" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // B-851, EEST `test_transaction_to_verifier[non_zero_value]`: the EIP-2780 NEW_ACCOUNT charge (183,600) for the
    // dead verifier address is undone with the transfer when the call halts (execution-specs `process_call`:
    // `restore_state_gas` returns the spill to gas_left, then `forfeit_remaining_gas` burns it). So no state gas is
    // left charged, the whole gas limit is execution gas, and the header's max(execution, state) is the gas limit.
    FrameTransaction.ProtocolVerifiers.foreach { verifier =>
      val stx = dynamicFeeTx(Some(verifier), value = 1, gasLimit = 1000000, config = bogota)
      val r = preparator.executeTransaction(stx, senderAddress, header, world)(using bogota)
      r.vmError.collect { case h: FrameHalt => h } shouldBe defined
      (r.gasUsed, r.executionGasUsed, r.stateGasUsed) shouldBe (BigInt(1000000), BigInt(1000000), BigInt(0))
      r.worldState.getAccount(verifier) shouldBe None
    }
  }

  "A smart account" should "approve with the APPROVE instruction and pay from its own balance" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val verify = frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, None, 5000, 0)
    val send = frame(Frame.ModeSender, 0, Some(recipient), 10000, 200000, value = 1)
    val t = tx(Vector(verify, send)).copy(sender = Smart)
    val result = ok(t)
    only(result).payer shouldBe Smart
    only(result).frames.head.executionGasUsed shouldBe BigInt(107) // warm entry 100 + PUSH1 + PUSH0 + PUSH0, APPROVE 0
    result.worldState.getAccount(Smart).map(_.nonce) shouldBe Some(UInt256(1))
    result.worldState.getBalance(recipient).toBigInt shouldBe BigInt(1)
  }

  it should "be invalid when APPROVE asks for a scope the frame's flags do not allow" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val verify = frame(Frame.ModeVerify, Frame.ApprovePayment, None, 5000, 0)
    rejected(tx(Vector(verify)).copy(sender = Smart)) should include("VERIFY frame 0 failed")
  }

  /** Calls itself with one byte of calldata by `call`, and on that inner call runs APPROVE(0, 0, APPROVE_PAYMENT). */
  private def selfCallingPayer(call: String): (Address, InMemoryWorldStateProxy) =
    val payer = Address(0x9a1e)
    val head = 4 + call.length / 2 + 1
    val c = code(f"3660$head%02x57" + call + "00" + "5b" + f"60${Frame.ApprovePayment}%02x" + "5f5faa")
    val w = withCode(world, payer, c)
    (payer, w.saveAccount(payer, w.getAccount(payer).get.copy(balance = UInt256(Initial))))

  private def paidThrough(call: String) =
    val (payer, w) = selfCallingPayer(call)
    val approveExecution = selfApprove.copy(flags = Frame.ApproveExecution)
    val pay = frame(Frame.ModeDefault, Frame.ApprovePayment, Some(payer), 100000, 0)
    val t = signed(Vector(proofPlaceholder, approveExecution, pay))
    preparator.executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)

  "APPROVE in an inner call of a DEFAULT frame" should "approve payment in a CALL and halt in a STATICCALL" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // CALL(gas, ADDRESS, 0, 0, 1, 0, 0) and STATICCALL(gas, ADDRESS, 0, 1, 0, 0), the target calling itself
    paidThrough("5f5f60015f5f305af1").fold(e => fail(e.reason), only(_).payer) shouldBe Address(0x9a1e)
    paidThrough("5f5f60015f305afa").fold(_.reason, r => fail(s"executed: $r")) should include(
      "no frame approved payment"
    )
  }

  "A payment approval" should "halt when the sender's nonce is at its maximum, after every refusal check" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val t = tx(Vector(selfApprove))
    def approve(nonce: BigInt, maxCost: BigInt) =
      val w = world.saveAccount(senderAddress, Account(nonce = UInt256(nonce), balance = UInt256(Initial)))
      val env =
        FrameTxEnv(t, FrameTransaction.signatureHash40(t), 0, senderAddress, Set.empty, Vector.empty, maxCost, false)
      FrameApproval.approve(
        w,
        env,
        FrameJournal.Empty,
        senderAddress,
        UInt256(Frame.ApproveExecutionAndPayment),
        200000
      )
    val max = BigInt(2).pow(64) - 1
    approve(max - 1, 1) shouldBe a[FrameApproval.Outcome.Approved[?]]
    approve(max, 1) shouldBe FrameApproval.Outcome.NonceOverflow
    approve(max, Initial + 1) shouldBe FrameApproval.Outcome.Reverted // insolvent: refused before the nonce is read
  }

  "A refill of a slot an earlier frame created" should "lower the earlier frame's state gas, not credit the current pool" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val set = frame(Frame.ModeSender, 0, Some(Toggle), 30000, 97920).copy(data = ByteString(UInt256(1).bytes.toArray))
    val clear = frame(Frame.ModeSender, 0, Some(Toggle), 30000, 0)
    val result = ok(signed(Vector(proofPlaceholder, selfApprove, set, clear)))
    only(result).frames.drop(2).map(f => (f.status, f.executionGasUsed, f.stateGasUsed)) shouldBe Vector(
      (1, BigInt(15108), BigInt(0)), // cold entry 3,000 + 8 + cold slot 2,100 + write 10,000; its charge refilled later
      (1, BigInt(208), BigInt(0)) // warm entry 100 + 8 + warm slot 100
    )
    result.stateGasUsed shouldBe BigInt(0)
  }

  "A contract verifier" should "prove a claim in the pure context, which HASCLAIM then sees" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def contractProof(c: String) = Frame(
      Frame.ModeProof,
      0,
      Some(Accepting),
      50000,
      0,
      0,
      FrameTransaction.encodeClaim(UInt256(1).bytes, UInt256(0x22).bytes) ++ code("beef")
    ) -> c
    def attempt(verifierCode: String) =
      val (p, c) = contractProof(verifierCode)
      val w = withCode(world, Accepting, code(c))
      val t = signed(Vector(proofPlaceholder, p, selfApprove))
      preparator.executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)
    // STOP accepts; a STATICCALL to the identity precompile is allowed.
    attempt("00").map(r => only(r).frames(1).executionGasUsed) shouldBe Right(BigInt(50000))
    attempt("5f5f5f5f60045afa5000").map(_ => "ok").left.map(_.reason) shouldBe Right("ok")
    // ADDRESS, SLOAD and a STATICCALL to an account that is not a precompile halt; so does REVERT.
    attempt("3000").left.map(_.reason).left.getOrElse("") should include("proof frame 1")
    attempt("5f5400").isLeft shouldBe true
    attempt("5f5f5f5f610b0b5afa5000").isLeft shouldBe true
    attempt("5f5ffd").isLeft shouldBe true
    // EIP-8151: ECRECOVER reads the recovered account's code, so a STATICCALL to it halts in the pure context.
    attempt("5f5f5f5f60015afa5000").left.map(_.reason).left.getOrElse("") should include("proof frame 1")
  }

  "A proof frame" should "be invalid when it targets a precompile or an account without code" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val p = proofPlaceholder.copy(target = Some(Address(4)))
    rejected(signed(Vector(proofPlaceholder, p, selfApprove))) should include("proof frame 1")
    val empty = proofPlaceholder.copy(target = Some(recipient))
    rejected(signed(Vector(proofPlaceholder, empty, selfApprove))) should include("proof frame 1")
  }

  // ── EIP-7928 recording and delegated targets ──

  private val Delegating = Address(Hex.decode("000000000000000000000000000000000000de1e"))

  /** Runs the frame loop alone, with a block-access recorder, on `w`. */
  private def recorded(t: FrameTransaction, w: InMemoryWorldStateProxy) =
    val recorder = new BlockAccessRecorder
    val out = FrameTxExecutor.execute(preparator, setup.vm, t, header, w, Some(recorder))(using bogota)
    (out, recorder.addresses.toSet)

  "A contract verifier" should "put its address and the precompiles it calls in the block access list" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val p = Frame(
      Frame.ModeProof,
      0,
      Some(Accepting),
      50000,
      0,
      0,
      FrameTransaction.encodeClaim(UInt256(1).bytes, UInt256(0x22).bytes) ++ code("beef")
    )
    // STATICCALL(gas, identity 0x04, 0, 0, 0, 0), then STOP
    val w = withCode(world, Accepting, code("5f5f5f5f60045afa5000"))
    val (out, addresses) = recorded(signed(Vector(proofPlaceholder, p, selfApprove)), w)
    out.isRight shouldBe true
    // EIP-8141 "Protocol Verifiers": the contract verifier and the precompile it actually calls; never the native
    // verifier, and no precompile it did not call.
    (addresses should contain).allOf(Accepting, Address(4), senderAddress, coinbase)
    addresses should not contain FrameTransaction.Secp256k1Verifier
    addresses should not contain Address(2)
  }

  "A frame to an EIP-7702 delegated account" should "charge and record the delegation target" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val w =
      withCode(withCode(world, Accepting, code("00")), Delegating, ByteString(0xef, 0x01, 0x00) ++ Accepting.bytes)
    val call = frame(Frame.ModeSender, 0, Some(Delegating), 10000, 0)
    val (out, addresses) = recorded(signed(Vector(proofPlaceholder, selfApprove, call)), w)
    // cold entry 3,000 + cold delegation access 3,000 + STOP
    out.map(_.frames(2).executionGasUsed) shouldBe Right(BigInt(6000))
    (addresses should contain).allOf(Delegating, Accepting)
  }

  it should "consume the entry access only, and not resolve the delegation, when the caller cannot cover the value" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val w =
      withCode(withCode(world, Accepting, code("00")), Delegating, ByteString(0xef, 0x01, 0x00) ++ Accepting.bytes)
    val tooMuch = frame(Frame.ModeSender, 0, Some(Delegating), 10000, 200000, value = Initial * 10)
    val (out, addresses) = recorded(signed(Vector(proofPlaceholder, selfApprove, tooMuch)), w)
    // EIP-8141 "Behavior": "the frame reverts, consuming the gas charged so far". execution-specs `execute_frame` checks
    // the caller's balance before `create_evm_from_frame` resolves the delegation: the cold entry 3,000 alone.
    out.map(o => (o.frames(2).status, o.frames(2).executionGasUsed, o.frames(2).stateGasUsed)) shouldBe
      Right((0, BigInt(3000), BigInt(0)))
    addresses should contain(Delegating)
    addresses should not contain Accepting
  }

  it should "revert at the entry access, not halt, when entry and delegation exceed the limit and the value is short" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val w =
      withCode(withCode(world, Accepting, code("00")), Delegating, ByteString(0xef, 0x01, 0x00) ++ Accepting.bytes)
    // 5,000 covers the cold entry (3,000) but not entry + cold delegation (6,000); the balance check comes first.
    val tooMuch = frame(Frame.ModeSender, 0, Some(Delegating), 5000, 200000, value = Initial * 10)
    val (out, addresses) = recorded(signed(Vector(proofPlaceholder, selfApprove, tooMuch)), w)
    out.map(o => (o.frames(2).status, o.frames(2).executionGasUsed, o.frames(2).stateGasUsed)) shouldBe
      Right((0, BigInt(3000), BigInt(0)))
    addresses should not contain Accepting
  }

  it should "halt, consuming the whole limit, when the limit covers the entry access but not the delegation access" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val w =
      withCode(withCode(world, Accepting, code("00")), Delegating, ByteString(0xef, 0x01, 0x00) ++ Accepting.bytes)
    val call = frame(Frame.ModeSender, 0, Some(Delegating), 5000, 0)
    val (out, addresses) = recorded(signed(Vector(proofPlaceholder, selfApprove, call)), w)
    out.map(o => (o.frames(2).status, o.frames(2).executionGasUsed)) shouldBe Right((0, BigInt(5000)))
    addresses should not contain Accepting
  }

  it should "not follow a delegation stored at a protocol verifier's address, nor record its target" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val verifier = FrameTransaction.Secp256k1Verifier
    val w = withCode(withCode(world, Accepting, code("00")), verifier, ByteString(0xef, 0x01, 0x00) ++ Accepting.bytes)
    // 10,000 covers the cold entry and a cold delegation access; were the delegation followed, Accepting would be charged
    // and recorded before the halt at the verifier (execution-specs `resolve_delegated_code_address`).
    val call = frame(Frame.ModeSender, 0, Some(verifier), 10000, 0)
    val (out, addresses) = recorded(signed(Vector(proofPlaceholder, selfApprove, call)), w)
    out.map(o => (o.frames(2).status, o.frames(2).executionGasUsed, o.frames(2).stateGasUsed)) shouldBe
      Right((0, BigInt(10000), BigInt(0)))
    addresses should not contain Accepting
  }

  "A value frame to an absent account" should "halt, consuming the whole limit, when its state limit cannot cover the new-account charge" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val absent = Address(Hex.decode("00000000000000000000000000000000000ab5e7"))
    world.getAccount(absent) shouldBe None
    val short = frame(
      Frame.ModeSender,
      0,
      Some(absent),
      10000,
      FrameTransaction.NewAccountStateGas - 1,
      value = 1
    )
    val (out, _) = recorded(signed(Vector(proofPlaceholder, selfApprove, short)), world)
    out.map(o => (o.frames(2).status, o.frames(2).executionGasUsed, o.frames(2).stateGasUsed)) shouldBe
      Right((0, BigInt(10000), BigInt(0)))
    out.map(_.result.worldState.getAccount(absent)) shouldBe Right(None)
    // The same frame with the charge covered runs and creates the account.
    val (covered, _) =
      recorded(signed(Vector(proofPlaceholder, selfApprove, short.copy(stateLimit = short.stateLimit + 1))), world)
    covered.map(o => (o.frames(2).status, o.frames(2).stateGasUsed)) shouldBe
      Right((1, FrameTransaction.NewAccountStateGas))
    covered.map(_.result.worldState.getBalance(absent)) shouldBe Right(UInt256(1))
  }

  // ── A payer drained to an empty account (execution-specs `modify_state`, go-ethereum `finaliseAmsterdam`) ──

  private val drainedPayerKey =
    keyPairFromPrvKey(Hex.decode("0b5e1e0c7d63ae46bd0a5a72e0aa2bd40a3a8b51c4e65b2fc8a3e2b6a0c1d2e3"))
  private val drainedPayer = Address(drainedPayerKey)

  /** A codeless, nonce-0 payer other than the sender, funded with exactly `max_cost` and approving payment through the
    * default code, followed by `after`. The fee budget is one wei above the base-fee reservation and the tip always
    * reaches it, so `max_cost` is spent whole and the refund is 0: the `max_cost` collection leaves the payer empty.
    */
  private def drainPayer(after: Vector[Frame]): (BlockResult, BigInt) =
    def proofFor(a: Address) = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.Secp256k1Verifier),
      10000,
      0,
      0,
      FrameTransaction.encodeClaim(FrameTransaction.addressKey(a), ByteString(new Array[Byte](32))) ++
        ByteString(new Array[Byte](65))
    )
    val frames = Vector(
      proofFor(senderAddress),
      proofFor(drainedPayer),
      selfApprove.copy(flags = Frame.ApproveExecution, stateLimit = 0),
      frame(Frame.ModeVerify, Frame.ApprovePayment, Some(drainedPayer), 5000, 0)
    ) ++ after
    val unsigned = tx(frames)
    val required = FrameTransaction.requiredMaxFee(unsigned, baseFee, 0)
    val budgeted = unsigned.copy(maxFee = required + 1, maxPriorityFeePerGas = BigInt(10).pow(12))
    val digest = FrameTransaction.signatureHash(budgeted)
    def proof(k: AsymmetricCipherKeyPair, f: Frame) =
      val sig = ECDSASignature.sign(digest.toArray, k)
      f.copy(data =
        f.data.take(66) ++ ByteString((sig.v - 27).toByte) ++ ByteString(UInt256(sig.r).bytes.toArray) ++
          ByteString(UInt256(sig.s).bytes.toArray)
      )
    val t =
      budgeted.copy(frames = proof(senderKeyPair, frames(0)) +: proof(drainedPayerKey, frames(1)) +: frames.drop(2))
    val maxCost = FrameTransaction.maxCost(t, baseFee, 0)
    maxCost shouldBe required + 1

    val w = world.saveAccount(drainedPayer, Account(nonce = UInt256(0), balance = UInt256(maxCost)))
    w.noEmptyAccounts shouldBe true
    val result =
      preparator
        .executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)
        .fold(e => fail(e.reason), r => r)
    val receipt = only(result)
    receipt.payer shouldBe drainedPayer
    // max_cost spent whole: the settlement refund is 0, so nothing re-creates the payer at settlement.
    (result, maxCost)

  "A payer drained to an empty account by max_cost" should "be removed (execution-specs modify_state, geth finaliseAmsterdam)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (result, _) = drainPayer(Vector.empty)
    // execution-specs `attempt_approval` collects `max_cost` with `set_account_balance` -> `modify_state`, which
    // destroys an account the modification leaves with nonce 0, empty code and balance 0.
    result.worldState.getAccount(drainedPayer) shouldBe None
  }

  it should "be removed when a later zero-value frame targets it, which neither touches nor re-creates it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (result, _) = drainPayer(Vector(frame(Frame.ModeDefault, 0, Some(drainedPayer), 10000, 0)))
    only(result).frames(4).status shouldBe 1
    result.worldState.getAccount(drainedPayer) shouldBe None
  }

  it should "be re-created by a later frame that sends it value, paying the new-account state charge" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val value = BigInt(12345)
    val send =
      frame(Frame.ModeSender, 0, Some(drainedPayer), 10000, FrameTransaction.NewAccountStateGas, value = value)
    val (result, _) = drainPayer(Vector(send))
    val receipt = only(result)
    receipt.frames(4).status shouldBe 1
    // execution-specs: destroyed at the collection, so the value frame finds it absent (dead under EIP-8037) and
    // `move_ether` re-creates it holding the value; nonce 0, no code, no storage.
    receipt.frames(4).stateGasUsed shouldBe FrameTransaction.NewAccountStateGas
    result.worldState.getAccount(drainedPayer) shouldBe Some(Account(nonce = UInt256(0), balance = UInt256(value)))
  }

  "A blob-carrying frame transaction" should "read its hashes with BLOBHASH and burn blob_gas x blob_base_fee" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val BlobReader = Address(Hex.decode("0000000000000000000000000000000000000b10"))
    val hash = ByteString(Array[Byte](1) ++ Array.fill[Byte](31)(0x5a))
    val w = withCode(world, BlobReader, code("5f495f5500")) // SSTORE(0, BLOBHASH(0))
    val read = frame(Frame.ModeSender, 0, Some(BlobReader), 50000, 97920)
    val unsignedFrames = Vector(proofPlaceholder, selfApprove, read)
    // The blob hashes are part of the signature hash: sign the transaction that carries them.
    val withBlob = tx(unsignedFrames).copy(blobVersionedHashes = List(BlobVersionedHash(hash)))
    val sig = ECDSASignature.sign(FrameTransaction.signatureHash(withBlob).toArray, senderKeyPair)
    val proof = ByteString((sig.v - 27).toByte) ++ ByteString(UInt256(sig.r).bytes.toArray) ++
      ByteString(UInt256(sig.s).bytes.toArray)
    val t = withBlob.copy(frames =
      withBlob.frames.updated(0, proofPlaceholder.copy(data = proofPlaceholder.data.take(66) ++ proof))
    )
    val result = preparator
      .executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)
      .fold(e => fail(e.reason), identity)
    result.worldState.getStorage(BlobReader).load(UInt256(0)) shouldBe UInt256(hash).toBigInt
    val gasUsed = only(result).cumulativeGasUsed
    val blobBaseFee = FrameTxExecutor.blobBaseFeeAt(header)(using bogota)
    blobBaseFee should be > BigInt(0)
    // EIP-8141 "Blob handling": the payer is also the blob-fee payer, and the blob fee is burned (not the coinbase's).
    result.worldState.getBalance(senderAddress).toBigInt shouldBe
      Initial - gasUsed * (baseFee + 1) - FrameTransaction.GasPerBlob * blobBaseFee
    result.worldState.getBalance(coinbase).toBigInt shouldBe gasUsed
  }

  // ── B-738: FRAMEDATALOAD / FRAMEDATACOPY, post-quantum and P-256 proof frames, CREATE from the state pool ──

  private val Reader = Address(Hex.decode("0000000000000000000000000000000000000d47"))

  /** Runs `readerCode` as a SENDER frame (index 2) carrying 40 bytes 0x01..0x28. */
  private def readFrames(readerCode: String) =
    val w = withCode(world, Reader, code(readerCode))
    val data = ByteString(Array.tabulate[Byte](40)(i => (i + 1).toByte))
    val read = frame(Frame.ModeSender, 0, Some(Reader), 100000, 2 * 97920).copy(data = data)
    val result = preparator
      .executeTransactions(Seq(SignedTransaction(signed(Vector(proofPlaceholder, selfApprove, read)))), w, header)(using
        bogota
      )
      .fold(e => fail(e.reason), identity)
    (only(result).frames(2), result.worldState.getStorage(Reader))

  "FRAMEDATALOAD and FRAMEDATACOPY" should "read a frame's data like CALLDATALOAD and CALLDATACOPY" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // SSTORE(1, FRAMEDATALOAD(2, 0)); FRAMEDATACOPY(mem 0, data 1, length 4, frame 2); SSTORE(2, MLOAD(0))
    val (f, storage) = readFrames("60025fb1600155" + "600260046001" + "5fb2" + "5f51600255" + "00")
    f.status shouldBe 1
    storage.load(UInt256(1)) shouldBe BigInt(1, Array.tabulate[Byte](32)(i => (i + 1).toByte))
    storage.load(UInt256(2)) shouldBe BigInt(1, Array[Byte](2, 3, 4, 5) ++ new Array[Byte](28))
  }

  they should "halt on a proof frame's data, even for a zero-length copy, and past the last frame" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    def halted(c: String) =
      val (f, storage) = readFrames(c)
      (f.status, f.executionGasUsed, storage.load(UInt256(1)))
    halted("5f5fb1600155" + "00") shouldBe (0, BigInt(100000), BigInt(0)) // FRAMEDATALOAD(0, 0): frame 0 is PROOF
    halted("5f5f5f5fb2" + "6001600155" + "00") shouldBe (0, BigInt(100000), BigInt(0)) // zero-length copy of frame 0
    halted("60095fb1600155" + "00") shouldBe (0, BigInt(100000), BigInt(0)) // frame 9 does not exist
  }

  /** A proof frame at index 1 proving the claim of `key` and `msg` with `verifier`, its data `k || m || key || msg ||
    * proof`, then a probe storing HASCLAIM(verifier, 0, len(claim)) over that claim at slot 1.
    */
  private def protocolProof(verifier: Address, key: ByteString, msg: ByteString, proof: ByteString, exec: BigInt) =
    val claim = FrameTransaction.encodeClaim(key, msg)
    val p = Frame(Frame.ModeProof, 0, Some(verifier), exec, 0, 0, claim ++ proof)
    val probeCode = memoryWrite(claim) + hasClaimAt0(verifier, claim.length) + "600155" + "00"
    val w = withCode(world, Reader, code(probeCode))
    val probe = frame(Frame.ModeSender, 0, Some(Reader), 100000, 97920)
    preparator.executeTransactions(
      Seq(SignedTransaction(signed(Vector(proofPlaceholder, p, selfApprove, probe)))),
      w,
      header
    )(using
      bogota
    )

  private def flipLast(b: ByteString): ByteString = b.take(b.length - 1) ++ ByteString((b.last ^ 1).toByte)

  "0x81a2" should "not be a protocol verifier at 2a8d5a46: a proof frame there is a contract verifier with no code" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // P256_VERIFIER was removed at 2a8d5a46. With no code at the address, the proof frame's claim does not hold, so the
    // transaction is invalid, whatever proof it carries.
    val key = ByteString(new Array[Byte](31) :+ 1.toByte)
    protocolProof(
      Address(0x81a2),
      key,
      ByteString(new Array[Byte](32)),
      ByteString(new Array[Byte](128)),
      7000
    ).isLeft shouldBe true
  }

  "A leanSPHINCS proof frame" should "prove a 160-bit claim `40 || 40 || pk || msg`, for 23,500 gas" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // EIP-8141's mixed signature vector, its leanSPHINCS frame (lean-sphincs 27c690a4, EIPs#12932; see the vector
    // directory's SOURCE.md): the resolved claim, then the signature. Carried here with its msg literal (the vector's
    // wideSigHash, not zero), the claim does not depend on this transaction's signature hash (B-1008).
    val src = Source.fromResource("eip8141/lean-sphincs-27c690a4/eip-mixed-signatures.txt")
    val input =
      try
        src
          .getLines()
          .map(_.split(' '))
          .collectFirst { case Array("mixed-signatures", "1", h) => ByteString(Hex.decode(h)) }
          .getOrElse(fail("vector not found"))
      finally src.close()
    val (pk, msg, sig) = (input.slice(2, 42), input.slice(42, 82), input.drop(82))
    input.take(2) shouldBe ByteString(40, 40)
    sig.length shouldBe 6772
    val ok = protocolProof(FrameTransaction.LeanSphincsVerifier, pk, msg, sig, 23600)
    ok.map(res => only(res).frames(1).executionGasUsed) shouldBe Right(BigInt(23600)) // warm 100 + 23,500
    ok.map(_.worldState.getStorage(Reader).load(UInt256(1))) shouldBe Right(BigInt(1))
    protocolProof(FrameTransaction.LeanSphincsVerifier, pk, msg, sig, 23599).isLeft shouldBe true
    protocolProof(FrameTransaction.LeanSphincsVerifier, pk, msg, flipLast(sig), 23600).isLeft shouldBe true
    protocolProof(FrameTransaction.LeanSphincsVerifier, flipLast(pk), msg, sig, 23600).isLeft shouldBe true
    // the msg as 40 zero bytes resolves to this transaction's 40-byte signature hash, which the signature is not over
    protocolProof(FrameTransaction.LeanSphincsVerifier, pk, ByteString(new Array[Byte](40)), sig, 23600).isLeft shouldBe
      true
  }

  // ── B-1008: HASCLAIM(verifier, offset, length) over memory, variable-length claims (EIP-8141 @ e20631d9) ──

  private val ClaimProbe = Address(Hex.decode("000000000000000000000000000000000000c1a1"))
  private val Zero32 = ByteString(new Array[Byte](32))
  private def hex(b: ByteString): String = Hex.toHexString(b.toArray)

  /** The signed transaction `proofPlaceholder, extraProofs..., selfApprove, probe`, the probe a SENDER frame running
    * `probeCode` at ClaimProbe with 100,000 execution gas; `w0` gets the probe's code.
    */
  private def claimProbe(probeCode: String, extraProofs: Vector[Frame], w0: InMemoryWorldStateProxy) =
    val w = withCode(w0, ClaimProbe, code(probeCode))
    val probe = frame(Frame.ModeSender, 0, Some(ClaimProbe), 100000, 2 * 97920)
    val t = signed((proofPlaceholder +: extraProofs) ++ Vector(selfApprove, probe))
    preparator.executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)

  /** The probe's receipt (status, execution gas used) and its storage slot 1. */
  private def probed(
      probeCode: String,
      extraProofs: Vector[Frame] = Vector.empty,
      w0: InMemoryWorldStateProxy = world
  ) =
    val result = claimProbe(probeCode, extraProofs, w0).fold(e => fail(s"rejected: ${e.reason}"), identity)
    val f = only(result).frames(extraProofs.size + 2)
    (f.status, f.executionGasUsed, result.worldState.getStorage(ClaimProbe).load(UInt256(1)))

  /** Writes `claim` at memory 0, then stores HASCLAIM(`verifierPush`, 0, `length`) at slot 1. */
  private def testClaim(claim: ByteString, length: Int, verifierPush: String): BigInt =
    probed(memoryWrite(claim) + f"60$length%02x" + "5f" + verifierPush + "b4600155" + "00")._3

  private def push20(a: Address): String = "73" + hex(a.bytes)

  "HASCLAIM" should "test the resolved claim in memory: a zero 32-byte msg stands for the signature hash" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val secp = push20(FrameTransaction.Secp256k1Verifier)
    val claim = FrameTransaction.encodeClaim(FrameTransaction.addressKey(senderAddress), Zero32)
    testClaim(claim, 66, secp) shouldBe BigInt(1)
    // the slice is the claim exactly: one more byte, or one less, is no claim
    testClaim(claim, 67, secp) shouldBe BigInt(0)
    testClaim(claim, 65, secp) shouldBe BigInt(0)
    // another key, another verifier, a verifier word with an upper byte set
    testClaim(FrameTransaction.encodeClaim(FrameTransaction.addressKey(Probe), Zero32), 66, secp) shouldBe BigInt(0)
    testClaim(claim, 66, push20(FrameTransaction.LeanSphincsVerifier)) shouldBe BigInt(0)
    testClaim(claim, 66, "7f01" + "00" * 29 + "81a1") shouldBe BigInt(0)
    // the length bytes are part of the claim: the same key and message under 0x2120 are not a claim (k = 33 reads
    // one more key byte), and a zero key is none
    testClaim(ByteString(0x21, 0x20) ++ claim.drop(2) ++ ByteString(0), 67, secp) shouldBe BigInt(0)
    testClaim(FrameTransaction.encodeClaim(Zero32, Zero32), 66, secp) shouldBe BigInt(0)
  }

  it should "cost 3 outside 66..130 with no memory read, else 3 + 3 per word plus the expansion" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val secp = push20(FrameTransaction.Secp256k1Verifier)
    // HASCLAIM(secp, offset, length); POP; STOP. Every push below costs 3, PUSH0 2: the differences are HASCLAIM's.
    def gas(lengthPush: String, offsetPush: String = "5f") =
      val (status, used, _) = probed(lengthPush + offsetPush + secp + "b4" + "50" + "00")
      status shouldBe 1
      used
    val base = gas("6041") // 65: 3 gas, no memory
    gas("6083") shouldBe base // 131
    gas("6000") shouldBe base // 0
    gas("640100000042") shouldBe base // 2^32 + 66: compared on the whole word, not its low bits
    gas("7f" + "ff" * 32) shouldBe base
    gas("6042") shouldBe base + 9 + 9 // 66: 3 words of copy, memory 0 -> 96 bytes (3 words, 9 gas)
    gas("6060") shouldBe base + 9 + 9 // 96: still 3 words
    gas("6061") shouldBe base + 12 + 12 // 97: 4 words, memory 128 bytes (12 + 16 / 512 = 12)
    gas("6082") shouldBe base + 15 + 15 // 130: 5 words, memory 160 bytes (15 + 25 / 512 = 15)
    // an offset of 2^255: out of range it is never read (PUSH32 costs one more than PUSH0), in range it cannot be paid
    gas("6041", "7f80" + "00" * 31) shouldBe base + 1
    val (status, used, _) = probed("6042" + "7f80" + "00" * 31 + secp + "b4" + "50" + "00")
    (status, used) shouldBe (0, BigInt(100000))
  }

  it should "expand memory over the slice even on a miss, and not for a length outside 66..130" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val secp = push20(FrameTransaction.Secp256k1Verifier)
    // HASCLAIM(secp, 0x40, length) on zero memory (no claim: its lengths are 0), then SSTORE(1, MSIZE)
    // 0x40 + 66 = 130 bytes -> 5 words
    probed("6042" + "6040" + secp + "b4" + "50" + "59600155" + "00")._3 shouldBe BigInt(160)
    probed("6041" + "6040" + secp + "b4" + "50" + "59600155" + "00")._3 shouldBe BigInt(0)
  }

  "A proof frame's claim" should "resolve a zero msg of exactly 32 or 40 bytes, and keep every other msg literal" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val key = ByteString(Array.fill[Byte](32)(1))
    def proofOf(msg: ByteString) =
      Frame(Frame.ModeProof, 0, Some(Accepting), 50000, 0, 0, FrameTransaction.encodeClaim(key, msg) ++ code("beef"))
    val w = withCode(world, Accepting, code("00"))
    val accepting = push20(Accepting)
    def holds(proved: ByteString, tested: ByteString) =
      val claim = FrameTransaction.encodeClaim(key, tested)
      val probe = memoryWrite(claim) + f"60${claim.length}%02x" + "5f" + accepting + "b4600155" + "00"
      probed(probe, Vector(proofOf(proved)), w)._3
    val zeros = (n: Int) => ByteString(new Array[Byte](n))
    // 40 zero bytes: the 40-byte signature hash, tested with 40 zero bytes; the 32-byte hash is another claim
    holds(zeros(40), zeros(40)) shouldBe BigInt(1)
    holds(zeros(40), zeros(32)) shouldBe BigInt(0)
    holds(zeros(32), zeros(32)) shouldBe BigInt(1)
    holds(zeros(32), zeros(40)) shouldBe BigInt(0)
    // any other length of zeros is a literal message, matched only by itself
    holds(zeros(41), zeros(41)) shouldBe BigInt(1)
    holds(zeros(33), zeros(33)) shouldBe BigInt(1)
    holds(zeros(64), zeros(64)) shouldBe BigInt(1)
    holds(zeros(39) ++ ByteString(1), zeros(39) ++ ByteString(1)) shouldBe BigInt(1)
    holds(zeros(39) ++ ByteString(1), zeros(40)) shouldBe BigInt(0)
  }

  it should "reach a contract verifier resolved, both length bytes first, the proof after" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // The verifier reverts unless calldata[0] (k) is 32, the word at 34 (the msg of a 32-byte key) is not zero, and the
    // two bytes at 66 are 0xbeef (the proof, after a 66-byte claim): CALLDATALOAD(0) >> 248 == 0x20; CALLDATALOAD(34)
    // != 0; CALLDATALOAD(66) >> 240 == 0xbeef; each failure jumps to REVERT at 0x25.
    val verifier =
      "5f3560f81c6020141561002557" + "6022351561002557" + "60423560f01c61beef141561002557" + "00" + "5b5f5ffd"
    code(verifier).indexOf(0x5b.toByte) shouldBe 0x25
    val w = withCode(world, Accepting, code(verifier))
    def proofOf(msg: ByteString) = Frame(
      Frame.ModeProof,
      0,
      Some(Accepting),
      50000,
      0,
      0,
      FrameTransaction.encodeClaim(ByteString(Array.fill[Byte](32)(1)), msg) ++ code("beef")
    )
    // a zero 32-byte msg reaches the verifier as the signature hash, which is not zero
    claimProbe("00", Vector(proofOf(Zero32)), w).isRight shouldBe true
    // a literal nonzero msg reaches it as it is
    claimProbe("00", Vector(proofOf(ByteString(Array.fill[Byte](32)(7)))), w).isRight shouldBe true
    // 33 zero bytes are literal: the word at 34 is zero, the verifier reverts, the transaction is invalid
    claimProbe("00", Vector(proofOf(ByteString(new Array[Byte](33)))), w).left.map(_.reason).left.getOrElse("") should
      include("proof frame 1")
  }

  "A CREATE inside a frame" should "draw the new account and the code deposit from the frame's state pool" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val Factory = Address(Hex.decode("0000000000000000000000000000000000fac700"))
    // MSTORE(0, initcode 0x60015ff3 = RETURN(0, 1)); CREATE(0, 28, 4); STOP
    val w = withCode(world, Factory, code("6360015ff35f526004601c5ff000"))
    val created = com.chipprbots.ethereum.jsonrpc.CallErrors.createAddress(Factory, 0) // the factory's nonce is 0
    val needed = BigInt(120 * 1530) + 1530 // EIP-8037: new account, then one deposited byte at CPSB
    def create(state: BigInt) =
      val f = frame(Frame.ModeSender, 0, Some(Factory), 200000, state)
      preparator
        .executeTransactions(Seq(SignedTransaction(signed(Vector(proofPlaceholder, selfApprove, f)))), w, header)(using
          bogota
        )
        .fold(e => fail(e.reason), identity)
    val enough = create(needed)
    only(enough).frames(2).stateGasUsed shouldBe needed
    enough.worldState.getCode(created) shouldBe ByteString(0)
    // One short: the deposit cannot be paid, so the CREATE fails in the child and its state charges are rolled back;
    // the frame itself carries on (CREATE pushes 0) and attributes no state gas.
    val short = create(needed - 1)
    only(short).frames(2).status shouldBe 1
    only(short).frames(2).stateGasUsed shouldBe BigInt(0)
    short.worldState.getAccount(created) shouldBe None
  }

  // ── B-854: a frame targeting a precompile extends the transaction-scoped sets, it does not replace them ──

  /** Runs `proof, approve, CREATE from Factory (factoryCode), DEFAULT frame to the IDENTITY precompile` and then
    * `after`, on `w`.
    */
  private def createThenPrecompile(
      factoryCode: String,
      after: Vector[Frame],
      prepare: InMemoryWorldStateProxy => InMemoryWorldStateProxy = identity
  ) =
    val Factory = Address(Hex.decode("0000000000000000000000000000000000fac701"))
    val w = prepare(withCode(world, Factory, code(factoryCode)))
    val created = com.chipprbots.ethereum.jsonrpc.CallErrors.createAddress(Factory, 0) // the factory's nonce is 0
    val create = frame(Frame.ModeSender, 0, Some(Factory), 200000, 400000)
    val identityFrame = frame(Frame.ModeDefault, 0, Some(Address(0x04)), 10000, 0)
    val result = preparator
      .executeTransactions(
        Seq(SignedTransaction(signed(Vector(proofPlaceholder, selfApprove, create, identityFrame) ++ after))),
        w,
        header
      )(using bogota)
      .fold(e => fail(e.reason), identity)
    // The create and identity frames succeed; each test asserts the statuses of its own `after` frames.
    only(result).frames.slice(2, 4).map(_.status).forall(_ == 1) shouldBe true
    (result, created)

  "SENDALL in a frame transaction" should "keep a contract that sweeps to itself in its own initcode (EIP-4758)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // Factory: CREATE(0, 30, 2) of the initcode 0x30ff, SENDALL(ADDRESS): the creation succeeds with no code, and
    // nothing is deleted at the end of the transaction.
    val (result, created) = createThenPrecompile("6130ff5f52" + "6002601e5ff000", Vector.empty)
    result.worldState.getAccount(created).map(a => (a.nonce, a.balance)) shouldBe Some((UInt256(1), UInt256(0)))
    result.worldState.getCode(created) shouldBe ByteString.empty
  }

  it should "leave a contract an earlier frame created in place when a later frame runs it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // Factory: CREATE(0, 22, 10) of initcode RETURN(30, 2) over 0x30ff; the runtime 0x30ff is SENDALL(ADDRESS).
    val Factory = Address(Hex.decode("0000000000000000000000000000000000fac701"))
    val child = com.chipprbots.ethereum.jsonrpc.CallErrors.createAddress(Factory, 0)
    val sweep = frame(Frame.ModeSender, 0, Some(child), 50000, 0)
    val (result, created) = createThenPrecompile(
      "6961" + "30ff5f526002601ef3" + "5f52" + "600a60165ff000",
      Vector(sweep),
      _.saveAccount(child, Account(nonce = UInt256(0), balance = UInt256(1)))
    )
    created shouldBe child
    only(result).frames(4).status shouldBe 1
    result.worldState.getCode(created) shouldBe ByteString(Hex.decode("30ff"))
    result.worldState.getAccount(created).map(a => (a.nonce, a.balance)) shouldBe Some((UInt256(1), UInt256(1)))
  }

  // ── EIP-7851 with EIP-8141's default code: the set-delegate operation (spec 033 T017) ──

  private def setDelegateFrame(delegate: Address, exec: BigInt = 10000, state: BigInt = 40000, flags: Long = 0) =
    frame(Frame.ModeSender, flags, None, exec, state)
      .copy(data = ByteString(FrameDefaultCode.SetDelegateSelector) ++ delegate.bytes)
  private val Ef0101Toggle: ByteString = SetCodeTransaction.addressToEcdsaDisabledDelegation(Toggle)

  "The set-delegate operation" should "write 0xef0101 || delegate for the sender at once, for 9,000 and AUTH_BASE" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // The next frame already runs the delegate: Toggle's SSTORE(1, calldata word 0) lands in the SENDER's storage.
    val next = frame(Frame.ModeSender, 0, None, 50000, 97920).copy(data = ByteString(UInt256(5).bytes.toArray))
    val result = ok(signed(Vector(proofPlaceholder, selfApprove, setDelegateFrame(Toggle), next)))
    result.worldState.getCode(senderAddress) shouldBe Ef0101Toggle
    only(result).frames(2).status shouldBe 1
    // the sender's warm entry access (100) + SETSELFDELEGATE_WRITE_GAS; AUTH_BASE = 23 x 1,530; the sender exists
    (only(result).frames(2).executionGasUsed, only(result).frames(2).stateGasUsed) shouldBe (
      BigInt(9100),
      BigInt(35190)
    )
    result.worldState.getStorage(senderAddress).load(UInt256(1)) shouldBe BigInt(5)
  }

  it should "revert, charging the entry access only, on malformed data, a zero delegate or DEFAULT_ACCOUNT" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val long =
      setDelegateFrame(Toggle).copy(data =
        ByteString(FrameDefaultCode.SetDelegateSelector) ++ Toggle.bytes ++ ByteString(0)
      )
    // DEFAULT_ACCOUNT is the delegate only the set-key operation writes
    Seq(long, setDelegateFrame(Address(0)), setDelegateFrame(FrameDefaultCode.DefaultAccount)).foreach { f =>
      val result = ok(signed(Vector(proofPlaceholder, selfApprove, f)))
      (only(result).frames(2).status, only(result).frames(2).executionGasUsed) shouldBe (0, BigInt(100))
      result.worldState.getCode(senderAddress) shouldBe ByteString.empty
    }
  }

  it should "halt, consuming its execution limit and writing nothing, when a pool cannot cover a charge" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq(setDelegateFrame(Toggle, state = 35189), setDelegateFrame(Toggle, exec = 9099)).foreach { f =>
      val result = ok(signed(Vector(proofPlaceholder, selfApprove, f)))
      val r = only(result).frames(2)
      (r.status, r.executionGasUsed, r.stateGasUsed) shouldBe (0, f.executionLimit, BigInt(0))
      result.worldState.getCode(senderAddress) shouldBe ByteString.empty
    }
  }

  it should "be undone with an atomic batch whose later frame fails" taggedAs (UnitTest, ConsensusTest) in {
    val revert = frame(Frame.ModeSender, 0, Some(Reverter), 10000, 0)
    val result =
      ok(signed(Vector(proofPlaceholder, selfApprove, setDelegateFrame(Toggle, flags = Frame.AtomicBatchFlag), revert)))
    result.worldState.getCode(senderAddress) shouldBe ByteString.empty
  }

  it should "leave the sender's key unable to send an ECDSA transaction later in the block" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val first = SignedTransaction(signed(Vector(proofPlaceholder, selfApprove, setDelegateFrame(Toggle))))
    val second = dynamicFeeTx(Some(recipient), value = 1, gasLimit = 100_000, nonce = 1, config = bogota)
    val err = preparator.executeTransactions(Seq(first, second), world, header)(using bogota) match
      case Left(e)  => e
      case Right(r) => fail(s"executed: $r")
    err.reason should startWith("SENDER_NOT_EOA")
    err.stateBeforeError.acumReceipts.size shouldBe 1
  }

  // ── The set-key operation and keyed accounts (tests-hegota-devnet@v1.0.0, B-1012) ──

  /** Set the sender's key to its own secp256k1 key, which this transaction's proof frame proves. */
  private def setKeyFrame(exec: BigInt = 40000, state: BigInt = 300000, flags: Long = 0) =
    frame(Frame.ModeSender, flags, None, exec, state).copy(data =
      ByteString(FrameDefaultCode.SetKeySelector) ++ FrameTransaction.Secp256k1Verifier.bytes ++
        FrameTransaction.addressKey(senderAddress)
    )

  "The set-key operation" should "make the sender a keyed account, which later frames authenticate by its stored key" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val result = ok(
      signed(Vector(proofPlaceholder, selfApprove, setKeyFrame(), setKeyFrame(), setDelegateFrame(Toggle)))
    )
    val frames = only(result).frames
    // 100 entry + 9,000 write + 2 x (2,100 cold + 10,000 write); 23 + 2 x 64 state bytes at 1,530
    (frames(2).status, frames(2).executionGasUsed, frames(2).stateGasUsed) shouldBe (1, BigInt(33300), BigInt(231030))
    // the same key again: 100 entry, the key's two warm reads, no indicator to write, two warm no-op writes
    (frames(3).status, frames(3).executionGasUsed, frames(3).stateGasUsed) shouldBe (1, BigInt(500), BigInt(0))
    // a keyed account moves to a wallet: 100 entry, two warm reads, 9,000; its indicator already has its bytes
    (frames(4).status, frames(4).executionGasUsed, frames(4).stateGasUsed) shouldBe (1, BigInt(9300), BigInt(0))
    result.worldState.getCode(senderAddress) shouldBe Ef0101Toggle
  }

  it should "store verifier, key length and key from KEY_SLOT on, under the 0x8141 indicator" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val result = ok(signed(Vector(proofPlaceholder, selfApprove, setKeyFrame())))
    result.worldState.getCode(senderAddress) shouldBe FrameDefaultCode.KeyedIndicator
    val stored = FrameTransaction.Secp256k1Verifier.bytes ++ ByteString(32) ++ FrameTransaction.addressKey(
      senderAddress
    ) ++ ByteString(new Array[Byte](11))
    val storage = result.worldState.getStorage(senderAddress)
    val slot = FrameDefaultCode.KeySlot.toBigInt
    UInt256(storage.load(slot)).bytes ++ UInt256(storage.load(slot + 1)).bytes shouldBe stored
  }

  it should "revert on a key this transaction does not prove, or of a length no claim has" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val base = setKeyFrame()
    val unproven = base.copy(data = base.data.dropRight(1) ++ ByteString((base.data.last ^ 1).toByte))
    Seq(
      unproven,
      base.copy(data = base.data.dropRight(1)),
      base.copy(data = base.data ++ ByteString(new Array[Byte](33)))
    )
      .foreach { f =>
        val result = ok(signed(Vector(proofPlaceholder, selfApprove, f)))
        (only(result).frames(2).status, only(result).frames(2).executionGasUsed) shouldBe (0, BigInt(100))
        result.worldState.getCode(senderAddress) shouldBe ByteString.empty
      }
  }

  it should "leave nothing when a pool cannot cover it, one short of its gas or of its state gas" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq(setKeyFrame(exec = 33299), setKeyFrame(state = 231029)).foreach { f =>
      val result = ok(signed(Vector(proofPlaceholder, selfApprove, f)))
      val r = only(result).frames(2)
      (r.status, r.executionGasUsed, r.stateGasUsed) shouldBe (0, f.executionLimit, BigInt(0))
      result.worldState.getCode(senderAddress) shouldBe ByteString.empty
      result.worldState.getStorage(senderAddress).load(FrameDefaultCode.KeySlot.toBigInt) shouldBe BigInt(0)
    }
    val exact = ok(signed(Vector(proofPlaceholder, selfApprove, setKeyFrame(exec = 33300, state = 231030))))
    only(exact).frames(2).status shouldBe 1
  }

  it should "refill an earlier set-key's state gas when a later one clears a word it had set" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // a contract verifier that accepts every claim, so 64-byte keys need no signature
    val verifier = Address(0xacce)
    val w = withCode(world, verifier, code("00"))
    val long = ByteString(Array.fill[Byte](64)(1))
    val short = long.take(43) ++ ByteString(new Array[Byte](21)) // its third stored word is zero
    def proofOf(key: ByteString) =
      frame(Frame.ModeProof, 0, Some(verifier), 10000, 0)
        .copy(data = FrameTransaction.encodeClaim(key, ByteString(new Array[Byte](32))))
    def setTo(key: ByteString) =
      setKeyFrame(exec = 60000, state = 400000)
        .copy(data = ByteString(FrameDefaultCode.SetKeySelector) ++ verifier.bytes ++ key)
    val t = signed(Vector(proofPlaceholder, proofOf(long), proofOf(short), selfApprove, setTo(long), setTo(short)))
    val receipt =
      preparator
        .executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)
        .fold(e => fail(e.reason), only)
    receipt.frames.map(_.status) shouldBe Vector(1, 1, 1, 1, 1, 1)
    // 23 + 3 x 64 state bytes at 1,530, less the 64 of the word the second frame cleared
    receipt.frames(4).stateGasUsed shouldBe BigInt(328950 - 97920)
    receipt.frames(5).stateGasUsed shouldBe BigInt(0)
  }

  it should "store a key the MCP tools read back, of any length and over a longer one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // a contract verifier that accepts every claim, so the keys need no signature
    val verifier = Address(0xacce)
    val w = withCode(world, verifier, code("00"))
    def key(size: Int) = ByteString(Array.tabulate[Byte](size)(i => (size + i).toByte))
    def proofOf(k: ByteString) =
      frame(Frame.ModeProof, 0, Some(verifier), 10000, 0)
        .copy(data = FrameTransaction.encodeClaim(k, ByteString(new Array[Byte](32))))
    def setTo(k: ByteString) =
      setKeyFrame(exec = 60000, state = 400000)
        .copy(data = ByteString(FrameDefaultCode.SetKeySelector) ++ verifier.bytes ++ k)
    // the last one leaves the third word of the key before it
    Seq(Seq(32), Seq(43), Seq(44), Seq(64), Seq(64, 40)).foreach { sizes =>
      val keys = sizes.map(key)
      val t = signed((proofPlaceholder +: keys.map(proofOf).toVector :+ selfApprove) ++ keys.map(setTo))
      val result = preparator
        .executeTransactions(Seq(SignedTransaction(t)), w, header)(using bogota)
        .fold(e => fail(e.reason), identity)
      only(result).frames.map(_.status).toSet shouldBe Set(1)
      val storage = result.worldState.getStorage(senderAddress)
      FrameKey.stored(FrameKey.Slots.map(slot => UInt256(storage.load(slot)).bytes)) shouldBe
        Some(FrameKey(verifier, keys.last))
      if sizes == Seq(64, 40) then storage.load(FrameKey.Slots(2)) should not be BigInt(0)
    }
  }

  "The default code" should "do nothing for data that names no operation, or for none" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq(ByteString.empty, ByteString(3), ByteString(0xca.toByte)).foreach { data =>
      val result = ok(signed(Vector(proofPlaceholder, selfApprove, setKeyFrame().copy(data = data))))
      (only(result).frames(2).status, only(result).frames(2).executionGasUsed) shouldBe (1, BigInt(100))
      result.worldState.getCode(senderAddress) shouldBe ByteString.empty
    }
  }

  // ── EIP-8565 VOUCH across the frames of a frame transaction ────────────────────────────────────────────────────
  // The vouching account's code writes the vouch for the one signature the probe recovers: `VOUCH(key, calldata word)`
  // and then reverts when that word is 2. The probe STATICCALLs ECRECOVER with that signature and stores
  // RETURNDATASIZE at slot 1: 32 when the vouch was seen, 0 when ECRECOVER returned nothing.

  private val vouchKeyPair: AsymmetricCipherKeyPair = keyPairFromPrvKey(BigInt(0x8565))
  private val Vouchee: Address = Address(vouchKeyPair)
  private val Prober = Address(Hex.decode("00000000000000000000000000000000000b8565"))
  private val vouchedDigest: ByteString = kec256(ByteString("EIP-8565 frame test".getBytes("UTF-8")))
  private val vouchedSig: ECDSASignature = ECDSASignature.sign(vouchedDigest.toArray, vouchKeyPair)
  private val vouchedInput: ByteString =
    vouchedDigest ++ UInt256(BigInt(vouchedSig.v.toInt)).bytes ++ UInt256(vouchedSig.r).bytes ++ UInt256(
      vouchedSig.s
    ).bytes

  // CALLDATALOAD(0), DUP1, PUSH32 keccak256(input), VOUCH, then: JUMPI over the revert unless the word is 2
  private val VoucheeCode: ByteString = code(
    "600035" + "80" + "7f" + Hex.toHexString(kec256(vouchedInput).toArray) + "a5" + "6002" + "14" + "602d" + "57" +
      "00" + "5b" + "60006000fd"
  )

  // MSTORE the four input words at 0, STATICCALL(50000, 0x01, 0, 128, 128, 32), SSTORE(1, RETURNDATASIZE)
  private val ProberCode: ByteString = code(
    vouchedInput
      .grouped(32)
      .zipWithIndex
      .map { case (w, i) => "7f" + Hex.toHexString(w.toArray) + f"60${i * 32}%02x52" }
      .mkString + "6020" + "6080" + "6080" + "6000" + "6001" + "61c350" + "fa" + "50" + "3d" + "6001" + "55" + "00"
  )

  private def vouchWorld: InMemoryWorldStateProxy =
    withCode(withCode(world, Vouchee, VoucheeCode), Prober, ProberCode)

  private def vouchFrame(word: Int, flags: Long = 0): Frame =
    Frame(Frame.ModeSender, flags, Some(Vouchee), 100000, 0, 0, UInt256(word).bytes)
  private val probeFrame: Frame = frame(Frame.ModeSender, 0, Some(Prober), 100000, 97920)

  /** The probe's RETURNDATASIZE, and the frame statuses of everything between the approval and the probe. */
  private def probed(frames: Vector[Frame]): (BigInt, Seq[Int]) =
    val t = signed(Vector(proofPlaceholder, selfApprove) ++ frames :+ probeFrame)
    val result = preparator
      .executeTransactions(Seq(SignedTransaction(t)), vouchWorld, header)(using bogota)
      .fold(e => fail(s"rejected: ${e.reason}"), identity)
    val statuses = only(result).frames.map(_.status)
    (result.worldState.getStorage(Prober).load(UInt256(1)), statuses.slice(2, statuses.size - 1))

  "A VOUCH" should "be seen by ECRECOVER in a later frame, and not without one" taggedAs (UnitTest, ConsensusTest) in {
    probed(Vector.empty) shouldBe (BigInt(0), Seq.empty)
    probed(Vector(vouchFrame(1))) shouldBe (BigInt(32), Seq(1))
  }

  it should "be cleared by a later VOUCH of zero" taggedAs (UnitTest, ConsensusTest) in {
    probed(Vector(vouchFrame(1), vouchFrame(0))) shouldBe (BigInt(0), Seq(1, 1))
  }

  it should "be undone with a frame that reverts, and kept by an earlier frame's success" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // the frame vouches and then reverts: its vouch goes with it
    probed(Vector(vouchFrame(2))) shouldBe (BigInt(0), Seq(0))
    // an earlier frame's vouch survives a later frame's failure
    probed(Vector(vouchFrame(1), vouchFrame(2))) shouldBe (BigInt(32), Seq(1, 0))
  }

  it should "be undone with an atomic batch whose later frame fails" taggedAs (UnitTest, ConsensusTest) in {
    // the first frame succeeds, the batch's last frame reverts: both are unrolled, the vouch with them
    probed(Vector(vouchFrame(1, Frame.AtomicBatchFlag), vouchFrame(2))) shouldBe (BigInt(0), Seq(1, 0))
  }

  it should "not outlive its transaction: the next transaction of the block starts with none" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // signed(), at a given nonce
    def signedAt(nonce: Int, frames: Vector[Frame]): FrameTransaction =
      val unsigned = tx(frames).copy(nonce = nonce)
      val sig = ECDSASignature.sign(FrameTransaction.signatureHash(unsigned).toArray, senderKeyPair)
      val proof =
        ByteString((sig.v - 27).toByte) ++ ByteString(UInt256(sig.r).bytes.toArray) ++
          ByteString(UInt256(sig.s).bytes.toArray)
      unsigned.copy(frames = frames.head.copy(data = frames.head.data.take(66) ++ proof) +: frames.tail)
    val vouching = signedAt(0, Vector(proofPlaceholder, selfApprove, vouchFrame(1), probeFrame))
    val probing = signedAt(1, Vector(proofPlaceholder, selfApprove, probeFrame))
    def slot(txs: SignedTransaction*) =
      preparator
        .executeTransactions(txs, vouchWorld, header)(using bogota)
        .fold(e => fail(s"rejected: ${e.reason}"), _.worldState.getStorage(Prober).load(UInt256(1)))
    // the first transaction alone sees its vouch (32); with the second after it, the probe ran and saw none (0)
    slot(SignedTransaction(vouching)) shouldBe BigInt(32)
    slot(SignedTransaction(vouching), SignedTransaction(probing)) shouldBe BigInt(0)
  }
