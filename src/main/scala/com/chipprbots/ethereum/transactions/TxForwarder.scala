package com.chipprbots.ethereum.transactions

import java.util.concurrent.TimeoutException

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.HttpsConnectionContext
import org.apache.pekko.http.scaladsl.model.ContentTypes
import org.apache.pekko.http.scaladsl.model.EntityStreamSizeException
import org.apache.pekko.http.scaladsl.model.HttpEntity
import org.apache.pekko.http.scaladsl.model.HttpMethods
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.model.Uri
import org.apache.pekko.stream.StreamTcpException

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.utils.Logger

/** A bucket of `capacity` tokens refilled at `perSecond` a second, read on `nanoTime`, a monotonic clock (a test gives
  * its own). [[tryTake]] takes one token if there is one.
  */
final class TokenBucket(capacity: Int, perSecond: Int, nanoTime: () => Long):
  require(
    capacity >= 1 && perSecond >= 1,
    s"a token bucket needs capacity and rate of at least 1: $capacity, $perSecond"
  )

  private var tokens: Double = capacity.toDouble
  private var last: Long = nanoTime()

  def tryTake(): Boolean = synchronized {
    val now = nanoTime()
    // a clock read before `last` (two threads, one bucket) refills nothing rather than draining
    val elapsed = math.max(0L, now - last)
    tokens = math.min(capacity.toDouble, tokens + elapsed.toDouble * perSecond / 1e9)
    last = math.max(last, now)
    if tokens >= 1.0 then
      tokens -= 1.0
      true
    else false
  }

/** Sends the transactions a `replica`, `archive` or `sim` process is given to its chain's `ingest` (spec 023 FR-010,
  * `contracts/role-matrix.md` §"Transaction handling"). The process admits nothing itself and never sends a transaction
  * to a peer.
  *
  * The caller's `params` go to the ingest's `eth_sendRawTransaction` as they came, and the ingest's `result` or `error`
  * object (code, message and data) comes back as it went, under the caller's own `id`: a decoding error, a pool refusal
  * and the fenced ingest's -32021 are the ingest's to say. An HTTP status other than 200 with a JSON-RPC answer in its
  * body (the draining ingest's 503) passes too. What the forwarder says itself:
  *   - -32022 when this process's bucket is empty; nothing is sent;
  *   - -32603 "transaction forwarding to the ingest failed: <reason>" when the ingest cannot be reached, does not
  *     answer within `timeout`, or answers something that is not a JSON-RPC response. The transaction may have reached
  *     the ingest's pool; a client resends it, and the pool's duplicate rule answers the second copy. The reason names
  *     no host: the endpoint is the deployment's, and it is logged.
  *
  * @param httpsContext
  *   the TLS client of an `https` endpoint (`fukuii.tx-forward.tls-profile`); `None` for `http`
  */
final class TxForwarder(
    endpoint: Uri,
    maxPerSecond: Int,
    timeout: FiniteDuration,
    httpsContext: Option[HttpsConnectionContext],
    bucket: TokenBucket
)(using system: ActorSystem)
    extends Logger:

  import TxForwarder.*

  def forward(request: JsonRpcRequest): IO[JsonRpcResponse] =
    if !bucket.tryTake() then
      IO {
        TxIngressMetrics.Capped.increment()
        answer(request, Left(JsonRpcError.ForwardRateCapExceeded(maxPerSecond)))
      }
    else
      post(request).map { outcome =>
        outcome match
          case Right(_) => TxIngressMetrics.Answered.increment()
          case Left(_)  => TxIngressMetrics.Failed.increment()
        answer(request, outcome.fold(reason => Left(failed(reason)), identity))
      }

  /** The ingest's answer: `Right(Right(result))` or `Right(Left(its error))`; `Left(reason)` when there is none. */
  private def post(request: JsonRpcRequest): IO[Either[String, Either[JsonRpcError, JValue]]] =
    val body = JsonMethods.compact(
      JsonMethods.render(
        JObject(
          List("jsonrpc" -> JString("2.0"), "method" -> JString(Method)) ++
            request.params.map("params" -> _) :+ ("id" -> JInt(1))
        )
      )
    )
    val http = HttpRequest(HttpMethods.POST, endpoint, entity = HttpEntity(ContentTypes.`application/json`, body))
    val exchange =
      for
        response <- IO.fromFuture(IO(httpsContext match
          case Some(context) => Http().singleRequest(http, context)
          case None          => Http().singleRequest(http)
        ))
        strict <- IO.fromFuture(IO(response.entity.withSizeLimit(MaxAnswerBytes).toStrict(timeout)))
      yield (response.status.intValue, strict.data.utf8String)
    exchange
      .timeout(timeout)
      .map((status, text) => parseAnswer(text).toRight(s"the ingest answered HTTP $status without a JSON-RPC response"))
      .handleError { cause =>
        Left(cause match
          case _: TimeoutException          => s"no answer within ${timeout.toMillis} ms"
          case _: StreamTcpException        => "the ingest could not be reached"
          case _: EntityStreamSizeException => s"the ingest's answer was larger than $MaxAnswerBytes bytes"
          case other                        => s"the request failed (${other.getClass.getSimpleName})"
        )
      }
      .flatTap {
        case Left(reason) => IO(log.warn(s"forwarding $Method to $endpoint: $reason"))
        case Right(_)     => IO.unit
      }

  private def answer(request: JsonRpcRequest, outcome: Either[JsonRpcError, JValue]): JsonRpcResponse =
    JsonRpcResponse(request.jsonrpc, outcome.toOption, outcome.left.toOption, request.id.getOrElse(JNull))

object TxForwarder:

  /** The one method forwarded (FR-010). */
  val Method: String = "eth_sendRawTransaction"

  /** An answer to `eth_sendRawTransaction` is a hash or an error; a larger body is not one. */
  val MaxAnswerBytes: Long = 64L * 1024

  /** -32603, the forwarder's own failure; `reason` names no host. */
  def failed(reason: String): JsonRpcError =
    JsonRpcError(-32603, s"transaction forwarding to the ingest failed: $reason", None)

  /** A JSON-RPC response's `error` object (code, message, data as they came) or its `result`, if `text` is one. */
  private[transactions] def parseAnswer(text: String): Option[Either[JsonRpcError, JValue]] =
    JsonMethods.parseOpt(text).flatMap {
      case answer: JObject =>
        (answer \ "error", answer \ "result") match
          case (JObject(fields), _) =>
            val map = fields.toMap
            (map.get("code"), map.get("message")) match
              case (Some(JInt(code)), Some(JString(message))) if code.isValidInt =>
                Some(Left(JsonRpcError(code.toInt, message, map.get("data").filter(_ != JNothing))))
              case _ => None
          case (_, JNothing) => None
          case (_, result)   => Some(Right(result))
      case _ => None
    }
