package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.io.Source
import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FramePoolAdmission.Prefix
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ProtocolVerifiers

/** Spec 033 T007, slice P2: the public-mempool rules for a frame transaction that read no state (EIP-8141 @ 2a8d5a46,
  * "Mempool"): static constraints on the peer path, the validation-prefix shapes and caps, protocol-verifier claims
  * before state, and `max_fee` as the cost. Claim and static vectors are whole transactions from the
  * tests-hegota-devnet@v1.0.0 fixtures (`eip8141/fixtures-hegota-devnet-v1.0.0/SOURCE.md`).
  */
class FramePoolAdmissionSpec extends AnyFlatSpec with Matchers:

  private val BogotaTs = 6_000L
  given ethBogota: BlockchainConfig = Config.blockchains.blockchainConfig.copy(
    networkType = NetworkType.ETH,
    chainId = ChainId(1),
    forkTimestamps = ForkTimestamps(
      shanghaiTimestamp = Some(1_000L),
      cancunTimestamp = Some(2_000L),
      pragueTimestamp = Some(3_000L),
      osakaTimestamp = Some(4_000L),
      amsterdamTimestamp = Some(5_000L),
      bogotaTimestamp = Some(BogotaTs)
    )
  )
  private val head: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(BogotaTs + 12),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(BigInt(7))
  )
  private val at: ForkPoint = ForkPoint.of(head)
  private val warmAccess: BigInt =
    EvmConfig.forBlock(at.number, at.timestamp, ethBogota).feeSchedule.G_warm_storage_read

  // --- fixture vectors --------------------------------------------------------------------------------------------

  final private case class FixtureVector(label: String, source: String, raw: Array[Byte]):
    def tx: Try[FrameTransaction] = Try(FrameTransaction.decode(rlp.rawDecodeExact(raw.tail)))

  private val vectors: Seq[FixtureVector] =
    val src = Source.fromResource("eip8141/fixtures-hegota-devnet-v1.0.0/frame-pool-vectors.txt")
    try
      src
        .getLines()
        .filter(_.nonEmpty)
        .map { line =>
          line.split(' ') match
            case Array(label, source, hex) => FixtureVector(label, source, Hex.decode(hex))
            case _                         => fail(s"bad vector line: ${line.take(80)}")
        }
        .toVector
    finally src.close()
  private def labelled(label: String): Seq[FixtureVector] = vectors.filter(_.label == label)

  private def isLeanSphincs(tx: FrameTransaction): Boolean =
    tx.frames.exists(f => f.isProof && f.resolvedTarget(tx.sender) == FrameTransaction.LeanSphincsVerifier)

  "the fixture vectors" should "be the counts SOURCE.md states, both verifiers present" taggedAs UnitTest in {
    (labelled("claims-hold").size, labelled("claim-fails").size, labelled("static-violation").size) shouldBe
      (198, 34, 59)
    labelled("claims-hold").count(v => isLeanSphincs(v.tx.get)) shouldBe 8
    labelled("claim-fails").count(v => isLeanSphincs(v.tx.get)) shouldBe 12
  }

  "a frame tx from a block the fixture accepts" should "break no static constraint, and every protocol-verifier claim holds" taggedAs UnitTest in {
    val misjudged = labelled("claims-hold").flatMap { v =>
      val tx = v.tx.get
      FrameTransaction
        .staticViolation(tx, eip7906 = false)
        .map(why => s"${v.source}: static $why")
        .orElse(FramePoolAdmission.claimRejection(tx, warmAccess).map(r => s"${v.source}: ${r.message}"))
    }
    misjudged shouldBe empty
  }

  "a frame tx protocol_verifier_claims or protocol_verifier_gas rejects" should "fail a protocol-verifier claim, before any state is read" taggedAs UnitTest in {
    val misjudged = labelled("claim-fails").flatMap { v =>
      val tx = v.tx.get
      val static = FrameTransaction.staticViolation(tx, eip7906 = false)
      val claim = FramePoolAdmission.claimRejection(tx, warmAccess)
      Option.when(static.isDefined || !claim.exists(_.isInstanceOf[Rejection.FrameClaim]))(
        s"${v.source}: static $static, claim $claim"
      )
    }
    misjudged shouldBe empty
  }

  "a frame tx the fixture rejects as TYPE_6_INVALID_FRAME_FORMAT" should "break a static constraint, and the pool's stateless filter refuse it" taggedAs UnitTest in {
    val rules = SignedTransactionWithSender.admissionRules(head.unixTimestamp)
    val results = labelled("static-violation").map { v =>
      v.tx.toOption match
        // a payload fukuii cannot decode never reaches the pool: the wire refuses it first
        case None => (v.source, true)
        case Some(tx) =>
          val static = FrameTransaction.staticViolation(tx, eip7906 = false)
          val filtered = SignedTransactionWithSender.statelessRejection(SignedTransaction(tx), rules)
          val admission = FramePoolAdmission.admission(tx, at)
          (
            v.source,
            static.isDefined &&
              filtered.exists(_.isInstanceOf[SignedTransactionWithSender.StatelessRejection.FrameStatic]) &&
              admission.left.exists(_.isInstanceOf[Rejection.FrameStatic])
          )
    }
    results.filterNot(_._2).map(_._1) shouldBe empty
    // most decode: the constraints, not the decoder, are what these vectors test
    labelled("static-violation").count(_.tx.isSuccess) should be > 40
  }

  it should "leave a valid frame tx to the rules after it: the filter passes it" taggedAs UnitTest in {
    val rules = SignedTransactionWithSender.admissionRules(head.unixTimestamp)
    SignedTransactionWithSender.statelessRejection(SignedTransaction(signedSelfRelay), rules) shouldBe None
  }

  /** The leanSPHINCS frame of EIP-8141's mixed signature vector (lean-sphincs 27c690a4, EIPs#12932): the claim `40 ||
    * 40 || pk || msg` with the signature as its proof. Its msg is carried literally (the vector's wideSigHash, not
    * zero), so the claim does not depend on the transaction's signature hash.
    */
  private lazy val leanSphincsProof: Frame =
    val src = Source.fromResource("eip8141/lean-sphincs-27c690a4/eip-mixed-signatures.txt")
    val input =
      try
        src
          .getLines()
          .map(_.split(' '))
          .collectFirst { case Array("mixed-signatures", "1", h) => ByteString(Hex.decode(h)) }
          .getOrElse(fail("vector not found"))
      finally src.close()
    Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.LeanSphincsVerifier),
      warmAccess + 23_500 + 1_000,
      0,
      0,
      input
    )

  /** A self-relay frame transaction from a fixed key, signed here with one secp256k1 proof frame (FrameTestTxs). */
  private lazy val signedSelfRelay: FrameTransaction =
    val key = crypto.keyPairFromPrvKey(Hex.decode("4646464646464646464646464646464646464646464646464646464646464646"))
    FrameTestTxs.signed(key, 1, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()))

  "a leanSPHINCS claim" should "fail when one proof byte changes, and when the frame's gas cannot pay the verifier" taggedAs UnitTest in {
    val tx = txOf(leanSphincsProof, selfVerify, userOp)
    FrameTransaction.staticViolation(tx, eip7906 = false) shouldBe None
    FramePoolAdmission.claimRejection(tx, warmAccess) shouldBe None
    val i = tx.frames.indexWhere(f => f.isProof && f.resolvedTarget(tx.sender) == FrameTransaction.LeanSphincsVerifier)
    val f = tx.frames(i)
    val flipped = f.copy(data = f.data.dropRight(1) ++ ByteString((f.data.last ^ 1).toByte))
    FramePoolAdmission.claimRejection(tx.copy(frames = tx.frames.updated(i, flipped)), warmAccess) shouldBe
      Some(Rejection.FrameClaim(i))
    // 23,500 for the verifier plus the warm access: one gas short fails (the frame alone, at the signed hash)
    val sigHash40 = FrameTransaction.signatureHash40(tx)
    ProtocolVerifiers.proofFrameClaim(f, tx.sender, sigHash40, warmAccess) shouldBe Some(true)
    val short = f.copy(executionLimit = warmAccess + 23_500 - 1)
    ProtocolVerifiers.proofFrameClaim(short, tx.sender, sigHash40, warmAccess) shouldBe Some(false)
    val exact = f.copy(executionLimit = warmAccess + 23_500)
    ProtocolVerifiers.proofFrameClaim(exact, tx.sender, sigHash40, warmAccess) shouldBe Some(true)
    // a frame's limits are signed (only the proof bytes are elided, their length is not): raising one breaks a claim
    // made over the signature hash, but not this one, whose message is explicit
    val raised = f.copy(executionLimit = f.executionLimit + 1)
    ProtocolVerifiers.proofFrameClaim(raised, tx.sender, sigHash40, warmAccess) shouldBe Some(true)
    FramePoolAdmission.claimRejection(tx.copy(frames = tx.frames.updated(i, raised)), warmAccess) shouldBe None
    val signed = signedSelfRelay
    val raisedSecp = signed.frames(0).copy(executionLimit = signed.frames(0).executionLimit + 1)
    FramePoolAdmission.claimRejection(signed, warmAccess) shouldBe None
    FramePoolAdmission.claimRejection(signed.copy(frames = signed.frames.updated(0, raisedSecp)), warmAccess) shouldBe
      Some(Rejection.FrameClaim(0))
  }

  "the claims" should "be checked in frame order, the first that fails reported" taggedAs UnitTest in {
    def protocolProofs(t: FrameTransaction) =
      t.frames.indices.filter(i =>
        t.frames(i).isProof && FrameTransaction.ProtocolVerifiers(t.frames(i).resolvedTarget(t.sender))
      )
    val tx = txOf(leanSphincsProof, leanSphincsProof, selfVerify, userOp)
    val proofs = protocolProofs(tx)
    proofs shouldBe Seq(0, 1)
    FramePoolAdmission.claimRejection(tx, warmAccess) shouldBe None
    def broken(i: Int) = tx.frames(i).copy(executionLimit = 0)
    val both = tx.copy(frames = tx.frames.updated(proofs(0), broken(proofs(0))).updated(proofs(1), broken(proofs(1))))
    FramePoolAdmission.claimRejection(both, warmAccess) shouldBe Some(Rejection.FrameClaim(proofs(0)))
  }

  "the public mempool's shape" should "be proofs to protocol verifiers, an expiry frame, then one self-paying VERIFY (B-1108)" taggedAs UnitTest in {
    import FrameTestTxs.call
    import FrameTestTxs.onlyVerifyThenPay
    import FrameTestTxs.selfVerify as selfPaying
    val base = signedSelfRelay
    def shape(frames: Frame*) = base.copy(frames = frames.toVector)
    val toVerifier = base.frames(0)
    val toContract = toVerifier.copy(target = Some(Address(0xc0de)))
    val propagated = Seq(
      shape(selfPaying()),
      shape(toVerifier, selfPaying(), call()),
      shape(toVerifier, toVerifier, FrameTestTxs.expiry(1), selfPaying(), call())
    )
    val local = Seq(
      shape(toContract, selfPaying(), call()),
      shape(toVerifier, toContract, selfPaying(), call()),
      shape(toVerifier, FrameTestTxs.deploy(), selfPaying(), call()),
      shape((toVerifier +: onlyVerifyThenPay(Address(0x9a7)) :+ call())*)
    )
    propagated.map(FramePoolAdmission.propagates) shouldBe propagated.map(_ => true)
    // this pool takes each of them, and propagates none
    local.map(FramePoolAdmission.classify(_).isRight) shouldBe local.map(_ => true)
    local.map(FramePoolAdmission.propagates) shouldBe local.map(_ => false)
    // over a gas cap
    FramePoolAdmission.propagates(shape(selfPaying(exec = 100_001))) shouldBe false
  }

  "the claims" should "not judge a proof frame to a contract verifier: its claim needs EVM execution (slice P5)" taggedAs UnitTest in {
    // a garbage proof to a contract verifier, then one to the secp256k1 verifier that cannot hold: only the second is
    // judged
    val toContract = proof.copy(target = Some(Address(0xc0de)))
    FramePoolAdmission.claimRejection(txOf(toContract, selfVerify), warmAccess) shouldBe None
    FramePoolAdmission.claimRejection(txOf(toContract, proof, selfVerify), warmAccess) shouldBe
      Some(Rejection.FrameClaim(1))
  }

  // --- the validation prefix (synthetic transactions) -------------------------------------------------------------

  private val sender = Address(0x5e9d)
  private val paymaster = Address(0x9a7)
  private val factory = Address(0xfac)
  private def frame(mode: Long, flags: Long, target: Option[Address] = None, exec: BigInt = 10_000) =
    Frame(mode, flags, target, exec, 0, 0, ByteString.empty)
  private def proof = Frame(
    Frame.ModeProof,
    0,
    Some(FrameTransaction.Secp256k1Verifier),
    5_000,
    0,
    0,
    FrameTransaction.encodeClaim(ByteString(Array.fill[Byte](32)(1)), ByteString(new Array[Byte](32))) ++
      ByteString(new Array[Byte](65))
  )
  private def expiry =
    Frame(Frame.ModeVerify, 0, Some(FrameTransaction.ExpiryVerifier), 2_000, 0, 0, ByteString(new Array[Byte](8)))
  private val selfVerify = frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment)
  private val onlyVerify = frame(Frame.ModeVerify, Frame.ApproveExecution, Some(sender))
  private val pay = frame(Frame.ModeVerify, Frame.ApprovePayment, Some(paymaster))
  private val deploy = frame(Frame.ModeDefault, 0, Some(factory))
  private val userOp = frame(Frame.ModeSender, 0, Some(Address(0x42)), exec = 1_000_000)
  private val postOp = frame(Frame.ModeDefault, 0, Some(paymaster))

  private def txOf(frames: Frame*): FrameTransaction =
    FrameTransaction(1, Vector.empty, 0, sender, frames.toVector, BigInt(10).pow(18), 1, Nil)

  private def prefixMessage(frames: Frame*): Either[String, Prefix] =
    FramePoolAdmission.classify(txOf(frames*)).left.map(_.message)

  "the validation prefix" should "be recognised in each of the four public-mempool shapes" taggedAs UnitTest in {
    FramePoolAdmission.classify(txOf(selfVerify, userOp)) shouldBe
      Right(Prefix(0, None, None, 0, None, 0, sender, 10_000, 0))
    FramePoolAdmission.classify(txOf(deploy, selfVerify, userOp)) shouldBe
      Right(Prefix(0, None, Some(0), 1, None, 1, sender, 20_000, 0))
    FramePoolAdmission.classify(txOf(onlyVerify, pay, userOp, postOp)) shouldBe
      Right(Prefix(0, None, None, 0, Some(1), 1, paymaster, 20_000, 0))
    FramePoolAdmission.classify(txOf(deploy, onlyVerify, pay, userOp)) shouldBe
      Right(Prefix(0, None, Some(0), 1, Some(2), 2, paymaster, 30_000, 0))
  }

  it should "skip leading proof frames and one expiry verifier frame right after them" taggedAs UnitTest in {
    val p = FramePoolAdmission.classify(txOf(proof, proof, expiry, deploy, selfVerify, userOp))
    p shouldBe Right(Prefix(2, Some(2), Some(3), 4, None, 4, sender, 5_000 * 2 + 2_000 + 10_000 * 2, 0))
    p.map(_.selfRelay) shouldBe Right(true)
  }

  it should "refuse every other shape" taggedAs UnitTest in {
    prefixMessage(userOp) shouldBe Left(
      "unrecognized frame validation prefix: the sender verification frame must be VERIFY and target the sender"
    )
    prefixMessage(proof) shouldBe Left("unrecognized frame validation prefix: no sender verification frame")
    prefixMessage(frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, Some(paymaster))) shouldBe Left(
      "unrecognized frame validation prefix: the sender verification frame must be VERIFY and target the sender"
    )
    prefixMessage(onlyVerify, userOp) shouldBe Left(
      "unrecognized frame validation prefix: only_verify must be followed by a pay frame (VERIFY, APPROVE_PAYMENT)"
    )
    prefixMessage(frame(Frame.ModeVerify, Frame.ApprovePayment), userOp) shouldBe Left(
      "unrecognized frame validation prefix: sender verification flags 1"
    )
    prefixMessage(pay, userOp) shouldBe Left(
      "unrecognized frame validation prefix: the sender verification frame must be VERIFY and target the sender"
    )
    // a DEFAULT frame that is not first after the proof and expiry frames is not a deploy
    prefixMessage(deploy, deploy, selfVerify) shouldBe Left(
      "unrecognized frame validation prefix: the sender verification frame must be VERIFY and target the sender"
    )
    prefixMessage(selfVerify, expiry) shouldBe Left(
      "unrecognized frame validation prefix: an expiry verifier frame must directly follow the proof frames"
    )
    prefixMessage(deploy, expiry, selfVerify) shouldBe Left(
      "unrecognized frame validation prefix: an expiry verifier frame must directly follow the proof frames"
    )
    prefixMessage(selfVerify, userOp, frame(Frame.ModeVerify, Frame.ApprovePayment, Some(paymaster))) shouldBe Left(
      "unrecognized frame validation prefix: a VERIFY frame after the validation prefix"
    )
  }

  it should "cap the prefix's declared execution gas at MAX_VERIFY_GAS, proof frames included, and nothing after it" taggedAs UnitTest in {
    FramePoolAdmission.MaxVerifyGas shouldBe 100_000
    def withVerifyGas(g: BigInt) = txOf(proof, selfVerify.copy(executionLimit = g), userOp)
    FramePoolAdmission.classify(withVerifyGas(95_000)).map(_.executionGas) shouldBe Right(BigInt(100_000))
    FramePoolAdmission.classify(withVerifyGas(95_001)) shouldBe Left(Rejection.FramePrefixGasLimit(100_001, 0))
    // the 1,000,000 of the SENDER frame after the prefix is not the node's validation work
    FramePoolAdmission.classify(txOf(selfVerify, userOp)).isRight shouldBe true
  }

  it should "not count frame data, a proof's included, against MAX_VERIFY_GAS" taggedAs UnitTest in {
    // EIP-8141 structural rule 6 (EIPs PR-12617): intrinsic gas is no frame's `limits.execution`, so the cost of frame
    // data, a proof included, does not count. The data of a leanSPHINCS-sized proof (claim 2 + 40 + 40 bytes, signature
    // 6,772) costs more than the whole budget; a prefix that declares exactly MAX_VERIFY_GAS passes, one more does not.
    val leanProof = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.LeanSphincsVerifier),
      23_600,
      0,
      0,
      FrameTransaction.encodeClaim(ByteString(Array.fill[Byte](40)(1)), ByteString(new Array[Byte](40))) ++
        ByteString(new Array[Byte](6_772))
    )
    def withVerifyGas(g: BigInt) = txOf(leanProof, selfVerify.copy(executionLimit = g), userOp)
    val atCap = withVerifyGas(76_400)
    FrameTransaction.intrinsicGas(atCap) should be > FramePoolAdmission.MaxVerifyGas
    FrameTransaction.calldataFloorGas(atCap) should be > FramePoolAdmission.MaxVerifyGas
    FramePoolAdmission.classify(atCap).map(_.executionGas) shouldBe Right(BigInt(100_000))
    FramePoolAdmission.classify(withVerifyGas(76_401)) shouldBe Left(Rejection.FramePrefixGasLimit(100_001, 0))
  }

  it should "cap its declared state gas at MAX_VERIFY_STATE_GAS" taggedAs UnitTest in {
    FramePoolAdmission.MaxVerifyStateGas shouldBe 500_000
    def withState(deployState: BigInt) =
      txOf(deploy.copy(stateLimit = deployState), selfVerify.copy(stateLimit = 1_000))
    FramePoolAdmission.classify(withState(499_000)).map(_.stateGas) shouldBe Right(BigInt(500_000))
    FramePoolAdmission.classify(withState(499_001)) shouldBe Left(Rejection.FramePrefixGasLimit(20_000, 500_001))
  }

  "the pure admission" should "apply the static constraints before the prefix" taggedAs UnitTest in {
    // no sender verification frame AND a value outside a SENDER frame: the static constraint is reported
    val bad = txOf(frame(Frame.ModeDefault, 0, Some(Address(0x42))).copy(value = 1))
    FramePoolAdmission.admission(bad, at).left.map(_.message) shouldBe
      Left("invalid frame transaction: frame 0: value outside a SENDER frame")
  }

  it should "admit a signed self-relay transaction, its claims holding" taggedAs UnitTest in {
    // its one proof frame goes to a protocol verifier: slice P3 refuses a contract verifier (P5)
    val selfRelay = signedSelfRelay
    FramePoolAdmission.classify(selfRelay).exists(p => p.selfRelay && p.deployFrame.isEmpty) shouldBe true
    FramePoolAdmission.admission(selfRelay, at).map(_.payer) shouldBe Right(selfRelay.sender)
  }

  "a frame transaction's cost" should "be its max_fee, and its tip cap its max_priority_fee_per_gas" taggedAs UnitTest in {
    val tx = txOf(selfVerify, userOp).copy(maxFee = BigInt("123456789012345678"), maxPriorityFeePerGas = 3)
    TxAdmission.upfrontCost(tx) shouldBe BigInt("123456789012345678")
    TxAdmission.tipCap(tx) shouldBe 3
  }

  // --- the type gate (slice P3 opened it; FramePoolDirectEvaluationSpec covers the pool) -------------------------

  "the pool" should "take type 0x06 at a Bogotá head: no type refusal for a frame tx P2's rules admit" taggedAs UnitTest in {
    val tx = signedSelfRelay
    FramePoolAdmission.admission(tx, at).isRight shouldBe true
    TxAdmission.typeRejection(tx, head) shouldBe None
    TxTypeGate.activeTypes(ForkPoint.admission(head)) should contain(FrameTransaction.Type)
  }

  "a frame transaction's replacement price bump" should "take exactly 110% of both fees, and any raise from 0 (B-889 review)" taggedAs UnitTest in {
    def frameTx(maxFee: BigInt, tip: BigInt, nonce: BigInt = 0) =
      FrameTransaction(BigInt(1), Vector.empty, nonce, Address(0x5e), Vector.empty, maxFee, tip, Nil)
    def rejection(next: FrameTransaction, old: FrameTransaction) =
      TxAdmission.replacementRejection(next, Seq(old), legacyPriceBump = 10, blobPriceBump = 100)
    // EIP-8141 @ 2a8d5a46 "Replacement and Eviction"; go-ethereum framepool `bumped`, cross-multiplied
    rejection(frameTx(110, 1_100), frameTx(100, 1_000)) shouldBe None
    rejection(frameTx(109, 1_100), frameTx(100, 1_000)) shouldBe Some(Rejection.ReplaceUnderpriced)
    rejection(frameTx(110, 1_099), frameTx(100, 1_000)) shouldBe Some(Rejection.ReplaceUnderpriced)
    rejection(frameTx(100, 1_000), frameTx(100, 1_000)) shouldBe Some(Rejection.ReplaceUnderpriced)
    // a fraction of a unit is not rounded down: 11 * 110% = 12.1, so 12 is short
    rejection(frameTx(12, 1_100), frameTx(11, 1_000)) shouldBe Some(Rejection.ReplaceUnderpriced)
    rejection(frameTx(13, 1_100), frameTx(11, 1_000)) shouldBe None
    // old 0, next 1: raised, and 1 * 100 >= 0 * 110
    rejection(frameTx(1, 1), frameTx(0, 0)) shouldBe None
    rejection(frameTx(0, 1), frameTx(0, 0)) shouldBe Some(Rejection.ReplaceUnderpriced)
    // another nonce is not a replacement
    rejection(frameTx(1, 1), frameTx(100, 1_000, nonce = 1)) shouldBe None
  }
