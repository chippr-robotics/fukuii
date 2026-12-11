package com.chipprbots.ethereum.chainspec

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigValueFactory

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.utils.BlockchainsConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.Role

/** The profile keys that follow from the selected chain (spec 024 DC-5, FR-004): an operator who does not set them gets
  * the chain's values, and one who sets a value that contradicts the chain is refused before anything starts.
  *
  *   - `mining.protocol`: the consensus type's protocol (`pow` on `ethash-pow`, `engine-api` on `engine-api`).
  *   - `sync.do-snap-sync`: the entry's own `sync.do-snap-sync`. A preference, never refused.
  *
  * `sync.snap-sync.storage-scheme` is not derived (decision D-3): spec 018 owns it.
  *
  * [[inject]] is total and runs in every `InstanceConfig`, so every reader of the configuration sees one value.
  * [[errors]] runs in `ConfigValidator.validate`, before the datadir or a port exists, and only for a registry load:
  * the legacy loader (`registry.enabled = false`) is the one-release escape hatch, and refuses nothing new.
  */
object DeploymentDerivation extends Logger:

  val ProtocolKey = "mining.protocol"
  val SnapSyncKey = "sync.do-snap-sync"
  val EngineApiEnabledKey = "network.engine-api.enabled"
  val RoleKey = "role"

  /** What the base configuration said before slice 4, for a chain whose consensus the legacy loader cannot see (an
    * entry from a directory, or one without a `consensus` key).
    */
  private val LegacyProtocol = Protocol.PoW.name
  private val LegacySnapSync = true

  /** The protocols a chain accepts in its profile.
    *
    *   - `ethash-pow`: `pow`, and the two variants of it, `restricted-pow` (a signer allowlist) and `mocked` (tests).
    *   - `engine-api` with a terminal total difficulty: `engine-api` only. `pow` would run the proof-of-work header
    *     validator on post-merge headers and reject the chain; `mocked` would accept any header.
    *   - `engine-api` with no terminal total difficulty, a chain that has not merged (Hive's pre-merge suites run the
    *     `hive` entry so, with `mocked`): `engine-api`, `mocked` or `pow`. `restricted-pow` is ETC's alone.
    */
  def acceptedProtocols(consensus: ConsensusType, merged: Boolean): Seq[String] = consensus match
    case ConsensusType.EthashPow => Seq(Protocol.PoW.name, Protocol.RestrictedPoW.name, Protocol.MockedPow.name)
    case ConsensusType.EngineApi =>
      if merged then Seq(Protocol.EngineApi.name)
      else Seq(Protocol.EngineApi.name, Protocol.MockedPow.name, Protocol.PoW.name)

  /** `fukuii` with each derived key the profile leaves unset filled in from the chain. Keys the profile sets are kept
    * as they are; [[errors]] is what refuses a wrong one.
    */
  def inject(fukuii: TypesafeConfig, chains: BlockchainsConfig): TypesafeConfig =
    val chain = chains.network
    if chains.consensus.isEmpty && !fukuii.hasPath(ProtocolKey) then
      log.warn(
        s"Chain '$chain' declares no consensus that this loader can read; fukuii.$ProtocolKey defaults to " +
          s"'$LegacyProtocol'. Add consensus to the entry, or set the key in the profile."
      )
    val protocol = chains.consensus.fold(LegacyProtocol)(_.miningProtocol)
    val snapSync = chains.defaultSnapSync.getOrElse(LegacySnapSync)
    val origin = s"derived from chain '$chain' (spec 024 DC-5)"
    val withProtocol =
      if fukuii.hasPath(ProtocolKey) then fukuii
      else fukuii.withValue(ProtocolKey, ConfigValueFactory.fromAnyRef(protocol, origin))
    if withProtocol.hasPath(SnapSyncKey) then withProtocol
    else withProtocol.withValue(SnapSyncKey, ConfigValueFactory.fromAnyRef(java.lang.Boolean.valueOf(snapSync), origin))

  /** Where the profile contradicts the chain: a protocol the consensus does not accept, `restricted-pow` on a chain
    * that lists no `allowed-miners` (B-795), or a merged `engine-api` chain with the Engine API off.
    *
    * @param offline
    *   a tool that opens the database with the node stopped (`export`, `import`, `checkpoint`): it needs no consensus
    *   client, so [[ChainSpecError.EngineApiNotConfigured]] does not apply; nor does it on a role other than `ingest`
    *   (spec 023 S3), which binds no Engine API
    */
  def errors(fukuii: TypesafeConfig, chains: BlockchainsConfig, offline: Boolean): List[ChainSpecError] =
    chains.consensus.filter(_ => chains.fromRegistry) match
      case None => Nil
      case Some(consensus) =>
        val chain = chains.network
        // Any configured TTD counts, reached or not, zero or not: as in go-ethereum, a chain with one needs a consensus
        // client from the start.
        val merged = chains.blockchains.get(chain).exists(_.terminalTotalDifficulty.isDefined)
        val accepted = acceptedProtocols(consensus, merged)
        val protocolError = Option
          .when(fukuii.hasPath(ProtocolKey))(fukuii.getValue(ProtocolKey))
          .map(v => (String.valueOf(v.unwrapped()), v.origin().description()))
          .collect {
            case (protocol, origin) if !accepted.contains(protocol) =>
              ChainSpecError.ProfileConsensusMismatch(chain, consensus, protocol, accepted, origin)
          }
        val engineApiOn = fukuii.hasPath(EngineApiEnabledKey) && fukuii.getBoolean(EngineApiEnabledKey)
        // only ingest follows a consensus client (spec 023 S3): a follower binds no Engine API, configured or not
        // read as InstanceConfig reads it; a role that does not parse (refused by roleErrors) keeps the refusal
        val ingest = !fukuii.hasPath(RoleKey) || Role.fromString(fukuii.getString(RoleKey)).forall(_ == Role.Ingest)
        val engineApiError =
          Option.when(consensus == ConsensusType.EngineApi && merged && !offline && ingest && !engineApiOn)(
            ChainSpecError.EngineApiNotConfigured(chain)
          )
        val restrictedError = Option
          .when(fukuii.hasPath(ProtocolKey))(fukuii.getValue(ProtocolKey))
          .filter(v => String.valueOf(v.unwrapped()) == Protocol.RestrictedPoW.name)
          .filter(_ => accepted.contains(Protocol.RestrictedPoW.name))
          .filterNot(_ => chains.blockchains.get(chain).exists(_.allowedMinersPublicKeys.nonEmpty))
          .map(v => ChainSpecError.RestrictedPowWithoutAllowedMiners(chain, v.origin().description()))
        protocolError.toList ++ restrictedError.toList ++ engineApiError.toList
