package com.chipprbots.ethereum.nodebuilder

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.scaladsl.adapter.*

import cats.effect.unsafe.IORuntime

import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.jsonrpc.TestService
import com.chipprbots.ethereum.testmode.SealEngineType
import com.chipprbots.ethereum.testmode.TestEthBlockServiceWrapper
import com.chipprbots.ethereum.testmode.TestModeComponentsProvider
import com.chipprbots.ethereum.testmode.TestModeNode
import com.chipprbots.ethereum.testmode.TestmodeMining
import com.chipprbots.ethereum.utils.BlockchainConfig

class TestNode(
    _instanceConfig: com.chipprbots.ethereum.utils.InstanceConfig = com.chipprbots.ethereum.utils.Config
) extends BaseNode
    with TestModeNode:
  override lazy val instanceConfig: com.chipprbots.ethereum.utils.InstanceConfig = _instanceConfig

  override lazy val ioRuntime: IORuntime = IORuntime.global

  override lazy val coinbaseProvider: CoinbaseProvider =
    new CoinbaseProvider(miningConfig.coinbase)

  // Test mode is deterministic (forge W3): every weighing of the node keeps the head on a tie of total difficulty, as
  // the consensus its test service imports through does (`TestModeComponentsProvider`)
  override lazy val powForkChoice: com.chipprbots.ethereum.consensus.PowForkChoice =
    com.chipprbots.ethereum.consensus.PowForkChoice.HeavierOnly

  lazy val testModeComponentsProvider: TestModeComponentsProvider =
    new TestModeComponentsProvider(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      ioRuntime,
      miningConfig,
      vm,
      this
    )

  override lazy val ethBlocksService =
    new TestEthBlockServiceWrapper(blockchain, blockchainReader, mining, blockQueue, blockchainConfig)

  override lazy val mining = new TestmodeMining(
    vm,
    storagesInstance.storages.evmCodeStorage,
    blockchain,
    blockchainReader,
    miningConfig,
    this
  )

  override lazy val testService: Option[TestService] =
    Some(
      new TestService(
        blockchain,
        blockchainReader,
        blockchainWriter,
        storagesInstance.storages.stateStorage,
        storagesInstance.storages.evmCodeStorage,
        pendingTransactionsManagerTyped,
        miningConfig,
        testModeComponentsProvider,
        storagesInstance.storages.transactionMappingStorage,
        this,
        classicSystem.toTyped.scheduler,
        // the node's one record of the pool's head, shared with the importer and the fork choice (B-498)
        txPoolHead = txPoolHead,
        // spec 023 S5b-4: the chain writes of test mode look at the fence under its barrier
        fence = fenceSignal,
        // B-876: an import or a mined block, head move included, ends before the fence's barrier, or never starts
        importGate = testImportGate
      )(using ioRuntime)
    )

  lazy val currentBlockchainConfig: AtomicReference[BlockchainConfig] = new AtomicReference(initBlockchainConfig)
  implicit override def blockchainConfig: BlockchainConfig = currentBlockchainConfig.get()

  val currentSealEngine: AtomicReference[SealEngineType] = new AtomicReference(SealEngineType.NoReward)
  def sealEngine: SealEngineType = currentSealEngine.get()

  override def pathStateStorage: Option[com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage] =
    storagesInstance.storages.pathStateStorage
