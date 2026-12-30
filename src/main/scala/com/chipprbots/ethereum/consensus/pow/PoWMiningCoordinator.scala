package com.chipprbots.ethereum.consensus.pow

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.Signal
import org.apache.pekko.actor.typed.scaladsl.AbstractBehavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator.CoordinatorProtocol
import com.chipprbots.ethereum.consensus.pow.miners.EthashDAGManager
import com.chipprbots.ethereum.consensus.pow.miners.EthashMiner
import com.chipprbots.ethereum.consensus.pow.miners.Miner
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.jsonrpc.EthMiningService
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder

object PoWMiningCoordinator:
  trait CoordinatorProtocol

  /** How long the miner waits before it asks again whether it can mine, while it cannot (B-424): the node is syncing,
    * or holds no best block, or not the state of it. A turn is asked for again after this, never at once: at once, a
    * node that cannot mine spun on the actor and logged an ERROR per turn (19 k a second during a SNAP sync).
    */
  val NotReadyRetryDelay: FiniteDuration = 2.seconds

  /** How long the miner waits before its next round after a round that failed (B-428), the first time: a build that
    * failed (EthashMiner's `handleError`) was retried at once, so a build that fails every time spun on the actor and
    * logged an ERROR per turn. Each failure in a row doubles the wait, up to [[MaxErrorRetryDelay]]; a round that ends
    * any other way starts the count again.
    */
  val ErrorRetryDelay: FiniteDuration = 2.seconds

  /** The longest wait after failed rounds in a row (B-428). */
  val MaxErrorRetryDelay: FiniteDuration = 1.minute

  /** The wait before the next round after `failures` failed rounds in a row (B-428): `base` after the first, doubled
    * for each further one, never more than `max`. The exponent is bounded before the shift, so no count overflows.
    */
  def errorRetryDelay(failures: Int, base: FiniteDuration, max: FiniteDuration): FiniteDuration =
    if failures <= 1 then base.min(max)
    else
      val doublings = math.min(failures - 1, 30)
      val baseNanos = base.toNanos
      // base * 2^doublings, or more than max once it would pass it (no Long overflow: checked before the shift)
      if baseNanos > (max.toNanos >> doublings) then max
      // in the coarsest unit that holds it exactly, so the log reads "400 milliseconds", not in nanoseconds
      else (baseNanos << doublings).nanos.min(max).toCoarsest

  /** How long the miner waits for the sync controller to say whether it is syncing. No answer counts as syncing: the
    * controller answers nothing while it imports a checkpoint, which it does inside its start.
    */
  val SyncStatusTimeout: FiniteDuration = 5.seconds

  final case class SetMiningMode(mode: MiningMode) extends CoordinatorProtocol

  case object MineNext extends CoordinatorProtocol

  case object StopMining extends CoordinatorProtocol

  case object MiningSuccessful extends CoordinatorProtocol

  case object MiningUnsuccessful extends CoordinatorProtocol

  /** A round found no template to seal, for `why` (B-626): the pending source built none on the head (the head is not
    * settled, the build failed, the node syncs), or none for the etherbase. The miner waits for a turn, as it does when
    * it cannot mine, rather than asking again at once.
    */
  final case class NoTemplate(why: String) extends CoordinatorProtocol

  /** A round failed before or during its nonce search, for `why` (B-428): the template could not be had, or the search
    * threw. Not a nonce search that found nothing (MiningUnsuccessful), after which the next round starts at once:
    * after this one it starts after a backoff (ErrorRetryDelay).
    */
  final case class MiningFailed(why: String) extends CoordinatorProtocol

  /** The sync controller's answer to the miner's GetStatus, or the ask's failure (B-424). */
  final private case class SyncStatusReply(status: Try[SyncProtocol.Status]) extends CoordinatorProtocol

  /** A mining round (a block built and a nonce searched, off the actor, EthashMiner.processMining) has ended. Only a
    * round's own end starts the next: one round at most is in flight, whatever starts and stops arrive meanwhile
    * (B-279, forge: a round that ended after a stop and a start ran beside the resumed one, two loops for good).
    */
  private case object RoundDone extends CoordinatorProtocol

  /** A round ended with no template to seal (B-626): the next turn is asked for after the retry delay. */
  final private case class RoundFoundNoTemplate(why: String) extends CoordinatorProtocol

  /** A round failed (B-428): the next turn is asked for after the error backoff. `cause`: the throwable the round's
    * future failed with, if it did, logged with its stack trace.
    */
  final private case class RoundFailed(why: String, cause: Option[Throwable]) extends CoordinatorProtocol

  /** The key of the timer that asks for a turn again, while the miner cannot mine or after a failed round (B-428): one
    * at a time.
    */
  private case object NotReadyRetryKey

  // MiningMode will allow to remove MockerMiner
  enum MiningMode:
    case RecurrentMining // for normal mining
    case OnDemandMining // for testing

  sealed trait MiningResponse

  case object MiningComplete extends MiningResponse

  /** @param work
    *   the node's template to seal (B-626): the pending source's `work`, the block `eth_getWork` serves
    * @param etherbase
    *   the etherbase an operator chose, if any (B-648): with none the miner does not mine
    * @param recordRunning
    *   told whether the coordinator mines (recurrent mode) or not, on its own thread and in its PostStop handler, so an
    *   atomic set only (B-583): PoWMining keeps it per instance, for `eth_mining`, and writes `pow_miner_running`
    */
  def apply(
      syncController: TypedActorRef[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
      ethMiningService: EthMiningService,
      blockCreator: PoWBlockCreator,
      blockchainReader: BlockchainReader,
      configBuilder: BlockchainConfigBuilder,
      minerOpt: Option[Miner] = None,
      notReadyRetryDelay: FiniteDuration = NotReadyRetryDelay,
      syncStatusTimeout: FiniteDuration = SyncStatusTimeout,
      work: () => IO[Either[String, PendingBlockAndState]],
      etherbase: () => Option[Address],
      errorRetryDelay: FiniteDuration = ErrorRetryDelay,
      maxErrorRetryDelay: FiniteDuration = MaxErrorRetryDelay,
      recordRunning: Boolean => Unit = PoWMiningMetrics.recordMinerRunning
  ): Behavior[CoordinatorProtocol] =
    Behaviors
      .setup[CoordinatorProtocol](context =>
        Behaviors.withTimers[CoordinatorProtocol](timers =>
          new PoWMiningCoordinator(
            context,
            timers,
            syncController,
            ethMiningService,
            blockCreator,
            blockchainReader,
            configBuilder,
            minerOpt,
            notReadyRetryDelay,
            syncStatusTimeout,
            work,
            etherbase,
            errorRetryDelay,
            maxErrorRetryDelay,
            recordRunning
          )
        )
      )

class PoWMiningCoordinator private (
    context: ActorContext[CoordinatorProtocol],
    timers: TimerScheduler[CoordinatorProtocol],
    syncController: TypedActorRef[SyncController.Command],
    ethMiningService: EthMiningService,
    blockCreator: PoWBlockCreator,
    blockchainReader: BlockchainReader,
    configBuilder: BlockchainConfigBuilder,
    minerOpt: Option[Miner],
    notReadyRetryDelay: FiniteDuration,
    syncStatusTimeout: FiniteDuration,
    work: () => IO[Either[String, PendingBlockAndState]],
    etherbase: () => Option[Address],
    errorRetryDelayBase: FiniteDuration,
    maxErrorRetryDelay: FiniteDuration,
    recordRunning: Boolean => Unit
) extends AbstractBehavior[CoordinatorProtocol](context):

  import configBuilder.*
  import PoWMiningCoordinator.*
  import PoWMiningCoordinator.MiningMode.*

  // CE3: Using global IORuntime for typed actor operations
  implicit private val scheduler: IORuntime = IORuntime.global
  private val log = context.log
  private val dagManager = new EthashDAGManager(blockCreator)

  // B-424, core-geth's miner.update: mining waits while the node syncs, until the sync has once reached the head peers
  // announced. From then on a sync event does not pause it, or a peer that announces a block it never sends would stop
  // this node's mining for good (go-ethereum stops listening to the downloader after its first DoneEvent).
  private var syncedOnce: Boolean = false

  // Why the miner is waiting, if it is: said once when the wait begins or its reason changes, not on every retry.
  private var waitingFor: Option[String] = None

  // A round is running off the actor (B-279): nothing starts another until it ends (RoundDone).
  private var roundInFlight: Boolean = false

  // Rounds that failed in a row (B-428): the wait before the next one grows with it. A round that ends any other way
  // (a block found, a search that found none, no template), a wait while the miner cannot mine, a start and a stop set
  // it back to 0.
  private var failuresInARow: Int = 0

  override def onMessage(msg: CoordinatorProtocol): Behavior[CoordinatorProtocol] = msg match
    case SetMiningMode(mode) =>
      log.info("Received message {}", SetMiningMode(mode))
      switchMiningMode(mode)

  // Spec 029 slice 7: whatever stops the coordinator (StopMining, a stop from outside, a failure), the miner-running
  // gauge reads 0 afterwards. Pekko delivers PostStop to the behaviour current when the actor stopped, so each of the
  // three behaviours carries the handler: this one before the first SetMiningMode, and the two below.
  override def onSignal: PartialFunction[Signal, Behavior[CoordinatorProtocol]] = { case PostStop =>
    recordRunning(false)
    this
  }

  private def recordStoppedOnPostStop(
      behavior: Behaviors.Receive[CoordinatorProtocol]
  ): Behavior[CoordinatorProtocol] =
    behavior.receiveSignal { case (_, PostStop) =>
      recordRunning(false)
      Behaviors.same
    }

  private def handleMiningRecurrent(): Behavior[CoordinatorProtocol] =
    recordStoppedOnPostStop(Behaviors.receiveMessage[CoordinatorProtocol] {
      case SetMiningMode(mode) =>
        log.info("Received message {}", SetMiningMode(mode))
        switchMiningMode(mode)

      case MineNext =>
        log.debug("Received message MineNext")
        if roundInFlight then () // the running round's end asks for the next turn
        else if syncedOnce then mineOnBestBlock()
        else askSyncStatus()
        Behaviors.same

      case RoundDone =>
        roundInFlight = false
        failuresInARow = 0
        context.self ! MineNext
        Behaviors.same

      case RoundFoundNoTemplate(why) =>
        roundInFlight = false
        waitForTurn(why) // sets the failures in a row back to 0
        Behaviors.same

      case RoundFailed(why, cause) =>
        roundInFlight = false
        failuresInARow += 1
        val delay = PoWMiningCoordinator.errorRetryDelay(failuresInARow, errorRetryDelayBase, maxErrorRetryDelay)
        cause match
          case Some(ex) =>
            log.warn("Mining round failed ({} in a row): {}. Next round in {}", failuresInARow, why, delay, ex)
          case None => log.warn("Mining round failed ({} in a row): {}. Next round in {}", failuresInARow, why, delay)
        timers.startSingleTimer(NotReadyRetryKey, MineNext, delay)
        Behaviors.same

      case SyncStatusReply(reply) =>
        reply match
          case Success(SyncProtocol.Status.SyncDone) =>
            if !syncedOnce then
              log.info("Sync has reached the head peers announced: sync events no longer pause mining")
              syncedOnce = true
            mineOnBestBlock()
          // nothing to catch up to: a lone miner, or peers no higher than this node (go-ethereum mines then too)
          case Success(SyncProtocol.Status.NotSyncing)   => mineOnBestBlock()
          case Success(_: SyncProtocol.Status.Syncing)   => waitForTurn("the node is syncing")
          case Success(SyncProtocol.Status.Stopped(why)) =>
            // why says what ends it: a restart does for a sync that stopped for good, not for an archive that waits for
            // its operator (B-1149)
            waitForTurn(s"the sync has stopped: $why")
          case Failure(_) =>
            waitForTurn("the sync controller did not say whether it is syncing (starting, or importing a checkpoint)")
        Behaviors.same

      case StopMining =>
        // B-279: paused, not stopped. PoWMining keeps this actor's ref for the node's life and spawns it only once, at
        // start, so a stopped coordinator left every later miner_start messaging a dead actor while answering success.
        // Paused, it mines nothing and waits for SetMiningMode (miner_start) to resume.
        log.info("Mining stopped; the coordinator waits for a start")
        timers.cancel(NotReadyRetryKey)
        waitingFor = None
        failuresInARow = 0
        recordRunning(false)
        paused()
    })

  /** Mining stopped (miner_stop): nothing is mined; a start resumes it. A reply to work asked for before the stop, a
    * turn or a sync status, is dropped.
    */
  private def paused(): Behavior[CoordinatorProtocol] =
    recordStoppedOnPostStop(Behaviors.receiveMessage[CoordinatorProtocol] {
      case SetMiningMode(mode) =>
        log.info("Received message {}", SetMiningMode(mode))
        switchMiningMode(mode)
      case RoundDone | RoundFoundNoTemplate(_) | RoundFailed(_, _) =>
        // the round that ran across the stop has ended; a start from here begins one at once
        roundInFlight = false
        Behaviors.same
      case _ => Behaviors.same
    })

  /** On-demand mining (tests only): nothing is mined by itself. A round that ran across the switch from recurrent
    * mining still ends here, and a turn or a sync status asked for before it may still come: they were a MatchError,
    * which stopped the coordinator (forge, B-428).
    */
  private def handleMiningOnDemand(): Behavior[CoordinatorProtocol] =
    recordStoppedOnPostStop(Behaviors.receiveMessage[CoordinatorProtocol] {
      case SetMiningMode(mode) =>
        log.info("Received message {}", SetMiningMode(mode))
        switchMiningMode(mode)
      case RoundDone | RoundFoundNoTemplate(_) | RoundFailed(_, _) =>
        // the round that ran across the switch has ended; a switch back to recurrent mining begins one at once
        roundInFlight = false
        Behaviors.same
      case MineNext | SyncStatusReply(_) => Behaviors.same // asked for before the switch
    })

  private def switchMiningMode(mode: MiningMode): Behavior[CoordinatorProtocol] = mode match
    case RecurrentMining =>
      recordRunning(true)
      failuresInARow = 0 // a start, or a start again, is not one more failure in a row (forge, B-428)
      context.self ! MineNext
      handleMiningRecurrent()
    case OnDemandMining =>
      // On-demand mining (tests only) mines nothing by itself: not "running", also after a switch from recurrent.
      recordRunning(false)
      timers.cancel(NotReadyRetryKey)
      handleMiningOnDemand()

  private def askSyncStatus(): Unit =
    given Timeout = Timeout(syncStatusTimeout)
    context.ask[SyncController.Command, SyncProtocol.Status](
      syncController,
      replyTo => SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))
    )(SyncStatusReply(_))

  /** Mines on the best block if the node holds it and its state (B-424); otherwise asks for a turn again later. */
  private def mineOnBestBlock(): Unit =
    blockchainReader.getBestBlock match
      case None => waitForTurn("the best block is not stored (its header only, during a SNAP sync)")
      case Some(block) if !blockchainReader.holdsStateOf(block.header) =>
        waitForTurn("the state of the best block is not held")
      case Some(_) if roundInFlight => () // a status reply or a start that came while a round runs
      // B-648: core-geth's miner refuses to mine without an etherbase; nothing is built or sealed for none
      case Some(_) if etherbase().isEmpty => waitForTurn(EthashMiner.NoEtherbase)
      case Some(block) =>
        waitingFor.foreach(_ => log.info("Mining resumes on block {}", block.number))
        waitingFor = None
        mineWithEthash(block)

  private def waitForTurn(why: String): Unit =
    // the miner cannot mine now: whatever failed before is not in a row with what fails once it can (forge, B-428)
    failuresInARow = 0
    if !waitingFor.contains(why) then
      log.info("Mining waits: {}. Asked again every {}", why, notReadyRetryDelay)
      waitingFor = Some(why)
    timers.startSingleTimer(NotReadyRetryKey, MineNext, notReadyRetryDelay)

  private def mineWithEthash(bestBlock: Block): Unit =
    log.debug("Mining with Ethash")
    // B-626: the template the pending source keeps for the head, the one `eth_getWork` serves, built on a settled head
    // (spec 018 B-293) for the etherbase; not a block of the miner's own
    val miner = minerOpt.getOrElse(
      new EthashMiner(dagManager, blockCreator, syncController, ethMiningService, work, etherbase)
    )
    mine(miner, bestBlock)

  private def mine(miner: Miner, bestBlock: Block): Unit =
    roundInFlight = true
    miner
      .processMining(bestBlock)
      .onComplete {
        case Success(NoTemplate(why))   => context.self ! RoundFoundNoTemplate(why)
        case Success(MiningFailed(why)) => context.self ! RoundFailed(why, None)
        // B-428: a round whose future failed is a failed round too, not one that found no nonce; logged with its trace
        case Failure(ex) => context.self ! RoundFailed("the round's future failed", Some(ex))
        case Success(_)  => context.self ! RoundDone
      }(using context.executionContext)
