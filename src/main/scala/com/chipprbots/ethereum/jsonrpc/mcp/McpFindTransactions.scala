package com.chipprbots.ethereum.jsonrpc.mcp

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.McpDependencies

/** The mined transactions of a type or a status, over a range of blocks (B-1302). A tool of its own: every argument of
  * `get_block` names one block or a part of it, and a range, two filters and a cursor would each exclude those.
  */
object FindTransactionsTool:
  val name = "find_transactions"
  val description: Some[String] = Some(
    "Mined transactions of a type (such as frames, blobs or set_code), a status (success or failed) or both, over a " +
      "range of blocks, newest first, a line each. get_transaction tells more of one"
  )

  private val DefaultLimit = 25
  val MaxLimit: Int = 100
  private val DefaultBlocks = 100

  /** The most blocks one call reads. A wider range is answered in parts. */
  val MaxBlocks: Int = 1000

  /** When to stop reading and answer with what there is. */
  private val Budget: FiniteDuration = 8.seconds

  private val Types: List[(String, Int)] =
    List("legacy" -> 0, "access_list" -> 1, "fee_cap" -> 2, "blobs" -> 3, "set_code" -> 4, "frames" -> 6)

  val inputSchema: JValue = Schema(
    Nil,
    "type" -> Schema.prop(
      "string",
      s"The transaction type, by number or name: ${Types.map((n, t) => s"$t $n").mkString(", ")}"
    ),
    "status" -> Schema.prop("string", "success or failed. At least one of type and status is needed"),
    "from_block" -> Schema.prop("string", s"First block, number or hash (default $DefaultBlocks blocks to to_block)"),
    "to_block" -> Schema.prop(
      "string",
      s"Last block, number, hash or 'latest' (default latest). One call reads at most $MaxBlocks blocks and says how " +
        "to go on"
    ),
    "before_index" -> Schema.prop(
      "integer",
      "With to_block: only that block's transactions with a lower index. A cut answer says what to give to go on"
    ),
    "limit" -> Schema.prop("integer", s"The most transactions to answer, 1 to $MaxLimit (default $DefaultLimit)")
  )

  final private case class Query(
      kind: Option[Int],
      succeeded: Option[Boolean],
      from: BigInt,
      to: BigInt,
      beforeIndex: Option[Int],
      limit: Int,
      head: HeadView
  ):
    def what: String =
      List(kind.map(k => s"type $k"), succeeded.map(s => if s then "status success" else "status failed")).flatten
        .mkString(" and ")

    /** The arguments that go on from block `to` over the rest of the range: all of them, so that they do so alone. */
    def next(to: BigInt, beforeIndex: Option[Int]): JObject =
      ("type" -> kind.flatMap(k => Types.collectFirst { case (name, `k`) => name })) ~
        ("status" -> succeeded.map(s => if s then "success" else "failed")) ~
        ("from_block" -> from.toString) ~
        ("to_block" -> to.toString) ~
        ("before_index" -> beforeIndex) ~
        ("limit" -> limit)

  private def query(args: Option[JValue], deps: McpDependencies): Query =
    val kind = McpNodeReads.text(args, "type").map(_.trim.toLowerCase).filter(_.nonEmpty).map { t =>
      Types
        .collectFirst { case (name, n) if name == t || n.toString == t => n }
        .getOrElse(
          throw new McpArgumentError(s"type must be one of ${Types.map((name, n) => s"$n ($name)").mkString(", ")}")
        )
    }
    val succeeded = McpNodeReads.text(args, "status").map(_.trim.toLowerCase).filter(_.nonEmpty).map {
      case "success" => true
      case "failed"  => false
      case _         => throw new McpArgumentError("status must be success or failed")
    }
    if kind.isEmpty && succeeded.isEmpty then
      throw new McpArgumentError("give type, status or both: get_block lists all transactions of a block")
    val head = HeadView(deps)
    // 'latest' is the head this answer is made at: one read anew may be higher by now
    def number(block: String): BigInt =
      if McpNodeReads.blockParam(block) == BlockParam.Latest then head.number else McpNodeReads.blockNumber(deps, block)
    val to = McpNodeReads.text(args, "to_block").fold(head.number)(number)
    val from = McpNodeReads.text(args, "from_block").fold((to - DefaultBlocks + 1).max(0))(number)
    if to > head.number then throw new McpArgumentError(s"to_block $to is above the best block, ${head.number}")
    if from > to then throw new McpArgumentError(s"from_block $from is above to_block $to")
    val before =
      McpNodeReads.text(args, "before_index").map(_ => McpNodeReads.int(args, "before_index", 0, 0, Int.MaxValue))
    Query(kind, succeeded, from, to, before, McpNodeReads.int(args, "limit", DefaultLimit, 1, MaxLimit), head)

  def typeOf(tx: Transaction): Int = tx match
    case _: LegacyTransaction         => 0
    case _: TransactionWithAccessList => 1
    case _: TransactionWithDynamicFee => 2
    case _: BlobTransaction           => 3
    case _: SetCodeTransaction        => 4
    case _: FrameTransaction          => 6

  /** What was read, newest first.
    *
    * @param next
    *   the block to go on with, where the range was not read to its end
    * @param noBody
    *   blocks whose transactions are not here, and `noStatus` those whose receipts are not, or record none
    */
  final private case class Found(
      txs: Vector[McpNodeReads.TxView] = Vector.empty,
      blocks: Int = 0,
      noBody: Int = 0,
      noStatus: Int = 0,
      next: Option[BigInt] = None
  )

  private def readBlock(n: BigInt, q: Query, found: Found, deps: McpDependencies): Found =
    val reader = deps.blockchainReader
    val read = found.copy(blocks = found.blocks + 1)
    val block = for
      header <- reader.getBlockHeaderByNumber(n)
      body <- reader.getBlockBodyByHash(header.hash)
    yield (header, body)
    block match
      case None => read.copy(noBody = read.noBody + 1)
      case Some((header, body)) =>
        val candidates = body.transactionList.zipWithIndex.filter { (stx, i) =>
          q.kind.forall(_ == typeOf(stx.tx)) && !(n == q.to && q.beforeIndex.exists(i >= _))
        }
        if candidates.isEmpty then read
        else
          val receipts = reader.getReceiptsByHash(header.hash)
          val statuses =
            candidates.map((_, i) => i -> receipts.flatMap(_.lift(i)).flatMap(McpNodeReads.succeeded)).toMap
          val matching = candidates.filter((_, i) => q.succeeded.forall(s => statuses(i).contains(s)))
          // a sender is recovered for those alone that are shown, newest first
          val room = (q.limit + 1 - found.txs.size).max(0)
          val views = matching.reverse.take(room).map((stx, i) => McpNodeReads.view(deps, header, stx, i, receipts))
          val untold = q.succeeded.isDefined && statuses.values.exists(_.isEmpty)
          read.copy(txs = found.txs ++ views, noStatus = read.noStatus + (if untold then 1 else 0))

  private def read(q: Query, deps: McpDependencies, clock: IO[FiniteDuration]): IO[Found] =
    def go(n: BigInt, found: Found, until: FiniteDuration): IO[Found] =
      if n < q.from || found.txs.sizeIs > q.limit then IO.pure(found)
      else
        clock.flatMap { now =>
          if found.blocks >= MaxBlocks || (found.blocks > 0 && now >= until) then IO.pure(found.copy(next = Some(n)))
          else IO.blocking(readBlock(n, q, found, deps)).flatMap(go(n - 1, _, until))
        }
    clock.flatMap(now => go(q.to, Found(), now + Budget))

  def execute(args: Option[JValue], deps: McpDependencies): IO[McpAnswer] = find(args, deps, IO.monotonic)

  /** [[execute]] by the time `clock` tells. */
  private[mcp] def find(args: Option[JValue], deps: McpDependencies, clock: IO[FiniteDuration]): IO[McpAnswer] =
    for
      q <- IO(query(args, deps))
      found <- read(q, deps, clock)
    yield
      val entries = found.txs.take(q.limit).map { t =>
        McpAnswer.Entry(
          s"\n  Block ${t.header.number}: ${McpTxText.line(t, deps)}",
          ("blockNumber" -> Exact.number(t.header.number.value)) ~
            ("blockHash" -> McpNodeReads.hex(t.header.hash.value)) ~
            ("type" -> t.payment.kind) ~
            McpTxText.lineJson(t)
        )
      }
      val shown = McpAnswer.fitting(entries.iterator)
      val (covered, next, rest) =
        if found.txs.sizeIs > shown.size then
          val last = found.txs(shown.size - 1)
          val block = last.header.number.value
          (
            block,
            Some(q.next(block, Some(last.index))),
            Some(
              s"More match: call again with to_block $block, before_index ${last.index} and from_block ${q.from} for " +
                "the next ones"
            )
          )
        else
          found.next match
            case Some(n) =>
              (
                n + 1,
                Some(q.next(n, None)),
                Some(
                  s"Blocks ${q.from} to $n were not read (one call reads at most $MaxBlocks blocks, for " +
                    s"${Budget.toSeconds} s): call again with to_block $n and from_block ${q.from}"
                )
              )
            case None => (q.from, None, None)
      McpAnswer(
        s"${shown.size} transaction(s) of ${q.what} in blocks $covered to ${q.to}, newest first (${q.head.place}):" +
          shown.map(_.text).mkString,
        ("fromBlock" -> Exact.number(covered)) ~
          ("toBlock" -> Exact.number(q.to)) ~
          ("transactions" -> shown.map(_.json)) ~
          ("complete" -> (next.isEmpty && found.noBody == 0 && found.noStatus == 0)) ~
          ("next" -> next) ~
          ("at" -> q.head.json),
        rest.toList ++ List(
          Option.when(found.noBody > 0)(
            s"This node does not hold ${found.noBody} of the ${found.blocks} blocks read: what they had is not here"
          ),
          Option.when(found.noStatus > 0)(
            s"The status of transactions in ${found.noStatus} of the ${found.blocks} blocks read is not known (their " +
              "receipts are not here, or are of before EIP-658): those are not listed"
          )
        ).flatten ++ q.head.note
      )
