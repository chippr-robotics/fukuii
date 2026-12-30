package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Instant

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.McpDependencies

/** What a tool answers (B-1288): text for a reader and, where exact values matter, the same facts as a JSON object. Both
  * are made from one read of the node. Some clients show their model only one of the two, so neither may lack what the
  * other needs to be understood.
  */
final case class McpAnswer(text: String, structured: Option[JObject] = None)

/** Values in a structured answer. A reader of JSON may hold numbers as floats, which are exact to 2^53 only. */
private[mcp] object Exact:
  private val MaxNumber = (BigInt(1) << 53) - 1

  /** An amount or anything of up to 256 bits: decimal digits in a string, always. */
  def amount(n: BigInt): JValue = JString(n.toString)

  /** A height, a gas figure, a time, a count: a number, or its digits in a string where a reader could round it. */
  def number(n: BigInt): JValue = if n.abs <= MaxNumber then JInt(n) else JString(n.toString)

/** The best block an answer was made at. One read of it serves the whole answer: the head can move between two. */
final private[mcp] case class HeadView(number: BigInt, header: Option[BlockHeader]):
  import HeadView.*

  val age: Option[BigInt] = header.map(McpNodeReads.ageSeconds)

  /** Whether this is not the chain as it is now: what came after the block is not in the answer. */
  val old: Boolean = number == 0 || !age.exists(_ <= OldHead)

  def text: String =
    val made = age.fold("")(a => s", made $a s ago")
    val hash = header.fold("")(h => s", hash ${McpNodeReads.hex(h.hash.value)}")
    val warning =
      if old then ". It is old: unless the chain is quiet, this node is not synced and lacks what came after" else ""
    s"best block $number$made$hash$warning"

  def json: JObject =
    ("number" -> Exact.number(number)) ~
      ("hash" -> header.map(h => McpNodeReads.hex(h.hash.value))) ~
      ("timestamp" -> header.map(h => Exact.number(h.unixTimestamp.toUnsignedBigInt))) ~
      ("ageSeconds" -> age.map(Exact.number)) ~
      ("old" -> old)

private[mcp] object HeadView:
  private val OldHead = 3600

  def apply(deps: McpDependencies): HeadView =
    val header = deps.blockchainReader.getBestBlockHeader
    HeadView(header.fold(deps.blockchainReader.getBestBlockNumber)(_.number.value), header)

private[mcp] object BlockJson:
  /** The block an answer's state is of. */
  def at(h: BlockHeader): JObject =
    ("number" -> Exact.number(h.number.value)) ~ ("hash" -> McpNodeReads.hex(h.hash.value))

  def time(h: BlockHeader): String = Instant.ofEpochSecond(h.unixTimestamp.toLong).toString

/** The schema of a structured answer that always has the same form. The specification exempts no error from it, though
  * clients check none, so each schema takes the form of an error too.
  */
private[mcp] object OutputSchema:

  def apply(required: List[String], properties: (String, JValue)*): JValue =
    val error = List(
      "code" -> text("Of an error: why there is no answer, one of " + McpErrorCode.names),
      "message" -> text("Of an error: what went wrong"),
      "next" -> text("Of an error: what to do about it"),
      "retriable" -> flag("Of an error: whether the same call may work later")
    )
    ("type" -> "object") ~
      ("properties" -> JObject(properties.toList ++ error)) ~
      ("anyOf" -> List[JValue]("required" -> required, "required" -> error.map(_._1)))

  def text(description: String): JValue = Schema.prop("string", description)
  def flag(description: String): JValue = Schema.prop("boolean", description)
  def amount(description: String): JValue = text(s"$description, in wei, decimal digits")

  /** [[Exact.number]]. */
  def number(description: String): JValue =
    ("type" -> List("integer", "string")) ~ ("description" -> description)

  def list(items: JValue, description: String): JValue =
    ("type" -> "array") ~ ("items" -> items) ~ ("description" -> description)

  def nested(description: String, required: List[String], properties: (String, JValue)*): JValue =
    ("type" -> "object") ~ ("description" -> description) ~ ("properties" -> JObject(properties.toList)) ~
      ("required" -> required)

  /** [[HeadView.json]] and [[BlockJson.at]]. */
  val at: JValue = nested(
    "The block it was read at",
    List("number"),
    "number" -> number("Its number"),
    "hash" -> text("Its hash"),
    "timestamp" -> number("When it was made, Unix time"),
    "ageSeconds" -> number("How long ago that was"),
    "old" -> flag("Whether the node lacks what came after it")
  )
