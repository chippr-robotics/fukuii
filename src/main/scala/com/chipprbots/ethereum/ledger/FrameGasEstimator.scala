package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.CallTxBuilder
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ExecutionTracer
import com.chipprbots.ethereum.vm.PrecompiledContracts
import com.chipprbots.ethereum.vm.ProtocolVerifiers
import com.chipprbots.ethereum.vm.VM

/** The gas limits of a frame transaction that is not signed yet (eth_fillTransaction, execution-apis PR-907
  * `FrameRequest`: "optional gas limits determined by the node when omitted"; spec 039).
  *
  * The frames run through the frame loop block import runs (`FrameTxExecutor.dryRun`), on scratch worlds, with the
  * proof frames that wait for their proof taken as proven. The omitted limits are resolved in frame order: with every
  * earlier limit settled, frame `k` runs last with as much gas as the caps allow, and each limit it omitted is lowered
  * to the least that still succeeds. A frame whose limits are resolved must succeed.
  *
  * The probes run at a zero base fee and tip, as eth_estimateGas does for a call that names no price: the fee budget is
  * not known until the gas is, and what the payer holds must not decide the gas. [[check]] then runs the finished
  * transaction at the block's own fees. Frames can read the fees, so where that fails the caller asks again with
  * [[Request.priced]].
  */
object FrameGasEstimator:

  /** The most probes one estimate makes: go-ethereum has none for frames; Reth's `MAX_FRAME_GAS_PROBES`. */
  val MaxProbes: Int = 512

  /** The most gas the probes of one estimate run, all together. */
  val MaxProbedGas: BigInt = 250_000_000

  /** Which limits of one frame the request omitted (they are 0 in the transaction). */
  final case class Omitted(execution: Boolean, state: Boolean):
    def any: Boolean = execution || state

  /** @param tx
    *   the transaction with every omitted limit 0 and every absent protocol-verifier proof filled up to its length with
    *   zero bytes: the signature hash and the intrinsic gas depend on the proof's length, not its bytes
    * @param omitted
    *   one entry per frame
    * @param awaited
    *   the proof frames whose proof is a placeholder
    * @param priced
    *   whether the probes run at the transaction's own fees and the block's base fee, not for free
    */
  final case class Request(
      tx: FrameTransaction,
      omitted: Vector[Omitted],
      awaited: Set[Int],
      priced: Boolean = false
  )

  enum Failure:
    /** The request cannot be a valid transaction. */
    case Invalid(reason: String)

    /** Frame `index`, whose gas was asked for, reverts whatever its gas. */
    case Reverted(index: Int, data: ByteString)

    /** The frames do not succeed within the caps, or make the transaction invalid. */
    case Failed(reason: String)

  import Failure.*

  /** How the last frame of a run ended, as the frame loop tells an observer. */
  final private class LastFrame extends ExecutionTracer:
    var index: Int = -1
    var error: Option[String] = None
    var output: ByteString = ByteString.empty
    var gasSpent: BigInt = 0
    override def onFrameEnd(
        i: Int,
        gasUsed: BigInt,
        out: ByteString,
        err: Option[String],
        enteredEvm: Boolean
    ): Unit =
      gasSpent += gasUsed
      // the first failure is the one that matters: an unrolled batch reports its skipped frames after it
      if error.isEmpty then
        index = i
        error = err
        output = out
    override def getResult: org.json4s.JValue = org.json4s.JNothing

  private val RevertedText = "execution reverted"

  private def run(
      tx: FrameTransaction,
      header: BlockHeader,
      world: InMemoryWorldStateProxy,
      end: Int,
      awaited: Set[Int]
  )(using BlockchainConfig): (Either[Failure, FrameTxExecutor.DryRun], BigInt) =
    val last = new LastFrame
    val vm: VMImpl = new VM[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](None)
    val outcome = FrameTxExecutor.dryRun(vm, tx, header, world, end, awaited, last)
    val answer = outcome match
      case Right(r) =>
        last.error match
          case None                 => Right(r)
          case Some(`RevertedText`) => Left(Reverted(last.index, last.output))
          case Some(why)            => Left(Failed(s"frame ${last.index}: $why"))
      // a VERIFY frame that reverted with a reason: a paymaster says why it does not pay
      case Left(_) if last.error.contains(RevertedText) && last.output.nonEmpty =>
        Left(Reverted(last.index, last.output))
      case Left(why) => Left(Failed(why))
    // a proof frame that does not hold is not reported as ended: count its limit
    val spent = if outcome.isLeft then last.gasSpent + tx.frames(end).executionLimit else last.gasSpent
    (answer, spent)

  /** A placeholder proof can only be taken as proven where a proof could ever hold: a contract verifier has code of its
    * own (an empty account, a delegation and a precompile fail every proof frame, `FrameTxExecutor`).
    */
  private def awaitedViolation(request: Request, header: BlockHeader, world: InMemoryWorldStateProxy)(using
      cfg: BlockchainConfig
  ): Option[String] =
    val config = EvmConfig.forBlock(header.number.value, header.unixTimestamp, cfg)
    val warmAccess = config.feeSchedule.G_warm_storage_read
    val precompiles = PrecompiledContracts.getContracts(config, header).keySet
    request.awaited.toSeq.sorted.iterator
      .flatMap { i =>
        val f = request.tx.frames(i)
        val target = f.resolvedTarget(request.tx.sender)
        ProtocolVerifiers.forAddress(target) match
          case Some(v) =>
            val needed = warmAccess + v.gasCost
            Option.when(!request.omitted(i).execution && f.executionLimit < needed)(
              s"frame $i: executionGas ${f.executionLimit} does not cover the verifier's $needed"
            )
          case None =>
            val code = world.getCode(target)
            val entry = config.feeSchedule.G_cold_account_access
            if precompiles.contains(target) || code.isEmpty || config.isDelegationIndicator(code) then
              Some(s"frame $i: the verifier $target has no code of its own")
            else
              Option.when(!request.omitted(i).execution && f.executionLimit < entry)(
                s"frame $i: executionGas ${f.executionLimit} does not cover the $entry to call the verifier"
              )
      }
      .nextOption()

  /** `request.tx` with every omitted limit resolved at `header`.
    *
    * @param block
    *   the header of the block to run in
    * @param world
    *   a fresh scratch world over the block's state, for each run
    * @param gasCap
    *   the RPC gas cap (`network.rpc.gas-cap`), 0 for none: the most `max_gas` the filled transaction may have
    */
  def estimate(request: Request, block: BlockHeader, world: () => InMemoryWorldStateProxy, gasCap: BigInt)(using
      cfg: BlockchainConfig
  ): Either[Failure, FrameTransaction] =
    val header = if request.priced then block else CallTxBuilder.withBaseFee(block, BigInt(0))
    val config = EvmConfig.forBlock(header.number.value, header.unixTimestamp, cfg)
    val warmAccess = config.feeSchedule.G_warm_storage_read
    val blockLimit = header.gasLimit.value
    // a priced probe never asks for more gas than its budget buys at the full tip, so GASPRICE is what a block gives
    val affordable =
      val perGas = header.baseFee.getOrElse(BigInt(0)) + request.tx.maxPriorityFeePerGas
      val blobs = FrameTransaction.blobGas(request.tx) * FrameTxExecutor.blobBaseFeeAt(header)
      Option.when(request.priced && perGas > 0)((request.tx.maxFee - blobs).max(0) / perGas)
    val totalCap =
      (List(FrameTransaction.TxMaxTotalGasLimit) ++ Option.when(gasCap > 0)(gasCap) ++ affordable).min
    val executionCap = blockLimit.min(FrameTransaction.TxMaxGasLimit)
    var probes = 0
    var probedGas = BigInt(0)
    // what frame `k` may use of what is left: an equal share for it and each later frame that omitted a limit
    var probesAllowed = 0
    var gasAllowed = BigInt(0)
    def allow(k: Int): Unit =
      val remaining = request.omitted.drop(k).count(_.any).max(1)
      probesAllowed = probes + (MaxProbes - probes) / remaining
      gasAllowed = probedGas + (MaxProbedGas - probedGas) / remaining
    def exhausted: Boolean = probes >= probesAllowed || probedGas >= gasAllowed

    def probe(tx: FrameTransaction, k: Int): Either[Failure, FrameReceipt] =
      probes += 1
      val (outcome, spent) = run(
        // the budget is not known yet; it must not be what stops a free probe
        if request.priced then tx else tx.copy(maxFee = FrameTransaction.MaxFeeValue, maxPriorityFeePerGas = 0),
        header,
        world(),
        k,
        request.awaited
      )
      probedGas += spent
      outcome.map(_.receipts(k))

    def withLimits(tx: FrameTransaction, k: Int, execution: BigInt, state: BigInt): FrameTransaction =
      tx.copy(frames = tx.frames.updated(k, tx.frames(k).copy(executionLimit = execution, stateLimit = state)))

    /** The least value in `[low, high]` that `succeeds`, `high` being known to; the least one found when frame's share
      * of the work is spent.
      */
    def least(low: BigInt, high: BigInt)(succeeds: BigInt => Boolean): BigInt =
      @tailrec def bisect(failing: BigInt, passing: BigInt): BigInt =
        if passing - failing <= 1 || exhausted then passing
        else
          val middle = (failing + passing) / 2
          if succeeds(middle) then bisect(failing, middle) else bisect(middle, passing)
      if low >= high || exhausted then high
      else if succeeds(low) then low
      else
        // a little more than what was used covers the gas a call must hold back (EIP-150) and the SSTORE stipend
        val near = low * 64 / 63 + 2300
        if near >= high || exhausted then bisect(low, high)
        else if succeeds(near) then bisect(low, near)
        else bisect(near, high)

    def resolve(tx: FrameTransaction, k: Int): Either[Failure, FrameTransaction] =
      val f = tx.frames(k)
      val omitted = request.omitted(k)
      if !omitted.any then Right(tx)
      else if request.awaited(k) then
        ProtocolVerifiers.forAddress(f.resolvedTarget(tx.sender)) match
          case Some(v) => Right(withLimits(tx, k, warmAccess + v.gasCost, 0))
          case None =>
            Left(
              Invalid(
                s"frame $k: executionGas is required: a contract verifier's gas cannot be found without its proof"
              )
            )
      else
        val intrinsic = FrameTransaction.intrinsicGas(tx)
        val execution = FrameTransaction.totalExecutionLimit(tx)
        val state = FrameTransaction.totalStateLimit(tx)
        val high =
          if omitted.execution then executionCap.min(totalCap - state) - intrinsic - execution else f.executionLimit
        val stateHigh =
          if omitted.state then blockLimit.min(totalCap - intrinsic - execution) - state else f.stateLimit
        if high < 0 || stateHigh < 0 then Left(Failed(s"frame $k: the transaction exceeds the gas cap"))
        else if probes >= MaxProbes || probedGas >= MaxProbedGas then
          Left(Failed(s"frame $k: gas estimation exceeded its bounds"))
        else
          allow(k)
          probe(withLimits(tx, k, high, stateHigh), k).map { used =>
            // a proof frame is charged its whole limit, so its receipt says nothing about what it used
            val floor = if f.isProof then BigInt(0) else used.executionGasUsed
            // A frame can succeed while a call inside it, short of gas, fails unseen. The limit must leave what the
            // frame did as it was: as much state, as many logs.
            def same(outcome: Either[Failure, FrameReceipt]): Boolean =
              outcome.exists(r => r.stateGasUsed == used.stateGasUsed && r.logs.size == used.logs.size)
            val settled =
              if !omitted.execution then high
              else least(floor, high)(v => same(probe(withLimits(tx, k, v, stateHigh), k)))
            val settledState =
              if !omitted.state then stateHigh
              else least(used.stateGasUsed.max(0), stateHigh)(v => same(probe(withLimits(tx, k, settled, v), k)))
            withLimits(tx, k, settled, settledState)
          }

    if !request.omitted.exists(_.any) then Right(request.tx)
    else
      awaitedViolation(request, header, world()) match
        case Some(why) => Left(Invalid(why))
        case None =>
          request.tx.frames.indices
            .foldLeft[Either[Failure, FrameTransaction]](Right(request.tx))((acc, k) => acc.flatMap(resolve(_, k)))
            .flatMap { filled =>
              val total = FrameTransaction.maxGas(filled)
              if total > totalCap then Left(Failed(s"the transaction's gas $total exceeds the gas cap $totalCap"))
              else Right(filled)
            }

  /** Whether `tx`, its limits and fees complete, runs at `header` as a block would run it once its awaited proofs are
    * in: it fits the block and its fee budget, every frame succeeds, and one approves payment. The probes of
    * [[estimate]] cannot see what depends on the fees, on a payer's balance, or on the limits of later frames.
    */
  def check(tx: FrameTransaction, awaited: Set[Int], header: BlockHeader, world: InMemoryWorldStateProxy)(using
      BlockchainConfig
  ): Either[Failure, Unit] =
    val required =
      FrameTransaction.requiredMaxFee(tx, header.baseFee.getOrElse(0), FrameTxExecutor.blobBaseFeeAt(header))
    if tx.maxFee < required then Left(Invalid(s"maxFee ${tx.maxFee} is below the $required the transaction requires"))
    else
      StdSignedTransactionValidator.frameBlockGasCapacityError(tx, header.gasLimit.value, 0, 0) match
        case Some(error) => Left(Failed(error.toString))
        case None =>
          run(tx, header, world, tx.frames.size - 1, awaited)._1.flatMap { r =>
            Either.cond(r.payer.isDefined, (), Failed("no frame approved payment"))
          }
