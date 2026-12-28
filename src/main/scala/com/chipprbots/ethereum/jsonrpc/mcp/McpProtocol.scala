package com.chipprbots.ethereum.jsonrpc.mcp

import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString

import com.chipprbots.ethereum.jsonrpc.JsonRpcError

/** The Model Context Protocol's method names and revisions, as the node serves them (B-1258).
  *
  * MCP's own methods do not follow the `namespace_method` form of the Ethereum API: they are `initialize`, `ping` and
  * names with a slash (`tools/list`). MCP also sends `params` as an object, by name, where the Ethereum API sends an
  * array: [[isMethod]] is what tells the two apart, for the request reader, the `/mcp` endpoint and the denial counter.
  */
object McpProtocol:

  val Initialize: String = "initialize"
  val Ping: String = "ping"

  /** The name `initialize` had here before B-1258, kept for scripts that call it. */
  val LegacyInitialize: String = "mcp_initialize"

  val ToolsList: String = "tools/list"
  val ToolsCall: String = "tools/call"
  val ResourcesList: String = "resources/list"
  val ResourceTemplatesList: String = "resources/templates/list"
  val ResourcesRead: String = "resources/read"
  val PromptsList: String = "prompts/list"
  val PromptsGet: String = "prompts/get"

  /** The JSON-RPC namespace (`network.rpc.*.apis`) every MCP method belongs to. */
  val Namespace: String = "mcp"

  /** The revisions the node speaks, newest first. All open with the `initialize` handshake; the stateless 2026-07-28
    * revision has none, and a client that speaks both falls back to `initialize`.
    */
  val SupportedVersions: List[String] = List("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

  val LatestVersion: String = SupportedVersions.head

  /** The revision `initialize` answers: the client's where the node speaks it, else the node's latest (MCP lifecycle,
    * "Version Negotiation"); the client then decides whether to go on.
    */
  def negotiate(requested: Option[String]): String =
    requested.filter(SupportedVersions.contains).getOrElse(LatestVersion)

  /** A name with a slash is MCP's: no Ethereum JSON-RPC method has one. */
  def isMethod(method: String): Boolean =
    method == Initialize || method == Ping || method == LegacyInitialize || method.contains('/')

  /** The notifications a client sends: taken, never answered. A closed list, as each name served is a metric's tag. */
  val ClientNotifications: Set[String] = Set(
    "notifications/initialized",
    "notifications/cancelled",
    "notifications/progress",
    "notifications/roots/list_changed"
  )

  /** MCP's code for a resource that is not there (resources, "Error Handling"). */
  def resourceNotFound(message: String, uri: String): JsonRpcError =
    JsonRpcError(-32002, message, Some(JObject("uri" -> JString(uri))))

  /** The HTTP header a client sends with the revision `initialize` agreed on. A request without it is served. */
  val VersionHeader: String = "MCP-Protocol-Version"

  /** The refusal of a [[VersionHeader]] the node does not speak: -32600, a code that tells a client of a later revision
    * to open with `initialize`.
    */
  val unsupportedVersion: JsonRpcError =
    JsonRpcError(-32600, s"unsupported $VersionHeader: this server speaks ${SupportedVersions.mkString(", ")}", None)
