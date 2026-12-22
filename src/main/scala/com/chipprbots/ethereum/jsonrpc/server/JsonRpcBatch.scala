package com.chipprbots.ethereum.jsonrpc.server

import org.apache.pekko.http.scaladsl.model.ContentTypes
import org.apache.pekko.http.scaladsl.model.HttpEntity
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Ref

import org.json4s.JNull
import org.json4s.JValue

import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse

/** A JSON-RPC batch as go-ethereum answers it (rpc/handler.go `handleBatch`), for the public HTTP server and the Engine
  * API: at most so many requests, one after another, until a deadline or until the answers are too large together.
  */
object JsonRpcBatch:

  /** @param maxRequests
    *   the most elements a batch may have; 0 for no limit
    * @param maxResponseBytes
    *   the bytes of answers after which no further call is run; 0 for no limit. go-ethereum counts each answer's result
    *   or error; the whole answer is counted here, a few dozen bytes more.
    */
  final case class Limits(maxRequests: Int, maxResponseBytes: Long)

  object Limits:
    /** go-ethereum's `BatchRequestLimit` and `BatchResponseMaxSize` (node/defaults.go). */
    val Public: Limits = Limits(maxRequests = 1000, maxResponseBytes = 25L * 1000 * 1000)

    /** go-ethereum's `engineAPIBatchItemLimit` and `engineAPIBatchResponseSizeLimit` (node/defaults.go). */
    val Engine: Limits = Limits(maxRequests = 2000, maxResponseBytes = 250L * 1000 * 1000)

  /** Whether a batch of `items` is refused unread for its number of elements. */
  def tooLarge(items: List[JValue], limits: Limits): Boolean =
    limits.maxRequests > 0 && items.lengthIs > limits.maxRequests

  /** The answers to a batch's elements, in order, as they go on the wire; none for a notification (B-1000).
    *
    * A batch with too many elements runs none of them: it has one answer, -32600 "batch too large" with the id of its
    * first call. When `deadline` completes, the call in flight is cancelled, or waited for and its answer kept when
    * `cancelInFlight` is false, and every call without an answer is answered -32002 "request timed out"; once the
    * answers pass the size limit, the calls not yet run are answered -32003 "response too large". The answers already
    * computed are kept, the one that passed the limit included, and an element that is not a request keeps its own
    * refusal.
    *
    * Each answer is written out as soon as it is there, so that a batch holds the bytes the limit counts and not the
    * many times larger JSON trees.
    *
    * @param answerOne
    *   runs one element: its answer, or none for a notification
    */
  def answers(
      items: List[JValue],
      limits: Limits,
      deadline: IO[Unit],
      write: JsonRpcResponse => String,
      cancelInFlight: Boolean = true
  )(answerOne: JValue => IO[Option[JsonRpcResponse]]): IO[Vector[ByteString]] =
    def bytes(response: JsonRpcResponse): ByteString = ByteString(write(response))

    if tooLarge(items, limits) then
      val firstId = items.iterator.map(JsonRpcRequest.fromJson).collectFirst {
        case Right(request) if !request.isNotification => request.id.getOrElse(JNull)
      }
      IO(Vector(bytes(JsonRpcResponse("2.0", None, Some(JsonRpcError.BatchTooLarge), firstId.getOrElse(JNull)))))
    else
      Ref.of[IO, Vector[Option[ByteString]]](Vector.empty).flatMap { done =>
        // whether it stopped for the size limit
        def run(rest: List[JValue], size: Long): IO[Boolean] = rest match
          case Nil => IO.pure(false)
          case item :: later =>
            val answering = IO.defer(answerOne(item)).map(_.map(bytes)).flatTap(answer => done.update(_ :+ answer))
            (if cancelInFlight then answering else answering.uncancelable).flatMap { answer =>
              val total = size + answer.fold(0)(_.length)
              if limits.maxResponseBytes > 0 && total > limits.maxResponseBytes then IO.pure(true)
              else run(later, total)
            }

        IO.race(deadline, run(items, 0L)).flatMap { ended =>
          val unanswered = if ended.isLeft then JsonRpcError.RequestTimeout else JsonRpcError.ResponseTooLarge
          done.get.map { answered =>
            answered.flatten ++ items.drop(answered.size).flatMap { item =>
              JsonRpcRequest.fromJson(item) match
                case Left(refusal)                            => refusal.map(bytes)
                case Right(request) if request.isNotification => None
                case Right(request) =>
                  Some(bytes(JsonRpcResponse("2.0", None, Some(unanswered), request.id.getOrElse(JNull))))
            }
          }
        }
      }

  /** The answers as the JSON array a batch is answered with. */
  def entity(answers: Vector[ByteString]): HttpEntity.Strict =
    val separator = ByteString(',')
    val joined = answers.iterator.zipWithIndex.foldLeft(ByteString.newBuilder.addOne('[')) {
      case (array, (answer, i)) =>
        if i > 0 then array.append(separator)
        array.append(answer)
    }
    HttpEntity(ContentTypes.`application/json`, joined.addOne(']').result())
