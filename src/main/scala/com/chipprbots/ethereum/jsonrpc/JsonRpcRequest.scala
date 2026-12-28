package com.chipprbots.ethereum.jsonrpc

import org.json4s.DefaultFormats
import org.json4s.Formats
import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JNothing
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.json4s.native.Serialization.write

import com.chipprbots.ethereum.jsonrpc.mcp.McpProtocol

trait SensitiveInformationToString:
  val method: String

  def toStringWithSensitiveInformation: String =
    if !method.contains("personal") then toString
    else "sensitive information"

/** One JSON-RPC request. `id` is `None` for a request with no `id` member, a notification, and `Some(JNull)` for one
  * whose id is null, which is answered: the two are read apart by [[JsonRpcRequest.fromJson]] (B-1000).
  */
case class JsonRpcRequest(jsonrpc: String, method: String, params: Option[JArray], id: Option[JValue])
    extends SensitiveInformationToString:

  /** A request with no `id` member: it is run, and never answered (JSON-RPC 2.0 section 4.1). */
  def isNotification: Boolean = id.isEmpty

  def inspect: String =
    given formats: Formats = DefaultFormats
    "JsonRpcRequest" + (jsonrpc, method, params.map(write(_)), id.map(write(_))).toString

object JsonRpcRequest:

  /** The version every request must name, and every answer carries. */
  val Version: String = "2.0"

  /** How one JSON value reads as a request, the way go-ethereum reads it (rpc/json.go `isCall`, `isNotification`,
    * `hasValidID`; rpc/handler.go `handleCallMsg`), for every transport alike (B-1000):
    *   - `Right(request)`: run it; answer it unless it is a notification.
    *   - `Left(Some(answer))`: not a request; answer -32600 Invalid Request with its id, or with null when it has no id
    *     that can be read (an object or an array). A value that is not an object is one of these, so is an object with
    *     no `"jsonrpc": "2.0"` or no method.
    *   - `Left(None)`: a notification whose params are neither an array nor null. It cannot be run, and a notification
    *     is never answered, so nothing is done.
    *
    * A call whose params are neither an array nor null is answered -32602, as go-ethereum answers "non-array args". An
    * MCP method is the exception (B-1258): the protocol sends its params as an object, which reads as an array of that
    * one object, the form the `mcp` decoders take. json4s's `extract[JsonRpcRequest]` read a missing id and a null id
    * alike, as `None`, so a notification could not be told from a call with a null id.
    */
  def fromJson(json: JValue): Either[Option[JsonRpcResponse], JsonRpcRequest] = read(json, McpProtocol.isMethod)

  /** [[fromJson]] for an endpoint that speaks MCP alone: a method that is not MCP's is there one it does not have, not
    * one with bad params.
    */
  def fromMcpJson(json: JValue): Either[Option[JsonRpcResponse], JsonRpcRequest] = read(json, _ => true)

  private def read(json: JValue, objectParams: String => Boolean): Either[Option[JsonRpcResponse], JsonRpcRequest] =
    json match
      case obj: JObject =>
        // A member named twice is read as its last value, as Go's encoding/json reads it: json4s's `\` would answer
        // both, as an array, and a doubled `params` would be run as a list of the two (B-1000 review).
        def member(name: String): JValue = obj.obj.findLast(_._1 == name).fold[JValue](JNothing)(_._2)
        val id: Option[JValue] = member("id") match
          case JNothing => None
          case v        => Some(v)
        def refuse(error: JsonRpcError, answerId: JValue) =
          Left(Some(JsonRpcResponse(Version, None, Some(error), answerId)))
        id match
          case Some(_: JObject | _: JArray) => refuse(JsonRpcError.InvalidRequest, JNull)
          case _ =>
            val answerId = id.getOrElse(JNull)
            (member("jsonrpc"), member("method")) match
              case (JString(Version), JString(method)) if method.nonEmpty =>
                member("params") match
                  case JNothing | JNull => Right(JsonRpcRequest(Version, method, None, id))
                  case params: JArray   => Right(JsonRpcRequest(Version, method, Some(params), id))
                  case params: JObject if objectParams(method) =>
                    Right(JsonRpcRequest(Version, method, Some(JArray(List(params))), id))
                  case _ if id.isEmpty => Left(None)
                  case _               => refuse(JsonRpcError.InvalidParams("non-array params"), answerId)
              case _ => refuse(JsonRpcError.InvalidRequest, answerId)
      case _ => Left(Some(JsonRpcResponse(Version, None, Some(JsonRpcError.InvalidRequest), JNull)))
