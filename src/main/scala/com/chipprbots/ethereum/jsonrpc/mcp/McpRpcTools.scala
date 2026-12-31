package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.BlockHeader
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
import com.chipprbots.ethereum.vm.AmsterdamGas
import com.chipprbots.ethereum.vm.RevertReason

/** What the tools over [[McpRpc]] share. */
private[mcp] object RpcReads:

  /** Under the HTTP server's 20 s request timeout, so that the caller hears why. */
  val Deadline: FiniteDuration = 15.seconds

  /** Refuses, before any work, a method the node's role does not serve. */
  def served(deps: McpDependencies, method: String): IO[Unit] =
    deps.rpc.refusal(method).fold(IO.unit)(e => IO.raiseError(McpToolError.of(e, McpErrorCode.NotServed)))

  /** The result of a JSON-RPC method, or its error as `failed` reads it. */
  def answer[A](
      response: ServiceResponse[A],
      deadline: FiniteDuration = Deadline,
      failed: JsonRpcError => McpToolError = McpToolError.of(_)
  ): IO[A] = within(response, deadline)(failed)

  /** The result of `work`, given up after `deadline`, or its failure as `failed` reads it. */
  def within[E, A](work: IO[Either[E, A]], deadline: FiniteDuration = Deadline)(failed: E => McpToolError): IO[A] =
    // the work runs on where it cannot be interrupted: the caller is not kept waiting for it
    work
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
  private def charged(head: HeadView, deps: McpDependencies): Boolean =
    head.header.exists { h =>
      h.baseFee.isDefined || deps.blockchainConfig.isFeeMarketActive(h.number.value + 1, h.unixTimestamp)
    }

  val outputSchema: JValue = OutputSchema(
    List("gasPriceWei", "hasBaseFee", "at"),
    "gasPriceWei" -> OutputSchema.amount("The suggested price per gas"),
    "gasPrice" -> OutputSchema.text("The same in gwei"),
    "hasBaseFee" -> OutputSchema.flag("Whether the next block carries a base fee"),
    "priorityFeeWei" -> OutputSchema.amount("With a base fee: the suggested tip per gas"),
    "nextBaseFeeWei" -> OutputSchema.amount("With a base fee: the next block's, per gas"),
    "blobBaseFeeWei" -> OutputSchema.amount("On Ethereum: per blob gas"),
    "gasUsedPercent" -> OutputSchema.text("How full recent blocks were, decimal"),
    "blocksCounted" -> OutputSchema.number("How many blocks that is of"),
    "at" -> OutputSchema.at
  )

  def execute(deps: McpDependencies): IO[McpAnswer] =
    import RpcReads.{answer as _, *}
    // every argument is this tool's own: what goes wrong is that there are no blocks to go by
    def answer[A](r: ServiceResponse[A]): IO[A] =
      RpcReads.answer(r, failed = McpToolError.of(_, McpErrorCode.NotSynced, atHead = true))
    val rpc = deps.rpc
    val blob = deps.blockchainConfig.networkType match
      case NetworkType.ETH => answer(rpc.blobBaseFee).map(Some(_))
      case NetworkType.ETC => IO.none
    for
      _ <- served(deps, "eth_gasPrice")
      head <- IO(HeadView(deps))
      price <- answer(rpc.gasPrice)
      tip <- answer(rpc.priorityFee)
      base <- answer(rpc.nextBaseFee)
      blobFee <- blob
      history <- answer(rpc.feeHistory(FeeHistoryRequest(Blocks, BlockParam.Latest, None)))
      after <- IO(HeadView(deps))
    yield
      val hasBase = base > 0 || charged(head, deps)
      val moved = after.header.map(_.hash) != head.header.map(_.hash)
      val fees =
        if hasBase then s"""  Suggested Priority Fee: ${gwei(tip)}
            |  Next Base Fee: ${gwei(base)}""".stripMargin
        else "  Next Base Fee: none"
      val used = history.gasUsedRatio
      val percent = Option.when(used.nonEmpty)(Show.decimal(used.sum / used.size * 100))
      val full = percent.fold("unknown")(p => s"$p% (last ${used.size} blocks)")
      val notes = List(
        Option.unless(hasBase)("Blocks of this chain carry no base fee yet"),
        Option.when(moved)("A new block came while the fees were read: some may be of it"),
        head.note
      ).flatten
      val text = s"""Gas Price:
        |  Suggested Gas Price: ${gwei(price)} ($price wei)
        |$fees${blobFee.fold("")(f => s"\n  Blob Base Fee: $f wei")}
        |  Gas Used of the Limit: $full
        |  At: ${head.place}""".stripMargin
      val json = ("gasPriceWei" -> Exact.amount(price)) ~
        ("gasPrice" -> gwei(price)) ~
        ("hasBaseFee" -> hasBase) ~
        ("priorityFeeWei" -> Option.when(hasBase)(Exact.amount(tip))) ~
        ("nextBaseFeeWei" -> Option.when(hasBase)(Exact.amount(base))) ~
        ("blobBaseFeeWei" -> blobFee.map(Exact.amount)) ~
        ("gasUsedPercent" -> percent) ~
        ("blocksCounted" -> used.size) ~
        ("at" -> head.json)
      McpAnswer(text, json, notes)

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
    val to = tx match
      case t: FrameTransaction => s"runs ${McpFrames.summary(t)}"
      case _ =>
        tx.receivingAddress.fold(if tx.isContractInit then "creates a contract" else "no recipient")(a => s"to $a")
    val call = selector(tx).fold("")(s => s", selector $s")
    s"${McpNodeReads.hex(pending.stx.tx.hash.value)}: from ${pending.stx.senderAddress} nonce ${tx.nonce}, $to, " +
      s"${tx.value} wei, gas limit ${tx.gasLimit}, ${offer(tx)}$call"

  /** The function it calls, as far as its input tells. */
  def selector(tx: Transaction): Option[String] =
    Option.when(tx.payload.size >= 4 && !tx.isContractInit)(McpNodeReads.hex(tx.payload.take(4)))

  /** What it offers for gas. */
  def offer(tx: Transaction): String =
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
      limit: Int,
      head: HeadView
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
    val head = HeadView(deps)
    val best = head.number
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
    Query(address, event, topics, from, to, beforeLog, McpNodeReads.int(args, "limit", DefaultLimit, 1, MaxLimit), head)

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

  /** Most errors of the filters are of what was asked: a range, a block. */
  private def failed(e: JsonRpcError): McpToolError = McpToolError.of(e, McpErrorCode.InvalidInput)

  private def read(q: Query, deps: McpDependencies): IO[Found] =
    def go(to: BigInt, found: Vector[TxLog], until: FiniteDuration): IO[Found] =
      val from = (to - Chunk + 1).max(q.from)
      val filter = Filter(
        Some(BlockParam.WithNumber(from)),
        Some(BlockParam.WithNumber(to)),
        q.address.map(Seq(_)),
        q.topics
      )
      RpcReads.answer(deps.rpc.logs(filter), RpcReads.Deadline - Budget, failed).attempt.flatMap {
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

  def execute(args: Option[JValue], deps: McpDependencies): IO[McpAnswer] =
    for
      _ <- RpcReads.served(deps, "eth_getLogs")
      q <- IO(query(args, deps))
      found <- read(q, deps)
    yield
      // nosemgrep: fukuii.unbounded-collect (limit is bounded to MaxLimit when the arguments are read)
      val logs = found.logs.take(q.limit).map(Shown(_, q.event))
      val shown = McpAnswer.fitting(logs.iterator.map(_.entry))
      // what the call after this one is to be, and why it takes one
      val (covered, next, rest) =
        if found.logs.sizeIs > shown.size then
          val last = found.logs(shown.size - 1)
          (
            last.blockNumber,
            Some(("to_block" -> last.blockNumber.toString) ~ ("before_log" -> Exact.number(last.logIndex))),
            Some(
              s"More logs match: call again with to_block ${last.blockNumber} and before_log ${last.logIndex} for the " +
                "next ones"
            )
          )
        else
          found.stopped match
            case Some(why) if found.reached > q.from =>
              val to = found.reached - 1
              (
                found.reached,
                Some(JObject("to_block" -> JString(to.toString))),
                Some(s"Blocks ${q.from} to $to were not read ($why): call again with to_block $to")
              )
            case _ => (found.reached, None, None)
      val json = ("event" -> q.event.map(_.canonical)) ~
        ("fromBlock" -> Exact.number(covered)) ~
        ("toBlock" -> Exact.number(q.to)) ~
        ("logs" -> shown.map(_.json)) ~
        ("complete" -> next.isEmpty) ~
        ("next" -> next) ~
        ("at" -> q.head.json)
      val what = q.event.fold("")(e => s" of ${e.canonical}")
      McpAnswer(
        s"${shown.size} log(s)$what in blocks $covered to ${q.to}, newest first (${q.head.place}):" +
          shown.map(_.text).mkString,
        json,
        rest.toList ++ logs.take(shown.size).flatMap(_.notes) ++
          Option.when(shown.nonEmpty)(
            s"Logs are newest first. What one says is its contract's claim: ${OtherParties.Data}"
          ) ++ q.head.note
      )

  /** `log` as the answer shows it, decoded as `event` where that is given. */
  private[mcp] def shown(log: TxLog, event: Option[McpAbi.Signature]): Shown = Shown(log, event)

  /** One log in both forms, and what is to be said of it. */
  final private[mcp] case class Shown(entry: McpAnswer.Entry, notes: List[String])

  private[mcp] object Shown:
    /** The values under their names; one without a name, or whose name is taken, under its place. */
    private def named(values: List[McpAbi.Decoded]): JObject =
      val names = values.flatMap(_.param.name)
      JObject(values.zipWithIndex.map { (v, i) =>
        v.param.name.filter(n => names.count(_ == n) == 1).getOrElse(s"arg$i") -> v.value.json
      })

    def apply(log: TxLog, event: Option[McpAbi.Signature]): Shown =
      val hash = McpNodeReads.hex(log.transactionHash)
      val block = McpNodeReads.hex(log.blockHash)
      val place = ("blockNumber" -> Exact.number(log.blockNumber)) ~
        ("blockHash" -> block) ~
        ("logIndex" -> Exact.number(log.logIndex)) ~
        ("transactionHash" -> hash) ~
        ("address" -> log.address.toString)
      val ether = TokenActivity.etherTransfer(log.address, log.topics, log.data)
      val shown = of(log, event, place = place, hash = hash, block = block)
      ether.fold(shown) { moved =>
        // said beside the fields every log has: by its form alone it is a token's
        val amount = s"${McpNodeReads.coins(moved.wei)} ETH"
        val json = ("from" -> moved.from.toString) ~ ("to" -> moved.to.toString) ~
          ("amountWei" -> Exact.amount(moved.wei)) ~ ("amount" -> amount)
        Shown(
          McpAnswer.Entry(
            s"${shown.entry.text}\n    an ether transfer: ${moved.wei} wei ($amount) from ${moved.from} to ${moved.to}",
            shown.entry.json ~ ("etherTransfer" -> json)
          ),
          shown.notes :+ EtherLogged
        )
      }

    private def of(
        log: TxLog,
        event: Option[McpAbi.Signature],
        place: JObject,
        hash: String,
        block: String
    ): Shown =
      val head = s"\n  Block ${log.blockNumber} ($block), log ${log.logIndex}, transaction $hash, by ${log.address}"
      event.flatMap(McpAbi.decodeEvent(_, log.topics, log.data)) match
        case Some(values) =>
          val fitting = McpAbi.fitting(values)
          Shown(
            McpAnswer.Entry(
              head + fitting.text,
              place ~ ("args" -> named(fitting.shown)) ~ ("argsLeftOut" -> Some(fitting.left).filter(_ > 0))
            ),
            Option.unless(fitting.whole)(TooLong).toList
          )
        case None =>
          val data = RpcReads.cut(log.data)
          val topics = log.topics.map(McpNodeReads.hex)
          Shown(
            McpAnswer.Entry(
              head + topics.zipWithIndex.map((t, i) => s"\n    topic$i: $t").mkString + s"\n    data: $data",
              place ~ ("topics" -> topics) ~ ("data" -> data)
            ),
            List(
              event.map(_ => "A log shown with its topics and data does not have the form of the event given"),
              Option.when(data != McpNodeReads.hex(log.data))(
                s"$TooLong. With its event's declaration in event it is decoded, which shows more"
              )
            ).flatten
          )

  private val EtherLogged =
    s"The logs by ${AmsterdamGas.SystemAddress} are the protocol's own (EIP-7708): each is ether that moved, and no " +
      "token's event"

  private val TooLong =
    "A log too long for the answer is cut, where it says so. No tool here has the rest of it: " +
      "eth_getTransactionReceipt has, for a caller of JSON-RPC"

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

  /** @param on
    *   the block whose state it runs on. The request names it by hash, so that the answer is of this block and no other
    * @param head
    *   the best block, where that is what was asked for
    */
  final case class Message(
      request: CallRequest,
      function: Option[McpAbi.Signature],
      data: ByteString,
      to: Address,
      on: BlockHeader,
      head: Option[HeadView]
  ):
    def place: String = head.fold(s"block ${on.number}, hash ${McpNodeReads.hex(on.hash.value)}")(_.place)

    /** [[place]], and what to make of it, for an answer that has no notes. */
    def state: String = head.fold(place)(_.text)
    def at: JObject = head.fold(BlockJson.at(on))(_.json)

  /** The bytes shown of what a contract reverted with and gave no reason in: a selector and six words. */
  private val MaxRevertData = 196

  /** The error of a message that has no result. */
  def failed(m: Message)(failure: CallFailure): McpToolError = failure match
    case CallFailure.Reverted(data) =>
      val said = RevertReason.decode(data).filter(_.nonEmpty).map(OtherParties.reason)
      val raw = Option.when(data.nonEmpty)(
        s"data ${McpNodeReads.hex(data.take(MaxRevertData))}" +
          (if data.size > MaxRevertData then s"... (${data.size} bytes)" else "")
      )
      new McpToolError(
        McpErrorCode.Reverted,
        s"execution reverted${said.orElse(raw).fold(" without a reason")(r => s": $r")}"
      )
    case CallFailure.Failed(why) => new McpToolError(McpErrorCode.Reverted, McpStratumTools.clean(why, 200))
    case CallFailure.NotRun(error) =>
      McpToolError.of(error, otherwise = McpErrorCode.InvalidInput, atHead = m.head.isDefined)

  def read(args: Option[JValue], deps: McpDependencies): Message =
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
      // given, for the methods' own default is the first account of the node's keystore
      from = Some(McpNodeReads.text(args, "from").fold(Address(0))(McpNodeReads.address)),
      to = Some(to),
      value = value,
      input = Some(data)
    )
    val asked = McpNodeReads.text(args, "block").getOrElse("latest")
    val head = Option.when(McpNodeReads.blockParam(asked) == BlockParam.Latest)(HeadView(deps))
    val on = head match
      case Some(best) =>
        best.header.getOrElse(throw new McpToolError(McpErrorCode.NotSynced, "the node has no block yet"))
      case None => McpNodeReads.header(deps, asked).getOrElse(throw McpNodeReads.noSuchBlock(asked))
    Message(CallRequest(tx, BlockParam.WithHash(on.hash.value)), function, data, to, on, head)

object CallContractTool:
  val name = "call_contract"
  val description: Some[String] = Some(
    "Call a contract's function and read what it returns, encoded and decoded for you. It runs on this node only: " +
      "nothing is signed, sent or changed. A revert is an error with its reason"
  )

  val inputSchema: JValue = Schema(List("to"), CallArguments.properties*)

  val outputSchema: JValue = OutputSchema(
    List("to", "data", "returnedBytes", "at"),
    "to" -> OutputSchema.text("The address called"),
    "function" -> OutputSchema.text("The function called, where it was given"),
    "data" -> OutputSchema.text("The call data as hex, cut where long"),
    "returned" -> OutputSchema.text("What it returned as hex, cut where long, unless values has it decoded"),
    "returnedBytes" -> OutputSchema.number("How long that is; 0 also of an address without code"),
    "values" -> OutputSchema.list(
      OutputSchema.nested(
        "A value: numbers are strings of decimal digits, arrays and tuples are arrays",
        List("type", "value"),
        "name" -> OutputSchema.text("Its name in the signature"),
        "type" -> OutputSchema.text("Its type"),
        "value" -> JObject("description" -> JString("What it is; {leftOut: n} ends an array or a tuple that is cut"))
      ),
      "What it returned, decoded, where function says the types"
    ),
    "valuesLeftOut" -> OutputSchema.number("How many values after those are not shown"),
    "undecoded" -> OutputSchema.text("Why it is not what the signature says"),
    "at" -> OutputSchema.at
  )

  private val TooLong =
    "What it returned is too long for the answer and is cut, where it says so. This tool has no second page: call a " +
      "function of the contract that takes an index or a range, if it has one. eth_call has all of it, for a caller of " +
      "JSON-RPC"

  private val NoData =
    "It returned no data. An address without code answers so too: get_account says whether it is a contract"

  def execute(args: Option[JValue], deps: McpDependencies): IO[McpAnswer] =
    for
      _ <- RpcReads.served(deps, "eth_call")
      m <- IO(CallArguments.read(args, deps))
      returned <- RpcReads.within(deps.rpc.call(m.request))(CallArguments.failed(m))
    yield
      val outputs = m.function.flatMap(_.outputs)
      val decoded = outputs.filter(_ => returned.nonEmpty).map(McpAbi.decode(_, returned))
      val fitting = decoded.flatMap(_.toOption).map(McpAbi.fitting)
      val raw = RpcReads.cut(returned)
      val shown = decoded match
        case _ if returned.isEmpty => "nothing"
        case Some(Left(why))       => s"not what the signature says: $why\n    raw: $raw"
        case _                     => fitting.fold(raw)(_.text)
      def isCut(bytes: ByteString) = RpcReads.cut(bytes) != McpNodeReads.hex(bytes)
      val notes = List(
        Option.when(returned.isEmpty)(if outputs.exists(_.isEmpty) then "It returned nothing, as declared" else NoData),
        Option.when(returned.nonEmpty && outputs.isEmpty)("Say in function what it returns to have it decoded"),
        Option.when(isCut(m.data))("The call data is cut here only: the contract was given all of it"),
        Option.when(fitting.fold(isCut(returned))(!_.whole))(TooLong),
        Option.when(returned.nonEmpty)(s"What it returned is the contract's own: ${OtherParties.Data}"),
        m.head.flatMap(_.note)
      ).flatten
      val json = ("to" -> m.to.toString) ~
        ("function" -> m.function.map(_.canonical)) ~
        ("data" -> RpcReads.cut(m.data)) ~
        ("returned" -> Option.when(returned.nonEmpty && fitting.isEmpty)(raw)) ~
        ("returnedBytes" -> returned.size) ~
        ("values" -> fitting.map(_.shown.map(_.json))) ~
        ("valuesLeftOut" -> fitting.map(_.left).filter(_ > 0)) ~
        ("undecoded" -> decoded.flatMap(_.left.toOption)) ~
        ("at" -> m.at)
      val text = s"""Call to ${m.to}${m.function.fold("")(f => s" ${f.canonical}")}:
        |  State: ${m.place}
        |  Call Data: ${RpcReads.cut(m.data)}
        |  Returned: """.stripMargin + shown
      McpAnswer(text, json, notes)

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
      m <- IO(CallArguments.read(args, deps))
      gas <- RpcReads.within(deps.rpc.estimateGas(m.request))(CallArguments.failed(m))
      price <- RpcReads.answer(deps.rpc.gasPrice)
    yield s"""Gas Estimate for ${m.to}${m.function.fold("")(f => s" ${f.canonical}")}:
        |  State: ${m.state}
        |  Call Data: ${RpcReads.cut(m.data)}
        |  Gas: $gas
        |  Cost: ${RpcReads.amount(deps, gas * price)} at ${RpcReads.gwei(price)}""".stripMargin
