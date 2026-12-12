package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.jsonrpc.PoolService.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder.NoParamsMethodDecoder
import com.chipprbots.ethereum.stratum.FoundBlock
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.WorkerSnapshot
import com.chipprbots.ethereum.stratum.events.PoolEventCodec

/** The codec of the `pool` namespace (`contracts/pool-rpc.md`), the `TxPoolJsonMethodsImplicits` pattern.
  *
  * Counts that may pass 2^53 (seqs, difficulties, hash rates) are decimal strings, as in the event stream; addresses
  * and hashes `0x` lowercase hex; times epoch milliseconds. A param of the wrong shape is `-32602`, naming it.
  */
object PoolJsonMethodsImplicits extends JsonMethodsImplicits:

  // a login: 0x and 40 hex digits, never padded (as admin_stratumBan's login: keys)
  private val LoginHex = "0x[0-9a-fA-F]{40}".r

  private def dec(n: BigInt): JString = JString(n.toString)
  private def dec(n: Long): JString = JString(java.lang.Long.toUnsignedString(n))

  given pool_status: (NoParamsMethodDecoder[PoolStatusRequest] & JsonEncoder[PoolStatusResponse]) =
    new NoParamsMethodDecoder(PoolStatusRequest()) with JsonEncoder[PoolStatusResponse]:
      override def encodeJson(t: PoolStatusResponse): JValue = t.status match
        case None => JObject("enabled" -> JBool(false))
        case Some(s) =>
          JObject(
            "enabled" -> JBool(true),
            "listeners" -> JArray(s.listeners.toList.map { l =>
              JObject(
                "addr" -> JString(listenerAddr(l.interface, l.port)),
                "tls" -> JBool(l.tls),
                "dialects" -> JArray(l.dialects.toList.map(_.label).sorted.map(JString(_)))
              )
            }),
            "sessions" -> JLong(s.sessions),
            "workers" -> JInt(s.workers),
            "sharesPerMin" -> JLong(s.sharesPerMin),
            // S8: refusing new connections, by admin_stratumDrain, until admin_stratumResume or a restart
            "draining" -> JBool(s.draining),
            "currentJob" -> s.currentJob.fold[JValue](JNull) { job =>
              JObject(
                "jobId" -> JString(job.id.hex),
                "height" -> JInt(job.height),
                "clean" -> JBool(job.clean),
                "issuedAt" -> JLong(job.issuedAt.toEpochMilli)
              )
            },
            "soloCoinbases" -> JObject("used" -> JLong(s.soloCoinbases._1), "max" -> JLong(s.soloCoinbases._2)),
            // null where events are off by config; while the node opens or closes it, its state alone
            "outbox" -> s.outbox.fold[JValue](s.events match
              case StratumPool.EventsState.Disabled => JNull
              case state                            => JObject("state" -> JString(state.label))
            ) { o =>
              JObject(
                "state" -> JString(s.events.label),
                "oldestSeq" -> dec(o.oldestSeq),
                "nextSeq" -> dec(o.nextSeq),
                "healthy" -> JBool(o.healthy),
                "dropped" -> dec(o.dropped)
              )
            }
          )

  given pool_workers: (JsonMethodDecoder[PoolWorkersRequest] & JsonEncoder[PoolWorkersResponse]) =
    new JsonMethodDecoder[PoolWorkersRequest] with JsonEncoder[PoolWorkersResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, PoolWorkersRequest] =
        options(params, "pool_workers").flatMap { o =>
          for
            login <- o.get("login") match
              case None | Some(JNull)                      => Right(None)
              case Some(JString(s)) if LoginHex.matches(s) => Right(Some(Address(s)))
              case Some(_)                                 => Left(InvalidParams("login: not an address"))
            limit <- count(o, "limit", DefaultLimit, 1, MaxLimit)
            offset <- count(o, "offset", 0, 0, Int.MaxValue)
          yield PoolWorkersRequest(login, limit, offset)
        }

      def encodeJson(t: PoolWorkersResponse): JValue = JArray(t.workers.toList.map(worker))

  given pool_foundBlocks: (JsonMethodDecoder[PoolFoundBlocksRequest] & JsonEncoder[PoolFoundBlocksResponse]) =
    new JsonMethodDecoder[PoolFoundBlocksRequest] with JsonEncoder[PoolFoundBlocksResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, PoolFoundBlocksRequest] =
        options(params, "pool_foundBlocks").flatMap { o =>
          for
            from <- o.get("fromHeight") match
              case None | Some(JNull) => Right(None)
              case Some(v) =>
                extractQuantity(v)
                  .filterOrElse(_ >= 0, InvalidParams())
                  .map(Some(_))
                  .left
                  .map(_ => InvalidParams("fromHeight: not a block number"))
            limit <- count(o, "limit", DefaultLimit, 1, MaxLimit)
          yield PoolFoundBlocksRequest(from, limit)
        }

      def encodeJson(t: PoolFoundBlocksResponse): JValue = JArray(t.blocks.toList.map(foundBlock))

  given pool_bans: (JsonMethodDecoder[PoolBansRequest] & JsonEncoder[PoolBansResponse]) =
    new JsonMethodDecoder[PoolBansRequest] with JsonEncoder[PoolBansResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, PoolBansRequest] =
        options(params, "pool_bans").flatMap { o =>
          for
            limit <- count(o, "limit", DefaultLimit, 1, MaxLimit)
            offset <- count(o, "offset", 0, 0, Int.MaxValue)
          yield PoolBansRequest(limit, offset)
        }

      def encodeJson(t: PoolBansResponse): JValue =
        JArray(t.bans.toList.map { b =>
          JObject("key" -> JString(b.key.toString), "reason" -> JString(b.reason), "until" -> JLong(b.until))
        })

  given pool_events: (JsonMethodDecoder[PoolEventsRequest] & JsonEncoder[PoolEventsResponse]) =
    new JsonMethodDecoder[PoolEventsRequest] with JsonEncoder[PoolEventsResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, PoolEventsRequest] = params match
        case Some(JArray(from :: rest)) if rest.size <= 1 =>
          for
            fromSeq <- seqOf(from).toRight(InvalidParams("fromSeq: a decimal string within 0 and 9223372036854775807"))
            limit <- rest.headOption.filter(_ != JNull) match
              case None                                     => Right(DefaultLimit)
              case Some(JInt(n)) if n >= 1 && n <= MaxLimit => Right(n.toInt)
              case Some(_) => Left(InvalidParams(s"limit: a number within 1 and $MaxLimit"))
          yield PoolEventsRequest(fromSeq, limit)
        case _ => Left(InvalidParams("pool_events takes [fromSeq, limit?]"))

      // the stored envelopes as they are: byte-identical to the stream's
      def encodeJson(t: PoolEventsResponse): JValue =
        JObject(
          "events" -> JArray(t.page.events.toList.map(e => org.json4s.native.JsonMethods.parse(e.json))),
          "nextSeq" -> dec(t.page.nextSeq),
          "oldestSeq" -> dec(t.page.oldestSeq)
        )

  /** `host:port`, an IPv6 literal as `[v6]:port`. */
  def listenerAddr(interface: String, port: Int): String =
    if interface.contains(':') && !interface.startsWith("[") then s"[$interface]:$port" else s"$interface:$port"

  /** A seq: a decimal string only, at most `Long.MaxValue` (a JSON number, or a larger value, is -32602). */
  def seqOf(value: JValue): Option[Long] = value match
    case JString(s) if s.nonEmpty && s.length <= 19 && s.forall(c => c >= '0' && c <= '9') => s.toLongOption
    case _                                                                                 => None

  private def worker(w: WorkerSnapshot): JValue =
    JObject(
      "login" -> JString(w.login.toString),
      "worker" -> JString(w.worker),
      "sessions" -> JInt(w.sessions),
      "accepted" -> JLong(w.accepted),
      "stale" -> JLong(w.stale),
      "invalid" -> JLong(w.invalid),
      "lastShareAt" -> w.lastShareAt.fold[JValue](JNull)(JLong(_)),
      "shareDifficulty" -> dec(w.shareDifficulty),
      "hashrateEstimate" -> dec(w.hashrateEstimate)
    )

  private def foundBlock(b: FoundBlock): JValue =
    JObject(
      "blockHash" -> JString(PoolEventCodec.hexOf(b.blockHash)),
      "height" -> JInt(b.height),
      "login" -> JString(b.login.toString),
      "worker" -> JString(b.worker),
      "status" -> JString(b.statusLabel),
      "depth" -> JLong(b.depth),
      "foundAt" -> JLong(b.foundAt)
    )

  // `[]`, `[null]` or `[{ ... }]`: the options object's fields
  private def options(params: Option[JArray], method: String): Either[JsonRpcError, Map[String, JValue]] =
    params match
      case None | Some(JArray(Nil)) | Some(JArray(JNull :: Nil)) => Right(Map.empty)
      case Some(JArray((o: JObject) :: Nil))                     => Right(o.obj.toMap)
      case _                                                     => Left(InvalidParams(s"$method takes [{ ... }]"))

  private def count(o: Map[String, JValue], key: String, default: Int, min: Int, max: Int): Either[JsonRpcError, Int] =
    o.get(key) match
      case None | Some(JNull)                    => Right(default)
      case Some(JInt(n)) if n >= min && n <= max => Right(n.toInt)
      case Some(_)                               => Left(InvalidParams(s"$key: a number within $min and $max"))
