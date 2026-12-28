package com.chipprbots.ethereum.crypto.zksnark

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import scala.util.control.NonFatal

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto.NativeCrypto
import com.chipprbots.ethereum.crypto.kec256

/** Which code runs the BN254 precompiles, ecAdd, ecMul and ecPairing (B-872): arkworks, compiled into fukuii's native
  * library, or fukuii's own JVM code (`BN128`, `PairingCheck`).
  *
  * The library is only a faster way to compute what the JVM code computes. Each operation here answers `Some(verdict)`,
  * or `None` when the library was not asked or failed; the precompile then runs the JVM code. So a missing or broken
  * library makes the precompiles slower, never different, and a failure is never a rejected input.
  *
  * The library is active when the choice is `native`, the default (`-Dfukuii.bn254.backend=jvm` or
  * `FUKUII_BN254_BACKEND=jvm` turns it off, and then it is never probed; the property wins), it loads, and it passes
  * [[knownAnswerCheck]]. Resolved once, lazily, at the first call or when `Fukuii.main` logs [[description]].
  *
  * Not in `NativeBackends`' self-check: a node without the library is a working node.
  */
object Bn254Backend:

  /** The system property that chooses the backend: `native` (the default) or `jvm`. */
  val PropertyName = "fukuii.bn254.backend"

  /** The environment variable read when the system property is not set. */
  val EnvironmentVariable = "FUKUII_BN254_BACKEND"

  /** The library, for log lines. */
  val NativeName = "arkworks (fukuii native library)"

  /** The fallback, for log lines. */
  val JvmName = "fukuii's JVM code"

  /** The three operations, as [[Bn254Native]] has them: `None` rejects the input, a throw is a failure. */
  trait Operations:
    def ecAdd(input: Array[Byte]): Option[Array[Byte]]
    def ecMul(input: Array[Byte]): Option[Array[Byte]]
    def ecPairing(input: Array[Byte]): Option[Boolean]

  /** What the backend resolved to: the library when it is active, the text for the startup log, and a problem the
    * operator should see.
    */
  final case class Resolution(native: Option[Operations], description: String, warning: Option[String])

  // ── Known answers ────────────────────────────────────────────────────────────────────────────────────────────────

  /** Constants from curve arithmetic done outside this repository's code (plain big-integer formulas), not from either
    * backend, and cheap enough for a startup: the JVM pairing would take a second here.
    */
  private object Known:
    def word(x: BigInt): String = f"${x.bigInteger}%064x"
    val P: BigInt = BigInt("21888242871839275222246405745257275088696311157297823662689037894645226208583")
    val R: BigInt = BigInt("21888242871839275222246405745257275088548364400416034343698204186575808495617")
    val Infinity: String = "0" * 128
    val G: String = word(1) + word(2)
    val MinusG: String = word(1) + word(P - 2)
    val TwoGx = "030644e72e131a029b85045b68181585d97816a916871ca8d3c208c16d87cfd3"
    val TwoGy = "15ed738c0e0a7c92e7845f96b2ae9c0a68a6a449e3538fc7ff3ebf7a5a18a2c4"
    val TwoG: String = TwoGx + TwoGy
    val MinusTwoG: String = TwoGx + word(P - BigInt(TwoGy, 16))
    val Q: String =
      "198e9393920d483a7260bfb731fb5d25f1aa493335a9e71297e485b7aef312c21800deef121f1e76426a00665e5c4479674322d4f75edadd46debd5cd992f6ed" +
        "090689d0585ff075ec9e99ad690c3395bc4b313370b38ef355acdadcd122975b12c85ea5db8c6deb4aab71808dcb408fe3d1e7690c43d37b4ce6cc0166fa7daa"
    val TwoQ: String =
      "203e205db4f19b37b60121b83a7333706db86431c6d835849957ed8c3928ad7927dc7234fd11d3e8c36c59277c3e6f149d5cd3cfa9a62aee49f8130962b4b3b9" +
        "195e8aa5b7827463722b8c153931579d3505566b4edf48d498e185f0509de15204bb53b8977e5f92a0bc372742c4830944a59b4fe6b1c0466e2a6dad122b5d2e"
    val ThreeQ: String =
      "1014772f57bb9742735191cd5dcfe4ebbc04156b6878a0a7c9824f32ffb66e8506064e784db10e9051e52826e192715e8d7e478cb09a5e0012defa0694fbc7f5" +
        "021e2335f3354bb7922ffcc2f38d3323dd9453ac49b55441452aeaca147711b2058e1d5681b5b9e0074b0f9c8d2c68a069b920d74521e79765036d57666c5597"

    /** (2^256 - 1) G: a scalar with a quotient of 5 by r. */
    val AllOnesG: String =
      "2f588cffe99db877a4434b598ab28f81e0522910ea52b45f0adaa772b2d5d35212f42fa8fd34fb1b33d8c6a718b6590198389b26fc9d8808d971f8b009777a97"

    /** Q with p added to the imaginary part of x: the point itself to a library that reduces. */
    val QPlusP: String = word(BigInt(Q.take(64), 16) + P) + Q.drop(64)

    /** On the twist, of order 10069: outside the subgroup. */
    val SmallOrder: String =
      "1f1939a35248c05963dc28c492bd5496d0ee07203ed62a4646610343b7f519d1163b1e6d53c2b9384d7a50f52db7a5f3089a85d87695f7b4f0dfb367204e3d74" +
        "05b7ee9fa25c610b779f046afe61bc518aac03cdfed3a82e1851d413bf4e56e120616720904c4e3ec2056718d1a8fd28cb3978424461aec3ed1ee4534b60ca11"

    /** The scalars multiply to 1, 2, 4 and -1, which the last pair's -6 cancels. */
    val FourPairs: String = G + Q + G + TwoQ + TwoG + TwoQ + MinusG + Q

    val points: Seq[(String, Operations => Array[Byte] => Option[Array[Byte]], String, Option[String])] = Seq(
      ("G + G", _.ecAdd, G + G, Some(TwoG)),
      ("G - G", _.ecAdd, G + MinusG, Some(Infinity)),
      ("G + infinity", _.ecAdd, G + Infinity, Some(G)),
      ("add off the curve", _.ecAdd, G + word(1) + word(1), None),
      ("add with x = p", _.ecAdd, G + word(P) + word(0), None),
      ("2 G", _.ecMul, G + word(2), Some(TwoG)),
      ("(r + 2) G", _.ecMul, G + word(R + 2), Some(TwoG)),
      ("(r - 1) G", _.ecMul, G + word(R - 1), Some(MinusG)),
      ("(2^256 - 1) G", _.ecMul, G + "f" * 64, Some(AllOnesG)),
      ("mul off the curve", _.ecMul, word(1) + word(1) + word(0), None),
      ("mul with y = p + 2", _.ecMul, word(1) + word(P + 2) + word(1), None)
    )
    val pairings: Seq[(String, String, Option[Boolean])] = Seq(
      ("no pairs", "", Some(true)),
      ("five pairs that cancel", FourPairs + MinusTwoG + ThreeQ, Some(true)),
      ("four pairs that do not", FourPairs, Some(false)),
      ("a point outside the subgroup beside infinity", G + Q + Infinity + SmallOrder, None),
      ("a G2 coordinate = p", G + word(P) + word(0) * 3, None),
      ("a G2 coordinate + p", G + QPlusP + MinusG + Q, None),
      ("a cut pair", G + Q + "00", None)
    )

  /** Results and rejections the library must give before it is used. */
  private[ethereum] def knownAnswerCheck(library: Operations): Either[String, Unit] =
    val points = Known.points.collect {
      case (name, operation, input, expected)
          if operation(library)(Hex.decode(input)).map(Hex.toHexString) != expected =>
        name
    }
    val pairings = Known.pairings.collect {
      case (name, input, expected) if library.ecPairing(Hex.decode(input)) != expected => name
    }
    val wrong = points ++ pairings
    Either.cond(wrong.isEmpty, (), s"wrong on ${wrong.mkString(", ")}")

  // ── The choice ───────────────────────────────────────────────────────────────────────────────────────────────────

  private[ethereum] def resolve(choice: Option[String], library: => Either[String, Operations]): Resolution =
    choice.map(_.trim.toLowerCase(java.util.Locale.ROOT)).filter(_.nonEmpty) match
      case Some("jvm") => Resolution(None, s"$JvmName ($PropertyName = jvm)", None)
      case None | Some("native") =>
        library match
          case Left(reason) =>
            // No build in the jar is normal; a file the operator named and that does not load is not.
            val named = sys.props.get(NativeCrypto.PropertyName).exists(_.trim.nonEmpty)
            val warning = s"${NativeCrypto.PropertyName} is set, but $reason. BN254 precompiles run on $JvmName"
            Resolution(None, s"$JvmName ($reason)", Option.when(named)(warning))
          case Right(operations) =>
            val check =
              try knownAnswerCheck(operations)
              catch case e @ (NonFatal(_) | (_: LinkageError)) => Left(s"it threw $e")
            check match
              case Right(()) => Resolution(Some(operations), NativeName, None)
              case Left(why) =>
                val failed = s"$NativeName loaded but failed its known-answer check"
                Resolution(None, s"$JvmName ($failed)", Some(s"$failed: $why. BN254 precompiles run on $JvmName"))
      case Some(other) =>
        val problem = s"$PropertyName / $EnvironmentVariable is '$other'; expected native or jvm"
        Resolution(None, s"$JvmName (invalid choice)", Some(s"$problem. BN254 precompiles run on $JvmName"))

  private def nativeOperations: Either[String, Operations] = Bn254Native.library.map { native =>
    new Operations:
      def ecAdd(input: Array[Byte]): Option[Array[Byte]] = native.ecAdd(input)
      def ecMul(input: Array[Byte]): Option[Array[Byte]] = native.ecMul(input)
      def ecPairing(input: Array[Byte]): Option[Boolean] = native.ecPairing(input)
  }

  /** The resolved backend. */
  lazy val resolution: Resolution =
    resolve(sys.props.get(PropertyName).orElse(sys.env.get(EnvironmentVariable)), nativeOperations)

  /** The backend the precompiles run on, for the startup log. */
  def description: String = resolution.description

  /** A problem with the backend the operator should see, for the startup log. */
  def warning: Option[String] = resolution.warning

  /** Whether the precompiles call the library. */
  def nativeActive: Boolean = resolution.native.isDefined

  // ── Calls, behind a one-shot latch ───────────────────────────────────────────────────────────────────────────────

  /** The operations behind a latch. A call that throws is answered by the caller's JVM code and turns the library off
    * for the rest of the process; `onFailure` gets a description of the call once.
    *
    * `OutOfMemoryError` and `StackOverflowError` pass through: they are the frame's, as they are in the JVM code.
    */
  final private[ethereum] class Guarded(operations: => Option[Operations], onFailure: String => Unit):
    private val failed = new AtomicBoolean(false)

    /** Whether a call has thrown. */
    def disabled: Boolean = failed.get

    /** On exactly 128 bytes. `None`: not answered, run the JVM code. `Some(None)`: the input is rejected. */
    def ecAdd(input: Array[Byte]): Option[Option[Array[Byte]]] = ask("ecAdd", input)(_.ecAdd(input))

    /** On exactly 96 bytes. */
    def ecMul(input: Array[Byte]): Option[Option[Array[Byte]]] = ask("ecMul", input)(_.ecMul(input))

    /** On any input. */
    def ecPairing(input: Array[Byte]): Option[Option[Boolean]] = ask("ecPairing", input)(_.ecPairing(input))

    private def ask[T](name: String, input: Array[Byte])(call: Operations => Option[T]): Option[Option[T]] =
      if failed.get then None
      else
        operations.flatMap { library =>
          try Some(call(library))
          catch
            case e @ (NonFatal(_) | (_: LinkageError)) =>
              if failed.compareAndSet(false, true) then
                onFailure(s"$name on ${input.length} bytes with Keccak-256 ${Hex.toHexString(kec256(input))}: $e")
              None
        }

  private val failureHook = new AtomicReference[String => Unit](_ => ())
  private val failureMessage = new AtomicReference[Option[String]](None)

  /** Installs what a call-time failure is reported to (`Fukuii.main`: a WARN). A failure before that is kept and handed
    * to the hook when it is installed.
    */
  def onNativeFailure(hook: String => Unit): Unit =
    failureHook.set(hook)
    failureMessage.get.foreach(hook)

  /** The operations the precompiles use. */
  private[ethereum] val guarded: Guarded = Guarded(
    resolution.native,
    { what =>
      val message = s"$NativeName failed in $what. BN254 precompiles run on $JvmName from now on. " +
        "Results are unchanged; the precompiles are slower"
      failureMessage.set(Some(message))
      failureHook.get()(message)
    }
  )
