package com.chipprbots.ethereum.stratum.protocol

import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.parseOpt

/** The stratum dialects (spec 031 `contracts/stratum.md`): one port serves each a listener lists, and the first message
  * of a connection picks it (research R-07).
  */
enum Dialect(val label: String):
  case EthProxy extends Dialect("ethproxy")
  case Es1 extends Dialect("es1")

object Dialect:

  /** The dialect a config names (`ethproxy`, `es1`). */
  def parse(name: String): Option[Dialect] = Dialect.values.find(_.label == name.trim.toLowerCase)

  /** What the first message of a connection selects (R-07). */
  enum Detection:
    case Selected(dialect: Dialect)

    /** Anything else: the connection is closed. */
    case Unrecognised

  /** R-07: `eth_submitLogin` or `eth_getWork` selects EthProxy; `mining.subscribe` whose second parameter starts with
    * `EthereumStratum/` selects EthereumStratum/1.0.0; anything else is unrecognised.
    */
  def detect(request: StratumRequest): Detection =
    request.method match
      case "eth_submitLogin" | "eth_getWork" => Detection.Selected(Dialect.EthProxy)
      case "mining.subscribe" =>
        request.params.lift(1) match
          case Some(JString(version)) if version.startsWith("EthereumStratum/") => Detection.Selected(Dialect.Es1)
          case _                                                                => Detection.Unrecognised
      case _ => Detection.Unrecognised

/** One request line as every dialect frames it: a JSON object with an `id`, a `method` and a `params` array. `id` is
  * kept as the JSON value the miner sent, to be echoed (`contracts/stratum.md`); `worker` is EthProxy's optional field.
  */
final case class StratumRequest(id: JValue, method: String, params: List[JValue], worker: Option[String])

object StratumRequest:

  /** The deepest nesting a request may have. A request is a flat object holding one array of scalars; the bound keeps a
    * line of 4 KiB of brackets away from the recursive parser.
    */
  val MaxDepth: Int = 8

  /** Why a line is not a request. `id` is the line's own where it had one, for the reply. */
  final case class Malformed(id: JValue, reason: String)

  /** Parses one line (without its `\n`). A line that is not a JSON object with a string `method`, or whose `params` is
    * present and not an array, is malformed (error -1).
    */
  def parse(line: String): Either[Malformed, StratumRequest] =
    if !shallow(line) then Left(Malformed(JNull, "request nested too deep"))
    else
      parseOpt(line) match
        case Some(obj: JObject) =>
          val fields = obj.obj.toMap
          val id = fields.getOrElse("id", JNull)
          val params = fields.get("params") match
            case None | Some(JNull)  => Right(Nil)
            case Some(JArray(items)) => Right(items)
            case Some(_)             => Left(Malformed(id, "params is not an array"))
          val worker = fields.get("worker").collect { case JString(w) => w }
          (fields.get("method"), params) match
            case (Some(JString(method)), Right(list)) => Right(StratumRequest(id, method, list, worker))
            case (_, Left(malformed))                 => Left(malformed)
            case _                                    => Left(Malformed(id, "no method"))
        case Some(_) => Left(Malformed(JNull, "not a JSON object"))
        case None    => Left(Malformed(JNull, "not JSON"))

  // the nesting of brackets outside strings is at most MaxDepth
  private def shallow(line: String): Boolean =
    var depth = 0
    var deepest = 0
    var inString = false
    var escaped = false
    line.foreach { c =>
      if inString then
        if escaped then escaped = false
        else if c == '\\' then escaped = true
        else if c == '"' then inString = false
      else if c == '"' then inString = true
      else if c == '{' || c == '[' then
        depth += 1
        deepest = deepest.max(depth)
      else if c == '}' || c == ']' then depth -= 1
    }
    deepest <= MaxDepth
