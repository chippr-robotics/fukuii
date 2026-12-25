package com.chipprbots.ethereum.blockchain.sync.snap.controller

import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.*
import com.chipprbots.ethereum.blockchain.sync.snap.SyncProgressMonitor
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** Everything `StateValidationModule` needs, as a stub (spec 016 FR-016 (b)): its `StateValidationState`, the hubs and
  * the environment. State is plain vars; the members these tests never reach throw.
  */
private[snap] class StubStateValidationState(
    val ctx: ActorContext[SNAPSyncController.Command],
    val timers: TimerScheduler[SNAPSyncController.Command]
) extends StateValidationState
    with SnapSharedState
    with SnapControllerEnv:

  // StateValidationState
  var healingValidatedRoot: Option[TrieRoot] = None

  // SnapSharedState
  var pivotBlock: Option[BigInt] = None
  var stateRoot: Option[TrieRoot] = None
  var currentPhase: SyncPhase = SyncPhase.StateValidation
  def progressMonitor: SyncProgressMonitor = notUsed("progressMonitor")
  def requestTracker: SNAPRequestTracker = notUsed("requestTracker")

  // SnapControllerEnv
  val snapSyncConfig: SNAPSyncConfig = SNAPSyncConfig()
  def syncConfig: SyncConfig = notUsed("syncConfig")
  def asyncLog: org.slf4j.Logger = notUsed("asyncLog")
  def appStateStorage: AppStateStorage = notUsed("appStateStorage")
  def stateStorage: StateStorage = notUsed("stateStorage")
  def evmCodeStorage: EvmCodeStorage = notUsed("evmCodeStorage")
  def flatSlotStorage: FlatSlotStorage = notUsed("flatSlotStorage")
  def snapValidationEc: ExecutionContext = notUsed("snapValidationEc")
  def networkPeerManager: ActorRef[NetworkPeerManagerActor.Command] = notUsed("networkPeerManager")
  def blockchainReader: BlockchainReader = notUsed("blockchainReader")
  def blockchainWriter: BlockchainWriter = notUsed("blockchainWriter")
  def peerEventBus: ActorRef[PeerEventBusActor.Command] = notUsed("peerEventBus")
  def syncController: ActorRef[SyncProtocol.SyncControllerReply] = notUsed("syncController")
  def childFactories: ChildFactories = notUsed("childFactories")
  def pathNodeStorageOpt: Option[PathNodeStorage] = notUsed("pathNodeStorageOpt")

  // StateIngest (spec 016 T055): forwards to the stores above, read on each call.
  val stateIngest: StateIngest = new ForwardingStateIngest(
    appStateStorage,
    stateStorage,
    flatSlotStorage,
    pathNodeStorageOpt,
    evmCodeStorage,
    blockchainReader,
    blockchainWriter
  )

  private def notUsed(what: String): Nothing =
    throw new UnsupportedOperationException(s"$what is not reached by StateValidationModuleSpec")

/** Spec 016 M2 stub test (FR-016 (b), T043): `StateValidationModule` mixed into a stub of its state interface and
  * capabilities, inside a `BehaviorTestKit` so that `ctx.self` and `ctx.log` are real.
  */
class StateValidationModuleSpec extends AnyFlatSpec with Matchers:

  private val root = TrieRoot(ByteString(Array.fill[Byte](32)(7)))

  /** A behaviour that validates on every message, as healing's clean exit does, and the stub it runs on. */
  private def newModule(): (StubStateValidationState & StateValidationModule, BehaviorTestKit[Command]) =
    var captured: StubStateValidationState & StateValidationModule = null
    val behavior = Behaviors.setup[Command] { ctx =>
      Behaviors.withTimers { timers =>
        val module = new StubStateValidationState(ctx, timers) with StateValidationModule
        captured = module
        Behaviors.receiveMessage { _ =>
          module.validateState()
          Behaviors.same
        }
      }
    }
    val kit = BehaviorTestKit(behavior)
    (captured, kit)

  "StateValidationModule" should "consume healing's clean signal for the current root and report completion" taggedAs UnitTest in {
    val (module, kit) = newModule()
    module.stateRoot = Some(root)
    module.pivotBlock = Some(BigInt(100))
    module.healingValidatedRoot = Some(root)

    kit.run(StateHealingComplete)

    module.healingValidatedRoot shouldBe None
    kit.selfInbox().receiveAll() shouldBe Seq(StateValidationComplete)
  }

  // the signal is of a root: one left from before a pivot refresh completes nothing, and neither does none
  it should "not report completion for a root healing did not report complete" taggedAs UnitTest in {
    val another = TrieRoot(ByteString(Array.fill[Byte](32)(8)))
    Seq(None, Some(another)).foreach { signal =>
      val (module, kit) = newModule()
      module.stateRoot = Some(root)
      module.pivotBlock = Some(BigInt(100))
      module.healingValidatedRoot = signal

      kit.run(StateHealingComplete)

      withClue(s"$signal: ") {
        module.healingValidatedRoot shouldBe signal
        kit.selfInbox().hasMessages shouldBe false
      }
    }
  }

  it should "not report completion with no state root or pivot" taggedAs UnitTest in {
    val (_, kit) = newModule()
    kit.run(StateHealingComplete)
    kit.selfInbox().hasMessages shouldBe false
  }
