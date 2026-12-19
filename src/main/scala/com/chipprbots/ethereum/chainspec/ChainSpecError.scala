package com.chipprbots.ethereum.chainspec

import cats.data.NonEmptyList

/** A named reason a chain registry or one of its entries is refused (spec 024 data-model §6, contracts/errors.md).
  *
  * Errors are values: the validator collects every one it finds rather than stopping at the first, and each renders as
  * one line, `[<Name>] <message>`, that names the field or file it is about. Tests match the `[<Name>]` prefix and the
  * named field, never the whole line.
  *
  * Registry-load, selection and entry errors (slices 2–3), and the profile-derivation errors (slice 4,
  * [[DeploymentDerivation]]), and the datadir errors (slice 5, [[DatadirCompatibility]]).
  */
sealed trait ChainSpecError extends Product:
  /** The error's name, as it appears between brackets: the case's own name. */
  def name: String = productPrefix

  def message: String

  final def render: String = s"[$name] $message"

object ChainSpecError:

  // ---- registry load -------------------------------------------------------------------------------------------

  /** A registry directory is configured but is not a directory. Today the loader only warns. */
  final case class RegistryDirectoryMissing(configKey: String, path: String) extends ChainSpecError:
    def message: String =
      s"$configKey '$path' does not exist or is not a directory (fukuii.blockchains.$configKey)"

  /** An entry file is not HOCON. Today the loader logs it and drops the chain. */
  final case class EntryParseError(source: ChainSpecSource, hoconMessage: String) extends ChainSpecError:
    def message: String = s"${source.render}: cannot parse HOCON: $hoconMessage"

  /** A file's name, before `-chain.conf`, is not a usable chain key. */
  final case class ReservedChainKey(source: ChainSpecSource, key: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$key' is a launcher command or modifier, so a chain under that key could not be started by name; " +
        "rename the file <key>-chain.conf"

  final case class InvalidChainKey(source: ChainSpecSource, key: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$key' is not a chain key (lower case letters, digits and '-', starting with a letter, " +
        s"at most ${ChainSpec.MaxKeyLength} characters); rename the file <key>-chain.conf"

  /** A file that wraps its entry as `blockchains.<key> { ... }` names a different chain than its file name. */
  final case class ChainKeyFileNameMismatch(source: ChainSpecSource, fileKey: String, innerKey: String)
      extends ChainSpecError:
    def message: String = s"${source.render}: file name says chain '$fileKey' but the entry is keyed '$innerKey'"

  /** The same chain key from two sources. Shadowing a built-in with an operator entry is allowed only with
    * `fukuii.blockchains.registry.allow-shadow`; every other pair is always refused.
    */
  final case class ChainKeyCollision(chainKey: String, first: ChainSpecSource, second: ChainSpecSource)
      extends ChainSpecError:
    def message: String =
      val hint = (first, second) match
        case (_: ChainSpecSource.BuiltIn, _: ChainSpecSource.Operator) =>
          "; remove one, or set fukuii.blockchains.registry.allow-shadow = true (development only)"
        case _ => "; remove one"
      s"chain '$chainKey' is defined twice: ${first.render} and ${second.render}$hint"

  /** A setting of the registry itself (`fukuii.blockchains.registry.*`) has a value of the wrong type. */
  final case class RegistrySettingInvalid(key: String, detail: String) extends ChainSpecError:
    def message: String = s"fukuii.blockchains.$key: $detail"

  // ---- selection -----------------------------------------------------------------------------------------------

  final case class UnknownChainKey(chainKey: String, known: Seq[String]) extends ChainSpecError:
    def message: String =
      s"'$chainKey' is not a chain in the registry (known: ${known.sorted.mkString(", ")}). An unrecognised " +
        "launcher word is read as a chain key; run 'fukuii chains list' or 'fukuii --help'."

  // ---- entry validation ----------------------------------------------------------------------------------------

  final case class UnknownField(source: ChainSpecSource, path: String, consensus: Option[ConsensusType])
      extends ChainSpecError:
    def message: String =
      val forConsensus = consensus.fold("")(c => s" for consensus ${c.key}")
      s"${source.render}: unknown field '$path'$forConsensus; see specs/024-chain-registry/contracts/chainspec.schema.json"

  /** A key a release retired; `fromRawConfig` refuses it too, but without saying what replaced it. */
  final case class RetiredField(source: ChainSpecSource, path: String, replacement: String) extends ChainSpecError:
    def message: String = s"${source.render}: '$path' is retired; use $replacement"

  final case class DeploymentKeyInChainSpec(source: ChainSpecSource, path: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$path' is a deployment key (ports, datadir, RPC, peers, mining, sync other than " +
        "do-snap-sync) and must live in the profile, not in the ChainSpec"

  final case class MissingRequiredField(source: ChainSpecSource, path: String, consensus: Option[ConsensusType])
      extends ChainSpecError:
    def message: String =
      val forConsensus = consensus.fold("required of every entry")(c => s"required for consensus ${c.key}")
      s"${source.render}: required field '$path' is missing ($forConsensus)"

  final case class UnknownConsensusType(source: ChainSpecSource, value: String) extends ChainSpecError:
    def message: String =
      s"""${source.render}: consensus = "$value" is not provided by this build; supported: """ +
        ConsensusType.keys.mkString(", ")

  final case class FamilyConsensusMismatch(source: ChainSpecSource, family: String, consensus: ConsensusType)
      extends ChainSpecError:
    def message: String =
      val rule = ConsensusType.values.map(c => s"${c.key} => ${c.family.key}").mkString(", ")
      s"""${source.render}: network-type = "$family" disagrees with consensus = "${consensus.key}" ($rule)"""

  /** An ETH-family key (a timestamp fork, the merge, the deposit contract, the blob schedule) on an `ethash-pow` entry.
    * ETC's own forks after Spiral may be timestamp-activated (`wasp-timestamp`, `stinger-timestamp`); those are not
    * this.
    */
  final case class TimestampForkOnBlockDispatchChain(source: ChainSpecSource, key: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$key' is an ETH-family key (timestamp forks, the merge, blobs); consensus ethash-pow " +
        "schedules its forks by block number, or by wasp-timestamp or stinger-timestamp"

  final case class MessBlockMissing(source: ChainSpecSource) extends ChainSpecError:
    def message: String =
      s"${source.render}: ETC-family entry must declare mess { enabled = <bool> } (ECIP-1100 stays off unless " +
        "enabled = true)"

  final case class MessBlockOnEngineApiChain(source: ChainSpecSource) extends ChainSpecError:
    def message: String = s"${source.render}: 'mess' is ETC-family only; remove the block from this engine-api entry"

  final case class GenesisFileUnreadable(source: ChainSpecSource, genesis: String, cause: String)
      extends ChainSpecError:
    def message: String = s"${source.render}: genesis $genesis cannot be read: $cause"

  final case class GenesisMismatch(source: ChainSpecSource, declared: String, computed: String, genesis: String)
      extends ChainSpecError:
    def message: String =
      s"${source.render}: genesis-hash $declared does not match the genesis built from $genesis ($computed)"

  /** A value `BlockchainConfig.fromRawConfig` refuses: an unordered ETH fork, a negative total difficulty, a malformed
    * history cutoff or blob schedule, a value of the wrong type. The validator does not repeat those checks; it reports
    * the loader's own message.
    */
  final case class InvalidChainParameter(source: ChainSpecSource, detail: String) extends ChainSpecError:
    def message: String = s"${source.render}: $detail"

  // ---- profile derivation (DC-5, slice 4) ----------------------------------------------------------------------

  /** The profile's `mining.protocol` contradicts the selected chain's consensus: the node would validate the chain's
    * headers with the wrong rules (`pow` on post-merge headers, or `engine-api` skipping the seal check on a
    * proof-of-work chain).
    *
    * @param origin
    *   where the value was set, as HOCON describes it (a file and line, or a system property)
    */
  final case class ProfileConsensusMismatch(
      chainKey: String,
      consensus: ConsensusType,
      protocol: String,
      accepted: Seq[String],
      origin: String
  ) extends ChainSpecError:
    def message: String =
      s"""fukuii.mining.protocol = "$protocol" ($origin) contradicts chain '$chainKey', consensus = """ +
        s""""${consensus.key}", which accepts ${accepted.mkString(", ")}. Remove the line: the protocol is derived """ +
        "from the chain (spec 024 DC-5)"

  /** A post-merge `engine-api` chain (one with a terminal total difficulty) with the Engine API switched off: no
    * consensus client could drive the node, so it would never choose a pivot or follow the head.
    */
  final case class EngineApiNotConfigured(chainKey: String) extends ChainSpecError:
    def message: String =
      s"chain '$chainKey' follows its consensus client over the Engine API, but fukuii.network.engine-api.enabled " +
        "is false; set it to true and give the consensus client the JWT secret"

  /** `restricted-pow` on a chain that lists no `allowed-miners` (B-795): the restricted header validator accepts every
    * header when the list is empty, so the node would run as plain `pow` while the operator believes mining is
    * permissioned.
    */
  final case class RestrictedPowWithoutAllowedMiners(chainKey: String, origin: String) extends ChainSpecError:
    def message: String =
      s"""fukuii.mining.protocol = "restricted-pow" ($origin), but chain '$chainKey' lists no allowed-miners, so any """ +
        "miner's block would be accepted; add the permitted miners' public keys to the entry's allowed-miners, or " +
        "remove the line"

  // ---- datadir compatibility (DC-6, slice 5) -------------------------------------------------------------------

  /** The datadir was synced on another chain: its record names a different chain key. */
  final case class DatadirChainKeyMismatch(recorded: String, requested: String) extends ChainSpecError:
    def message: String =
      s"this datadir holds chain '$recorded', not '$requested'; start '$recorded', or give '$requested' a datadir of " +
        "its own"

  /** An activation changed that the datadir has already synced past (go-ethereum's `CheckCompatible`). fukuii refuses
    * where go-ethereum rewinds: a rewind on a SNAP-synced datadir has no state to rewind to.
    *
    * @param head
    *   the datadir's head, as the comparison saw it (a block number, or a timestamp)
    * @param rewindTo
    *   for a block activation, the last block both schedules agree on: the head a fresh sync of the new schedule would
    *   have to be cut back to
    */
  final case class ForkScheduleIncompatible(
      fork: String,
      recorded: String,
      requested: String,
      head: String,
      rewindTo: Option[BigInt]
  ) extends ChainSpecError:
    def message: String =
      val rewind = rewindTo.fold("")(b => s"; the datadir would have to be cut back to block $b")
      s"'$fork' was $recorded when this datadir synced and is now $requested, but the datadir is already at $head" +
        s"$rewind. Restore the old value, or sync the changed chain into a new datadir"

  /** A timestamp activation changed and the head's header, whose timestamp the check needs, is not in the datadir. */
  final case class DatadirHeadHeaderMissing(fork: String, headNumber: BigInt) extends ChainSpecError:
    def message: String =
      s"'$fork' changed, and the header of this datadir's head (block $headNumber) is missing, so its timestamp cannot " +
        "be compared; restore the old value, or sync the changed chain into a new datadir"

  /** The datadir's record cannot be read: damaged, or written by a newer release. */
  final case class DatadirRecordUnreadable(key: String, detail: String) extends ChainSpecError:
    def message: String = s"this datadir's $key cannot be read: $detail"

/** Thrown where a caller cannot return the errors: the `BlockchainsConfig` adapter. The message holds every rendered
  * error, one per line. `errors` is transient: a source holds a `java.nio.file.Path`, which is not serializable, and an
  * exception that cannot be serialized breaks sbt's channel to a forked test JVM. A deserialized copy keeps the
  * message.
  */
final class ChainSpecLoadException(@transient val errors: NonEmptyList[ChainSpecError])
    extends IllegalArgumentException(
      s"the chain registry refused ${errors.size} problem(s):\n" + errors.toList.map(_.render).mkString("\n")
    )
