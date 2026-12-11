package com.chipprbots.ethereum.stratum.protocol

import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login

/** The EthereumStratum/1.0.0 dialect, NiceHash's (spec 031 `contracts/stratum.md` § EthereumStratum/1.0.0, research
  * R-08, R-09).
  *
  *   - `mining.subscribe ["<agent>", "EthereumStratum/1.0.0"]` → `[["mining.notify", "<16-byte hex>",
  *     "EthereumStratum/1.0.0"], "<extranonce hex>"]`; another protocol version is error 20, and the connection closes.
  *   - `mining.extranonce.subscribe []` → `true`: the session may be sent `mining.set_extranonce`.
  *   - `mining.authorize ["<address>.<worker>", "<password>"]` → `true`; the password may carry `d=<difficulty>` (in
  *     NiceHash units, as `mining.set_difficulty` sends them) and `solo`, and anything else in it is ignored.
  *   - `mining.submit ["<address>.<worker>", "<jobId>", "<minernonce hex>"]` → `true` or an error; the miner nonce is
  *     exactly `8 − len(extranonce)` bytes, or the request is malformed (-1).
  *   - `eth_submitHashrate [rate, id]` → `true`, as EthProxy: ES1 miners send it too; never used for accounting.
  *
  * Server notifications have `"id":null`: `mining.set_difficulty [D]`, `mining.notify [jobId, seedHash, headerHash,
  * clean]` and `mining.set_extranonce [hex]`. Responses are `{"id":…,"result":…,"error":null}`, and an error is
  * `"result":null,"error":[code,"message",null]`. Hex is lowercase with no `0x`; requests are read with or without it.
  */
object Es1Codec:

  /** The one protocol version served. */
  val Version: String = "EthereumStratum/1.0.0"

  /** The requests of the dialect. Every one carries the id it is answered with. */
  sealed trait Request:
    def id: JValue

  /** `mining.subscribe`: the miner's agent and the protocol version it asks for. */
  final case class Subscribe(id: JValue, agent: Option[String], version: String) extends Request
  final case class ExtranonceSubscribe(id: JValue) extends Request

  /** `mining.authorize`: the login and the options of its password. */
  final case class Authorize(id: JValue, login: Login, options: Options) extends Request

  /** `mining.submit`: the job named and the miner's part of the nonce, `8 − len(extranonce)` bytes. The worker the
    * request names is not checked: the session's login is the one credited.
    */
  final case class Submit(id: JValue, jobId: String, minerNonce: ByteString) extends Request
  final case class SubmitHashrate(id: JValue, rate: Option[BigInt]) extends Request

  /** The options an authorize password carries.
    *
    * @param difficulty
    *   `d=<n>`: the session's initial share difficulty in NiceHash units (a positive decimal), still clamped to the
    *   listener's bounds
    * @param solo
    *   `solo`: the session mines for its own login. Every session does in R1; the option is read so that a miner
    *   configured for an R2 pool keeps working
    */
  final case class Options(difficulty: Option[Double] = None, solo: Boolean = false)

  /** A request that cannot be served: its id, and the error it is answered with. */
  final case class Refused(id: JValue, error: StratumError)

  /** The longest job id read back: the node sends 16 hex digits. */
  val MaxJobIdChars: Int = 64

  /** The request of `message`, for a session whose extranonce is `extranonceBytes` long: an unknown method is error 20,
    * a request whose parameters do not have the contract's shape (a miner nonce of the wrong length among them) is -1,
    * and a login that is not a valid address or worker is 24.
    */
  def decode(message: StratumRequest, extranonceBytes: Int): Either[Refused, Request] =
    val id = message.id
    message.method match
      case "mining.subscribe" =>
        message.params match
          case agent :: JString(version) :: _ =>
            Right(Subscribe(id, Some(agent).collect { case JString(a) => a }, version.trim))
          case _ => Left(Refused(id, StratumError.malformed("Invalid params: [agent, protocol version]")))
      case "mining.extranonce.subscribe" => Right(ExtranonceSubscribe(id))
      case "mining.authorize" =>
        message.params match
          case JString(login) :: rest =>
            val password = rest.headOption.collect { case JString(p) => p }.getOrElse("")
            EthProxyCodec
              .parseLogin(login, None)
              .left
              .map(why => Refused(id, StratumError.unauthorized(why)))
              .map(Authorize(id, _, options(password)))
          case _ => Left(Refused(id, StratumError.unauthorized("Invalid login")))
      case "mining.submit" =>
        val nonceBytes = 8 - extranonceBytes
        message.params match
          case JString(_) :: JString(jobId) :: JString(nonce) :: _ =>
            (Option(jobId.trim).filter(j => j.nonEmpty && j.length <= MaxJobIdChars), hex(nonce, nonceBytes)) match
              case (Some(job), Some(n)) => Right(Submit(id, job, n))
              case (None, _)            => Left(Refused(id, StratumError.malformed("Invalid job id")))
              case (_, None) =>
                Left(Refused(id, StratumError.malformed(s"The miner nonce must be $nonceBytes bytes of hex")))
          case _ => Left(Refused(id, StratumError.malformed("Invalid params: [worker, job id, miner nonce]")))
      case "eth_submitHashrate" =>
        Right(SubmitHashrate(id, message.params.headOption.collect { case JString(r) => r }.flatMap(quantity)))
      case other => Left(Refused(id, StratumError.other(s"Method not found: ${other.take(64)}")))

  /** The options of an authorize password: tokens split at commas, semicolons and spaces; `d=<n>` with n a positive
    * finite decimal, and `solo`. A token that is neither, or a `d=` that does not parse, is ignored.
    */
  def options(password: String): Options =
    password.split("[,;\\s]+").iterator.map(_.trim).filter(_.nonEmpty).foldLeft(Options()) { (acc, token) =>
      val lower = token.toLowerCase
      if lower == "solo" then acc.copy(solo = true)
      else if lower.startsWith("d=") then
        Try(lower.drop(2).toDouble).toOption
          .filter(d => d > 0 && !d.isInfinite && !d.isNaN)
          .fold(acc)(d => acc.copy(difficulty = Some(d)))
      else acc
    }

  // ── responses and notifications ────────────────────────────────────────────

  def result(id: JValue, result: JValue): String =
    line(JObject("id" -> id, "result" -> result, "error" -> JNull))

  def error(id: JValue, error: StratumError): String =
    line(
      JObject("id" -> id, "result" -> JNull, "error" -> JArray(List(JInt(error.code), JString(error.message), JNull)))
    )

  /** The answer to `mining.subscribe`: the subscription id (no meaning) and the session's extranonce. */
  def subscribed(id: JValue, subscriptionId: String, extranonce: ByteString): String =
    result(
      id,
      JArray(
        List(
          JArray(List(JString("mining.notify"), JString(subscriptionId), JString(Version))),
          JString(Hex.toHexString(extranonce.toArray))
        )
      )
    )

  /** `mining.set_difficulty [D]`, D a NiceHash difficulty (`share.Difficulty.es1Wire`). */
  def setDifficulty(es1: Double): String = notification("mining.set_difficulty", List(JDouble(es1)))

  /** `mining.notify [jobId, seedHash, headerHash, clean]`; the header hash is the job's seal hash. */
  def notify(jobId: String, seedHash: ByteString, headerHash: ByteString, clean: Boolean): String =
    notification(
      "mining.notify",
      List(
        JString(jobId),
        JString(Hex.toHexString(seedHash.toArray)),
        JString(Hex.toHexString(headerHash.toArray)),
        JBool(clean)
      )
    )

  /** `mining.set_extranonce [hex]`: for the jobs sent after it. */
  def setExtranonce(extranonce: ByteString): String =
    notification("mining.set_extranonce", List(JString(Hex.toHexString(extranonce.toArray))))

  private def notification(method: String, params: List[JValue]): String =
    line(JObject("id" -> JNull, "method" -> JString(method), "params" -> JArray(params)))

  private val random = new SecureRandom()

  /** A random 16-byte subscription id: it has no meaning (R-09). */
  def newSubscriptionId(): String =
    val bytes = new Array[Byte](16)
    random.nextBytes(bytes)
    Hex.toHexString(bytes)

  private def line(value: JValue): String = compact(render(value))

  private def isHexDigit(c: Char): Boolean = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

  // exactly `length` bytes of hex, with or without 0x
  private def hex(text: String, length: Int): Option[ByteString] =
    val digits = text.trim.stripPrefix("0x").stripPrefix("0X")
    Option
      .when(digits.length == length * 2 && digits.forall(isHexDigit))(digits)
      .flatMap(d => Try(ByteString(Hex.decode(d))).toOption)

  private def quantity(text: String): Option[BigInt] =
    val digits = text.trim.stripPrefix("0x").stripPrefix("0X")
    Option
      .when(digits.nonEmpty && digits.length <= 64 && digits.forall(isHexDigit))(digits)
      .flatMap(d => Try(BigInt(d, 16)).toOption)
