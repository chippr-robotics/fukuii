package com.chipprbots.ethereum.jsonrpc.mcp

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.McpDependencies

/** The mined transactions of a type, a status, an action or a sender, over a range of blocks (B-1302, B-1306, B-1311).
  * A tool of its own: every argument of `get_block` names one block or a part of it, and a range, two filters and a
  * cursor would each exclude those.
  */
object FindTransactionsTool:
  val name = "find_transactions"
  val description: Some[String] = Some(
    "Mined transactions of a type (such as frames, blobs or set_code), a status or an action (such as " +
      "create_contract or delegate), a sender, a fee another account paid, or of several of these together, over a " +
      "range of blocks: how many there are, and a line each, newest first. get_transaction tells more of one"
  )

  private val DefaultLimit = 25
  val MaxLimit: Int = 100
  private val DefaultBlocks = 100

  /** The most blocks one call reads. A wider range is answered in parts. */
  val MaxBlocks: Int = 1000

  /** When to stop reading and answer with what there is. */
  private val Budget: FiniteDuration = 8.seconds

  /** How many senders are recovered between two looks at the clock. */
  private[mcp] val SendersAtOnce: Int = 50

  // before Types, which has it
  private val FrameType = 6

  private val Types: List[(String, Int)] =
    List("legacy" -> 0, "access_list" -> 1, "fee_cap" -> 2, "blobs" -> 3, "set_code" -> 4, "frames" -> FrameType)

  val inputSchema: JValue = Schema(
    Nil,
    "type" -> Schema.prop(
      "string",
      s"The transaction type, by number or name: ${Types.map((n, t) => s"$t $n").mkString(", ")}"
    ),
    "status" -> Schema.prop(
      "string",
      "success, failed or frame_failed. A frame transaction is failed as soon as one of its frames did not succeed, " +
        "though the others did; frame_failed finds those with a failed frame alone"
    ),
    "action" -> Schema.prop(
      "string",
      s"What the transaction asks for, whether it took effect or not: ${TxAction.All}. At least one of type, status, " +
        "action, from and sponsored is needed"
    ),
    "from" -> Schema.prop(
      "string",
      "Only those this address sent, 20 bytes of hex. For a frame transaction that is the sender it names, not the " +
        "account that paid its fee"
    ),
    "sponsored" -> Schema.prop(
      "boolean",
      "Only those whose fee another account than the sender paid, which are all frame transactions (default false)"
    ),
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

  /** What a transaction's receipt must say. */
  private enum Outcome(val name: String):
    case Success extends Outcome("success")
    case Failed extends Outcome("failed")
    case FrameFailed extends Outcome("frame_failed")

    /** Whether it can be, by the transaction alone. */
    def possible(tx: Transaction): Boolean = this != FrameFailed || typeOf(tx) == FrameType

    /** Whether `receipt` says so; None where it says neither. */
    def is(receipt: Receipt): Option[Boolean] = this match
      case Success => McpNodeReads.succeeded(receipt)
      case Failed  => McpNodeReads.succeeded(receipt).map(!_)
      case FrameFailed =>
        Some(receipt).collect { case r: FrameTxReceipt => r.frames.exists(_.status == FrameReceipt.Failure) }

  final private case class Query(
      kind: Option[Int],
      outcome: Option[Outcome],
      action: Option[TxAction],
      sponsored: Boolean,
      sender: Option[Address],
      from: BigInt,
      to: BigInt,
      beforeIndex: Option[Int],
      limit: Int,
      head: HeadView
  ):
    def what: String =
      List(
        kind.map(k => s"type $k"),
        outcome.map(o => s"status ${o.name}"),
        action.map(a => s"action ${a.name}"),
        sender.map(a => s"sender $a"),
        Option.when(sponsored)("a fee another account paid")
      ).flatten.mkString(" and ")

    /** What the transaction alone can say, before a receipt is read; but for its sender, which costs a recovery. */
    def admits(tx: Transaction): Boolean =
      kind.forall(_ == typeOf(tx)) && outcome.forall(_.possible(tx)) && action.forall(TxAction.of(tx).contains) &&
        (!sponsored || typeOf(tx) == FrameType)

    /** Whether something is asked that a receipt alone can say. */
    def ofReceipt: Boolean = outcome.isDefined || sponsored

    /** Whether the receipt of `tx`, which [[admits]] let through, says what is asked; None where it cannot tell. */
    def isMet(tx: Transaction, receipt: Option[Receipt]): Option[Boolean] =
      val paidByAnother = Option.when(sponsored) {
        (tx, receipt) match
          case (t: FrameTransaction, Some(r: FrameTxReceipt)) => Some(r.payer != t.sender)
          case _                                              => None
      }
      val answers = outcome.map(o => receipt.flatMap(o.is)).toList ++ paidByAnother
      if answers.contains(Some(false)) then Some(false)
      else Option.when(answers.forall(_.isDefined))(true)

    /** The arguments that go on from block `to` over the rest of the range: all of them, so that they do so alone. */
    def next(to: BigInt, beforeIndex: Option[Int]): JObject =
      ("type" -> kind.flatMap(k => Types.collectFirst { case (name, `k`) => name })) ~
        ("status" -> outcome.map(_.name)) ~
        ("action" -> action.map(_.name)) ~
        ("from" -> sender.map(_.toString)) ~
        ("sponsored" -> Option.when(sponsored)(true)) ~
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
    val outcome = McpNodeReads.text(args, "status").map(_.trim.toLowerCase).filter(_.nonEmpty).map { s =>
      Outcome.values
        .find(_.name == s)
        .getOrElse(throw new McpArgumentError("status must be success, failed or frame_failed"))
    }
    val action = McpNodeReads.text(args, "action").map(_.trim.toLowerCase).filter(_.nonEmpty).map { a =>
      TxAction
        .named(a)
        .getOrElse(
          throw new McpArgumentError(
            s"action must be one of ${TxAction.All}; for a fee another account paid give sponsored=true"
          )
        )
    }
    val sponsored = McpNodeReads.flag(args, "sponsored")
    val sender = McpNodeReads.text(args, "from").map(McpNodeReads.address)
    if kind.isEmpty && outcome.isEmpty && action.isEmpty && sender.isEmpty && !sponsored then
      throw new McpArgumentError(
        "give type, status, action, from, sponsored=true or several of them: get_block lists all transactions of a " +
          "block"
      )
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
    Query(
      kind,
      outcome,
      action,
      sponsored,
      sender,
      from,
      to,
      before,
      McpNodeReads.int(args, "limit", DefaultLimit, 1, MaxLimit),
      head
    )

  def typeOf(tx: Transaction): Int = tx match
    case _: LegacyTransaction         => 0
    case _: TransactionWithAccessList => 1
    case _: TransactionWithDynamicFee => 2
    case _: BlobTransaction           => 3
    case _: SetCodeTransaction        => 4
    case _: FrameTransaction          => FrameType

  /** Where the reading stopped: `block` was not read, or, with an index, not below that one. */
  final private case class Cut(block: BigInt, beforeIndex: Option[Int])

  /** What was read, newest first.
    *
    * @param txs
    *   the first of those that match, as many as are asked for; `matches` counts all of them
    * @param next
    *   where to go on, where the range was not read to its end
    * @param noBody
    *   blocks whose transactions are not here, and `noStatus` those whose receipts are not, or record none
    */
  final private case class Found(
      txs: Vector[McpNodeReads.TxView] = Vector.empty,
      matches: Int = 0,
      blocks: Int = 0,
      noBody: Int = 0,
      noStatus: Int = 0,
      next: Option[Cut] = None
  )

  /** Those of `candidates` that the sender asked for sent, and the index it stopped at where `late` said so. A sender
    * is recovered from the signature, a block of them can take a while, and so the clock is looked at within a block
    * too.
    */
  private def sent(
      candidates: Vector[(SignedTransaction, Int)],
      q: Query,
      late: IO[Boolean],
      deps: McpDependencies
  ): IO[(Vector[(SignedTransaction, Int)], Option[Int])] =
    def go(
        rest: Vector[(SignedTransaction, Int)],
        kept: Vector[(SignedTransaction, Int)],
        by: Address
    ): IO[(Vector[(SignedTransaction, Int)], Option[Int])] =
      val (now, later) = rest.splitAt(SendersAtOnce)
      // kept in the cache of senders: the line of one that is shown does not recover it again
      IO.blocking(
        kept ++ now.filter((stx, _) => SignedTransaction.getSender(stx)(using deps.blockchainConfig).contains(by))
      ).flatMap { all =>
        if later.isEmpty then IO.pure(all -> None)
        else late.ifM(IO.pure(all -> Some(now.last._2)), go(later, all, by))
      }
    q.sender.fold(IO.pure(candidates -> Option.empty[Int]))(go(candidates, Vector.empty, _))

  private def readBlock(n: BigInt, q: Query, found: Found, deps: McpDependencies, late: IO[Boolean]): IO[Found] =
    val reader = deps.blockchainReader
    val read = found.copy(blocks = found.blocks + 1)
    IO.blocking {
      for
        header <- reader.getBlockHeaderByNumber(n)
        body <- reader.getBlockBodyByHash(header.hash)
      yield
        // newest first
        val candidates = body.transactionList.zipWithIndex.reverseIterator.filter { (stx, i) =>
          !(n == q.to && q.beforeIndex.exists(i >= _)) && q.admits(stx.tx)
        }
        (header, candidates.toVector)
    }.flatMap {
      case None => IO.pure(read.copy(noBody = read.noBody + 1))
      case Some((header, candidates)) =>
        sent(candidates, q, late, deps).flatMap { (asked, stoppedAt) =>
          IO.blocking {
            val room = q.limit - found.txs.size
            lazy val receipts = reader.getReceiptsByHash(header.hash)
            val met =
              if q.ofReceipt then asked.map((stx, i) => (stx, i, q.isMet(stx.tx, receipts.flatMap(_.lift(i)))))
              else asked.map((stx, i) => (stx, i, Some(true)))
            val matching = met.collect { case (stx, i, Some(true)) => (stx, i) }
            read.copy(
              txs = found.txs ++
                matching.take(room).map((stx, i) => McpNodeReads.view(deps, header, stx, i, receipts)),
              matches = found.matches + matching.size,
              noStatus = read.noStatus + (if met.exists(_._3.isEmpty) then 1 else 0),
              next = stoppedAt.map(i => Cut(n, Some(i)))
            )
          }
        }
    }

  /** Reads the range to its end, though there be more than are asked for: how many match is part of the answer. */
  private def read(q: Query, deps: McpDependencies, clock: IO[FiniteDuration]): IO[Found] =
    def go(n: BigInt, found: Found, late: IO[Boolean]): IO[Found] =
      if n < q.from || found.next.isDefined then IO.pure(found)
      else
        late.flatMap { isLate =>
          if found.blocks >= MaxBlocks || (found.blocks > 0 && isLate) then
            IO.pure(found.copy(next = Some(Cut(n, None))))
          else readBlock(n, q, found, deps, late).flatMap(go(n - 1, _, late))
        }
    clock.flatMap(start => go(q.to, Found(), clock.map(_ >= start + Budget)))

  def execute(args: Option[JValue], deps: McpDependencies): IO[McpAnswer] = find(args, deps, IO.monotonic)

  /** [[execute]] by the time `clock` tells. */
  private[mcp] def find(args: Option[JValue], deps: McpDependencies, clock: IO[FiniteDuration]): IO[McpAnswer] =
    for
      q <- IO(query(args, deps))
      found <- read(q, deps, clock)
    yield
      val entries = found.txs.take(q.limit).map { t =>
        McpAnswer.Entry(
          s"\n  Block ${t.header.number}: ${McpTxText.line(t, deps)}" +
            (if t.actions.isEmpty then "" else s", asks for ${t.actions.map(_.name).mkString(", ")}"),
          ("blockNumber" -> Exact.number(t.header.number.value)) ~
            ("blockHash" -> McpNodeReads.hex(t.header.hash.value)) ~
            ("type" -> t.payment.kind) ~
            McpTxText.lineJson(t) ~
            ("actions" -> Option.when(t.actions.nonEmpty)(t.actions.map(_.name)))
        )
      }
      val shown = McpAnswer.fitting(entries.iterator)
      val more = found.matches > shown.size
      // the first block all matches of which are counted, but for those the cut left out
      val counted = found.next.fold(q.from)(cut => if cut.beforeIndex.isDefined then cut.block else cut.block + 1)
      val whole = found.next.isEmpty
      val exact = whole && found.noBody == 0 && found.noStatus == 0
      val unread = found.next.map { cut =>
        val what = cut.beforeIndex match
          case None                           => s"Blocks ${q.from} to ${cut.block} were"
          case Some(i) if cut.block == q.from => s"Block ${cut.block} below index $i was"
          case Some(i) => s"Blocks ${q.from} to ${cut.block - 1}, and block ${cut.block} below index $i, were"
        val index = cut.beforeIndex.fold("")(i => s", before_index $i")
        val why = if more then " to count what matches there" else ""
        s"$what not read (one call reads at most $MaxBlocks blocks, for ${Budget.toSeconds} s): call again with " +
          s"to_block ${cut.block}$index and from_block ${q.from}$why"
      }
      val (covered, next, rest) =
        if more then
          val last = found.txs(shown.size - 1)
          val block = last.header.number.value
          (
            block,
            Some(q.next(block, Some(last.index))),
            s"More match: call again with to_block $block, before_index ${last.index} and from_block ${q.from} for " +
              "the next ones" :: unread.toList
          )
        else (counted, found.next.map(cut => q.next(cut.block, cut.beforeIndex)), unread.toList)
      val matches =
        s"\nMatches: ${if exact then "" else "at least "}${found.matches} in " +
          (if whole then "the whole range, " else "the part that was read, ") + s"blocks $counted to ${q.to}" +
          q.beforeIndex.fold("")(i => s" (of block ${q.to} only below index $i)")
      McpAnswer(
        s"${shown.size} transaction(s) of ${q.what} in blocks $covered to ${q.to}, newest first (${q.head.place}):" +
          matches + shown.map(_.text).mkString,
        ("fromBlock" -> Exact.number(covered)) ~
          ("toBlock" -> Exact.number(q.to)) ~
          ("matches" -> (("count" -> found.matches) ~ ("exact" -> exact) ~ ("wholeRange" -> whole) ~
            ("fromBlock" -> Exact.number(counted)) ~ ("toBlock" -> Exact.number(q.to)) ~
            ("beforeIndex" -> q.beforeIndex))) ~
          ("transactions" -> shown.map(_.json)) ~
          ("complete" -> (next.isEmpty && exact)) ~
          ("next" -> next) ~
          ("at" -> q.head.json),
        rest ++ List(
          Option.when(shown.isEmpty && next.isEmpty)(
            s"The whole range was searched, blocks ${q.from} to ${q.to}, and no transaction that this node can tell of " +
              "matches"
          ),
          McpTxText.payersNote(found.txs.take(shown.size)),
          Option.when(shown.nonEmpty && q.action.isDefined)(
            "An action is what a transaction asks for: get_transaction says whether it took effect"
          ),
          Option.when(q.outcome.contains(Outcome.Failed) && found.txs.exists(_.frameReceipt.isDefined))(
            "A frame transaction counts as failed where one of its frames did not succeed: what the others did may " +
              "have stayed, which get_transaction says"
          ),
          Option.when(found.noBody > 0)(
            s"This node does not hold ${found.noBody} of the ${found.blocks} blocks read: what they had is not here"
          ),
          Option.when(found.noStatus > 0)(
            s"What became of transactions in ${found.noStatus} of the ${found.blocks} blocks read is not known (their " +
              "receipts are not here, or are of before EIP-658): those are not listed"
          )
        ).flatten ++ q.head.note
      )
