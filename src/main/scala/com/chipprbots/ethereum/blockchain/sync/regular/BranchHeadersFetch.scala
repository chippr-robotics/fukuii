package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.ethereum.blockchain.sync.PeerRequestHandler
import com.chipprbots.ethereum.blockchain.sync.PeerRequestHandler.RequestFailed
import com.chipprbots.ethereum.blockchain.sync.PeerRequestHandler.ResponseReceived
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.Command as PeerEventBusCommand
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders

/** The headers of a branch that regular sync refused before fetching it, asked of one peer, for the escalation (B-300
  * g): from the block above the common block, one request after another, until the headers fetched outweigh the head,
  * `wanted` are fetched, or the peer answers with none. Then `tell` is run with them, once, and this stops.
  *
  * The branch's headers are the peer's the common block was found against, and no other's: another peer may be on
  * another branch. Nothing is told when a request fails, times out, or ends without an answer, nor when an answer is
  * not the next headers of the branch (the safe direction: a branch not told is not escalated). An answer with fewer
  * headers than were asked for is no end of the branch: a peer serves fewer than it is asked for as it will (forge),
  * and the next are asked for. The feed counts what is told only if it outweighs the head.
  *
  * Each request is a [[PeerRequestHandler]] child, watched: one that stops without an answer ends this too (#1705).
  *
  * '''What a slow peer can hold''' (herald, #2497): there is one such fetch at a time, so it has to keep [[Pace]], and
  * ends without telling anything when it falls behind. An answer is cut to what was asked for. What was fetched is
  * handed to `keep` after each answer, and the next fetch from the same common block starts `from` it, whichever peer
  * it asks: that peer is asked for the last header kept first, and one on another branch starts from the common block.
  */
object BranchHeadersFetch:

  sealed trait Command
  final private case class Answer(result: PeerRequestHandler.Result) extends Command
  final private case class RequestStopped(handler: TypedActorRef[PeerRequestHandler.Command]) extends Command

  /** [[RequestStopped]], re-posted to self so it is read after the answer the handler sent before it stopped: a
    * death-watch notification is processed ahead of the mailbox, so the stop of a handler that answered could be read
    * first, and the answer taken for none (B-350, as in FastSyncBranchResolverActor).
    */
  final private case class RequestGone(handler: TypedActorRef[PeerRequestHandler.Command]) extends Command
  final private case class Told(result: Try[Unit]) extends Command
  private case object TooSlow extends Command

  /** How fast the headers have to come: after `grace`, at least `perSecond` for each second since the start. It bounds
    * the whole fetch too, by `grace` and the time the most headers wanted take at that rate.
    */
  final private[regular] case class Pace(grace: FiniteDuration, perSecond: Int):
    /** How long after the start `fetched` headers are enough. */
    def allows(fetched: Int): FiniteDuration = grace + (fetched.toLong * 1000 / perSecond).millis

  private[regular] val HeadersPerSecond: Int = 20

  /** What is done with a branch's headers as they arrive.
    *
    * @param from
    *   the headers of a branch above the common block that an earlier fetch got
    * @param keep
    *   handed all the headers there are, after each answer
    * @param notJudgedAgain
    *   why a branch is not looked at again now, by its first header: asked once, of the first answer
    * @param againstTheRules
    *   why one of the next headers, on the one given, is not valid by the rules that cost nothing
    * @param invalid
    *   told that, once: nothing else is told then
    */
  final private[regular] case class Progress(
      from: Vector[BlockHeader] = Vector.empty,
      keep: Vector[BlockHeader] => Unit = _ => (),
      notJudgedAgain: BlockHeader => Option[String] = _ => None,
      againstTheRules: (BlockHeader, List[BlockHeader]) => Option[String] = (_, _) => None,
      invalid: String => Unit = _ => ()
  )

  /** @param commonBlock
    *   the block the branch leaves this node's chain at: the first header asked for is its child
    * @param wanted
    *   how many headers to fetch at most
    * @param perRequest
    *   how many headers one request asks for at most
    * @param enough
    *   whether the headers fetched, in the order of the branch, are enough: they outweigh the head
    * @param tell
    *   what is done with the headers fetched, in the order of the branch
    */
  def apply(
      peer: Peer,
      commonBlock: BlockHeader,
      wanted: BigInt,
      perRequest: Int,
      responseTimeout: FiniteDuration,
      networkPeerManager: TypedActorRef[NetworkPeerManagerActor.Command],
      peerEventBus: TypedActorRef[PeerEventBusCommand],
      enough: List[BlockHeader] => Boolean,
      tell: List[BlockHeader] => IO[Unit],
      progress: Progress = Progress(),
      pace: Option[Pace] = None
  ): Behavior[Command] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        new BranchHeadersFetch(
          ctx,
          timers,
          peer,
          commonBlock,
          wanted,
          perRequest,
          responseTimeout,
          networkPeerManager,
          peerEventBus,
          enough,
          tell,
          progress,
          pace.getOrElse(Pace(responseTimeout * 3, HeadersPerSecond))
        )
          .start()
      }
    }

  /** Whether `headers` are the next blocks of a branch whose highest block so far is `below`: each the child of the one
    * before it.
    */
  private[regular] def continues(below: BlockHeader, headers: Seq[BlockHeader]): Boolean =
    headers
      .foldLeft(Option(below)) { (parent, header) =>
        parent.filter(p => header.parentHash == p.hash && header.number.value == p.number.value + 1).map(_ => header)
      }
      .isDefined

final private class BranchHeadersFetch(
    ctx: ActorContext[BranchHeadersFetch.Command],
    timers: TimerScheduler[BranchHeadersFetch.Command],
    peer: Peer,
    commonBlock: BlockHeader,
    wanted: BigInt,
    perRequest: Int,
    responseTimeout: FiniteDuration,
    networkPeerManager: TypedActorRef[NetworkPeerManagerActor.Command],
    peerEventBus: TypedActorRef[PeerEventBusCommand],
    enough: List[BlockHeader] => Boolean,
    tell: List[BlockHeader] => IO[Unit],
    progress: BranchHeadersFetch.Progress,
    pace: BranchHeadersFetch.Pace
):
  import BranchHeadersFetch.*

  private given IORuntime = IORuntime.global

  private val answers: TypedActorRef[PeerRequestHandler.Result] =
    ctx.messageAdapter[PeerRequestHandler.Result](Answer(_))

  private val startedAt: Long = System.nanoTime()
  // how many headers the peer gave in this fetch, and whether it was asked what branch it is on
  private var arrived: Int = 0
  private var known: Boolean = false

  private def log = ctx.log

  private def name(fetched: Vector[BlockHeader]): String =
    s"[${commonBlock.number.value + 1}-${fetched.lastOption.fold(commonBlock.number.value)(_.number.value)}]"

  def start(): Behavior[Command] =
    if progress.from.isEmpty then request(Vector.empty)
    else
      log.info(
        "[SYNC-FORK] The headers of the branch {} are kept from an earlier fetch: peer {} is asked for what follows",
        name(progress.from),
        peer.id
      )
      // the last one kept is asked for with what follows it: a peer that has it is on that branch
      request(progress.from.init, last = progress.from.lastOption)

  // `last` is the header after `fetched` that the peer has to have
  private def request(fetched: Vector[BlockHeader], last: Option[BlockHeader] = None): Behavior[Command] =
    val from = fetched.lastOption.getOrElse(commonBlock).number.value + 1
    val asked = (wanted - fetched.size).min(BigInt(perRequest))
    val inTime = pace.allows(arrived) - (System.nanoTime() - startedAt).nanos
    timers.startSingleTimer(TooSlow, TooSlow, inTime.max(1.milli))
    val handler = ctx.spawnAnonymous(
      PeerRequestHandler.behavior[GetBlockHeaders, BlockHeaders](
        peer,
        responseTimeout,
        networkPeerManager,
        peerEventBus,
        requestMsg = GetBlockHeaders(ETHPackets.nextRequestId, Left(from), asked, skip = 0, reverse = false),
        responseMsgCode = Codes.BlockHeadersCode,
        replyTo = answers,
        requestId = 0
      )
    )
    ctx.watchWith(handler, RequestStopped(handler))
    fetching(fetched, last, asked.toInt, handler)

  private def fetching(
      fetched: Vector[BlockHeader],
      last: Option[BlockHeader],
      asked: Int,
      handler: TypedActorRef[PeerRequestHandler.Command]
  ): Behavior[Command] =
    Behaviors.receiveMessage {
      case Answer(ResponseReceived(_, _, BlockHeaders(_, all), _)) =>
        ctx.unwatch(handler)
        val headers = all.take(asked)
        if last.exists(kept => !headers.headOption.exists(_.hash == kept.hash)) then
          log.info("[SYNC-FORK] Peer {} is not on the branch whose headers are kept: asked from its first", peer.id)
          request(Vector.empty)
        else answered(fetched, headers)
      case Answer(RequestFailed(_, _, reason)) =>
        ctx.unwatch(handler)
        log.warn(
          "[STATE-ESCALATION] The headers of the branch {} could not be fetched from peer {} ({}): nothing is escalated",
          name(fetched),
          peer.id,
          reason
        )
        Behaviors.stopped
      case RequestStopped(stopped) =>
        ctx.self ! RequestGone(stopped)
        Behaviors.same
      case RequestGone(stopped) if stopped == handler =>
        log.warn(
          "[STATE-ESCALATION] The request for the headers of the branch {} to peer {} stopped without an answer: " +
            "nothing is escalated",
          name(fetched),
          peer.id
        )
        Behaviors.stopped
      case TooSlow =>
        log.warn(
          "[STATE-ESCALATION] Peer {} gave {} header(s) of the branch {} in {} s, fewer than {} a second: it is asked " +
            "for no more, and nothing is escalated",
          peer.id,
          arrived,
          name(fetched),
          (System.nanoTime() - startedAt).nanos.toSeconds,
          pace.perSecond
        )
        Behaviors.stopped
      case _ => Behaviors.same
    }

  private def answered(fetched: Vector[BlockHeader], headers: Seq[BlockHeader]): Behavior[Command] =
    val below = fetched.lastOption.getOrElse(commonBlock)
    val notAgain = if known then None else (fetched ++ headers).headOption.flatMap(progress.notJudgedAgain)
    known = true
    if !continues(below, headers) then
      log.warn(
        "[STATE-ESCALATION] Peer {} answered for the branch above block {} with headers that are not its next " +
          "blocks: nothing is escalated",
        peer.id,
        commonBlock.number.value
      )
      Behaviors.stopped
    else if notAgain.isDefined then
      log.info(
        "[SYNC-FORK] The branch above block {} is not judged again now: {}",
        commonBlock.number.value,
        notAgain.getOrElse("")
      )
      Behaviors.stopped
    else
      progress.againstTheRules(below, headers.toList) match
        case Some(why) =>
          log.warn(
            "[STATE-ESCALATION] Peer {} answered for the branch above block {} with a header that is not valid ({}): " +
              "nothing is escalated",
            peer.id,
            commonBlock.number.value,
            why
          )
          progress.invalid(why)
          Behaviors.stopped
        case None =>
          val all = fetched ++ headers
          arrived += headers.size
          progress.keep(all)
          // only an answer with none ends the branch: one with fewer than were asked for is a peer's limit (forge)
          if headers.isEmpty || all.size >= wanted || enough(all.toList) then told(all)
          else request(all)

  private def told(headers: Vector[BlockHeader]): Behavior[Command] =
    if headers.isEmpty then
      log.warn(
        "[STATE-ESCALATION] Peer {} has no block above block {}: nothing is escalated",
        peer.id,
        commonBlock.number.value
      )
      Behaviors.stopped
    else
      timers.cancel(TooSlow)
      log.info(
        "[STATE-ESCALATION] {} header(s) of the branch {} fetched from peer {}: told to the escalation",
        headers.size,
        name(headers),
        peer.id
      )
      ctx.pipeToSelf(tell(headers.toList).unsafeToFuture())(Told(_))
      Behaviors.receiveMessage {
        case Told(Success(())) => Behaviors.stopped
        case Told(Failure(error)) =>
          log.error(s"[STATE-ESCALATION] The branch ${name(headers)} could not be told to the escalation", error)
          Behaviors.stopped
        case _ => Behaviors.same
      }
