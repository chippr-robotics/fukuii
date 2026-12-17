package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST
import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JBool
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JLong
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.jsonrpc.AdminService.*
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder.NoParamsMethodDecoder

object AdminJsonMethodsImplicits extends JsonMethodsImplicits:

  given admin_nodeInfo: (NoParamsMethodDecoder[AdminNodeInfoRequest] & JsonEncoder[AdminNodeInfoResponse]) =
    new NoParamsMethodDecoder(AdminNodeInfoRequest()) with JsonEncoder[AdminNodeInfoResponse]:
      override def encodeJson(t: AdminNodeInfoResponse): JValue =
        ("enode" -> t.enode.map(JString(_)).getOrElse(JNull)) ~
          ("id" -> t.id) ~
          ("ip" -> t.ip.map(JString(_)).getOrElse(JNull)) ~
          ("listenAddr" -> t.listenAddr.map(JString(_)).getOrElse(JNull)) ~
          ("name" -> t.name) ~
          ("ports" -> JObject(t.ports.toList.map { case (k, v) => k -> org.json4s.JsonAST.JInt(v) })) ~
          ("protocols" -> JObject(t.protocols.toList.map { case (k, eth) =>
            k -> JObject(
              "difficulty" -> JString(eth.difficulty),
              "genesis" -> JString(eth.genesis),
              "head" -> JString(eth.head),
              "network" -> JLong(eth.network)
            )
          })) ~
          ("activeFork" -> t.activeFork)

  given admin_peers: (NoParamsMethodDecoder[AdminPeersRequest] & JsonEncoder[AdminPeersResponse]) =
    new NoParamsMethodDecoder(AdminPeersRequest()) with JsonEncoder[AdminPeersResponse]:
      override def encodeJson(t: AdminPeersResponse): JValue =
        JArray(t.peers.toList.map { peer =>
          ("id" -> peer.id) ~
            ("name" -> peer.name) ~
            ("network" -> (("remoteAddress" -> peer.remoteAddress) ~ ("inbound" -> peer.inbound)))
        })

  given admin_addPeer: (JsonMethodDecoder[AdminAddPeerRequest] & JsonEncoder[AdminAddPeerResponse]) =
    new JsonMethodDecoder[AdminAddPeerRequest] with JsonEncoder[AdminAddPeerResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminAddPeerRequest] =
        params match
          case Some(JArray(JString(enodeUrl) :: Nil)) => Right(AdminAddPeerRequest(enodeUrl))
          case _                                      => Left(InvalidParams())

      override def encodeJson(t: AdminAddPeerResponse): JValue = JBool(t.success)

  given admin_removePeer: (JsonMethodDecoder[AdminRemovePeerRequest] & JsonEncoder[AdminRemovePeerResponse]) =
    new JsonMethodDecoder[AdminRemovePeerRequest] with JsonEncoder[AdminRemovePeerResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminRemovePeerRequest] =
        params match
          case Some(JArray(JString(enodeUrl) :: Nil)) => Right(AdminRemovePeerRequest(enodeUrl))
          case _                                      => Left(InvalidParams())

      override def encodeJson(t: AdminRemovePeerResponse): JValue = JBool(t.success)

  /** Besu AdminChangeLogLevel: params[0] = level string, params[1] = optional String[] log filters. Encodes as null on
    * success (Besu returns JsonRpcSuccessResponse with no result value).
    */
  given admin_changeLogLevel
      : (JsonMethodDecoder[AdminChangeLogLevelRequest] & JsonEncoder[AdminChangeLogLevelResponse]) =
    new JsonMethodDecoder[AdminChangeLogLevelRequest] with JsonEncoder[AdminChangeLogLevelResponse]:
      override def decodeJson(
          params: Option[JsonAST.JArray]
      ): Either[JsonRpcError, AdminChangeLogLevelRequest] =
        params match
          case Some(JArray(JString(level) :: Nil)) =>
            Right(AdminChangeLogLevelRequest(level, None))
          case Some(JArray(JString(level) :: JArray(filters) :: Nil)) =>
            val logFilters = filters.collect { case JString(f) => f }
            Right(AdminChangeLogLevelRequest(level, Some(logFilters)))
          case _ => Left(InvalidParams())

      override def encodeJson(t: AdminChangeLogLevelResponse): JValue = JNull

  given admin_datadir: (NoParamsMethodDecoder[AdminDatadirRequest] & JsonEncoder[AdminDatadirResponse]) =
    new NoParamsMethodDecoder(AdminDatadirRequest()) with JsonEncoder[AdminDatadirResponse]:
      override def encodeJson(t: AdminDatadirResponse): JValue = JString(t.datadir)

  given admin_exportChain: (JsonMethodDecoder[AdminExportChainRequest] & JsonEncoder[AdminExportChainResponse]) =
    new JsonMethodDecoder[AdminExportChainRequest] with JsonEncoder[AdminExportChainResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminExportChainRequest] =
        params match
          case Some(JArray(JString(file) :: Nil)) =>
            Right(AdminExportChainRequest(file, None, None))
          case Some(JArray(JString(file) :: first :: Nil)) =>
            extractQuantity(first).map(f => AdminExportChainRequest(file, Some(f), None))
          case Some(JArray(JString(file) :: first :: last :: Nil)) =>
            for
              f <- extractQuantity(first)
              l <- extractQuantity(last)
            yield AdminExportChainRequest(file, Some(f), Some(l))
          case _ => Left(InvalidParams())

      override def encodeJson(t: AdminExportChainResponse): JValue = JBool(t.success)

  given admin_importChain: (JsonMethodDecoder[AdminImportChainRequest] & JsonEncoder[AdminImportChainResponse]) =
    new JsonMethodDecoder[AdminImportChainRequest] with JsonEncoder[AdminImportChainResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminImportChainRequest] =
        params match
          case Some(JArray(JString(file) :: Nil)) => Right(AdminImportChainRequest(file))
          case _                                  => Left(InvalidParams())

      override def encodeJson(t: AdminImportChainResponse): JValue = JBool(t.success)

  given admin_blockIP: (JsonMethodDecoder[AdminBlockIPRequest] & JsonEncoder[AdminBlockIPResponse]) =
    new JsonMethodDecoder[AdminBlockIPRequest] with JsonEncoder[AdminBlockIPResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminBlockIPRequest] =
        params match
          case Some(JArray(JString(ip) :: Nil)) => Right(AdminBlockIPRequest(ip))
          case _                                => Left(InvalidParams())

      override def encodeJson(t: AdminBlockIPResponse): JValue = JBool(t.success)

  given admin_unblockIP: (JsonMethodDecoder[AdminUnblockIPRequest] & JsonEncoder[AdminUnblockIPResponse]) =
    new JsonMethodDecoder[AdminUnblockIPRequest] with JsonEncoder[AdminUnblockIPResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminUnblockIPRequest] =
        params match
          case Some(JArray(JString(ip) :: Nil)) => Right(AdminUnblockIPRequest(ip))
          case _                                => Left(InvalidParams())

      override def encodeJson(t: AdminUnblockIPResponse): JValue = JBool(t.success)

  // Spec 031 S6 (contracts/pool-rpc.md): `[key, durationSeconds, reason?]` and `[key]`
  // the key of admin_stratumBan and admin_stratumUnban: a string, read by the service (BanKey.parse)
  private def stratumBanKey(key: JValue): Either[JsonRpcError, String] = key match
    case JString(k) => Right(k)
    case _          => Left(InvalidParams("key must be a string: ip:<address> or login:<0x address>"))

  given admin_stratumBan: (JsonMethodDecoder[AdminStratumBanRequest] & JsonEncoder[AdminStratumBanResponse]) =
    new JsonMethodDecoder[AdminStratumBanRequest] with JsonEncoder[AdminStratumBanResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminStratumBanRequest] =
        params match
          case Some(JArray(key :: seconds :: rest)) if rest.sizeIs <= 1 =>
            for
              k <- stratumBanKey(key)
              // a number, or a 0x hex quantity as the eth_ methods take one; its range is the service's
              d <- extractQuantity(seconds).left.map(_ =>
                InvalidParams("durationSeconds must be a whole number of seconds, or a 0x hex quantity")
              )
              r <- rest match
                case Nil | List(JNull) => Right(None)
                case List(JString(r))  => Right(Some(r))
                case _                 => Left(InvalidParams("reason must be a string or null"))
            yield AdminStratumBanRequest(k, d, r)
          case _ => Left(InvalidParams("Expected [key, durationSeconds, reason?]: two or three params"))

      override def encodeJson(t: AdminStratumBanResponse): JValue = JBool(t.success)

  given admin_stratumUnban: (JsonMethodDecoder[AdminStratumUnbanRequest] & JsonEncoder[AdminStratumUnbanResponse]) =
    new JsonMethodDecoder[AdminStratumUnbanRequest] with JsonEncoder[AdminStratumUnbanResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminStratumUnbanRequest] =
        params match
          case Some(JArray(key :: Nil)) => stratumBanKey(key).map(AdminStratumUnbanRequest(_))
          case _                        => Left(InvalidParams("Expected [key]: one param"))

      override def encodeJson(t: AdminStratumUnbanResponse): JValue = JBool(t.success)

  // Spec 031 S8 (contracts/pool-rpc.md): `[sessionId]`, `[]` and `[]`
  given admin_stratumKick: (JsonMethodDecoder[AdminStratumKickRequest] & JsonEncoder[AdminStratumKickResponse]) =
    new JsonMethodDecoder[AdminStratumKickRequest] with JsonEncoder[AdminStratumKickResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminStratumKickRequest] =
        params match
          case Some(JArray(JString(id) :: Nil)) => Right(AdminStratumKickRequest(id))
          case Some(JArray(_ :: Nil))           => Left(InvalidParams("sessionId must be a string"))
          case _                                => Left(InvalidParams("Expected [sessionId]: one param"))

      override def encodeJson(t: AdminStratumKickResponse): JValue = JBool(t.success)

  given admin_stratumDrain: (NoParamsMethodDecoder[AdminStratumDrainRequest] & JsonEncoder[AdminStratumDrainResponse]) =
    new NoParamsMethodDecoder(AdminStratumDrainRequest()) with JsonEncoder[AdminStratumDrainResponse]:
      override def encodeJson(t: AdminStratumDrainResponse): JValue = JBool(t.success)

  given admin_stratumResume
      : (NoParamsMethodDecoder[AdminStratumResumeRequest] & JsonEncoder[AdminStratumResumeResponse]) =
    new NoParamsMethodDecoder(AdminStratumResumeRequest()) with JsonEncoder[AdminStratumResumeResponse]:
      override def encodeJson(t: AdminStratumResumeResponse): JValue = JBool(t.success)

  given admin_listBlockedIPs
      : (NoParamsMethodDecoder[AdminListBlockedIPsRequest] & JsonEncoder[AdminListBlockedIPsResponse]) =
    new NoParamsMethodDecoder(AdminListBlockedIPsRequest()) with JsonEncoder[AdminListBlockedIPsResponse]:
      override def encodeJson(t: AdminListBlockedIPsResponse): JValue =
        JArray(t.ips.map(JString(_)))

  // ── Geth-compatible methods ────────────────────────────────────────────────
  // core-geth references: node/api.go AddTrustedPeer/RemoveTrustedPeer, eth/api_admin.go MaxPeers

  given admin_addTrustedPeer
      : (JsonMethodDecoder[AdminAddTrustedPeerRequest] & JsonEncoder[AdminAddTrustedPeerResponse]) =
    new JsonMethodDecoder[AdminAddTrustedPeerRequest] with JsonEncoder[AdminAddTrustedPeerResponse]:
      override def decodeJson(
          params: Option[JsonAST.JArray]
      ): Either[JsonRpcError, AdminAddTrustedPeerRequest] =
        params match
          case Some(JArray(JString(enodeUrl) :: Nil)) => Right(AdminAddTrustedPeerRequest(enodeUrl))
          case _                                      => Left(InvalidParams())
      override def encodeJson(t: AdminAddTrustedPeerResponse): JValue = JBool(t.success)

  given admin_removeTrustedPeer
      : (JsonMethodDecoder[AdminRemoveTrustedPeerRequest] & JsonEncoder[AdminRemoveTrustedPeerResponse]) =
    new JsonMethodDecoder[AdminRemoveTrustedPeerRequest] with JsonEncoder[AdminRemoveTrustedPeerResponse]:
      override def decodeJson(
          params: Option[JsonAST.JArray]
      ): Either[JsonRpcError, AdminRemoveTrustedPeerRequest] =
        params match
          case Some(JArray(JString(enodeUrl) :: Nil)) => Right(AdminRemoveTrustedPeerRequest(enodeUrl))
          case _                                      => Left(InvalidParams())
      override def encodeJson(t: AdminRemoveTrustedPeerResponse): JValue = JBool(t.success)

  // Spec 030 FR-056 (contracts/admin-allowlist.md): one array of enode URIs or node ids.
  given admin_editAllowlist: (JsonMethodDecoder[AdminAllowlistEditRequest] & JsonEncoder[AdminAllowlistEditResponse]) =
    new JsonMethodDecoder[AdminAllowlistEditRequest] with JsonEncoder[AdminAllowlistEditResponse]:
      override def decodeJson(params: Option[JsonAST.JArray]): Either[JsonRpcError, AdminAllowlistEditRequest] =
        params match
          case Some(JArray(JArray(items) :: Nil)) =>
            items
              .foldLeft[Either[JsonRpcError, Vector[String]]](Right(Vector.empty)) {
                case (acc, JString(s)) => acc.map(_ :+ s)
                case (_, other)        => Left(InvalidParams(s"invalid enode or node id: ${other.toString.take(80)}"))
              }
              .map(AdminAllowlistEditRequest(_))
          case _ => Left(InvalidParams("expected one array of enode URIs or node ids"))
      override def encodeJson(t: AdminAllowlistEditResponse): JValue = JBool(t.success)

  given admin_getNodesAllowlist
      : (NoParamsMethodDecoder[AdminGetNodesAllowlistRequest] & JsonEncoder[AdminGetNodesAllowlistResponse]) =
    new NoParamsMethodDecoder(AdminGetNodesAllowlistRequest()) with JsonEncoder[AdminGetNodesAllowlistResponse]:
      override def encodeJson(t: AdminGetNodesAllowlistResponse): JValue =
        JObject(
          "enabled" -> JBool(t.enabled),
          "file" -> t.file.map(JString(_)).getOrElse(JNull),
          "nodes" -> JArray(t.nodes.toList.map { n =>
            JObject(
              "id" -> JString(n.id),
              "enode" -> n.enode.map(JString(_)).getOrElse(JNull),
              "sources" -> JArray(n.sources.toList.map(JString(_)))
            )
          })
        )

  given admin_maxPeers: (JsonMethodDecoder[AdminMaxPeersRequest] & JsonEncoder[AdminMaxPeersResponse]) =
    new JsonMethodDecoder[AdminMaxPeersRequest] with JsonEncoder[AdminMaxPeersResponse]:
      override def decodeJson(
          params: Option[JsonAST.JArray]
      ): Either[JsonRpcError, AdminMaxPeersRequest] =
        params match
          // A value outside Int is refused, not narrowed: 2^32 + 5 would otherwise become 5 (spec 037 S3).
          case Some(JArray(JInt(n) :: Nil)) if n.isValidInt => Right(AdminMaxPeersRequest(n.toInt))
          case _                                            => Left(InvalidParams())
      override def encodeJson(t: AdminMaxPeersResponse): JValue = JBool(t.success)
