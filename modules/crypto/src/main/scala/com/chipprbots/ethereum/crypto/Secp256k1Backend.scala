package com.chipprbots.ethereum.crypto

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import scala.util.control.NonFatal

import org.bouncycastle.util.encoders.Hex
import org.hyperledger.besu.nativelib.secp256k1.LibSecp256k1JNI

/** Which code recovers secp256k1 public keys (B-1064): bitcoin-core libsecp256k1 through Besu's JNA binding
  * (`org.hyperledger.besu:secp256k1`, `LibSecp256k1JNI.secp256k1_ecrecover_jni`), or BouncyCastle's custom curve
  * (`ECDSASignature.recoverPubBytesJvm`, B-1058).
  *
  * The native library is only a faster way to compute what the JVM path computes, on the inputs where the two are the
  * same function. `ECDSASignature.recoverPubBytes` decides which inputs those are before it asks this object anything
  * (v 27 or 28, a 32-byte hash, 0 < r < n, 0 < s < n); every other input, and every input when the library is not
  * active, runs the JVM path unchanged. A native call that throws falls back to the JVM path for that call. So a
  * missing or broken library makes recovery slower, never different.
  *
  * The library is active when:
  *   - the choice is `native` (`-Dfukuii.secp256k1.backend=native` or `FUKUII_SECP256K1_BACKEND=native`; the system
  *     property wins). The default is `jvm`: until B-1069 picks the native binding, the library is opt-in, and with
  *     `jvm` it is never probed (nothing is extracted to `java.io.tmpdir`);
  *   - the platform is one the jar carries a build for: Linux (glibc) or macOS, on x86-64 or aarch64. Elsewhere
  *     (Windows above all) the Besu class is never touched, since its failed static initialiser prints a stack trace;
  *   - `LibSecp256k1JNI.ENABLED`: both native libraries were extracted to `java.io.tmpdir` and loaded;
  *   - and the library gives the JVM path's result on a few known-answer recoveries.
  *
  * Resolved once, lazily, at the first recovery (or when `Fukuii.main` logs [[description]] at startup).
  */
object Secp256k1Backend:

  /** The system property that chooses the backend: `jvm` (the default) or `native`. */
  val PropertyName = "fukuii.secp256k1.backend"

  /** The environment variable read when the system property is not set. */
  val EnvironmentVariable = "FUKUII_SECP256K1_BACKEND"

  /** The library, for log lines. */
  val NativeName = "libsecp256k1 v0.5.1 (org.hyperledger.besu:secp256k1 2.2.0, JNA)"

  /** The fallback, for log lines. */
  val JvmName = "BouncyCastle (CustomNamedCurves secp256k1)"

  /** What the backend resolved to.
    * @param native
    *   whether recovery calls libsecp256k1 for the inputs it shares with the JVM path
    * @param description
    *   the backend and, for the JVM, why, for the startup log
    * @param warning
    *   a problem the operator should see: an invalid choice, or a library that loaded but disagreed with the JVM path
    */
  final case class Resolution(native: Boolean, description: String, warning: Option[String])

  // ── Loading, independent of the choice (tests call the library directly through it) ──────────────────────────────

  /** Linux or macOS on x86-64 or aarch64: the platforms `secp256k1-2.2.0.jar` carries `lib-native/<arch>/` builds for.
    * Its Linux builds link glibc; on musl the load fails and recovery stays on the JVM.
    */
  private[crypto] def platformShipped(osName: String, osArch: String): Boolean =
    val os = osName.toLowerCase(java.util.Locale.ROOT)
    (os.startsWith("linux") || os.startsWith("mac")) && Set("amd64", "x86_64", "aarch64").contains(osArch)

  /** `Right(())` when `secp256k1_ecrecover_jni` can be called. */
  private[crypto] lazy val libraryStatus: Either[String, Unit] =
    val osName = sys.props.getOrElse("os.name", "")
    val osArch = sys.props.getOrElse("os.arch", "")
    if !platformShipped(osName, osArch) then Left(s"no native build for $osName $osArch")
    else
      // Loading LibSecp256k1JNI initialises Besu's LibSecp256k1, which creates a signing context and, unless
      // `secp256k1.randomize` is false, seeds it from SecureRandom.getInstanceStrong(): NativePRNGBlocking on Linux,
      // which reads /dev/random and can block at boot on a kernel before 5.6 (or before the CRNG is ready).
      // java.security.egd does not change NativePRNGBlocking. fukuii never uses that context (it only recovers, on
      // libsecp256k1's static context), so the randomisation is turned off here unless the operator set it.
      if sys.props.get(RandomizeProperty).isEmpty then sys.props(RandomizeProperty) = "false"
      try
        if LibSecp256k1JNI.ENABLED then Right(())
        else Left("the native library did not load (LibSecp256k1JNI.ENABLED is false)")
      catch
        case NonFatal(e)     => Left(s"the native library did not load: $e")
        case e: LinkageError => Left(s"the native library did not load: $e")

  /** Besu's LibSecp256k1 reads it once, at class initialisation: whether to seed its signing context from
    * SecureRandom.getInstanceStrong().
    */
  private[crypto] val RandomizeProperty = "secp256k1.randomize"

  /** libsecp256k1's recovery: parse the compact signature, recover, serialise uncompressed. `Some(x || y)` (64 bytes)
    * or `None` when it refuses (r or s zero or not below n, no point with x = r, Q at infinity). Throws when the
    * library is not loaded.
    *
    * Memory safety: the native function reads exactly 32 bytes of `hash32` and 64 of `sig64` and writes 65 into its
    * output; it is told no lengths, so both are checked here.
    */
  private[crypto] def recoverRaw(hash32: Array[Byte], sig64: Array[Byte], recId: Int): Option[Array[Byte]] =
    require(hash32.length == 32 && sig64.length == 64 && recId >= 0 && recId <= 3, "bad native recovery arguments")
    val out = new Array[Byte](65)
    if LibSecp256k1JNI.secp256k1_ecrecover_jni(hash32, sig64, recId, out) == 0 && out(0) == 0x04 then
      Some(java.util.Arrays.copyOfRange(out, 1, 65))
    else None

  // ── The choice ───────────────────────────────────────────────────────────────────────────────────────────────────

  private[crypto] enum Choice(val key: String):
    case Jvm extends Choice("jvm")
    case Native extends Choice("native")

  private[crypto] def parseChoice(value: Option[String]): Either[String, Choice] =
    value.map(_.trim.toLowerCase(java.util.Locale.ROOT)) match
      case None | Some("") => Right(Choice.Jvm)
      case Some(v) =>
        Choice.values
          .find(_.key == v)
          .toRight(
            s"$PropertyName / $EnvironmentVariable is '$v'; expected one of " +
              s"${Choice.values.map(_.key).mkString(", ")}. Recovering secp256k1 public keys on the JVM"
          )

  /** Known-answer recoveries: (hash, r, s, v), each in the native domain. The library must give the JVM path's result
    * on all of them, including the one with no key (Q at infinity).
    */
  private val KnownAnswers: Seq[(Array[Byte], BigInt, BigInt, Byte)] =
    def h(x: String) = BigInt(x, 16)
    val ecrecoverHash = Hex.decode("18c547e4f7b0f325ad1e56f57e26c745b09a3e503d86e00e5255ff7f715d3d1c")
    val (er, es) =
      (
        h("73b1693892219d736caba55bdb67216e485557ea6b6af75f37096c9aa6a5a75f"),
        h("eeb940b1d03b21e36b0e47e79769f095fe2ab855bd91e3a38756b7d75a9c4549")
      )
    val gx = h("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
    def word(x: Int) =
      val w = new Array[Byte](32); w(31) = x.toByte; w
    Seq(
      (
        Hex.decode("5a1465f4683bf2c18fc72c0789239c0f52b3ceac666ca9551cf265a11abe912c"),
        h("f3af65a23fbf207b933d3c962381aa50e0ac19649c59c1af1655e592a8d95401"),
        h("53629a403579f5ce57bcbefba2616b1c6156d308ddcd37372c94943fdabeda97"),
        28.toByte
      ),
      (ecrecoverHash, er, es, 27.toByte),
      (ecrecoverHash, er, es, 28.toByte),
      (word(2), gx, BigInt(1), 27.toByte), // R = G: Q = -G
      (word(1), gx, BigInt(1), 27.toByte) // R = G, e = s: Q at infinity, no key
    )

  private[crypto] def knownAnswerCheck(): Either[String, Unit] =
    val failures = KnownAnswers.filter { (hash, r, s, v) =>
      val jvm = ECDSASignature.recoverPubBytesJvm(r, s, v, hash)
      val native = recoverRaw(hash, ECDSASignature.compactSignature(r, s), v - ECDSASignature.negativePointSign)
      !(jvm.isEmpty && native.isEmpty) && !jvm.zip(native).exists((a, b) => java.util.Arrays.equals(a, b))
    }
    Either.cond(failures.isEmpty, (), s"${failures.size} of ${KnownAnswers.size} known-answer recoveries differ")

  private[crypto] def resolve(choice: Either[String, Choice], library: => Either[String, Unit]): Resolution =
    choice match
      case Left(error)       => Resolution(native = false, s"$JvmName (invalid choice)", Some(error))
      case Right(Choice.Jvm) =>
        Resolution(native = false, s"$JvmName (the default; $PropertyName = native turns on libsecp256k1)", None)
      case Right(Choice.Native) =>
        library match
          case Left(reason) => Resolution(native = false, s"$JvmName ($reason)", None)
          case Right(()) =>
            val check =
              try knownAnswerCheck()
              catch
                case NonFatal(e)     => Left(s"it threw $e")
                case e: LinkageError => Left(s"it threw $e")
            check match
              case Right(())          => Resolution(native = true, NativeName, None)
              case Left(disagreement) =>
                // Loaded but wrong: never use it, and tell the operator.
                Resolution(
                  native = false,
                  s"$JvmName ($NativeName loaded but failed its known-answer check)",
                  Some(s"$NativeName loaded but failed its known-answer check: $disagreement. Recovering on the JVM")
                )

  /** The resolved backend. */
  lazy val resolution: Resolution =
    resolve(parseChoice(sys.props.get(PropertyName).orElse(sys.env.get(EnvironmentVariable))), libraryStatus)

  /** The backend recovery runs on, for the startup log. */
  def description: String = resolution.description

  /** A problem with the backend the operator should see, for the startup log. */
  def warning: Option[String] = resolution.warning

  /** Whether recovery calls libsecp256k1 for the inputs it shares with the JVM path. */
  def nativeActive: Boolean = resolution.native

  // ── Call-time failure: a one-shot latch ────────────────────────────────────────────────────────────────────────────

  /** The native recovery behind a latch. A call that throws is answered on the JVM by the caller and turns the library
    * off for the rest of the process: [[onFailure]] gets the throwable once, and every later call returns `None` (not
    * asked) without calling the library.
    */
  final private[crypto] class NativeRecovery(
      call: (Array[Byte], Array[Byte], Int) => Option[Array[Byte]],
      onFailure: Throwable => Unit
  ):
    private val failed = new AtomicBoolean(false)

    /** Whether a call has thrown. */
    def disabled: Boolean = failed.get

    /** `Some(result)` when the library answered, `None` when it was not asked (disabled) or threw. */
    def recover(hash32: Array[Byte], sig64: Array[Byte], recId: Int): Option[Option[Array[Byte]]] =
      if failed.get then None
      else
        try Some(call(hash32, sig64, recId))
        catch
          case e @ (NonFatal(_) | (_: LinkageError)) =>
            if failed.compareAndSet(false, true) then onFailure(e)
            None

  private val failureHook = new AtomicReference[String => Unit](_ => ())
  private val failureMessage = new AtomicReference[Option[String]](None)

  /** Installs what a call-time failure is reported to (`Fukuii.main`: a WARN). A failure before that is kept and handed
    * to the hook when it is installed.
    */
  def onNativeFailure(hook: String => Unit): Unit =
    failureHook.set(hook)
    failureMessage.get.foreach(hook)

  /** The call-time failure that turned the library off, if any. */
  def nativeFailure: Option[String] = failureMessage.get

  /** The recovery production uses. */
  private[crypto] val recovery: NativeRecovery =
    NativeRecovery(
      recoverRaw,
      { e =>
        val message =
          s"$NativeName threw during a public-key recovery ($e); recovering on the JVM ($JvmName) from now on. " +
            "Results are unchanged; recovery is slower"
        failureMessage.set(Some(message))
        failureHook.get()(message)
      }
    )
