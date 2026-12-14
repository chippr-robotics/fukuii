package com.chipprbots.ethereum
package consensus
package pow

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.DispatcherSelector
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.concurrent.duration.*

import com.chipprbots.ethereum.consensus.blocks.TestBlockGenerator
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.mining.FullMiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.mining.Protocol.AdditionalPoWProtocolData
import com.chipprbots.ethereum.consensus.mining.Protocol.EngineApi
import com.chipprbots.ethereum.consensus.mining.Protocol.MockedPow
import com.chipprbots.ethereum.consensus.mining.Protocol.NoAdditionalPoWData
import com.chipprbots.ethereum.consensus.mining.Protocol.PoW
import com.chipprbots.ethereum.consensus.mining.Protocol.RestrictedPoW
import com.chipprbots.ethereum.consensus.mining.Protocol.RestrictedPoWMinerData
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.mining.wrongMiningArgument
import com.chipprbots.ethereum.consensus.mining.wrongValidatorsArgument
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator.CoordinatorProtocol
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.blocks.RestrictedPoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.miners.MinerProtocol
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerProtocol
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerResponse
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerResponses.MinerNotExist
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.domain.BlockchainImpl
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.ledger.BlockPreparator
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.nodebuilder.Node
import com.chipprbots.ethereum.utils.Logger

/** Implements standard Ethereum mining (Proof of Work).
  */
class PoWMining private (
    val vm: VMImpl,
    evmCodeStorage: EvmCodeStorage,
    blockchain: BlockchainImpl,
    blockchainReader: BlockchainReader,
    val config: FullMiningConfig[EthashConfig],
    val validators: ValidatorsExecutor,
    val blockGenerator: PoWBlockGenerator,
    val difficultyCalculator: DifficultyCalculator
) extends TestMining
    with Logger:

  type Config = EthashConfig

  final private val _blockPreparator = new BlockPreparator(
    vm = vm,
    signedTxValidator = validators.signedTransactionValidator,
    blockchain = blockchain,
    blockchainReader = blockchainReader
  )

  // Written under `mutex` at start, read by RPC threads (hasInternalMiner, sendMiner): volatile (forge, B-279).
  @volatile private[pow] var minerCoordinatorRef: Option[ActorRef[CoordinatorProtocol]] = None
  @volatile private[pow] var mockedMinerRef: Option[ActorRef[MockedMiner.Command]] = None

  // B-583: whether this instance's coordinator mines (recurrent mode), for `eth_mining`. It was read from the JVM-wide
  // `pow_miner_running` gauge, which every node in one JVM (tests) shares. Set on the coordinator's thread and in its
  // PostStop handler: an atomic set only.
  private val minerRunning = new java.util.concurrent.atomic.AtomicBoolean(false)

  // Captured at spawn time to provide the Typed Scheduler (ask) and ignoreRef (fire-and-forget).
  private var minerSystem: Option[org.apache.pekko.actor.typed.ActorSystem[Nothing]] = None

  final val BlockForgerDispatcherId = "fukuii.async.dispatchers.block-forger"
  implicit private val timeout: Timeout = 20.seconds

  // Spec 023 S5b-2: whether the built-in miner was last told to mine (StartMining) rather than to stop (StopMining): what
  // the fence records, so that the unfence starts it again only if it ran. Set as the command is sent, not when the
  // coordinator acts on it (isMinerRunning), and for the mocked miner too, which records nothing.
  private val toldToMine = new java.util.concurrent.atomic.AtomicBoolean(false)

  override def sendMiner(msg: MinerProtocol): Unit =
    msg match
      case mineBlocks: MockedMiner.MineBlocks =>
        // Fire-and-forget MineBlocks: no reply target needed.
        for ref <- mockedMinerRef; sys <- minerSystem do ref ! MockedMiner.Send(mineBlocks, sys.ignoreRef)
      case MinerProtocol.StartMining =>
        toldToMine.set(true)
        for ref <- mockedMinerRef; sys <- minerSystem do ref ! MockedMiner.Send(MockedMiner.StartMining, sys.ignoreRef)
        minerCoordinatorRef.foreach(
          _ ! PoWMiningCoordinator.SetMiningMode(PoWMiningCoordinator.MiningMode.RecurrentMining)
        )
      case MinerProtocol.StopMining =>
        toldToMine.set(false)
        for ref <- mockedMinerRef; sys <- minerSystem do ref ! MockedMiner.Send(MockedMiner.StopMining, sys.ignoreRef)
        minerCoordinatorRef.foreach(_ ! PoWMiningCoordinator.StopMining)
      case _ => log.warn("SendMiner method received unexpected message {}", msg)

  // no interactions are done with minerCoordinatorRef using the ask pattern
  override def askMiner(msg: MockedMinerProtocol): IO[MockedMinerResponse] =
    (mockedMinerRef, minerSystem) match
      case (Some(ref), Some(sys)) =>
        import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
        implicit val scheduler: Scheduler = sys.scheduler
        IO.fromFuture(IO(ref.ask[MockedMinerResponse](replyTo => MockedMiner.Send(msg, replyTo))))
      case _ => IO.pure(MinerNotExist)

  private val mutex = new Object

  /** Whether this node runs a built-in miner: a coordinator (PoW, restricted PoW) or the mocked miner. None when mining
    * is disabled in the configuration, or on an Engine API node (B-279: miner_start and miner_stop say so).
    */
  def hasInternalMiner: Boolean = minerCoordinatorRef.isDefined || mockedMinerRef.isDefined

  /** Whether this node's built-in miner is mining now, as its coordinator last recorded (B-279, B-583). */
  def isMinerRunning: Boolean = minerRunning.get()

  /** Whether this node has a built-in miner (a coordinator or the mocked miner) that was last told to mine and not to
    * stop since (spec 023 S5b-2): at the node's start, by `miner_start`, or by the unfence. What the fence records
    * before it stops the miner.
    */
  def builtInMinerStarted: Boolean = hasInternalMiner && toldToMine.get()

  /** The coordinator started (`true`) or stopped (`false`) mining: kept for this instance, and written to the
    * `pow_miner_running` gauge as before. Atomic sets only, so it cannot throw in the coordinator's PostStop.
    */
  private[pow] def recordMinerRunning(running: Boolean): Unit =
    minerRunning.set(running)
    PoWMiningMetrics.recordMinerRunning(running)

  /** Whether the configuration enables the built-in miner: with it, a node with no miner yet has not started it. */
  def miningEnabled: Boolean = config.miningEnabled

  private def startMiningProcess(node: Node, blockCreator: PoWBlockCreator): Unit =
    mutex.synchronized {
      if minerCoordinatorRef.isEmpty && mockedMinerRef.isEmpty then
        config.generic.protocol match
          case PoW | RestrictedPoW =>
            log.info("Instantiating PoWMiningCoordinator")
            minerCoordinatorRef = Some(
              node.system.classicSystem.spawn(
                PoWMiningCoordinator(
                  node.syncController,
                  node.ethMiningService,
                  blockCreator,
                  blockchainReader,
                  node,
                  // B-626: the built-in miner seals the node's one template, the pending source's, which
                  // `eth_getWork` serves and `pending` shows (core-geth's worker hands its block to the sealer).
                  // The pending source is built here at the latest: the node's start, after every builder is wired.
                  work = () => node.pendingSource.work,
                  // B-648: the etherbase an operator chose, as `eth_getWork` reads it; none (or the zero address,
                  // which core-geth treats as unset): no mining
                  etherbase = () => node.coinbaseProvider.workEtherbase,
                  recordRunning = recordMinerRunning
                ),
                "PoWMinerCoordinator",
                DispatcherSelector.fromConfig(BlockForgerDispatcherId)
              )
            )
          case MockedPow =>
            log.info("Instantiating MockedMiner")
            minerSystem = Some(node.system)
            mockedMinerRef = Some(MockedMiner.spawn(node))
          case EngineApi =>
            log.info("Engine API mode — mining disabled (blocks from CL)")
        sendMiner(MinerProtocol.StartMining)
    }

  private def stopMiningProcess(): Unit =
    sendMiner(MinerProtocol.StopMining)

  /** This is used by the [[Mining#blockGenerator blockGenerator]].
    */
  def blockPreparator: BlockPreparator = this._blockPreparator

  /** Starts the mining protocol on the current `node`.
    */
  def startProtocol(node: Node): Unit =
    if config.miningEnabled then
      log.info("Mining is enabled. Will try to start configured miner actor")
      val blockCreator = node.mining match
        case mining: PoWMining =>
          new PoWBlockCreator(
            pendingTransactionsManager = node.pendingTransactionsManager,
            getTransactionFromPoolTimeout = node.txPoolConfig.getTransactionFromPoolTimeout,
            mining = mining,
            ommersPool = node.ommersPool,
            coinbaseProvider = node.coinbaseProvider,
            system = node.system.classicSystem
          )
        case mining => wrongMiningArgument[PoWMining](mining)

      startMiningProcess(node, blockCreator)
    else log.info("Not starting any miner actor because mining is disabled")

  def stopProtocol(): Unit =
    if config.miningEnabled then stopMiningProcess()

  def protocol: Protocol = Protocol.PoW

  /** Internal API, used for testing */
  protected def newBlockGenerator(validators: Validators): PoWBlockGenerator =
    validators match
      case _validators: ValidatorsExecutor =>
        val blockPreparator = new BlockPreparator(
          vm = vm,
          signedTxValidator = validators.signedTransactionValidator,
          blockchain = blockchain,
          blockchainReader = blockchainReader
        )

        new PoWBlockGeneratorImpl(
          evmCodeStorage = evmCodeStorage,
          validators = _validators,
          blockchainReader = blockchainReader,
          miningConfig = config.generic,
          blockPreparator = blockPreparator,
          difficultyCalculator,
          blockTimestampProvider = blockGenerator.blockTimestampProvider
        )

      case _ =>
        wrongValidatorsArgument[ValidatorsExecutor](validators)

  /** Internal API, used for testing */
  def withValidators(validators: Validators): PoWMining =
    validators match
      case _validators: ValidatorsExecutor =>
        val blockGenerator = newBlockGenerator(validators)

        new PoWMining(
          vm = vm,
          evmCodeStorage = evmCodeStorage,
          blockchain = blockchain,
          blockchainReader = blockchainReader,
          config = config,
          validators = _validators,
          blockGenerator = blockGenerator,
          difficultyCalculator
        )

      case _ => wrongValidatorsArgument[ValidatorsExecutor](validators)

  def withVM(vm: VMImpl): PoWMining =
    new PoWMining(
      vm = vm,
      evmCodeStorage = evmCodeStorage,
      blockchain = blockchain,
      blockchainReader = blockchainReader,
      config = config,
      validators = validators,
      blockGenerator = blockGenerator,
      difficultyCalculator
    )

  /** Internal API, used for testing */
  def withBlockGenerator(blockGenerator: TestBlockGenerator): PoWMining =
    blockGenerator match
      case pg: PoWBlockGenerator =>
        new PoWMining(
          evmCodeStorage = evmCodeStorage,
          vm = vm,
          blockchain = blockchain,
          blockchainReader = blockchainReader,
          config = config,
          validators = validators,
          blockGenerator = pg,
          difficultyCalculator = difficultyCalculator
        )
      case _ =>
        throw new IllegalArgumentException(
          s"withBlockGenerator requires a PoWBlockGenerator, got ${blockGenerator.getClass.getName}"
        )

object PoWMining:
  // scalastyle:off method.length
  def apply(
      vm: VMImpl,
      evmCodeStorage: EvmCodeStorage,
      blockchain: BlockchainImpl,
      blockchainReader: BlockchainReader,
      config: FullMiningConfig[EthashConfig],
      validators: ValidatorsExecutor,
      additionalEthashProtocolData: AdditionalPoWProtocolData
  ): PoWMining =
    val difficultyCalculator = DifficultyCalculator
    val blockPreparator = new BlockPreparator(
      vm = vm,
      signedTxValidator = validators.signedTransactionValidator,
      blockchain = blockchain,
      blockchainReader = blockchainReader
    )
    val blockGenerator = additionalEthashProtocolData match
      case RestrictedPoWMinerData(key) =>
        new RestrictedPoWBlockGeneratorImpl(
          evmCodeStorage = evmCodeStorage,
          validators = validators,
          blockchainReader = blockchainReader,
          miningConfig = config.generic,
          blockPreparator = blockPreparator,
          difficultyCalc = difficultyCalculator,
          minerKeyPair = key
        )
      case NoAdditionalPoWData =>
        new PoWBlockGeneratorImpl(
          evmCodeStorage = evmCodeStorage,
          validators = validators,
          blockchainReader = blockchainReader,
          miningConfig = config.generic,
          blockPreparator = blockPreparator,
          difficultyCalc = difficultyCalculator
        )
    new PoWMining(
      vm = vm,
      evmCodeStorage = evmCodeStorage,
      blockchain = blockchain,
      blockchainReader = blockchainReader,
      config = config,
      validators = validators,
      blockGenerator = blockGenerator,
      difficultyCalculator
    )
