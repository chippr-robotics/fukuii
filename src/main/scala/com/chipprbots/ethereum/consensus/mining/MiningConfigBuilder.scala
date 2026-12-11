package com.chipprbots.ethereum.consensus.mining

import com.chipprbots.ethereum.utils.Config

/** The miner's configuration. The default reads the process's `utils.Config`; `Node` overrides [[buildMiningConfig]] to
  * read the configuration it was built with, so a node (or a test) built from another config gets the protocol derived
  * from its own chain (spec 024 DC-5).
  */
trait MiningConfigBuilder:
  protected def buildMiningConfig(): MiningConfig = MiningConfig(Config.config)

  lazy val miningConfig: MiningConfig = buildMiningConfig()
