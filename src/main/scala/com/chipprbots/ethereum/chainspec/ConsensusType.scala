package com.chipprbots.ethereum.chainspec

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.utils.NetworkType

/** The chain family (spec 024 data-model §1): HOCON key `network-type`, `etc` when absent. One-to-one with
  * [[NetworkType]], which the consensus code reads; the registry says "family" so that logs and errors do too.
  */
enum Family(val key: String, val networkType: NetworkType):
  case Etc extends Family("etc", NetworkType.ETC)
  case Eth extends Family("eth", NetworkType.ETH)

object Family:
  def fromKey(key: String): Option[Family] = values.find(_.key == key)

/** How a chain decides that a block is final (FR-008), for spec 025's change records. Derived from the consensus type,
  * never set in an entry.
  */
enum FinalityRule(val key: String):
  case GenesisOnly extends FinalityRule("genesis-only")
  case ConsensusLayer extends FinalityRule("consensus-layer")

/** The consensus types this build implements (FR-003): HOCON key `consensus`, required in every entry. A value here is
  * a code change by definition (spec 023 D-2); a chain whose consensus is one of these is data.
  *
  * Each value fixes the family, the finality rule and the default miner protocol (`mining.protocol`, DC-5; a PoW
  * profile may still pick `mocked` or `restricted-pow`). It does not fix fork dispatch: ETC forks after Spiral may
  * activate by block or by timestamp (spec 032), so dispatch is a property of each fork, not of the chain. Nor does it
  * fix the storage scheme: spec 018 owns `sync.snap-sync.storage-scheme` (spec 024 decision D-3).
  */
enum ConsensusType(val key: String, val family: Family, val finalityRule: FinalityRule, val miningProtocol: String):
  case EthashPow extends ConsensusType("ethash-pow", Family.Etc, FinalityRule.GenesisOnly, Protocol.PoW.name)
  case EngineApi extends ConsensusType("engine-api", Family.Eth, FinalityRule.ConsensusLayer, Protocol.EngineApi.name)

object ConsensusType:
  def fromKey(key: String): Option[ConsensusType] = values.find(_.key == key)

  /** The accepted values, for error messages and `fukuii chains`. */
  def keys: Seq[String] = values.toSeq.map(_.key)
