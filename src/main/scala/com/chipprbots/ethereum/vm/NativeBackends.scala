package com.chipprbots.ethereum.vm

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.util.control.NonFatal

import com.sun.jna.ptr.IntByReference
import ethereum.ckzg4844.CKZG4844JNI
import ethereum.ckzg4844.CKZGException
import org.hyperledger.besu.nativelib.bls12_381.LibEthPairings

import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** The native libraries behind some precompiles, and the rule that a missing one never becomes a precompile result.
  *
  * The BLS12-381 precompiles (EIP-2537, 0x0b-0x11) run on Besu's `libeth_pairings` through JNA, or on supranational
  * blst through jblst where `libeth_pairings` does not load, as on Windows ([[blsBackend]], ADR VM-008). KZG point
  * evaluation (EIP-4844, 0x0a) runs on c-kzg-4844 through JNI, with the trusted setup loaded into a native global.
  * Either can be missing on a running node. `LibEthPairings` catches its own load failure and reports it only as
  * `ENABLED = false`, and Besu ships no Windows build of the library. c-kzg throws `RuntimeException: Trusted Setup is
  * not loaded.` until the setup is loaded. The precompiles read both as an ordinary failure: the call consumed all its
  * gas and returned nothing where every other client returns the result, so the node computed a different state root
  * and forked itself off the network without logging anything (B-135).
  *
  * Two guards close that:
  *   - at startup, [[selfCheck]] probes every backend a configured fork needs ([[required]]), and `Fukuii.main` exits
  *     with the operator message when one is not usable;
  *   - at call time, a backend that is missing or broken raises [[NativeBackendUnavailable]], never a precompile
  *     failure, and in the node halts the JVM where it is raised ([[onUnavailable]], `FatalErrors`).
  *
  * An input the library itself rejects is still an ordinary precompile failure. With the libraries present, every
  * precompile output and gas charge is the same as before.
  */
object NativeBackends:

  /** A native library behind one or more precompiles. */
  enum Backend(val library: String, val precompiles: String):
    case Bls12381
        extends Backend(
          "bls12-381 (libeth_pairings from org.hyperledger.besu:bls12-381, or blst from tech.pegasys:jblst, as " +
            "fukuii.vm.bls12-381-backend selects)",
          "EIP-2537 BLS12-381 precompiles 0x0b-0x11"
        )
    case Kzg
        extends Backend(
          "c-kzg-4844 (io.consensys.protocols:jc-kzg-4844, native library ckzg4844jni) with the KZG trusted setup",
          "EIP-4844 point-evaluation precompile 0x0a"
        )

  /** A precompile's native backend is missing or broken, so this node cannot compute the network's result.
    *
    * A [[LinkageError]] on purpose: a missing native library is one, and `scala.util.control.NonFatal` treats linkage
    * errors as fatal, so no `case NonFatal(e)` handler turns it into a failed call or an invalid block. Being fatal
    * does not stop the node, though. Block import and the RPC servers run the VM in Cats Effect, which shuts its
    * runtimes down and leaves the JVM running, with the import stuck and nothing in the log. So the node does not rely
    * on the throw: [[onUnavailable]] runs before it, and `Fukuii.main` installs a hook there that logs the error and
    * halts the JVM (`FatalErrors`).
    */
  final class NativeBackendUnavailable(val backend: Backend, val detail: String, cause: Option[Throwable])
      extends LinkageError(
        s"${backend.library} is unavailable: $detail. It runs the ${backend.precompiles}; without it this node " +
          "would compute different results from the network, so it stops instead of answering"
      ):
    cause.foreach(initCause)

  private val unavailableHook = new AtomicReference[NativeBackendUnavailable => Unit](_ => ())

  /** Installs the hook every [[NativeBackendUnavailable]] is passed to before it is thrown. `Fukuii.main` installs
    * `FatalErrors.installCallTimeHalt` once the startup self-check has passed. The default does nothing, so tests and
    * tools see the error thrown.
    */
  def onUnavailable(hook: NativeBackendUnavailable => Unit): Unit = unavailableHook.set(hook)

  private def unavailable(backend: Backend, detail: String, cause: Option[Throwable]): NativeBackendUnavailable =
    val error = NativeBackendUnavailable(backend, detail, cause)
    unavailableHook.get()(error)
    error

  // ── Which backends the configured forks need ───────────────────────────────────────────────────────────────────

  /** Fork activation blocks at or above 10^18 are not scheduled. 10^18 is the genesis-JSON placeholder that ETC and
    * Mordor carry for Olympia, and Long.MaxValue is the default for an absent key. `ForkId` treats both as unscheduled
    * too.
    */
  private val NotScheduled: BigInt = BigInt(10).pow(18)

  /** The backends some configured fork's precompile set needs, decided the way [[PrecompiledContracts.getContracts]]
    * decides that set:
    *   - ETH Prague and Osaka (timestamps): BLS12-381 and KZG;
    *   - ETC (block numbers, and from spec 032 slice 4 the Bastion / Olympia Zero / Frames activations): BLS12-381 when
    *     the EVM config of the last configured ETC fork carries EIP-2537 (Olympia today, ECIP-1121). Never KZG: ETC
    *     defers EIP-4844 (B-548). An ETH chain is never asked this (its olympia-block-number was London until spec 032
    *     FR-008);
    *   - ETH Cancun (timestamp): KZG.
    *
    * On each chain family a fork's set contains the previous fork's, so a backend that some fork needs is needed from
    * that fork on, and the last configured fork's config answers for all of them.
    */
  def required(config: BlockchainConfig): Set[Backend] =
    val timestamps = config.forkTimestamps
    val etcBls = config.networkType != NetworkType.ETH && {
      val schedule = config.etcForkSchedule
      val blocks = (config.forkBlockNumbers.all ++ schedule.blockActivations).filter(_ < NotScheduled)
      val latestTimestamp = schedule.timestampActivations.map(Timestamp(_)).foldLeft(Timestamp(0L))((a, b) => a.max(b))
      blocks.nonEmpty && EvmConfig.forBlock(blocks.max, latestTimestamp, config).eip2537Enabled
    }
    val pragueOrOsaka = timestamps.pragueTimestamp.isDefined || timestamps.osakaTimestamp.isDefined
    val bls = etcBls || pragueOrOsaka
    val kzg = pragueOrOsaka || timestamps.cancunTimestamp.isDefined
    Backend.values.toSet.filter {
      case Backend.Bls12381 => bls
      case Backend.Kzg      => kzg
    }

  /** The operator message for each backend in `required` whose probe fails. Empty when all of them work. */
  def selfCheck(required: Set[Backend], probe: Backend => Either[String, Unit] = probeBackend): List[String] =
    Backend.values.toList.filter(required.contains).flatMap { backend =>
      probe(backend).left.toOption.map { reason =>
        s"${backend.library} is required by this chain's fork schedule (it runs the ${backend.precompiles}) but is " +
          s"not usable: $reason. Without it the node would compute different results from the network, so it will not " +
          "start. Run fukuii on a platform the library ships a native build for."
      }
    }

  /** Runs a known-answer operation on `backend` through the same code path its precompiles use. */
  def probeBackend(backend: Backend): Either[String, Unit] =
    try
      backend match
        case Backend.Bls12381 =>
          // G1ADD of the point at infinity to itself: the point at infinity, encoded as 128 zero bytes.
          val output =
            blsOperation(
              blsBackend,
              LibEthPairings.BLS12_G1ADD_OPERATION_RAW_VALUE,
              ByteString(new Array[Byte](256))
            )
          Either.cond(
            output.contains(ByteString(new Array[Byte](128))),
            (),
            s"G1ADD of the point at infinity to itself returned $output, not the point at infinity"
          )
        case Backend.Kzg =>
          // The zero polynomial: its commitment and its proof at any z are the point at infinity, and p(0) = 0.
          def infinity = 0xc0.toByte +: new Array[Byte](47)
          Either.cond(
            kzgProofVerifies(CkzgNative, infinity, new Array[Byte](32), new Array[Byte](32), infinity),
            (),
            "it rejected a known-valid proof (the zero polynomial at z = 0)"
          )
    catch case e: NativeBackendUnavailable => Left(Option(e.getCause).fold(e.detail)(cause => s"${e.detail}: $cause"))

  // ── BLS12-381 ──────────────────────────────────────────────────────────────────────────────────────────────────────

  /** An EIP-2537 library, behind a trait so a test can stand in a missing or failing library. Operations are numbered
    * as `libeth_pairings` numbers them (`LibEthPairings.BLS12_*_OPERATION_RAW_VALUE`).
    */
  private[vm] trait BlsNative:
    /** The library, for log lines. */
    def name: String

    /** False when the library did not load. */
    def enabled: Boolean

    /** Why the library is not usable; read only when [[enabled]] is false. */
    def unavailableDetail: String

    /** `Some(output)` when the library computed the operation, `None` when it rejected the input. */
    def perform(operation: Byte, input: Array[Byte]): Option[Array[Byte]]

  private[vm] object LibEthPairingsNative extends BlsNative:
    val name: String = "eth_pairings (org.hyperledger.besu:bls12-381 1.0.0)"

    /** `LibEthPairings` catches its load error and reports it only here. */
    def enabled: Boolean = LibEthPairings.ENABLED

    def unavailableDetail: String = "the native library did not load (LibEthPairings.ENABLED is false)"

    def perform(operation: Byte, input: Array[Byte]): Option[Array[Byte]] =
      val result = new Array[Byte](LibEthPairings.EIP2537_PREALLOCATE_FOR_RESULT_BYTES)
      val error = new Array[Byte](LibEthPairings.EIP2537_PREALLOCATE_FOR_ERROR_BYTES)
      val resultLength = new IntByReference(result.length)
      val errorLength = new IntByReference(error.length)
      val ret =
        LibEthPairings.eip2537_perform_operation(
          operation,
          input,
          input.length,
          result,
          resultLength,
          error,
          errorLength
        )
      if ret == 0 then Some(result.take(resultLength.getValue)) else None

  /** Which BLS12-381 library runs the precompiles: `fukuii.vm.bls12-381-backend`, or `FUKUII_BLS12381_BACKEND`. */
  enum BlsChoice(val key: String):
    /** eth_pairings where it loads (Linux, macOS), else blst (Windows). */
    case Auto extends BlsChoice("auto")
    case EthPairings extends BlsChoice("eth-pairings")
    case Blst extends BlsChoice("blst")

  object BlsChoice:
    def parse(value: String): Either[String, BlsChoice] =
      BlsChoice.values
        .find(_.key == value.trim)
        .toRight(
          s"fukuii.vm.bls12-381-backend is '$value'; expected one of ${BlsChoice.values.map(_.key).mkString(", ")}"
        )

  /** The environment variable the config key falls back to (vm.conf), read directly where no config is applied. */
  val BlsChoiceEnvironmentVariable = "FUKUII_BLS12381_BACKEND"

  private val configuredBlsChoice = new AtomicReference[Option[BlsChoice]](None)

  private lazy val environmentBlsChoice: Either[String, BlsChoice] =
    sys.env.get(BlsChoiceEnvironmentVariable).fold(Right(BlsChoice.Auto))(BlsChoice.parse)

  /** Applies `fukuii.vm.bls12-381-backend`. `Fukuii.main` calls it before the self-check. Until then, as in tests and
    * tools, the choice is `FUKUII_BLS12381_BACKEND`, or `auto` when that is unset.
    */
  def selectBls(choice: BlsChoice): Unit = configuredBlsChoice.set(Some(choice))

  /** The library the BLS12-381 precompiles run on. An invalid choice is a library that is not usable, so it fails the
    * self-check and, at call time, raises [[NativeBackendUnavailable]], as a missing library does.
    */
  private[vm] def blsBackend: BlsNative =
    resolveBls(configuredBlsChoice.get.fold(environmentBlsChoice)(Right(_)), LibEthPairingsNative.enabled)

  private[vm] def resolveBls(choice: Either[String, BlsChoice], ethPairingsLoads: => Boolean): BlsNative =
    choice match
      case Right(BlsChoice.Auto)        => if ethPairingsLoads then LibEthPairingsNative else BlstNative
      case Right(BlsChoice.EthPairings) => LibEthPairingsNative
      case Right(BlsChoice.Blst)        => BlstNative
      case Left(error)                  => InvalidBlsChoice(error)

  final private case class InvalidBlsChoice(error: String) extends BlsNative:
    def name: String = "none"
    def enabled: Boolean = false
    def unavailableDetail: String = error
    def perform(operation: Byte, input: Array[Byte]): Option[Array[Byte]] = None

  /** The library the BLS12-381 precompiles run on, for the startup log. */
  def blsBackendName: String = blsBackend.name

  /** Runs an EIP-2537 operation. `None` when the library rejects the input: an ordinary precompile failure, as before.
    * A library that did not load, or a native call that throws, raises [[NativeBackendUnavailable]].
    */
  private[vm] def blsOperation(native: BlsNative, operation: Byte, input: ByteString): Option[ByteString] =
    if !native.enabled then throw unavailable(Backend.Bls12381, native.unavailableDetail, None)
    val output =
      try native.perform(operation, input.toArray)
      catch
        case NonFatal(e)     => throw unavailable(Backend.Bls12381, "the native call failed", Some(e))
        case e: LinkageError => throw unavailable(Backend.Bls12381, "the native call failed", Some(e))
    output.map(ByteString(_))

  // ── KZG ────────────────────────────────────────────────────────────────────────────────────────────────────────────

  /** c-kzg-4844's proof verification, behind a trait so a test can stand in a missing or failing library. */
  private[vm] trait KzgNative:
    def verifyKzgProof(commitment: Array[Byte], z: Array[Byte], y: Array[Byte], proof: Array[Byte]): Boolean

  private[vm] object CkzgNative extends KzgNative:
    def verifyKzgProof(commitment: Array[Byte], z: Array[Byte], y: Array[Byte], proof: Array[Byte]): Boolean =
      CKZG4844JNI.verifyKzgProof(commitment, z, y, proof)

  /** Whether `proof` shows that the polynomial `commitment` commits to takes the value `y` at `z`.
    *
    * False when c-kzg ran and rejected the input: a proof that does not verify, or a [[CKZGException]] for a commitment
    * or proof that is not a valid point. That is an ordinary precompile failure, as before. Anything else c-kzg throws
    * means the backend itself is missing (`RuntimeException: Trusted Setup is not loaded.`, or an
    * `UnsatisfiedLinkError` when the library did not load) and raises [[NativeBackendUnavailable]].
    */
  private[vm] def kzgProofVerifies(
      native: KzgNative,
      commitment: Array[Byte],
      z: Array[Byte],
      y: Array[Byte],
      proof: Array[Byte]
  ): Boolean =
    try native.verifyKzgProof(commitment, z, y, proof)
    catch
      case _: CKZGException => false
      case NonFatal(e)      => throw unavailable(Backend.Kzg, "c-kzg could not run", Some(e))
      case e: LinkageError  => throw unavailable(Backend.Kzg, "c-kzg could not run", Some(e))

  // ── For an RPC error message only ─────────────────────────────────────────────────────────────────────────────────

  // `PrecompiledContract.failureReason` (#1727 PR 7b) asks the libraries the questions go-ethereum's reasons depend on
  // and the input's bytes alone cannot answer: is a BLS12-381 point in the prime-order subgroup, and does a KZG proof
  // verify. A reason is asked for only after the precompile itself ran on the library, which it could not have done
  // had the library been missing. Even so, an error message must never halt the node: these probes never raise
  // NativeBackendUnavailable and never run the `onUnavailable` hook. A library that cannot answer is "unknown".

  /** Whether the BLS12-381 library accepts `input` for `operation`; `None` when it did not load or the call threw. */
  private[vm] def blsAccepts(native: BlsNative, operation: Byte, input: ByteString): Option[Boolean] =
    if !native.enabled then None
    else
      try Some(native.perform(operation, input.toArray).isDefined)
      catch case NonFatal(_) | (_: LinkageError) => None

  /** What c-kzg makes of a proof, for an error message. */
  private[vm] enum KzgVerdict:
    case Verifies, DoesNotVerify

    /** A `CKZGException` (C_KZG_BADARGS): an argument is not a valid scalar, or not a G1 point in the subgroup. */
    case RejectsArgument

    /** c-kzg could not run: no library, or no trusted setup. */
    case Unavailable

  private[vm] def kzgVerdict(
      native: KzgNative,
      commitment: Array[Byte],
      z: Array[Byte],
      y: Array[Byte],
      proof: Array[Byte]
  ): KzgVerdict =
    try if native.verifyKzgProof(commitment, z, y, proof) then KzgVerdict.Verifies else KzgVerdict.DoesNotVerify
    catch
      case _: CKZGException                => KzgVerdict.RejectsArgument
      case NonFatal(_) | (_: LinkageError) => KzgVerdict.Unavailable
