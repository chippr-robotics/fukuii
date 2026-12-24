package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.data.EitherT
import cats.effect.IO

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.jsonrpc.FrameRequest.Proof
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.ledger.FrameGasEstimator
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.transactions.TxTypeGate
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.EvmConfig

/** Where [[FrameTxFill]] runs frames: the state of the block it fills against. */
trait FrameGas:
  /** [[FrameGasEstimator.estimate]] at `head`. */
  def frameGas(request: FrameGasEstimator.Request, head: BlockHeader): IO[Either[JsonRpcError, FrameTransaction]]

  /** [[FrameGasEstimator.check]] at `head`. */
  def frameCheck(tx: FrameTransaction, awaited: Set[Int], head: BlockHeader): IO[Either[JsonRpcError, Unit]]

/** eth_fillTransaction for an EIP-8141 frame transaction (execution-apis PR-907 @ a268a205; spec 039): the unsigned
  * transaction with `chainId`, `nonce`, `maxPriorityFeePerGas`, every frame's gas limits and `maxFee` filled in.
  *
  * The node holds no key for one and signs none: the caller proves the claims of its proof frames over the filled
  * transaction's signature hash. That hash covers every field and each proof's length, so nothing may be filled once a
  * proof is made: a request that carries one must be complete.
  *
  * `maxFee` defaults to what `max_gas` costs at twice the head's base fee plus the tip, and twice the head's blob base
  * fee for its blobs: the headroom [[TxDefaults]] gives the per-gas caps of the other types. `max_gas` counts the
  * proofs still to come.
  */
object FrameTxFill:

  def apply(args: TxArgs, env: TxDefaults.Env, gas: FrameGas): IO[Either[JsonRpcError, FrameTransaction]] =
    given BlockchainConfig = env.config
    (for
      prepared <- EitherT.fromEither[IO](prepare(args, env))
      nonce <- args.nonce match
        case Some(n) => EitherT.rightT[IO, JsonRpcError](n)
        case None    => EitherT.liftF[IO, JsonRpcError, BigInt](env.poolNonce(prepared.tx.sender))
      tip = args.maxPriorityFeePerGas.getOrElse(env.suggestGasTipCap())
      request = prepared.copy(tx = prepared.tx.copy(nonce = nonce, maxPriorityFeePerGas = tip))
      _ <- EitherT.fromEither[IO](staticCheck(request.tx, env.head))
      filled <- EitherT(
        if request.omitted.exists(_.any) then findLimits(request, args.maxFee, env, gas)
        else IO(withMaxFee(request.tx, args.maxFee, env.head))
      )
    // each proof frame's data as the request has it: the placeholder bytes were the node's own
    yield filled.copy(frames =
      filled.frames.zip(args.frames.getOrElse(Nil)).map((f, r) => f.copy(data = r.data))
    )).value

  /** `request` with its limits found and its budget set, run once at the head's fees. The limits are looked for at no
    * price first. Frames can read the fees (GASPRICE, BASEFEE, TXPARAM), so if that finds none, or ones that fail at
    * the head's fees, they are looked for once more at those; the first error is the one to report.
    */
  private def findLimits(
      request: FrameGasEstimator.Request,
      maxFee: Option[BigInt],
      env: TxDefaults.Env,
      gas: FrameGas
  )(using
      BlockchainConfig
  ): IO[Either[JsonRpcError, FrameTransaction]] =
    def attempt(r: FrameGasEstimator.Request): EitherT[IO, JsonRpcError, FrameTransaction] =
      for
        limited <- EitherT(gas.frameGas(r, env.head))
        filled <- EitherT.fromEither[IO](withMaxFee(limited, maxFee, env.head))
        _ <- EitherT(gas.frameCheck(filled, r.awaited, env.head))
      yield filled
    val budget = maxFee.getOrElse(FrameTransaction.MaxFeeValue)
    val priced = request.copy(tx = request.tx.copy(maxFee = budget), priced = true)
    attempt(request).value.flatMap {
      case Left(error) if error.code != InvalidParams().code =>
        attempt(priced).value.map(_.left.map(_ => error))
      case answer => IO.pure(answer)
    }

  private def withMaxFee(tx: FrameTransaction, requested: Option[BigInt], head: BlockHeader)(using
      BlockchainConfig
  ): Either[JsonRpcError, FrameTransaction] =
    val filled = tx.copy(maxFee = requested.getOrElse(defaultMaxFee(tx, head)))
    staticCheck(filled, head).map(_ => filled)

  /** The request as the estimator takes it, once its shape, its fork and its chain are right. */
  private def prepare(args: TxArgs, env: TxDefaults.Env)(using
      config: BlockchainConfig
  ): Either[JsonRpcError, FrameGasEstimator.Request] =
    val frames = args.frames.getOrElse(Nil).toVector
    for
      _ <- args.validateFrames.left.map(_.toJsonRpcError)
      sender <- args.from.toRight(InvalidParams("""missing "from" in frame transaction"""))
      _ <- args.chainId match
        case Some(have) if have.value != config.chainId.value =>
          Left(TxArgsError.ChainIdMismatch(have.value, config.chainId.value).toJsonRpcError)
        case _ => Right(())
      proofs <- proofsOf(frames, sender)
      _ <- Either.cond(
        !proofs.exists((_, p) => p == Proof.Present) || isComplete(args, frames),
        (),
        InvalidParams(
          "a frame transaction that carries a proof must have its chainId, nonce, maxFee, maxPriorityFeePerGas and " +
            "every frame's executionGas and stateGas: the proof's signature hash covers them"
        )
      )
      awaited = proofs.collect { case (i, Proof.Awaited(missing)) => i -> missing }.toMap
      tx = FrameTransaction(
        chainId = config.chainId.value,
        nonceKeys = Vector.empty,
        nonce = 0,
        sender = sender,
        frames = frames.zipWithIndex.map { (r, i) =>
          val f = r.toFrame
          awaited.get(i).fold(f)(missing => f.copy(data = f.data ++ ByteString(new Array[Byte](missing))))
        },
        maxFee = args.maxFee.getOrElse(0),
        maxPriorityFeePerGas = 0,
        blobVersionedHashes = args.blobVersionedHashes.getOrElse(Nil)
      )
      _ <- TxTypeGate
        .inactiveFork(tx, ForkPoint.admission(env.head))
        .map(fork =>
          JsonRpcError.LogicError(TxAdmission.Rejection.TypeNotSupported(FrameTransaction.Type, fork).message)
        )
        .toLeft(())
    yield FrameGasEstimator.Request(tx, frames.map(_.omitted), awaited.keySet)

  private def proofsOf(frames: Vector[FrameRequest], sender: Address): Either[JsonRpcError, Vector[(Int, Proof)]] =
    val judged = frames.zipWithIndex.collect { case (f, i) if f.isProof => (i, f.proof(sender)) }
    judged.collectFirst { case (i, Left(why)) => InvalidParams(s"invalid frame transaction: frame $i: $why") } match
      case Some(error) => Left(error)
      case None        => Right(judged.collect { case (i, Right(p)) => (i, p) })

  private def isComplete(args: TxArgs, frames: Vector[FrameRequest]): Boolean =
    args.chainId.isDefined && args.nonce.isDefined && args.maxFee.isDefined && args.maxPriorityFeePerGas.isDefined &&
      frames.forall(!_.omitted.any)

  private def staticCheck(tx: FrameTransaction, head: BlockHeader)(using
      config: BlockchainConfig
  ): Either[JsonRpcError, Unit] =
    val evm = EvmConfig.forBlock(head.number.value, head.unixTimestamp, config)
    FrameTransaction
      .staticViolation(tx, evm.eip7906Enabled)
      .map(why => InvalidParams(s"invalid frame transaction: $why"))
      .toLeft(())

  private def defaultMaxFee(tx: FrameTransaction, head: BlockHeader)(using config: BlockchainConfig): BigInt =
    val baseFee = ForkPoint.admissionBaseFee(head).getOrElse(BigInt(0))
    val blobBaseFee =
      BlobGasUtils.getBlobGasPrice(head.excessBlobGas.getOrElse(BigInt(0)), head.unixTimestamp, config)
    (FrameTransaction.maxGas(tx) * (baseFee * 2 + tx.maxPriorityFeePerGas) +
      FrameTransaction.blobGas(tx) * blobBaseFee * 2).min(FrameTransaction.MaxFeeValue)
