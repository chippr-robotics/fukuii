package com.chipprbots.ethereum.jsonrpc.mcp

import com.typesafe.config.Config

import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.tls.IdentityRules
import com.chipprbots.ethereum.tls.TlsStartupCheck

/** Which transports of the node can serve the `mcp` namespace to somebody (B-1279): what only the MCP tools read is
  * recorded on such a node and on no other.
  */
final case class McpServing(http: Boolean, ws: Boolean, ipc: Boolean):
  def any: Boolean = http || ws || ipc

object McpServing:

  /** Of a node's configuration (the `fukuii` section). */
  def of(config: Config): McpServing =
    val rpc = JsonRpcConfig(config, TlsStartupCheck.KnownApis.toList)
    lazy val granted = grantedByRule(config)
    def serves(enabled: Boolean, tls: Boolean, apis: Seq[String]): Boolean =
      enabled && (apis.contains(McpProtocol.Namespace) || (tls && granted))
    McpServing(
      http = serves(rpc.httpServerConfig.enabled, rpc.httpServerConfig.tlsEnabled, rpc.httpApis),
      ws = serves(rpc.wsServerConfig.enabled, rpc.wsServerConfig.tlsEnabled, rpc.wsApis),
      ipc = serves(rpc.ipcServerConfig.enabled, tls = false, rpc.ipcApis)
    )

  /** Whether a client certificate can be granted `mcp` where the listener's own list leaves it out: by an inline rule,
    * or by a rules file, which is read again while the node runs and may grant it then. Rules that do not parse grant
    * nothing: the node refuses to start on them.
    */
  private def grantedByRule(config: Config): Boolean =
    IdentityRules.file(config).exists(_.isDefined) ||
      IdentityRules
        .parse(config, TlsStartupCheck.KnownApis.toSeq)
        .exists(_.rules.exists(_.rpcApis.contains(McpProtocol.Namespace)))
