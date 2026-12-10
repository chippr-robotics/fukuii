package com.chipprbots.ethereum.chainspec

import java.nio.file.Path

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.utils.BlockchainConfig

/** Where a registry entry came from (spec 024 data-model §2; D-4 adds `Managed`). Shown in every error about the entry
  * and by `fukuii chains list`.
  */
enum ChainSpecSource:
  /** Shipped in the build: an object under `fukuii.blockchains`; `origin` is the HOCON origin of its value. */
  case BuiltIn(origin: String)

  /** A release directory fukuii manages for the operator (Ephemery's, spec 028):
    * `fukuii.blockchains.managed-chains-dir`.
    */
  case Managed(path: Path)

  /** The operator's own directory: `fukuii.blockchains.custom-chains-dir`. */
  case Operator(path: Path)

  def render: String = this match
    case BuiltIn(origin) => s"built-in $origin"
    case Managed(path)   => s"managed $path"
    case Operator(path)  => s"operator $path"

/** Where a chain's block 0 comes from (data-model §3). The node reads it the same way whichever form it takes:
  * `GenesisDataLoader` and [[GenesisHash]] share the resolution.
  */
enum GenesisRef:
  /** `custom-genesis-file` absent or `null`: the bundled `blockchain/default-genesis.json` (ETC and ETH mainnet). */
  case Default

  /** `custom-genesis-file = "<path>"`: a file, else a classpath resource of that name. */
  case File(path: String)

  /** `custom-genesis-file = { ... }`: the genesis embedded in the entry (the built-ins include their JSON this way). */
  case Inline

  def render: String = this match
    case Default    => "the default genesis (blockchain/default-genesis.json)"
    case File(path) => s"'$path'"
    case Inline     => "the embedded custom-genesis-file"

/** A per-role resource default (FR-007). fukuii reads none of these; operator tooling does. Sizes are bytes. */
final case class ResourceProfile(
    heapHint: Option[Long],
    engineMemoryBudget: Option[Long],
    retentionWindowBlocks: Option[Int]
)

/** One validated registry entry: what the chain is, as data (spec 024 data-model §2).
  *
  * @param chainKey
  *   the only selector (DC-3): the object key under `fukuii.blockchains`, or the file name before `-chain.conf`
  * @param declaredGenesisHash
  *   `genesis-hash`, when the entry declares it; the validator has already checked it against [[genesis]]
  * @param defaultSnapSync
  *   `sync.do-snap-sync`, the chain's default sync mode: the profile's value when it sets none (DC-5)
  * @param resourceProfiles
  *   keyed by role name until spec 023 brings a `Role` type
  * @param blockchainConfig
  *   `BlockchainConfig.fromRawConfig` of the entry, unchanged: the value every consensus path reads
  */
final case class ChainSpec(
    chainKey: String,
    source: ChainSpecSource,
    consensus: ConsensusType,
    genesis: GenesisRef,
    declaredGenesisHash: Option[ByteString],
    defaultSnapSync: Boolean,
    resourceProfiles: Map[String, ResourceProfile],
    blockchainConfig: BlockchainConfig
):
  def family: Family = consensus.family
  def finalityRule: FinalityRule = consensus.finalityRule

object ChainSpec:
  val MaxKeyLength = 32

  private val KeyPattern = s"[a-z][a-z0-9-]{0,${MaxKeyLength - 1}}".r

  /** Whether `key` may name a chain: what an operator types after `fukuii`, and a datadir path segment (spec 023). */
  def isValidKey(key: String): Boolean = KeyPattern.matches(key)

  /** The launcher's command and modifier words (`App.commands`, `App.knownModifiers`): a chain under one of these keys
    * could never be started by name, because the launcher reads the word first. Kept here so the registry can refuse
    * such an entry; `LauncherIntegrationSpec` keeps the two lists equal.
    */
  val ReservedKeys: Set[String] = Set(
    "fukuii",
    "keytool",
    "bootstrap",
    "faucet",
    "cli",
    "signature-validator",
    "chains",
    "runtime",
    "checkpoint",
    "export",
    "import",
    "public",
    "enterprise"
  )
