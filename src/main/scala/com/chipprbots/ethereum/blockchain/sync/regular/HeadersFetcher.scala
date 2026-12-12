package com.chipprbots.ethereum.blockchain.sync.regular
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.AbstractBehavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.util.Failure
import scala.util.Success

import org.slf4j.Logger

import com.chipprbots.ethereum.blockchain.sync.PeersClient
import com.chipprbots.ethereum.blockchain.sync.PeersClient.BestPeer
import com.chipprbots.ethereum.blockchain.sync.PeersClient.BestPeerHoldingBlock
import com.chipprbots.ethereum.blockchain.sync.PeersClient.ExcludingPeers
import com.chipprbots.ethereum.blockchain.sync.PeersClient.NoSuitablePeer
import com.chipprbots.ethereum.blockchain.sync.PeersClient.Request
import com.chipprbots.ethereum.blockchain.sync.PeersClient.RequestFailed
import com.chipprbots.ethereum.blockchain.sync.PeersClient.ResponseMessage
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcher.FetchCommand
import com.chipprbots.ethereum.blockchain.sync.regular.HeadersFetcher.HeadersFetcherCommand
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders as ETH68BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders as ETH68GetBlockHeaders
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.Config.SyncConfig

class HeadersFetcher(
    val peersClient: ActorRef[PeersClient.Command],
    val syncConfig: SyncConfig,
    val supervisor: ActorRef[FetchCommand],
    context: ActorContext[HeadersFetcher.HeadersFetcherCommand]
) extends AbstractBehavior[HeadersFetcher.HeadersFetcherCommand](context)
    with FetchRequest[HeadersFetcherCommand]:

  val log: Logger = context.log
  given scheduler: Scheduler = context.system.scheduler
  given runtime: IORuntime = IORuntime.global

  import HeadersFetcher.*

  // B-856: the peers passed over for the block asked for, and that block. A peer that answered it empty, or failed, is
  // not asked for it again: the request went to the best peer each time, and a best peer lacking the block (one at our
  // own last block, after our miner sealed it) was asked every retry interval, for 20 minutes and more, while the peer
  // that announced the block was never asked. Read and written in `onMessage` only. Cleared when another block is
  // asked for, when headers come back, and when every peer has been passed over (NoSuitablePeer), so a block no peer
  // serves yet is asked of them all again, one per retry interval, as before.
  private var excludedFor: Option[Either[BigInt, ByteString]] = None
  private var excluded: Set[PeerId] = Set.empty

  override def makeAdaptedMessage[T <: Message](peer: Peer, msg: T): HeadersFetcherCommand = AdaptedMessage(peer, msg)

  override def onMessage(message: HeadersFetcherCommand): Behavior[HeadersFetcherCommand] =
    message match
      case FetchHeadersByNumber(block: BigInt, amount: BigInt) =>
        log.debug("Start fetching headers from block {} (amount: {})", block, amount)
        requestHeaders(Left(block), amount)
        Behaviors.same
      case FetchHeadersByHash(block: ByteString, amount: BigInt) =>
        log.debug("Start fetching headers from block hash {} (amount: {})", block, amount)
        requestHeaders(Right(block), amount)
        Behaviors.same
      case AdaptedMessage(peer, ETH68BlockHeaders(_, headers)) =>
        log.debug(
          "Fetched {} headers starting from block {} (peer: {})",
          headers.size,
          headers.headOption.map(_.number),
          peer.id
        )
        if headers.isEmpty then log.debug("Received empty headers response from peer {}", peer.id)
        else log.debug("Headers range: {} to {}", headers.headOption.map(_.number), headers.lastOption.map(_.number))
        supervisor ! BlockFetcher.ReceivedHeaders(peer, headers)
        Behaviors.same
      case HeadersAnswered(block, result) =>
        handleAnswer(block, result)
        Behaviors.same
      case HeadersFetcher.RetryHeadersRequest =>
        log.debug("Retrying headers request")
        supervisor ! BlockFetcher.RetryHeadersRequest
        Behaviors.same
      case _ =>
        log.debug("HeadersFetcher received unhandled message")
        Behaviors.unhandled

  private def requestHeaders(block: Either[BigInt, ByteString], amount: BigInt): Unit =
    val blockDesc = describe(block)
    if !excludedFor.contains(block) then
      if excluded.nonEmpty then
        log.debug("Headers asked from {}: the {} peers passed over are asked again", blockDesc, excluded.size)
      excludedFor = Some(block)
      excluded = Set.empty
    val peerSelector = HeadersFetcher.selector(block, excluded)
    log.debug("Requesting headers from block {} (amount: {}, passing over {} peers)", blockDesc, amount, excluded.size)
    val msg = ETH68GetBlockHeaders(ETHPackets.nextRequestId, block, amount, skip = 0, reverse = false)
    val request = Request.create(msg, peerSelector)

    // Every request ends in exactly one ReceivedHeaders or RetryHeadersRequest to the supervisor, which counts the
    // requests in flight: the answer comes back here first, so the peer it names is passed over on the actor's thread.
    // An answer without headers comes back after the retry interval, as the retry did before: the delay is the IO
    // runtime's, not the actor system's scheduler.
    val resp = IO
      .fromFuture(IO(peersClient.ask[ResponseMessage](replyTo => request(replyTo))))
      .flatMap { result =>
        blacklistPeerOnFailedRequest(result)
        val answered = HeadersAnswered(block, result)
        if hasHeaders(result) then IO.pure(answered) else IO.pure(answered).delayBy(syncConfig.syncRetryInterval)
      }

    context.pipeToSelf(resp.unsafeToFuture()) {
      case Success(answered) => answered
      case Failure(ex) =>
        log.debug("Headers request failed with exception: {}", ex.getMessage)
        HeadersFetcher.RetryHeadersRequest
    }

  private def hasHeaders(result: ResponseMessage): Boolean = result match
    case PeersClient.Response(_, ETH68BlockHeaders(_, headers)) => headers.nonEmpty
    case _                                                      => false

  /** The answer to a request for headers from `block`, an answer without headers arriving after the retry interval.
    * Headers go to the supervisor. Anything else is asked again, of another peer: the one that answered empty or failed
    * is passed over for this block.
    */
  private def handleAnswer(block: Either[BigInt, ByteString], result: ResponseMessage): Unit =
    // an answer to a block no longer asked for still ends its request, but changes nothing passed over
    val current = excludedFor.contains(block)
    def passOver(peerId: PeerId, why: String): Unit =
      if current then
        excluded += peerId
        log.debug(
          "Peer {} {} for headers from {}: passed over for it ({} so far)",
          peerId,
          why,
          describe(block),
          excluded.size
        )
    result match
      case PeersClient.Response(peer, ETH68BlockHeaders(_, headers)) if headers.nonEmpty =>
        log.debug(
          "Fetched {} headers, {} to {} (peer: {})",
          headers.size,
          headers.headOption.map(_.number),
          headers.lastOption.map(_.number),
          peer.id
        )
        if current then excluded = Set.empty
        supervisor ! BlockFetcher.ReceivedHeaders(peer, headers)
      case PeersClient.Response(peer, ETH68BlockHeaders(_, _)) =>
        passOver(peer.id, "answered empty")
        log.debug("Empty BlockHeaders response: retrying")
        retry()
      case PeersClient.Response(peer, other) =>
        passOver(peer.id, s"answered ${other.getClass.getSimpleName}")
        retry()
      case RequestFailed(peer, reason) =>
        // blacklisted too, but a maintained (static or trusted) peer is not, and would be asked again
        passOver(peer.id, s"failed ($reason)")
        retry()
      case NoSuitablePeer =>
        if current && excluded.nonEmpty then
          log.debug(
            "Every peer was passed over for headers from {}: all {} are asked again",
            describe(block),
            excluded.size
          )
          excluded = Set.empty
        else
          log.debug("No suitable peer for headers from {}: retrying", describe(block))
        retry()

  private def retry(): Unit =
    supervisor ! BlockFetcher.RetryHeadersRequest

  private def describe(block: Either[BigInt, ByteString]): String =
    block.fold(num => s"number $num", hash => s"hash ${ByteStringUtils.hash2string(hash)}")

object HeadersFetcher:

  def apply(
      peersClient: ActorRef[PeersClient.Command],
      syncConfig: SyncConfig,
      supervisor: ActorRef[FetchCommand]
  ): Behavior[HeadersFetcherCommand] =
    Behaviors.setup(context => new HeadersFetcher(peersClient, syncConfig, supervisor, context))

  /** Who is asked for headers from `block` (B-856): a peer that may hold it when it is a number (an eth/69+ peer that
    * pruned it is not asked), and none of `excluded`.
    */
  private[regular] def selector(block: Either[BigInt, ByteString], excluded: Set[PeerId]): PeersClient.PeerSelector =
    block match
      case Left(number)                 => BestPeerHoldingBlock(number, excluded)
      case Right(_) if excluded.nonEmpty => ExcludingPeers(excluded)
      case Right(_)                     => BestPeer

  sealed trait HeadersFetcherCommand
  final case class FetchHeadersByNumber(block: BigInt, amount: BigInt) extends HeadersFetcherCommand
  final case class FetchHeadersByHash(block: ByteString, amount: BigInt) extends HeadersFetcherCommand
  case object RetryHeadersRequest extends HeadersFetcherCommand
  final private case class AdaptedMessage[T <: Message](peer: Peer, msg: T) extends HeadersFetcherCommand

  /** The answer of the peers client to a request for headers from `block`. */
  final private case class HeadersAnswered(block: Either[BigInt, ByteString], result: ResponseMessage)
      extends HeadersFetcherCommand
