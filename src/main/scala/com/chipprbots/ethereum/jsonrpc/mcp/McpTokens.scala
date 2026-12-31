package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Ref

import scala.annotation.tailrec
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.EthInfoService.CallRequest
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TxArgs
import com.chipprbots.ethereum.vm.AmsterdamGas

/** What a token contract said in one log (B-1288). Any contract can log any of these: it is a claim, but for the first,
  * which no contract can log.
  */
enum TokenEvent:
  /** The protocol's own log of ether that moved (EIP-7708), in the form of an ERC-20 transfer. */
  case EtherTransfer(from: Address, to: Address, wei: BigInt)
  case Erc20Transfer(from: Address, to: Address, amount: BigInt)
  case Erc721Transfer(from: Address, to: Address, id: BigInt)
  case Erc20Approval(owner: Address, spender: Address, amount: BigInt)
  case Erc721Approval(owner: Address, approved: Address, id: BigInt)

  /** ERC-721 and ERC-1155 log it alike: `operator` may move every token `owner` has there. */
  case ApprovalForAll(owner: Address, operator: Address, approved: Boolean)

  /** `items` are the first of the `count` ids with their amounts; one, and no batch, for a TransferSingle. */
  case Erc1155Transfer(
      operator: Address,
      from: Address,
      to: Address,
      batch: Boolean,
      items: Vector[(BigInt, BigInt)],
      count: Int
  )

/** A token's event, the number of its log in the block, and the contract that logged it. */
final case class TokenLog(index: BigInt, token: Address, event: TokenEvent)

/** What of a transaction's logs is token activity.
  *
  * @param shown
  *   the first events, whose lines are [[TokenActivity.MaxLines]] at most; `count` of them there are in all
  * @param undecoded
  *   the logs that carry a token event's topic and not its form
  * @param other
  *   the logs that are of no token event
  */
final case class TokenActivity(shown: Vector[TokenLog], count: Int, undecoded: Int, other: Int):

  /** The tokens whose symbol, and with true whose decimals, would make the shown events plainer: those of ERC-20 and
    * ERC-721, for ERC-1155 has neither.
    */
  def asked: Vector[(Address, Boolean)] =
    shown
      .flatMap { l =>
        l.event match
          case _: TokenEvent.Erc20Transfer | _: TokenEvent.Erc20Approval   => Some(l.token -> true)
          case _: TokenEvent.Erc721Transfer | _: TokenEvent.Erc721Approval => Some(l.token -> false)
          case _                                                           => None
      }
      .distinctBy(_._1)

object TokenActivity:
  import TokenEvent.*

  /** The most lines one answer has, a batch's entries among them, and the most entries of one batch. */
  val MaxLines: Int = 50
  val MaxEntries: Int = 10

  /** An allowance no one means to use up: `2^256 - 1` as most wallets ask for, and whatever is left of it later. */
  val Unlimited: BigInt = BigInt(1) << 255

  private val Zero = Address(0)
  def isZero(a: Address): Boolean = a == Zero

  private def topic(event: String): ByteString = McpAbi.signature(event).hash
  private val Transfer = topic("Transfer(address,address,uint256)")
  private val Approval = topic("Approval(address,address,uint256)")
  private val ForAll = topic("ApprovalForAll(address,address,bool)")
  private val Single = topic("TransferSingle(address,address,address,uint256,uint256)")
  private val Batch = topic("TransferBatch(address,address,address,uint256[],uint256[])")

  /** The same for `get_logs`, which decodes a log by its event's declaration. */
  private[mcp] val BatchEvent =
    "TransferBatch(address indexed operator, address indexed from, address indexed to, uint256[] ids, uint256[] values)"
  private val Topics = Set(Transfer, Approval, ForAll, Single, Batch)

  /** The activity in `logs`, the first of which is number `first` in the block. */
  def of(logs: Seq[TxLogEntry], first: BigInt): TokenActivity =
    val (known, rest) = logs.zipWithIndex.partition((l, _) => l.logTopics.headOption.exists(Topics))
    val events = known.flatMap { (l, i) =>
      etherTransfer(l.loggerAddress, l.logTopics, l.data)
        .orElse(decode(l))
        .map(TokenLog(first + i, l.loggerAddress, _))
    }.toVector
    TokenActivity(fitting(events), events.size, undecoded = known.size - events.size, other = rest.size)

  /** The transfer of ether a log tells of: one of the system address, which has no code and no key, so that only the
    * protocol logs from it.
    */
  private[mcp] def etherTransfer(
      logger: Address,
      topics: Seq[ByteString],
      data: ByteString
  ): Option[EtherTransfer] =
    if logger != AmsterdamGas.SystemAddress then None
    else
      decode(TxLogEntry(logger, topics, data)).collect { case Erc20Transfer(from, to, wei) =>
        EtherTransfer(from, to, wei)
      }

  /** The events that fit in [[MaxLines]]; the last of them may lose entries of its batch to it. */
  private def fitting(events: Vector[TokenLog]): Vector[TokenLog] =
    @tailrec def go(left: Int, rest: Vector[TokenLog], shown: Vector[TokenLog]): Vector[TokenLog] =
      rest match
        case next +: more if left > 0 =>
          val cut = next.event match
            case b: Erc1155Transfer if b.batch => next.copy(event = b.copy(items = b.items.take(left - 1)))
            case _                             => next
          go(left - lines(cut.event), more, shown :+ cut)
        case _ => shown
    go(MaxLines, events, Vector.empty)

  private def lines(event: TokenEvent): Int = event match
    case b: Erc1155Transfer if b.batch => 1 + b.items.size
    case _                             => 1

  /** The event `log` is, by its standard's exact form; None for one that only looks like it. */
  private def decode(log: TxLogEntry): Option[TokenEvent] =
    val topics = log.logTopics
    val data = log.data
    def account(i: Int): Option[Address] =
      topics.lift(i).filter(t => t.size == 32 && t.take(12).forall(_ == 0)).map(t => Address(t.drop(12)))
    def accounts[A](make: (Address, Address) => A): Option[A] =
      for a <- account(1); b <- account(2) yield make(a, b)
    def third: Option[BigInt] = topics.lift(3).filter(_.size == 32).map(unsigned)
    def lone: Option[BigInt] = Option.when(data.size == 32)(unsigned(data))
    val bare = data.isEmpty
    topics.headOption.flatMap {
      case Transfer if topics.size == 3         => lone.flatMap(n => accounts(Erc20Transfer(_, _, n)))
      case Transfer if topics.size == 4 && bare => third.flatMap(id => accounts(Erc721Transfer(_, _, id)))
      case Approval if topics.size == 3         => lone.flatMap(n => accounts(Erc20Approval(_, _, n)))
      case Approval if topics.size == 4 && bare => third.flatMap(id => accounts(Erc721Approval(_, _, id)))
      case ForAll if topics.size == 3 =>
        lone.filter(_ <= 1).flatMap(n => accounts(ApprovalForAll(_, _, n == 1)))
      case Single if topics.size == 4 && data.size == 64 =>
        moved(account(1), account(2), account(3), batch = false, Vector(word(data, 0) -> word(data, 32)), 1)
      case Batch if topics.size == 4 =>
        for
          (ids, count) <- numbers(data, 0)
          (amounts, others) <- numbers(data, 32)
          if count == others
          event <- moved(account(1), account(2), account(3), batch = true, ids.zip(amounts), count)
        yield event
      case _ => None
    }

  private def moved(
      operator: Option[Address],
      from: Option[Address],
      to: Option[Address],
      batch: Boolean,
      items: Vector[(BigInt, BigInt)],
      count: Int
  ): Option[TokenEvent] =
    for o <- operator; f <- from; t <- to yield Erc1155Transfer(o, f, t, batch, items, count)

  private def unsigned(bytes: ByteString): BigInt = BigInt(1, bytes.toArray)
  private def word(data: ByteString, at: Int): BigInt = unsigned(data.slice(at, at + 32))

  /** The first [[MaxEntries]] numbers of the array whose offset stands at `at`, and how many it has. No length or
    * offset is believed that reaches past the data.
    */
  private def numbers(data: ByteString, at: Int): Option[(Vector[BigInt], Int)] =
    for
      start <- Option.when(at + 32 <= data.size)(word(data, at)).filter(_ + 32 <= data.size).map(_.toInt)
      size <- Some(word(data, start)).filter(n => start + 32 + n * 32 <= data.size).map(_.toInt)
    yield (Vector.tabulate(size.min(MaxEntries))(i => word(data, start + 32 + i * 32)), size)

  // ---- as text and as JSON ----------------------------------------------------------------------------------------

  /** The lines under a transaction's log count; nothing where it has no logs. */
  def text(a: TokenActivity, facts: Map[Address, TokenFacts]): String =
    val odd = Option.when(a.undecoded > 0)(s"undecoded: ${a.undecoded} log(s)")
    val all = a.shown.flatMap(l => line(l, facts)) ++ odd
    if all.isEmpty then "" else s"\n  Token Activity: ${a.count} events${all.map(l => s"\n    $l").mkString}"

  /** What to make of it. */
  def notes(a: TokenActivity, facts: Map[Address, TokenFacts]): List[String] =
    val amounts = a.shown
      .filter(_.event match
        case _: Erc20Transfer | _: Erc20Approval => true
        case _                                   => false
      )
      .map(l => facts.get(l.token).flatMap(_.decimals))
    val claims = a.shown.flatMap(l => facts.get(l.token))
    val ether = a.shown.exists(isEther)
    List(
      Option.when(ether)(
        "An ether transfer is logged by the protocol itself (EIP-7708, from the system address): it is no token, and " +
          "the ether did move"
      ),
      Option.when(a.shown.exists(!isEther(_)))(
        "Token events are what the contracts logged: their claim, not proof that a balance moved"
      ),
      Option.when(amounts.nonEmpty)("Token amounts are raw units"),
      Option.when(amounts.exists(_.exists(_ > 0)))(
        "An amount that is scaled rests on the decimals its contract claims"
      ),
      Option.when(amounts.exists(_.isEmpty))("Some tokens' decimals were not read: their amounts are not scaled"),
      Option.when(claims.exists(_.symbol.isDefined))(
        s"A token's symbol is what its contract calls itself, and any contract may take any name: ${OtherParties.Data}"
      ),
      Option.when(a.count > a.shown.size)(
        s"${a.count - a.shown.size} more token events are left out: get_logs with this block as from_block and " +
          "to_block has every log of it"
      ),
      Option.when(a.shown.exists(_.event match
        case e: Erc1155Transfer => e.count > e.items.size
        case _                  => false
      ))(
        "A batch has more ids than are shown: get_logs shows a few hundred of them, with this block as from_block and " +
          s"to_block, before_log one above the log's index, limit 1 and event $BatchEvent"
      ),
      Option.when(a.undecoded > 0)("An undecoded log has a token event's topic, but not the form of its standard")
    ).flatten

  private def isEther(l: TokenLog): Boolean = l.event match
    case _: EtherTransfer => true
    case _                => false

  private def line(l: TokenLog, facts: Map[Address, TokenFacts]): Vector[String] =
    val claimed = facts.get(l.token)
    val token = s"token ${l.token}${claimed.flatMap(_.symbol).fold("")(s => s" (claims to be \"$s\")")}"
    def scaled(n: BigInt): String = n.toString + claimed.flatMap(_.scaled(n)).fold("")(s => s" ($s)")
    def path(from: Address, to: Address): String = s"$token, from $from to $to${mark(from, to)}"
    val (what, entries) = l.event match
      case EtherTransfer(from, to, wei) =>
        (s"ether transfer of $wei wei (${McpNodeReads.coins(wei)} ETH), from $from to $to", Vector())
      case Erc20Transfer(from, to, amount) => (s"ERC-20 transfer of ${scaled(amount)}, ${path(from, to)}", Vector())
      case Erc721Transfer(from, to, id)    => (s"ERC-721 transfer of id $id, ${path(from, to)}", Vector())
      case Erc20Approval(owner, spender, amount) =>
        val how =
          if amount >= Unlimited then s"UNLIMITED ($amount)"
          else if amount == 0 then "0, which takes it back"
          else scaled(amount)
        (s"ERC-20 approval of $how, $token, $owner lets $spender spend", Vector())
      case Erc721Approval(owner, approved, id) =>
        val who = if isZero(approved) then s"$owner takes it back" else s"$owner lets $approved move it"
        (s"ERC-721 approval of id $id, $token, $who", Vector())
      case ApprovalForAll(owner, operator, true) =>
        (s"approval FOR ALL, $token, $owner lets $operator move every token it has there", Vector())
      case ApprovalForAll(owner, operator, false) =>
        (s"approval for all taken back, $token, $owner from $operator", Vector())
      case Erc1155Transfer(by, from, to, false, items, _) =>
        val one = items.map((id, n) => s"id $id, amount $n").mkString
        (s"ERC-1155 transfer of $one, ${path(from, to)}, by $by", Vector())
      case Erc1155Transfer(by, from, to, true, items, count) =>
        val left = if count > items.size then s", ${count - items.size} of them left out" else ""
        (
          s"ERC-1155 batch of $count ids$left, ${path(from, to)}, by $by",
          items.map((id, n) => s"  id $id, amount $n")
        )
    s"log ${l.index}: $what" +: entries

  private def mark(from: Address, to: Address): String =
    (if isZero(from) then " (a mint)" else "") + (if isZero(to) then " (a burn)" else "")

  def json(a: TokenActivity, facts: Map[Address, TokenFacts]): JObject =
    val claimed = facts.toList.map { (token, f) =>
      ("token" -> token.toString) ~ ("claimedSymbol" -> f.symbol) ~ ("claimedDecimals" -> f.decimals)
    }
    ("eventCount" -> a.count) ~
      ("undecodedLogs" -> Some(a.undecoded).filter(_ > 0)) ~
      ("events" -> a.shown.map(l => event(l, facts.get(l.token)))) ~
      ("claimedByTokens" -> Some(claimed).filter(_.nonEmpty))

  private def event(l: TokenLog, claimed: Option[TokenFacts]): JObject =
    def scaled(n: BigInt): JObject = ("amount" -> n.toString) ~ ("scaled" -> claimed.flatMap(_.scaled(n)))
    def of(standard: Option[String], name: String): JObject =
      ("logIndex" -> Exact.number(l.index)) ~ ("event" -> name) ~ ("standard" -> standard) ~
        ("token" -> l.token.toString)
    def path(from: Address, to: Address): JObject =
      ("from" -> from.toString) ~ ("to" -> to.toString) ~
        ("mint" -> Some(true).filter(_ => isZero(from))) ~ ("burn" -> Some(true).filter(_ => isZero(to)))
    l.event match
      case EtherTransfer(from, to, wei) =>
        ("logIndex" -> Exact.number(l.index)) ~ ("event" -> "EtherTransfer") ~ ("standard" -> "EIP-7708") ~
          ("from" -> from.toString) ~ ("to" -> to.toString) ~ ("amountWei" -> Exact.amount(wei)) ~
          ("amount" -> s"${McpNodeReads.coins(wei)} ETH")
      case Erc20Transfer(from, to, n)   => of(Some("ERC-20"), "Transfer") ~ path(from, to) ~ scaled(n)
      case Erc721Transfer(from, to, id) => of(Some("ERC-721"), "Transfer") ~ path(from, to) ~ ("id" -> id.toString)
      case Erc20Approval(owner, spender, n) =>
        of(Some("ERC-20"), "Approval") ~ ("owner" -> owner.toString) ~ ("spender" -> spender.toString) ~
          (if n >= Unlimited then ("amount" -> n.toString) ~ ("unlimited" -> true) else scaled(n))
      case Erc721Approval(owner, approved, id) =>
        of(Some("ERC-721"), "Approval") ~ ("owner" -> owner.toString) ~ ("approved" -> approved.toString) ~
          ("id" -> id.toString)
      case ApprovalForAll(owner, operator, approved) =>
        of(None, "ApprovalForAll") ~ ("owner" -> owner.toString) ~ ("operator" -> operator.toString) ~
          ("approved" -> approved)
      case Erc1155Transfer(by, from, to, batch, items, count) =>
        of(Some("ERC-1155"), if batch then "TransferBatch" else "TransferSingle") ~ path(from, to) ~
          ("operator" -> by.toString) ~
          ("items" -> items.map((id, n) => ("id" -> id.toString) ~ ("amount" -> n.toString))) ~
          ("itemsLeftOut" -> Some(count - items.size).filter(_ > 0))

/** What a token contract says of itself: any contract may call itself anything. */
final case class TokenFacts(symbol: Option[String], decimals: Option[Int]):

  /** `amount` in whole tokens, where the decimals are known and not none. */
  def scaled(amount: BigInt): Option[String] =
    decimals.filter(_ > 0).map(d => McpNodeReads.plain(new java.math.BigDecimal(amount.bigInteger, d)))

/** Reads tokens' symbols and decimals by running the contracts' own code, which may be written to waste the node's
  * time: a few tokens, little gas a call, one reader at a time, a short deadline for all of it, and what is not read by
  * then is left out.
  */
final class TokenReader(
    call: CallRequest => IO[Either[CallFailure, ByteString]],
    deadline: FiniteDuration = TokenReader.Deadline
):
  import TokenReader.*

  private val readers = new OneAtATime(busy = "busy", gaveUp = "gave up", deadline)

  /** The facts of `tokens` (each with whether its decimals are wanted) in the state of block `block`. Never fails. */
  def read(tokens: Vector[(Address, Boolean)], block: ByteString): IO[Map[Address, TokenFacts]] =
    Ref.of[IO, Map[Address, TokenFacts]](Map.empty).flatMap { found =>
      def next(rest: List[(Address, Boolean)]): ServiceResponse[Unit] = rest match
        case Nil => IO.pure(Right(()))
        case (token, wanted) :: more =>
          of(token, wanted, block).flatMap {
            case Left(_)      => IO.pure(Right(())) // no other token's could be read either
            case Right(facts) => found.update(_.updated(token, facts)) *> next(more)
          }
      readers.run(IO.defer(next(tokens.take(MaxTokens).toList))).attempt *> found.get
    }

  /** Left where the state could not be read: the next call would not either. */
  private def of(token: Address, decimals: Boolean, block: ByteString): IO[Either[CallFailure, TokenFacts]] =
    ask(token, Symbol, block).flatMap {
      case Left(e) => IO.pure(Left(e))
      case Right(symbol) if decimals =>
        ask(token, Decimals, block).map(_.map(d => TokenFacts(symbol.flatMap(symbolOf), d.flatMap(decimalsOf))))
      case Right(symbol) => IO.pure(Right(TokenFacts(symbol.flatMap(symbolOf), None)))
    }

  private def ask(token: Address, data: ByteString, block: ByteString): IO[Either[CallFailure, Option[ByteString]]] =
    val message = TxArgs(from = Some(Address(0)), to = Some(token), gas = Some(CallGas), input = Some(data))
    call(CallRequest(message, BlockParam.WithHash(block))).map {
      case Right(returned)                                       => Right(Some(returned))
      case Left(_: CallFailure.Reverted | _: CallFailure.Failed) => Right(None)
      case Left(notRun)                                          => Left(notRun)
    }

private[mcp] object TokenReader:
  val MaxTokens: Int = 4

  /** Of all of it, the wait for a turn to read the state included. */
  val Deadline: FiniteDuration = 2.seconds

  /** A plain token spends about 25,000 on either question, the 21,000 of any transaction among them; one behind a proxy
    * a few thousand more.
    */
  val CallGas: GasAmount = GasAmount(100000)

  val MaxSymbol: Int = 20

  /** More decimals than any token in use has; a claim beyond it would only write long rows of zeros. */
  val MaxDecimals: Int = 36

  private val Symbol = ByteString(Hex.decode("95d89b41"))
  private val Decimals = ByteString(Hex.decode("313ce567"))

  def decimalsOf(returned: ByteString): Option[Int] =
    Option.when(returned.size == 32)(BigInt(1, returned.toArray)).filter(_ <= MaxDecimals).map(_.toInt)

  /** The symbol as an ABI string, or as the 32 bytes some old tokens return; cleaned, short, and without quotes. */
  def symbolOf(returned: ByteString): Option[String] =
    val bytes =
      if returned.size == 32 then Some(returned.takeWhile(_ != 0))
      else if returned.size < 64 then None
      else
        val length = BigInt(1, returned.slice(32, 64).toArray)
        Option.when(BigInt(1, returned.take(32).toArray) == 32 && length <= returned.size - 64)(
          returned.slice(64, 64 + length.toInt.min(MaxSymbol * 8))
        )
    bytes
      .map(b => OtherParties.unquoted(McpStratumTools.clean(b.utf8String, MaxSymbol)).trim)
      .filter(_.nonEmpty)
