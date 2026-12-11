package com.chipprbots.ethereum.chainspec

import com.chipprbots.ethereum.utils.EtcForkSchedule

/** The key tables of a ChainSpec entry (spec 024 data-model §5, re-based 2026-12-10): which keys an entry may hold,
  * which it must hold per consensus type, which belong to a deployment profile instead, and which are retired.
  *
  * Keys are dotted HOCON paths to a leaf. A `*` segment matches any one segment (a history point's name).
  * `custom-genesis-file` is a leaf even when it holds an embedded genesis object. The published JSON Schema
  * (`specs/024-chain-registry/contracts/chainspec.schema.json`) describes the same set; `ChainSpecSchemaSyncSpec` holds
  * the two together, and `ChainSpecSchemaSpec` holds this table to the keys the shipped entries use.
  *
  * Pure tables: no I/O and no validation. [[ChainSpecValidator]] reads them.
  */
object ChainSpecSchema:

  /** The block-number forks `BlockchainConfig.fromRawConfig` reads, without the `-block-number` suffix. */
  val BlockForks: Seq[String] = Seq(
    "frontier",
    "homestead",
    "eip106",
    "eip150",
    "eip155",
    "eip160",
    "eip161",
    "byzantium",
    "constantinople",
    "istanbul",
    "atlantis",
    "agharta",
    "phoenix",
    "petersburg",
    "difficulty-bomb-pause",
    "difficulty-bomb-continue",
    "difficulty-bomb-removal",
    "ecip1099",
    "muir-glacier",
    "magneto",
    "berlin",
    "mystique",
    "spiral",
    "merge-netsplit",
    "arrow-glacier",
    "gray-glacier",
    "london"
  )

  /** The block forks `fromRawConfig` reads without a fallback, so every entry must declare them. */
  val RequiredBlockForks: Seq[String] = BlockForks.takeWhile(_ != "merge-netsplit")

  /** The ETH timestamp forks, without the `-timestamp` suffix. */
  val TimestampForks: Seq[String] =
    Seq("shanghai", "cancun", "prague", "osaka", "amsterdam", "bogota", "bpo1", "bpo2", "bpo3", "bpo4", "bpo5")

  /** The forks a `blob-schedule` may name (`BlobSchedule.fromConfig`). */
  val BlobForks: Seq[String] =
    Seq("cancun", "prague", "osaka", "amsterdam", "bogota", "bpo1", "bpo2", "bpo3", "bpo4", "bpo5")

  /** The ETC forks after Spiral (spec 032): Fork 1 and Fork 2 by block number or by timestamp, Elysium by block number
    * only (`EtcForkSchedule.fromConfig` refuses `elysium-timestamp`).
    */
  val EtcForkKeys: Seq[String] =
    for
      fork <- EtcForkSchedule.ForkKeys
      kind <- Seq("block-number", "timestamp")
      if !(fork == EtcForkSchedule.ElysiumKey && kind == "timestamp")
    yield s"$fork-$kind"

  /** Keys an ETC-family (`ethash-pow`) entry may not hold: the ETH timestamp forks, the merge and the blob schedule. */
  val EthOnlyKeys: Set[String] =
    TimestampForks.map(f => s"$f-timestamp").toSet ++
      Set(
        "terminal-total-difficulty",
        "deposit-contract-address",
        "validator-pq-registration-request-predeploy-address",
        "builder-pq-registration-request-predeploy-address"
      ) ++
      BlobForks.flatMap(blobParamKeys)

  private def blobParamKeys(fork: String): Seq[String] =
    Seq("target", "max", "base-fee-update-fraction").map(p => s"blob-schedule.$fork.$p")

  val MessKeys: Set[String] = Set(
    "mess.enabled",
    "mess.ecbp1100-block-number",
    "mess.ecbp1100-deactivate-block-number",
    "mess.ecbp1100-reactivate-block-number"
  )

  val MonetaryPolicyKeys: Set[String] = Set(
    "monetary-policy.era-duration",
    "monetary-policy.reward-reduction-rate",
    "monetary-policy.first-era-block-reward",
    "monetary-policy.first-era-reduced-block-reward",
    "monetary-policy.first-era-constantinople-reduced-block-reward"
  )

  val DaoKeys: Set[String] = Set(
    "dao.fork-block-number",
    "dao.fork-block-hash",
    "dao.block-extra-data",
    "dao.block-extra-data-range",
    "dao.refund-contract-address",
    "dao.drain-list",
    "dao.include-on-fork-id-list"
  )

  /** The keys of spec 023's [[com.chipprbots.ethereum.utils.Role]]: a resource profile is keyed by one. */
  val Roles: Seq[String] = com.chipprbots.ethereum.utils.Role.keys

  /** Object keys an entry may set to `null` to mean "none": `dao = null` on a chain without the DAO fork. */
  val NullableObjects: Set[String] = Set("dao")

  /** Optional per-role resource defaults (FR-007): fukuii never enforces them. Only `replica` has a retention window
    * (spec 026).
    */
  val ResourceKeys: Set[String] =
    Roles.flatMap(r => Seq(s"resources.$r.heap-hint", s"resources.$r.engine-memory-budget")).toSet +
      "resources.replica.retention-window-blocks"

  /** Keys spec 024 adds to an entry. `fromRawConfig` does not read them, so adding them moves no golden fixture. */
  val RegistryKeys: Set[String] = Set("consensus", "genesis-hash", "sync.do-snap-sync")

  val knownKeys: Set[String] =
    RegistryKeys ++
      Set(
        "network-type",
        "chain-id",
        "network-id",
        "custom-genesis-file",
        "account-start-nonce",
        "eth-compatible-storage",
        "pow-target-time",
        "max-code-size",
        "bootstrap-nodes",
        "dns-discovery-domains",
        "allowed-miners",
        "spiral-gas-target",
        "olympia-gas-limit-elasticity",
        // Deprecated for one release (B-702), not retired: on an ETH chain it is read as London's alias, and must agree
        // with london-block-number; on ETC only the unscheduled sentinel is accepted. fromRawConfig enforces both, and
        // hive's fukuii.sh still sets it for images that predate london-block-number.
        "olympia-block-number",
        "treasury-address",
        "base-fee-floor",
        "min-tip",
        "gpo-default-price",
        "checkpoint-expected-block-hash",
        "history-cutoffs.*.number",
        "history-cutoffs.*.hash"
      ) ++
      BlockForks.map(f => s"$f-block-number") ++
      EtcForkKeys ++
      EthOnlyKeys ++
      MessKeys ++
      MonetaryPolicyKeys ++
      DaoKeys ++
      ResourceKeys

  /** Keys every entry must declare. `pow-target-time` and `terminal-total-difficulty` are not among them: every shipped
    * entry sets the first to `null`, and `hive` takes the second from its harness at run time.
    */
  val commonRequiredKeys: Set[String] =
    Set(
      "consensus",
      "chain-id",
      "network-id",
      "account-start-nonce",
      "eth-compatible-storage",
      "bootstrap-nodes",
      "sync.do-snap-sync"
    ) ++ MonetaryPolicyKeys ++ RequiredBlockForks.map(f => s"$f-block-number")

  def requiredKeys(consensus: ConsensusType): Set[String] = consensus match
    case ConsensusType.EthashPow => commonRequiredKeys + "mess.enabled" // DC-2: MESS is declared, never implied
    case ConsensusType.EngineApi => commonRequiredKeys + "network-type" // the family is visible in the file

  /** Keys an entry may not hold at all for the consensus type (DC-2, data-model invariant 2). */
  def forbiddenKeys(consensus: ConsensusType): Set[String] = consensus match
    case ConsensusType.EthashPow => EthOnlyKeys
    case ConsensusType.EngineApi => MessKeys

  /** Deployment keys (FR-007): a ChainSpec that holds one of these is refused, as it belongs in a profile. Prefixes of
    * a dotted path; `sync.do-snap-sync` is the one `sync.*` key an entry declares (the chain's default sync mode).
    */
  val DeploymentKeyPrefixes: Seq[String] =
    Seq("datadir", "network.", "db.", "mining.", "sync.", "node-key", "keystore", "tls.", "metrics.", "admin.")

  def isDeploymentKey(path: String): Boolean =
    !RegistryKeys.contains(path) && DeploymentKeyPrefixes.exists(p => path == p || path.startsWith(p))

  /** Retired keys and what replaces them. `fromRawConfig` already refuses each of these; the registry names them before
    * it gets there.
    */
  val RetiredKeys: Map[String, String] =
    EtcForkSchedule.RetiredForkKeys.flatMap { (old, replacement) =>
      Seq("block-number", "timestamp").map(kind => s"$old-$kind" -> s"$replacement-$kind")
    }.toMap ++ Map(
      "olympia-gas-target" -> "nothing (removed by spec 032)"
    )

  /** Whether a key set to `null` is allowed: a known leaf, or a [[NullableObjects]] key. */
  def isKnownNull(path: String): Boolean = NullableObjects.contains(path) || isKnown(path)

  /** Whether `path` is a known key: an exact entry, or a pattern whose `*` segments match. */
  def isKnown(path: String): Boolean =
    knownKeys.contains(path) || knownKeys.exists(k => k.contains('*') && matches(k, path))

  private def matches(pattern: String, path: String): Boolean =
    val p = pattern.split('.')
    val s = path.split('.')
    p.length == s.length && p.zip(s).forall((a, b) => a == "*" || a == b)
