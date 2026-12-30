package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.FeeHistoryRequest
import com.chipprbots.ethereum.jsonrpc.EthFilterService.Filter
import com.chipprbots.ethereum.jsonrpc.EthInfoService.CallRequest
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TxArgs
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.NetworkType

/** What the tools over [[McpRpc]] share. */
private[mcp] object RpcReads:

  /** Under the HTTP server's 20 s request timeout, so that the caller hears why. */
  val Deadline: FiniteDuration = 15.seconds

  /** Refuses, before any work, a method the node's role does not serve. */
  def served(deps: McpDependencies, method: String): IO[Unit] =
    deps.rpc.refusal(method).fold(IO.unit)(e => IO.raiseError(McpToolError.of(e, McpErrorCode.NotServed)))

  /** The result of `response`, or its error as `failed` reads it. */
  def answer[A](
      response: ServiceResponse[A],
      deadline: FiniteDuration = Deadline,
      failed: JsonRpcError => McpToolError = McpToolError.of(_)
  ): IO[A] =
    // the work runs on where it cannot be interrupted: the caller is not kept waiting for it
    response
      .timeoutAndForget(deadline)
      .handleErrorWith {
        case _: java.util.concurrent.TimeoutException =>
          IO.raiseError(new McpToolError(McpErrorCode.Timeout, s"it did not finish within ${deadline.toSeconds} s"))
        case e => IO.raiseError(e)
      }
      .flatMap(_.fold(e => IO.raiseError(failed(e)), IO.pure))

  private val MaxHexChars = 2050

  /** Hex text cut to what a reader can use. */
  def cut(hex: String): String =
    if hex.length <= MaxHexChars then hex else s"${hex.take(MaxHexChars)}... (${(hex.length - 2) / 2} bytes)"

  def cut(bytes: ByteString): String =
    if bytes.size <= MaxHexChars / 2 then McpNodeReads.hex(bytes)
    else s"${McpNodeReads.hex(bytes.take(MaxHexChars / 2 - 1))}... (${bytes.size} bytes)"

  private val OldHead = 3600

  /** The best block an answer was made at, and a warning where that is not the chain as it is now: a contract made
    * after it is not here, and reads as an address without code.
    */
  def head(deps: McpDependencies): String =
    val number = deps.blockchainReader.getBestBlockNumber
    val age = deps.blockchainReader.getBestBlockHeader.map(McpNodeReads.ageSeconds)
    val warning =
      if number > 0 && age.exists(_ <= OldHead) then ""
      else ". It is old: unless the chain is quiet, this node is not synced and lacks what came after"
    s"best block $number${age.fold("")(a => s", made $a s ago")}$warning"

  def gwei(wei: BigInt): String =
    s"${McpNodeReads.plain(new java.math.BigDecimal(wei.bigInteger, 9))} gwei"

  def amount(deps: McpDependencies, wei: BigInt): String =
    s"${McpNodeReads.coins(wei)} ${McpNodeReads.currency(deps.blockchainConfig)}"

// --- Fees ---

object GetGasPriceTool:
  val name = "get_gas_price"
  val description: Some[String] = Some(
    "What to pay for gas now: the suggested gas price and tip, the next block's base fee or that the chain has none, " +
      "blob gas on Ethereum, and how full recent blocks were"
  )

  private val Blocks = 20

  /** Whether the next block carries a base fee: one of 0 is not the same as none. */
  private def charged(deps: McpDependencies): Boolean =
    deps.blockchainReader.getBestBlockHeader.exists { h =>
      h.baseFee.isDefined || deps.blockchainConfig.isFeeMarketActive(h.number.value + 1, h.unixTimestamp)
    }

  def execute(deps: McpDependencies): IO[String] =
    import RpcReads.*
    val rpc = deps.rpc
    val blob = deps.blockchainConfig.networkType match
      case NetworkType.ETH => answer(rpc.blobBaseFee).map(Some(_))
      case NetworkType.ETC => IO.none
    for
      _ <- served(deps, "eth_gasPrice")
      price <- answer(rpc.gasPrice)
      tip <- answer(rpc.priorityFee)
      base <- answer(rpc.nextBaseFee)
      blobFee <- blob
      history <- answer(rpc.feeHistory(FeeHistoryRequest(Blocks, BlockParam.Latest, None)))
    yield
      val fees =
        if base > 0 || charged(deps) then s"""  Suggested Priority Fee: ${gwei(tip)}
            |  Next Base Fee: ${gwei(base)}""".stripMargin
        else "  Next Base Fee: none, blocks of this chain carry no base fee yet"
      val used = history.gasUsedRatio
      val full = if used.isEmpty then "unknown" else f"${used.sum / used.size * 100}%.1f%% (last ${used.size} blocks)"
      s"""Gas Price:
        |  Suggested Gas Price: ${gwei(price)} ($price wei)
        |$fees${blobFee.fold("")(f => s"\n  Blob Base Fee: $f wei")}
        |  Gas Used of the Limit: $full
        |  At: ${head(deps)}""".stripMargin

// --- The transaction pool ---

object GetTxPoolTool:
  val name = "get_txpool"
  val description: Some[String] = Some(
    "This node's transaction pool: how many transactions wait, their gas prices, and the best paying ones, or all those " +
      "one sender has waiting. Other nodes' pools differ"
  )

  private val DefaultLimit = 20
  val MaxLimit: Int = 100

  val inputSchema: JValue = Schema(
    Nil,
    "address" -> Schema.prop("string", "Only the transactions this address sent, in nonce order"),
    "limit" -> Schema.prop("integer", s"The most transactions to list, 0 to $MaxLimit (default $DefaultLimit)")
  )

  /** What a pool transaction is, on one line. */
  def line(pending: PendingTransaction): String =
    val tx = pending.stx.tx.tx
    val to = tx.receivingAddress.fold(if tx.isContractInit then "creates a contract" else "no recipient")(a => s"to $a")
    val call =
      if tx.payload.size >= 4 && !tx.isContractInit then s", selector ${McpNodeReads.hex(tx.payload.take(4))}" else ""
    s"${McpNodeReads.hex(pending.stx.tx.hash.value)}: from ${pending.stx.senderAddress} nonce ${tx.nonce}, $to, " +
      s"${tx.value} wei, gas limit ${tx.gasLimit}, ${offer(tx)}$call"

  /** What it offers for gas. */
  private def offer(tx: Transaction): String =
    def capped(cap: BigInt, tip: BigInt) = s"max fee ${RpcReads.gwei(cap)}, tip ${RpcReads.gwei(tip)}"
    tx match
      case _: LegacyTransaction | _: TransactionWithAccessList => s"gas price ${RpcReads.gwei(tx.gasPrice.value)}"
      case t: TransactionWithDynamicFee                        => capped(t.maxFeePerGas, t.maxPriorityFeePerGas)
      case t: SetCodeTransaction                               => capped(t.maxFeePerGas, t.maxPriorityFeePerGas)
      case t: BlobTransaction =>
        s"${capped(t.maxFeePerGas, t.maxPriorityFeePerGas)}, ${t.blobVersionedHashes.size} blob(s) at max ${t.maxFeePerBlobGas} wei"
      case t: FrameTransaction =>
        s"max fee ${t.maxFee} wei for the whole transaction, tip ${RpcReads.gwei(t.maxPriorityFeePerGas)}"

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] =
    for
      asked <- IO(
        (
          McpNodeReads.text(args, "address").map(McpNodeReads.address),
          McpNodeReads.int(args, "limit", DefaultLimit, 0, MaxLimit)
        )
      )
      (sender, limit) = asked
      _ <- RpcReads.served(deps, "txpool_status")
      all <- deps.rpc.pool
      base <- RpcReads.answer(deps.rpc.nextBaseFee)
    yield
      // what each would pay in the next block, which is what a miner or a builder orders by: not its cap
      val paying = all.map(p => p -> Transaction.effectiveGasPrice(p.stx.tx.tx, Option.when(base > 0)(base)))
      val chosen =
        sender.fold(paying.sortBy(-_._2).map(_._1))(a => all.filter(_.stx.senderAddress == a).sortBy(_.stx.tx.tx.nonce))
      val prices = paying.map(_._2).sorted
      val spread =
        if prices.isEmpty then ""
        else
          s"\n  Would Pay in the Next Block, per gas: lowest ${RpcReads.gwei(prices.head)}, median " +
            s"${RpcReads.gwei(prices(prices.size / 2))}, highest ${RpcReads.gwei(prices.last)}" +
            (if base > 0 then s" (base fee ${RpcReads.gwei(base)})" else "")
      val whose = sender.fold("")(a => s"\n  From $a: ${chosen.size}")
      val more = if chosen.sizeIs > limit then s"\n  ... ${chosen.size - limit} more" else ""
      val lines = chosen.take(limit).map(p => s"\n  ${line(p)}").mkString
      s"Transaction Pool:\n  Transactions: ${all.size}$spread$whose$lines$more"

// --- Logs ---

object GetLogsTool:
  val name = "get_logs"
  val description: Some[String] = Some(
    "Event logs, newest first, by contract, event and indexed values. Give the event as Solidity declares it, with " +
      "'indexed', and each log is decoded: Transfer(address indexed from, address indexed to, uint256 value)"
  )

  private val DefaultLimit = 25
  val MaxLimit: Int = 200
  private val DefaultBlocks = 1000

  /** The widest range of one call, and the widest one that names neither a contract nor an event. */
  val MaxBlocks: Int = 10000
  val MaxBlocksUnfiltered: Int = 100

  /** The blocks asked for at a time. The filter manager answers one request after another and keeps the whole answer in
    * memory, so a wide range is read in pieces, newest first, and no further than the answer needs.
    */
  val Chunk: Int = 250

  /** When to stop reading and answer with what there is; one more piece fits before [[RpcReads.Deadline]]. */
  private val Budget: FiniteDuration = 8.seconds

  val inputSchema: JValue = Schema(
    Nil,
    "address" -> Schema.prop("string", "The contract that logged"),
    "event" -> Schema.prop("string", "The event's declaration, or its 32-byte topic hash"),
    "indexed" -> Schema.list(
      "Values of the event's indexed parameters in order, '*' for any: an address, a whole number or a 32-byte hex word"
    ),
    "from_block" -> Schema
      .prop("string", s"First block, number or hash (default $DefaultBlocks blocks before to_block)"),
    "to_block" -> Schema
      .prop("string", s"Last block, number, hash or 'latest' (default latest). A range is at most $MaxBlocks blocks"),
    "before_log" -> Schema.prop(
      "integer",
      "With to_block: only that block's logs with a lower log index. A cut answer says what to give to go on"
    ),
    "limit" -> Schema.prop("integer", s"The most logs to answer, 1 to $MaxLimit (default $DefaultLimit)")
  )

  final private case class Query(
      address: Option[Address],
      event: Option[McpAbi.Signature],
      topics: Seq[Seq[ByteString]],
      from: BigInt,
      to: BigInt,
      beforeLog: Option[Int],
      limit: Int
  )

  private def query(args: Option[JValue], deps: McpDependencies): Query =
    val address = McpNodeReads.text(args, "address").map(McpNodeReads.address)
    val asked = McpNodeReads.text(args, "event").filter(_.trim.nonEmpty)
    val asHash = asked.flatMap(McpAbi.bytesOf)
    if asHash.exists(_.size != 32) then throw new McpArgumentError("an event's topic hash is 32 bytes")
    val event = if asHash.isDefined then None else asked.map(McpAbi.signature)
    if event.exists(_.anonymous) then
      throw new McpArgumentError("an anonymous event's logs do not carry its name: leave event out, and give address")
    val indexed = McpNodeReads.list(args, "indexed").map(topic)
    if indexed.sizeIs > 3 then throw new McpArgumentError("an event has at most 3 indexed parameters")
    val first = asHash.orElse(event.map(_.hash)).toSeq
    val topics = if first.isEmpty && indexed.forall(_.isEmpty) then Nil else first +: indexed
    val best = deps.blockchainReader.getBestBlockNumber
    val to = McpNodeReads.text(args, "to_block").fold(best)(McpNodeReads.blockNumber(deps, _))
    val unfiltered = address.isEmpty && topics.isEmpty
    val widest = if unfiltered then MaxBlocksUnfiltered else MaxBlocks
    val from = McpNodeReads
      .text(args, "from_block")
      .fold((to - DefaultBlocks.min(widest) + 1).max(0))(McpNodeReads.blockNumber(deps, _))
    if to > best then throw new McpArgumentError(s"to_block $to is above the best block, $best")
    if from > to then throw new McpArgumentError(s"from_block $from is above to_block $to")
    if to - from + 1 > widest then
      throw new McpArgumentError(
        s"blocks $from to $to are ${to - from + 1}: a call reads at most $widest" +
          (if unfiltered then s" without an address or an event, and $MaxBlocks with one" else "")
      )
    val beforeLog = McpNodeReads
      .text(args, "before_log")
      .map(_ => McpNodeReads.int(args, "before_log", 0, 0, Int.MaxValue))
    Query(address, event, topics, from, to, beforeLog, McpNodeReads.int(args, "limit", DefaultLimit, 1, MaxLimit))

  private def topic(value: JValue): Seq[ByteString] = value match
    case JNull | JNothing | JString("*") => Nil
    case JInt(n) if n.bitLength <= 256   => Seq(McpAbi.word(n))
    case JBool(b)                        => Seq(McpAbi.word(if b then 1 else 0))
    case JString(s) =>
      McpAbi.bytesOf(s) match
        case Some(b) if b.size == 32            => Seq(b)
        case Some(b) if b.size == 20            => Seq(McpAbi.leftPad(b))
        case None if s.matches("-?[0-9]{1,77}") => Seq(McpAbi.word(BigInt(s)))
        case _                                  => badTopic(s)
    case _ => badTopic("that value")

  private def badTopic(shown: String): Nothing =
    throw new McpArgumentError(
      s"not an indexed value: ${McpStratumTools.clean(shown, 80)} (an address, a whole number, a 32-byte hex word, or '*' for any)"
    )

  /** The logs found, newest first, and the oldest block read: above `q.from` where the reading stopped early. */
  final private case class Found(logs: Vector[TxLog], reached: BigInt, stopped: Option[String])

  private def read(q: Query, deps: McpDependencies): IO[Found] =
    def go(to: BigInt, found: Vector[TxLog], until: FiniteDuration): IO[Found] =
      val from = (to - Chunk + 1).max(q.from)
      val filter = Filter(
        Some(BlockParam.WithNumber(from)),
        Some(BlockParam.WithNumber(to)),
        q.address.map(Seq(_)),
        q.topics
      )
      RpcReads.answer(deps.rpc.logs(filter), RpcReads.Deadline - Budget).attempt.flatMap {
        // what newer blocks gave is still an answer, with where it ends
        case Left(e: McpToolError) if to < q.to => IO.pure(Found(found, to + 1, Some(e.getMessage)))
        case Left(e)                            => IO.raiseError(e)
        case Right(logs) =>
          val all = found ++ logs
            .filterNot(l => l.blockNumber == q.to && q.beforeLog.exists(l.logIndex >= _))
            .sortBy(l => (-l.blockNumber, -l.logIndex))
          if from <= q.from || all.sizeIs > q.limit then IO.pure(Found(all, from, None))
          else
            IO.monotonic.flatMap { now =>
              if now >= until then IO.pure(Found(all, from, Some("time ran out"))) else go(from - 1, all, until)
            }
      }
    IO.monotonic.flatMap(now => go(q.to, Vector.empty, now + Budget))

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] =
    for
      _ <- RpcReads.served(deps, "eth_getLogs")
      q <- IO(query(args, deps))
      found <- read(q, deps)
    yield
      // nosemgrep: fukuii.unbounded-collect (limit is bounded to MaxLimit when the arguments are read)
      val texts = found.logs.iterator.take(q.limit).map(render(_, q.event))
      val first = texts.nextOption()
      val shown = first.toVector ++ texts
        .scanLeft(("", first.fold(0)(_.length))) { case ((_, size), text) => (text, size + text.length) }
        .drop(1)
        .takeWhile(_._2 <= MaxAnswer)
        .map(_._1)
      val cut = found.logs.sizeIs > shown.size
      val what = q.event.fold("")(e => s" of ${e.canonical}")
      val rest =
        if cut then
          val last = found.logs(shown.size - 1)
          s"\nMore logs match. For the next ones call again with to_block ${last.blockNumber} and before_log ${last.logIndex}."
        else if found.reached > q.from then
          s"\nBlocks ${q.from} to ${found.reached - 1} were not read (${found.stopped.getOrElse("stopped")}): call again with " +
            s"to_block ${found.reached - 1}."
        else ""
      val covered = if cut then found.logs(shown.size - 1).blockNumber else found.reached
      s"${shown.size} log(s)$what in blocks $covered to ${q.to}, newest first (${RpcReads.head(deps)}):${shown.mkString}$rest"

  /** The characters after which an answer is cut, however few logs that is: a log's data may be very long. */
  val MaxAnswer: Int = 60000

  private def render(log: TxLog, event: Option[McpAbi.Signature]): String =
    val body = event.flatMap(McpAbi.decodeEvent(_, log.topics, log.data)) match
      case Some(values) => values.map(v => s"\n    $v").mkString
      case None =>
        log.topics.zipWithIndex.map((t, i) => s"\n    topic$i: ${McpNodeReads.hex(t)}").mkString +
          s"\n    data: ${RpcReads.cut(log.data)}"
    s"\n  Block ${log.blockNumber}, log ${log.logIndex}, transaction ${McpNodeReads.hex(log.transactionHash)}, by ${log.address}$body"

// --- Contract calls ---

/** The message a call or an estimate is of, from its arguments. */
private object CallArguments:
  val properties: List[(String, JValue)] = List(
    "to" -> Schema.prop("string", "The contract's address"),
    "function" -> Schema.prop(
      "string",
      "The function with its argument types and what it returns: balanceOf(address)(uint256), or as Solidity declares it"
    ),
    "args" -> Schema.list(
      "The function's arguments in order. Large numbers as decimal strings, bytes as 0x hex, arrays and tuples as arrays"
    ),
    "data" -> Schema.prop("string", "Ready call data as 0x hex, in place of function and args"),
    "from" -> Schema.prop("string", "The caller's address (default the zero address)"),
    "value" -> Schema.prop("string", "Wei sent with the call (default 0)"),
    "block" -> Schema.prop("string", "The state to run on: 'latest' (default), a block number or a block hash")
  )

  final case class Message(request: CallRequest, function: Option[McpAbi.Signature], data: ByteString, to: Address)

  /** The state it ran on. */
  def state(m: Message, deps: McpDependencies): String = m.request.block match
    case BlockParam.Latest         => RpcReads.head(deps)
    case BlockParam.WithNumber(n)  => s"block $n"
    case BlockParam.WithHash(h, _) => s"block ${McpNodeReads.hex(h)}"
    case other                     => other.toString.toLowerCase

  /** What the methods answer for a message that did not end well. They have one code for a call that ran and failed and
    * for one that was never run: go-ethereum's words for the second begin with `err: `, or name the funds.
    */
  def failed(m: Message)(error: JsonRpcError): McpToolError =
    val neverRun = error.message.startsWith("err: ") || error.message.contains("insufficient funds")
    McpToolError.of(
      error,
      otherwise = if neverRun then McpErrorCode.InvalidInput else McpErrorCode.Reverted,
      atHead = m.request.block == BlockParam.Latest
    )

  def read(args: Option[JValue]): Message =
    val to = McpNodeReads.address(McpNodeReads.required(args, "to"))
    val function = McpNodeReads.text(args, "function").filter(_.trim.nonEmpty).map(McpAbi.signature)
    val values = McpNodeReads.list(args, "args")
    val data = (function, McpNodeReads.text(args, "data")) match
      case (Some(_), Some(_))           => throw new McpArgumentError("give function and args, or data, not both")
      case (Some(f), None)              => McpAbi.encodeCall(f, values)
      case (None, _) if values.nonEmpty => throw new McpArgumentError("args need function, which says their types")
      case (None, Some(hex)) =>
        McpAbi.bytesOf(hex).getOrElse(throw new McpArgumentError("data must be 0x hex, two digits a byte"))
      case (None, None) => ByteString.empty
    val value = McpNodeReads.text(args, "value").map { v =>
      if v.trim.matches("[0-9]{1,77}") then BigInt(v.trim)
      else throw new McpArgumentError("value must be a whole number of wei, in decimal digits")
    }
    val tx = TxArgs(
      from = McpNodeReads.text(args, "from").map(McpNodeReads.address),
      to = Some(to),
      value = value,
      input = Some(data)
    )
    Message(
      CallRequest(tx, McpNodeReads.blockParam(McpNodeReads.text(args, "block").getOrElse("latest"))),
      function,
      data,
      to
    )

object CallContractTool:
  val name = "call_contract"
  val description: Some[String] = Some(
    "Call a contract's function and read what it returns, encoded and decoded for you. It runs on this node only: " +
      "nothing is signed, sent or changed. A revert is an error with its reason"
  )

  val inputSchema: JValue = Schema(List("to"), CallArguments.properties*)

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] =
    for
      _ <- RpcReads.served(deps, "eth_call")
      m <- IO(CallArguments.read(args))
      returned <- RpcReads.answer(deps.rpc.call(m.request), failed = CallArguments.failed(m))
    yield
      val outputs = m.function.flatMap(_.outputs)
      val decoded =
        if returned.isEmpty then
          if outputs.exists(_.isEmpty) then "nothing, as declared"
          else "no data. An address without code answers so too: get_account says whether it is a contract"
        else
          outputs.map(McpAbi.decode(_, returned)) match
            case Some(Right(values)) => values.map(v => s"\n    $v").mkString
            case Some(Left(why))     => s"not what the signature says: $why\n    raw: ${RpcReads.cut(returned)}"
            case None                => s"${RpcReads.cut(returned)}\n    (say what function returns to have it decoded)"
      s"""Call to ${m.to}${m.function.fold("")(f => s" ${f.canonical}")}:
        |  State: ${CallArguments.state(m, deps)}
        |  Call Data: ${RpcReads.cut(m.data)}
        |  Returned: """.stripMargin + decoded

object EstimateGasTool:
  val name = "estimate_gas"
  val description: Some[String] = Some(
    "The gas a transfer or a contract call would need, and its cost at the suggested price. Nothing is sent. A call that " +
      "would fail is an error with its reason"
  )

  val inputSchema: JValue = Schema(List("to"), CallArguments.properties*)

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] =
    for
      _ <- RpcReads.served(deps, "eth_estimateGas")
      m <- IO(CallArguments.read(args))
      gas <- RpcReads.answer(deps.rpc.estimateGas(m.request), failed = CallArguments.failed(m))
      price <- RpcReads.answer(deps.rpc.gasPrice)
    yield s"""Gas Estimate for ${m.to}${m.function.fold("")(f => s" ${f.canonical}")}:
        |  State: ${CallArguments.state(m, deps)}
        |  Call Data: ${RpcReads.cut(m.data)}
        |  Gas: $gas
        |  Cost: ${RpcReads.amount(deps, gas * price)} at ${RpcReads.gwei(price)}""".stripMargin
