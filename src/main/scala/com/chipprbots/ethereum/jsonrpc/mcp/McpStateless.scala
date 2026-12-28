package com.chipprbots.ethereum.jsonrpc.mcp

import java.nio.charset.StandardCharsets
import java.util.Base64

import scala.util.Try

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse

/** The stateless revision of the Model Context Protocol, 2026-07-28 (B-1259), served beside the revisions that open
  * with `initialize`.
  *
  * It has no handshake: each request names its revision and the client's capabilities in `params._meta`, and over HTTP
  * repeats part of the body in headers. The reads behind it are those of the earlier revisions. This object holds what
  * differs: which requests are of this revision ([[applies]]), what one must carry ([[check]], [[checkHeaders]]), and
  * what its answer adds ([[complete]]).
  */
object McpStateless:

  val Version: String = "2026-07-28"

  val VersionKey: String = "io.modelcontextprotocol/protocolVersion"
  val CapabilitiesKey: String = "io.modelcontextprotocol/clientCapabilities"
  val ServerInfoKey: String = "io.modelcontextprotocol/serverInfo"

  /** The headers that repeat the body's method, and its `name` or `uri`. */
  val MethodHeader: String = "Mcp-Method"
  val NameHeader: String = "Mcp-Name"

  /** Every revision the node speaks, as `server/discover` and [[unsupported]] list them. */
  val AllVersions: List[String] = Version :: McpProtocol.SupportedVersions

  /** The methods of this revision the node has; `initialize` and `ping` are not among them. */
  private val Methods: Set[String] = Set(
    McpProtocol.Discover,
    McpProtocol.ToolsList,
    McpProtocol.ToolsCall,
    McpProtocol.ResourcesList,
    McpProtocol.ResourceTemplatesList,
    McpProtocol.ResourcesRead,
    McpProtocol.PromptsList,
    McpProtocol.PromptsGet
  )

  /** The parameter [[NameHeader]] repeats, for the methods that must send it. */
  private val NamedBy: Map[String, String] =
    Map(McpProtocol.ToolsCall -> "name", McpProtocol.PromptsGet -> "name", McpProtocol.ResourcesRead -> "uri")

  private def member(json: JValue, name: String): JValue = json match
    case JObject(fields) => fields.findLast(_._1 == name).fold[JValue](JNothing)(_._2)
    case _               => JNothing

  private def param(request: JsonRpcRequest, name: String): JValue = request.params match
    case Some(JArray(params :: Nil)) => member(params, name)
    case _                           => JNothing

  private def declared(request: JsonRpcRequest): JValue = member(param(request, "_meta"), VersionKey)

  private def isEarlier(version: String): Boolean = McpProtocol.SupportedVersions.contains(version)

  /** Whether `request`, sent with `versionHeader` where it came over HTTP, is to be read by this revision's rules. One
    * that names no revision, or an earlier one, is not, and is served as before. One that names a revision the node
    * does not know is: [[check]] refuses it with the list of those it does.
    */
  def applies(request: JsonRpcRequest, versionHeader: Option[String] = None): Boolean =
    request.method == McpProtocol.Discover || versionHeader.exists(!isEarlier(_)) || (declared(request) match
      case JString(version) => !isEarlier(version)
      case JNothing         => false
      case _                => true
    )

  /** Whether the node has the method of a request that [[applies]]. */
  def serves(request: JsonRpcRequest): Boolean = Methods.contains(request.method)

  /** What the body must carry on every transport: a revision the node speaks and the client's capabilities. */
  def check(request: JsonRpcRequest): Either[JsonRpcError, Unit] =
    declaredVersion(request).flatMap(checkBody(request, _))

  /** [[check]], and that the HTTP headers are there and say what the body says: a gateway acts on the headers and the
    * node on the body, and the two must not be told different things.
    */
  def checkHeaders(request: JsonRpcRequest, header: String => Option[String]): Either[JsonRpcError, Unit] =
    for
      version <- declaredVersion(request)
      _ <- matches(McpProtocol.VersionHeader, header(McpProtocol.VersionHeader), version)
      _ <- checkBody(request, version)
      _ <- matches(MethodHeader, header(MethodHeader), request.method)
      _ <- NamedBy.get(request.method).map(param(request, _)) match
        case Some(JString(name)) => decoded(header(NameHeader)).flatMap(matches(NameHeader, _, name))
        case _                   => Right(()) // no such header, or no name in the body, which the method itself refuses
    yield ()

  private def declaredVersion(request: JsonRpcRequest): Either[JsonRpcError, String] = declared(request) match
    case JString(version) => Right(version)
    case _                => Left(JsonRpcError.InvalidParams(s"_meta must carry $VersionKey"))

  private def checkBody(request: JsonRpcRequest, version: String): Either[JsonRpcError, Unit] =
    if version != Version && !isEarlier(version) then Left(unsupported(version))
    else if request.id.contains(JNull) then Left(JsonRpcError.InvalidRequest)
    else
      member(param(request, "_meta"), CapabilitiesKey) match
        case _: JObject => Right(())
        case _          => Left(JsonRpcError.InvalidParams(s"_meta must carry $CapabilitiesKey"))

  private def matches(name: String, header: Option[String], body: String): Either[JsonRpcError, Unit] = header match
    case Some(`body`) => Right(())
    case Some(other)  => Left(headerMismatch(s"$name header value '${clean(other)}' does not match '${clean(body)}'"))
    case None         => Left(headerMismatch(s"the $name header is required"))

  private val Encoded = """=\?base64\?(.*)\?=""".r

  /** A name that is not plain ASCII is sent as `=?base64?...?=`. */
  private def decoded(header: Option[String]): Either[JsonRpcError, Option[String]] = header match
    case Some(Encoded(text)) =>
      Try(new String(Base64.getDecoder.decode(text), StandardCharsets.UTF_8)).toEither.left
        .map(_ => headerMismatch(s"the $NameHeader header is not valid base64"))
        .map(Some(_))
    case plain => Right(plain)

  private def clean(text: String): String = McpStratumTools.clean(text, 128)

  /** `HeaderMismatch`. */
  private def headerMismatch(why: String): JsonRpcError = JsonRpcError(-32020, s"Header mismatch: $why", None)

  /** `UnsupportedProtocolVersion`: the client picks one of `supported`. */
  def unsupported(requested: String): JsonRpcError =
    JsonRpcError(
      -32022,
      "Unsupported protocol version",
      Some(("supported" -> AllVersions) ~ ("requested" -> McpStratumTools.clean(requested, 64)))
    )

  /** How long a client may keep the lists, which change only with the node's version or configuration. */
  private val ListTtlMs: Long = 3600000L

  /** The caching hints of a method's result. A list is the same for every caller. A resource is the node's state now,
    * and names its peers: it is not to be kept, nor shared between callers.
    */
  private def caching(method: String): List[JField] = method match
    case McpProtocol.Discover | McpProtocol.ToolsList | McpProtocol.PromptsList | McpProtocol.ResourcesList |
        McpProtocol.ResourceTemplatesList =>
      List("ttlMs" -> JLong(ListTtlMs), "cacheScope" -> JString("public"))
    case McpProtocol.ResourcesRead => List("ttlMs" -> JLong(0), "cacheScope" -> JString("private"))
    case _                         => Nil

  /** The answer of an earlier revision's handler, as this one has it: a result says that it is complete, who answers,
    * and how long it may be kept; a resource that is not there is -32602, the earlier code being retired.
    */
  def complete(method: String, serverInfo: JValue, response: JsonRpcResponse): JsonRpcResponse =
    response.copy(
      result = response.result.map {
        case JObject(fields) =>
          JObject(
            fields ++ caching(method) ++ List[JField](
              "resultType" -> JString("complete"),
              "_meta" -> JObject(ServerInfoKey -> serverInfo)
            )
          )
        case other => other
      },
      error = response.error.map {
        case e if e.code == McpProtocol.ResourceNotFoundCode => e.copy(code = JsonRpcError.InvalidParams().code)
        case e                                               => e
      }
    )
