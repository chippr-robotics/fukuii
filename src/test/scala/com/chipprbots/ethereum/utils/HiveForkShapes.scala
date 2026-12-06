package com.chipprbots.ethereum.utils

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigValueFactory

/** The block forks hive's simulators set for a test that runs London or later: every fork before it at genesis. hive's
  * `fukuii.sh` writes them from `HIVE_FORK_*`, and go-ethereum's `CheckConfigForkOrder` refuses a London with Berlin,
  * or any earlier fork, not enabled (B-720). The shipped `hive-chain.conf` leaves them all at 10^18 ("never").
  */
object HiveForkShapes:

  /** go-ethereum's non-optional block forks before London, by their fukuii keys (EIP-158 is `eip161-block-number`). */
  val PreLondonKeys: Seq[String] = Seq(
    "homestead-block-number",
    "eip150-block-number",
    "eip155-block-number",
    "eip160-block-number",
    "eip161-block-number",
    "byzantium-block-number",
    "constantinople-block-number",
    "petersburg-block-number",
    "istanbul-block-number",
    "berlin-block-number"
  )

  /** `chain` with every block fork before London at genesis. */
  def preLondonAtGenesis(chain: TypesafeConfig): TypesafeConfig =
    PreLondonKeys.foldLeft(chain)((c, key) => c.withValue(key, ConfigValueFactory.fromAnyRef("0")))
