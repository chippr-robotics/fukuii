package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.FramePrefixSimulator.Failure
import com.chipprbots.ethereum.ledger.FramePrefixSimulator.PrefixBounds
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.FrameEvaluationConfig
import com.chipprbots.ethereum.transactions.FrameTestTxs
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.FrameDefaultCode
import com.chipprbots.ethereum.vm.ProgramErrorText
import com.chipprbots.ethereum.vm.SelfDelegateOpCode
import com.chipprbots.ethereum.vm.ValidationPrefixTracer

/** Spec 033 T007 slice P5: the public mempool's simulation of an EIP-8141 validation prefix that runs code (EIP-8141 @
  * 2a8d5a46, "Mempool": "Validation Trace Rules", "Banned Opcodes", "Acceptance Algorithm" steps 6 and 7). One vector
  * per rule: the sender's code (or a contract verifier's) does one thing, then approves execution and payment
  * (`APPROVE(0, 0, 3)`), so the only reason for a refusal is the rule under test. The rule names are go-ethereum's
  * framepool words (`core/txpool/framepool/simulate.go`, hegota-devnet-0 @ 94a7e8fa).
  *
  * No reference client publishes pool vectors; each expectation is read off the EIP text and framepool's `simulate`.
  */
// scalastyle:off magic.number
class FramePrefixSimulatorSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private given bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val head: BlockHeader = amsterdamHeader(50, 500)
  private val chainId = bogota.chainId.value

  private val Initial = BigInt(10).pow(21)
  private val Wallet = Address(Hex.decode("00000000000000000000000000000000000a11e7"))
  private val Helper = Address(Hex.decode("0000000000000000000000000000000000001e1b"))
  private val Looper = Address(Hex.decode("000000000000000000000000000000000000100b"))
  private val Delegated7702 = Address(Hex.decode("0000000000000000000000000000000000007702"))
  private val Delegated7851 = Address(Hex.decode("0000000000000000000000000000000000007851"))
  private val Nobody = Address(Hex.decode("00000000000000000000000000000000000000e1"))
  private val Verifier = Address(Hex.decode("000000000000000000000000000000000000ce71"))

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def hex(a: Address) = Hex.toHexString(a.toArray)

  /** APPROVE(offset 0, length 0, scope APPROVE_EXECUTION_AND_PAYMENT). */
  private val Approve = "60035f5faa"

  private def withCode(w: InMemoryWorldStateProxy, a: Address, c: ByteString, balance: BigInt = 0) =
    w.saveAccount(a, Account(nonce = UInt256(1), balance = UInt256(balance), codeHash = CodeHash(kec256(c))))
      .saveCode(a, c)

  private val emptyWorld: InMemoryWorldStateProxy =
    InMemoryWorldStateProxy(
      setup.storagesInstance.storages.evmCodeStorage,
      setup.blockchain.getBackingMptStorage(-1),
      (_: BigInt) => None,
      bogota.accountStartNonce,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = EvmConfig.forBlock(head.number.value, head.unixTimestamp, bogota).noEmptyAccounts,
      ethCompatibleStorage = bogota.ethCompatibleStorage
    )

  /** The head's world: a funded key-holding sender, helpers, a looping helper, two delegated accounts, the canonical
    * expiry verifier, and the wallet (the sender with code) holding `walletCode`, with 9 in its slot 5.
    */
  private def world(walletCode: String, verifierCode: String = "00"): InMemoryWorldStateProxy =
    val w0 = emptyWorld.saveAccount(senderAddress, Account(nonce = UInt256(0), balance = UInt256(Initial)))
    val w1 = withCode(w0, Wallet, code(walletCode), Initial)
    val w2 = w1.saveStorage(Wallet, w1.getStorage(Wallet).store(5, 9))
    val w3 =
      withCode(withCode(withCode(w2, Helper, code("5f5400")), Looper, code("5b5f56")), Verifier, code(verifierCode))
    val w4 = withCode(w3, Delegated7702, code("ef0100" + hex(Helper)))
    val w5 = withCode(w4, Delegated7851, code("ef0101" + hex(Helper)))
    withCode(w5, FrameTransaction.ExpiryVerifier, ValidationPrefixTracer.CanonicalExpiryVerifierCode)

  /** A frame transaction from the wallet: the signer's secp256k1 proof (frame 0), then `self_verify` (frame 1). */
  private def fromWallet(frames: Seq[Frame] = Nil): FrameTransaction =
    FrameTestTxs.signed(
      senderKeyPair,
      chainId,
      frames ++ Seq(FrameTestTxs.selfVerify(exec = 60_000), FrameTestTxs.call()),
      sender = Some(Wallet)
    )

  private def simulate(walletCode: String, verifierCode: String = "00") =
    FramePrefixSimulator.simulate(fromWallet(), PrefixBounds(1, None, Wallet), head, world(walletCode, verifierCode))

  /** STATICCALL(gas, target, 0, 0, 0, 0), its result popped; the gas is GAS unless given. */
  private def staticCall(target: Address, gas: String = "5a") = s"5f5f5f5f73${hex(target)}${gas}fa50"

  // --- what passes -------------------------------------------------------------------------------------------------

  "a wallet's validation prefix" should "be admitted when it only approves" taggedAs (UnitTest, ConsensusTest) in {
    simulate(Approve).isRight shouldBe true
  }

  it should "admit GAS immediately before a *CALL, a call to a contract and to a precompile" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // Verifier's code is a STOP: a helper contract that reads nothing
    simulate(staticCall(Verifier) + Approve).isRight shouldBe true
    simulate(staticCall(Address(4)) + Approve).isRight shouldBe true
  }

  it should "be marked local-only when it breaks a trace rule of v1.0.0 that this pool allows (B-1117)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val call = "call other than a staticcall to a pure precompile"
    simulate(Approve).map(_.localOnly) shouldBe Right(None)
    // STATICCALL to a precompile, with GAS right before it
    simulate(staticCall(Address(4)) + Approve).map(_.localOnly) shouldBe Right(None)
    // to a contract, to ECRECOVER under EIP-8151 (it reads state), and by DELEGATECALL to a precompile
    simulate(staticCall(Verifier) + Approve).map(_.localOnly) shouldBe Right(Some(call))
    simulate(staticCall(Address(1)) + Approve).map(_.localOnly) shouldBe
      Right(Option.when(EvmConfig.forBlock(head.number.value, head.unixTimestamp, bogota).eip8151Enabled)(call))
    simulate(s"5f5f5f5f73${hex(Address(4))}61ffff" + "f450" + Approve).map(_.localOnly) shouldBe Right(Some(call))
    simulate(s"5f5f5f5f73${hex(Address(4))}5af450" + Approve).map(_.localOnly) shouldBe
      Right(Some("gas not followed by staticcall"))
    // EXTCODESIZE
    simulate(s"73${hex(Verifier)}3b50" + Approve).map(_.localOnly) shouldBe Right(Some("EXTCODESIZE"))
    // a contract verifier's own calls are held to the pure context, not to this
  }

  // --- "Banned Opcodes" --------------------------------------------------------------------------------------------

  it should "refuse every banned opcode, SETSELFDELEGATE through bannedInValidationPrefix" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val banned: Seq[(Int, String)] = Seq(
      0x3a -> "3a50", // GASPRICE
      0x40 -> "5f4050", // BLOCKHASH
      0x41 -> "4150", // COINBASE
      0x43 -> "4350", // NUMBER
      0x44 -> "4450", // PREVRANDAO / DIFFICULTY
      0x45 -> "4550", // GASLIMIT
      0x48 -> "4850", // BASEFEE
      0x4a -> "4a50", // BLOBBASEFEE
      0x4b -> "4b50", // SLOTNUM
      0x31 -> "303150", // BALANCE
      0x47 -> "4750", // SELFBALANCE
      0xfe -> "fe", // INVALID
      0xff -> "5fff", // SELFDESTRUCT
      SelfDelegateOpCode.Code -> f"5f${SelfDelegateOpCode.Code}%02x" // SETSELFDELEGATE (0xa7, provisional)
    )
    banned.foreach { (op, prefix) =>
      withClue(f"0x$op%02x: ") {
        simulate(prefix + Approve) shouldBe
          Left(Failure.Trace(s"banned opcode ${ProgramErrorText.opCodeName(op.toByte)}"))
      }
    }
    SelfDelegateOpCode.bannedInValidationPrefix(com.chipprbots.ethereum.vm.SETSELFDELEGATE) shouldBe true
  }

  it should "refuse TIMESTAMP outside the canonical expiry verifier, and allow it there" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    simulate("4250" + Approve) shouldBe Left(Failure.Trace("timestamp outside canonical expiry verifier"))
    // [proof, expiry_verify, self_verify]: the canonical code at EXPIRY_VERIFIER reads TIMESTAMP in frame 1
    val tx = FrameTestTxs.signed(
      senderKeyPair,
      chainId,
      Seq(FrameTestTxs.expiry(deadline = 600), FrameTestTxs.selfVerify(exec = 60_000), FrameTestTxs.call()),
      sender = Some(Wallet)
    )
    FramePrefixSimulator.simulate(tx, PrefixBounds(2, Some(1), Wallet), head, world(Approve)).isRight shouldBe true
    // and an expired deadline fails the frame, so the transaction is invalid
    val expired = FrameTestTxs.signed(
      senderKeyPair,
      chainId,
      Seq(FrameTestTxs.expiry(deadline = 499), FrameTestTxs.selfVerify(exec = 60_000), FrameTestTxs.call()),
      sender = Some(Wallet)
    )
    FramePrefixSimulator.simulate(expired, PrefixBounds(2, Some(1), Wallet), head, world(Approve)) shouldBe
      Left(Failure.Invalid("VERIFY frame 1 failed"))
  }

  it should "refuse GAS not followed by a *CALL" taggedAs (UnitTest, ConsensusTest) in {
    simulate("5a50" + Approve) shouldBe Left(Failure.Trace("gas not followed by call"))
    // the last byte of the code: nothing follows (APPROVE ends a frame, so this frame never approves either)
    simulate("5a") shouldBe Left(Failure.Trace("gas not followed by call"))
  }

  it should "refuse CREATE, CREATE2 and SSTORE outside a deploy frame" taggedAs (UnitTest, ConsensusTest) in {
    simulate("5f5f5ff0" + Approve) shouldBe Left(Failure.Trace("creation outside deploy frame"))
    simulate("5f5f5f5ff5" + Approve) shouldBe Left(Failure.Trace("creation outside deploy frame"))
    simulate("60015f55" + Approve) shouldBe Left(Failure.Trace("storage write outside sender deploy"))
  }

  // --- "Validation Trace Rules": state access ----------------------------------------------------------------------

  it should "read the sender's storage, directly and through DELEGATECALL, and refuse any other account's" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    simulate("60055450" + Approve).map(_.senderSlots) shouldBe Right(Map(BigInt(5) -> BigInt(9)))
    // Helper runs SLOAD(0) in the wallet's storage under DELEGATECALL
    simulate(s"5f5f5f5f73${hex(Helper)}5af450" + Approve).map(_.senderSlots) shouldBe Right(Map(BigInt(0) -> BigInt(0)))
    simulate(staticCall(Helper) + Approve) shouldBe Left(Failure.Trace("foreign storage read"))
  }

  it should "refuse a CALL* or EXTCODE* to an EIP-7702 (0xef0100) or EIP-7851 (0xef0101) delegation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    simulate(staticCall(Delegated7702) + Approve) shouldBe Left(Failure.Trace("delegated nested target"))
    simulate(staticCall(Delegated7851) + Approve) shouldBe Left(Failure.Trace("delegated nested target"))
    simulate(s"73${hex(Delegated7851)}3b50" + Approve) shouldBe Left(Failure.Trace("delegated nested target"))
  }

  it should "refuse a CALL* or EXTCODE* to an account without code that is not a precompile" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    simulate(staticCall(Nobody) + Approve) shouldBe Left(Failure.Trace("empty nested target"))
    simulate(s"73${hex(Nobody)}3b50" + Approve) shouldBe Left(Failure.Trace("empty nested target"))
    // a precompile has no code and is allowed; EXTCODEHASH of it makes its emptiness a dependency
    simulate("60043f50" + Approve).map(_.accounts(Address(4))._1) shouldBe Right(FramePrefixSimulator.Fields.All)
  }

  it should "refuse a value-bearing CALL" taggedAs (UnitTest, ConsensusTest) in {
    simulate(s"5f5f5f5f600173${hex(Verifier)}5af150" + Approve) shouldBe
      Left(Failure.Trace("value-bearing call or creation"))
  }

  it should "refuse a read of a frame's gas used (FRAMEPARAM 0x0a)" taggedAs (UnitTest, ConsensusTest) in {
    simulate("600a5fb350" + Approve) shouldBe Left(Failure.Trace("frame gas usage read"))
  }

  it should "refuse a nested call that runs out of gas" taggedAs (UnitTest, ConsensusTest) in {
    simulate(staticCall(Looper, gas = "6103e8") + Approve) shouldBe Left(Failure.Trace("out of gas in nested call"))
  }

  // --- "Validation Trace Rules": approval ----------------------------------------------------------------------------

  it should "refuse a prefix frame that reverts, and one that ends without its APPROVE" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    simulate("5f5ffd") shouldBe Left(Failure.Invalid("VERIFY frame 1 failed"))
    simulate("00") shouldBe Left(Failure.Invalid("the prefix did not approve execution"))
    // self_verify must approve payment too: APPROVE_EXECUTION (0x2) alone leaves no payer
    simulate("60025f5faa") shouldBe Left(Failure.Invalid(s"the prefix did not approve payment by $Wallet"))
    // APPROVE_PAYMENT (0x1) before execution is approved reverts the frame: the transaction is invalid
    simulate("60015f5faa") shouldBe Left(Failure.Invalid("VERIFY frame 1 failed"))
  }

  it should "report the first rule broken even when the frame then fails" taggedAs (UnitTest, ConsensusTest) in {
    simulate("4150" + "5f5ffd") shouldBe Left(Failure.Trace("banned opcode COINBASE"))
  }

  // --- proof frames to a contract verifier --------------------------------------------------------------------------

  /** [secp256k1 proof, contract proof to Verifier, self_verify by the default code, call], from the key-holding sender.
    */
  private def withContractProof(verifierCode: String) =
    val tx = FrameTestTxs.signed(
      senderKeyPair,
      chainId,
      Seq(FrameTestTxs.contractProof(Verifier, senderAddress), FrameTestTxs.selfVerify(), FrameTestTxs.call())
    )
    FramePrefixSimulator.simulate(tx, PrefixBounds(2, None, senderAddress), head, world(Approve, verifierCode))

  "a proof frame to a contract verifier" should "be decided by running the verifier" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    withContractProof("00").isRight shouldBe true
    withContractProof("5f5ffd") shouldBe Left(Failure.Invalid("proof frame 1: the claim does not hold"))
  }

  it should "allow GAS in a proof frame, and refuse a banned opcode there" taggedAs (UnitTest, ConsensusTest) in {
    withContractProof("5a5000").isRight shouldBe true
    withContractProof("425000") shouldBe Left(Failure.Trace("timestamp outside canonical expiry verifier"))
  }

  it should "refuse a delegated verifier (the frame loop's own rule)" taggedAs (UnitTest, ConsensusTest) in {
    withContractProof("ef0100" + hex(Helper)) shouldBe Left(Failure.Invalid("proof frame 1: the claim does not hold"))
  }

  // --- the dependency set ("Acceptance Algorithm" step 7, "Revalidation") -------------------------------------------

  "the dependency set" should "hold what the prefix read, and see a change to it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val walletCode = "60055450" + staticCall(Verifier) + Approve
    val w = world(walletCode)
    val deps = FramePrefixSimulator.simulate(fromWallet(), PrefixBounds(1, None, Wallet), head, w).toOption.get
    deps.accounts(Wallet)._1 shouldBe FramePrefixSimulator.Fields.All
    deps.accounts(Verifier)._1 shouldBe FramePrefixSimulator.Fields.Code
    deps.accounts.keySet should contain(FrameTransaction.Secp256k1Verifier)
    deps.senderSlots shouldBe Map(BigInt(5) -> BigInt(9))
    deps.always shouldBe false

    deps.unchangedIn(w) shouldBe true
    // what it does not track: the helper's balance
    deps.unchangedIn(withCode(w, Verifier, code("00"), balance = 1)) shouldBe true
    // what it tracks: the helper's code, the sender's slot, nonce and balance
    deps.unchangedIn(withCode(w, Verifier, code("5f5ffd"))) shouldBe false
    deps.unchangedIn(w.saveStorage(Wallet, w.getStorage(Wallet).store(5, 10))) shouldBe false
    val wallet = w.getAccount(Wallet).get
    deps.unchangedIn(w.saveAccount(Wallet, wallet.copy(nonce = UInt256(2)))) shouldBe false
    deps.unchangedIn(w.saveAccount(Wallet, wallet.copy(balance = UInt256(1)))) shouldBe false
  }

  it should "carry the fork rules, equal at two heads of one fork and not across a fork boundary" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val deps = simulate(Approve).toOption.get
    FramePrefixSimulator.sameRules(deps.rules, EvmConfig.forBlock(51, Timestamp(512), bogota)) shouldBe true
    FramePrefixSimulator.sameRules(deps.rules, EvmConfig.forBlock(51, Timestamp(399), bogota)) shouldBe false
  }

  // --- EIP-8151 signer dependencies (slice P7) ----------------------------------------------------------------------

  /** A fixed key: the private key is the Keccak-256 of `label`, so every run signs the same bytes. */
  private def keyOf(label: String) = keyPairFromPrvKey(kec256(label.getBytes))

  private val signerKey = keyOf("fukuii P7 simulator signer")
  private val Signer = Address(signerKey)
  private val Relay = Address(Hex.decode("0000000000000000000000000000000000000e1a"))
  private val OtherDigest = ByteString(kec256("some other message".getBytes))

  /** The wallet's tx simulated, the world where the wallet runs `walletCode(sigHash)`, the relay runs
    * `relayCode(sigHash)`, and the signer holds `signerCode` (no account when `None`), and that world before the
    * signer's code was added.
    */
  private def signerRun(
      walletCode: ByteString => String,
      relayCode: ByteString => String = _ => "00",
      signerCode: Option[String] = None
  ) =
    val tx = fromWallet()
    val sigHash = FrameTransaction.signatureHash(tx)
    val w0 = withCode(world(walletCode(sigHash)), Relay, code(relayCode(sigHash)))
    val w = signerCode.fold(w0)(c => withCode(w0, Signer, code(c)))
    (FramePrefixSimulator.simulate(tx, PrefixBounds(1, None, Wallet), head, w), w, w0)

  private def recovers(digest: ByteString, op: String = "fa") = FrameTestTxs.ecRecoverCode(digest, signerKey, op)

  "an EIP-8151 code class" should "be the precompile's account code check: permitted or rejected" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import FramePrefixSimulator.CodeClass.*
    FramePrefixSimulator.CodeClass.of(ByteString.empty) shouldBe Permitted
    FramePrefixSimulator.CodeClass.of(code("ef0100" + hex(Helper))) shouldBe Permitted
    // EIP-7851's ECDSA-disabled delegation is rejected ("including an ECDSA-disabled delegation 0xef0101")
    FramePrefixSimulator.CodeClass.of(code("ef0101" + hex(Helper))) shouldBe Rejected
    FramePrefixSimulator.CodeClass.of(code("00")) shouldBe Rejected
    // not exactly 23 bytes: not an indicator
    FramePrefixSimulator.CodeClass.of(code("ef0100" + hex(Helper) + "00")) shouldBe Rejected
    FramePrefixSimulator.CodeClass.of(code("ef0100" + hex(Helper).drop(2))) shouldBe Rejected
  }

  "a prefix that calls ECRECOVER" should "record the recovered signer and its class" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (deps, _, _) = signerRun(h => recovers(h) + Approve)
    deps.map(_.signers) shouldBe Right(Map(Signer -> FramePrefixSimulator.CodeClass.Permitted))
    // the set is complete: no re-simulation at every head any more
    deps.map(_.always) shouldBe Right(false)
    // and the signer is not a code dependency: its code hash is not what the prefix depends on, its class is
    deps.map(_.accounts.contains(Signer)) shouldBe Right(false)
  }

  it should "record a recovery over any digest alike (EIPs#12967: the signature hash is no longer told apart)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    signerRun(_ => recovers(OtherDigest) + Approve)._1.map(_.signers) shouldBe
      Right(Map(Signer -> FramePrefixSimulator.CodeClass.Permitted))
    signerRun(h => recovers(h) + Approve)._1.map(_.signers) shouldBe
      Right(Map(Signer -> FramePrefixSimulator.CodeClass.Permitted))
  }

  it should "record it through every call opcode, and through a contract the prefix calls" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq("fa", "f4", "f1", "f2").foreach { op =>
      withClue(s"opcode $op: ") {
        signerRun(h => recovers(h, op) + Approve)._1.map(_.signers.keySet) shouldBe Right(Set(Signer))
      }
    }
    // the wallet STATICCALLs the relay, whose code calls ECRECOVER (depth 2)
    val (viaRelay, _, _) = signerRun(_ => staticCall(Relay) + Approve, relayCode = h => recovers(h) + "00")
    viaRelay.map(_.signers.keySet) shouldBe Right(Set(Signer))
  }

  it should "record a signer the code check rejected, whose call returned nothing" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    signerRun(h => recovers(h) + Approve, signerCode = Some("00"))._1.map(_.signers) shouldBe
      Right(Map(Signer -> FramePrefixSimulator.CodeClass.Rejected))
  }

  it should "record nothing for a recovery that fails" taggedAs (UnitTest, ConsensusTest) in {
    // r = s = 0: ECRECOVER returns nothing, reads no code
    val (deps, _, _) = signerRun(_ => staticCall(Address(1)) + Approve)
    deps.map(_.signers) shouldBe Right(Map.empty)
    deps.map(_.always) shouldBe Right(false)
  }

  it should "revalidate only when a signer's class changes, either way" taggedAs (UnitTest, ConsensusTest) in {
    val (permitted, w, _) = signerRun(h => recovers(h) + Approve)
    val deps = permitted.toOption.get
    deps.unchangedIn(w) shouldBe true
    // touched, class unchanged: a balance, an EIP-7702 delegation adopted
    deps.unchangedIn(w.saveAccount(Signer, Account(balance = UInt256(5)))) shouldBe true
    deps.unchangedIn(withCode(w, Signer, code("ef0100" + hex(Helper)))) shouldBe true
    // permitted to rejected: code adopted, or the EIP-7851 indicator
    deps.unchangedIn(withCode(w, Signer, code("00"))) shouldBe false
    deps.unchangedIn(withCode(w, Signer, code("ef0101" + hex(Helper)))) shouldBe false
    // rejected to permitted: code removed (a reorganisation), or replaced by an EIP-7702 indicator
    val (rejected, wr, noCode) = signerRun(h => recovers(h) + Approve, signerCode = Some("00"))
    val rdeps = rejected.toOption.get
    rdeps.unchangedIn(wr) shouldBe true
    rdeps.unchangedIn(withCode(wr, Signer, code("5f00"))) shouldBe true
    rdeps.unchangedIn(noCode) shouldBe false
    rdeps.unchangedIn(withCode(wr, Signer, code("ef0100" + hex(Helper)))) shouldBe false
  }

  it should "read the input as the precompile reads it: zero-padded when short, cut at 128 bytes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val sigHash = FrameTransaction.signatureHash(fromWallet())
    // A fixed key whose signature over this signature hash has an `s` ending in a zero byte: 127 input bytes (the last
    // byte of `s` left out, and zero-padded back by the precompile) still recover it. The search is deterministic
    // (RFC 6979 signing, fixed labels); about one key in 256 qualifies.
    val key = (1 to 4096).iterator
      .map(i => keyOf(s"fukuii P7 short input $i"))
      .find(k => ECDSASignature.sign(sigHash.toArray, k).s % 256 == 0)
      .getOrElse(fail("no key in 4096 signs this hash with an s ending in a zero byte"))
    def run(argsSize: Int) =
      simulate(FrameTestTxs.ecRecoverCode(sigHash, key, argsSize = argsSize) + Approve).map(_.signers.keySet)
    val recovered = Right(Set(Address(key)))
    // shorter than 128 bytes: the missing bytes are zero, and the recovery is the one of a full input
    run(127) shouldBe recovered
    // longer than 128 bytes: the precompile reads the first 128, and so does the record
    run(160) shouldBe recovered
    // shorter than 128 bytes with `v` cut: recovery fails, nothing is read, nothing recorded
    run(63) shouldBe Right(Set.empty)
    // shorter than 32 bytes: `v`, `r` and `s` are zero, so no input this short recovers an address, over the signature
    // hash or any other digest
    run(31) shouldBe Right(Set.empty)
    run(0) shouldBe Right(Set.empty)
  }

  // --- a deploy frame (slice P6): "[deploy, self_verify]" ---------------------------------------------------------

  private val SetSelfDelegate = "a7"
  private val Factory = Address(Hex.decode("000000000000000000000000000000000000fac7"))

  /** Init code that runs `prelude` at the account it creates, then returns `Approve` as its runtime code. */
  private def initCode(prelude: String = "") = code(prelude + "64" + Approve + "5f526005601bf3")

  /** Factory code: the init code into memory, then CREATE2(value, offset, size, salt 0) or CREATE(value, ...). */
  private def factoryCode(init: ByteString, create2: Boolean = true, value: String = "5f", salt: String = "5f") =
    val n = init.length
    val push = f"${0x5f + n}%02x" + Hex.toHexString(init.toArray) + "5f52"
    val args = f"60$n%02x" + f"60${32 - n}%02x" + value
    code(if create2 then push + salt + args + "f550" + "00" else push + args + "f050" + "00")

  /** Where CREATE2 from [[Factory]] with salt 0 puts `init`'s account. */
  private def create2Target(init: ByteString) = world(Approve).create2Address(Factory, UInt256.Zero, init)

  /** `[proof by the signer, deploy to factory, self_verify, call]` from `sender`, run against a world where the factory
    * holds `factory` (and the sender `senderCode`, none by default).
    */
  private def deploying(
      sender: Address,
      factory: ByteString,
      factoryAt: Address = Factory,
      extra: InMemoryWorldStateProxy => InMemoryWorldStateProxy = identity
  ) =
    val tx = FrameTestTxs.signed(
      senderKeyPair,
      chainId,
      Seq(
        FrameTestTxs.deploy(factoryAt, exec = 80_000, state = 400_000),
        FrameTestTxs.selfVerify(exec = 10_000),
        FrameTestTxs.call()
      ),
      sender = Some(sender)
    )
    val w0 = extra(withCode(world(Approve), Factory, factory))
    // the sender pays: a counterfactual address is funded before its deployment
    val w = if w0.getAccount(sender).isDefined then w0 else w0.saveAccount(sender, Account(balance = UInt256(Initial)))
    FramePrefixSimulator.simulate(tx, PrefixBounds(2, None, sender, Some(1)), head, w)

  "a deploy frame" should "be admitted when it creates the sender's code, which then approves" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val init = initCode()
    val deps = deploying(create2Target(init), factoryCode(init))
    deps.map(_.accounts(Factory)._1) shouldBe Right(FramePrefixSimulator.Fields.Code)
    deps.map(_.accounts(create2Target(init))._1) shouldBe Right(FramePrefixSimulator.Fields.All)
    // a CREATE2 creator far from the nonce limit is not a nonce dependency (a shared factory)
    deps.map(_.accounts(Factory)._1.nonce) shouldBe Right(false)
  }

  it should "allow SSTORE to the sender's storage there, and record the slot" taggedAs (UnitTest, ConsensusTest) in {
    val init = initCode(prelude = "6001600755") // SSTORE(7, 1) at the account being created
    deploying(create2Target(init), factoryCode(init)).map(_.senderSlots) shouldBe Right(Map(BigInt(7) -> BigInt(0)))
  }

  it should "record the creator's nonce for a CREATE, whose address it names" taggedAs (UnitTest, ConsensusTest) in {
    val init = initCode()
    // withCode gives the factory nonce 1: CREATE's address is keccak(rlp([factory, 1]))[12:] (`createAddress` reads
    // the nonce the creation has already incremented, so it is asked with 2)
    val bumped = withCode(world(Approve), Factory, factoryCode(init, create2 = false))
    val target =
      bumped.saveAccount(Factory, bumped.getAccount(Factory).get.copy(nonce = UInt256(2))).createAddress(Factory)
    deploying(target, factoryCode(init, create2 = false)).map(_.accounts(Factory)._1.nonce) shouldBe Right(true)
  }

  it should "refuse a creation of any account but the sender" taggedAs (UnitTest, ConsensusTest) in {
    val init = initCode()
    // salt 1: another address than the sender's
    deploying(create2Target(init), factoryCode(init, salt = "6001")) shouldBe
      Left(Failure.Trace("creation outside sender deploy"))
  }

  it should "refuse a creation that carries value" taggedAs (UnitTest, ConsensusTest) in {
    val init = initCode()
    deploying(create2Target(init), factoryCode(init, value = "6001")) shouldBe
      Left(Failure.Trace("value-bearing call or creation"))
  }

  it should "refuse a write to the factory's storage" taggedAs (UnitTest, ConsensusTest) in {
    val init = initCode()
    deploying(create2Target(init), code("6001600755") ++ factoryCode(init)) shouldBe
      Left(Failure.Trace("storage write outside sender deploy"))
  }

  it should "refuse a sender that has code already, and a delegated factory (framepool)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val init = initCode()
    deploying(Wallet, factoryCode(init)) shouldBe Left(Failure.Trace("deploy sender already has code"))
    deploying(create2Target(init), factoryCode(init), factoryAt = Delegated7702) shouldBe
      Left(Failure.Trace("delegated deploy factory"))
  }

  it should "admit SETSELFDELEGATE in the sender's initcode, and depend on the delegate's code" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // EIP-7851 "Public Mempool" (EIPs#12947, #12971): the sender is created as a delegation to Wallet, which approves
    val init = code("73" + hex(Wallet) + SetSelfDelegate)
    val deps = deploying(create2Target(init), factoryCode(init))
    deps.isRight shouldBe true
    deps.map(_.accounts(Wallet)._1) shouldBe Right(FramePrefixSimulator.Fields.Code)
  }

  it should "still refuse SETSELFDELEGATE in the factory's own code, which is not being created" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val init = code("73" + hex(Wallet) + SetSelfDelegate)
    val banned =
      Left(Failure.Trace(s"banned opcode ${ProgramErrorText.opCodeName(SelfDelegateOpCode.Code.toByte)}"))
    // PUSH0, SETSELFDELEGATE in the deploy frame, run by the factory (current account: the factory)
    deploying(create2Target(init), code("5f" + SetSelfDelegate) ++ factoryCode(init)) shouldBe banned
  }

  it should "refuse a deploy that leaves the sender without code, though the default code approves" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // the factory does nothing; the key-holding sender's default code approves on its claim
    deploying(senderAddress, code("00")) shouldBe Left(Failure.Trace("deploy installed no sender code"))
    // and a deploy frame that reverts ("a frame in the validation prefix reverts") installs nothing either
    deploying(senderAddress, code("5f5ffd")) shouldBe Left(Failure.Trace("deploy installed no sender code"))
  }

  // --- a paymaster (slice P6): "[only_verify, pay]" ----------------------------------------------------------------

  private val Paymaster = Address(Hex.decode("00000000000000000000000000000000000009a7"))

  /** APPROVE(offset 0, length 0, scope APPROVE_PAYMENT). */
  private val ApprovePayment = "60015f5faa"

  /** `[proof by the signer, only_verify, pay to payer, call]` from the key-holding sender (default code), with the
    * paymaster holding `paymasterCode`.
    */
  private val sponsorKey = keyPairFromPrvKey(kec256("fukuii P6 simulator sponsor".getBytes))
  private val Sponsor = Address(sponsorKey)

  private def sponsored(paymasterCode: String, payer: Address = Paymaster, keys: Seq[Int] = Seq(0)) =
    val signers = keys.map(Seq(senderKeyPair, sponsorKey)(_))
    val tx = FrameTestTxs.signedBy(signers, chainId, FrameTestTxs.onlyVerifyThenPay(payer) :+ FrameTestTxs.call())
    val w = withCode(world(Approve), Paymaster, code(paymasterCode), balance = Initial)
      .saveAccount(Sponsor, Account(balance = UInt256(Initial)))
    val end = keys.size + 1
    FramePrefixSimulator.simulate(tx, PrefixBounds(end, None, payer), head, w)

  "a pay frame" should "be admitted when the paymaster's code approves payment, its balance and code tracked" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val deps = sponsored(ApprovePayment)
    deps.map(_.accounts(Paymaster)._1) shouldBe
      Right(FramePrefixSimulator.Fields(nonce = false, balance = true, code = true))
  }

  it should "trace the paymaster's code like any other (no canonical paymaster exception)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    sponsored("5f5450" + ApprovePayment) shouldBe Left(Failure.Trace("foreign storage read"))
    sponsored("4750" + ApprovePayment) shouldBe Left(Failure.Trace("banned opcode SELFBALANCE"))
    sponsored("00") shouldBe Left(Failure.Invalid(s"the prefix did not approve payment by $Paymaster"))
  }

  it should "admit a default-code sponsor only on its own key's claim" taggedAs (UnitTest, ConsensusTest) in {
    // only the sender's proof: the sponsor's default code finds no claim of its own, and the pay frame fails
    sponsored("00", payer = Sponsor) shouldBe Left(Failure.Invalid("VERIFY frame 2 failed"))
    // the sponsor's proof as well: the default code approves payment, and the sponsor's balance and code are tracked
    sponsored("00", payer = Sponsor, keys = Seq(0, 1)).map(_.accounts(Sponsor)._1) shouldBe
      Right(FramePrefixSimulator.Fields(nonce = false, balance = true, code = true))
  }

  // --- keyed accounts (tests-hegota-devnet@v1.0.0, B-1012) ---------------------------------------------------------

  /** `world` with `a` keyed to `owner`'s secp256k1 key. */
  private def keyed(w: InMemoryWorldStateProxy, a: Address, owner: Address): InMemoryWorldStateProxy =
    val stored = FrameTransaction.Secp256k1Verifier.bytes ++ ByteString(32) ++ FrameTransaction.addressKey(owner) ++
      ByteString(new Array[Byte](11))
    val slot = FrameDefaultCode.KeySlot.toBigInt
    val coded = withCode(w, a, FrameDefaultCode.KeyedIndicator, Initial)
    coded.saveStorage(
      a,
      coded
        .getStorage(a)
        .store(slot, UInt256(stored.take(32)).toBigInt)
        .store(slot + 1, UInt256(stored.drop(32)).toBigInt)
    )

  "a keyed sender" should "be admitted on a proof of its stored key, the key's slots tracked" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val slot = FrameDefaultCode.KeySlot.toBigInt
    val at = keyed(world("00"), Wallet, senderAddress)
    val deps =
      FramePrefixSimulator
        .simulate(fromWallet(), PrefixBounds(1, None, Wallet), head, at)
        .fold(f => fail(s"$f"), identity)
    deps.senderSlots.keySet shouldBe Set(slot, slot + 1)
    deps.unchangedIn(at) shouldBe true
    // the key replaced at a later head: the prefix is simulated again, and refused
    val moved = keyed(world("00"), Wallet, Nobody)
    deps.unchangedIn(moved) shouldBe false
    FramePrefixSimulator.simulate(fromWallet(), PrefixBounds(1, None, Wallet), head, moved) shouldBe
      Left(Failure.Invalid("VERIFY frame 1 failed"))
  }

  "a keyed paymaster" should "be refused: its key is storage of an account other than the sender" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // both proofs hold, and the sponsor is keyed to the key that signed: a block would take it
    val signers = Seq(senderKeyPair, sponsorKey)
    val tx = FrameTestTxs.signedBy(signers, chainId, FrameTestTxs.onlyVerifyThenPay(Sponsor) :+ FrameTestTxs.call())
    val at = keyed(world(Approve), Sponsor, Sponsor)
    FramePrefixSimulator.simulate(tx, PrefixBounds(3, None, Sponsor), head, at) shouldBe
      Left(Failure.Trace("keyed paymaster"))
    // what a relayer at an earlier head could not have seen is not charged as a rule broken in any state
    FrameEvaluationConfig.staticTraceRule("keyed paymaster") shouldBe false
  }

  "a pay frame that calls ECRECOVER" should "record the paymaster's signer, and never tx.sender" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val tx = FrameTestTxs.signedBy(
      Seq(senderKeyPair),
      chainId,
      FrameTestTxs.onlyVerifyThenPay(Paymaster) :+ FrameTestTxs.call()
    )
    val sigHash = FrameTransaction.signatureHash(tx)
    def run(paymasterCode: String) =
      val w = withCode(world(Approve), Paymaster, code(paymasterCode), balance = Initial)
      FramePrefixSimulator.simulate(tx, PrefixBounds(2, None, Paymaster), head, w)
    // the paymaster's code recovers a third party, in frame 2 (the pay frame): a signer like any other (EIPs#12967)
    run(recovers(sigHash) + ApprovePayment).map(_.signers.keySet) shouldBe Right(Set(Signer))
    // recovering tx.sender adds no signer dependency ("its code is already a dependency of the transaction")
    run(FrameTestTxs.ecRecoverCode(sigHash, senderKeyPair) + ApprovePayment).map(_.signers) shouldBe Right(Map.empty)
  }

  // --- ECRECOVER reached from a deploy frame, a vouch, a prefix frame aimed at 0x01 (slice P7) ----------------------

  /** Factory code that runs `pre`, then copies `init` (appended to the code) to memory and CREATE2s it with value 0 and
    * salt 0, so that init code of any length can be deployed ([[factoryCode]] pushes it, 32 bytes at most).
    */
  private def factoryRunning(pre: String, init: ByteString): ByteString =
    val n = init.length
    // the 17 bytes after `pre`: CODECOPY(0, off, n), then CREATE2(0, 0, n, 0), its result popped, STOP
    val off = pre.length / 2 + 17
    code(pre + f"61$n%04x" + f"61$off%04x" + "5f39" + "5f" + f"61$n%04x" + "5f5f" + "f550" + "00") ++ init

  "a deploy frame that calls ECRECOVER" should "record each signer of the deploy frame, from the factory and the init code" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import FramePrefixSimulator.CodeClass.Permitted
    val second = keyOf("fukuii P7 simulator second signer")
    // the init code, run at the account being created (the sender), recovers the signer; the factory a second key
    val init = initCode(prelude = recovers(OtherDigest))
    val sender = create2Target(init)
    val deps = deploying(sender, factoryRunning(FrameTestTxs.ecRecoverCode(OtherDigest, second), init))
    deps.map(_.signers) shouldBe Right(Map(Signer -> Permitted, Address(second) -> Permitted))
    // the sender, whose code the deploy installs, is tracked as the sender (all fields), never as a signer
    deps.map(_.signers.contains(sender)) shouldBe Right(false)
    deps.map(_.accounts(sender)._1) shouldBe Right(FramePrefixSimulator.Fields.All)
  }

  "a vouch" should "let ECRECOVER return a signer whose code the check rejects, recorded with the rejected class" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import FramePrefixSimulator.CodeClass.Rejected
    // EIP-8565: the signer's own code writes a non-zero value at its vouch key for this input with VOUCH, in the same
    // frame as the recovery (the vouch storage lasts to the end of the
    // transaction). Only the deploy frame of a prefix is not static, so that is where it can run.
    val sig = ECDSASignature.sign(OtherDigest.toArray, signerKey)
    val input = OtherDigest ++ UInt256(BigInt(sig.v.toInt)).bytes ++ UInt256(sig.r).bytes ++ UInt256(sig.s).bytes
    val slot = kec256(input)
    // VOUCH(slot, 1), STOP
    val vouching = "6001" + "7f" + Hex.toHexString(slot.toArray) + "a5" + "00"
    // the factory CALLs the signer (which vouches), recovers it, and reverts unless ECRECOVER returned a word:
    // RETURNDATASIZE PUSH1 32 EQ PUSH2 <dest> JUMPI PUSH0 PUSH0 REVERT JUMPDEST
    val recovering = s"5f5f5f5f5f73${hex(Signer)}5af150" + recovers(OtherDigest)
    val dest = recovering.length / 2 + 11
    val pre = recovering + f"3d60201461$dest%04x575f5ffd5b"
    val init = initCode()
    def run(signerCode: String) =
      deploying(create2Target(init), factoryRunning(pre, init), extra = w => withCode(w, Signer, code(signerCode)))
    val deps = run(vouching)
    // the prefix passed, so the call returned the signer's address: the output was not empty
    deps.map(_.signers) shouldBe Right(Map(Signer -> Rejected))
    // the same signer without the vouch: the code check rejects, ECRECOVER returns nothing, and the factory reverts;
    // no code is installed at the sender, whose `self_verify` (frame 2) then has no code to approve with and no claim
    run("00") shouldBe Left(Failure.Invalid("VERIFY frame 2 failed"))
  }

  "a prefix frame whose own target is ECRECOVER" should "fail the prefix: it cannot approve or install code" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // EIP-8151 is active here: such a frame runs the precompile at depth 0 with no sub-call for the tracer to see, so
    // `always` would keep it re-simulated at every head; the prefix never passes, so it is never pooled
    // a pay frame aimed at 0x01: the precompile runs no APPROVE
    sponsored("00", payer = Address(1)) match
      case Left(_: Failure.Invalid) => succeed
      case other                    => fail(s"a pay frame at 0x01 should make the prefix invalid, got $other")
    // a deploy frame aimed at 0x01: the precompile installs no code at the sender
    deploying(senderAddress, code("00"), factoryAt = Address(1)) shouldBe
      Left(Failure.Trace("deploy installed no sender code"))
  }

  "the simulation" should "change nothing in the world it ran on" taggedAs (UnitTest, ConsensusTest) in {
    val w = world(Approve)
    val before = w.getAccount(Wallet)
    simulate(Approve).isRight shouldBe true
    FramePrefixSimulator.simulate(fromWallet(), PrefixBounds(1, None, Wallet), head, w).isRight shouldBe true
    w.getAccount(Wallet) shouldBe before
  }
