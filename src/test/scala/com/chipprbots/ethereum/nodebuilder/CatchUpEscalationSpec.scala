package com.chipprbots.ethereum.nodebuilder

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.collection.mutable.ArrayBuffer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EscalationHandler.Outcome
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.consensus.engine.PayloadStatus
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.ledger.StateRecovery
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** B-1299: a node that regular sync brings up to its consensus client's head, through the real node cake: the fork
  * choices, the recovery each asks for, the watch, and the port the sync controller gives the state up with. The clock
  * is moved by hand, a slot with each fork choice.
  */
class CatchUpEscalationSpec extends AnyFlatSpec with Matchers:

  private given IORuntime = IORuntime.global

  private val Slot = EscalationWatch.SlotMillis

  /** The first block of the consensus client's chain whose header is stored: its parent is not. */
  private val Gap = 5000

  final private class Started(mode: StateConfig.Mode) extends StdNode(Config) with EphemBlockchainTestSetup:
    override lazy val ioRuntime: IORuntime = IORuntime.global
    implicit override def blockchainConfig: BlockchainConfig = Config.blockchains.blockchains("mordor")
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new EphemDataSourceComponent
        with LocalPruningConfigBuilder
        with Storages.DefaultStorages
        with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = true
        override protected def stateConfig: StateConfig =
          val config = StateConfig(Config.config)
          config.copy(pruning = config.pruning.copy(mode = mode))

    @volatile private var millis = 0L
    override protected def escalationNow(): Long = millis
    @volatile var peers = true
    override protected def hasPeers(): Boolean = peers

    GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages).loadGenesisData()
    val handed: ArrayBuffer[EscalationWatch.Request] = ArrayBuffer.empty
    // in the place of the sync controller, which gives the state up when the port says so
    escalationRequests.set(request => handed.synchronized(handed += request): Unit)

    private def header(number: Int, parent: ByteString): BlockHeader =
      Fixtures.Blocks.ValidBlock.header.copy(parentHash = BlockHash(parent), number = BlockNumber(number))

    private var tip = header(Gap, ByteString(Array.fill[Byte](32)(9)))
    storeByHash(tip)

    // as a payload that waits for its parent is stored: by its hash, with no height
    private def storeByHash(of: BlockHeader): Unit =
      storagesInstance.storages.blockHeadersStorage.put(of.hash.value, of).commit()

    /** The consensus client sent `blocks` blocks before the fork choices begin. */
    def sent(blocks: Int): Unit = (1 to blocks).foreach { _ =>
      tip = header(tip.number.value.toInt + 1, tip.hash.value)
      storeByHash(tip)
    }

    def anchored: Boolean = storagesInstance.storages.pathStateStorage.get.anchor.isDefined
    def held: Option[String] = stateEscalationPort.get.held

    /** Regular sync imported the chain up to block `number`. */
    def imported(number: Int): Unit =
      val hash = ByteString(BigInt(number).toByteArray.reverse.padTo(32, 0.toByte))
      storagesInstance.storages.blockNumberMappingStorage
        .put(number, hash)
        .and(storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(hash, number)))
        .commit()

    /** A slot: the consensus client sends its next block and names it the head; the refusal is counted on return. */
    def slot(): Unit =
      millis += Slot
      tip = header(tip.number.value.toInt + 1, tip.hash.value)
      storeByHash(tip)
      engineApiService
        .forkchoiceUpdated(
          ForkChoiceState(tip.hash.value, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash),
          None
        )
        .unsafeRunSync()
        .toOption
        .get
        .payloadStatus
        .status shouldBe PayloadStatus.Syncing
      // one thread recovers: a recovery asked for after the fork choice's ends after it was told to the watch
      val sink = new StateRecovery.Sink:
        def executed(
            block: com.chipprbots.ethereum.domain.Block,
            receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
            accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
        ): Unit = ()
        def rejected(
            block: com.chipprbots.ethereum.domain.Block,
            error: com.chipprbots.ethereum.ledger.BlockExecutionError,
            above: List[com.chipprbots.ethereum.domain.Block]
        ): Unit = ()
      val unknown = ByteString(BigInt(millis).toByteArray.reverse.padTo(32, 7.toByte))
      val ended = stateRecovery.get.requestFor(unknown, sink, "a test").outcome
      ended.get(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe a[StateRecovery.Outcome.MissingHeader]

  "A node that is no archive" should "keep its state while regular sync brings it up to the consensus client's head" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      (1 to 200).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      node.handed shouldBe empty
      node.anchored shouldBe true
    }

  it should "give its state up when it stops on the way, 64 refused fork choices after the last block it imported" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      (1 to 100).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      (1 to 63).foreach(_ => node.slot())
      node.handed shouldBe empty
      (1 to 2).foreach(_ => node.slot())
      node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
      // nothing else stands between the verdict and the clear
      val port = node.stateEscalationPort.get
      port.decide(node.handed.head, 1L) match
        case Outcome.Escalate(record, givenUpFor, _) => port.clear(record, givenUpFor) shouldBe true
        case other                                   => fail(s"not acted on: $other")
      node.anchored shouldBe false
    }

  // more blocks than a recovery covers are stored over the gap: a consensus client that waited for a day and more
  it should "keep its state while it imports, however many blocks its consensus client sent" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      node.sent(8200)
      // few slots: each walks down all of it, and one refusal as a head out of reach would have the state given up
      (1 to 5).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      node.handed shouldBe empty
    }

  it should "keep its state while it has no peers, and give it up when it has them and still stands" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      node.peers = false
      (1 to 200).foreach(_ => node.slot())
      node.peers = true
      (1 to 64).foreach(_ => node.slot())
      node.handed shouldBe empty
      node.slot()
      node.handed.map(_.kind).toList shouldBe List(EscalationKind.LocalFault)
    }

  "An archive" should "not wait for its operator while regular sync brings it up to the consensus client's head" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Archive)
      (1 to 200).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      node.held shouldBe None
    }

  it should "wait for its operator when it stops on the way" taggedAs (UnitTest, ConsensusTest) in {
    val node = new Started(StateConfig.Mode.Archive)
    (1 to 100).foreach { i =>
      node.imported(i * 20)
      node.slot()
    }
    (1 to 65).foreach(_ => node.slot())
    node.held.get should include("a header of its chain is not stored")
    node.anchored shouldBe true
  }
