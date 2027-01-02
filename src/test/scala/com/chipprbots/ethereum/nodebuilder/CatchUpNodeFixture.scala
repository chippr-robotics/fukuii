package com.chipprbots.ethereum.nodebuilder

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.collection.mutable.ArrayBuffer

import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EscalationHandler
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.consensus.engine.PayloadStatus
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockAccessList
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.StateRecovery
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** A node behind its consensus client, through the real node cake: the fork choices, the recovery each asks for, the
  * watch, and the port the sync controller gives the state up with. Both clocks are moved by hand (B-1341). On
  * Sepolia's configuration: a chain that a consensus client drives.
  */
trait CatchUpNodeFixture extends Matchers:

  private given IORuntime = IORuntime.global

  protected val Slot = EscalationWatch.SlotMillis

  /** The first block of the consensus client's chain whose header is stored: its parent is not. */
  private val Gap = 5000

  /** @param opened
    *   the data directory of a node that stopped, for one started on it again
    * @param network
    *   whose configuration the node has
    * @param allowed
    *   the block an archive's operator permitted one clear for
    */
  final protected class Started(
      mode: StateConfig.Mode,
      opened: Option[EphemDataSource] = None,
      network: String = "sepolia",
      allowed: Option[ByteString] = None
  ) extends StdNode(Config)
      with EphemBlockchainTestSetup:
    // lazy: the traits below build the storages before this body runs
    lazy val disk: EphemDataSource = opened.getOrElse(EphemDataSource())
    override lazy val ioRuntime: IORuntime = IORuntime.global
    implicit override def blockchainConfig: BlockchainConfig = Config.blockchains.blockchains(network)
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      trait Own extends EphemDataSourceComponent:
        override val dataSource: EphemDataSource = disk
      new Own with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = true
        override protected def stateConfig: StateConfig =
          val config = StateConfig(Config.config)
          config.copy(pruning = config.pruning.copy(mode = mode), archiveAllowClear = allowed)

    @volatile private var millis = 0L
    override protected def escalationNow(): Long = millis
    // the wall clock: ahead of the other by what the machine slept, and by what somebody set it
    @volatile private var wallAhead = 1_800_000_000_000L
    override protected def escalationWallClock(): Long = millis + wallAhead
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

    /** Time passes, and nothing is asked of the node: it does not run, or its consensus client does not. */
    def away(slots: Long): Unit = millis += slots * Slot

    /** The machine sleeps, or its wall clock is set: the clock the refusals are counted by stands still meanwhile. */
    def wallClockMoves(slots: Long): Unit = wallAhead += slots * Slot

    def now: Long = millis

    /** The consensus client's chain grew by `blocks` blocks that it did not send: the next slot's stands on them. */
    def missed(blocks: Int): Unit =
      val parent = ByteString(BigInt(tip.number.value.toInt + blocks).toByteArray.reverse.padTo(32, 8.toByte))
      tip = header(tip.number.value.toInt + blocks + 1, parent)
      storeByHash(tip)

    /** The node follows its consensus client: a fork choice names the head it has, and is answered VALID. */
    def followed(): Unit =
      forkChoice(blockchainReader.genesisHeader.hash.value) shouldBe PayloadStatus.Valid

    /** A slot: the consensus client sends its next block and names it the head; the refusal is counted on return. */
    def slot(): Unit =
      millis += Slot
      tip = header(tip.number.value.toInt + 1, tip.hash.value)
      storeByHash(tip)
      refusedTip()

    /** A slot in which the consensus client names a head whose block the node was never sent: no recovery is asked for.
      */
    def namesAnUnknownHead(): Unit =
      millis += Slot
      asked += 1
      forkChoice(ByteString(BigInt(asked).toByteArray.reverse.padTo(32, 6.toByte))) shouldBe PayloadStatus.Syncing

    /** The consensus client names the head it named last once more, `afterMillis` later. */
    def namedAgain(afterMillis: Long): Unit =
      millis += afterMillis
      refusedTip()

    private def forkChoice(head: ByteString): PayloadStatus =
      engineApiService
        .forkchoiceUpdated(ForkChoiceState(head, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash), None)
        .unsafeRunSync()
        .toOption
        .get
        .payloadStatus
        .status

    private def refusedTip(): Unit =
      forkChoice(tip.hash.value) shouldBe PayloadStatus.Syncing
      // one thread recovers: a recovery asked for after the fork choice's ends after it was told to the watch
      val sink = new StateRecovery.Sink:
        def executed(block: Block, receipts: Seq[Receipt], accessList: Option[BlockAccessList]): Unit = ()
        def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = ()
      asked += 1
      val unknown = ByteString(BigInt(asked).toByteArray.reverse.padTo(32, 7.toByte))
      val ended = stateRecovery.get.requestFor(unknown, sink, "a test").outcome.get(60, TimeUnit.SECONDS)
      if stateFaulted then ended shouldBe a[StateRecovery.Outcome.LocalFault]
      else ended shouldBe a[StateRecovery.Outcome.MissingHeader]

    private var asked = 0
    private def stateFaulted: Boolean = storagesInstance.storages.pathStateStorage.get.hasFailedClosed

    /** The node finds its own state damaged, and neither writes to it nor reads it any more. */
    def damaged(): Unit = storagesInstance.storages.pathStateStorage.get.failClosed("a test damaged it")

    /** Regular sync could not execute a block of the consensus client's chain, for a fault of this node's state. */
    def importMetAFault(): Unit = consensusAdapter.tellOfAStateFault(
      Block(
        Fixtures.Blocks.ValidBlock.header.copy(difficulty = Difficulty(0)),
        Fixtures.Blocks.ValidBlock.body
      ),
      "a test's fault"
    )

    def watch: EscalationWatch = escalationWatch.get
    def pathState: PathStateStorage = storagesInstance.storages.pathStateStorage.get

    /** The last verdict is decided, and the state cleared for it, as the sync controller does both. */
    def clearAsDecided(beforeTheClear: => Unit = ()): Boolean =
      val port = stateEscalationPort.get
      port.decide(handed.last, now) match
        case EscalationHandler.Outcome.Escalate(record, givenUpFor, _) =>
          beforeTheClear
          port.clear(record, givenUpFor)
        case other => fail(s"not decided: $other")

    private val executing = new CountDownLatch(1)
    private val executed = new CountDownLatch(1)

    // the seam for tests that BlockExecution names: what calls it is the node's own
    override lazy val blockExecution: BlockExecution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation,
      blocksAtWork
    ):
      override def executeAndValidateStaged(
          block: Block,
          alreadyValidated: Boolean,
          staged: StagedBlockState
      )(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
        executing.countDown()
        executed.await(600, TimeUnit.SECONDS): Unit
        Left(BlockExecutionError.MissingParentError)

    /** `meanwhile`, while the first block above the head is executed: by `engine_newPayload` or by regular sync, both
      * through the node's block execution.
      */
    def whileABlockExecutes(meanwhile: => Unit): Unit =
      val block = Block(header(1, blockchainReader.genesisHeader.hash.value), Fixtures.Blocks.ValidBlock.body)
      val thread = new Thread(() => blockExecution.executeAndValidateBlockFull(block, alreadyValidated = true): Unit)
      thread.setDaemon(true)
      thread.start()
      try
        executing.await(60, TimeUnit.SECONDS) shouldBe true
        meanwhile
      finally
        executed.countDown()
        thread.join(60000)
