package com.chipprbots.ethereum.transactions

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer
import scala.io.Source
import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.generators.ECKeyPairGenerator
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECKeyGenerationParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.PrecompiledContracts
import com.chipprbots.ethereum.vm.ProtocolVerifiers

/** What the public pool can be made to spend validating ONE EIP-8141 frame transaction a peer delivers and the pool
  * refuses, so nothing pays for it (spec 033, B-865; EIP-8141 @ 2a8d5a46 "Mempool": `MAX_VERIFY_GAS` 100,000, the
  * acceptance order, direct evaluation, the trace rules). Measures, on this JVM, with nothing asserted about time:
  *
  *   1. each protocol verifier per verify call, valid and invalid, against the gas the protocol charges;
  *   1. each precompile a traced prefix may call, per call, against its Bogotá price (the cheapest wall time per gas an
  *      adversary can buy inside `MAX_VERIFY_GAS`);
  *   1. pool admission by stage: decode and hash, the stateless rules with the claims
  *      ([[FramePoolAdmission.admission]]), direct evaluation ([[FramePoolAdmission.stateRejection]]), and a traced
  *      prefix simulation ([[FramePoolAdmission.simulationRejection]]) for wallets whose `self_verify` only approves,
  *      or burns its 100,000 gas on the most expensive operation per gas found;
  *   1. the scratch world a simulation builds (`scratchStateAt`, `worldAt`) apart from the EVM.
  *
  * `sbt "Benchmark / testOnly *FramePoolValidationCostBenchmark"`; read the `[FRAME-POOL-COST]` lines. The assertions
  * are about outcomes only (a valid signature verifies, a refused prefix is refused), never about time. The state is
  * the Hash-keyed MPT over an in-memory store: a RocksDB datadir adds disk reads this cannot show.
  */
// scalastyle:off magic.number
class FramePoolValidationCostBenchmark extends AnyFlatSpec with Matchers:

  // ── Chain: Sepolia with Bogotá active (as FramePoolSimulationSpec) ──────────────────────────────────────────────────

  private val sepolia: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.sepolia"))
  private val amsterdamTs: Long = sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("no amsterdam-timestamp"))
  private given bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(amsterdamTs + 1_000)))
  private val chainId: BigInt = bogota.chainId.value
  private val headTs: Long = amsterdamTs + 1_012

  private val random = new SecureRandom()

  // ── Measurement ─────────────────────────────────────────────────────────────────────────────────────────────────────

  final private case class Stats(runs: Int, median: Long, p99: Long, min: Long, max: Long):
    def line: String = f"median ${median / 1e3}%,.1f us, p99 ${p99 / 1e3}%,.1f us, min ${min / 1e3}%,.1f us, " +
      f"max ${max / 1e3}%,.1f us ($runs runs)"
    def perGas(gas: BigInt): String = f"${median.toDouble / gas.toDouble}%,.2f ns/gas"

  @volatile private var sink: Int = 0

  /** Warm up for `warmupMs` (at least 10 runs), then time runs for `measureMs` (at least `minRuns`, at most 20,000). */
  private def measure(warmupMs: Long = 1_000, measureMs: Long = 2_000, minRuns: Int = 30)(f: => Any): Stats =
    val maxRuns = 20_000
    var start = System.nanoTime()
    var warm = 0
    while warm < 10 || (System.nanoTime() - start < warmupMs * 1_000_000L && warm < maxRuns) do
      sink ^= f.hashCode
      warm += 1
    val times = ArrayBuffer.empty[Long]
    start = System.nanoTime()
    while times.size < minRuns || (System.nanoTime() - start < measureMs * 1_000_000L && times.size < maxRuns) do
      val t0 = System.nanoTime()
      sink ^= f.hashCode
      times += System.nanoTime() - t0
    val sorted = times.sorted
    // read the sink, so that no run is dead code
    if sink == Int.MinValue then info("[FRAME-POOL-COST] sink")
    Stats(sorted.size, sorted(sorted.size / 2), sorted(sorted.size * 99 / 100), sorted.head, sorted.last)

  private def report(tag: String, what: String, s: Stats, gas: Option[BigInt] = None): Unit =
    info(s"[FRAME-POOL-COST] $tag | $what | ${s.line}${gas.fold("")(g => s" | gas $g | ${s.perGas(g)}")}")

  // ── Inputs ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  private def word(v: BigInt): Array[Byte] = UInt256(v).bytes.toArray
  private def bytes(hex: String): Array[Byte] = Hex.decode(hex)
  private def randomBytes(n: Int): Array[Byte] =
    val b = new Array[Byte](n)
    random.nextBytes(b)
    b

  /** A file of the crypto module's test resources (not on the root's classpath), found from the working directory. */
  private def cryptoResource(name: String): Path =
    val rel = Paths.get("modules/crypto/src/test/resources/leansphincs/lean-sphincs-27c690a4", name)
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(rel))
      .find(Files.exists(_))
      .getOrElse(fail(s"$rel not found above ${Paths.get("").toAbsolutePath}"))

  /** Spec.lean's standard leanSPHINCS vector (lean-sphincs 27c690a4), a valid signature of a non-zero 40-byte message:
    * what any peer can replay in a proof frame of its own transaction, with no signing at all.
    */
  private val (leanPk, leanMsg, leanSig) =
    val rows = Files.readAllLines(cryptoResource("spec-lean.txt")).asScala.map(_.split(' '))
    rows
      .collectFirst {
        case r if r(0) == "standard" && r(1) == "1" => (Hex.decode(r(2)), Hex.decode(r(3)), Hex.decode(r(4)))
      }
      .getOrElse(fail("no replayable leanSPHINCS vector"))

  /** A `LEANSPHINCS_VERIFIER` input (ethereum/EIPs#12932): `40 || 40 || pk || msg || signature`. */
  private def leanInput(sig: Array[Byte]): ByteString =
    ByteString(Array[Byte](40, 40) ++ leanPk ++ leanMsg ++ sig)

  private def flipped(a: Array[Byte], at: Int): Array[Byte] =
    val out = a.clone()
    out(at) = (out(at) ^ 1).toByte
    out

  /** A secp256k1 verifier input `key || msg || v || r || s` by a fresh key over a random message. */
  private def secpInput(): ByteString =
    val key = crypto.generateKeyPair(random)
    val msg = randomBytes(32)
    val sig = ECDSASignature.sign(msg, key)
    ByteString(
      new Array[Byte](12) ++ Address(key).toArray ++ msg ++ Array((sig.v - 27).toByte) ++ word(sig.r) ++
        word(sig.s)
    )

  // ── 1. Protocol verifiers ───────────────────────────────────────────────────────────────────────────────────────────

  "the protocol verifiers" should "be timed per verify call against their gas" taggedAs (BenchmarkTest) in {
    info(
      s"[FRAME-POOL-COST] host | ${Runtime.getRuntime.availableProcessors} cpus | java ${System.getProperty("java.vm.version")} | ${System.getProperty("java.vm.name")}"
    )
    val secp = secpInput()
    ProtocolVerifiers.secp256k1(secp) shouldBe true
    val lean = leanInput(leanSig)
    ProtocolVerifiers.leanSphincs(lean) shouldBe true
    // The top layer's last sibling: every hash of the verification runs, and only the root comparison fails.
    val leanLate = leanInput(flipped(leanSig, leanSig.length - 1))
    ProtocolVerifiers.leanSphincs(leanLate) shouldBe false
    // The randomizer: the message digest changes, so the whole tree walk runs on other indices, then fails.
    val leanEarly = leanInput(flipped(leanSig, 0))
    ProtocolVerifiers.leanSphincs(leanEarly) shouldBe false
    // A key length that is not 40: refused before any signature hash.
    val leanWrongKey = ByteString(flipped(lean.toArray, 0))
    ProtocolVerifiers.leanSphincs(leanWrongKey) shouldBe false

    val secpGas = ProtocolVerifiers.Verifier.Secp256k1.gasCost
    val leanGas = ProtocolVerifiers.Verifier.LeanSphincs.gasCost
    report("verifier", "SECP256K1_VERIFIER valid", measure()(ProtocolVerifiers.secp256k1(secp)), Some(secpGas))
    report("verifier", "LEANSPHINCS_VERIFIER valid", measure()(ProtocolVerifiers.leanSphincs(lean)), Some(leanGas))
    report(
      "verifier",
      "LEANSPHINCS_VERIFIER invalid, last byte (late)",
      measure()(ProtocolVerifiers.leanSphincs(leanLate)),
      Some(leanGas)
    )
    report(
      "verifier",
      "LEANSPHINCS_VERIFIER invalid, randomizer byte",
      measure()(ProtocolVerifiers.leanSphincs(leanEarly)),
      Some(leanGas)
    )
    report(
      "verifier",
      "LEANSPHINCS_VERIFIER key length != 40",
      measure()(ProtocolVerifiers.leanSphincs(leanWrongKey)),
      Some(leanGas)
    )
    report("verifier", "P256VERIFY precompile (P256_VERIFIER removed at 2a8d5a46)", p256Stats, Some(6900))
  }

  // ── 2a. Precompiles a traced prefix may call ────────────────────────────────────────────────────────────────────────

  /** A valid P-256 input `hash || r || s || qx || qy`, signed with BouncyCastle. */
  private lazy val p256Input: ByteString =
    val curve = SECNamedCurves.getByName("secp256r1")
    val domain = new ECDomainParameters(curve.getCurve, curve.getG, curve.getN, curve.getH)
    val gen = new ECKeyPairGenerator()
    gen.init(new ECKeyGenerationParameters(domain, random))
    val kp = gen.generateKeyPair()
    val signer = new ECDSASigner()
    signer.init(true, kp.getPrivate)
    val hash = randomBytes(32)
    val rs = signer.generateSignature(hash)
    val q = kp.getPublic.asInstanceOf[ECPublicKeyParameters].getQ.normalize()
    ByteString(
      hash ++ word(BigInt(rs(0))) ++ word(BigInt(rs(1))) ++ q.getAffineXCoord.getEncoded ++ q.getAffineYCoord.getEncoded
    )

  private lazy val p256Stats: Stats =
    PrecompiledContracts.P256Verify.exec(p256Input).map(_.length) shouldBe Some(32)
    measure()(PrecompiledContracts.P256Verify.exec(p256Input))

  private val Bn254G1: Array[Byte] = word(1) ++ word(2)

  /** The BN254 G2 generator in EIP-197's order: x imaginary, x real, y imaginary, y real. */
  private val Bn254G2: Array[Byte] =
    Seq(
      "11559732032986387107991004021392285783925812861821192530917403151452391805634",
      "10857046999023057135944570762232829481370756359578518086990519993285655852781",
      "4082367875863433681332203403145435568316851327593401208105741076214120093531",
      "8495653923123431417604973247489272438418190587263600148770280649306958101930"
    ).flatMap(s => word(BigInt(s))).toArray

  private def ecrecoverInput: ByteString =
    val key = crypto.generateKeyPair(random)
    val hash = randomBytes(32)
    val sig = ECDSASignature.sign(hash, key)
    ByteString(hash ++ word(sig.v) ++ word(sig.r) ++ word(sig.s))

  private def blake2Input(rounds: Int): ByteString =
    val b = randomBytes(213)
    java.nio.ByteBuffer.wrap(b).putInt(rounds)
    b(212) = 1
    ByteString(b)

  /** `base || exp || mod` with their three length words. */
  private def modexpInput(base: Array[Byte], exp: Array[Byte], mod: Array[Byte]): ByteString =
    ByteString(word(base.length) ++ word(exp.length) ++ word(mod.length) ++ base ++ exp ++ mod)

  private def randomOdd(n: Int): Array[Byte] =
    val b = randomBytes(n)
    b(0) = (b(0) | 0x80).toByte
    b(n - 1) = (b(n - 1) | 1).toByte
    b

  private def randomEven(n: Int): Array[Byte] =
    val b = randomOdd(n)
    b(n - 1) = (b(n - 1) & 0xfe).toByte
    b

  private def modexpGas(input: ByteString): BigInt =
    PrecompiledContracts.ModExp.gasFor(
      input,
      com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Spiral,
      com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.Berlin,
      eip7883 = true
    )

  /** The compressed BLS12-381 G1 generator: a valid commitment and proof that do not open anything. */
  private val BlsG1Compressed: Array[Byte] =
    bytes("97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb")

  private lazy val kzgInput: ByteString =
    val versioned = java.security.MessageDigest.getInstance("SHA-256").digest(BlsG1Compressed)
    versioned(0) = 1
    ByteString(versioned ++ word(7) ++ word(11) ++ BlsG1Compressed ++ BlsG1Compressed)

  /** One candidate precompile call: address, input, the gas it costs at Bogotá, and what `exec` must give. */
  final private case class Call(name: String, address: Int, input: ByteString, gas: BigInt, outLen: Int)

  private def eip2537Vectors(file: String): Seq[(ByteString, BigInt)] =
    val src = Source.fromResource(s"eip2537/eip/$file")
    try
      parse(src.mkString).children.flatMap { v =>
        (v \ "Input", v \ "Gas") match
          case (JString(input), JInt(gas)) => Some((ByteString(Hex.decode(input)), gas))
          case _                           => None
      }
    finally src.close()

  /** The heaviest vector of each EIP-2537 operation that fits in `MAX_VERIFY_GAS`, by its own price. */
  private lazy val blsCalls: Seq[Call] =
    val pairing = eip2537Vectors("pairing_check_bls.json").map(_._1).find(_.length >= 384).get.take(384)
    Seq(
      ("BLS G1ADD", 0x0b, "add_G1_bls.json", 128),
      ("BLS G1MSM", 0x0c, "msm_G1_bls.json", 128),
      ("BLS G2ADD", 0x0d, "add_G2_bls.json", 256),
      ("BLS G2MSM", 0x0e, "msm_G2_bls.json", 256),
      ("BLS MAP_FP_TO_G1", 0x10, "map_fp_to_G1_bls.json", 128),
      ("BLS MAP_FP2_TO_G2", 0x11, "map_fp2_to_G2_bls.json", 256)
    ).map { (name, address, file, outLen) =>
      val (input, gas) = eip2537Vectors(file).filter(_._2 <= 97_000).maxBy(_._2)
      Call(s"$name (${input.length} bytes)", address, input, gas, outLen)
    } :+ Call("BLS PAIRING k=1", 0x0f, pairing, 37_700 + 32_600, 32)

  private lazy val precompileCalls: Seq[Call] =
    Seq(
      Call("ECRECOVER", 0x01, ecrecoverInput, 3_000, 32),
      Call("SHA256 32 bytes", 0x02, ByteString(randomBytes(32)), 72, 32),
      Call("SHA256 8 KiB", 0x02, ByteString(randomBytes(8_192)), 60 + 12 * 256, 32),
      Call("RIPEMD160 32 bytes", 0x03, ByteString(randomBytes(32)), 720, 32),
      Call("RIPEMD160 8 KiB", 0x03, ByteString(randomBytes(8_192)), 600 + 120 * 256, 32),
      Call("BN254 ADD", 0x06, ByteString(Bn254G1 ++ Bn254G1), 150, 64),
      Call("BN254 MUL, scalar 2^256-1", 0x07, ByteString(Bn254G1 ++ Array.fill[Byte](32)(-1)), 6_000, 64),
      Call("BN254 PAIRING k=1", 0x08, ByteString(Bn254G1 ++ Bn254G2), 45_000 + 34_000, 32),
      Call("BLAKE2F 12 rounds", 0x09, blake2Input(12), 12, 64),
      Call("BLAKE2F 90,000 rounds", 0x09, blake2Input(90_000), 90_000, 64),
      Call("KZG POINT EVALUATION (proof refused)", 0x0a, kzgInput, 50_000, 64),
      Call("P256VERIFY", 0x100, p256Input, 6_900, 32)
    ) ++ modexpCalls ++ blsCalls

  private lazy val modexpCalls: Seq[Call] =
    def call(name: String, base: Array[Byte], exp: Array[Byte], mod: Array[Byte]) =
      val input = modexpInput(base, exp, mod)
      Call(s"MODEXP $name", 0x05, input, modexpGas(input), mod.length)
    val ff32 = Array.fill[Byte](32)(-1)
    Seq(
      call("32/32/32, exp 2^256-1, odd mod", randomBytes(32), ff32, randomOdd(32)),
      call("32/32/32, exp 2^256-1, even mod", randomBytes(32), ff32, randomEven(32)),
      call("64/32/64, exp 2^256-1, odd mod", randomBytes(64), ff32, randomOdd(64)),
      call("64/32/64, exp 2^256-1, even mod", randomBytes(64), ff32, randomEven(64)),
      call("1024/1/1024, exp 3, odd mod", randomBytes(1_024), Array[Byte](3), randomOdd(1_024)),
      call("1024/1/1024, exp 3, even mod", randomBytes(1_024), Array[Byte](3), randomEven(1_024)),
      call("1024/1/1024, exp 1, even mod", randomBytes(1_024), Array[Byte](1), randomEven(1_024)),
      call("8/32/8, exp 2^256-1", randomBytes(8), ff32, randomOdd(8)),
      call("33/33/33, exp 2^264-1", randomBytes(33), Array.fill[Byte](33)(-1), randomEven(33)),
      call("200/2/200, exp 0xffff, even mod", randomBytes(200), Array[Byte](-1, -1), randomEven(200))
    ).filter(_.gas <= 97_000)

  private def exec(c: Call): Option[ByteString] =
    val in = c.input
    c.address match
      case 0x01  => PrecompiledContracts.EllipticCurveRecovery.exec(in)
      case 0x02  => PrecompiledContracts.Sha256.exec(in)
      case 0x03  => PrecompiledContracts.Ripemp160.exec(in)
      case 0x05  => PrecompiledContracts.ModExp.exec(in)
      case 0x06  => PrecompiledContracts.Bn128Add.exec(in)
      case 0x07  => PrecompiledContracts.Bn128Mul.exec(in)
      case 0x08  => PrecompiledContracts.Bn128Pairing.exec(in)
      case 0x09  => PrecompiledContracts.Blake2bCompress.exec(in)
      case 0x0a  => PrecompiledContracts.KzgPointEvaluation.exec(in)
      case 0x0b  => PrecompiledContracts.BlsG1Add.exec(in)
      case 0x0c  => PrecompiledContracts.BlsG1MultiExp.exec(in)
      case 0x0d  => PrecompiledContracts.BlsG2Add.exec(in)
      case 0x0e  => PrecompiledContracts.BlsG2MultiExp.exec(in)
      case 0x0f  => PrecompiledContracts.BlsPairing.exec(in)
      case 0x10  => PrecompiledContracts.BlsMapG1.exec(in)
      case 0x11  => PrecompiledContracts.BlsMapG2.exec(in)
      case 0x100 => PrecompiledContracts.P256Verify.exec(in)
      case other => fail(f"no precompile 0x$other%x")

  /** Each candidate's median `exec` time per gas, worst first. */
  private lazy val precompileCosts: Seq[(Call, Stats)] =
    KzgTestSetup.ensureLoaded()
    precompileCalls.map { c =>
      val out = exec(c)
      // Every candidate runs to completion: it returns its output, or (KZG, whose proof opens nothing) is refused
      // only by the final pairing check.
      if c.address == 0x0a then out shouldBe None else withClue(c.name)(out.map(_.length) shouldBe Some(c.outLen))
      c -> measure(warmupMs = 500, measureMs = 1_500)(exec(c))
    }

  "the precompiles a traced prefix may call" should "be timed per call against their Bogotá gas" taggedAs (
    BenchmarkTest
  ) in {
    precompileCosts
      .sortBy((c, s) => -(s.median.toDouble / c.gas.toDouble))
      .foreach((c, s) => report("precompile", c.name, s, Some(c.gas)))
  }

  // ── 2b. Pool admission by stage, protocol-defined prefixes ──────────────────────────────────────────────────────────

  private val ethHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(headTs),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )

  private def proof(verifier: Address, data: ByteString, exec: BigInt): Frame =
    Frame(Frame.ModeProof, 0, Some(verifier), exec, 0, 0, data)

  /** Stage by stage, what the pool does for `tx` from a peer before it can refuse it. */
  private def stages(label: String, tx: FrameTransaction, account: Account): Unit =
    val encoded = FrameTransaction.encode(tx)
    val at = ForkPoint.admission(ethHead)
    val admitted = FramePoolAdmission.admission(tx, at)
    val refusal = admitted.toOption.flatMap(_ => FramePoolAdmission.stateRejection(tx, account, ethHead, _ => None))
    info(s"[FRAME-POOL-COST] admission | $label | ${encoded.length} bytes | admission: ${admitted.left.toOption
        .getOrElse("passed")} | direct evaluation: ${refusal.getOrElse("passed")}")
    report(
      "admission",
      s"$label: decode + tx hash",
      measure()(FrameTransaction.transactionHash(FrameTransaction.decode(rlp.rawDecode(encoded.drop(1)))))
    )
    report(
      "admission",
      s"$label: static + prefix + claims",
      measure()(FramePoolAdmission.admission(tx, at)),
      Some(FramePoolAdmission.classify(tx).toOption.get.executionGas)
    )
    report(
      "admission",
      s"$label: direct evaluation",
      measure()(FramePoolAdmission.stateRejection(tx, account, ethHead, _ => None))
    )

  "pool admission of a protocol-defined prefix" should "be timed by stage" taggedAs (BenchmarkTest) in {
    val key = crypto.generateKeyPair(random)
    val eoa = Account(balance = UInt256(BigInt(10).pow(24)))
    // The common case: one secp256k1 proof by the sender, then self_verify on the default code.
    val simple = signed(key, chainId, Seq(selfVerify(), call()))
    stages("[secp256k1 proof, self_verify]", simple, eoa)

    // B-1011: stale for hegota-devnet-1. Its leanSPHINCS frames carry the 6,854-byte verifier input as frame data, which
    // only resolves once claims are variable length (B-1008), and four 23,600-gas leanSPHINCS frames no longer fit the
    // budget below with the secp256k1 ones: 4 x 3,100 + 4 x 23,600 = 106,800 > MAX_VERIFY_GAS. EIP-8141 @ d2bd6d42
    // keeps MAX_VERIFY_GAS at 100,000 and only says frame data does not count against it (B-1018), so the stage must
    // drop a frame. Re-derive it.
    // The worst a peer can make direct evaluation verify, all within MAX_VERIFY_GAS: four replayed secp256k1 claims
    // (3,000 + 100 each), then three replayed leanSPHINCS claims and a fourth that fails as late as possible
    // (21,200 + 100 each): 8 verifications, 97,600 gas, refused as FrameClaim(7). No key, no signing.
    val secps = Seq.fill(4)(proof(FrameTransaction.Secp256k1Verifier, secpInput(), 3_100))
    val lean = leanInput(leanSig)
    val leanLate = leanInput(flipped(leanSig, leanSig.length - 1))
    def leanFrame(input: ByteString) = proof(FrameTransaction.LeanSphincsVerifier, input, 21_300)
    val sender = Address(randomBytes(20))
    val worstRefused = FrameTransaction(
      chainId,
      Vector.empty,
      0,
      sender,
      (secps ++ Seq.fill(3)(leanFrame(lean)) ++ Seq(leanFrame(leanLate), selfVerify(exec = 100), call())).toVector,
      Gwei * 1_000_000,
      2 * Gwei,
      Nil
    )
    FramePoolAdmission.admission(worstRefused, ForkPoint.admission(ethHead)) shouldBe
      Left(TxAdmission.Rejection.FrameClaim(7))
    stages("[4 secp256k1, 4 leanSPHINCS (last refused late), self_verify]", worstRefused, eoa)

    // Every claim holds, and direct evaluation refuses the transaction (no claim of the sender over the hash).
    val worstHolding = worstRefused.copy(frames = worstRefused.frames.updated(7, leanFrame(lean)))
    stages("[4 secp256k1, 4 leanSPHINCS, self_verify]", worstHolding, eoa)

    // The most verifications MAX_VERIFY_GAS buys: 32 replayed secp256k1 claims (99,200 gas) and self_verify, every
    // claim holding, refused by direct evaluation.
    val allSecp = worstRefused.copy(frames =
      (Seq.fill(32)(proof(FrameTransaction.Secp256k1Verifier, secpInput(), 3_100)) ++ Seq(
        selfVerify(exec = 100),
        call()
      )).toVector
    )
    stages("[32 secp256k1, self_verify]", allSecp, eoa)
  }

  // ── 2c, 3. Traced prefix simulation, and the scratch world ──────────────────────────────────────────────────────────

  private def hexOf(b: Array[Byte]): String = Hex.toHexString(b)
  private def push2(v: Int): String = f"61$v%04x"

  /** Copy `input` to memory 0, then STATICCALL `target` with it, forwarding all gas, until the frame runs out of gas.
    * GAS directly before STATICCALL is the one GAS the trace rules allow.
    */
  private def callLoop(target: Int, input: ByteString, outLen: Int): String =
    val len = input.length
    val body = "5b" + push2(outLen) + push2(len) + push2(len) + "5f" + push2(target) + "5afa50" + "600856"
    val dataAt = 8 + body.length / 2 + 1
    push2(len) + push2(dataAt) + "5f39" + body + "00" + hexOf(input.toArray)

  private val Helper = Address(bytes("0000000000000000000000000000000000001e1b"))
  private val BigCode = Address(bytes("0000000000000000000000000000000000000b16"))
  private val Approve = "60035f5faa"
  private val ff32 = "ff" * 32

  /** Wallet code that does nothing but `loop` until it is out of gas (from pc 0, which is its JUMPDEST). */
  private def opLoop(body: String): String = "5b" + body + "5f56"

  private lazy val walletCodes: Seq[(String, String)] =
    val worstPrecompiles = precompileCosts.sortBy((c, s) => -(s.median.toDouble / c.gas.toDouble)).take(8).map(_._1)
    Seq(
      "approve only" -> Approve,
      "JUMPDEST PUSH0 JUMP" -> opLoop(""),
      "KECCAK256 of 0 bytes" -> opLoop("5f5f2050"),
      "KECCAK256 of 32 bytes" -> opLoop("60205f2050"),
      "MULMOD 256-bit" -> opLoop(s"7f${ff32}7f${"fe" * 32}7f${"fd" * 32}0950"),
      "EXP 2^256-1 ^ 2^256-1" -> opLoop(s"7f${ff32}7f${ff32}0a50"),
      "STATICCALL a STOP contract" -> opLoop(s"5f5f5f5f73${hexOf(Helper.toArray)}5afa50"),
      "STATICCALL IDENTITY, 0 bytes" -> opLoop("5f5f5f5f60045afa50"),
      "EXTCODESIZE 24 KiB contract" -> opLoop(s"73${hexOf(BigCode.toArray)}3b50"),
      "EXTCODEHASH 24 KiB contract" -> opLoop(s"73${hexOf(BigCode.toArray)}3f50"),
      "EXTCODECOPY 24 KiB contract" -> opLoop(s"6160005f5f73${hexOf(BigCode.toArray)}3c"),
      // PUSH0, then from pc 1: SLOAD(counter), counter + 1, back to pc 1
      "SLOAD, a new sender slot each time" -> "5f5b805450600101600156"
    ) ++ worstPrecompiles.map(c => s"STATICCALL ${c.name}" -> callLoop(c.address, c.input, c.outLen))

  /** A Hash-keyed head state over an in-memory store holding `wallets` (address, code), the helpers, and nothing else.
    */
  final private class Head(wallets: Seq[(Address, ByteString)]):
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val codeStorage = new EvmCodeStorage(EphemDataSource())
    private val rich = UInt256(BigInt(10).pow(24))

    private def withCode(c: ByteString, balance: UInt256 = UInt256.Zero) =
      codeStorage.put(ByteString(crypto.kec256(c.toArray)), c).commit()
      Account(balance = balance, codeHash = CodeHash(crypto.kec256(c)))

    val accounts: Map[Address, Account] =
      wallets.map((a, c) => a -> withCode(c, rich)).toMap ++ Map(
        Helper -> withCode(ByteString(Array[Byte](0))),
        BigCode -> withCode(ByteString(Array.fill[Byte](24_576)(0x5b)))
      )

    private val root = accounts
      .foldLeft(
        MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
          defaultByteArraySerializable,
          Account.accountSerializer
        )
      ) { case (trie, (address, account)) => trie.put(crypto.kec256(address.toArray), account) }
      .getRootHash

    val header: BlockHeader = ethHead.copy(stateRoot = TrieRoot(ByteString(root)))
    val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null)
    val simulator = new FramePrefixSimulator(reader, codeStorage)

  "a traced prefix simulation" should "be timed for a wallet that approves and for wallets that burn MAX_VERIFY_GAS" taggedAs (
    BenchmarkTest
  ) in {
    val wallets = walletCodes.zipWithIndex.map { case ((name, code), i) =>
      (name, Address(BigInt(0xa11e70000L + i)), ByteString(Hex.decode(code)))
    }
    val head = new Head(wallets.map((_, a, c) => a -> c))

    report("scratch world", "BlockchainReader.scratchStateAt", measure()(head.reader.scratchStateAt(head.header)))
    report("scratch world", "FramePrefixSimulator.worldAt", measure()(head.simulator.worldAt(head.header)))

    val results = wallets.map { (name, wallet, _) =>
      val tx = FrameTransaction(
        chainId,
        Vector.empty,
        0,
        wallet,
        Vector(selfVerify(exec = FramePoolAdmission.MaxVerifyGas), call()),
        Gwei * 1_000_000,
        2 * Gwei,
        Nil
      )
      val prefix = FramePoolAdmission.classify(tx).toOption.get
      val account = head.accounts(wallet)
      val outcome = FramePoolAdmission.simulationRejection(tx, prefix, account, head.header, Some(head.simulator))
      if name == "approve only" then outcome.isRight shouldBe true else outcome.isLeft shouldBe true
      val end2end = measure(minRuns = 20)(
        FramePoolAdmission.simulationRejection(tx, prefix, account, head.header, Some(head.simulator))
      )
      // The same run on one world built beforehand: the EVM and the trace without the scratch world's setup.
      val world = head.simulator.worldAt(head.header)
      val bounds = FramePoolAdmission.bounds(prefix)
      val evmOnly = measure(minRuns = 20)(FramePrefixSimulator.simulate(tx, bounds, head.header, world))
      info(s"[FRAME-POOL-COST] simulation outcome | $name | ${outcome.left.toOption.getOrElse("admitted")}")
      (name, end2end, evmOnly)
    }
    results.sortBy((_, s, _) => -s.median).foreach { (name, end2end, evmOnly) =>
      report("simulation", s"$name: simulationRejection", end2end, Some(FramePoolAdmission.MaxVerifyGas))
      report("simulation", s"$name: simulate on a prebuilt world", evmOnly, Some(FramePoolAdmission.MaxVerifyGas))
    }
  }
