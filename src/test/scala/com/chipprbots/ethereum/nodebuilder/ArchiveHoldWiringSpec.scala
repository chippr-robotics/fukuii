package com.chipprbots.ethereum.nodebuilder

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.collection.mutable.ArrayBuffer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EscalationHandler.Outcome
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranches
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.db.storage.pathstate.StateEscalation
import com.chipprbots.ethereum.jsonrpc.EthMiningService.SubmitWorkRequest
import com.chipprbots.ethereum.jsonrpc.EthMiningService.SubmitWorkResponse
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** B-1149 (forge, beacon): the way of a verdict on an archive through the real node cake (`StdNode`), as the sync
  * controller is given it: held over the starts of the node, handed on for the one clear its operator permitted, with
  * no cool-down in the way, decided and made by the node's own escalation port, and refused after that.
  */
class ArchiveHoldWiringSpec extends AnyFlatSpec with Matchers:

  private def hash(i: Int): ByteString = ByteString(Array.fill[Byte](32)(i.toByte))

  /** A start of an archive on `source`. */
  private class Started(source: EphemDataSource, allowed: Option[ByteString] = None)
      extends StdNode(Config)
      with EphemBlockchainTestSetup:
    override lazy val ioRuntime: IORuntime = IORuntime.global
    implicit override def blockchainConfig: BlockchainConfig = Config.blockchains.blockchains("mordor")
    private trait OnTheDatadir extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new OnTheDatadir with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = true
        override protected def stateConfig: StateConfig =
          val config = StateConfig(Config.config)
          config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Archive), archiveAllowClear = allowed)
    val handed: ArrayBuffer[EscalationWatch.Request] = ArrayBuffer.empty
    // in the place of the sync controller, which the mining service brings up and which takes them then
    def takesRequests(): Unit = escalationRequests.set(request => handed += request: Unit)
    def loadGenesis(): Unit =
      GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages).loadGenesisData()
    def anchored: Boolean = storagesInstance.storages.pathStateStorage.get.anchor.isDefined
    def appState = storagesInstance.storages.appStateStorage

  private val branch = EscalationWatch.Branch(
    GivenUpBranch(20, hash(1)),
    () => Iterator(GivenUpBranch(21, hash(2)), GivenUpBranch(20, hash(1))),
    Some(BigInt(10).pow(18))
  )

  for (chain, refuse) <- Seq[(String, EscalationWatch => Unit)](
      ("proof of work", _.branchUnreachable(branch, "[20-21]", "below the records")),
      ("proof of stake", _.refusedUnreachable("01010101", "below the records", Some(hash(1))))
    )
  do
    s"The escalation port of an archive ($chain)" should
      "hold the node over a restart, clear once on the operator's word with no cool-down, and refuse after it" taggedAs UnitTest in {
        val source = EphemDataSource()
        val first = new Started(source)
        first.loadGenesis()
        first.anchored shouldBe true
        first.takesRequests()
        refuse(first.escalationWatch.get)
        first.handed shouldBe empty
        first.stateEscalationPort.get.held.get should include("below the records")

        // an escalation a moment ago: another node would cool down for hours
        val now = System.currentTimeMillis()
        first.appState
          .put(
            StateEscalation.Key,
            StateEscalation.encode(StateEscalation(now, EscalationKind.LocalFault, hash(9), 3))
          )
          .commit()
        val second = new Started(source, Some(hash(1)))
        val port = second.stateEscalationPort.get
        port.held should not be empty
        // while it is held a solution is not taken, whatever the work (forge F3)
        second.ethMiningService
          .submitWork(SubmitWorkRequest(ByteString(new Array[Byte](8)), hash(5), hash(6)))
          .unsafeRunSync()(using IORuntime.global) shouldBe Right(SubmitWorkResponse(false))
        second.takesRequests()
        refuse(second.escalationWatch.get)
        second.handed should have size 1
        port.decide(second.handed.head, now + 1) match
          case Outcome.Escalate(record, givenUpFor, _) =>
            record.headHash shouldBe hash(1)
            givenUpFor shouldBe Option.when(chain == "proof of work")(branch.first)
            port.clear(record, givenUpFor) shouldBe true
          case other => fail(s"not acted on: $other")
        (second.anchored, port.held, second.appState.getArchiveHold()) shouldBe ((false, None, None))

        // A sync ended with a state again, and the chain is refused still: the word is used up. The state is a genesis
        // here, on a new source with the records the clear wrote
        val third = new Started(EphemDataSource(), Some(hash(1)))
        third.loadGenesis()
        for key <- Seq(StateEscalation.Key, GivenUpBranches.Key); value <- second.appState.get(key) do
          third.appState.put(key, value).commit()
        third.anchored shouldBe true
        third.takesRequests()
        refuse(third.escalationWatch.get)
        third.handed shouldBe empty
        third.stateEscalationPort.get.held should not be empty
        third.anchored shouldBe true
      }
