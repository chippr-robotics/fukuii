package com.chipprbots.ethereum.jsonrpc.mcp

import cats.effect.IO
import cats.effect.std.Semaphore

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.vm.EvmConfig

/** `get_block` over a range (B-1311): a short row a block, newest first, and the totals of all that was read, which can
  * be more blocks than have a row. Headers and bodies alone are read: no receipt, no execution, no sender.
  */
private[mcp] object McpBlockList:

  /** The most blocks one call reads. A wider range is answered in parts. */
  val MaxBlocks: Int = 1000

  /** The most blocks a total names that share its value. */
  private[mcp] val MaxNamed: Int = 5

  /** The most runs of blocks that are not here that an answer names. */
  private[mcp] val MaxSpans: Int = 10

  def asked(args: Option[JValue]): Boolean =
    McpNodeReads.text(args, "from_block").isDefined || McpNodeReads.text(args, "to_block").isDefined

  final private case class Query(from: BigInt, to: BigInt, limit: Int, head: HeadView):
    /** The arguments that go on from block `end` over the rest of the range: all of them, so that they do so alone. */
    def next(end: BigInt): JObject =
      ("from_block" -> from.toString) ~ ("to_block" -> end.toString) ~ ("limit" -> limit)

  private def query(args: Option[JValue], deps: McpDependencies, defaultLimit: Int, maxLimit: Int): Query =
    val others = List("block", "time", "offset").filter(McpNodeReads.text(args, _).isDefined) ++
      Option.when(McpNodeReads.flag(args, "transactions"))("transactions=true")
    if others.nonEmpty then
      throw new McpArgumentError(
        s"from_block and to_block list a range of blocks, which takes no ${others.mkString(" and no ")}: for one " +
          "block's transactions call with block alone"
      )
    val limit = McpNodeReads.int(args, "limit", defaultLimit, 1, maxLimit)
    val head = HeadView(deps)
    val (from, to) = McpNodeReads.range(args, deps, head, limit, Finality.named(deps, _))
    Query(from, to, limit, head)

  /** What one header and, where it is here, its body say. */
  final private case class Row(header: BlockHeader, transactions: Option[Int], sinceParent: Option[BigInt]):
    val number: BigInt = header.number.value

    private def percent: Option[String] = Option.when(header.gasLimit.value > 0)(
      Show.decimal(header.gasUsed.value.toDouble * 100 / header.gasLimit.value.toDouble)
    )

    def entry: McpAnswer.Entry =
      McpAnswer.Entry(
        s"\n  Block $number: ${BlockJson.time(header)}" +
          sinceParent.fold("")(s => s" (+$s s)") +
          s", ${transactions.fold("transactions unknown")(n => s"$n tx")}" +
          s", gas ${header.gasUsed} of ${header.gasLimit}" + percent.fold("")(p => s" ($p%)") +
          header.baseFee.fold("")(f => s", base fee $f wei") +
          header.blobGasUsed.fold("")(g => s", blob gas $g"),
        ("number" -> Exact.number(number)) ~
          ("time" -> BlockJson.time(header)) ~
          ("secondsSinceParent" -> sinceParent.map(Exact.number)) ~
          ("transactions" -> transactions) ~
          ("gasUsed" -> Exact.number(header.gasUsed.value)) ~
          ("gasLimit" -> Exact.number(header.gasLimit.value)) ~
          ("percentFull" -> percent) ~
          ("baseFeeWei" -> header.baseFee.map(Exact.amount)) ~
          ("blobGasUsed" -> header.blobGasUsed.map(Exact.number))
      )

  /** One end of a figure: its value, how many blocks have it, and the first of those that were read. */
  final private case class End(value: BigInt, count: Int, blocks: Vector[BigInt]):
    def and(block: BigInt): End =
      copy(count = count + 1, blocks = if blocks.size < MaxNamed then blocks :+ block else blocks)

    def text(unit: String): String =
      val more = if count > blocks.size then s" and ${count - blocks.size} more" else ""
      s"$value$unit in block${if count > 1 then "s" else ""} ${blocks.mkString(", ")}$more"

    def json(value: BigInt => JValue): JObject =
      ("value" -> value(this.value)) ~ ("blockCount" -> count) ~ ("blocks" -> blocks.map(Exact.number))

  /** The highest and the lowest of one figure over the blocks that have it. */
  final private case class Ends(highest: Option[End] = None, lowest: Option[End] = None):
    def add(value: Option[BigInt], block: BigInt): Ends = value.fold(this) { v =>
      def keep(end: Option[End], beats: (BigInt, BigInt) => Boolean): Option[End] = end match
        case Some(e) if e.value == v       => Some(e.and(block))
        case Some(e) if !beats(v, e.value) => end
        case _                             => Some(End(v, 1, Vector(block)))
      Ends(keep(highest, _ > _), keep(lowest, _ < _))
    }

    /** Both ends, or the one figure where every block that has one has the same. */
    def line(label: String, high: String, low: String, unit: String): Option[String] =
      for h <- highest; l <- lowest
      yield
        if h.value != l.value then s"\n  $label: $high ${h.text(unit)}; $low ${l.text(unit)}"
        else if h.count == 1 then s"\n  $label: ${h.text(unit)}"
        else s"\n  $label: ${h.value}$unit, the same in ${h.count} blocks"

    def json(high: String, low: String, value: BigInt => JValue): Option[JObject] =
      for h <- highest; l <- lowest
      yield
        if h.value != l.value then JObject(high -> h.json(value), low -> l.json(value))
        else JObject("all" -> h.json(value))

  /** Blocks that are not here, as runs: they are met from the newest down. */
  final private case class Missing(count: Int = 0, spans: Vector[(BigInt, BigInt)] = Vector.empty):
    def add(n: BigInt): Missing = Missing(
      count + 1,
      spans.lastOption match
        case Some((low, high)) if low == n + 1 => spans.init :+ (n -> high)
        case _                                 => spans :+ (n -> n)
    )

    private def more: Int = (spans.size - MaxSpans).max(0)

    def named: String =
      spans.take(MaxSpans).map((low, high) => if low == high then s"$low" else s"$low to $high").mkString(", ") +
        (if more > 0 then s", and $more more runs of them" else "")

    def json: Option[JObject] = Option.when(count > 0)(
      ("count" -> count) ~
        ("ranges" -> spans.take(MaxSpans).map { (low, high) =>
          ("fromBlock" -> Exact.number(low)) ~ ("toBlock" -> Exact.number(high))
        }) ~
        ("moreRanges" -> Option.when(more > 0)(more))
    )

  /** What was read, newest first: the first `limit` rows, and the totals of all blocks whose header is here. */
  final private case class Read(
      rows: Vector[Row] = Vector.empty,
      blocks: Int = 0,
      headers: Int = 0,
      bodies: Int = 0,
      transactions: Long = 0,
      empty: Int = 0,
      count: Ends = Ends(),
      gas: Ends = Ends(),
      baseFee: Ends = Ends(),
      withoutBaseFee: Int = 0,
      gap: Ends = Ends(),
      noHeader: Missing = Missing(),
      noBody: Missing = Missing(),
      newest: Option[BlockHeader] = None,
      stopped: Option[BigInt] = None
  ):
    def add(row: Row, limit: Int): Read =
      val n = row.number
      val h = row.header
      copy(
        rows = if rows.size < limit then rows :+ row else rows,
        headers = headers + 1,
        bodies = bodies + row.transactions.size,
        transactions = transactions + row.transactions.getOrElse(0),
        empty = empty + row.transactions.count(_ == 0),
        count = count.add(row.transactions.map(BigInt(_)), n),
        gas = gas.add(Some(h.gasUsed.value), n),
        baseFee = baseFee.add(h.baseFee, n),
        withoutBaseFee = withoutBaseFee + (if h.baseFee.isEmpty then 1 else 0),
        gap = gap.add(row.sinceParent, n),
        noBody = if row.transactions.isEmpty then noBody.add(n) else noBody,
        newest = newest.orElse(Some(h))
      )

  private def header(n: BigInt, deps: McpDependencies): Option[BlockHeader] =
    if n < 0 then None else deps.blockchainReader.getBlockHeaderByNumber(n)

  /** The row of `h`, whose parent is `parent` where that header is here. */
  private def row(h: BlockHeader, parent: Option[BlockHeader], deps: McpDependencies): Row =
    if parent.exists(_.hash != h.parentHash) then
      throw new McpToolError(McpErrorCode.Busy, "the chain was reorganised while the range was read")
    // the genesis of several chains carries the time 0, which is no time to measure from
    val since = parent
      .filter(_.unixTimestamp.toLong != 0)
      .map(p => h.unixTimestamp.toUnsignedBigInt - p.unixTimestamp.toUnsignedBigInt)
    Row(h, deps.blockchainReader.getBlockBodyByHash(h.hash).map(_.transactionList.size), since)

  private def read(q: Query, deps: McpDependencies, clock: IO[FiniteDuration]): IO[Read] =
    // `at` is the header of block `n`, read as the parent of the one before
    def go(n: BigInt, at: Option[BlockHeader], so: Read, late: IO[Boolean]): IO[Read] =
      if n < q.from then IO.pure(so)
      else
        late.flatMap { isLate =>
          if so.blocks >= MaxBlocks || (so.blocks > 0 && isLate) then IO.pure(so.copy(stopped = Some(n)))
          else
            IO.blocking {
              val parent = header(n - 1, deps)
              val seen = so.copy(blocks = so.blocks + 1)
              parent -> at.fold(seen.copy(noHeader = seen.noHeader.add(n)))(h =>
                seen.add(row(h, parent, deps), q.limit)
              )
            }.flatMap((parent, next) => go(n - 1, parent, next, late))
        }
    for
      start <- clock
      newest <- IO.blocking(header(q.to, deps))
      all <- go(q.to, newest, Read(), clock.map(_ >= start + FindTransactionsTool.Budget))
    yield all

  def execute(
      args: Option[JValue],
      deps: McpDependencies,
      defaultLimit: Int,
      maxLimit: Int,
      clock: IO[FiniteDuration] = IO.monotonic,
      permits: Semaphore[IO] = FindTransactionsTool.searches
  ): IO[McpAnswer] =
    for
      q <- IO.blocking(query(args, deps, defaultLimit, maxLimit))
      all <- FindTransactionsTool.ifFree(permits)(read(q, deps, clock))
      answer <- IO.blocking(told(q, all, deps))
    yield answer

  private def told(q: Query, all: Read, deps: McpDependencies): McpAnswer =
    val shown = McpAnswer.fitting(all.rows.iterator.map(_.entry))
    // the lowest block that was read, and the lowest the rows speak for
    val low = all.stopped.fold(q.from)(_ + 1)
    val cut = all.headers > shown.size
    val listed = if cut then all.rows(shown.size - 1).number else low
    val next = if cut then Some(listed - 1) else all.stopped

    val held =
      if all.bodies == all.headers then s"${all.transactions} transaction(s), ${all.empty} empty block(s)"
      else if all.bodies == 0 then "transactions unknown"
      else s"${all.transactions} transaction(s), ${all.empty} empty block(s), over ${all.bodies} bodies"
    val totals =
      if all.headers == 0 then s"\nTotals, blocks $low to ${q.to}: none"
      else
        s"\nTotals, blocks $low to ${q.to}: ${all.headers} header(s), $held" + List(
          all.count.line("Transactions", "most", "fewest", ""),
          all.gas.line("Gas Used", "highest", "lowest", ""),
          all.baseFee.line("Base Fee", "highest", "lowest", " wei"),
          all.gap.line("Seconds Since Parent", "longest", "shortest", "")
        ).flatten.mkString
    val totalsJson =
      ("fromBlock" -> Exact.number(low)) ~
        ("toBlock" -> Exact.number(q.to)) ~
        ("headers" -> all.headers) ~
        ("blocksWithBody" -> all.bodies) ~
        ("transactions" -> Option.when(all.bodies > 0)(all.transactions)) ~
        ("emptyBlocks" -> Option.when(all.bodies > 0)(all.empty)) ~
        ("transactionCount" -> all.count.json("highest", "lowest", Exact.number)) ~
        ("gasUsed" -> all.gas.json("highest", "lowest", Exact.number)) ~
        ("baseFeeWei" -> all.baseFee.json("highest", "lowest", Exact.amount)) ~
        ("secondsSinceParent" -> all.gap.json("longest", "shortest", Exact.number))

    val missing = all.noHeader.count > 0 || all.noBody.count > 0
    // where the node's records say its history begins, if that is what the range reaches below
    val heldFrom = Some(deps.blockchainReader.historyRange.current.earliest)
      .filter(first => missing && first > q.from && first <= q.head.number)
    val amsterdam = all.newest.exists { h =>
      val rules = EvmConfig.forBlock(h.number.value, h.unixTimestamp, deps.blockchainConfig)
      rules.eip7778Enabled || rules.eip8037Enabled
    }
    // two ways on where the range is longer than one answer: one for the rows, one for the totals
    val paging = all.stopped match
      case Some(end) if cut =>
        Some(
          s"next (to_block ${listed - 1}) continues the rows and unread (to_block $end) the totals, both from_block " +
            s"${q.from}: add the totals of unread calls to these, never those of next"
        )
      case Some(end) =>
        Some(
          s"next and unread are the same call here, to_block $end and from_block ${q.from}: it continues the rows " +
            "and the totals"
        )
      case None =>
        Option.when(cut)(
          s"next (to_block ${listed - 1}, from_block ${q.from}) continues the rows: the totals here cover those " +
            "blocks already, so do not add the next answer's to them"
        )
    val notes = List(
      paging,
      all.stopped.map(end =>
        s"Blocks ${q.from} to $end were not read and are not in the totals (one call reads at most $MaxBlocks " +
          s"blocks, for ${FindTransactionsTool.Budget.toSeconds} s)"
      ),
      Option.when(all.noHeader.count > 0)(
        s"This node does not hold ${all.noHeader.count} of the ${all.blocks} blocks read, and says nothing of them: " +
          all.noHeader.named
      ),
      Option.when(all.noBody.count > 0)(
        s"Of ${all.noBody.count} block(s) this node holds the header and not the body, so their transactions are not " +
          s"known or counted: ${all.noBody.named}"
      ),
      heldFrom.map(first => s"This node holds the transactions and receipts of the blocks from $first on"),
      Option.when(all.headers > 0 && all.withoutBaseFee > 0)(
        if all.withoutBaseFee == all.headers then "None of these blocks has a base fee"
        else
          val (has, is) = if all.withoutBaseFee == 1 then "has" -> "is" else "have" -> "are"
          s"${all.withoutBaseFee} of these blocks $has no base fee, and $is not in the base fee totals"
      ),
      Option.when(all.headers > 0)(
        "Gas used is the header's figure" + (
          if amsterdam then
            ", which from Amsterdam on is not the sum of what the receipts say was paid (EIP-7778, EIP-8037)"
          else ""
        )
      )
    ).flatten ++ q.head.note
    McpAnswer(
      s"Blocks $listed to ${q.to}, newest first (${q.head.place}):$totals${shown.map(_.text).mkString}",
      ("fromBlock" -> Exact.number(listed)) ~
        ("toBlock" -> Exact.number(q.to)) ~
        ("totals" -> totalsJson) ~
        ("blocks" -> shown.map(_.json)) ~
        ("notHeld" -> Option.when(missing)(
          ("headers" -> all.noHeader.json) ~ ("bodies" -> all.noBody.json) ~
            ("heldFromBlock" -> heldFrom.map(Exact.number))
        )) ~
        ("complete" -> (next.isEmpty && !missing)) ~
        ("next" -> next.map(q.next)) ~
        ("unread" -> all.stopped.map(q.next)) ~
        ("at" -> q.head.json),
      notes
    )
