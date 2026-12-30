package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Instant

import scala.annotation.tailrec

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.McpDependencies

/** What a tool answers (B-1288): text and, for the tools whose exact values matter, the same facts as a JSON object,
  * both made from one read of the node. The common clients give their model one of the two and drop the other, so each
  * half is complete by itself: what is no plain value (a warning, a limit reached, what is left out and how to get it,
  * whose words something is) is a note, which only this class writes, into both.
  */
final class McpAnswer private (val text: String, val structured: Option[JObject])

object McpAnswer:
  /** What the notes stand under in the text. */
  private[mcp] val NotesHeader: String = "\nNotes:"

  /** The answer of a tool that has a text only. */
  def apply(text: String): McpAnswer = new McpAnswer(text, None)

  /** @param body the facts as text, without the notes, and `json` the same facts */
  def apply(body: String, json: JObject, notes: Iterable[String]): McpAnswer =
    val told = notes.toList.distinct
    val lines = if told.isEmpty then "" else told.map(n => s"\n- $n").mkString(NotesHeader, "", "")
    new McpAnswer(body + lines, Some(json ~ ("notes" -> Option.when(told.nonEmpty)(told))))

  /** About the most characters either half has: a client warns above 10,000 tokens, and may put an answer of 50,000
    * characters into a file its model does not read.
    */
  val MaxChars: Int = 40000

  /** How many of them a list whose length is not known may take. */
  val ListRoom: Int = 34000

  /** One entry of a list, in both forms. */
  final case class Entry(text: String, json: JObject):
    val size: Int = text.length.max(compact(render(json)).length)

  /** The first of `entries` that fit [[ListRoom]] in either form, and the first in any case. */
  def fitting(entries: Iterator[Entry]): Vector[Entry] =
    @tailrec def go(left: Int, taken: Vector[Entry]): Vector[Entry] =
      entries.nextOption() match
        case Some(e) if e.size <= left || taken.isEmpty => go(left - e.size, taken :+ e)
        case _                                          => taken
    go(ListRoom, Vector.empty)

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

  /** Which block that is, on a line. */
  def place: String =
    val made = age.fold("")(a => s", made $a s ago")
    val hash = header.fold("")(h => s", hash ${McpNodeReads.hex(h.hash.value)}")
    s"best block $number$made$hash"

  /** What to make of an old one. */
  def note: Option[String] = Option.when(old)(
    s"The best block is old${age.fold("")(a => s", made $a s ago")}: unless the chain is quiet, this node is not synced " +
      "and lacks what came after"
  )

  /** [[place]] and [[note]], for an answer that has no notes. */
  def text: String = s"$place${note.fold("")(n => s". $n")}"

  def json: JObject =
    ("number" -> Exact.number(number)) ~
      ("hash" -> header.map(h => McpNodeReads.hex(h.hash.value))) ~
      ("time" -> header.map(BlockJson.time)) ~
      ("ageSeconds" -> age.map(Exact.number)) ~
      ("old" -> Option.when(old)(true))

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
    // told once, in the server's instructions: every client pays for the size of tools/list
    val error = List("code" -> bare("string"), "message" -> bare("string"), "next" -> bare("string")) :+
      ("retriable" -> bare("boolean"))
    ("type" -> "object") ~
      ("properties" -> JObject(properties.toList ++ (("notes" -> notes) :: error))) ~
      ("anyOf" -> List[JValue]("required" -> required, "required" -> error.map(_._1)))

  private def notes: JValue = ("type" -> "array") ~ ("items" -> bare("string"))

  private def bare(kind: String): JValue = JObject("type" -> JString(kind))

  def text(description: String): JValue = Schema.prop("string", description)
  def flag(description: String): JValue = Schema.prop("boolean", description)
  def amount(description: String): JValue = text(s"$description, in wei")

  /** [[Exact.number]]. */
  def number(description: String): JValue =
    ("type" -> List("integer", "string")) ~ ("description" -> description)

  private def size: JValue = JObject("type" -> JArray(List(JString("integer"), JString("string"))))

  def list(items: JValue, description: String): JValue =
    ("type" -> "array") ~ ("items" -> items) ~ ("description" -> description)

  def nested(description: String, required: List[String], properties: (String, JValue)*): JValue =
    ("type" -> "object") ~ ("description" -> description) ~ ("properties" -> JObject(properties.toList)) ~
      ("required" -> required)

  /** [[HeadView.json]] and [[BlockJson.at]]. */
  val at: JValue = nested(
    "The block it was read at",
    List("number"),
    "number" -> size,
    "hash" -> bare("string"),
    "time" -> bare("string"),
    "ageSeconds" -> size,
    "old" -> flag("True where the node lacks what came after it")
  )
