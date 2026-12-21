package com.chipprbots.ethereum.forkbanner

import java.time.Clock

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import scala.concurrent.duration.*

import net.logstash.logback.argument.StructuredArguments.v

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.Logger

/** Watches the canonical chain for fork crossings (spec 036 US1, US2, US4) and logs them: the banner for a live one, an
  * ordinary line for one passed while catching up, and the countdown before the next.
  *
  * It hears the blocks the node makes canonical on the block topic, which both families publish to: the ETC importer
  * for each block it executes, the Engine API fork choice for each block it adopts. The topic does not hear every head:
  * a payload that extends the head is indexed as it is stored, so the fork choice that adopts it finds nothing to
  * publish. So the observer also reads the best header every [[PollEvery]], and the detector's walk back finds the
  * crossing block between two reads. It runs on its own actor, after the move is committed, so it takes no part in
  * import and adds nothing to its time (FR-002, SC-006).
  */
object ForkCrossingObserver extends Logger:

  /** The node's reads the observer needs, and nothing that writes. */
  final case class Chain(
      networkName: String,
      config: BlockchainConfig,
      bestHeader: () => Option[BlockHeader],
      parentOf: BlockHeader => Option[BlockHeader],
      genesis: () => BlockHeader
  )

  /** How often the best header is read: well inside a 12 s slot and the live window, and one store read. */
  val PollEvery: FiniteDuration = 2.seconds

  /** The timer's message: read the best header. */
  case object Poll

  type Command = NewBlockImported | Poll.type

  def apply(
      chain: Chain,
      settings: ForkBannerConfig,
      record: ForkCrossingRecord,
      clock: Clock = Clock.systemUTC(),
      pollEvery: FiniteDuration = PollEvery
  ): Behavior[Command] =
    Behaviors.setup { _ =>
      Behaviors.withTimers { timers =>
        val detector = new ForkCrossingDetector(ScheduledFork.of(chain.config), settings.liveWindow)
        val start = chain.bestHeader()
        start.foreach(detector.startFrom)
        val countdown = new ForkCountdown
        timers.startTimerWithFixedDelay(Poll, pollEvery)
        // the last header observed: a poll of an unmoved head reads it once and does nothing
        var last: Option[BlockHeader] = start
        def seen(header: BlockHeader): Unit =
          if !last.exists(_.hash == header.hash) then
            last = Some(header)
            observe(header, chain, settings, record, detector, countdown, clock)
        Behaviors.receiveMessage {
          // the head only: a block told for its logs below the head (a fork choice's jump, B-245; a stored side
          // block a reorganisation made canonical, B-1071) is not one, and the head's ancestry finds what it crossed
          case event: NewBlockImported if event.head =>
            seen(event.block.header)
            Behaviors.same
          case _: NewBlockImported =>
            Behaviors.same
          case Poll =>
            try chain.bestHeader().foreach(seen)
            catch case e: Exception => log.warn("The fork crossing observer could not read the best header", e)
            Behaviors.same
        }
      }
    }

  /** One canonical block: what it crossed, logged and recorded; then the countdown. Never throws: a crossing that
    * cannot be reported costs its line, not the observer.
    */
  private[forkbanner] def observe(
      header: BlockHeader,
      chain: Chain,
      settings: ForkBannerConfig,
      record: ForkCrossingRecord,
      detector: ForkCrossingDetector,
      countdown: ForkCountdown,
      clock: Clock
  ): Unit =
    try
      val now = clock.instant()
      detector.onCanonical(header, chain.parentOf, now).foreach {
        case Detection.Live(forks, block, parent) =>
          val crossing = ForkCrossing(
            forks = forks.map(_.name),
            network = chain.networkName,
            chainId = chain.config.chainId.value,
            number = block.number.value,
            hash = "0x" + block.hashAsHexString,
            timestamp = block.unixTimestamp.toLong,
            forkIdBefore = forkIdAt(chain, parent),
            forkIdAfter = forkIdAt(chain, block),
            seenAt = now,
            live = true
          )
          record.add(crossing)
          logBanner(crossing, settings)
        case Detection.CaughtUp(forks, at, crossedAt) =>
          val where = crossedAt.fold("further back than the node looks")(b => s"at block ${b.number.value}")
          log.info(
            s"Fork ${forks.map(_.name).mkString(" + ")} is active at block ${at.number.value}: crossed $where while " +
              "the node was catching up, so no banner"
          )
      }
      if settings.countdown && detector.isLive(header, now) then
        countdown.at(header, detector.pending).foreach(line => log.info(line))
    catch
      case e: Exception => log.warn("The fork crossing at block {} was not reported", header.number.value.toString, e)

  /** The EIP-2124 fork id at `header`, computed as the handshake computes it (FR-008): `0xfc64ec04, next 1150000`. */
  private[forkbanner] def forkIdAt(chain: Chain, header: BlockHeader): String =
    val genesis = chain.genesis()
    ForkBanner.forkId(
      ForkId.create(genesis.hash.value, genesis.unixTimestamp.toLong, chain.config)(
        header.number.value,
        header.unixTimestamp.toLong
      )
    )

  /** The banner at INFO (FR-003): the summary line and the box in a text log; with art off the facts on one line; in a
    * JSON log the facts as fields and no art, so the line stays one JSON object (FR-006). A box that cannot be drawn is
    * a WARN and the facts line: the crossing is never lost to its art.
    */
  private def logBanner(c: ForkCrossing, settings: ForkBannerConfig): Unit =
    if settings.jsonOutput || !settings.art then logFacts(c)
    else
      scala.util.Try(ForkBanner.message(c, BuildInfo.version)) match
        case scala.util.Success(banner) => log.info(banner)
        case scala.util.Failure(e) =>
          log.warn("The fork banner could not be drawn; its facts follow", e)
          logFacts(c)

  private def logFacts(c: ForkCrossing): Unit =
    log.info(
      "Fork activated: {} on {} (chain id {}) at block {} hash {} timestamp {}; fork id {} -> {}",
      v("fork", ForkBanner.forkNames(c.forks)),
      v("network", c.network),
      v("chain_id", c.chainId.toString),
      v("block_number", c.number.toString),
      v("block_hash", c.hash),
      v("block_timestamp", c.timestamp),
      v("fork_id_before", c.forkIdBefore),
      v("fork_id_after", c.forkIdAfter)
    )
