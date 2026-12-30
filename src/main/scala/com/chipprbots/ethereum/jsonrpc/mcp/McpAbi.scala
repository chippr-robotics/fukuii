package com.chipprbots.ethereum.jsonrpc.mcp

import java.nio.charset.StandardCharsets

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.crypto.kec256

/** The Solidity contract ABI, for the MCP tools that call contracts and read events (B-1260): a model can name a
  * function, but cannot compute its selector or lay out its arguments.
  *
  * What it decodes comes from a contract, which may answer anything: a decoder's work and output are bounded by
  * [[MaxValues]] and [[MaxText]], whatever lengths and offsets the data claims.
  */
object McpAbi:

  enum AbiType:
    case Uint(bits: Int)
    case Integer(bits: Int)
    case AddressType
    case Bool
    case FixedBytes(size: Int)
    case Bytes
    case Text
    case Sequence(of: AbiType, size: Option[Int])
    case Tuple(of: List[AbiType])

    /** As a signature spells it, which is what is hashed. */
    def canonical: String = this match
      case Uint(b)              => s"uint$b"
      case Integer(b)           => s"int$b"
      case AddressType          => "address"
      case Bool                 => "bool"
      case FixedBytes(n)        => s"bytes$n"
      case Bytes                => "bytes"
      case Text                 => "string"
      case Sequence(t, None)    => s"${t.canonical}[]"
      case Sequence(t, Some(n)) => s"${t.canonical}[$n]"
      case Tuple(ts)            => ts.map(_.canonical).mkString("(", ",", ")")

    def isDynamic: Boolean = this match
      case Bytes | Text | Sequence(_, None) => true
      case Sequence(t, Some(_))             => t.isDynamic
      case Tuple(ts)                        => ts.exists(_.isDynamic)
      case _                                => false

    /** The bytes it takes in place: an offset for a dynamic type. */
    def headSize: Int = if isDynamic then 32
    else
      this match
        case Sequence(t, Some(n)) => t.headSize * n
        case Tuple(ts)            => ts.map(_.headSize).sum
        case _                    => 32

  import AbiType.*

  final case class Param(kind: AbiType, name: Option[String], indexed: Boolean)

  /** A function or an event: `outputs` is None where the signature does not say what is returned. */
  final case class Signature(
      name: String,
      inputs: List[Param],
      outputs: Option[List[Param]],
      anonymous: Boolean = false
  ):
    def canonical: String = s"$name${Tuple(inputs.map(_.kind)).canonical}"
    def hash: ByteString = ByteString(kec256(canonical.getBytes(StandardCharsets.UTF_8)))
    def selector: ByteString = hash.take(4)

  // ---- signatures -------------------------------------------------------------------------------------------------

  private val MaxSignature = 1000
  private val MaxNesting = 8
  private val MaxStaticSize = 1024

  private val Head = """(?s)(?:(?:function|event)\s+)?([A-Za-z_$][A-Za-z0-9_$]*)\s*(\(.*)""".r
  private val Elementary = """(?s)([a-z]+)([0-9]*)((?:\[[0-9]*\])*)(?:\s+(.*))?""".r
  private val AfterTuple = """(?s)((?:\[[0-9]*\])*)\s*(.*)""".r
  private val Dimension = """\[([0-9]*)\]""".r
  private val Modifiers =
    """\b(?:view|pure|external|public|payable|nonpayable|virtual|override|anonymous|returns)\b""".r
  private val Anonymous = """\banonymous\b""".r
  private val ParamWords = Set("calldata", "memory", "storage", "payable")

  /** A signature as Solidity declares it, or bare: `balanceOf(address)`, `balanceOf(address)(uint256)`, `function
    * balanceOf(address owner) view returns (uint256)`, `Transfer(address indexed from, ...)`.
    */
  def signature(text: String): Signature =
    if text.length > MaxSignature then refuse(s"a signature is at most $MaxSignature characters")
    text.trim.stripSuffix(";") match
      case Head(name, rest) =>
        val (inputs, after) = group(rest)
        val returned = Modifiers.replaceAllIn(after, "").trim
        val outputs = Option.when(returned.nonEmpty) {
          if !returned.startsWith("(") then notASignature(text)
          val (outs, trailing) = group(returned)
          if trailing.trim.nonEmpty then notASignature(text)
          params(outs, 0)
        }
        Signature(name, params(inputs, 0), outputs, anonymous = Anonymous.findFirstIn(after).isDefined)
      case _ => notASignature(text)

  private def notASignature(text: String): Nothing =
    refuse(
      s"not a signature: ${McpStratumTools.clean(text, 120)}. Write it as balanceOf(address)(uint256): the name, the " +
        "argument types, then the types returned"
    )

  /** The inside of the parentheses `text` opens with, and what follows them. */
  private def group(text: String): (String, String) =
    val depths = text.iterator
      .scanLeft(0)((depth, c) => if c == '(' then depth + 1 else if c == ')' then depth - 1 else depth)
      .drop(1)
    depths.indexWhere(_ == 0) match
      case -1  => refuse(s"unbalanced parentheses in ${McpStratumTools.clean(text, 120)}")
      case end => (text.slice(1, end), text.drop(end + 1))

  private def params(text: String, nesting: Int): List[Param] =
    if text.trim.isEmpty then Nil else split(text).map(p => param(p.trim, nesting))

  /** `text` at the commas that are inside no parentheses. */
  private def split(text: String): List[String] =
    val parts = List.newBuilder[String]
    var depth = 0
    var start = 0
    text.zipWithIndex.foreach { (c, i) =>
      if c == '(' then depth += 1
      else if c == ')' then depth -= 1
      else if c == ',' && depth == 0 then
        parts += text.slice(start, i)
        start = i + 1
    }
    (parts += text.drop(start)).result()

  private def param(text: String, nesting: Int): Param =
    if nesting > MaxNesting then refuse(s"types nest at most $MaxNesting deep")
    val bare = text.stripPrefix("tuple")
    val (base, dimensions, words) =
      if bare.startsWith("(") then
        val (inner, after) = group(bare)
        after match
          // Solidity has no empty struct; a value of no size would make an array of any length free to claim
          case _ if inner.trim.isEmpty => unknownType(text)
          case AfterTuple(dims, rest)  => (Tuple(params(inner, nesting + 1).map(_.kind)), dims, rest)
          case _                       => unknownType(text)
      else
        text match
          case Elementary(name, size, dims, rest) => (elementary(name, size, text), dims, Option(rest).getOrElse(""))
          case _                                  => unknownType(text)
    val sizes = Dimension.findAllMatchIn(dimensions).map(_.group(1)).toList
    if sizes.sizeIs > MaxNesting then refuse(s"types nest at most $MaxNesting deep")
    val kind = sizes.foldLeft(base: AbiType) { (of, size) =>
      val fixed = Option.when(size.nonEmpty)(size.toIntOption.filter(_ > 0).getOrElse(unknownType(text)))
      // before it is built: a head's size stays far inside an Int
      if fixed.exists(n => n.toLong * of.headSize > MaxStaticSize * 32L) then
        refuse(s"a fixed-size type takes at most $MaxStaticSize words")
      Sequence(of, fixed)
    }
    val named = words.split("\\s+").toList.filter(w => w.nonEmpty && !ParamWords(w))
    Param(kind, named.filterNot(_ == "indexed").headOption.map(McpStratumTools.clean(_, 64)), named.contains("indexed"))

  private def elementary(name: String, size: String, text: String): AbiType =
    def bits: Int =
      if size.isEmpty then 256
      else size.toIntOption.filter(n => n >= 8 && n <= 256 && n % 8 == 0).getOrElse(unknownType(text))
    (name, size) match
      case ("uint", _)     => Uint(bits)
      case ("int", _)      => Integer(bits)
      case ("address", "") => AddressType
      case ("bool", "")    => Bool
      case ("string", "")  => Text
      case ("bytes", "")   => Bytes
      case ("bytes", n)    => FixedBytes(n.toIntOption.filter(s => s >= 1 && s <= 32).getOrElse(unknownType(text)))
      case _               => unknownType(text)

  private def unknownType(text: String): Nothing =
    refuse(
      s"unknown type: ${McpStratumTools.clean(text, 80)}. Use address, bool, string, bytes, bytes1 to bytes32, uint or " +
        "int with 8 to 256 bits, arrays of them, and tuples in parentheses (an enum is uint8, a contract is address)"
    )

  private def refuse(why: String): Nothing = throw new McpArgumentError(why)

  // ---- encoding ---------------------------------------------------------------------------------------------------

  /** The call data of `signature` with `args`: the selector, then the arguments. */
  def encodeCall(signature: Signature, args: List[JValue]): ByteString =
    if args.sizeIs != signature.inputs.size then
      refuse(s"${signature.canonical} takes ${signature.inputs.size} argument(s), and args has ${args.size}")
    signature.selector ++ encodeAll(signature.inputs.map(_.kind), args)

  private def encodeAll(kinds: List[AbiType], values: List[JValue]): ByteString =
    val encoded = kinds.zip(values).map((k, v) => k -> encode(k, v))
    val (heads, tails, _) =
      encoded.foldLeft((ByteString.empty, ByteString.empty, kinds.map(_.headSize).sum)) {
        case ((head, tail, at), (kind, bytes)) =>
          if kind.isDynamic then (head ++ word(at), tail ++ bytes, at + bytes.size)
          else (head ++ bytes, tail, at)
      }
    heads ++ tails

  private def encode(kind: AbiType, value: JValue): ByteString = kind match
    case Uint(bits) =>
      val n = integer(value, kind)
      if n < 0 || n.bitLength > bits then tooLarge(n, kind)
      word(n)
    case Integer(bits) =>
      val n = integer(value, kind)
      if n.bitLength > bits - 1 then tooLarge(n, kind)
      word(n)
    case AddressType =>
      val bytes = hexBytes(value, kind)
      if bytes.size != 20 then mismatch(value, kind)
      leftPad(bytes)
    case Bool =>
      value match
        case JBool(b)         => word(if b then 1 else 0)
        case JString("true")  => word(1)
        case JString("false") => word(0)
        case _                => mismatch(value, kind)
    case FixedBytes(size) =>
      val bytes = hexBytes(value, kind)
      if bytes.size != size then mismatch(value, kind)
      rightPad(bytes)
    case Bytes =>
      val bytes = hexBytes(value, kind)
      word(bytes.size) ++ rightPad(bytes)
    case Text =>
      value match
        case JString(s) =>
          val bytes = ByteString(s.getBytes(StandardCharsets.UTF_8))
          word(bytes.size) ++ rightPad(bytes)
        case _ => mismatch(value, kind)
    case Sequence(of, size) =>
      value match
        case JArray(items) if size.forall(_ == items.size) =>
          val body = encodeAll(items.map(_ => of), items)
          if size.isEmpty then word(items.size) ++ body else body
        case _ => mismatch(value, kind)
    case Tuple(of) =>
      value match
        case JArray(items) if items.sizeIs == of.size => encodeAll(of, items)
        case _                                        => mismatch(value, kind)

  private def tooLarge(n: BigInt, kind: AbiType): Nothing =
    val shown = if n.bitLength > 512 then "a number that long" else McpStratumTools.clean(n.toString, 80)
    refuse(s"$shown does not fit ${kind.canonical}")

  private def mismatch(value: JValue, kind: AbiType): Nothing =
    val shown = value match
      case JString(s)                    => s
      case JInt(n) if n.bitLength <= 512 => n.toString
      case JBool(b)                      => b.toString
      case JArray(a)                     => s"an array of ${a.size}"
      case _                             => "that value"
    val hint = kind match
      case _: Uint | _: Integer   => " (a whole number; give a large one as a string)"
      case AddressType            => " (20 bytes of 0x hex)"
      case _: FixedBytes | Bytes  => " (0x hex)"
      case _: Sequence | _: Tuple => " (a JSON array)"
      case _                      => ""
    refuse(s"${McpStratumTools.clean(shown, 80)} is not a ${kind.canonical}$hint")

  private val Decimal = "-?[0-9]{1,78}".r
  private val Hexadecimal = "0x([0-9a-fA-F]{1,64})".r

  private def integer(value: JValue, kind: AbiType): BigInt = value match
    case JInt(n)                               => n
    case JLong(n)                              => BigInt(n)
    case JString(s) if Decimal.matches(s.trim) => BigInt(s.trim)
    case JString(Hexadecimal(digits))          => BigInt(digits, 16)
    case _                                     => mismatch(value, kind)

  private def hexBytes(value: JValue, kind: AbiType): ByteString = value match
    case JString(s) => bytesOf(s).getOrElse(mismatch(value, kind))
    case _          => mismatch(value, kind)

  /** The bytes `0x` hex names. */
  def bytesOf(text: String): Option[ByteString] =
    val t = text.trim
    if t.startsWith("0x") && t.length % 2 == 0 then Try(ByteString(Hex.decode(t.drop(2)))).toOption else None

  /** 32 bytes, two's complement. */
  def word(n: BigInt): ByteString =
    val bytes = ByteString(n.toByteArray).takeRight(32)
    ByteString(Array.fill[Byte](32 - bytes.size)(if n < 0 then -1 else 0)) ++ bytes

  def leftPad(bytes: ByteString): ByteString = ByteString(new Array[Byte](32 - bytes.size)) ++ bytes

  private def rightPad(bytes: ByteString): ByteString =
    bytes ++ ByteString(new Array[Byte]((32 - bytes.size % 32) % 32))

  // ---- decoding ---------------------------------------------------------------------------------------------------

  /** The most values one answer decodes: nested arrays may point at one another, so few bytes can claim very many. */
  val MaxValues: Int = 1000

  /** The most characters one answer's strings and bytes are shown with, together. */
  val MaxText: Int = 16000

  private class Malformed(why: String) extends Exception(why, null, false, false)

  /** A decoded value, once for the text and the JSON of an answer. */
  enum Value:
    case Number(n: BigInt)
    case Flag(yes: Boolean)

    /** Hex, or what stands for a value that is not there; `cut` as of [[Quoted]]. */
    case Plain(shown: String, cut: String = "")

    /** A contract's string, cleaned; `cut` says how long it was where it is not whole. */
    case Quoted(shown: String, cut: String)

    /** An array or a tuple; `left`, how many of its values are not among `values`, which both forms say in place. */
    case Many(values: List[Value], open: String, close: String, left: Int = 0)

    def text: String = this match
      case Number(n)      => n.toString
      case Flag(yes)      => yes.toString
      case Plain(s, cut)  => s + cut
      case Quoted(s, cut) => OtherParties.inQuotes(s) + cut
      case Many(vs, open, close, left) =>
        (vs.map(_.text) ++ Option.when(left > 0)(s"... $left more left out")).mkString(open, ", ", close)

    /** Numbers as decimal digits in strings, whatever their type's size: one form for a reader to expect. What is left
      * out of an array is counted in an object at its end, which no value of a contract is.
      */
    def json: JValue = this match
      case Number(n)      => JString(n.toString)
      case Flag(yes)      => JBool(yes)
      case Plain(s, cut)  => JString(s + cut)
      case Quoted(s, cut) => JString(s + cut)
      case Many(vs, _, _, left) =>
        JArray(vs.map(_.json) ++ Option.when(left > 0)(JObject("leftOut" -> JInt(left))))

  /** A decoded parameter, with its name where the signature gives one. */
  final case class Decoded(param: Param, value: Value):
    def text: String = param.name.fold(value.text)(n => s"$n = ${value.text}")
    def json: JObject = JObject(
      param.name.map(n => "name" -> JString(n)).toList ++
        List("type" -> JString(param.kind.canonical), "value" -> value.json)
    )

  /** The most characters the decoded values of one answer, or of one log, take in JSON: many small numbers grow far
    * longer as decimal digits than they were.
    */
  val MaxShown: Int = 30000

  /** Decoded values as an answer shows them: `left`, how many after `shown` are not there at all; `whole`, whether
    * nothing is cut anywhere.
    */
  final case class Fitting(shown: List[Decoded], left: Int, whole: Boolean):
    /** The lines of the text. */
    def text: String =
      shown.map(v => s"\n    ${v.text}").mkString + (if left > 0 then s"\n    ... $left more values left out" else "")

  /** What fits [[MaxShown]] of `values`: the first ones, and of a list its first elements. */
  def fitting(values: List[Decoded]): Fitting =
    var left = MaxShown
    var whole = true
    def fit(value: Value): Option[Value] =
      val fits = value match
        case Value.Many(vs, open, close, _) =>
          left -= 3
          Option.when(left >= 0) {
            val shown = vs.iterator.map(fit).takeWhile(_.isDefined).flatten.toList
            Value.Many(shown, open, close, vs.size - shown.size)
          }
        case one =>
          val cut = one match
            case Value.Plain(_, cut)  => cut
            case Value.Quoted(_, cut) => cut
            case _                    => ""
          if cut.nonEmpty then whole = false
          left -= compact(render(one.json)).length + 1
          Option.when(left >= 0)(one)
      if fits.isEmpty then whole = false
      fits
    val shown = values.iterator
      .map { d =>
        left -= 40 // its name and type
        fit(d.value).map(v => d.copy(value = v))
      }
      .takeWhile(_.isDefined)
      .flatten
      .toList
    Fitting(shown, values.size - shown.size, whole)

  /** The values of `params` in `data`, or why `data` does not hold them. */
  def decode(params: List[Param], data: ByteString): Either[String, List[Decoded]] =
    try
      val reader = new Reader(data)
      Right(params.zip(reader.all(params.map(_.kind), 0)).map(Decoded(_, _)))
    catch case e: Malformed => Left(e.getMessage)

  private class Reader(data: ByteString):
    private var values = MaxValues
    private var text = MaxText

    /** The values of `kinds` laid out from `base`, which offsets count from. */
    def all(kinds: List[AbiType], base: Int): List[Value] =
      var at = base
      kinds.map { kind =>
        val value = if kind.isDynamic then one(kind, base + length(at, "offset")) else one(kind, at)
        at += kind.headSize
        value
      }

    private def one(kind: AbiType, at: Int): Value =
      values -= 1
      if values < 0 then throw new Malformed(s"it holds more than $MaxValues values")
      kind match
        case Uint(_)          => Value.Number(BigInt(1, slot(at).toArray))
        case Integer(_)       => Value.Number(BigInt(slot(at).toArray))
        case AddressType      => Value.Plain(McpNodeReads.hex(slot(at).drop(12)))
        case Bool             => Value.Flag(slot(at).exists(_ != 0))
        case FixedBytes(size) => Value.Plain(McpNodeReads.hex(slot(at).take(size)))
        case Bytes =>
          val (fits, cut) = fitting(2, bytes(at))
          Value.Plain(McpNodeReads.hex(fits), cut)
        case Text =>
          val (fits, cut) = fitting(1, bytes(at))
          Value.Quoted(McpStratumTools.clean(fits.utf8String, MaxText), cut)
        case Sequence(of, None) =>
          val size = length(at, "array length")
          if size > values then throw new Malformed(s"it holds more than $MaxValues values")
          Value.Many(all(List.fill(size)(of), at + 32), "[", "]")
        case Sequence(of, Some(size)) =>
          if size > values then throw new Malformed(s"it holds more than $MaxValues values")
          Value.Many(all(List.fill(size)(of), at), "[", "]")
        case Tuple(of) => Value.Many(all(of, at), "(", ")")

    /** What of `b` there is still room to show, and the words that say it was cut. */
    private def fitting(width: Int, b: ByteString): (ByteString, String) =
      val fits = b.take(text / width)
      text -= fits.size * width
      (fits, if fits.size == b.size then "" else s"... (${b.size} bytes)")

    private def bytes(at: Int): ByteString =
      val size = length(at, "length")
      if at + 32L + size > data.size then throw new Malformed("a length reaches past the end of the data")
      data.slice(at + 32, at + 32 + size)

    private def slot(at: Int): ByteString =
      if at < 0 || at + 32L > data.size then throw new Malformed("the data ends too early")
      data.slice(at, at + 32)

    /** An offset or a length: none can be past the data's own size. */
    private def length(at: Int, what: String): Int =
      val n = BigInt(1, slot(at).toArray)
      if n > data.size then throw new Malformed(s"an $what reaches past the end of the data")
      n.toInt

  /** The parameters of a log of `event`, the indexed ones first, or None where its topics and data are not that event's
    * (its signature may not say which parameters are indexed).
    */
  def decodeEvent(event: Signature, topics: Seq[ByteString], data: ByteString): Option[List[Decoded]] =
    val (indexed, plain) = event.inputs.partition(_.indexed)
    if !topics.headOption.contains(event.hash) || topics.size - 1 != indexed.size then None
    else
      val fromTopics = indexed.zip(topics.tail).map { (p, topic) =>
        // an indexed value of more than a word is there as its hash only
        val single = p.kind match
          case Bytes | Text | _: Sequence | _: Tuple => false
          case _                                     => true
        if single then decode(List(p), topic).toOption
        else
          Some(
            List(
              Decoded(
                p.copy(name = p.name.orElse(Some(p.kind.canonical))),
                Value.Plain(s"hash ${McpNodeReads.hex(topic)}")
              )
            )
          )
      }
      for
        first <- Option.when(fromTopics.forall(_.isDefined))(fromTopics.flatten.flatten)
        rest <- decode(plain, data).toOption
      yield first ++ rest
