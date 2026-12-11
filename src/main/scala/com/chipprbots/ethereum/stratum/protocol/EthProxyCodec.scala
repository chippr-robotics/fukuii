package com.chipprbots.ethereum.stratum.protocol

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.domain.Address

/** A stratum error (`contracts/stratum.md` § Common errors). */
final case class StratumError(code: Int, message: String)

object StratumError:
  def other(message: String): StratumError = StratumError(20, message)
  val Stale: StratumError = StratumError(21, "Job not found")
  val Duplicate: StratumError = StratumError(22, "Duplicate share")
  val LowDifficulty: StratumError = StratumError(23, "Low difficulty share")
  val Invalid: StratumError = StratumError(23, "Invalid share")
  def unauthorized(message: String): StratumError = StratumError(24, message)
  val Busy: StratumError = StratumError(26, "Busy")
  def soloLimit(message: String): StratumError = StratumError(27, message)
  def malformed(message: String): StratumError = StratumError(-1, message)

/** The work of a job as EthProxy carries it: `eth_getWork`'s answer and the push (`contracts/stratum.md` § EthProxy).
  *
  * @param shareTarget
  *   the session's share target as 32 bytes, not the network target
  */
final case class EthProxyWork(sealHash: ByteString, seedHash: ByteString, shareTarget: ByteString, height: BigInt)

/** The EthProxy dialect (`contracts/stratum.md` § EthProxy): the core-geth getwork shape over a persistent socket.
  *
  * Requests are read leniently where the contract leaves room: hex with or without `0x`, in either case. Responses are
  * written as the de-facto EthProxy servers write them: `{"id":<the request's id>,"jsonrpc":"2.0","result":…}`, and an
  * error as `"result":null` with `"error":{"code":c,"message":m}`; a new job is pushed with `"id":0`.
  */
object EthProxyCodec:

  /** The requests of the dialect. Every one carries the id it is answered with. */
  sealed trait Request:
    def id: JValue

  /** `eth_submitLogin [address, password?]`, with the worker from `address.worker` or the `worker` field. */
  final case class SubmitLogin(id: JValue, login: Login) extends Request
  final case class GetWork(id: JValue) extends Request

  /** `eth_submitWork [nonce, sealHash, mixDigest, ...]`: 8, 32 and 32 bytes; further params (a worker name some proxies
    * add) are ignored.
    */
  final case class SubmitWork(id: JValue, nonce: ByteString, sealHash: ByteString, mixDigest: ByteString)
      extends Request

  /** `eth_submitHashrate [rate, id]`: the rate the miner reports, if it parses; it is never used for accounting. */
  final case class SubmitHashrate(id: JValue, rate: Option[BigInt]) extends Request

  /** A login: its 20-byte address and its worker name (`default` where none is given). */
  final case class Login(address: Address, worker: String)

  /** A request that cannot be served: its id, and the error it is answered with. */
  final case class Refused(id: JValue, error: StratumError)

  val DefaultWorker: String = "default"

  /** The longest worker name kept; a longer one is cut to it. */
  val MaxWorkerChars: Int = 32
  private val AddressHex = "(?:0[xX])?([0-9a-fA-F]{40})".r

  /** The request of `message`, or the error it is answered with: an unknown method is error 20, a request whose
    * parameters do not have the contract's shape is -1, and a login that is not a valid address or worker is 24.
    */
  def decode(message: StratumRequest): Either[Refused, Request] =
    val id = message.id
    message.method match
      case "eth_submitLogin" =>
        message.params.headOption match
          case Some(JString(login)) =>
            parseLogin(login, message.worker).left.map(why => Refused(id, StratumError.unauthorized(why))).map {
              SubmitLogin(id, _)
            }
          case _ => Left(Refused(id, StratumError.unauthorized("Invalid login")))
      case "eth_getWork" => Right(GetWork(id))
      case "eth_submitWork" =>
        message.params match
          case JString(nonce) :: JString(seal) :: JString(mix) :: _ =>
            (hex(nonce, 8), hex(seal, 32), hex(mix, 32)) match
              case (Some(n), Some(s), Some(m)) => Right(SubmitWork(id, n, s, m))
              case _                           => Left(Refused(id, StratumError.malformed("Malformed PoW result")))
          case _ => Left(Refused(id, StratumError.malformed("Invalid params")))
      case "eth_submitHashrate" =>
        val rate = message.params.headOption.collect { case JString(r) => r }.flatMap(quantity)
        Right(SubmitHashrate(id, rate))
      case other => Left(Refused(id, StratumError.other(s"Method not found: ${other.take(64)}")))

  /** `address`, `0xaddress` or `address.worker`; a `worker` field names the worker when the login does not. The address
    * is 20 bytes of hex in either case (a checksum is accepted, not required); the zero address is refused, as work for
    * it is (B-648). The worker is only a label, so it is never refused: it is made `[A-Za-z0-9._-]{1,32}` by
    * [[workerLabel]] (spec 031 S5, herald).
    */
  def parseLogin(login: String, workerField: Option[String]): Either[String, Login] =
    val trimmed = login.trim
    val (addressPart, workerPart) = trimmed.indexOf('.') match
      case -1 => (trimmed, None)
      // `address.` names no worker: the default, as a login with no dot
      case at => (trimmed.take(at), Some(trimmed.drop(at + 1)).filter(_.nonEmpty))
    for
      address <- addressPart match
        case AddressHex(digits) => Right(Address(ByteString(Hex.decode(digits))))
        case _                  => Left("Invalid login: not a 20-byte address")
      _ <- Either.cond(address != Address(0L), (), "Invalid login: the zero address")
    yield Login(address, workerPart.orElse(workerField.map(_.trim).filter(_.nonEmpty)).fold(DefaultWorker)(workerLabel))

  /** A worker name as a label: each character outside `[A-Za-z0-9._-]` (ASCII only) becomes `_`, and the name is cut to
    * [[MaxWorkerChars]]; an empty one is [[DefaultWorker]]. Miners send long or odd names (a rig id, a NiceHash order
    * name), and the worker counts nothing but statistics, so a login is never refused for it. Names that differ only
    * past the 32nd character or in replaced characters get one label, and WorkerStats then sums them as one worker.
    */
  def workerLabel(name: String): String =
    val label = name.trim
      .take(MaxWorkerChars)
      .map(c =>
        if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-'
        then c
        else '_'
      )
    if label.isEmpty then DefaultWorker else label

  // ── responses ──────────────────────────────────────────────────────────────

  /** A response carrying `result`. */
  def result(id: JValue, result: JValue): String =
    line(JObject("id" -> id, "jsonrpc" -> JString("2.0"), "result" -> result))

  /** A response carrying `error`, with `"result":null`. */
  def error(id: JValue, error: StratumError): String =
    line(
      JObject(
        "id" -> id,
        "jsonrpc" -> JString("2.0"),
        "result" -> JNull,
        "error" -> JObject("code" -> JInt(error.code), "message" -> JString(error.message))
      )
    )

  /** The answer to `eth_getWork`: `[sealHash, seedHash, shareTarget, height]`, each `0x`-hex. */
  def work(id: JValue, work: EthProxyWork): String = result(id, workArray(work))

  /** The push of a new job: the work, with `"id":0` (the de-facto EthProxy push form). */
  def push(work: EthProxyWork): String = result(JInt(0), workArray(work))

  private def workArray(w: EthProxyWork): JArray =
    JArray(
      List(
        JString(prefixed(w.sealHash)),
        JString(prefixed(w.seedHash)),
        JString(prefixed(w.shareTarget)),
        JString("0x" + w.height.toString(16))
      )
    )

  private def line(value: JValue): String = compact(render(value))

  private def prefixed(bytes: ByteString): String = "0x" + Hex.toHexString(bytes.toArray)

  // ASCII hex only: Character.digit takes fullwidth and other Unicode digits, which Hex.decode then throws on
  private def isHexDigit(c: Char): Boolean = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

  // exactly `length` bytes of hex, with or without 0x
  private def hex(text: String, length: Int): Option[ByteString] =
    val digits = text.trim.stripPrefix("0x").stripPrefix("0X")
    Option
      .when(digits.length == length * 2 && digits.forall(isHexDigit))(digits)
      .flatMap(d => Try(ByteString(Hex.decode(d))).toOption)

  // a 0x quantity, as eth_submitHashrate's rate: ASCII hex digits only, so never negative
  private def quantity(text: String): Option[BigInt] =
    val digits = text.trim.stripPrefix("0x").stripPrefix("0X")
    Option
      .when(digits.nonEmpty && digits.length <= 64 && digits.forall(isHexDigit))(digits)
      .flatMap(d => Try(BigInt(d, 16)).toOption)
