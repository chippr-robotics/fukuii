package com.chipprbots.ethereum.crypto

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path

import scala.util.control.NonFatal

/** fukuii's own native library, `native/crypto` (B-872, B-1069), found once and kept for the life of the process.
  *
  * It is the file named by `-Dfukuii.crypto.library`, or the build for this platform in fukuii's jar, at
  * `fukuii-native/<os>-<arch>/`. A jar without a build for this platform is normal: the callers then run their JVM
  * code.
  */
object NativeCrypto:

  /** The system property that names a library file, in place of the one in the jar. */
  val PropertyName = "fukuii.crypto.library"

  /** `ABI` in native/crypto/src/lib.rs. */
  private val Abi = 1

  /** The library failed: a panic, or a result this side does not know. It says nothing about the input, so the caller
    * must run its JVM code and never reject the input.
    */
  final class Fault(function: String, code: Int) extends RuntimeException(s"$function returned $code")

  /** `linux-x86_64`, `macos-aarch64`, `windows-x86_64`…, the directory of a platform's build in the jar. */
  private[crypto] def platform(osName: String, osArch: String): String =
    val name = osName.toLowerCase(java.util.Locale.ROOT)
    val os =
      if name.startsWith("linux") then "linux"
      else if name.startsWith("mac") then "macos"
      else if name.startsWith("windows") then "windows"
      else name.replace(' ', '_')
    val arch = osArch match
      case "amd64" | "x86_64" => "x86_64"
      case other              => other
    s"$os-$arch"

  private val thisPlatform = platform(sys.props.getOrElse("os.name", ""), sys.props.getOrElse("os.arch", ""))
  private val fileName = System.mapLibraryName("fukuii_crypto")

  /** The one reason that is normal: the jar has no build for this platform. */
  private val NoBuildFor = "no native build for "
  private[crypto] val NoBuild = NoBuildFor + thisPlatform

  /** Whether the operator should hear why there is no library: one was there, or named, and could not be used. */
  private[crypto] def worthWarning(reason: String): Boolean = !reason.startsWith(NoBuildFor)

  /** `Left` says why there is no library to call. */
  lazy val library: Either[String, SymbolLookup] =
    try
      sys.props.get(PropertyName).map(_.trim).filter(_.nonEmpty) match
        case Some(file) => open(Path.of(file)).left.map(why => s"$file: $why")
        case None =>
          Option(getClass.getResourceAsStream(s"/fukuii-native/$thisPlatform/$fileName")) match
            case None     => Left(NoBuild)
            case Some(in) =>
              // a directory of our own, readable by this user only: nobody else can swap the file before it loads
              val directory = Files.createTempDirectory("fukuii-native-")
              val file = directory.resolve(fileName)
              directory.toFile.deleteOnExit()
              file.toFile.deleteOnExit() // deleted first: the hooks run in reverse order
              try Files.copy(in, file)
              finally in.close()
              open(file)
    catch case e @ (NonFatal(_) | (_: LinkageError)) => Left(s"the native library did not load: $e")

  private def open(file: Path): Either[String, SymbolLookup] =
    val symbols = SymbolLookup.libraryLookup(file, Arena.global())
    val abi: Int = function(symbols, "fukuii_crypto_abi", FunctionDescriptor.of(ValueLayout.JAVA_INT)).invokeExact()
    Either.cond(abi == Abi, symbols, s"the native library has ABI $abi, expected $Abi")

  /** An ordinary downcall, not `Linker.Option.critical`: that holds off every safepoint while the call runs. */
  private[crypto] def function(symbols: SymbolLookup, name: String, descriptor: FunctionDescriptor): MethodHandle =
    Linker.nativeLinker().downcallHandle(symbols.findOrThrow(name), descriptor)
