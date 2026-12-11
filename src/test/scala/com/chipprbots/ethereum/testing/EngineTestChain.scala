package com.chipprbots.ethereum.testing

import com.chipprbots.ethereum.utils.BlobSchedule
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** The unit-test `test` chain with the ETH timestamp forks the Engine API specs read (B-793).
  *
  * The `test` chain in the test application.conf is `ethash-pow`, and the chain registry (spec 024) refuses ETH-family
  * keys on such a chain, as it should for a real one. These forks used to sit in that entry, which kept the unit tests
  * on the legacy loader; they are added here instead, the way the specs already add Amsterdam and the BPO forks with
  * `copy`. Far-future timestamps, above every other test timestamp (max ~1701302272), so only a spec that asks for a
  * post-merge payload reaches them. The blob schedule is go-ethereum's `Default{Cancun,Prague,BPO1,BPO2}BlobConfig`.
  */
object EngineTestChain:

  val ShanghaiTimestamp = 9999999994L
  val CancunTimestamp = 9999999995L
  val PragueTimestamp = 9999999998L
  val OsakaTimestamp = 9999999999L

  /** `base` with Shanghai to Osaka scheduled and go-ethereum's blob schedule. */
  def withEthForks(base: BlockchainConfig): BlockchainConfig =
    base.copy(
      forkTimestamps = base.forkTimestamps.copy(
        shanghaiTimestamp = Some(ShanghaiTimestamp),
        cancunTimestamp = Some(CancunTimestamp),
        pragueTimestamp = Some(PragueTimestamp),
        osakaTimestamp = Some(OsakaTimestamp)
      ),
      blobSchedule = BlobSchedule.GethDefaults
    )

  /** The loaded `test` chain with Shanghai to Osaka. */
  lazy val config: BlockchainConfig = withEthForks(Config.blockchains.blockchainConfig)
