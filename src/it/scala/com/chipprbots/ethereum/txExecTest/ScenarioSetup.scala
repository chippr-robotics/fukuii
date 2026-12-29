package com.chipprbots.ethereum.txExecTest

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.BlockchainImpl
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.StoragesOfStates
import com.chipprbots.ethereum.ledger.VMImpl

trait ScenarioSetup extends EphemBlockchainTestSetup:
  protected val testBlockchainStorages: StoragesOfStates

  override lazy val blockchainReader: BlockchainReader = testBlockchainStorages.reader
  override lazy val blockchainWriter: BlockchainWriter = BlockchainWriter(testBlockchainStorages)
  override lazy val blockchain: BlockchainImpl = testBlockchainStorages.chain
  override lazy val vm: VMImpl = new VMImpl
