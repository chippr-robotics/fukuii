package com.chipprbots.ethereum.stratum.events

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.parseOpt

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.SubmitOutcome

/** A session's mode (data-model § Session): `solo` in R1; `pool` once an R2 rewards service runs. */
enum SessionMode(val label: String):
  case Solo extends SessionMode("solo")
  case Pool extends SessionMode("pool")

/** Why a session ended (`session.closed`'s `reason`). */
enum CloseReason(val label: String):
  /** The miner closed its connection, or stopped reading. */
  case Client extends CloseReason("client")

  /** No login within `first-request-timeout`, or no traffic for `idle-timeout`. */
  case Idle extends CloseReason("idle")

  /** The abuse policy or the session's own limits closed it (S6). */
  case Abuse extends CloseReason("abuse")

  /** The stratum server stopped. */
  case Shutdown extends CloseReason("shutdown")

  /** Anything else: a read that failed, a coinbase refused, a protocol the node does not speak. */
  case Error extends CloseReason("error")

/** Why a submit was not credited (`share.rejected`'s `reason`). */
enum RejectReason(val label: String):
  case Stale extends RejectReason("stale")
  case Duplicate extends RejectReason("duplicate")
  case LowDifficulty extends RejectReason("low-difficulty")
  case Invalid extends RejectReason("invalid")
  case Malformed extends RejectReason("malformed")
  case Busy extends RejectReason("busy")

object RejectReason:
  /** The reason of a submit judged `outcome`; None where it was accepted. */
  def of(outcome: SubmitOutcome): Option[RejectReason] = outcome match
    case SubmitOutcome.Block | SubmitOutcome.Sibling | SubmitOutcome.Share => None
    case SubmitOutcome.Stale                                               => Some(Stale)
    case SubmitOutcome.Duplicate                                           => Some(Duplicate)
    case SubmitOutcome.LowDifficulty                                       => Some(LowDifficulty)
    case SubmitOutcome.Invalid                                             => Some(Invalid)
    case SubmitOutcome.Malformed                                           => Some(Malformed)
    case SubmitOutcome.Busy                                                => Some(Busy)

/** A found block's place in the chain (`block.status`'s `status`, research R-13). */
enum BlockState(val label: String):
  case Canonical extends BlockState("canonical")
  case Uncle extends BlockState("uncle")
  case Orphaned extends BlockState("orphaned")

/** The body of a mining event (spec 031 `contracts/events-v1.md` § Bodies). Its `kind` is the envelope's `type`. */
sealed trait PoolEventBody:
  def kind: String

  /** `block.found` and `block.status`: committed on their own, at once, before they are published (R-11). */
  def durable: Boolean = false

object PoolEventBody:

  /** A session logged in. A login change on a live connection is another `session.opened` with the same `sessionId`.
    *
    * @param remoteAddr
    *   the client's `IP:port`, only where `stratum.events.include-remote-addr = true` (FR-027)
    */
  final case class SessionOpened(
      sessionId: String,
      dialect: String,
      login: Address,
      worker: String,
      mode: SessionMode,
      remoteAddr: Option[String]
  ) extends PoolEventBody:
    def kind: String = "session.opened"

  /** A session that had logged in ended. */
  final case class SessionClosed(sessionId: String, reason: CloseReason) extends PoolEventBody:
    def kind: String = "session.closed"

  /** A credited share, at the difficulty its job was sent with. `blockCandidate`: its result met the network target (a
    * block handed to import, or a sibling of one).
    */
  final case class ShareAccepted(
      sessionId: String,
      login: Address,
      worker: String,
      jobId: String,
      height: BigInt,
      shareDifficulty: BigInt,
      networkDifficulty: BigInt,
      blockCandidate: Boolean
  ) extends PoolEventBody:
    def kind: String = "share.accepted"

  /** A submit not credited. `jobId` and `height` are absent where the submit names no job the session keeps (a seal
    * hash or job id it was never sent, or one it no longer keeps; params that cannot be read).
    */
  final case class ShareRejected(
      sessionId: String,
      login: Address,
      worker: String,
      jobId: Option[String],
      height: Option[BigInt],
      reason: RejectReason
  ) extends PoolEventBody:
    def kind: String = "share.rejected"

  /** A verified block handed to import (never a sibling: one block per parent). */
  final case class BlockFound(
      blockHash: ByteString,
      height: BigInt,
      sealHash: ByteString,
      nonce: ByteString,
      mixHash: ByteString,
      coinbase: Address,
      sessionId: String,
      login: Address,
      worker: String
  ) extends PoolEventBody:
    def kind: String = "block.found"
    override def durable: Boolean = true

  /** A found block's status at a depth checkpoint (R-13). `includedIn`: the nephew's hash where `uncle`. */
  final case class BlockStatus(
      blockHash: ByteString,
      height: BigInt,
      status: BlockState,
      depth: Long,
      includedIn: Option[ByteString]
  ) extends PoolEventBody:
    def kind: String = "block.status"
    override def durable: Boolean = true

  /** Share and session events refused at the outbox's `max-pending` (never a `block.*`): `count` of them, made from
    * `fromTs` to `toTs` (epoch milliseconds). Committed with the next batch, under its own seq.
    */
  final case class EventsDropped(count: Long, fromTs: Long, toTs: Long) extends PoolEventBody:
    def kind: String = "events.dropped"

/** One mining event as served (`contracts/events-v1.md` § Envelope). `(nodeId, seq)` is its idempotency key.
  *
  * @param nodeId
  *   the node's P2P id, lowercase hex without `0x`
  * @param ts
  *   when the event was made, epoch milliseconds
  */
final case class PoolEvent(seq: Long, nodeId: String, chainId: BigInt, ts: Long, body: PoolEventBody)

/** The v1 JSON of `contracts/events-v1.md`, pinned by `PoolEventV1FixtureSpec`.
  *
  * `seq`, `chainId`, difficulties and wei are decimal strings (uint64 values pass JSON number precision); `ts`, `v`,
  * `height` and `depth` are numbers; addresses and hashes are `0x` lowercase hex. An optional field that is absent is
  * left out, never `null`. The envelope's keys keep the contract's order.
  *
  * The outbox renders an event once, as it commits it, and serves those bytes to every reader: a replay and a live
  * stream carry the same JSON.
  */
object PoolEventCodec:

  /** The contract version (`v`). Additive fields keep it; a removal or rename bumps it (FR-024). */
  val Version: Int = 1

  def render(event: PoolEvent): String = compact(org.json4s.native.JsonMethods.render(envelope(event)))

  def envelope(event: PoolEvent): JObject =
    JObject(
      "v" -> JInt(Version),
      "seq" -> JString(java.lang.Long.toUnsignedString(event.seq)),
      "nodeId" -> JString(event.nodeId),
      "chainId" -> JString(event.chainId.toString),
      "ts" -> JLong(event.ts),
      "type" -> JString(event.body.kind),
      "body" -> body(event.body)
    )

  def body(b: PoolEventBody): JObject =
    import PoolEventBody.*
    def fields(pairs: (String, Option[JValue])*): JObject = JObject(pairs.collect { case (k, Some(v)) => k -> v }*)
    def str(s: String) = Some(JString(s))
    def dec(n: BigInt) = Some(JString(n.toString))
    def num(n: BigInt) = Some(JInt(n))
    def hex(bytes: ByteString) = Some(JString(hexOf(bytes)))
    def addr(a: Address) = Some(JString(hexOf(a.bytes)))
    b match
      case SessionOpened(sessionId, dialect, login, worker, mode, remoteAddr) =>
        fields(
          "sessionId" -> str(sessionId),
          "dialect" -> str(dialect),
          "login" -> addr(login),
          "worker" -> str(worker),
          "mode" -> str(mode.label),
          "remoteAddr" -> remoteAddr.map(JString(_))
        )
      case SessionClosed(sessionId, reason) =>
        fields("sessionId" -> str(sessionId), "reason" -> str(reason.label))
      case ShareAccepted(sessionId, login, worker, jobId, height, shareDiff, networkDiff, candidate) =>
        fields(
          "sessionId" -> str(sessionId),
          "login" -> addr(login),
          "worker" -> str(worker),
          "jobId" -> str(jobId),
          "height" -> num(height),
          "shareDifficulty" -> dec(shareDiff),
          "networkDifficulty" -> dec(networkDiff),
          "blockCandidate" -> Some(JBool(candidate))
        )
      case ShareRejected(sessionId, login, worker, jobId, height, reason) =>
        fields(
          "sessionId" -> str(sessionId),
          "login" -> addr(login),
          "worker" -> str(worker),
          "jobId" -> jobId.map(JString(_)),
          "height" -> height.map(JInt(_)),
          "reason" -> str(reason.label)
        )
      case BlockFound(blockHash, height, sealHash, nonce, mixHash, coinbase, sessionId, login, worker) =>
        fields(
          "blockHash" -> hex(blockHash),
          "height" -> num(height),
          "sealHash" -> hex(sealHash),
          "nonce" -> hex(nonce),
          "mixHash" -> hex(mixHash),
          "coinbase" -> addr(coinbase),
          "sessionId" -> str(sessionId),
          "login" -> addr(login),
          "worker" -> str(worker)
        )
      case BlockStatus(blockHash, height, status, depth, includedIn) =>
        fields(
          "blockHash" -> hex(blockHash),
          "height" -> num(height),
          "status" -> str(status.label),
          "depth" -> Some(JLong(depth)),
          "includedIn" -> includedIn.map(h => JString(hexOf(h)))
        )
      case EventsDropped(count, fromTs, toTs) =>
        fields("count" -> Some(JLong(count)), "fromTs" -> Some(JLong(fromTs)), "toTs" -> Some(JLong(toTs)))

  /** Reads an envelope this codec rendered (a consumer's view: the R2 rewards service and the tests). Left: what is
    * wrong with it.
    */
  def decode(json: String): Either[String, PoolEvent] =
    for
      root <- parseOpt(json).collect { case o: JObject => o }.toRight("not a JSON object")
      v <- intOf(root, "v")
      _ <- Either.cond(v == Version, (), s"unsupported contract version $v")
      seq <- stringOf(root, "seq").flatMap(s => Try(java.lang.Long.parseUnsignedLong(s)).toEither.left.map(_ => "seq"))
      nodeId <- stringOf(root, "nodeId")
      chainId <- decimalOf(root, "chainId")
      ts <- intOf(root, "ts").map(_.toLong)
      kind <- stringOf(root, "type")
      b <- (root \ "body") match
        case o: JObject => bodyOf(kind, o)
        case _          => Left("body")
    yield PoolEvent(seq, nodeId, chainId, ts, b)

  private def bodyOf(kind: String, o: JObject): Either[String, PoolEventBody] =
    import PoolEventBody.*
    kind match
      case "session.opened" =>
        for
          sessionId <- stringOf(o, "sessionId")
          dialect <- stringOf(o, "dialect")
          login <- addressOf(o, "login")
          worker <- stringOf(o, "worker")
          mode <- stringOf(o, "mode").flatMap(m => SessionMode.values.find(_.label == m).toRight("mode"))
        yield SessionOpened(sessionId, dialect, login, worker, mode, optString(o, "remoteAddr"))
      case "events.dropped" =>
        for
          count <- intOf(o, "count")
          fromTs <- intOf(o, "fromTs")
          toTs <- intOf(o, "toTs")
        yield EventsDropped(count.toLong, fromTs.toLong, toTs.toLong)
      case "session.closed" =>
        for
          sessionId <- stringOf(o, "sessionId")
          reason <- stringOf(o, "reason").flatMap(r => CloseReason.values.find(_.label == r).toRight("reason"))
        yield SessionClosed(sessionId, reason)
      case "share.accepted" =>
        for
          sessionId <- stringOf(o, "sessionId")
          login <- addressOf(o, "login")
          worker <- stringOf(o, "worker")
          jobId <- stringOf(o, "jobId")
          height <- intOf(o, "height")
          share <- decimalOf(o, "shareDifficulty")
          network <- decimalOf(o, "networkDifficulty")
          candidate <- (o \ "blockCandidate") match
            case JBool(b) => Right(b)
            case _        => Left("blockCandidate")
        yield ShareAccepted(sessionId, login, worker, jobId, height, share, network, candidate)
      case "share.rejected" =>
        for
          sessionId <- stringOf(o, "sessionId")
          login <- addressOf(o, "login")
          worker <- stringOf(o, "worker")
          reason <- stringOf(o, "reason").flatMap(r => RejectReason.values.find(_.label == r).toRight("reason"))
        yield ShareRejected(sessionId, login, worker, optString(o, "jobId"), intOf(o, "height").toOption, reason)
      case "block.found" =>
        for
          blockHash <- hexField(o, "blockHash")
          height <- intOf(o, "height")
          sealHash <- hexField(o, "sealHash")
          nonce <- hexField(o, "nonce")
          mixHash <- hexField(o, "mixHash")
          coinbase <- addressOf(o, "coinbase")
          sessionId <- stringOf(o, "sessionId")
          login <- addressOf(o, "login")
          worker <- stringOf(o, "worker")
        yield BlockFound(blockHash, height, sealHash, nonce, mixHash, coinbase, sessionId, login, worker)
      case "block.status" =>
        for
          blockHash <- hexField(o, "blockHash")
          height <- intOf(o, "height")
          status <- stringOf(o, "status").flatMap(s => BlockState.values.find(_.label == s).toRight("status"))
          depth <- intOf(o, "depth").map(_.toLong)
        yield BlockStatus(blockHash, height, status, depth, hexField(o, "includedIn").toOption)
      case other => Left(s"unknown type $other")

  /** `0x` and the lowercase hex of `bytes`. */
  def hexOf(bytes: ByteString): String = "0x" + Hex.toHexString(bytes.toArray)

  private def stringOf(o: JValue, key: String): Either[String, String] = (o \ key) match
    case JString(s) => Right(s)
    case _          => Left(key)

  private def optString(o: JValue, key: String): Option[String] = stringOf(o, key).toOption

  private def intOf(o: JValue, key: String): Either[String, BigInt] = (o \ key) match
    case JInt(n)  => Right(n)
    case JLong(n) => Right(BigInt(n))
    case _        => Left(key)

  private def decimalOf(o: JValue, key: String): Either[String, BigInt] =
    stringOf(o, key).flatMap(s => Try(BigInt(s)).toEither.left.map(_ => key))

  private def hexField(o: JValue, key: String): Either[String, ByteString] =
    stringOf(o, key).toOption
      .filter(_.startsWith("0x"))
      .flatMap(s => Try(ByteString(Hex.decode(s.drop(2)))).toOption)
      .toRight(key)

  private def addressOf(o: JValue, key: String): Either[String, Address] =
    hexField(o, key).toOption.filter(_.length == Address.Length).map(Address(_)).toRight(key)
