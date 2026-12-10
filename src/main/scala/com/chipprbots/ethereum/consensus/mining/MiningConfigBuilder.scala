package com.chipprbots.ethereum.consensus.mining

import com.chipprbots.ethereum.utils.Config

/** The miner's configuration. The default reads the process's `utils.Config`; a node built for one instance overrides
  * [[buildMiningConfig]] to read its own (`Node`), so each chain of a `fukuii runtime` gets the protocol derived from
  * its own chain (spec 024 DC-5).
  */
trait MiningConfigBuilder:
  protected def buildMiningConfig(): MiningConfig = MiningConfig(Config.config)

  lazy val miningConfig: MiningConfig = buildMiningConfig()
