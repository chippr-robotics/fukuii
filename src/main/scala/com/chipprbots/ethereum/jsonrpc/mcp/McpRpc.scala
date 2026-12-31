package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.actor.typed
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.concurrent.duration.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.SetCodeAuthorization
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.jsonrpc.DebugTracingService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.EthFilterService
import com.chipprbots.ethereum.jsonrpc.EthFilterService.*
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.jsonrpc.EthTxService
import com.chipprbots.ethereum.jsonrpc.EthTxService.GetGasPriceRequest
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ReplayClock
import com.chipprbots.ethereum.jsonrpc.RoleMethodPolicy
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.jsonrpc.TxFailure
import com.chipprbots.ethereum.ledger.AuthorizationReplay
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.Role
import com.chipprbots.ethereum.vm.CodeStoreOutOfGas
import com.chipprbots.ethereum.vm.RevertOccurs

/** Why a message call has no result. The methods answer the last two with one JSON-RPC code; here they are apart, so
  * that no text decides what an agent is told to do.
  */
enum CallFailure:
  /** It ran, and the contract refused it with this. */
  case Reverted(data: ByteString)

  /** It ran and failed otherwise, in the node's own words. */
  case Failed(why: String)

  /** It was not run: the message or its block would not do, or the node could not. */
  case NotRun(error: JsonRpcError)

object CallFailure:
  def of(outcome: StxLedger.CallOutcome): Either[CallFailure, ByteString] =
    val result = outcome.txResult
    result.vmError match
      case Some(RevertOccurs)                   => Left(Reverted(result.vmReturnData))
      case Some(error)                          => Left(Failed(CallErrors.vmErrorMessage(error)))
      case None if outcome.codeDepositShortfall => Left(Failed(CallErrors.vmErrorMessage(CodeStoreOutOfGas)))
      case None                                 => Right(result.vmReturnData)

  /** A limit on gas that would not do counts as a message not run, be it for too little to start with or at the end:
    * the estimator has one answer for both.
    */
  def of(failure: StxLedger.CallEstimateFailure): CallFailure = failure match
    case StxLedger.CallEstimateFailure.Reverted(data) => Reverted(data)
    case StxLedger.CallEstimateFailure.Failed(error)  => Failed(CallErrors.vmErrorMessage(error))
    case StxLedger.CallEstimateFailure.PreCheck(why)  => NotRun(JsonRpcError.LogicError(why))

/** The JSON-RPC methods the MCP tools answer from (B-1260): the pool, fees, logs and message calls. */
trait McpRpc:
  /** Why this node does not serve `method`, if it does not: a follower has no pool, a simulator no store. */
  def refusal(method: String): Option[JsonRpcError]

  /** The pool's transactions. Fails where the pool does not answer: that is not an empty pool. */
  def pool: IO[Seq[PendingTransaction]]
  def gasPrice: ServiceResponse[BigInt]
  def priorityFee: ServiceResponse[BigInt]

  /** The next block's base fee, 0 where the chain has none. */
  def nextBaseFee: ServiceResponse[BigInt]
  def blobBaseFee: ServiceResponse[BigInt]
  def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse]
  def logs(filter: Filter): ServiceResponse[Seq[TxLog]]
  def call(request: CallRequest): IO[Either[CallFailure, ByteString]]
  def estimateGas(request: CallRequest): IO[Either[CallFailure, BigInt]]

  /** What a mined transaction that failed failed of, found by running it again: one at a time, and for a bounded time.
    */
  def failureOf(txHash: ByteString): ServiceResponse[TxFailure]

  /** What token contracts say of themselves in the state of block `block`, where that is to be had quickly: a few of
    * `tokens` at most, each beside whether its decimals are wanted. What is not known is left out; never fails.
    */
  def tokenFacts(tokens: Vector[(Address, Boolean)], block: ByteString): IO[Map[Address, TokenFacts]]

  /** Who signed an EIP-7702 authorization; None where the signature or the chain does not count. */
  def authority(authorization: SetCodeAuthorization): Option[Address]

  /** What the authorizations of a mined transaction did, found by running it again as [[failureOf]] does, but for less
    * time, `within`: a transaction that failed takes both, which share [[McpRpc.ReplayDeadline]].
    */
  def authorizationsOf(txHash: ByteString, within: FiniteDuration): ServiceResponse[Vector[AuthorizationReplay.Seen]]

  /** The code of a hash; None where this node does not hold it. */
  def codeOf(hash: ByteString): Option[ByteString]

  /** The words at `slots` of `address`, in the state of `header`'s block; None where that cannot be read. */
  def storageAt(header: BlockHeader, address: Address, slots: Seq[BigInt]): Option[Seq[ByteString]]

object McpRpc:

  /** For a server that is given none: every method is refused. */
  object Off extends McpRpc:
    private val error = JsonRpcError.LogicError("this node does not serve it")
    private val refused = IO.pure(Left(error))
    def refusal(method: String): Option[JsonRpcError] = Some(error)
    def pool: IO[Seq[PendingTransaction]] = IO.raiseError(new McpToolError(McpErrorCode.NotServed, error.message))
    def gasPrice: ServiceResponse[BigInt] = refused
    def priorityFee: ServiceResponse[BigInt] = refused
    def nextBaseFee: ServiceResponse[BigInt] = refused
    def blobBaseFee: ServiceResponse[BigInt] = refused
    def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] = refused
    def logs(filter: Filter): ServiceResponse[Seq[TxLog]] = refused
    def call(request: CallRequest): IO[Either[CallFailure, ByteString]] = IO.pure(Left(CallFailure.NotRun(error)))
    def estimateGas(request: CallRequest): IO[Either[CallFailure, BigInt]] = IO.pure(Left(CallFailure.NotRun(error)))
    def failureOf(txHash: ByteString): ServiceResponse[TxFailure] = refused
    def tokenFacts(tokens: Vector[(Address, Boolean)], block: ByteString): IO[Map[Address, TokenFacts]] =
      IO.pure(Map.empty)
    def authority(authorization: SetCodeAuthorization): Option[Address] = None
    def authorizationsOf(
        txHash: ByteString,
        within: FiniteDuration
    ): ServiceResponse[Vector[AuthorizationReplay.Seen]] =
      refused
    def codeOf(hash: ByteString): Option[ByteString] = None
    def storageAt(header: BlockHeader, address: Address, slots: Seq[BigInt]): Option[Seq[ByteString]] = None

  /** How long a lookup of a failure may take, from when it was asked for. */
  val ReplayDeadline: FiniteDuration = 10.seconds

  /** How much longer its caller waits for the replay to stop itself: so the answer that it gave up comes when the next
    * lookup can start. Both together are within [[RpcReads.Deadline]].
    */
  private val ReplayGrace: FiniteDuration = 1.second

  /** How long a lookup of what authorizations did may take, at most. */
  val AuthorizationsDeadline: FiniteDuration = 4.seconds

  /** The node's own services, each used first when a tool asks for it. */
  final class Node(
      role: Role,
      poolManager: => typed.ActorRef[PendingTransactionsManager.Command],
      info: => EthInfoService,
      txs: => EthTxService,
      blocks: => EthBlocksService,
      filters: => EthFilterService,
      tracing: => DebugTracingService,
      ledger: => StxLedger,
      replayClock: () => ReplayClock = () => new ReplayClock(ReplayDeadline),
      authorizationsClock: FiniteDuration => ReplayClock = new ReplayClock(_)
  )(using scheduler: typed.Scheduler, timeout: Timeout)
      extends McpRpc:

    def refusal(method: String): Option[JsonRpcError] =
      Option.unless(RoleMethodPolicy.servedBy(role, method))(JsonRpcError.NotServedByRole(role, method))

    def pool: IO[Seq[PendingTransaction]] =
      // not TransactionPicker, which answers an empty pool where this one does not answer
      McpNodeReads.unanswered("transaction pool")(
        poolManager
          .askForTyped[PendingTransactionsManager.PendingTransactionsResponse](
            PendingTransactionsManager.GetPendingTransactionsReq(_)
          )
          .map(_.pendingTransactions)
      )

    def gasPrice: ServiceResponse[BigInt] = txs.getGetGasPrice(GetGasPriceRequest()).map(_.map(_.price))
    def priorityFee: ServiceResponse[BigInt] =
      blocks.maxPriorityFeePerGas(MaxPriorityFeePerGasRequest()).map(_.map(_.maxPriorityFeePerGas))
    def nextBaseFee: ServiceResponse[BigInt] = blocks.baseFee(BaseFeeRequest()).map(_.map(_.baseFee))
    def blobBaseFee: ServiceResponse[BigInt] = blocks.blobBaseFee(BlobBaseFeeRequest()).map(_.map(_.blobBaseFee))
    def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] = blocks.feeHistory(request)
    def logs(filter: Filter): ServiceResponse[Seq[TxLog]] =
      filters.getLogs(GetLogsRequest(filter)).map(_.map(_.filterLogs.logs))
    // run again on a fresh state where the state moved under them, as eth_call and eth_estimateGas are
    def call(request: CallRequest): IO[Either[CallFailure, ByteString]] =
      StateRead.request(info.callOutcome(request)).map(_.left.map(CallFailure.NotRun(_)).flatMap(CallFailure.of))
    def estimateGas(request: CallRequest): IO[Either[CallFailure, BigInt]] =
      StateRead
        .request(info.estimateOutcome(request))
        .map(_.left.map(CallFailure.NotRun(_)).flatMap(_.left.map(CallFailure.of)))

    private val tokens = new TokenReader(call)
    def tokenFacts(asked: Vector[(Address, Boolean)], block: ByteString): IO[Map[Address, TokenFacts]] =
      if refusal("eth_call").isDefined then IO.pure(Map.empty) else tokens.read(asked, block)

    private val replays = new OneAtATime(
      busy = "another transaction is being run again: ask once more in a few seconds",
      gaveUp = TxFailure.GaveUp,
      deadline = ReplayDeadline + ReplayGrace
    )
    def failureOf(txHash: ByteString): ServiceResponse[TxFailure] =
      refusal("debug_traceTransaction") match
        case Some(error) => IO.pure(Left(error))
        case None        =>
          // one clock for the whole lookup: the wait for a reading permit and every retry are on it
          replays.run(IO(replayClock()).flatMap(clock => StateRead.request(IO.defer(tracing.failureOf(txHash, clock)))))
    def authority(authorization: SetCodeAuthorization): Option[Address] = ledger.recoverAuthority(authorization)
    def authorizationsOf(
        txHash: ByteString,
        within: FiniteDuration
    ): ServiceResponse[Vector[AuthorizationReplay.Seen]] =
      refusal("debug_traceTransaction") match
        case Some(error) => IO.pure(Left(error))
        case None =>
          replays.run(
            IO(authorizationsClock(within))
              .flatMap(clock => StateRead.request(IO.defer(tracing.authorizationsOf(txHash, clock)))),
            within + ReplayGrace
          )
    def codeOf(hash: ByteString): Option[ByteString] = ledger.codeOf(hash)
    def storageAt(header: BlockHeader, address: Address, slots: Seq[BigInt]): Option[Seq[ByteString]] =
      try
        StateRead.attempting {
          val storage = ledger.worldAt(header).getStorage(address)
          slots.map(slot => UInt256(storage.load(slot)).bytes)
        }.toOption
      catch case _: MissingNodeException => None

/** Runs one piece of work at a time and refuses the rest with `busy`. After `deadline` the caller hears `gaveUp` and
  * the work is cancelled: work that waits gives up its place at once, and work that cannot be interrupted holds it
  * until it has ended, so there is never a second.
  */
final private[mcp] class OneAtATime(busy: String, gaveUp: String, deadline: FiniteDuration):
  private val taken = new AtomicBoolean(false)

  def run[A](work: ServiceResponse[A], within: FiniteDuration = deadline): ServiceResponse[A] =
    IO.uncancelable { poll =>
      IO(taken.compareAndSet(false, true)).flatMap {
        case false => IO.pure(Left(JsonRpcError.LogicError(busy)))
        case true  => poll(work).guarantee(IO(taken.set(false)))
      }
    }.timeoutAndForget(within)
      .recover { case _: TimeoutException => Left(JsonRpcError.LogicError(gaveUp)) }
