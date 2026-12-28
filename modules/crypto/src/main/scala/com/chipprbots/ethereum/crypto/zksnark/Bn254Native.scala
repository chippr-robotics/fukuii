package com.chipprbots.ethereum.crypto.zksnark

import java.lang.foreign.AddressLayout
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Path

/** BN254 (EIP-196, EIP-197) on arkworks, through `native/crypto` and `java.lang.foreign` (B-872). Not called by the
  * precompiles yet: `Bn254NativeDifferentialSpec` holds it to the JVM code and to gnark first.
  *
  * The calls are ordinary downcalls on off-heap copies. `Linker.Option.critical` would avoid the copy, but such a call
  * holds off every safepoint while it runs, and one pairing takes milliseconds.
  */
final class Bn254Native private (add: MethodHandle, mul: MethodHandle, pairing: MethodHandle):
  import Bn254Native.*

  /** ecAdd on exactly 128 bytes: x and y of the sum, or `None` when the precompile must reject the input. */
  def ecAdd(input: Array[Byte]): Option[Array[Byte]] = pointOperation(add, input, 128)

  /** ecMul on exactly 96 bytes. */
  def ecMul(input: Array[Byte]): Option[Array[Byte]] = pointOperation(mul, input, 96)

  /** The pairing check on any input: whether it holds, or `None` when the precompile must reject the input. */
  def ecPairing(input: Array[Byte]): Option[Boolean] =
    val arena = Arena.ofConfined()
    try
      val in = arena.allocate(math.max(input.length, 1).toLong)
      MemorySegment.copy(input, 0, in, ValueLayout.JAVA_BYTE, 0L, input.length)
      val out = arena.allocate(1L)
      val code: Int = pairing.invokeExact(in, input.length.toLong, out)
      Option.when(accepted(code))(out.get(ValueLayout.JAVA_BYTE, 0L) == 1)
    finally arena.close()

  private def pointOperation(call: MethodHandle, input: Array[Byte], length: Int): Option[Array[Byte]] =
    // the library is told no length for these two, so it is checked here
    require(input.length == length, s"BN254 input of ${input.length} bytes, expected $length")
    val arena = Arena.ofConfined()
    try
      val in = arena.allocate(length.toLong)
      MemorySegment.copy(input, 0, in, ValueLayout.JAVA_BYTE, 0L, length)
      val out = arena.allocate(64L)
      val code: Int = call.invokeExact(in, out)
      Option.when(accepted(code))(out.toArray(ValueLayout.JAVA_BYTE))
    finally arena.close()

object Bn254Native:
  /** `ABI` in native/crypto/src/lib.rs. */
  private val Abi = 1

  /** The library failed (a panic, or a code this side does not know). It is not a statement about the input: the caller
    * must run the JVM code, never reject.
    */
  final class NativeFault(code: Int) extends RuntimeException(s"fukuii-crypto returned $code")

  private def accepted(code: Int): Boolean =
    if code == 0 then true
    else if code >= 1 && code <= 4 then false
    else throw new NativeFault(code)

  /** Loads the library file for the rest of the process. `Left` says why it cannot be used. */
  def load(library: Path): Either[String, Bn254Native] =
    try
      val symbols = SymbolLookup.libraryLookup(library, Arena.global())
      val linker = Linker.nativeLinker()
      val address: AddressLayout = ValueLayout.ADDRESS
      val int = ValueLayout.JAVA_INT
      def function(name: String, descriptor: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(symbols.findOrThrow(name), descriptor)
      val abiHandle = function("fukuii_crypto_abi", FunctionDescriptor.of(int))
      val abi: Int = abiHandle.invokeExact()
      if abi != Abi then Left(s"$library has ABI $abi, expected $Abi")
      else
        val point = FunctionDescriptor.of(int, address, address)
        Right(
          new Bn254Native(
            function("fukuii_bn254_add", point),
            function("fukuii_bn254_mul", point),
            function("fukuii_bn254_pairing", FunctionDescriptor.of(int, address, ValueLayout.JAVA_LONG, address))
          )
        )
    catch
      case e @ (_: IllegalArgumentException | _: java.util.NoSuchElementException | _: LinkageError |
          _: IllegalCallerException) =>
        Left(s"$library did not load: $e")
