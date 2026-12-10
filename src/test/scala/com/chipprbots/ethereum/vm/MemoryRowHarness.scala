package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.Assembly.*
import com.chipprbots.ethereum.vm.MockWorldState.*

/** Spec 021 S4 (T083 to T086): the chains, contracts and frame runner the memory rows share (M06, M10, M11, M13, M14,
  * M15 and B1). Rows run whole frames, as the trace goldens do, so what they pin is what a caller, a receipt or a
  * tracer sees: the caller's MSIZE, its next expansion's gas, the bytes it returns, its logs and the gas it has left.
  *
  * ETC rows are `EtcForkMatrix` eras, a (config, header) pair each, never a builder alone (forge-5). The ETH rows are
  * `forBlock` on the shipped mainnet config at a block of each fork, and Sepolia at Amsterdam.
  */
// scalastyle:off magic.number
object MemoryRowHarness:
  import PinHarness.{Caller, Eoa, Owner, OwnerBalance}

  /** A chain and fork, with its config and a header in it. */
  final case class Chain(name: String, config: EvmConfig, header: BlockHeader):
    override def toString: String = name

  private def ethAt(name: String, block: BigInt, ts: Long = 0L): Chain =
    Chain(name, EvmConfig.forBlock(block, Timestamp(ts), PinHarness.ethMainnet), PinHarness.header(block, ts))

  lazy val EthFrontier: Chain = ethAt("ETH Frontier", 1_000_000)
  lazy val EthHomestead: Chain = ethAt("ETH Homestead", 2_000_000)
  lazy val EthTangerineWhistle: Chain = ethAt("ETH Tangerine Whistle", 2_500_000)
  lazy val EthByzantium: Chain = ethAt("ETH Byzantium", 5_000_000)
  lazy val EthBerlin: Chain = ethAt("ETH Berlin", 12_500_000)
  lazy val EthLondon: Chain = ethAt("ETH London", 13_000_000)
  lazy val EthShanghai: Chain =
    ethAt("ETH Shanghai", PinHarness.EthPostMergeBlock, PinHarness.ethTimestamp("shanghai"))
  lazy val EthCancun: Chain = ethAt("ETH Cancun", PinHarness.EthPostMergeBlock, PinHarness.ethTimestamp("cancun"))
  lazy val EthOsaka: Chain = ethAt("ETH Osaka", PinHarness.EthPostMergeBlock, PinHarness.ethTimestamp("osaka"))
  lazy val EthAmsterdam: Chain =
    val (config, header) = PinHarness.sepoliaAmsterdam
    Chain("ETH Amsterdam (Sepolia)", config, header)

  def etc(era: EtcForkMatrix.Era): Chain = Chain(era.toString, era.evmConfig, era.header)

  lazy val EtcFrontier: Chain = etc(EtcForkMatrix.Frontier)
  lazy val EtcHomestead: Chain = etc(EtcForkMatrix.Homestead)
  lazy val EtcPostEip150: Chain = etc(EtcForkMatrix.PostEip150)
  lazy val EtcAtlantis: Chain = etc(EtcForkMatrix.Atlantis)
  lazy val EtcMagneto: Chain = etc(EtcForkMatrix.Magneto)
  lazy val EtcMystique: Chain = etc(EtcForkMatrix.Mystique)
  lazy val EtcSpiral: Chain = etc(EtcForkMatrix.Spiral)
  lazy val EtcBastion: Chain = etc(EtcForkMatrix.BastionZero)

  /** The pre-Atlantis ETC eras (forge R1-b). */
  lazy val EtcPreAtlantis: Seq[Chain] = Seq(EtcFrontier, EtcHomestead, EtcPostEip150)

  // ── Contracts ────────────────────────────────────────────────────────────────────────────────────────────────────

  def pow2(n: Int): BigInt = BigInt(2).pow(n)
  def word(n: BigInt): ByteString = UInt256(n).bytes
  def hex(b: ByteString): String = Hex.toHexString(b.toArray)

  val Returner10: Address = Address(0xc010) // returns 10 bytes 0xa1..0xaa
  val Returner32: Address = Address(0xc020) // returns one word
  val Reverter32: Address = Address(0xc030) // reverts with one word
  val Thrower: Address = Address(0xc040) // writes memory, then INVALID (no REVERT)
  val GasReporter: Address = Address(0xc050) // returns the GAS its first opcode sees
  val Rewriter: Address = Address(0xc060) // returns its first input word, so an in/out overlap rewrites the input

  val Identity: Address = Address(4)

  val Returned10: ByteString = ByteString((0xa1 to 0xaa).map(_.toByte).toArray)
  val ReturnedWord: BigInt = pow2(255) + 0xbeef
  val RevertedWord: BigInt = pow2(255) + 0xdead

  private val returner10 =
    Assembly(PUSH10, Returned10, PUSH1, 0, MSTORE, PUSH1, 10, PUSH1, 22, RETURN)
  private val returner32 = Assembly(PUSH32, word(ReturnedWord), PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN)
  private val reverter32 = Assembly(PUSH32, word(RevertedWord), PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, REVERT)
  private val thrower = Assembly(PUSH1, 0xaa, PUSH1, 0, MSTORE, INVALID)
  private val gasReporter = Assembly(GAS, PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN)
  private val rewriter = Assembly(PUSH1, 0, CALLDATALOAD, NOT, PUSH1, 0, MSTORE, PUSH1, 32, PUSH1, 0, RETURN)

  /** Owner (with `code`), Caller, Eoa and the contracts above, each funded. */
  def world(code: ByteString): MockWorldState =
    PinHarness
      .world(code)
      .saveAccount(Returner10, Account.empty())
      .saveCode(Returner10, returner10.code)
      .saveAccount(Returner32, Account.empty())
      .saveCode(Returner32, returner32.code)
      .saveAccount(Reverter32, Account.empty())
      .saveCode(Reverter32, reverter32.code)
      .saveAccount(Thrower, Account.empty())
      .saveCode(Thrower, thrower.code)
      .saveAccount(GasReporter, Account.empty())
      .saveCode(GasReporter, gasReporter.code)
      .saveAccount(Rewriter, Account.empty())
      .saveCode(Rewriter, rewriter.code)

  // ── Code ─────────────────────────────────────────────────────────────────────────────────────────────────────────

  def program(parts: Seq[ByteCode]*): ByteString = Assembly(parts.flatten*).code

  /** PUSH4 of `n` (n < 2^32). */
  def push4(n: Long): Seq[ByteCode] =
    Seq[ByteCode](PUSH4, ByteString((n >>> 24).toByte, (n >>> 16).toByte, (n >>> 8).toByte, n.toByte))

  /** PUSH32 of `n` (any word). */
  def push32(n: BigInt): Seq[ByteCode] = Seq[ByteCode](PUSH32, word(n))

  /** `op(gas, target, [value,] inOffset, inSize, outOffset, outSize)`, operands pushed last-popped first. */
  def callOp(
      op: CallOp,
      target: Address,
      inOffset: Long,
      inSize: Long,
      outOffset: Long,
      outSize: Long,
      gas: BigInt = 0xffff,
      value: BigInt = 0
  ): Seq[ByteCode] =
    val withValue = if op == DELEGATECALL || op == STATICCALL then Seq.empty else push32(value)
    push4(outSize) ++ push4(outOffset) ++ push4(inSize) ++ push4(inOffset) ++ withValue ++
      Seq[ByteCode](PUSH20, target.bytes) ++ push32(gas) ++ Seq[ByteCode](op)

  /** Writes `bytes` from `offset` with MSTORE8s (no word stores, so the bytes past them stay unwritten). */
  def writeBytes(offset: Long, bytes: ByteString): Seq[ByteCode] =
    bytes.zipWithIndex.flatMap((b, i) => Seq[ByteCode](PUSH1, b.toInt & 0xff) ++ push4(offset + i) :+ MSTORE8)

  /** MSTORE of `value` at `offset`. */
  def mstore(offset: Long, value: BigInt): Seq[ByteCode] = push32(value) ++ push4(offset) :+ MSTORE

  /** The caller-visible end of a row (M10, M13): MSIZE stored past the memory (its own expansion, a next expansion
    * whose gas the result pins), then the whole memory returned. The return data is the memory with MSIZE in its last
    * word.
    */
  val dump: Seq[ByteCode] = Seq[ByteCode](MSIZE, MSIZE, MSTORE, MSIZE, PUSH1, 0, RETURN)

  // ── Running a frame ──────────────────────────────────────────────────────────────────────────────────────────────

  /** One top-level frame of `Owner` running `code`. */
  def runFrame(
      chain: Chain,
      code: ByteString,
      gas: BigInt = 1_000_000,
      input: ByteString = ByteString.empty,
      callDepth: Int = 0,
      tracer: Option[ExecutionTracer] = None,
      config: EvmConfig => EvmConfig = identity,
      worldOf: ByteString => MockWorldState = world,
      reservoir: BigInt = 0
  ): PR =
    val w = worldOf(code)
    val context: PC = ProgramContext(
      callerAddr = Caller,
      originAddr = Caller,
      recipientAddr = Some(Owner),
      gasPrice = UInt256.One,
      startGas = gas,
      inputData = input,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = true,
      blockHeader = chain.header,
      callDepth = callDepth,
      world = w,
      initialAddressesToDelete = Set(),
      evmConfig = config(chain.config),
      originalWorld = w,
      warmAddresses = Set.empty,
      warmStorage = Set.empty,
      stateGasReservoir = reservoir
    )
    tracer.foreach(_.onTxStart(Caller, Some(Owner), gas, 0, input))
    val result = new VM[MockWorldState, MockStorage](tracer).run(context)
    tracer.foreach(_.onTxEnd(gas - result.gasRemaining, result.returnData, result.error.map(_.toString)))
    result

  /** One line per row for a golden: the error, the gas left, and the return data (length, Keccak-256, first 96 bytes).
    */
  def line(name: String, result: PR): String =
    val rd = result.returnData
    (s"$name | error=${result.error.getOrElse("-")} | gasRemaining=${result.gasRemaining} | returnData=${rd.length} " +
      s"${hex(ByteString(kec256(rd.toArray))).take(16)} ${hex(rd.take(96))}").stripTrailing

  /** The MSIZE a [[dump]] reports: the last word of the return data. */
  def dumpedMsize(result: PR): BigInt = BigInt(1, result.returnData.takeRight(32).toArray)

  // ── Memory at the opcode level (migrated with the slice, like PinHarness.memoryOf) ───────────────────────────────

  /** The first `n` bytes of `m`, read without changing it. */
  def bytesOf(m: Memory, n: Int): ByteString = m.copyOut(0, n)

  /** A memory holding `bytes` from offset 0. */
  def memoryOf(bytes: ByteString): Memory = MemoryTestOps.memoryOf(bytes)

  val OwnerFunds: UInt256 = OwnerBalance
  val Funded: Address = Eoa
