package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.tailrec
import scala.util.Try

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader

/** Which canonical block was the newest at a moment (B-1288): what `get_block` answers for its argument `time`. */
private[mcp] enum BlockAtTime:

  /** `held` was made at or before the moment and `next` after it. Without `next` it is the best block. */
  case Held(moment: Moment, held: BlockHeader, next: Option[BlockHeader])

  /** `held` was made at the very moment, so it is the one, though the header after it is not here. */
  case AtOnce(moment: Moment, held: BlockHeader)

  /** The chain had not begun. */
  case BeforeGenesis(moment: Moment, genesis: BlockHeader)

  /** The block is one of those between the two, both held. Next to each of them a header is missing on that side. The
    * search does not see every hole, so others between them may be held, the one of the moment among them.
    */
  case NotHere(moment: Moment, before: BlockHeader, after: BlockHeader)

  def moment: Moment

  def block: Option[BlockHeader] = this match
    case Held(_, held, _) => Some(held)
    case AtOnce(_, held)  => Some(held)
    case _                => None

  /** The facts beside the block's own. */
  def text: String =
    def named(h: BlockHeader): String =
      s"#${h.number}, ${McpNodeReads.timestamp(h)}, hash ${McpNodeReads.hex(h.hash.value)}"
    this match
      case Held(_, held, next) =>
        val follower = next.fold("none here yet")(n => s"${named(n)}, ${moment.until(n)} s after that moment")
        s"  Asked For: ${moment.shown}, ${moment.since(held)} s after this block\n  Next Block: $follower"
      case AtOnce(_, held) =>
        s"  Asked For: ${moment.shown}, ${moment.since(held)} s after this block\n  Next Block: its header is not here"
      case BeforeGenesis(_, genesis) =>
        s"No block at ${moment.shown}: the chain had not begun\n  Genesis: ${named(genesis)}"
      case NotHere(_, before, after) =>
        s"Block not found for ${moment.shown}: headers are missing here\n  Held Before: ${named(before)}\n" +
          s"  Held After: ${named(after)}"

  def json: JObject =
    def named(h: BlockHeader): JObject = BlockJson.at(h) ~ ("time" -> BlockJson.time(h))
    this match
      case Held(_, held, next) =>
        "moment" -> (("time" -> moment.iso) ~
          ("secondsAfterBlock" -> Exact.number(moment.since(held))) ~
          ("nextBlock" -> next.map(n => named(n) ~ ("secondsAfterMoment" -> Exact.number(moment.until(n))))))
      case AtOnce(_, held) =>
        "moment" -> (("time" -> moment.iso) ~ ("secondsAfterBlock" -> Exact.number(moment.since(held))))
      case BeforeGenesis(_, genesis) =>
        ("found" -> false) ~ ("moment" -> ("time" -> moment.iso)) ~ ("genesis" -> named(genesis))
      case NotHere(_, before, after) =>
        ("found" -> false) ~ ("moment" -> ("time" -> moment.iso)) ~ ("heldBefore" -> named(before)) ~
          ("heldAfter" -> named(after))

  def notes: List[String] =
    val newest = this match
      case Held(_, held, None) =>
        val why =
          if moment.isToCome then "The moment is still to come by this node's clock: this is the newest block so far"
          else
            "This is the newest block here: if the node is behind, the block of that moment is a later one. See " +
              "mcp_sync_status"
        why :: HeadView(held.number.value, Some(held)).note.toList
      case _ => Nil
    val place = this match
      case Held(_, held, _) if held.number.value == 0 && held.unixTimestamp.toLong == 0 =>
        List("The genesis block carries the time 0, which is not when it was made: the chain began with block 1")
      case _: AtOnce        => List("The header of the next block is not here: see mcp_sync_status")
      case _: BeforeGenesis => List("The chain has no block that old")
      case _: NotHere =>
        List(
          "The block of that moment is between these two. Next to each of them this node lacks headers, though it may " +
            "have some in between. It may still be fetching them, or have started from a later block: see " +
            "mcp_sync_status, or ask another node"
        )
      case _ => Nil
    newest ++ place

  /** The whole answer where there is no block to show. */
  def answer: McpAnswer = McpAnswer(text, json, notes)

/** A moment, in Unix seconds. */
final private[mcp] case class Moment(seconds: Long):
  def iso: String = Instant.ofEpochSecond(seconds).toString
  def shown: String = s"$seconds ($iso)"
  def reached(h: BlockHeader): Boolean = h.unixTimestamp.toUnsignedBigInt <= seconds
  def since(h: BlockHeader): BigInt = BigInt(seconds) - h.unixTimestamp.toUnsignedBigInt
  def until(h: BlockHeader): BigInt = -since(h)
  def isToCome: Boolean = seconds > Instant.now().getEpochSecond

private[mcp] object Moment:
  private val Unix = "([0-9]{1,20})".r
  private val Day = "[0-9]{4}-[0-9]{2}-[0-9]{2}"
  private val Clock = "[0-9]{2}:[0-9]{2}(?::[0-9]{2}(?:\\.[0-9]{1,9})?)?"
  private val Zoned = s"($Day)[Tt ]($Clock) ?(?:([Zz])|([+-][0-9]{2}):?([0-9]{2})?)".r
  private val WithoutZone = s"$Day(?:[Tt ]$Clock)?".r

  /** Seconds to the year 5138: a time in milliseconds is above it, and would be read as one in the far future. */
  private val MaxUnix = BigInt(99999999999L)

  val Forms: String = "Unix seconds, or ISO 8601 with a zone such as 2026-12-29T14:00:00Z or 2026-12-29T14:00+01:00"

  def parse(text: String): Moment = text.trim match
    case Unix(digits) =>
      val seconds = BigInt(digits)
      if seconds > MaxUnix then
        throw new McpArgumentError(s"time $digits is too large for Unix seconds: is it in milliseconds?")
      Moment(seconds.toLong)
    case Zoned(day, clock, utc, hours, minutes) =>
      val zone = if Option(utc).isDefined then "Z" else s"$hours:${Option(minutes).getOrElse("00")}"
      Try(OffsetDateTime.parse(s"${day}T$clock$zone")).toOption
        .fold(refused(text))(t => Moment(t.toEpochSecond))
    case WithoutZone() =>
      throw new McpArgumentError(
        s"time ${McpStratumTools.clean(text, 40)} needs a time of day and a zone: add Z for UTC, or an offset such as " +
          "+01:00. If you do not know which zone is meant, ask the user"
      )
    case _ => refused(text)

  private def refused(text: String): Nothing =
    throw new McpArgumentError(s"not a time: ${McpStratumTools.clean(text, 80)}. Give $Forms")

private[mcp] object BlockAtTime:

  /** The moment `args` ask for with `time`, which stands in place of `block`. A blank argument counts as not given. */
  def asked(args: Option[JValue]): Option[Moment] =
    def stated(key: String): Option[String] = McpNodeReads.text(args, key).filter(_.trim.nonEmpty)
    stated("time").map { time =>
      if stated("block").isDefined then throw new McpArgumentError("give block or time, not both")
      Moment.parse(time)
    }

  /** The most headers one answer reads. A chain of 2^25 blocks takes 25 without a hole and about 80 with one. */
  val MaxReads: Int = 400

  /** How often a search is made where the chain changes under it. */
  private val Tries = 3

  /** Block times rise strictly from parent to child, on ETC as on Ethereum, so the block is found by halving. Two
    * neighbours prove the answer whatever was read before them: one made by the moment, and its child made after it,
    * which is still canonical. The headers here need not be all: a SNAP sync or a checkpoint leaves a hole above the
    * genesis, filled later or never.
    */
  def find(reader: BlockchainReader, moment: Moment, maxReads: Int = MaxReads): BlockAtTime =
    new Search(reader, moment, maxReads).run(Tries)

  final private class Search(reader: BlockchainReader, moment: Moment, maxReads: Int):
    private val reads = new AtomicInteger(0)

    private def header(number: BigInt): Option[BlockHeader] =
      if reads.incrementAndGet() > maxReads then
        throw new McpToolError(
          McpErrorCode.StateNotHeld,
          "too many headers are missing here to find the block of that moment",
          Some("Read check_chain_links, and ask for a block by its number.")
        )
      reader.getBlockHeaderByNumber(number)

    @tailrec def run(tries: Int): BlockAtTime =
      val best = reader.getBestBlockHeader.getOrElse(throw notSynced("the best block"))
      if moment.reached(best) then BlockAtTime.Held(moment, best, None)
      else
        val genesis = header(0).getOrElse(throw notSynced("the genesis block"))
        if !moment.reached(genesis) then BlockAtTime.BeforeGenesis(moment, genesis)
        else
          between(genesis, best) match
            case Some(found)       => found
            case None if tries > 1 => run(tries - 1)
            case None =>
              throw new McpToolError(
                McpErrorCode.Busy,
                "the chain changed during the search, or its blocks there are not linked",
                Some("Make the same call again. If it fails again, read check_chain_links.")
              )

    private def notSynced(what: String) =
      new McpToolError(McpErrorCode.NotSynced, s"the header of $what is not available")

    /** @param low
      *   made by the moment, and `high`, further up, after it
      * @return
      *   None where the chain is no longer the one that was read
      */
    @tailrec private def between(low: BlockHeader, high: BlockHeader): Option[BlockAtTime] =
      if high.number.value == low.number.value + 1 then
        Option.when(high.parentHash == low.hash && isCanonical(high))(BlockAtTime.Held(moment, low, Some(high)))
      else
        val middle = (low.number.value + high.number.value) / 2
        header(middle) match
          case Some(h) if moment.reached(h) => between(h, high)
          case Some(h)                      => between(low, h)
          case None =>
            val under = edge(low, middle)
            val over = edge(high, middle)
            if !moment.reached(under) then between(low, under)
            else if moment.reached(over) then between(over, high)
            else
              Option.when(isCanonical(under) && isCanonical(over)) {
                if moment.since(under) == 0 then BlockAtTime.AtOnce(moment, under)
                else BlockAtTime.NotHere(moment, under, over)
              }

    /** From `held` towards the missing `hole`, a header whose neighbour on that side is missing: with more than one
      * hole not always the last such.
      */
    @tailrec private def edge(held: BlockHeader, hole: BigInt): BlockHeader =
      if (held.number.value - hole).abs <= 1 then held
      else
        val middle = (held.number.value + hole) / 2
        header(middle) match
          case Some(h) => edge(h, hole)
          case None    => edge(held, middle)

    private def isCanonical(h: BlockHeader): Boolean = header(h.number.value).exists(_.hash == h.hash)
