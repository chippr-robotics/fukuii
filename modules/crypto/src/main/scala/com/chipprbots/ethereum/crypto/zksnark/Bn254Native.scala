package com.chipprbots.ethereum.crypto.zksnark

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

import scala.util.control.NonFatal

import com.chipprbots.ethereum.crypto.NativeCrypto

/** BN254 (EIP-196, EIP-197) on arkworks, in fukuii's native library ([[NativeCrypto]], B-872). [[Bn254Backend]] decides
  * whether the precompiles use it. A call throws `NativeCrypto.Fault` when the library failed, which says nothing about
  * the input.
  *
  * The calls are ordinary downcalls on off-heap copies. `Linker.Option.critical` would avoid the copy, but such a call
  * holds off every safepoint while it runs, and one pairing takes milliseconds.
  */
final class Bn254Native private (add: MethodHandle, mul: MethodHandle, pairing: MethodHandle):

  /** ecAdd on exactly 128 bytes: x and y of the sum, or `None` when the precompile must reject the input. */
  def ecAdd(input: Array[Byte]): Option[Array[Byte]] = pointOperation("fukuii_bn254_add", add, input, 128)

  /** ecMul on exactly 96 bytes. */
  def ecMul(input: Array[Byte]): Option[Array[Byte]] = pointOperation("fukuii_bn254_mul", mul, input, 96)

  /** The pairing check on any input: whether it holds, or `None` when the precompile must reject the input. */
  def ecPairing(input: Array[Byte]): Option[Boolean] =
    val arena = Arena.ofConfined()
    try
      val in = arena.allocate(math.max(input.length, 1).toLong)
      MemorySegment.copy(input, 0, in, ValueLayout.JAVA_BYTE, 0L, input.length)
      val out = arena.allocate(1L)
      val code: Int = pairing.invokeExact(in, input.length.toLong, out)
      Option.when(Bn254Native.accepted("fukuii_bn254_pairing", code)) {
        out.get(ValueLayout.JAVA_BYTE, 0L) match
          case 0     => false
          case 1     => true
          case other => throw new NativeCrypto.Fault("fukuii_bn254_pairing's result", other)
      }
    finally arena.close()

  private def pointOperation(
      name: String,
      call: MethodHandle,
      input: Array[Byte],
      length: Int
  ): Option[Array[Byte]] =
    // the library is told no length for these two, so it is checked here
    require(input.length == length, s"$name: input of ${input.length} bytes, expected $length")
    val arena = Arena.ofConfined()
    try
      val in = arena.allocate(length.toLong)
      MemorySegment.copy(input, 0, in, ValueLayout.JAVA_BYTE, 0L, length)
      val out = arena.allocate(64L)
      val code: Int = call.invokeExact(in, out)
      Option.when(Bn254Native.accepted(name, code))(out.toArray(ValueLayout.JAVA_BYTE))
    finally arena.close()

object Bn254Native:

  /** 1 to 4 are the library's reasons to reject an input (`Error` in native/crypto/src/bn254.rs). Any other code is a
    * failure of the library: the caller must run the JVM code, never reject.
    */
  private[zksnark] def accepted(function: String, code: Int): Boolean =
    if code == 0 then true
    else if code >= 1 && code <= 4 then false
    else throw new NativeCrypto.Fault(function, code)

  /** The library's BN254 functions, looked up once. `Left` says why they cannot be called. */
  lazy val library: Either[String, Bn254Native] =
    NativeCrypto.library.flatMap { symbols =>
      val (int, address) = (ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
      val point = FunctionDescriptor.of(int, address, address)
      try
        Right(
          new Bn254Native(
            NativeCrypto.function(symbols, "fukuii_bn254_add", point),
            NativeCrypto.function(symbols, "fukuii_bn254_mul", point),
            NativeCrypto.function(
              symbols,
              "fukuii_bn254_pairing",
              FunctionDescriptor.of(int, address, ValueLayout.JAVA_LONG, address)
            )
          )
        )
      catch case e @ (NonFatal(_) | (_: LinkageError)) => Left(s"the native library has no BN254: $e")
    }
